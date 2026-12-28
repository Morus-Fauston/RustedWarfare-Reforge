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
    private val boarders = BoardingBuckets()
    private val waitingForFlow = StepMarks()
    private val fastStartedUnits = ArrayList<MutableUnit>()
    private val preDisplacePosScratch = HashMap<String, Position>(128)
    private val stepUnitIterationScratch = ArrayList<MutableUnit>(256)
    private val collectStepUnit = java.util.function.BiConsumer<String, MutableUnit> { _, unit -> stepUnitIterationScratch.add(unit) }
    private var stepUnitIterationScratchInUse: Boolean = false

    internal fun resetTransientState() {
        clearStepBoardingIndex()
        preDisplacePosScratch.clear()
        stepUnitIterationScratch.clear()
        stepUnitIterationScratchInUse = false
        unitStepAdvance.resetTransientPoseRefs()
    }

    internal fun clearStepBoardingIndex() {
        stepBoardingIndexActive = false
        stepHasAnyLoadTask = false
        boarders.clear()
        fastStartedUnits.clear()
    }

    internal fun advanceInternal(
        step: Step,
        materializeObservation: Boolean = true,
        injectFailureAfterUpdate: Boolean = false,
        deploy: () -> Unit,
    ): Observation {
        check(!context.isClosed) { "Simulation is closed" }
        val currentScenario = checkNotNull(context.rootScenario)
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
        val retiredBefore = context.currentStepState.subWorlds?.values?.count { it.destroyed }
        val obs = try {
            context.stepsHandle.advance(
                currentScenario,
                step,
                actions,
                { index, time, nextRevision -> context.observations.makeObservation(index, time, true, nextRevision) },
                materializeObservation = materializeObservation,
                worldId = "${currentScenario.scenarioId}:${context.currentWorldGeneration}",
                profiler = prof,
            ) { candidate ->
                context.activeAdvancingStepIndex = step.stepIndex
                context.activeCandidateRollback = candidate.planningRollback
                try {
                    stagedBuildingsForCache = if (candidate.state.subWorlds != null) {
                        executeMultiWorldCandidateStep(
                            candidate = candidate,
                            rootScenario = currentScenario,
                            step = step,
                            actions = actions,
                            prof = prof,
                            injectFailureAfterUpdate = injectFailureAfterUpdate,
                            deploy = deploy,
                        )
                    } else {
                        executeCandidateStep(
                            candidate = candidate,
                            currentScenario = currentScenario,
                            step = step,
                            actions = actions,
                            prof = prof,
                            injectFailureAfterUpdate = injectFailureAfterUpdate,
                            deploy = deploy,
                        )
                    }
                    MarkerDisplayState.prune(candidate.state, step.stepIndex)
                } finally {
                    context.activeAdvancingStepIndex = null
                    context.activeCandidateRollback = null
                }
            }
        } catch (t: Throwable) {
            context.subWorldCoordinator.syncViewsWithCurrentState()
            throw t
        }
        context.subWorldCoordinator.syncViewsWithCurrentState()
        if (retiredBefore != null && context.currentStepState.subWorlds?.values?.count { it.destroyed } != retiredBefore) {
            context.observations.reset()
        }
        context.stepDiagnostics?.committed()
        context.matchRules.updateBuildingCachesAfterCommit(stagedBuildingsForCache)
        return obs
    }

    private fun executeMultiWorldCandidateStep(
        candidate: CandidateStep,
        rootScenario: Scenario,
        step: Step,
        actions: List<Action>,
        prof: SimHotspotCollector?,
        injectFailureAfterUpdate: Boolean,
        deploy: () -> Unit,
    ): BuildingCommit? {
        context.incrementCombatFrame()
        context.currentStepState.actionClock = (context.currentStepState.actionClock.toFloat() + step.delta.toFloat() * 16.666666f).toInt()
        deploy()
        if (step.stepIndex == 0L) context.scriptBus.onBeforeStepZero(context, rootScenario, step.stepIndex)
        context.buildingWork = context.buildingWork.advanceClock(step.delta)
        val swMap = checkNotNull(candidate.state.subWorlds)
        val actionsByWorld = LinkedHashMap<String, MutableList<Action>>(rootScenario.subWorlds.size * 2)
        for (act in actions) {
            val wid = candidate.state.scheduledActionWorlds.remove(act)
                ?: context.subWorldCoordinator.resolveActionWorldId(act)
            actionsByWorld.getOrPut(wid) { mutableListOf() }.add(act)
        }
        try {
            val strictHardHull = context.kinematicsConfig.envelopeMode == EnvelopeMode.STRICT_HARD_HULL
            for (sw in rootScenario.subWorlds) {
                val wid = sw.worldId
                val slot = checkNotNull(swMap[wid])
                val worldActions = actionsByWorld[wid].orEmpty()
                // Do NOT wake a dormant wake_on_enter sub-world solely on unvalidated pendingTransfers;
                // EndOfTickTransferMailbox.settleAll() wakes dstSlot ONLY after a unit legally lands.
                if (slot.isDormantForStep(hasPendingForWorld = worldActions.isNotEmpty())) {
                    continue
                }
                slot.ensureMutable(candidate.planningRollback)
                slot.state.spatialIndex.forceStrictHardHull = strictHardHull
                slot.awake = true
                slot.steppedSteps++
                val swScenario = context.subWorldCoordinator.scenarioViewFor(wid)
                context.subWorldCoordinator.mount(wid)
                candidate.translations.reset(
                    delta = step.delta,
                    spatialIndex = candidate.state.spatialIndex,
                    isSeparatingBirth = FactoryExit::isFactoryDeparture,
                    containsAdjustedSlots = { moved, map, pos -> UnitAttachments.containsAdjustedSlots(candidate.state.units, moved, map, pos) },
                    movePending = { id ->
                        (candidate.state.movePlanning.pending(id) && !candidate.state.movePlanning.repairing(id)) ||
                            id in candidate.state.pendingFlowStart
                    },
                )
                stepSingleMountedWorld(
                    candidate = candidate,
                    currentScenario = swScenario,
                    step = step,
                    actions = worldActions,
                    prof = prof,
                    evaluateGlobalMatchRules = false,
                )
                candidate.translations.finish(candidate.state.units.values, candidate.motionSamples, candidate.state.landingOccupancy)
                val stagedKnowledge = context.matchRules.prepareAutomaticKnowledge()
                candidate.stageSubWorldKnowledge(wid, stagedKnowledge)
                val stagedBld = context.matchRules.prepareBuildings(candidate.stagedVisionForSubWorld(wid))
                candidate.stageSubWorldBuildings(wid, stagedBld)
                fogBridge.invalidateBlueprintsAndWrecksOnFogReveal(candidate, stagedKnowledge, stagedBld, swScenario)
                candidate.state.cohortMissions.reconcileStep(candidate.state)
                SubWorldStateMount.syncFrom(candidate.state, slot)
            }
            val endSettlement = SimulationStepEndSettlement.settleMultiWorldPostPhysics(
                context = context,
                candidate = candidate,
                rootScenario = rootScenario,
                swMap = swMap,
                step = step,
            )
            for (affectedWid in endSettlement.reStageWorldIds) {
                if (swMap[affectedWid]?.frozen == true) continue
                val swScenario = context.subWorldCoordinator.scenarioViewFor(affectedWid)
                context.subWorldCoordinator.mount(affectedWid)
                val stagedKnowledge = context.matchRules.prepareAutomaticKnowledge()
                candidate.stageSubWorldKnowledge(affectedWid, stagedKnowledge)
                val stagedBld = context.matchRules.prepareBuildings(candidate.stagedVisionForSubWorld(affectedWid))
                candidate.stageSubWorldBuildings(affectedWid, stagedBld)
                fogBridge.invalidateBlueprintsAndWrecksOnFogReveal(candidate, stagedKnowledge, stagedBld, swScenario)
                SubWorldStateMount.syncMounted(candidate.state)
            }
            // Return emptied wake_on_enter sub-worlds to dormant state so future ticks incur zero overhead.
            for (slot in swMap.values) {
                if (slot.wakeOnEnter && slot.awake && slot.state.units.isEmpty() && slot.state.projectiles.isEmpty()) {
                    slot.awake = false
                }
            }
            context.subWorldCoordinator.mount(rootScenario.defaultWorldId)
            context.matchRules.evaluateStepRules(step.stepIndex, candidate.state.simulationTime + step.delta)
            context.scriptBus.onStepEndOutcomeCheck(context, rootScenario, step.stepIndex)
            PostMatchTimelineTracker.sampleStepEnd(candidate.state, rootScenario, step.stepIndex, candidate.state.simulationTime + step.delta)
            if (injectFailureAfterUpdate) throw IllegalStateException("Injected candidate step failure")
            return null
        } finally {
            context.subWorldCoordinator.mount(rootScenario.defaultWorldId)
        }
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
        context.incrementCombatFrame()
        context.currentStepState.actionClock = (context.currentStepState.actionClock.toFloat() + step.delta.toFloat() * 16.666666f).toInt()
        deploy()
        val hasScript = currentScenario.compiledScript != null
        if (hasScript && step.stepIndex == 0L) context.scriptBus.onBeforeStepZero(context, currentScenario, step.stepIndex)
        context.buildingWork = context.buildingWork.advanceClock(step.delta)
        var effectiveScenario = context.subWorldCoordinator.scenarioViewFor(currentScenario.defaultWorldId)
        stepSingleMountedWorld(
            candidate = candidate,
            currentScenario = effectiveScenario,
            step = step,
            actions = actions,
            prof = prof,
            evaluateGlobalMatchRules = !hasScript,
        )
        if (hasScript) {
            EndOfTickTransferMailbox.refreshHysteresisLocks(candidate.state, step.stepIndex)
            context.scriptBus.onPostPhysicsPreMailbox(context, currentScenario, step.stepIndex)
        }
        var arrivals = emptyList<TransferArrivalRecord>()
        if (candidate.state.transferHysteresisLocks.isNotEmpty() ||
            candidate.state.regionTransferLinks.isNotEmpty() ||
            candidate.state.pendingTransfers.isNotEmpty()
        ) {
            if (!hasScript) EndOfTickTransferMailbox.refreshHysteresisLocks(candidate.state, step.stepIndex)
            candidate.state.totalHysteresisSkips += EndOfTickTransferMailbox.evaluateRegionTransferLinks(context, candidate.state, effectiveScenario)
            val settlement = EndOfTickTransferMailbox.settleAll(
                context = context,
                state = candidate.state,
                rootScenario = effectiveScenario,
                currentStep = step.stepIndex,
                planningRollback = candidate.planningRollback,
            )
            candidate.state.totalHysteresisSkips += settlement.skippedByHysteresisCount
            arrivals = settlement.arrivals
        }
        if (candidate.state.pendingZoneMutations.isNotEmpty()) {
            PlayableZoneRuntime.settlePendingMutations(context, candidate.state, currentScenario)
            effectiveScenario = context.subWorldCoordinator.scenarioViewFor(currentScenario.defaultWorldId)
        }
        if (candidate.state.pendingTileMutations.isNotEmpty()) {
            com.rustedwarfare.reforge.core.sim.primitives.TileDeltaRuntime.settlePendingMutations(
                context, candidate.state, currentScenario,
            )
            effectiveScenario = context.subWorldCoordinator.scenarioViewFor(currentScenario.defaultWorldId)
        }
        if (hasScript) {
            context.scriptBus.onPostMailboxSettlement(context, currentScenario, arrivals, step.stepIndex)
            effectiveScenario = context.subWorldCoordinator.scenarioViewFor(currentScenario.defaultWorldId)
            context.matchRules.evaluateStepRules(step.stepIndex, candidate.state.simulationTime + step.delta)
            context.scriptBus.onStepEndOutcomeCheck(context, currentScenario, step.stepIndex)
        }
        val visionMark = if (prof != null) System.nanoTime() else 0L
        val stagedKnowledge = context.matchRules.prepareAutomaticKnowledge()
        candidate.stageKnowledge(stagedKnowledge)
        val stagedBld = context.matchRules.prepareBuildings(candidate.vision)
        candidate.stageBuildings(stagedBld)
        fogBridge.invalidateBlueprintsAndWrecksOnFogReveal(candidate, stagedKnowledge, stagedBld, effectiveScenario)
        candidate.state.cohortMissions.reconcileStep(candidate.state)
        PostMatchTimelineTracker.sampleStepEnd(candidate.state, currentScenario, step.stepIndex, candidate.state.simulationTime + step.delta)
        if (prof != null) {
            prof.addNanos(SimHotspotStage.SIM_VISION, System.nanoTime() - visionMark)
        }
        if (injectFailureAfterUpdate) throw IllegalStateException("Injected candidate step failure")
        return stagedBld
    }

    private fun stepSingleMountedWorld(
        candidate: CandidateStep,
        currentScenario: Scenario,
        step: Step,
        actions: List<Action>,
        prof: SimHotspotCollector?,
        evaluateGlobalMatchRules: Boolean,
    ) {
        var phaseMark = if (prof != null) System.nanoTime() else 0L
        context.currentStepState.slots.passive.advance(context, step)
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
            val hasMultipleAliveOwners = context.combat.beginStepOwnerBounds(context.units.values)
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
                evaluateGlobalMatchRules = evaluateGlobalMatchRules,
            )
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
            val pending = candidate.state.pendingFlowStart
            waitingForFlow.begin(pending.size)
            for (p in 0 until pending.size) {
                val uid = pending.id(p)
                val u = context.units[uid]
                if (u == null || !u.alive || u.carriedBy != null || u.attachment != null || u.moveTarget != null) {
                    continue
                }
                val lm = u.landingMember
                val headTask = u.tasks.firstOrNull()
                if (lm == null || lm.parked || lm.claimed != null ||
                    headTask == null ||
                    (!headTask.kind.isPointMarch && headTask.motionContract?.isSharedCluster != true) ||
                    (headTask.kind == UnitTaskKind.ATTACK_MOVE && u.tacticalCombatTargetId != null)
                ) {
                    continue
                }
                val uTerrain = context.planningTerrainFor(u, currentScenario.map)
                val field = candidate.state.flowFields.fieldForUnit(u, uTerrain)
                val isFormationSlot = lm.group.formationSlotsByUnit[u.unitId] == headTask.target
                val matchesGroupGoal = isFormationSlot ||
                    headTask.target == lm.group.click ||
                    (field != null && field.goalWasNearestFallback && headTask.target == field.effectiveGoalWorld)
                if (!matchesGroupGoal) {
                    continue
                }
                if (field == null) {
                    val fallbackTarget = if (isFormationSlot) checkNotNull(headTask.target) else lm.group.click
                    candidate.state.movePlanning.enqueue(
                        MoveAction(
                            headTask.actionId, u.ownerPlayerId, u.unitId, fallbackTarget, context.world, headTask.atStep,
                            cohortEscort = lm.group.traversalMode == TraversalMode.COHORT_ESCORT,
                        ),
                        selectionSize = lm.group.members.size,
                    )
                } else if (candidate.state.flowFields.hasValidGuidanceFor(u, uTerrain)) {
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
                    fastStartedUnits.add(u)
                } else if (candidate.state.flowFields.isUnreachableInCompletedField(u, uTerrain)) {
                    val fallbackTarget = if (isFormationSlot) checkNotNull(headTask.target) else lm.group.click
                    candidate.state.movePlanning.enqueue(
                        MoveAction(
                            headTask.actionId, u.ownerPlayerId, u.unitId, fallbackTarget, context.world, headTask.atStep,
                            cohortEscort = lm.group.traversalMode == TraversalMode.COHORT_ESCORT,
                        ),
                        selectionSize = lm.group.members.size,
                    )
                } else {
                    waitingForFlow.add(p)
                }
            }
            pending.retain(waitingForFlow)
            val startedList = fastStartedUnits
            if (startedList.isNotEmpty()) {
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
            context.units.forEach(collectStepUnit)
            stepUnitIterationScratch
        } else {
            context.orderedUnits().toList()
        }
        context.movementPlanning.contacts.begin(stepUnitsSnapshot, candidate)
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
                    translations = context.movementPlanning.contacts.translations(candidate),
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
        evaluateGlobalMatchRules: Boolean = true,
    ) {
        val ejT0 = if (prof != null) System.nanoTime() else 0L
        val activePz = currentScenario.map.playableZoneMask?.takeIf { !it.isFullOpen }
        val activeOrderedUnits = if (activePz == null) {
            context.orderedUnits()
        } else {
            context.orderedUnits().filter { !PlayableZoneRuntime.isUnitDormant(it, context.units, currentScenario.map) }
        }
        if (activePz != null) {
            preDisplacePosScratch.clear()
            for (u in activeOrderedUnits) preDisplacePosScratch[u.unitId] = u.position
        }
        FactoryExit.applyCentrifugalFactoryEjection(
            map = currentScenario.map,
            buildingTerrain = context.currentStepState.buildingTerrain,
            spatialIndex = context.movementPlanning.contacts.index,
            orderedUnits = context.movementPlanning.contacts.movers(activeOrderedUnits),
            units = context.units,
            delta = step.delta,
            stepIndex = step.stepIndex,
            canEjectInside = ::canEjectFromFactory,
            canDisplace = ::canDisplaceInContact,
        ) { relocated ->
            if (activePz != null) {
                val prevPos = preDisplacePosScratch[relocated.unitId] ?: relocated.position
                PlayableZoneRuntime.enforceHardBoundary(relocated, currentScenario.map, prevPos, context.spatialIndex)
            }
            context.spatialIndex.relocate(relocated)
            if (relocated.attachmentIds.isNotEmpty()) {
                for (cid in relocated.attachmentIds.values) {
                    val child = context.units[cid] ?: continue
                    val slot = child.attachment?.slot ?: continue
                    UnitAttachments.synchronize(relocated, child, slot, currentScenario.map, context.currentStepState)
                    context.spatialIndex.relocate(child)
                }
            }
            candidate.state.landingOccupancy.update(relocated)
        }
        if (prof != null) {
            context.lastFactoryExitNanos = (System.nanoTime() - ejT0).coerceAtLeast(0L)
        }
        if (activePz != null) {
            preDisplacePosScratch.clear()
            for (u in activeOrderedUnits) preDisplacePosScratch[u.unitId] = u.position
        }
        PostArrivalSoftHullRelaxation.relaxStep(
            host = context.movementPlanning.movementHost,
            orderedUnits = context.movementPlanning.contacts.movers(activeOrderedUnits),
            units = context.units,
            map = currentScenario.map,
            collisionMap = context.currentStepState.buildingTerrain?.collisionMap ?: currentScenario.map,
            hasBuildingTerrain = context.currentStepState.buildingTerrain != null,
            spatialIndex = context.movementPlanning.contacts.index,
            translations = context.movementPlanning.contacts.translations(candidate),
            delta = step.delta,
        ) { relocated ->
            if (activePz != null) {
                val prevPos = preDisplacePosScratch[relocated.unitId] ?: relocated.position
                PlayableZoneRuntime.enforceHardBoundary(relocated, currentScenario.map, prevPos, context.spatialIndex)
            }
            context.spatialIndex.relocate(relocated)
            if (relocated.attachmentIds.isNotEmpty()) {
                for (cid in relocated.attachmentIds.values) {
                    val child = context.units[cid] ?: continue
                    val slot = child.attachment?.slot ?: continue
                    UnitAttachments.synchronize(relocated, child, slot, currentScenario.map, context.currentStepState)
                    context.spatialIndex.relocate(child)
                }
            }
            candidate.state.landingOccupancy.update(relocated)
            context.combat.expandStepOwnerBounds(relocated.ownerPlayerId, relocated.position)
        }
        context.movementPlanning.contacts.end()
        if (activePz != null) preDisplacePosScratch.clear()
        val unitPlanNanos = loopTimers?.get(0) ?: 0L
        val unitAvoidNanos = loopTimers?.get(1) ?: 0L
        UnitAttachments.commissionSites(context.currentStepState, currentScenario)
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
        context.currentStepState.modBus?.settle(context, currentScenario, step)
        if (context.currentStepState.modBus != null) Transport.loadRequestedCargo(context.currentStepState, currentScenario)
        Transport.settleCarriers(context.currentStepState, currentScenario, step.delta)
        UnitAttachments.settleTeams(context.currentStepState, currentScenario)
        val work = context.buildingWork
        if (work.payments.isNotEmpty()) {
            val open = work.payments.filterKeys { key ->
                context.units[key]?.let { it.alive && !it.reclaimed && it.constructionProgress < 1f } == true
            }
            if (open.size != work.payments.size) context.buildingWork = work.withPayments(open)
        }
        context.missileTargets = context.missileTargets?.refresh(context.orderedUnits())
        if (evaluateGlobalMatchRules) {
            context.matchRules.evaluateStepRules(step.stepIndex, candidate.state.simulationTime + step.delta)
        }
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

    private fun refreshStepBoardingIndex() {
        boarders.clear()
        stepHasAnyLoadTask = false
        val slots = context.currentStepState.slots
        for (index in 0 until slots.limit) {
            val actor = slots[index] ?: continue
            if (!actor.alive || actor.carriedBy != null) continue
            val tasks = actor.tasks
            if (tasks.isEmpty()) continue
            for (i in 0 until tasks.size) {
                val task = tasks[i]
                if (task.kind != UnitTaskKind.LOAD_INTO && task.kind != UnitTaskKind.LOAD_UP) continue
                val targetId = task.targetUnitId ?: continue
                stepHasAnyLoadTask = true
                context.units[targetId]?.let { boarders.add(it, actor, slots) }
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
        val actorsTargetingUnit = boarders[unit, context.currentStepState.slots]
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
        if (unit.ignoresContacts) return false
        val currentMap = context.currentScenario?.map
        if (currentMap != null && PlayableZoneRuntime.isUnitDormant(unit, context.units, currentMap)) return false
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
