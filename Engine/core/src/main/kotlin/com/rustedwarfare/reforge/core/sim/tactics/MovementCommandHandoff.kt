package com.rustedwarfare.reforge.core.sim.tactics
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.NautilusRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*

/**
 * Tactical/movement command application, point-march activation, queued move handoff,
 * factory rally handoff, and route repair extracted from [CommandDispatcher].
 */
internal class MovementCommandHandoff(
    private val context: SimulationContext,
    private val dispatcher: CommandDispatcher,
) {
    fun applyTacticalOrMoveAction(
        action: Action,
        unit: MutableUnit,
        currentScenario: Scenario,
        stepState: StepState,
        group: GroupMoveRequest?,
        cohortBatchToken: String? = null,
    ): ActionResult =
        when (action) {
            is PatrolAction -> {
                if (!action.target.x.isFinite() || !action.target.y.isFinite())
                    return dispatcher.reject(action, "invalid-target", "Target coordinates must be finite")
                if (action.formationTargetHeading != null && !action.formationTargetHeading.isFinite()) {
                    return dispatcher.reject(action, "invalid-heading", "Formation target heading must be finite")
                }
                if (action.append && unit.taskQueue.size >= 29) {
                    return dispatcher.reject(action, "queue-full", "Task queue is full")
                }
                val rawTask = UnitTask(
                    UnitTaskKind.PATROL,
                    action.actionId,
                    action.target,
                    atStep = action.atStep,
                    cohortEscort = action.cohortEscort,
                    formationTargetHeading = action.formationTargetHeading,
                )
                val queuedBehindPrior = action.append && unit.tasks.isNotEmpty()
                if (!queuedBehindPrior) {
                    if (!action.append) clearQueuedTaskGroupsForUnit(unit, stepState)
                    stepState.movePlanning.cancel(unit.unitId)
                    stepState.pendingFlowStart.remove(unit.unitId)
                    unit.attackCommand = null
                    unit.tacticalCombatTargetId = null
                    unit.lastAttackPathAttemptStep = null
                    unit.bomberApproach = null
                    unit.cancelRoute()
                }
                val task = stepState.cohortMissions.registerUnitTask(
                    unit = unit,
                    task = rawTask,
                    group = group,
                    cohortBatchId = cohortBatchToken ?: action.cohortBatchId,
                    batchAppend = action.append,
                    queuedBehindPrior = queuedBehindPrior,
                    state = stepState,
                )
                if (group != null) stepState.queuedTaskGroups[task.actionId] = group
                unit.taskQueue = (if (action.append) unit.taskQueue else UnitTaskQueue()).append(task)
                ActionResult.Accepted(action.actionId)
            }
            is RallyWaitAction -> {
                val mapW = currentScenario.map.widthTiles.toDouble() * currentScenario.map.tileWidth
                val mapH = currentScenario.map.heightTiles.toDouble() * currentScenario.map.tileHeight
                if (!action.target.x.isFinite() || !action.target.y.isFinite() ||
                    !MapBounds.contains(mapW, mapH, action.target, 0.0)
                ) {
                    return dispatcher.reject(action, "invalid-target", "Rally target must be finite and within the map")
                }
                if (UnitLocomotion.movement(unit).moveSpeed <= 0.0) {
                    return dispatcher.reject(action, "immobile-unit", "Unit cannot move")
                }
                if (action.timeoutSteps != null && action.timeoutSteps <= 0L) {
                    return dispatcher.reject(action, "invalid-rally-timeout", "Rally timeout must be positive")
                }
                if (action.append && unit.taskQueue.size >= 29) {
                    return dispatcher.reject(action, "queue-full", "Task queue is full")
                }
                val isQueuedAppend = action.append && unit.tasks.isNotEmpty()
                val rawTask = UnitTask(
                    kind = UnitTaskKind.RALLY_WAIT,
                    actionId = action.actionId,
                    target = action.target,
                    atStep = action.atStep,
                    cohortEscort = action.cohortEscort,
                    queuedPendingStart = isQueuedAppend,
                    rallyTier = action.tier,
                    rallyTimeoutSteps = action.timeoutSteps,
                )
                if (!isQueuedAppend) {
                    clearQueuedTaskGroupsForUnit(unit, stepState)
                    stepState.movePlanning.cancel(unit.unitId)
                    stepState.pendingFlowStart.remove(unit.unitId)
                    unit.attackCommand = null
                    unit.tacticalCombatTargetId = null
                    unit.lastAttackPathAttemptStep = null
                    unit.bomberApproach = null
                    unit.cancelRoute()
                }
                val task = stepState.cohortMissions.registerUnitTask(
                    unit = unit,
                    task = rawTask,
                    group = group,
                    cohortBatchId = cohortBatchToken ?: action.cohortBatchId,
                    batchAppend = action.append,
                    queuedBehindPrior = isQueuedAppend,
                    state = stepState,
                )
                if (group != null) stepState.queuedTaskGroups[task.actionId] = group
                unit.taskQueue = (if (isQueuedAppend) unit.taskQueue else UnitTaskQueue()).append(task)
                ActionResult.Accepted(action.actionId)
            }
            is GuardAction -> {
                val mapW = currentScenario.map.widthTiles.toDouble() * currentScenario.map.tileWidth
                val mapH = currentScenario.map.heightTiles.toDouble() * currentScenario.map.tileHeight
                dispatcher.validateGuard(action, unit, currentScenario, mapW, mapH)?.let {
                    return dispatcher.reject(action, it.code, it.message)
                }
                val task = UnitTask(
                    kind = UnitTaskKind.GUARD,
                    actionId = action.actionId,
                    target = action.target,
                    targetUnitId = action.targetUnitId,
                    atStep = action.atStep,
                    cohortEscort = action.cohortEscort,
                )
                if (!action.append || unit.tasks.isEmpty()) {
                    if (!action.append) clearQueuedTaskGroupsForUnit(unit, stepState)
                    stepState.movePlanning.cancel(unit.unitId)
                    stepState.pendingFlowStart.remove(unit.unitId)
                    unit.attackCommand = null
                    unit.tacticalCombatTargetId = null
                    unit.lastAttackPathAttemptStep = null
                    unit.bomberApproach = null
                    unit.cancelRoute()
                }
                unit.taskQueue = (if (action.append) unit.taskQueue else UnitTaskQueue()).append(task)
                ActionResult.Accepted(action.actionId)
            }
            is AttackAction -> {
                dispatcher.validateAttack(action, unit)?.let { return dispatcher.reject(action, it.code, it.message) }
                if (action.append && unit.tasks.isNotEmpty()) {
                    val task = UnitTask(
                        UnitTaskKind.ATTACK,
                        action.actionId,
                        targetUnitId = action.targetUnitId,
                        atStep = action.atStep,
                        queuedPendingStart = true,
                    )
                    unit.taskQueue = unit.taskQueue.append(task)
                    ActionResult.Accepted(action.actionId)
                } else {
                    clearQueuedTaskGroupsForUnit(unit, stepState)
                    val task = UnitTask(UnitTaskKind.ATTACK, action.actionId, targetUnitId = action.targetUnitId, atStep = action.atStep)
                    stepState.movePlanning.cancel(unit.unitId)
                    stepState.pendingFlowStart.remove(unit.unitId)
                    unit.cancelRoute()
                    unit.taskQueue = UnitTaskQueue().append(task)
                    unit.attackCommand = ManualAttackCommand(action.targetUnitId, action.actionId, action.atStep)
                    unit.tacticalCombatTargetId = null
                    unit.bomberApproach = null
                    unit.lastAttackPathAttemptStep = null
                    ActionResult.Accepted(action.actionId, listOf(Event("attack-started", unit.unitId)))
                }
            }
            is SelectAction -> {
                if (!context.matchRules.isVisibleTo(action.actorPlayerId, unit.position, unit.nativeTransportPlacement))
                    return dispatcher.reject(action, "not-visible", "Unit is outside the player's current vision")
                ActionResult.Accepted(action.actionId)
            }
            is StopAction -> {
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                clearQueuedTaskGroupsForUnit(unit, stepState)
                unit.attackCommand = null
                unit.tacticalCombatTargetId = null
                unit.lastAttackPathAttemptStep = null
                unit.bomberApproach = null
                unit.taskQueue = UnitTaskQueue()
                unit.clearWeaponTargets()
                unit.cancelRoute(clearRequested = true)
                ActionResult.Accepted(action.actionId, listOf(Event("movement-cancelled", unit.unitId)))
            }
            is HoldPositionAction -> {
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                clearQueuedTaskGroupsForUnit(unit, stepState)
                unit.attackCommand = null
                unit.tacticalCombatTargetId = null
                unit.lastAttackPathAttemptStep = null
                unit.bomberApproach = null
                unit.taskQueue = UnitTaskQueue()
                unit.cancelRoute(clearRequested = true)
                unit.holdPosition = true
                ActionResult.Accepted(action.actionId, listOf(Event("hold-position-enabled", unit.unitId)))
            }
            is MoveAction, is AttackMoveAction -> {
                val target = if (action is MoveAction) action.target else (action as AttackMoveAction).target
                val append = if (action is MoveAction) action.append else (action as AttackMoveAction).append
                val cohortEscort = if (action is MoveAction) action.cohortEscort else (action as AttackMoveAction).cohortEscort
                val kind = if (action is MoveAction) UnitTaskKind.MOVE else UnitTaskKind.ATTACK_MOVE
                if (!target.x.isFinite() || !target.y.isFinite()) {
                    return dispatcher.reject(action, "invalid-target", "Target coordinates must be finite")
                }
                if (!MapBounds.contains(
                        currentScenario.map.widthTiles.toDouble() * currentScenario.map.tileWidth,
                        currentScenario.map.heightTiles.toDouble() * currentScenario.map.tileHeight,
                        target,
                        0.0,
                    )
                ) return dispatcher.reject(action, "invalid-target", "Target is outside the map")
                if (UnitLocomotion.movement(unit).moveSpeed <= 0.0)
                    return dispatcher.reject(action, "immobile-unit", "Unit cannot move")
                if (append && unit.taskQueue.size >= 29)
                    return dispatcher.reject(action, "queue-full", "Task queue is full")
                val isQueuedAppend = append && unit.tasks.isNotEmpty()
                val batchId = if (action is MoveAction) action.cohortBatchId else (action as AttackMoveAction).cohortBatchId
                val formationHeading = if (action is MoveAction) action.formationTargetHeading else (action as AttackMoveAction).formationTargetHeading
                val rawTask = UnitTask(
                    kind = kind,
                    actionId = action.actionId,
                    target = target,
                    atStep = action.atStep,
                    cohortEscort = cohortEscort,
                    queuedPendingStart = isQueuedAppend,
                    formationTargetHeading = formationHeading,
                )
                if (isQueuedAppend) {
                    val task = stepState.cohortMissions.registerUnitTask(
                        unit = unit,
                        task = rawTask,
                        group = group,
                        cohortBatchId = cohortBatchToken ?: batchId,
                        batchAppend = append,
                        queuedBehindPrior = true,
                        state = stepState,
                    )
                    if (group != null) stepState.queuedTaskGroups[task.actionId] = group
                    unit.taskQueue = unit.taskQueue.append(task)
                } else {
                    clearQueuedTaskGroupsForUnit(unit, stepState)
                    val task = stepState.cohortMissions.registerUnitTask(
                        unit = unit,
                        task = rawTask,
                        group = group,
                        cohortBatchId = cohortBatchToken ?: batchId,
                        batchAppend = append,
                        queuedBehindPrior = false,
                        state = stepState,
                    )
                    if (group != null && kind == UnitTaskKind.ATTACK_MOVE) {
                        stepState.queuedTaskGroups[task.actionId] = group
                    }
                    unit.taskQueue = UnitTaskQueue().append(task)
                    activatePointMarchTask(unit, task, currentScenario, stepState, groupOverride = group, emitOptimisticSteer = true)
                }
                ActionResult.Accepted(action.actionId)
            }
            else -> error("Unexpected tactical/move action: $action")
        }

    fun activatePointMarchTask(
        unit: MutableUnit,
        task: UnitTask,
        currentScenario: Scenario,
        stepState: StepState,
        groupOverride: GroupMoveRequest? = stepState.queuedTaskGroups[task.actionId],
        emitOptimisticSteer: Boolean = true,
    ) {
        val target = checkNotNull(task.target)
        unit.attackCommand = null
        unit.tacticalCombatTargetId = null
        unit.lastAttackPathAttemptStep = null
        unit.bomberApproach = null
        unit.amphibiousState?.takeIf { it.terrainPausedMove }?.let {
            unit.amphibiousState = it.copy(terrainPausedMove = false)
        }
        unit.pauseRoute()
        unit.updateNavigation { it.withMoveArrival(null) }
        val optMovement = UnitLocomotion.movement(unit)
        val optShape = unit.definition.movementCollision
        if (emitOptimisticSteer && optMovement.type != MovementType.NONE && unit.birthRemaining <= 0f &&
            (optShape is MovementCollisionShape.Circle || unit.definition.hardCoreCollision is MovementCollisionShape.Circle)
        ) {
            val dx = target.x - unit.position.x
            val dy = target.y - unit.position.y
            val dist = kotlin.math.hypot(dx, dy)
            if (dist > 1e-4) {
                val optMap = currentScenario.map
                val startCol = MapBounds.cell(unit.position.x, optMap.tileWidth, optMap.widthTiles)
                val startRow = MapBounds.cell(unit.position.y, optMap.tileHeight, optMap.heightTiles)
                val goalCol = MapBounds.cell(target.x, optMap.tileWidth, optMap.widthTiles)
                val goalRow = MapBounds.cell(target.y, optMap.tileHeight, optMap.heightTiles)
                val sharedOptTerrain = if (optMovement.type == MovementType.AIR) null
                else context.sharedFlowTerrainFor(unit.ownerPlayerId, optMap, optMovement.type)
                val targetReachable = if (sharedOptTerrain == null) true
                else if (sharedOptTerrain.isCellConnected(startCol, startRow, goalCol, goalRow)) true
                else if (context.buildingKnowledge[unit.ownerPlayerId]?.cells?.isNotEmpty() == true) {
                    val unitOptTerrain = context.planningTerrainFor(unit, optMap)
                    unitOptTerrain !== sharedOptTerrain && unitOptTerrain.isCellConnected(startCol, startRow, goalCol, goalRow)
                } else false
                if (targetReachable) {
                    val probeDist = minOf(dist, minOf(optMap.tileWidth, optMap.tileHeight).toDouble())
                    val probe = Position(unit.position.x + dx / dist * probeDist, unit.position.y + dy / dist * probeDist)
                    if (sharedOptTerrain == null ||
                        PlanningSegmentClearance.allows(context.planningTerrainFor(unit, optMap), unit.position, probe, context.routeRadius(unit))
                    ) {
                        unit.updateNavigation { it.withOptimisticSteerTarget(target) }
                    }
                }
            }
        }
        stepState.pendingFlowStart.remove(unit.unitId)
        val group = groupOverride
        val effectiveMode = when {
            group != null && group.traversalMode == TraversalMode.COHORT_ESCORT -> TraversalMode.COHORT_ESCORT
            task.cohortEscort -> TraversalMode.COHORT_ESCORT
            else -> TraversalMode.INDEPENDENT
        }
        val syntheticMove = MoveAction(
            actionId = task.actionId,
            actorPlayerId = unit.ownerPlayerId,
            unitId = unit.unitId,
            target = target,
            world = context.world,
            atStep = task.atStep,
            cohortEscort = effectiveMode == TraversalMode.COHORT_ESCORT,
        )
        val flowDirectEligible = context.trafficSeparationEnabled &&
            group != null &&
            group.flowFieldEligible &&
            unit.birthRemaining <= 0f &&
            optMovement.type != MovementType.AIR &&
            optMovement.type != MovementType.NONE
        if (flowDirectEligible) {
            val mType = optMovement.type
            val ownTerrainR = maxOf(1.0, ChunkedFlowFieldAdapter.flowPassabilityRadius(unit, currentScenario.map.tileWidth, currentScenario.map.tileHeight))
            val sharedEscortR = if (effectiveMode == TraversalMode.COHORT_ESCORT) {
                group.sharedCorridorRadiusByMovement[mType]
            } else null
            val terrainR = if (sharedEscortR != null) maxOf(ownTerrainR, sharedEscortR) else ownTerrainR
            val maxGroupR = maxOf(
                terrainR,
                group.maxRadiusByMovement[mType] ?: terrainR,
            )
            val terrain = context.sharedFlowTerrainFor(unit.ownerPlayerId, currentScenario.map, mType)
            val uCol = MapBounds.cell(unit.position.x, currentScenario.map.tileWidth, currentScenario.map.widthTiles)
            val uRow = MapBounds.cell(unit.position.y, currentScenario.map.tileHeight, currentScenario.map.heightTiles)
            val gCol = MapBounds.cell(group.click.x, currentScenario.map.tileWidth, currentScenario.map.widthTiles)
            val gRow = MapBounds.cell(group.click.y, currentScenario.map.tileHeight, currentScenario.map.heightTiles)
            val isSlenderNonInPlace = isSlenderNonInPlaceHull(unit)
            val rectInOpenWater = !isSlenderNonInPlace ||
                terrain.clearanceField().clearanceRings(uCol, uRow) >= ChunkedFlowFieldAdapter.clearanceBandFor(terrain, terrainR)
            val srcComp = stepState.flowFields.resolveSourceComponent(terrain, terrainR, gCol, gRow, uCol, uRow)
            val flowField = if (rectInOpenWater) stepState.flowFields.ensureFieldForGroup(
                ownerId = unit.ownerPlayerId,
                movementType = mType,
                unitRadius = terrainR,
                maxGroupRadius = maxGroupR,
                terrain = terrain,
                goalWorld = group.click,
                stepIndex = context.stepIndex,
                sourceComponentId = srcComp,
            ) else null
            if (flowField != null && context.pathDiagnostics != null && stepState.flowFields.consumeInitialDiagnostic(flowField)) {
                context.pathDiagnostics?.add(
                    PathSearchSample(
                        task.actionId,
                        unit.unitId,
                        task.atStep,
                        context.knowledgeStores != null && context.knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE,
                        PathSearchOutcome.FOUND,
                        0L, 0L, 1L, 0L, 0L, 0L, 0L, 0L, 0L, 1,
                        reason = PathSearchReason.USER_MOVE,
                        executionStep = context.stepIndex,
                        searchTarget = flowField.effectiveGoalWorld,
                        searchStart = unit.position,
                    ),
                )
            }
            val existingLanding = unit.landingMember?.takeIf { it.group === group && !it.parked }
            val isFormationSlots = group.formationSlotsByUnit.isNotEmpty()
            val motionContract = if (isFormationSlots) {
                MotionContract.pointMove(target, traversalMode = effectiveMode)
            } else {
                MotionContract.sharedCluster(group.click, traversalMode = effectiveMode)
            }
            unit.updateNavigation {
                it.withLandingMember(existingLanding ?: LandingMember(group))
                    .withMotionContract(motionContract)
            }
            val goalBlocked = terrain.isBlocked(gCol, gRow)
            val immobilePocket = srcComp != 0 &&
                stepState.flowFields.isSingleCellImmobilePocket(terrain, terrainR, uCol, uRow)
            if (flowField == null || (goalBlocked && srcComp == 0) || immobilePocket) {
                stepState.movePlanning.enqueue(syntheticMove, selectionSize = group.members.size)
            } else {
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.add(unit.unitId)
            }
        } else if (group != null && unit.birthRemaining <= 0f && optMovement.type != MovementType.AIR) {
            val existingLanding = unit.landingMember?.takeIf { it.group === group && !it.parked }
            val isFormationSlots = group.formationSlotsByUnit.isNotEmpty()
            val motionContract = if (isFormationSlots) {
                MotionContract.pointMove(target, traversalMode = effectiveMode)
            } else {
                MotionContract.sharedCluster(group.click, traversalMode = effectiveMode)
            }
            unit.updateNavigation {
                it.withLandingMember(existingLanding ?: LandingMember(group))
                    .withMotionContract(motionContract)
            }
            stepState.movePlanning.enqueue(syntheticMove, selectionSize = group.members.size)
        } else if (group != null && effectiveMode == TraversalMode.COHORT_ESCORT && unit.birthRemaining <= 0f && optMovement.type == MovementType.AIR) {
            val existingLanding = unit.landingMember?.takeIf { it.group === group && !it.parked }
            unit.updateNavigation {
                it.withLandingMember(existingLanding ?: LandingMember(group))
                    .withMotionContract(MotionContract.pointMove(target, traversalMode = TraversalMode.COHORT_ESCORT))
            }
            stepState.movePlanning.enqueue(syntheticMove, selectionSize = 1)
        } else {
            unit.updateNavigation { it.withMotionContract(MotionContract.pointMove(target, traversalMode = effectiveMode)) }
            stepState.movePlanning.enqueue(syntheticMove, selectionSize = 1)
        }
    }

    fun clearQueuedTaskGroupsForUnit(unit: MutableUnit, stepState: StepState) {
        stepState.cohortMissions.onReplacementOrder(unit)
        if (stepState.queuedTaskGroups.isEmpty() || unit.tasks.isEmpty()) return
        for (t in unit.tasks) {
            stepState.queuedTaskGroups.remove(t.actionId)
        }
    }

    fun logicalRouteTarget(unit: MutableUnit, fallback: Position): Position {
        val task = unit.tasks.firstOrNull() ?: return fallback
        return when (task.kind) {
            UnitTaskKind.BUILD -> task.target ?: fallback
            UnitTaskKind.CONSTRUCT, UnitTaskKind.RECLAIM -> context.units[task.targetUnitId]?.position ?: fallback
            UnitTaskKind.ATTACK -> unit.attackCommand?.targetUnitId?.let { context.units[it]?.position } ?: fallback
            UnitTaskKind.ATTACK_MOVE -> unit.tacticalCombatTargetId?.let { context.units[it]?.position } ?: task.target ?: fallback
            UnitTaskKind.GUARD -> unit.tacticalCombatTargetId?.let { context.units[it]?.position }
                ?: task.targetUnitId?.let { context.units[it]?.position }
                ?: task.target
                ?: fallback
            UnitTaskKind.PATROL -> unit.primaryCombatTargetId?.let { context.units[it]?.position } ?: task.target ?: fallback
            UnitTaskKind.UNLOAD -> task.target ?: fallback
            else -> fallback
        }
    }

    fun onMotionArrivalCompleted(unit: MutableUnit, completedMoveId: String?) {
        val head = unit.tasks.firstOrNull() ?: return
        if (head.kind == UnitTaskKind.MOVE ||
            (head.kind == UnitTaskKind.ATTACK_MOVE && unit.tacticalCombatTargetId == null &&
                (completedMoveId == null || completedMoveId == head.actionId)) ||
            (completedMoveId != null && head.actionId == completedMoveId && head.motionContract?.goal?.completesOnCapture == true)
        ) {
            if (unit.definition.builder != null &&
                head.kind == UnitTaskKind.MOVE &&
                !head.factoryExit &&
                !head.actionId.startsWith("bp-yield:") &&
                unit.tasks.size == 1 &&
                unit.autoRecruitCooldownUntilStep >= 0L
            ) {
                unit.autoRecruitCooldownUntilStep = maxOf(
                    unit.autoRecruitCooldownUntilStep,
                    context.currentRecordingStepIndex + BlueprintWorkScheduler.MANUAL_WITHDRAW_COOLDOWN_STEPS,
                )
            }
            FormationHoldCoordinator.recordOnTaskComplete(context.currentStepState.cohortMissions, unit, head)
            context.currentStepState.queuedTaskGroups.remove(head.actionId)
            unit.taskQueue = unit.taskQueue.pop()
        }
    }

    fun cancelBoardedMove(unitId: String) {
        val stepState = context.currentStepState
        val planning = stepState.movePlanning
        val removedFlow = stepState.pendingFlowStart.remove(unitId)
        if (!planning.pending(unitId) && !removedFlow) return
        planning.cancel(unitId)
        val passenger = context.units.getValue(unitId)
        if (passenger.tasks.firstOrNull()?.kind?.isPointMarch == true) passenger.taskQueue = passenger.taskQueue.pop()
    }

    fun advanceUnitQueuedMoveHandoff(
        unit: MutableUnit,
        currentScenario: Scenario,
        step: Step,
        candidate: CandidateStep,
        loopTimers: LongArray?,
    ) {
        val head = unit.headTask
        val nextTask = unit.secondTask
        if (head?.factoryExit == true &&
            nextTask != null && nextTask.kind.isPointMarch && nextTask.startsAfterFactoryExit &&
            unit.definition.movement.type != MovementType.NONE &&
            unit.birthRemaining == 0f &&
            hasClearedProducerFootprint(unit, currentScenario.map)
        ) {
            unit.taskQueue = unit.taskQueue.pop()
            val planT0 = if (loopTimers != null) System.nanoTime() else 0L
            startFactoryRallyHandoff(unit, nextTask, currentScenario.map, step.stepIndex, candidate)
            if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
            if (unit.headTask === nextTask && unit.moveTarget == null && !candidate.state.movePlanning.hasPendingTactical(unit.unitId)) {
                candidate.state.queuedTaskGroups.remove(nextTask.actionId)
                unit.taskQueue = unit.taskQueue.pop()
            }
        } else {
            if (unit.moveTarget == null && head?.factoryExit == true && unit.birthRemaining == 0f)
                unit.taskQueue = unit.taskQueue.pop()
            val queuedMove = unit.headTask?.takeIf {
                it.kind.isPointMarch && (it.kind != UnitTaskKind.ATTACK_MOVE || unit.tacticalCombatTargetId == null)
            }
            if (queuedMove != null &&
                unit.definition.movement.type != MovementType.NONE &&
                unit.moveTarget == null &&
                !candidate.state.movePlanning.pending(unit.unitId) &&
                unit.unitId !in candidate.state.pendingFlowStart
            ) {
                if (queuedMove.queuedPendingStart) {
                    val activated = queuedMove.copy(queuedPendingStart = false)
                    unit.taskQueue = unit.taskQueue.replaceHead(activated)
                    val savedGroup = if (activated.kind == UnitTaskKind.MOVE) {
                        candidate.state.queuedTaskGroups.remove(activated.actionId)
                    } else {
                        candidate.state.queuedTaskGroups[activated.actionId]
                    }
                    activatePointMarchTask(
                        unit,
                        activated,
                        currentScenario,
                        candidate.state,
                        groupOverride = savedGroup,
                        emitOptimisticSteer = true,
                    )
                } else if (
                    queuedMove.startsAfterFactoryExit && unit.birthRemaining == 0f ||
                    unit.definition.groundHeight != null ||
                    NautilusRules.supports(unit.definition)
                ) {
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    if (queuedMove.startsAfterFactoryExit) {
                        startFactoryRallyHandoff(unit, queuedMove, currentScenario.map, step.stepIndex, candidate)
                    } else {
                        val qTarget = checkNotNull(queuedMove.target)
                        val qMode = if (queuedMove.cohortEscort) TraversalMode.COHORT_ESCORT else TraversalMode.INDEPENDENT
                        val qContract = queuedMove.motionContract ?: MotionContract.pointMove(
                            target = qTarget,
                            allowShortReverse = !queuedMove.factoryExit,
                            gatheringTarget = if (queuedMove.factoryExit) null else qTarget,
                            traversalMode = qMode,
                        )
                        unit.updateNavigation {
                            it.bindCommandTarget(
                                target = qTarget,
                                originMoveId = queuedMove.actionId,
                                originAtStep = queuedMove.atStep,
                                contract = qContract,
                            )
                        }
                        resumeProductionRoute(unit, currentScenario.map, step.stepIndex)
                    }
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                    if (unit.headTask === queuedMove && unit.moveTarget == null && !candidate.state.movePlanning.hasPendingTactical(unit.unitId) && queuedMove.startsAfterFactoryExit) {
                        candidate.state.queuedTaskGroups.remove(queuedMove.actionId)
                        unit.taskQueue = unit.taskQueue.pop()
                    }
                }
            }
        }
    }

    private fun hasClearedProducerFootprint(unit: MutableUnit, map: MapDefinition): Boolean {
        if (unit.definition.movement.type == MovementType.AIR) return true
        val producerId = unit.productionOrigin?.producerId ?: return true
        val producer = context.units[producerId] ?: return true
        if (!producer.alive) return true
        return !BuildingOverlapEscape.overlapsProducerFootprint(map, context.buildingTerrain, unit, producer)
    }

    private fun factoryRallyGroupFor(
        state: StepState,
        producerKey: String,
        ownerPlayerId: String,
        rally: Position,
        movementType: MovementType,
        radius: Double,
    ): GroupMoveRequest {
        val existing = state.factoryRallyGroups[producerKey]
        if (existing != null && existing.actor == ownerPlayerId && existing.click == rally) {
            return existing
        }
        val maxRadii = mutableMapOf(movementType to radius)
        state.units[producerKey]?.definition?.production?.unitTypeIds?.forEach { typeId ->
            val def = context.currentScenario?.unitDefinitions?.get(typeId) ?: return@forEach
            val mt = def.movement.type
            val r = def.movementCollision.boundingRadius
            val prev = maxRadii[mt]
            if (prev == null || r > prev) maxRadii[mt] = r
        }
        val created = GroupMoveRequest(
            world = context.world,
            completedStep = state.stepIndex,
            actor = ownerPlayerId,
            click = rally,
            members = emptySet(),
            maxRadiusByMovement = maxRadii,
            dynamicCluster = true,
            noParkingCorridor = null,
        )
        state.factoryRallyGroups[producerKey] = created
        return created
    }

    private fun startFactoryRallyHandoff(
        unit: MutableUnit,
        rallyTask: UnitTask,
        map: MapDefinition,
        executionStep: Long,
        candidate: CandidateStep,
    ) {
        val rally = checkNotNull(rallyTask.target)
        val movement = UnitLocomotion.movement(unit)
        if (movement.type == MovementType.NONE) return
        if (movement.type == MovementType.AIR) {
            val airContract = MotionContract.pointMove(
                target = rally,
                allowShortReverse = false,
                allowAirRallyRing = true,
            )
            unit.updateNavigation {
                it.bindCommandTarget(
                    target = rally,
                    originMoveId = rallyTask.actionId,
                    originAtStep = rallyTask.atStep,
                    contract = airContract,
                    landingMember = null,
                )
            }
            unit.adoptRoute(
                listOf(rally),
                logicalRouteTarget(unit, rally),
                context.plannedKnowledgeRevision(unit),
                context.plannedBuildingRevision(unit),
            )
            return
        }
        val producerKey = unit.productionOrigin?.producerId ?: "${unit.ownerPlayerId}:rally"
        val terrainR = maxOf(1.0, ChunkedFlowFieldAdapter.flowPassabilityRadius(unit, map.tileWidth, map.tileHeight))
        val rallyGroup = factoryRallyGroupFor(
            state = candidate.state,
            producerKey = producerKey,
            ownerPlayerId = unit.ownerPlayerId,
            rally = rally,
            movementType = movement.type,
            radius = terrainR,
        )
        val terrain = context.planningTerrainFor(unit, map, movement.type)
        val uCol = MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles)
        val uRow = MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles)
        val gCol = MapBounds.cell(rally.x, map.tileWidth, map.widthTiles)
        val gRow = MapBounds.cell(rally.y, map.tileHeight, map.heightTiles)
        val isSlenderNonInPlace = isSlenderNonInPlaceHull(unit)
        val rectInOpenWater = !isSlenderNonInPlace ||
            terrain.clearanceField().clearanceRings(uCol, uRow) >= ChunkedFlowFieldAdapter.clearanceBandFor(terrain, terrainR)
        val srcComp = candidate.state.flowFields.resolveSourceComponent(terrain, terrainR, gCol, gRow, uCol, uRow)
        val maxGroupR = maxOf(terrainR, rallyGroup.maxRadiusByMovement[movement.type] ?: terrainR)
        val flowField = if (context.trafficSeparationEnabled && rectInOpenWater) {
            candidate.state.flowFields.ensureFieldForGroup(
                ownerId = unit.ownerPlayerId,
                movementType = movement.type,
                unitRadius = terrainR,
                maxGroupRadius = maxGroupR,
                terrain = terrain,
                goalWorld = rally,
                stepIndex = executionStep,
                sourceComponentId = srcComp,
            )
        } else null
        val goalBlocked = terrain.isBlocked(gCol, gRow)
        val immobilePocket = srcComp != 0 &&
            candidate.state.flowFields.isSingleCellImmobilePocket(terrain, terrainR, uCol, uRow)
        val rallyContract = MotionContract.sharedCluster(rally)
        if (flowField != null && !goalBlocked && srcComp == 0 && !immobilePocket) {
            val effectiveTarget = flowField.effectiveGoalWorld
            unit.updateNavigation {
                it.bindCommandTarget(
                    target = effectiveTarget,
                    originMoveId = rallyTask.actionId,
                    originAtStep = rallyTask.atStep,
                    contract = rallyContract,
                    landingMember = LandingMember(rallyGroup),
                )
            }
            unit.adoptRoute(
                listOf(effectiveTarget),
                logicalRouteTarget(unit, rally),
                context.plannedKnowledgeRevision(unit),
                context.plannedBuildingRevision(unit),
            )
            candidate.state.landingOccupancy.update(unit)
            return
        }
        unit.updateNavigation {
            it.bindCommandTarget(
                target = rally,
                originMoveId = rallyTask.actionId,
                originAtStep = rallyTask.atStep,
                contract = rallyContract,
                landingMember = LandingMember(rallyGroup),
            )
        }
        resumeProductionRoute(unit, map, executionStep)
        candidate.state.landingOccupancy.update(unit)
    }

    fun resumeProductionRoute(unit: MutableUnit, map: MapDefinition, executionStep: Long) {
        val target = unit.moveTarget ?: return
        if (unit.originMoveId?.startsWith("production-exit:") == true &&
            unit.landingMember?.group?.noParkingCorridor != null &&
            unit.pathPoints.size >= 2 &&
            unit.pathPoints.first() != target
        ) {
            val doorExit = unit.pathPoints.first()
            val res = context.resolveBudgetedTacticalRoute(
                unit = unit,
                map = map,
                actionId = checkNotNull(unit.originMoveId),
                atStep = unit.originAtStep,
                target = target,
                reason = PathSearchReason.ROUTE_REPAIR,
                executionStep = executionStep,
                start = doorExit,
                isRepair = true,
                preservedPrefix = listOf(doorExit),
                mustCompleteInStep = map.widthTiles.toLong() * map.heightTiles.toLong() <= 16_384L,
                unreachablePolicy = TacticalUnreachablePolicy.SILENT_IGNORE,
            )
            when (res) {
                is TacticalRouteResolution.Ready -> if (res.points.isNotEmpty()) {
                    unit.adoptRoute(
                        res.points,
                        logicalRouteTarget(unit, target),
                        context.plannedKnowledgeRevision(unit),
                        context.plannedBuildingRevision(unit),
                    )
                }
                is TacticalRouteResolution.Unreachable -> {
                    // Outer fan slot lies across impassable terrain/water: fall back safely to the
                    // pre-verified passable doorway exit instead of keeping a barrier-crossing chord.
                    unit.updateNavigation { it.withMoveTarget(doorExit) }
                    unit.adoptRoute(
                        listOf(doorExit),
                        logicalRouteTarget(unit, doorExit),
                        context.plannedKnowledgeRevision(unit),
                        context.plannedBuildingRevision(unit),
                    )
                }
                TacticalRouteResolution.Pending -> Unit
            }
            return
        }
        val res = context.resolveBudgetedTacticalRoute(
            unit = unit,
            map = map,
            actionId = checkNotNull(unit.originMoveId),
            atStep = unit.originAtStep,
            target = target,
            reason = PathSearchReason.ROUTE_REPAIR,
            executionStep = executionStep,
            isRepair = true,
            mustCompleteInStep = map.widthTiles.toLong() * map.heightTiles.toLong() <= 16_384L,
        )
        if (unit.attackCommand != null) unit.lastAttackPathAttemptStep = executionStep
        when (res) {
            TacticalRouteResolution.Pending -> {
                if (!FactoryExit.isNativeSeaDeparture(unit)) {
                    // Clear pathPoints while suspended so updateUnit stays stationary until the route finishes,
                    // while preserving moveTarget/originMoveId/motionContract.
                    unit.updateNavigation { it.copy(pathPoints = emptyList()) }
                }
            }
            is TacticalRouteResolution.Unreachable -> {
                if (FactoryExit.isNativeSeaDeparture(unit)) return
                val head = unit.tasks.firstOrNull()
                val hk = head?.kind
                val isActivePointMarch = hk?.isPointMarch == true && unit.tacticalCombatTargetId == null
                val pauseAmphibious = isActivePointMarch && unit.amphibiousState != null
                unit.cancelRoute()
                if (isActivePointMarch && !pauseAmphibious && !head.factoryExit &&
                    (unit.tasks.size > 1 || hk == UnitTaskKind.ATTACK_MOVE)
                ) {
                    context.currentStepState.queuedTaskGroups.remove(head.actionId)
                    unit.taskQueue = unit.taskQueue.pop()
                }
                context.pendingEvents += Event("movement-cancelled", unit.unitId)
                context.pendingEvents += Event("path-unreachable", unit.unitId)
            }
            is TacticalRouteResolution.Ready -> {
                unit.adoptRoute(
                    res.points,
                    logicalRouteTarget(unit, checkNotNull(unit.moveTarget)),
                    context.plannedKnowledgeRevision(unit),
                    context.plannedBuildingRevision(unit),
                )
            }
        }
    }

    internal fun preValidateCohortBatchUnit(
        action: Action,
        actor: Player,
        append: Boolean,
        includeScheduled: Boolean = true,
    ): SimulationError? {
        val unit = when (val access = dispatcher.resolveCommandActor(action, actor)) {
            is CommandDispatcher.CommandActor.Available -> access.unit
            is CommandDispatcher.CommandActor.Denied -> return access.error
        }
        if (!unit.alive) return SimulationError("inactive-unit", "Unit is not active")
        if (unit.carriedBy != null) return SimulationError("unit-unavailable", "Unit is not available")
        if (unit.attachment != null) return SimulationError("attached-unit", "Use the chassis to control its slot")
        if (unit.definition.movement.type == MovementType.NONE || UnitLocomotion.movement(unit).moveSpeed <= 0.0) {
            return SimulationError("immobile-unit", "Unit cannot move")
        }
        if (append) {
            var depth = unit.taskQueue.size
            val targetStep = action.atStep
            if (includeScheduled && targetStep != null) {
                for (sched in context.currentStepState.scheduledActions) {
                    if (sched.unitId != action.unitId) continue
                    val schedStep = sched.atStep ?: continue
                    if (schedStep > targetStep) continue
                    depth = when (sched) {
                        is StopAction -> 0
                        is MoveAction -> if (sched.append) depth + 1 else 1
                        is AttackMoveAction -> if (sched.append) depth + 1 else 1
                        is PatrolAction -> if (sched.append) depth + 1 else 1
                        is RallyWaitAction -> if (sched.append) depth + 1 else 1
                        is GuardAction -> if (sched.append) depth + 1 else 1
                        is AttackAction -> if (sched.append) depth + 1 else 1
                        is BuildAction -> if (sched.append) depth + 1 else 1
                        is RepairUnitAction -> if (sched.append) depth + 1 else 1
                        is ReclaimUnitAction -> if (sched.append) depth + 1 else 1
                        is LoadAction -> if (sched.append) depth + 1 else 1
                        else -> depth
                    }
                }
            }
            if (depth >= 29) return SimulationError("queue-full", "Task queue is full")
        }
        return null
    }

    internal fun preValidateScheduledCohortBatch(batchActions: List<Action>, scenario: Scenario): SimulationError? {
        if (batchActions.isEmpty()) return null
        if (context.matchRules.isMatchFinished) return SimulationError("match-finished", "Match has already finished")
        val firstActorId = batchActions[0].actorPlayerId
        if (context.matchRules.isPlayerEliminated(firstActorId)) return SimulationError("player-eliminated", "Player has been eliminated")
        val actor = scenario.players.firstOrNull { it.playerId == firstActorId }
            ?: return SimulationError("unknown-actor", "Actor is not a declared player")
        for (i in 0 until batchActions.size) {
            val act = batchActions[i]
            val append = when (act) {
                is MoveAction -> act.append
                is AttackMoveAction -> act.append
                is PatrolAction -> act.append
                is RallyWaitAction -> act.append
                else -> false
            }
            preValidateCohortBatchUnit(act, actor, append, includeScheduled = false)?.let { return it }
        }
        return null
    }

    private fun isSlenderNonInPlaceHull(unit: MutableUnit): Boolean =
        unit.definition.movementCollision is MovementCollisionShape.Rectangle &&
            (unit.definition.hardCoreCollision !is MovementCollisionShape.Circle ||
                unit.definition.movement.effectiveLinearThrottle)
}
