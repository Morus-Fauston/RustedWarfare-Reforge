package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.navigation.*
import java.util.Collections
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Authoritative single-step pipeline coordinator extracted from [SimulationContext].
 *
 * Orchestrates action dispatch, budgeted move/tactical planning, flow-field P1 updates,
 * sharded pre-solve avoidance, per-unit stepping (via [SimulationUnitStepAdvance]), post-step
 * ejection/relaxation, projectile settlement, match rules, and fog/building staging.
 */
internal class SimulationStepRunner(
    private val context: SimulationContext,
    private val fogBridge: SimulationFogAndSandboxBridge,
) {
    private val unitStepAdvance = SimulationUnitStepAdvance(context)
    private var stepBoardingIndexActive: Boolean = false
    private var stepHasAnyLoadTask: Boolean = false
    private val stepLoadActorsByTargetId = HashMap<String, MutableList<MutableUnit>>()
    private val stepUnitIterationScratch = ArrayList<MutableUnit>(256)
    private var stepUnitIterationScratchInUse: Boolean = false

    internal fun resetTransientState() {
        clearStepBoardingIndex()
        stepUnitIterationScratch.clear()
        stepUnitIterationScratchInUse = false
        unitStepAdvance.resetTransientPoseRefs()
    }

    internal fun clearStepBoardingIndex() {
        stepBoardingIndexActive = false
        stepHasAnyLoadTask = false
        stepLoadActorsByTargetId.clear()
    }

    internal fun advanceInternal(
        step: Step,
        materializeObservation: Boolean = true,
        injectFailureAfterUpdate: Boolean = false,
        deploy: () -> Unit,
    ): Observation {
        check(!context.isClosed) { "Simulation is closed" }
        val currentScenario = checkNotNull(context.currentScenario)
        require(step.stepIndex >= 0 && (!context.hasAdvanced || step.stepIndex > context.stepIndex)) {
            "stepIndex must strictly increase from ${context.stepIndex}: ${step.stepIndex}"
        }
        FixedSimTick.validate(step, currentScenario.timeModel)
        context.aiSession.runRegisteredAiControllers(step.stepIndex)
        require(context.scheduledActions.none { checkNotNull(it.atStep) < step.stepIndex }) {
            "advance cannot skip a scheduled action step"
        }
        val actions = context.scheduledActions.filter { it.atStep == step.stepIndex }
        val prof = context.hotspotCollector
        var stagedBuildingsForCache: BuildingCommit? = null
        val obs = context.stepsHandle.advance(
            currentScenario,
            step,
            actions,
            { index, time, nextRevision -> context.observations.makeObservation(index, time, true, nextRevision) },
            materializeObservation = materializeObservation,
            worldId = "${currentScenario.scenarioId}:${context.currentWorldGeneration}",
            profiler = prof,
        ) { candidate ->
            context.activeAdvancingStepIndex = step.stepIndex
            try {
                stagedBuildingsForCache = executeCandidateStep(
                    candidate = candidate,
                    currentScenario = currentScenario,
                    step = step,
                    actions = actions,
                    prof = prof,
                    injectFailureAfterUpdate = injectFailureAfterUpdate,
                    deploy = deploy,
                )
            } finally {
                context.activeAdvancingStepIndex = null
            }
        }
        context.stepDiagnostics?.committed()
        context.matchRules.updateBuildingCachesAfterCommit(stagedBuildingsForCache)
        return obs
    }

    private fun executeCandidateStep(
        candidate: CandidateStep,
        currentScenario: Scenario,
        step: Step,
        actions: List<Action>,
        prof: SimHotspotCollector?,
        injectFailureAfterUpdate: Boolean,
        deploy: () -> Unit,
    ): BuildingCommit? {
        var phaseMark = if (prof != null) System.nanoTime() else 0L
        context.incrementCombatFrame()
        context.currentStepState.actionClock = (context.currentStepState.actionClock.toFloat() + step.delta.toFloat() * 16.666666f).toInt()
        deploy()
        context.buildingWork = context.buildingWork.advanceClock(step.delta)
        val executed = BooleanArray(actions.size)
        for (idx in 0 until actions.size) {
            if (executed[idx]) continue
            val act = actions[idx]
            val batchToken = context.currentStepState.scheduledActionBatchTokens[act]
            if (batchToken == null) {
                executed[idx] = true
                val grp = context.currentStepState.scheduledActionGroups.remove(act)
                context.commands.applyAction(act, step.stepIndex, grp, null)
                continue
            }
            val groupActs = ArrayList<Action>()
            val groupGrps = ArrayList<GroupMoveRequest?>()
            for (j in idx until actions.size) {
                if (executed[j]) continue
                val candidateAct = actions[j]
                if (context.currentStepState.scheduledActionBatchTokens[candidateAct] == batchToken) {
                    executed[j] = true
                    context.currentStepState.scheduledActionBatchTokens.remove(candidateAct)
                    groupActs.add(candidateAct)
                    groupGrps.add(context.currentStepState.scheduledActionGroups.remove(candidateAct))
                }
            }
            val batchErr = context.commands.preValidateScheduledCohortBatch(groupActs, currentScenario)
            if (batchErr != null) {
                for (k in 0 until groupActs.size) {
                    context.commands.reject(groupActs[k], batchErr.code, batchErr.message)
                }
            } else {
                for (k in 0 until groupActs.size) {
                    context.commands.applyAction(groupActs[k], step.stepIndex, groupGrps[k], batchToken)
                }
                context.currentStepState.cohortMissions.sealBatchKey(
                    groupActs[0].actorPlayerId,
                    batchToken,
                    context.currentStepState,
                )
            }
        }
        if (prof != null) {
            val now = System.nanoTime()
            prof.addNanos(SimHotspotStage.SIM_COMBAT, now - phaseMark)
            phaseMark = now
        }
        val wallDue = sharedWallRepairDue(candidate.state.units.values, step.stepIndex)
        val needsGateWork = candidate.state.gateWorkDeferred
        val stepBudgetLimit = context.movePlanningBudgetPerStep
        val reserve = if (needsGateWork || wallDue) stepBudgetLimit / 4 else 0
        val planningBudget = PathWorkBudget(stepBudgetLimit - reserve)
        val planningSlices = candidate.state.planningWorkDiagnostics?.let { mutableListOf<PlanningWorkSlice>() }
        val stepTacticalBudget = PathWorkBudget(stepBudgetLimit)
        context.movementPlanning.activeStepPlanningBudget = stepTacticalBudget
        context.movementPlanning.activeStepPlanningSlices = planningSlices
        refreshStepBoardingIndex()
        try {
            val (passageWaiting, seaDepartureWaiting) = runPlanningAndRepairs(
                candidate = candidate,
                currentScenario = currentScenario,
                step = step,
                wallDue = wallDue,
                stepBudgetLimit = stepBudgetLimit,
                planningBudget = planningBudget,
                stepTacticalBudget = stepTacticalBudget,
                planningSlices = planningSlices,
            )
            if (prof != null) {
                val now = System.nanoTime()
                prof.addNanos(SimHotspotStage.NAV_PLAN, now - phaseMark)
                phaseMark = now
            }
            val activeOwners = context.combat.beginStepOwnerBounds(context.units.values)
            context.spatialIndex.forceStrictHardHull = context.kinematicsConfig.envelopeMode == EnvelopeMode.STRICT_HARD_HULL
            context.spatialIndex.beginStep(canDisplace = ::canDisplaceInContact)
            context.stepDiagnostics?.freeze(step.stepIndex, context.spatialIndex)
            if (prof != null) {
                val now = System.nanoTime()
                prof.addNanos(SimHotspotStage.SIM_CONTACT, now - phaseMark)
                phaseMark = now
            }
            phaseMark = advanceFlowFieldsAndFastStarts(candidate, currentScenario, step, stepBudgetLimit, prof, phaseMark)
            if (prof != null) {
                val now = System.nanoTime()
                prof.addNanos(SimHotspotStage.NAV_FLOW, now - phaseMark)
                phaseMark = now
            }
            val loopTimers = if (prof != null) LongArray(2) else null
            context.blueprintScheduler.scheduleStep(currentScenario, step.stepIndex)
            val hasMultipleAliveOwners = hasHostileOwnerPair(activeOwners, currentScenario.players)
            runUnitStepLoop(
                candidate = candidate,
                currentScenario = currentScenario,
                step = step,
                passageWaiting = passageWaiting,
                seaDepartureWaiting = seaDepartureWaiting,
                hasMultipleAliveOwners = hasMultipleAliveOwners,
                loopTimers = loopTimers,
            )
            CohortPatrolCoordinator.advanceCohortPatrols(context, candidate.state, currentScenario.map, step.stepIndex)
            CohortRallyCoordinator.advanceCohortRalliesAndDecoupling(context, candidate.state, currentScenario.map, step.stepIndex)
            runPostUnitStepSettlement(
                candidate = candidate,
                currentScenario = currentScenario,
                step = step,
                stepBudgetLimit = stepBudgetLimit,
                stepTacticalBudget = stepTacticalBudget,
                planningSlices = planningSlices,
                prof = prof,
                loopTimers = loopTimers,
                phaseMark = phaseMark,
            )
            val visionMark = if (prof != null) System.nanoTime() else 0L
            val stagedKnowledge = context.matchRules.prepareAutomaticKnowledge()
            candidate.stageKnowledge(stagedKnowledge)
            val stagedBld = context.matchRules.prepareBuildings(candidate.vision)
            candidate.stageBuildings(stagedBld)
            fogBridge.invalidateBlueprintsAndWrecksOnFogReveal(candidate, stagedKnowledge, stagedBld, currentScenario)
            candidate.state.cohortMissions.reconcileStep(candidate.state)
            if (prof != null) {
                prof.addNanos(SimHotspotStage.SIM_VISION, System.nanoTime() - visionMark)
            }
            if (injectFailureAfterUpdate) throw IllegalStateException("Injected candidate step failure")
            return stagedBld
        } finally {
            clearStepBoardingIndex()
            context.combat.endStepOwnerBounds()
            context.movementPlanning.activeStepPlanningBudget = null
            context.movementPlanning.activeStepPlanningSlices = null
        }
    }

    private fun runPlanningAndRepairs(
        candidate: CandidateStep,
        currentScenario: Scenario,
        step: Step,
        wallDue: Boolean,
        stepBudgetLimit: Int,
        planningBudget: PathWorkBudget,
        stepTacticalBudget: PathWorkBudget,
        planningSlices: MutableList<PlanningWorkSlice>?,
    ): Pair<Set<String>, Set<String>> {
        val serveLandingsFirst = candidate.state.landingsShortOfBudget &&
            !candidate.state.movePlanning.hasPendingFastLaneOrders()
        candidate.state.landingsShortOfBudget = false
        if (serveLandingsFirst) {
            val landingBudget = PathWorkBudget(planningBudget.limit / 4)
            context.movementPlanning.advanceSharedLandings(currentScenario.map, landingBudget, planningSlices)
            check(planningBudget.take(landingBudget.used))
        }
        val p2UsedFirstPass = candidate.state.movePlanning.advance(
            context.pathPolicy,
            planningBudget,
            { request, repair -> context.movementPlanning.movePlanningInput(currentScenario.map, request, repair, step.delta) },
            { member, repair, occupants, plan ->
                context.movementPlanning.publishMove(member, repair, occupants, plan, step.stepIndex)
                context.units[member.action.unitId]?.let(candidate.state.landingOccupancy::update)
            },
            planningSlices,
            liveUnitCount = { context.units.size },
            executionStep = step.stepIndex,
        )
        if (!serveLandingsFirst) context.movementPlanning.advanceSharedLandings(currentScenario.map, planningBudget, planningSlices)
        if (planningBudget.used > 0) stepTacticalBudget.take(planningBudget.used)
        context.movementPlanning.drainCompletedRepairTacticalRoutes(currentScenario.map, step.stepIndex)
        for (unit in context.orderedUnits()) {
            if (unit.alive && unit.carriedBy == null && unit.tasks.firstOrNull()?.kind == UnitTaskKind.PATROL) {
                context.combat.retainedPatrolTarget(unit)
            }
        }
        context.movementPlanning.replanForKnowledge(currentScenario.map, step.stepIndex)
        context.movementPlanning.repairInvalidConnections(currentScenario.map, step.stepIndex)
        val extraSync = (stepTacticalBudget.used - planningBudget.used).coerceAtLeast(0)
        if (extraSync > 0) planningBudget.take(minOf(extraSync, planningBudget.remaining))
        if (!planningBudget.exhausted && candidate.state.movePlanning.hasPendingRepairs()) {
            val beforeSecondPass = planningBudget.used
            candidate.state.movePlanning.advance(
                context.pathPolicy,
                planningBudget,
                { request, repair -> context.movementPlanning.movePlanningInput(currentScenario.map, request, repair, step.delta) },
                { member, repair, occupants, plan ->
                    context.movementPlanning.publishMove(member, repair, occupants, plan, step.stepIndex)
                    context.units[member.action.unitId]?.let(candidate.state.landingOccupancy::update)
                },
                planningSlices,
                liveUnitCount = { context.units.size },
                executionStep = step.stepIndex,
                rotateQueues = false,
                p2BudgetAlreadyUsed = p2UsedFirstPass,
            )
            val secondDelta = planningBudget.used - beforeSecondPass
            if (secondDelta > 0) stepTacticalBudget.take(minOf(secondDelta, stepTacticalBudget.remaining))
            context.movementPlanning.drainCompletedRepairTacticalRoutes(currentScenario.map, step.stepIndex)
        }
        val remaining = (stepBudgetLimit - stepTacticalBudget.used).coerceAtLeast(0)
        val orderedForStep = context.orderedUnits()
        val hasUnitLoopTacticalDemand = orderedForStep.any { u ->
            u.alive && u.carriedBy == null && (
                u.attackCommand != null ||
                    u.tacticalCombatTargetId != null ||
                    (u.birthRemaining > 0f && u.birthRemaining <= 1f && u.moveTarget != null) ||
                    (u.tasks.firstOrNull()?.kind.let { k ->
                        k == UnitTaskKind.BUILD || k == UnitTaskKind.CONSTRUCT || k == UnitTaskKind.RECLAIM ||
                            k == UnitTaskKind.PATROL || k == UnitTaskKind.ATTACK || k == UnitTaskKind.ATTACK_MOVE ||
                            k == UnitTaskKind.GUARD || k == UnitTaskKind.UNLOAD ||
                            k == UnitTaskKind.LOAD_INTO || k == UnitTaskKind.LOAD_UP
                    } && (u.moveTarget == null || u.pathPoints.isEmpty()))
                )
        }
        val backgroundSlack = if (hasUnitLoopTacticalDemand) {
            val p0Reserve = minOf(remaining, maxOf(8, stepBudgetLimit * 3 / 4))
            (remaining - p0Reserve).coerceAtLeast(0)
        } else remaining
        val gateBudget = PathWorkBudget(if (wallDue) backgroundSlack / 2 else backgroundSlack)
        val survey = candidate.state.driverPassages
        val passageWaiting = checkNotNull(context.passageAdmissionHandle).waitingUnits(
            orderedForStep,
            context.spatialIndex,
            step,
            { unit, type -> context.planningTerrainFor(unit, currentScenario.map, type) },
            context.movementPlanning::knowsRouteOccupant,
            survey,
            gateBudget,
            entranceTracker = candidate.state.passageTracker,
        )
        candidate.state.gateWorkDeferred = survey.shortOfBudget
        val repairBudget = PathWorkBudget((backgroundSlack - gateBudget.used).coerceAtLeast(0))
        val seaDepartureWaiting = FactoryExit.waitingNativeSeaDepartures(currentScenario.map, context.units)
        val repairSlicesStart = planningSlices?.size ?: 0
        context.movementPlanning.recoverStalledMoves(currentScenario.map, step.stepIndex, passageWaiting, seaDepartureWaiting, repairBudget)
        val localWork = gateBudget.used + repairBudget.used
        if (localWork > 0) {
            stepTacticalBudget.take(minOf(localWork, stepTacticalBudget.remaining))
            val tacticalRepairWork = if (planningSlices != null) {
                (repairSlicesStart until planningSlices.size).sumOf { planningSlices[it].workUnits }
            } else 0
            val summaryLocalWork = (localWork - tacticalRepairWork).coerceAtLeast(0)
            if (summaryLocalWork > 0) {
                planningSlices?.add(
                    PlanningWorkSlice(
                        emptyList(), PathSearchReason.ROUTE_REPAIR,
                        summaryLocalWork, !survey.shortOfBudget && !repairBudget.exhausted, false,
                    ),
                )
            }
        }
        context.movementPlanning.prepareRouteSuccessors(currentScenario.map, step.stepIndex, candidate.routeContinuationSamples)
        return passageWaiting to seaDepartureWaiting
    }

    private fun advanceFlowFieldsAndFastStarts(
        candidate: CandidateStep,
        currentScenario: Scenario,
        step: Step,
        stepBudgetLimit: Int,
        prof: SimHotspotCollector?,
        initialPhaseMark: Long,
    ): Long {
        var phaseMark = initialPhaseMark
        if (context.trafficSeparationEnabled && candidate.state.flowFields.activeFieldCount() > 0) {
            val mapCells = currentScenario.map.widthTiles.toLong() * currentScenario.map.heightTiles.toLong()
            val p1Budget = maxOf(if (mapCells > 16_384L) 1024 else 2048, stepBudgetLimit)
            val shadowBudget = if (mapCells > 16_384L) 256 else p1Budget
            candidate.state.flowFields.advanceP1Budget(
                units = context.orderedUnits(),
                spatialIndex = context.spatialIndex,
                terrainLookup = { u, mt -> context.sharedFlowTerrainFor(u.ownerPlayerId, currentScenario.map, mt) },
                stepIndex = step.stepIndex,
                maxExpansions = p1Budget,
                shadowMaxExpansions = shadowBudget,
                enableGateCongestion = context.kinematicsConfig.enableFlowGateCongestion,
                movementHost = context.movementPlanning.movementHost,
            )
            val diagList = candidate.state.pathDiagnostics
            if (diagList != null) {
                val rebuilt = candidate.state.flowFields.drainTerrainRebuildDiagnostics()
                for ((ownerId, goalPos) in rebuilt) {
                    val rep = context.orderedUnits().firstOrNull { it.ownerPlayerId == ownerId && it.moveTarget != null }
                    diagList += PathSearchSample(
                        rep?.originMoveId ?: "flow-replan:${step.stepIndex}",
                        rep?.unitId ?: ownerId,
                        rep?.originAtStep,
                        context.knowledgeStores != null && context.knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE,
                        PathSearchOutcome.FOUND, 0L, 0L, 1L, 0L, 0L, 0L, 0L, 0L, 0L, 1,
                        reason = PathSearchReason.KNOWLEDGE_REPLAN, executionStep = step.stepIndex,
                        searchTarget = goalPos, searchStart = rep?.position ?: goalPos,
                    )
                }
            }
        }
        if (context.trafficSeparationEnabled && candidate.state.pendingFlowStart.isNotEmpty()) {
            var fastStartedUnits: ArrayList<MutableUnit>? = null
            val pendingIds = candidate.state.pendingFlowStart.toList()
            for (uid in pendingIds) {
                val u = context.units[uid]
                if (u == null || !u.alive || u.carriedBy != null || u.attachment != null || u.moveTarget != null) {
                    candidate.state.pendingFlowStart.remove(uid)
                    continue
                }
                val lm = u.landingMember
                val headTask = u.tasks.firstOrNull()
                if (lm == null || lm.parked || lm.claimed != null ||
                    headTask == null ||
                    (!headTask.kind.isPointMarch && headTask.motionContract?.isSharedCluster != true) ||
                    (headTask.kind == UnitTaskKind.ATTACK_MOVE && u.tacticalCombatTargetId != null)
                ) {
                    candidate.state.pendingFlowStart.remove(uid)
                    continue
                }
                val uTerrain = context.planningTerrainFor(u, currentScenario.map)
                val field = candidate.state.flowFields.fieldForUnit(u, uTerrain)
                val isFormationSlot = lm.group.formationSlotsByUnit[u.unitId] == headTask.target
                val matchesGroupGoal = isFormationSlot ||
                    headTask.target == lm.group.click ||
                    (field != null && field.goalWasNearestFallback && headTask.target == field.effectiveGoalWorld)
                if (!matchesGroupGoal) {
                    candidate.state.pendingFlowStart.remove(uid)
                    continue
                }
                if (field == null) {
                    candidate.state.pendingFlowStart.remove(uid)
                    val fallbackTarget = if (isFormationSlot) checkNotNull(headTask.target) else lm.group.click
                    candidate.state.movePlanning.enqueue(
                        MoveAction(
                            headTask.actionId, u.ownerPlayerId, u.unitId, fallbackTarget, context.world, headTask.atStep,
                            cohortEscort = lm.group.traversalMode == TraversalMode.COHORT_ESCORT,
                        ),
                        selectionSize = lm.group.members.size,
                    )
                } else if (candidate.state.flowFields.hasValidGuidanceFor(u, uTerrain)) {
                    candidate.state.pendingFlowStart.remove(uid)
                    val effectiveTarget = when {
                        isFormationSlot -> checkNotNull(headTask.target)
                        field.goalWasNearestFallback -> field.effectiveGoalWorld
                        else -> lm.group.click
                    }
                    if (!isFormationSlot && field.goalWasNearestFallback && headTask.target != effectiveTarget) {
                        u.taskQueue = u.taskQueue.replaceHead(headTask.copy(target = effectiveTarget))
                    }
                    val flowContract = headTask.motionContract ?: if (isFormationSlot) {
                        MotionContract.pointMove(effectiveTarget, traversalMode = lm.group.traversalMode)
                    } else {
                        MotionContract.sharedCluster(lm.group.click, traversalMode = lm.group.traversalMode)
                    }
                    u.updateNavigation {
                        it.bindCommandTarget(
                            target = effectiveTarget,
                            originMoveId = headTask.actionId,
                            originAtStep = headTask.atStep,
                            contract = flowContract,
                            followsManeuverRoute = false,
                            nearestMoveTarget = if (!isFormationSlot && field.goalWasNearestFallback) lm.group.click else it.nearestMoveTarget,
                            nearestMoveIsGroup = if (!isFormationSlot && field.goalWasNearestFallback) true else it.nearestMoveIsGroup,
                            nearTargetTime = 0.0,
                        )
                    }
                    u.adoptRoute(
                        listOf(effectiveTarget),
                        context.commands.logicalRouteTarget(u, effectiveTarget),
                        context.plannedKnowledgeRevision(u),
                        context.plannedBuildingRevision(u),
                    )
                    candidate.state.landingOccupancy.update(u)
                    context.pendingEvents += Event("movement-started", u.unitId)
                    val started = fastStartedUnits ?: ArrayList<MutableUnit>(16).also { fastStartedUnits = it }
                    started.add(u)
                } else if (candidate.state.flowFields.isUnreachableInCompletedField(u, uTerrain)) {
                    candidate.state.pendingFlowStart.remove(uid)
                    val fallbackTarget = if (isFormationSlot) checkNotNull(headTask.target) else lm.group.click
                    candidate.state.movePlanning.enqueue(
                        MoveAction(
                            headTask.actionId, u.ownerPlayerId, u.unitId, fallbackTarget, context.world, headTask.atStep,
                            cohortEscort = lm.group.traversalMode == TraversalMode.COHORT_ESCORT,
                        ),
                        selectionSize = lm.group.members.size,
                    )
                }
            }
            val startedList = fastStartedUnits
            if (startedList != null) {
                if (prof != null) {
                    val now = System.nanoTime()
                    prof.addNanos(SimHotspotStage.NAV_FLOW, now - phaseMark)
                    phaseMark = now
                }
                context.spatialIndex.refreshFrozenUnits(startedList, canDisplace = ::canDisplaceInContact)
                if (prof != null) {
                    val now = System.nanoTime()
                    prof.addNanos(SimHotspotStage.SIM_CONTACT, now - phaseMark)
                    phaseMark = now
                }
            }
        }
        return phaseMark
    }

    private fun runUnitStepLoop(
        candidate: CandidateStep,
        currentScenario: Scenario,
        step: Step,
        passageWaiting: Set<String>,
        seaDepartureWaiting: Set<String>,
        hasMultipleAliveOwners: Boolean,
        loopTimers: LongArray?,
    ) {
        val reuseIterScratch = !stepUnitIterationScratchInUse
        val stepUnitsSnapshot: List<MutableUnit> = if (reuseIterScratch) {
            stepUnitIterationScratchInUse = true
            stepUnitIterationScratch.clear()
            stepUnitIterationScratch.addAll(context.orderedUnits())
            stepUnitIterationScratch
        } else {
            context.orderedUnits().toList()
        }
        val activeSolver = context.activeShardedAvoidanceSolver()
        val buildingChangedForPhasing = context.currentStepState.buildingTerrain !== context.spatialIndex.lastPhasingRefreshBuildingGrid
        context.spatialIndex.lastPhasingRefreshBuildingGrid = context.currentStepState.buildingTerrain
        // Pre-warm shared landing pools uniformly across 1T/4T/8T before any unit moves
        // so read-only preSolveStep sees identical pools without mutating StepState.
        for (ui in 0 until stepUnitsSnapshot.size) {
            val u = stepUnitsSnapshot[ui]
            val lm = u.landingMember ?: continue
            if (u.alive && u.moveTarget != null && u.nearestMoveTarget == null) {
                context.movementPlanning.landingSitesFor(lm.group, currentScenario.map)
            }
        }
        try {
            if (activeSolver != null) {
                val preSolveT0 = if (loopTimers != null) System.nanoTime() else 0L
                activeSolver.preSolveStep(
                    host = context.movementPlanning.movementHost,
                    units = stepUnitsSnapshot,
                    map = currentScenario.map,
                    delta = step.delta,
                    executionStep = step.stepIndex,
                    translations = candidate.translations,
                    passageWaiting = passageWaiting,
                    departureWaiting = seaDepartureWaiting,
                )
                if (preSolveT0 != 0L && loopTimers != null) {
                    loopTimers[1] += (System.nanoTime() - preSolveT0).coerceAtLeast(0L)
                }
            }
            for (ui in 0 until stepUnitsSnapshot.size) {
                unitStepAdvance.advanceSingleUnitInStep(
                    unit = stepUnitsSnapshot[ui],
                    currentScenario = currentScenario,
                    step = step,
                    candidate = candidate,
                    passageWaiting = passageWaiting,
                    seaDepartureWaiting = seaDepartureWaiting,
                    hasMultipleAliveOwners = hasMultipleAliveOwners,
                    buildingChangedForPhasing = buildingChangedForPhasing,
                    loopTimers = loopTimers,
                )
            }
        } finally {
            activeSolver?.clearStepBuffer()
            if (reuseIterScratch) {
                stepUnitIterationScratch.clear()
                stepUnitIterationScratchInUse = false
            }
        }
    }

    private fun runPostUnitStepSettlement(
        candidate: CandidateStep,
        currentScenario: Scenario,
        step: Step,
        stepBudgetLimit: Int,
        stepTacticalBudget: PathWorkBudget,
        planningSlices: MutableList<PlanningWorkSlice>?,
        prof: SimHotspotCollector?,
        loopTimers: LongArray?,
        phaseMark: Long,
    ) {
        val ejT0 = if (prof != null) System.nanoTime() else 0L
        FactoryExit.applyCentrifugalFactoryEjection(
            map = currentScenario.map,
            buildingTerrain = context.currentStepState.buildingTerrain,
            spatialIndex = context.spatialIndex,
            orderedUnits = context.orderedUnits(),
            units = context.units,
            delta = step.delta,
            stepIndex = step.stepIndex,
            canEjectInside = ::canEjectFromFactory,
            canDisplace = ::canDisplaceInContact,
        ) { relocated ->
            context.spatialIndex.relocate(relocated)
            if (relocated.attachmentIds.isNotEmpty()) {
                for (cid in relocated.attachmentIds.values) {
                    val child = context.units[cid] ?: continue
                    val slot = child.attachment?.slot ?: continue
                    UnitAttachments.synchronize(relocated, child, slot)
                    context.spatialIndex.relocate(child)
                }
            }
            candidate.state.landingOccupancy.update(relocated)
        }
        if (prof != null) {
            context.lastFactoryExitNanos = (System.nanoTime() - ejT0).coerceAtLeast(0L)
        }
        PostArrivalSoftHullRelaxation.relaxStep(
            host = context.movementPlanning.movementHost,
            orderedUnits = context.orderedUnits(),
            units = context.units,
            map = currentScenario.map,
            collisionMap = context.currentStepState.buildingTerrain?.collisionMap ?: currentScenario.map,
            hasBuildingTerrain = context.currentStepState.buildingTerrain != null,
            spatialIndex = context.spatialIndex,
            translations = candidate.translations,
            delta = step.delta,
        ) { relocated ->
            context.spatialIndex.relocate(relocated)
            if (relocated.attachmentIds.isNotEmpty()) {
                for (cid in relocated.attachmentIds.values) {
                    val child = context.units[cid] ?: continue
                    val slot = child.attachment?.slot ?: continue
                    UnitAttachments.synchronize(relocated, child, slot)
                    context.spatialIndex.relocate(child)
                }
            }
            candidate.state.landingOccupancy.update(relocated)
            context.combat.expandStepOwnerBounds(relocated.ownerPlayerId, relocated.position)
        }
        val unitPlanNanos = loopTimers?.get(0) ?: 0L
        val unitAvoidNanos = loopTimers?.get(1) ?: 0L
        context.combat.updateProjectiles(step.delta, candidate.stepStartNextObjectId)
        for (parent in context.orderedUnits()) {
            val pending = parent.spiderBlink ?: continue
            if (parent.alive && !parent.reclaimed && parent.carriedBy == null && pending.queuedAt < step.stepIndex) {
                val authMap = context.currentStepState.buildingTerrain?.collisionMap ?: currentScenario.map
                AttachmentBlink.advanceParent(context.currentStepState, parent, pending, authMap)
                if (parent.factoryExitPhasing) {
                    BuildingOverlapEscape.refreshFactoryExitPhasing(
                        currentScenario.map, context.currentStepState.buildingTerrain, context.units, parent, context.spatialIndex,
                    )
                }
            }
        }
        UnitAttachments.settleLifecycle(context.currentStepState, currentScenario)
        context.missileTargets = context.missileTargets?.refresh(context.orderedUnits())
        context.matchRules.evaluateStepRules(step.stepIndex, candidate.state.simulationTime + step.delta)
        BattlefieldWreckRules.pruneWrecks(context.currentStepState, step.stepIndex)
        if (planningSlices != null) {
            candidate.planningWorkSample = PlanningWorkSample(
                step.stepIndex,
                stepBudgetLimit,
                stepTacticalBudget.used,
                Collections.unmodifiableList(planningSlices),
            )
        }
        if (prof != null) {
            val now = System.nanoTime()
            val loopTotal = (now - phaseMark).coerceAtLeast(0L)
            prof.addNanos(SimHotspotStage.NAV_PLAN, unitPlanNanos)
            prof.addNanos(SimHotspotStage.NAV_AVOID, unitAvoidNanos)
            prof.addNanos(SimHotspotStage.SIM_COMBAT, (loopTotal - unitPlanNanos - unitAvoidNanos).coerceAtLeast(0L))
        }
    }

    private fun hasHostileOwnerPair(aliveOwners: Set<String>, players: List<Player>): Boolean {
        if (aliveOwners.size <= 1) return false
        var firstOwner: String? = null
        var firstTeam: String? = null
        for (ownerId in aliveOwners) {
            var ownerTeam: String? = null
            for (i in 0 until players.size) {
                val p = players[i]
                if (p.playerId == ownerId) {
                    ownerTeam = p.teamId
                    break
                }
            }
            if (firstOwner == null) {
                firstOwner = ownerId
                firstTeam = ownerTeam
            } else if (firstTeam == null || ownerTeam == null || firstTeam != ownerTeam) {
                return true
            }
        }
        return false
    }

    private fun refreshStepBoardingIndex() {
        stepLoadActorsByTargetId.clear()
        stepHasAnyLoadTask = false
        for (actor in context.units.values) {
            if (!actor.alive || actor.carriedBy != null) continue
            val tasks = actor.tasks
            if (tasks.isEmpty()) continue
            for (i in 0 until tasks.size) {
                val task = tasks[i]
                if (task.kind != UnitTaskKind.LOAD_INTO && task.kind != UnitTaskKind.LOAD_UP) continue
                val targetId = task.targetUnitId ?: continue
                stepHasAnyLoadTask = true
                val bucket = stepLoadActorsByTargetId.getOrPut(targetId) { ArrayList(2) }
                if (actor !in bucket) {
                    bucket.add(actor)
                }
            }
        }
        stepBoardingIndexActive = true
    }

    internal fun isUnitBoardingFast(unit: MutableUnit): Boolean {
        if (!stepBoardingIndexActive) {
            return Transport.isBoarding(unit, context.units)
        }
        if (!stepHasAnyLoadTask) return false
        val ownHead = unit.headTask
        if (ownHead != null && (ownHead.kind == UnitTaskKind.LOAD_INTO || ownHead.kind == UnitTaskKind.LOAD_UP)) {
            val ownTarget = ownHead.targetUnitId?.let { context.units[it] }
            if (ownTarget != null && Transport.canBoardNow(unit, ownTarget, context.units)) {
                return true
            }
        }
        val actorsTargetingUnit = stepLoadActorsByTargetId[unit.unitId]
        if (actorsTargetingUnit != null) {
            for (i in 0 until actorsTargetingUnit.size) {
                val actor = actorsTargetingUnit[i]
                if (actor !== unit && Transport.canBoardNow(actor, unit, context.units)) {
                    return true
                }
            }
        }
        return false
    }

    internal fun canEjectFromFactory(unit: MutableUnit): Boolean {
        val movement = UnitLocomotion.movement(unit)
        return unit.birthRemaining == 0f &&
            BuildingWork.isReady(unit) && movement.moveSpeed > 0.0 && movement.type != MovementType.NONE &&
            !unit.constructionWorking && unit.spiderBlink == null &&
            !CustomUnitActions.movementLocked(unit, context.matchRules.unitActionHead(unit)) &&
            unit.transportState?.unloading != true &&
            !isUnitBoardingFast(unit)
    }

    internal fun canDisplaceInContact(unit: MutableUnit): Boolean =
        !unit.holdPosition && canEjectFromFactory(unit)
}
