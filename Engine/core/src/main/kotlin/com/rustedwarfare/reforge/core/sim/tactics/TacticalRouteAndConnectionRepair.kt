package com.rustedwarfare.reforge.core.sim.tactics
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Budgeted tactical route resolution, knowledge replanning, connection repair, stall recovery,
 * and route-continuation pre-checking extracted from [MovementPlanningCoordinator].
 */
internal class TacticalRouteAndConnectionRepair(
    private val context: SimulationContext,
    private val terrains: AuthorizedTerrainCacheCoordinator,
) {
    internal var activeStepPlanningBudget: PathWorkBudget? = null
    internal var activeStepPlanningSlices: MutableList<PlanningWorkSlice>? = null

    internal fun resolveBudgetedTacticalRoute(
        unit: MutableUnit,
        map: MapDefinition,
        actionId: String,
        atStep: Long?,
        target: Position,
        reason: PathSearchReason,
        executionStep: Long,
        start: Position = unit.position,
        targetRange: Double = 0.0,
        occupancy: RouteOccupancy? = null,
        occupantIds: List<String> = emptyList(),
        isRepair: Boolean = false,
        preservedPrefix: List<Position> = emptyList(),
        preservedSuffix: List<Position> = emptyList(),
        fallbackFullTarget: Position? = null,
        budgetOverride: PathWorkBudget? = null,
        mustCompleteInStep: Boolean = false,
        unreachablePolicy: TacticalUnreachablePolicy = TacticalUnreachablePolicy.CANCEL_ROUTE,
    ): TacticalRouteResolution {
        val samples = context.pathDiagnostics
        val collectDiagnostics = samples != null
        val prepStart = if (collectDiagnostics) System.nanoTime() else 0L
        val terrain = terrains.planningTerrainFor(unit, map)
        val queriedStart = Transport.queryPosition(unit, map, start)
        val radius = terrains.routeRadius(unit)
        val mask = map.playableZoneMask
        if (mask != null && !mask.isFullOpen && UnitLocomotion.movement(unit).type == MovementType.AIR) {
            val airRadius = maxOf(radius, PlayableZoneRuntime.effectiveBoundaryRadius(unit))
            val airPoints = PlayableZoneAirRouter.routeAirPath(queriedStart, target, airRadius, map)
            return if (airPoints != null) {
                TacticalRouteResolution.Ready(
                    points = airPoints,
                    preparationNanos = 0L,
                    searchNanos = 0L,
                    counters = null,
                    preservedPrefixCount = 0,
                )
            } else {
                TacticalRouteResolution.Unreachable(
                    preparationNanos = 0L,
                    searchNanos = 0L,
                    counters = null,
                )
            }
        }
        val hull = HullRoute.forUnit(unit, map)
        val prepNanos = if (collectDiagnostics) (System.nanoTime() - prepStart).coerceAtLeast(0L) else 0L

        val stepBudget = activeStepPlanningBudget
        val budget = when {
            mustCompleteInStep -> PathWorkBudget(Int.MAX_VALUE)
            budgetOverride != null -> budgetOverride
            stepBudget != null -> stepBudget
            else -> PathWorkBudget(context.movePlanningBudgetPerStep)
        }
        val usedBefore = budget.used
        val slices = if (mustCompleteInStep) null else activeStepPlanningSlices
        val request = TacticalRouteRequest(
            unitId = unit.unitId,
            actionId = actionId,
            atStep = atStep,
            start = queriedStart,
            target = target,
            radius = radius,
            targetRange = targetRange,
            terrain = terrain,
            hull = hull,
            occupancy = occupancy,
            occupantIds = occupantIds,
            reason = reason,
            isRepair = isRepair,
            collectDiagnostics = collectDiagnostics,
            inputPreparationNanos = prepNanos,
            preservedPrefix = preservedPrefix,
            preservedSuffix = preservedSuffix,
            fallbackFullTarget = fallbackFullTarget,
            isCircleShape = unit.definition.movementCollision is MovementCollisionShape.Circle,
            unreachablePolicy = unreachablePolicy,
        )
        val resolution = context.currentStepState.movePlanning.resolveTactical(request, context.pathPolicy, budget, slices)
        if (mustCompleteInStep && stepBudget != null) {
            val deltaUsed = (budget.used - usedBefore).coerceAtLeast(0)
            if (deltaUsed > 0 && stepBudget.remaining > 0) {
                stepBudget.take(minOf(deltaUsed, stepBudget.remaining))
            }
        }
        if (samples != null && resolution !is TacticalRouteResolution.Pending) {
            val usedKnowledge = context.knowledgeStores != null && context.knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE
            when (resolution) {
                is TacticalRouteResolution.Ready -> {
                    val c = resolution.counters ?: PathSearchCounters()
                    val suffixPointCount = (resolution.points.size - resolution.preservedPrefixCount).coerceAtLeast(0)
                    samples += PathSearchSample(
                        actionId, unit.unitId, atStep, usedKnowledge, PathSearchOutcome.FOUND,
                        resolution.preparationNanos, resolution.searchNanos,
                        c.actualSearchCalls, c.candidatesChecked, c.popped, c.expanded, c.enqueued,
                        c.neighborsChecked, c.heuristicCalls, suffixPointCount, reason, executionStep,
                        searchTarget = target, searchStart = start,
                        preservedPrefixPointCount = resolution.preservedPrefixCount,
                    )
                }
                is TacticalRouteResolution.Unreachable -> {
                    val c = resolution.counters ?: PathSearchCounters()
                    samples += PathSearchSample(
                        actionId, unit.unitId, atStep, usedKnowledge, PathSearchOutcome.UNREACHABLE,
                        resolution.preparationNanos, resolution.searchNanos,
                        c.actualSearchCalls, c.candidatesChecked, c.popped, c.expanded, c.enqueued,
                        c.neighborsChecked, c.heuristicCalls, 0, reason, executionStep,
                        searchTarget = target, searchStart = start,
                        preservedPrefixPointCount = 0,
                    )
                }
                TacticalRouteResolution.Pending -> Unit
            }
        }
        return resolution
    }

    internal fun drainCompletedRepairTacticalRoutes(map: MapDefinition, executionStep: Long) {
        val completed = context.currentStepState.movePlanning.completedRepairTacticalRequests()
        if (completed.isEmpty()) return
        for (req in completed) {
            val unit = context.units[req.unitId]
            if (unit == null || !unit.alive || unit.carriedBy != null) {
                context.currentStepState.movePlanning.cancel(req.unitId)
                continue
            }
            val currentTarget = unit.moveTarget
            if (currentTarget == null ||
                (unit.originMoveId != null && req.actionId != "repair:${unit.unitId}" && unit.originMoveId != req.actionId)
            ) {
                context.currentStepState.movePlanning.cancel(req.unitId)
                continue
            }
            val primaryRes = resolveBudgetedTacticalRoute(
                unit = unit,
                map = map,
                actionId = req.actionId,
                atStep = req.atStep,
                target = req.target,
                reason = req.reason,
                executionStep = executionStep,
                start = if (req.preservedPrefix.isNotEmpty()) req.start else unit.position,
                targetRange = req.targetRange,
                occupancy = req.occupancy,
                occupantIds = req.occupantIds,
                isRepair = true,
                preservedPrefix = req.preservedPrefix,
                preservedSuffix = req.preservedSuffix,
                fallbackFullTarget = req.fallbackFullTarget,
                unreachablePolicy = req.unreachablePolicy,
            )
            val res = if (primaryRes is TacticalRouteResolution.Unreachable && req.fallbackFullTarget != null) {
                val fallbackRange = (unit.motionContract?.goal as? MotionGoalGeometry.RangeBand)?.range ?: 0.0
                resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = req.actionId,
                    atStep = req.atStep,
                    target = req.fallbackFullTarget,
                    reason = req.reason,
                    executionStep = executionStep,
                    targetRange = fallbackRange,
                    isRepair = true,
                    unreachablePolicy = req.unreachablePolicy,
                )
            } else primaryRes
            when (res) {
                TacticalRouteResolution.Pending -> Unit
                is TacticalRouteResolution.Unreachable -> {
                    if (FactoryExit.isNativeSeaDeparture(unit)) continue
                    when (req.unreachablePolicy) {
                        TacticalUnreachablePolicy.SILENT_IGNORE -> continue
                        TacticalUnreachablePolicy.STALL_MOVE_GUARDED -> {
                            if (unit.stalledRouteTicks < SimulationContext.ROUTE_FAILURE_TICKS) continue
                            val head = unit.tasks.firstOrNull()
                            val hk = head?.kind
                            if (hk == UnitTaskKind.MOVE || (hk == UnitTaskKind.ATTACK_MOVE && unit.tacticalCombatTargetId == null)) {
                                context.currentStepState.queuedTaskGroups.remove(head.actionId)
                                unit.taskQueue = unit.taskQueue.pop()
                            }
                            unit.cancelRoute()
                            context.pendingEvents += Event("movement-cancelled", unit.unitId)
                            context.pendingEvents += Event("path-unreachable", unit.unitId)
                        }
                        TacticalUnreachablePolicy.CANCEL_ROUTE -> {
                            val head = unit.tasks.firstOrNull()
                            val hk = head?.kind
                            val isActivePointMarch = hk?.isPointMarch == true && unit.tacticalCombatTargetId == null
                            val pauseAmphibious = isActivePointMarch && unit.amphibiousState != null
                            if (hk == UnitTaskKind.BUILD) {
                                unit.pauseRoute()
                            } else {
                                unit.cancelRoute()
                                if (isActivePointMarch && !pauseAmphibious && !head.factoryExit &&
                                    (unit.tasks.size > 1 || hk == UnitTaskKind.ATTACK_MOVE)
                                ) {
                                    context.currentStepState.queuedTaskGroups.remove(head.actionId)
                                    unit.taskQueue = unit.taskQueue.pop()
                                }
                            }
                            unit.amphibiousState = unit.amphibiousState?.copy(
                                terrainPausedMove = pauseAmphibious,
                            )
                            context.pendingEvents += Event("movement-cancelled", unit.unitId)
                            context.pendingEvents += Event("path-unreachable", unit.unitId)
                        }
                    }
                }
                is TacticalRouteResolution.Ready -> {
                    unit.adoptRoute(
                        res.points,
                        context.commands.logicalRouteTarget(unit, currentTarget),
                        terrains.plannedKnowledgeRevision(unit),
                        terrains.plannedBuildingRevision(unit),
                        req.occupantIds,
                    )
                    if (res.points.size > 1 && unit.landingMember?.claimed == null &&
                        unit.landingMember?.group?.flowFieldEligible == true
                    ) {
                        unit.mutateNavHot { it.flowBypassActive = true }
                    }
                }
            }
        }
    }

    internal fun replanForKnowledge(map: MapDefinition, executionStep: Long) {
        if (context.pendingKnowledgeDiscoveries.isEmpty() && context.pendingBuildingDiscoveries.isEmpty()) return
        val mapWidth = map.widthTiles.toDouble() * map.tileWidth
        val mapHeight = map.heightTiles.toDouble() * map.tileHeight
        for (unit in context.orderedUnits()) {
            if (unit.carriedBy != null) continue
            if (UnitLocomotion.movement(unit).type == MovementType.AIR) continue
            if (unit.birthRemaining > 0f) continue
            val target = unit.moveTarget ?: continue
            val lmFlow = unit.landingMember
            if (context.trafficSeparationEnabled && lmFlow != null && lmFlow.claimed == null &&
                lmFlow.group.flowFieldEligible &&
                context.currentStepState.flowFields.activeFieldCount() > 0 &&
                context.currentStepState.flowFields.hasValidGuidanceFor(unit, terrains.planningTerrainFor(unit, map))
            ) continue
            val snapshot = context.knowledgeStores?.get(unit.ownerPlayerId)?.snapshot(context.world)
            val ground = context.pendingKnowledgeDiscoveries[unit.ownerPlayerId].orEmpty()
            val buildings = context.pendingBuildingDiscoveries[unit.ownerPlayerId].orEmpty()
            val clearanceRadius = UnitLocomotion.terrainPassabilityRadius(unit, map.tileWidth, map.tileHeight)
            val affectedGround = ground.any { (cell, discoveredAt) ->
                context.knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE &&
                    discoveredAt > unit.lastPlannedKnowledgeRevision && checkNotNull(snapshot)
                        .movementBlocked(cell.first, cell.second, UnitLocomotion.movement(unit).type, map.tileSets) &&
                    KnowledgePathImpact.affectsSegment(
                        unit.position, unit.pathPoints, target, clearanceRadius,
                        cell.first, cell.second, map.tileWidth, map.tileHeight, mapWidth, mapHeight,
                    )
            }
            val affected = affectedGround || buildings.any { (cell, discoveredAt) ->
                discoveredAt > unit.lastPlannedBuildingRevision && cell in checkNotNull(context.buildingKnowledge[unit.ownerPlayerId]).cells &&
                    KnowledgePathImpact.affectsSegment(
                        unit.position, unit.pathPoints, target, clearanceRadius,
                        cell.first, cell.second, map.tileWidth, map.tileHeight, mapWidth, mapHeight,
                    )
            }
            if (!affected) continue
            if (unit.followsManeuverRoute || unit.landingMember != null) {
                scheduleManeuverRepair(unit, target, ManeuverRepair.KNOWLEDGE)
                continue
            }
            if (unit.attackCommand != null) unit.lastAttackPathAttemptStep = executionStep
            val terrain = terrains.planningTerrainFor(unit, map)
            val oldPath = unit.pathPoints.toList()
            val prefix = mutableListOf<Position>()
            var from = unit.position
            val boundaryR = terrains.routeRadius(unit)
            for (point in oldPath) {
                if (!PlanningSegmentClearance.allows(terrain, Transport.queryPosition(unit, map, from), point, boundaryR, clearanceRadius)) break
                prefix += point
                from = point
            }
            val smallMapSync = map.widthTiles * map.heightTiles <= 16_384
            val rangeForSearch = (unit.motionContract?.goal as? MotionGoalGeometry.RangeBand)?.range ?: 0.0
            val primaryRes = if (prefix.isNotEmpty() && prefix.size < oldPath.size) {
                resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = checkNotNull(unit.originMoveId),
                    atStep = unit.originAtStep,
                    target = target,
                    reason = PathSearchReason.KNOWLEDGE_REPLAN,
                    executionStep = executionStep,
                    start = prefix.last(),
                    targetRange = rangeForSearch,
                    isRepair = true,
                    preservedPrefix = prefix,
                    mustCompleteInStep = smallMapSync,
                )
            } else null
            val finalRes = when (primaryRes) {
                is TacticalRouteResolution.Ready, TacticalRouteResolution.Pending -> primaryRes
                is TacticalRouteResolution.Unreachable, null -> resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = checkNotNull(unit.originMoveId),
                    atStep = unit.originAtStep,
                    target = target,
                    reason = PathSearchReason.KNOWLEDGE_REPLAN,
                    executionStep = executionStep,
                    start = unit.position,
                    targetRange = rangeForSearch,
                    isRepair = true,
                    mustCompleteInStep = smallMapSync,
                )
            }
            when (finalRes) {
                TacticalRouteResolution.Pending -> Unit
                is TacticalRouteResolution.Unreachable -> {
                    if (FactoryExit.isNativeSeaDeparture(unit)) continue
                    if (unit.tasks.firstOrNull()?.kind == UnitTaskKind.BUILD) unit.pauseRoute()
                    else unit.cancelRoute()
                    context.pendingEvents += Event("movement-cancelled", unit.unitId)
                    context.pendingEvents += Event("path-unreachable", unit.unitId)
                }
                is TacticalRouteResolution.Ready -> {
                    unit.adoptRoute(
                        finalRes.points,
                        context.commands.logicalRouteTarget(unit, checkNotNull(unit.moveTarget)),
                        terrains.plannedKnowledgeRevision(unit),
                        terrains.plannedBuildingRevision(unit),
                    )
                }
            }
        }
    }

    internal fun repairInvalidConnections(map: MapDefinition, executionStep: Long) {
        for (unit in context.orderedUnits()) {
            if (unit.carriedBy != null) continue
            if (unit.amphibiousState?.terrainPausedMove == true && UnitLocomotion.movement(unit).type == MovementType.AIR) {
                val task = unit.tasks.firstOrNull()?.takeIf { it.kind.isPointMarch && unit.tacticalCombatTargetId == null }
                if (unit.alive && unit.moveTarget == null && task?.target != null) {
                    val resumeMode = if (task.cohortEscort) TraversalMode.COHORT_ESCORT else TraversalMode.INDEPENDENT
                    val resumeContract = task.motionContract ?: MotionContract.pointMove(
                        target = task.target,
                        allowShortReverse = !task.factoryExit,
                        gatheringTarget = if (task.factoryExit) null else task.target,
                        traversalMode = resumeMode,
                    )
                    unit.updateNavigation {
                        it.bindCommandTarget(
                            target = task.target,
                            originMoveId = task.actionId,
                            originAtStep = task.atStep,
                            contract = resumeContract,
                        )
                    }
                    context.commands.resumeProductionRoute(unit, map, executionStep)
                }
                unit.amphibiousState = checkNotNull(unit.amphibiousState).copy(terrainPausedMove = false)
            }
            if (UnitLocomotion.movement(unit).type == MovementType.AIR) continue
            if (unit.birthRemaining > 0f) continue
            if (FactoryExit.isNativeSeaDeparture(unit)) continue
            if (unit.ejectSaturationStreak >= 3 && FactoryExit.isFactoryDeparture(unit)) continue
            if (context.currentStepState.movePlanning.pending(unit.unitId)) continue
            val target = unit.moveTarget ?: continue
            val lmFlow = unit.landingMember
            if (context.trafficSeparationEnabled && lmFlow != null && lmFlow.claimed == null &&
                lmFlow.group.flowFieldEligible &&
                context.currentStepState.flowFields.activeFieldCount() > 0 &&
                context.currentStepState.flowFields.hasValidGuidanceFor(unit, terrains.planningTerrainFor(unit, map))
            ) continue
            val first = unit.pathPoints.firstOrNull() ?: continue
            val terrain = terrains.planningTerrainFor(unit, map)
            val start = Transport.queryPosition(unit, map)
            val radius = terrains.routeRadius(unit)
            val hull = HullRoute.forUnit(unit, map)
            val nonInPlace = !UnitLocomotion.movement(unit).canTurnInPlace
            val terrainClearance = UnitLocomotion.terrainPassabilityRadius(unit, map.tileWidth, map.tileHeight)
            val nonZeroClearance = if (nonInPlace || hull is RectangularDeparture) terrainClearance else 0.0
            fun segmentClear(a: Position, b: Position): Boolean {
                if (!PlanningSegmentClearance.allows(terrain, a, b, radius, nonZeroClearance)) return false
                if (hull is RectangularDeparture && hull.shape.capRadius > minOf(terrain.tileWidth, terrain.tileHeight) * 0.5) {
                    val grid = HullTerrainGrid.authorized(terrain)
                    val disk = CircularTerrain(hull.shape.capRadius, hull.shape.capRadius)
                    if (!disk.contains(grid, a) || disk.resolve(grid, a, b) != b) return false
                }
                return true
            }
            val firstConnectionClear = segmentClear(start, first)
            if (unit.followsManeuverRoute) {
                if (!firstConnectionClear) scheduleManeuverRepair(unit, target, ManeuverRepair.CONNECTION)
                continue
            }
            val nearCornerStall = unit.pathPoints.size > 1 &&
                ScreenPlane.distanceSquared(unit.position, first) < 9.0 &&
                !segmentClear(start, unit.pathPoints[1])
            if (firstConnectionClear && !nearCornerStall) continue
            val headTaskKind = unit.tasks.firstOrNull()?.kind
            if ((headTaskKind == UnitTaskKind.MOVE || (headTaskKind == UnitTaskKind.ATTACK_MOVE && unit.tacticalCombatTargetId == null)) &&
                unit.originMoveId != null
            ) {
                scheduleManeuverRepair(unit, target, ManeuverRepair.CONNECTION)
                continue
            }
            if (unit.attackCommand != null) unit.lastAttackPathAttemptStep = executionStep
            val rangeForSearch = (unit.motionContract?.goal as? MotionGoalGeometry.RangeBand)?.range ?: 0.0
            val oldPath = unit.pathPoints.toList()
            val tailIsClear = !nearCornerStall && rangeForSearch == 0.0 && oldPath.size > 1 && oldPath.zipWithNext().all { (a, b) ->
                segmentClear(a, b)
            }
            val repairActionId = if (context.pathDiagnostics != null) checkNotNull(unit.originMoveId) else (unit.originMoveId ?: "repair:${unit.unitId}")
            val smallMapSync = map.widthTiles * map.heightTiles <= 16_384
            val connectorRes = if (tailIsClear) {
                resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = repairActionId,
                    atStep = unit.originAtStep,
                    target = first,
                    reason = PathSearchReason.ROUTE_REPAIR,
                    executionStep = executionStep,
                    isRepair = true,
                    preservedSuffix = oldPath.drop(1),
                    fallbackFullTarget = target,
                    mustCompleteInStep = smallMapSync,
                )
            } else null
            val finalRes = when (connectorRes) {
                is TacticalRouteResolution.Ready -> connectorRes
                TacticalRouteResolution.Pending -> TacticalRouteResolution.Pending
                is TacticalRouteResolution.Unreachable, null -> resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = repairActionId,
                    atStep = unit.originAtStep,
                    target = target,
                    reason = PathSearchReason.ROUTE_REPAIR,
                    executionStep = executionStep,
                    targetRange = rangeForSearch,
                    isRepair = true,
                    mustCompleteInStep = smallMapSync,
                )
            }
            when (finalRes) {
                TacticalRouteResolution.Pending -> Unit
                is TacticalRouteResolution.Unreachable -> {
                    val head = unit.tasks.firstOrNull()
                    val hk = head?.kind
                    val isActivePointMarch = hk?.isPointMarch == true && unit.tacticalCombatTargetId == null
                    val pauseAmphibious = isActivePointMarch && unit.amphibiousState != null
                    if (hk == UnitTaskKind.BUILD) {
                        unit.pauseRoute()
                    } else {
                        unit.cancelRoute()
                        if (isActivePointMarch && !pauseAmphibious && !head.factoryExit &&
                            (unit.tasks.size > 1 || hk == UnitTaskKind.ATTACK_MOVE)
                        ) {
                            context.currentStepState.queuedTaskGroups.remove(head.actionId)
                            unit.taskQueue = unit.taskQueue.pop()
                        }
                    }
                    unit.amphibiousState = unit.amphibiousState?.copy(
                        terrainPausedMove = pauseAmphibious,
                    )
                    context.pendingEvents += Event("movement-cancelled", unit.unitId)
                    context.pendingEvents += Event("path-unreachable", unit.unitId)
                }
                is TacticalRouteResolution.Ready -> {
                    unit.adoptRoute(
                        finalRes.points,
                        context.commands.logicalRouteTarget(unit, checkNotNull(unit.moveTarget)),
                        terrains.plannedKnowledgeRevision(unit),
                        terrains.plannedBuildingRevision(unit),
                    )
                }
            }
        }
    }

    internal fun recoverStalledMoves(
        map: MapDefinition,
        step: Long,
        passageWaiting: Set<String>,
        seaDepartureWaiting: Set<String>,
        repairBudget: PathWorkBudget,
    ) {
        for (unit in context.orderedUnits()) {
            val target = unit.moveTarget ?: continue
            if (!unit.alive || unit.carriedBy != null || unit.unitId in passageWaiting || unit.unitId in seaDepartureWaiting) continue
            if (unit.cohortEscortYielding) continue
            if (unit.ejectSaturationStreak >= 3 && FactoryExit.isFactoryDeparture(unit)) continue
            val stalled = unit.stalledRouteTicks
            val movingContact = unit.hardContactLimitedTicks
            val waitingForRoute = unit.landingMember?.claimed != null && unit.pathPoints.isEmpty()
            if (waitingForRoute && !context.currentStepState.movePlanning.pending(unit.unitId) && unit.landingMember!!.group.repairDue(step)) {
                scheduleManeuverRepair(unit, target, ManeuverRepair.CONTACT)
            }
            var cachedContacts: List<MutableUnit>? = null
            fun lazyContacts(): List<MutableUnit> = cachedContacts ?: routeContacts(unit).also { cachedContacts = it }
            val sustainedContact = unit.followsManeuverRoute &&
                movingContact >= ROUTE_RETRY_TICKS && lazyContacts().isNotEmpty()
            val limited = if (sustainedContact) movingContact else stalled
            val fastStallCandidate = stalled >= SimulationContext.FAST_STALL_TICKS &&
                unit.terrainCorrectionTime > 0.0 &&
                unit.terrainOnlyStall &&
                step >= unit.repairBackoffStep &&
                !context.currentStepState.movePlanning.pending(unit.unitId)
            val fastStallEligible = fastStallCandidate && lazyContacts().none { other ->
                other.moveTarget != null && other.speed > 0.05 * UnitLocomotion.movement(other).moveSpeed
            }
            val periodicRetry = limited > 0 && limited % ROUTE_RETRY_TICKS == 0L
            val retry = (periodicRetry && (!unit.terrainOnlyStall || step >= unit.repairBackoffStep)) || fastStallEligible
            val checkWall = unit.wallRepairDue(step)
            if (!retry && !checkWall) continue
            if (tryHandleFlowSubscribedStall(unit, map, target, step, repairBudget)) continue
            if ((checkWall || (stalled >= ROUTE_RETRY_TICKS || fastStallEligible) && unit.terrainCorrectionTime > 0) &&
                unit.landingMember != null && unit.definition.movementCollision is MovementCollisionShape.Circle &&
                unit.pathPoints.isNotEmpty() && repairBudget.take(1 + unit.routeOccupantIds.size)
            ) {
                val pose = unit.position
                val mid = Position(
                    (kotlin.math.floor(pose.x / map.tileWidth) + 0.5) * map.tileWidth,
                    (kotlin.math.floor(pose.y / map.tileHeight) + 0.5) * map.tileHeight,
                )
                val next = unit.pathPoints.first()
                val terrain = terrains.planningTerrainFor(unit, map)
                val hull = HullRoute.forUnit(unit, map)
                val occupancy = routeOccupancy(unit)
                fun fits(from: Position, to: Position): Boolean {
                    val tiles = kotlin.math.ceil(
                        maxOf(
                            kotlin.math.abs(to.x - from.x) / map.tileWidth,
                            kotlin.math.abs(to.y - from.y) / map.tileHeight,
                        ),
                    ).toInt()
                    return repairBudget.take(1 + tiles.coerceAtMost(SimulationContext.MOVE_PLANNING_WORK_PER_STEP) + unit.routeOccupantIds.size) &&
                        continuationFits(terrain, from, to, unit.heading, hull, terrains.routeRadius(unit), occupancy)
                }
                val bend = if (fits(pose, next)) null else {
                    val x = next.x.coerceIn(pose.x - map.tileWidth, pose.x + map.tileWidth)
                    val y = next.y.coerceIn(pose.y - map.tileHeight, pose.y + map.tileHeight)
                    listOf(mid, Position(pose.x, y), Position(x, pose.y)).firstOrNull {
                        it != pose && it != next && fits(pose, it) && fits(it, next)
                    }
                }
                if (bend != null) {
                    unit.nav = unit.nav.prependWaypoints(listOf(bend), resetLocalSegment = true)
                    unit.resetLocalProgress(clearAvoidHeading = true)
                    continue
                }
            }
            if (!retry) continue
            val nativeDeparture = FactoryExit.isNativeSeaDeparture(unit)
            val headTask = unit.tasks.firstOrNull()
            val move = headTask?.takeIf {
                it.kind == UnitTaskKind.MOVE || (it.kind == UnitTaskKind.ATTACK_MOVE && unit.tacticalCombatTargetId == null)
            }
            val workTask = headTask?.takeIf {
                it.kind == UnitTaskKind.BUILD || it.kind == UnitTaskKind.CONSTRUCT || it.kind == UnitTaskKind.RECLAIM
            }
            if (nativeDeparture && unit.birthRemaining > 0f || (!nativeDeparture && move == null && workTask == null)) continue
            if (workTask != null && !nativeDeparture) {
                val layer = UnitContact.layer(unit)
                val blockers = if (layer != null) {
                    val scanR = unit.definition.movementCollision.boundingRadius * 4.5 + 32.0
                    context.spatialIndex.queryBounds(
                        SpatialLayer.fromContact(layer),
                        unit.position.x - scanR, unit.position.x + scanR,
                        unit.position.y - scanR, unit.position.y + scanR,
                    ).filter {
                        it.unitId != unit.unitId && knowsRouteOccupant(unit, it) &&
                            (it.moveTarget == null || UnitContact.inContact(unit, it, context.spatialIndex.forceStrictHardHull))
                    }
                } else emptyList()
                val occupancy = UnitContact.routeAround(unit, blockers)
                val blockerIds = blockers.map { it.unitId }
                val workRange = unit.definition.builder?.range?.toDouble()?.let { base ->
                    val targetUnit = workTask.targetUnitId?.let { context.units[it] }
                    val bonus = if (targetUnit?.definition?.production?.exitProfile == FactoryExitProfile.NATIVE_SEA) 110.0 else 0.0
                    base + bonus
                } ?: 0.0
                val res = resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = workTask.actionId,
                    atStep = workTask.atStep,
                    target = target,
                    reason = PathSearchReason.ROUTE_REPAIR,
                    executionStep = step,
                    targetRange = workRange,
                    occupancy = occupancy,
                    occupantIds = blockerIds,
                    isRepair = true,
                    budgetOverride = repairBudget,
                    unreachablePolicy = TacticalUnreachablePolicy.SILENT_IGNORE,
                )
                if (res is TacticalRouteResolution.Ready && res.points != unit.pathPoints) {
                    unit.adoptRoute(
                        res.points,
                        context.commands.logicalRouteTarget(unit, target),
                        terrains.plannedKnowledgeRevision(unit),
                        terrains.plannedBuildingRevision(unit),
                        blockerIds,
                    )
                }
                continue
            }
            if (unit.followsManeuverRoute || !nativeDeparture && move != null) {
                if (unit.lastManeuverContactRepair != step) {
                    if (fastStallEligible || (periodicRetry && unit.terrainCorrectionTime > 0.0)) {
                        val failures = unit.repairConsecutiveFailures.coerceAtMost(2)
                        val backoff = SimulationContext.FAST_STALL_TICKS shl failures
                        unit.updateNavigation {
                            it.recordRepairBackoff(
                                backoffUntilStep = step + backoff,
                                nextConsecutiveFailures = (unit.repairConsecutiveFailures + 1).coerceAtMost(4),
                            )
                        }
                    }
                    scheduleManeuverRepair(unit, target, ManeuverRepair.CONTACT)
                }
                continue
            }
            val actionId = move?.actionId ?: checkNotNull(unit.originMoveId)
            val atStep = if (move == null) unit.originAtStep else move.atStep
            val occupants = lazyContacts()
            val occupantIds = occupants.map { it.unitId }
            val occupancy = UnitContact.routeAround(unit, occupants)
            val res = resolveBudgetedTacticalRoute(
                unit = unit,
                map = map,
                actionId = actionId,
                atStep = atStep,
                target = target,
                reason = PathSearchReason.ROUTE_REPAIR,
                executionStep = step,
                occupancy = occupancy,
                occupantIds = occupantIds,
                isRepair = true,
                budgetOverride = repairBudget,
                unreachablePolicy = TacticalUnreachablePolicy.STALL_MOVE_GUARDED,
            )
            when (res) {
                TacticalRouteResolution.Pending -> Unit
                is TacticalRouteResolution.Unreachable -> {
                    if (nativeDeparture) continue
                    if (stalled < SimulationContext.ROUTE_FAILURE_TICKS) continue
                    unit.taskQueue = unit.taskQueue.pop()
                    unit.cancelRoute()
                    context.pendingEvents += Event("movement-cancelled", unit.unitId)
                    context.pendingEvents += Event("path-unreachable", unit.unitId)
                }
                is TacticalRouteResolution.Ready -> {
                    if (res.points != unit.pathPoints) {
                        unit.adoptRoute(
                            res.points,
                            context.commands.logicalRouteTarget(unit, target),
                            terrains.plannedKnowledgeRevision(unit),
                            terrains.plannedBuildingRevision(unit),
                            occupantIds,
                        )
                    }
                }
            }
        }
    }

    /**
     * Returns true when [unit] is handled by shared flow-field guidance (skipping ordinary A* stall repair),
     * while degrading to a single-unit tactical bypass route when sustained pure-terrain wall stall occurs.
     */
    private fun tryHandleFlowSubscribedStall(
        unit: MutableUnit,
        map: MapDefinition,
        target: Position,
        step: Long,
        repairBudget: PathWorkBudget,
    ): Boolean {
        val lmFlow = unit.landingMember ?: return false
        val flowSubscribed = context.trafficSeparationEnabled && lmFlow.claimed == null &&
            lmFlow.group.flowFieldEligible &&
            context.currentStepState.flowFields.activeFieldCount() > 0 &&
            context.currentStepState.flowFields.hasValidGuidanceFor(unit, terrains.planningTerrainFor(unit, map))
        if (!flowSubscribed) return false
        if (!isFlowUnitTerrainWallStalled(unit, step)) return true
        if (!context.currentStepState.movePlanning.pending(unit.unitId)) {
            val actionId = unit.tasks.firstOrNull()?.actionId ?: unit.originMoveId ?: "repair:${unit.unitId}"
            val res = resolveBudgetedTacticalRoute(
                unit = unit,
                map = map,
                actionId = actionId,
                atStep = unit.originAtStep,
                target = target,
                reason = PathSearchReason.ROUTE_REPAIR,
                executionStep = step,
                isRepair = true,
                budgetOverride = repairBudget,
                unreachablePolicy = TacticalUnreachablePolicy.SILENT_IGNORE,
            )
            if (res is TacticalRouteResolution.Ready && res.points.isNotEmpty()) {
                unit.adoptRoute(
                    res.points,
                    context.commands.logicalRouteTarget(unit, target),
                    terrains.plannedKnowledgeRevision(unit),
                    terrains.plannedBuildingRevision(unit),
                )
                if (res.points.size > 1) {
                    unit.mutateNavHot { it.flowBypassActive = true }
                }
            }
        }
        return true
    }

    private fun isFlowUnitTerrainWallStalled(unit: MutableUnit, step: Long): Boolean {
        if (!unit.terrainOnlyStall || unit.terrainCorrectionTime < 24.0) return false
        val threshold = ROUTE_RETRY_TICKS * 2L
        if (unit.stalledRouteTicks < threshold) return false
        val anchorStep = unit.nav.progressAnchorStep
        return anchorStep < 0L || (step - anchorStep) >= threshold
    }

    internal fun knowsRouteOccupant(unit: MutableUnit, other: MutableUnit): Boolean =
        other.ownerPlayerId == unit.ownerPlayerId || context.matchRules.isVisibleTo(unit.ownerPlayerId, other.position, other.nativeTransportPlacement)

    internal fun routeContacts(unit: MutableUnit): List<MutableUnit> {
        val layer = UnitContact.layer(unit) ?: return emptyList()
        val r = unit.definition.movementCollision.boundingRadius + 1.0
        return context.spatialIndex.queryBounds(
            SpatialLayer.fromContact(layer),
            unit.position.x - r, unit.position.x + r,
            unit.position.y - r, unit.position.y + r,
        ).filter { it.unitId != unit.unitId && knowsRouteOccupant(unit, it) && UnitContact.inContact(unit, it, context.spatialIndex.forceStrictHardHull) }
    }

    internal fun scheduleManeuverRepair(unit: MutableUnit, target: Position, reason: ManeuverRepair) {
        val original = checkNotNull(unit.originMoveId)
        val action = MoveAction(original, unit.ownerPlayerId, unit.unitId, target, context.world, unit.originAtStep)
        context.currentStepState.movePlanning.repair(action, reason)
    }

    internal fun routeOccupancy(unit: MutableUnit, includeMoving: Boolean = false): RouteOccupancy? {
        if (unit.routeOccupantIds.isEmpty()) return null
        val visible = unit.routeOccupantIds.mapNotNull { id ->
            context.units[id]?.takeIf {
                knowsRouteOccupant(unit, it) &&
                    (includeMoving || unit.definition.hardCoreCollision !is MovementCollisionShape.Circle || it.moveTarget == null)
            }
        }
        return UnitContact.routeAround(unit, visible)
    }

    internal fun prepareRouteSuccessors(map: MapDefinition, stepIndex: Long, samples: MutableList<RouteContinuationSample>?) {
        var budget = context.routePreparationBudget(stepIndex)
        val handoffDistance = checkNotNull(context.currentScenario?.movementContract).pathPointRadius
        val readyIn = 40.0
        val candidates = context.orderedUnits().mapNotNull { unit ->
            if (!preparesRouteSuccessor(unit) || unit.routeContinuation?.ready == true) return@mapNotNull null
            val movement = UnitLocomotion.movement(unit)
            val speed = UnitLocomotion.effectiveMaximumSpeed(unit, movement)
            if (speed <= 0.0) return@mapNotNull null
            val remaining = (kotlin.math.sqrt(ScreenPlane.distanceSquared(unit.position, unit.pathPoints.first())) -
                handoffDistance).coerceAtLeast(0.0)
            val remainingTicks = remaining / speed
            (unit to remainingTicks).takeIf { remainingTicks <= readyIn }
        }.sortedWith(compareBy<Pair<MutableUnit, Double>> { it.second }.thenBy { it.first.updateKey })
        for ((unit, remaining) in candidates) {
            val continuation = requestRouteContinuation(unit, stepIndex, remaining, samples)
            if (budget <= 0) continue
            budget--
            val terrain = terrains.planningTerrainFor(unit, map)
            val hull = HullRoute.forUnit(unit, map)
            val start = if (continuation.waiting) Transport.queryPosition(unit, map) else continuation.anchor
            val incoming = if (continuation.waiting) unit.heading
            else (hull as? RectangularDeparture)?.headingTowards(unit.position, start, unit.heading) ?: unit.heading
            if (continuationFits(terrain, start, continuation.successor, incoming, hull, terrains.routeRadius(unit), routeOccupancy(unit))) {
                unit.updateNavigation { it.withRouteContinuation(continuation.copy(ready = true)) }
                recordRouteContinuation(samples, stepIndex, unit, continuation, remaining, RouteContinuationStage.READY)
            }
        }
    }

    internal fun requestRouteContinuation(
        unit: MutableUnit,
        step: Long,
        estimate: Double,
        samples: MutableList<RouteContinuationSample>?,
    ): RouteContinuation {
        unit.routeContinuation?.let { return it }
        val continuation = RouteContinuation(unit.pathPoints[0], unit.pathPoints[1])
        unit.updateNavigation { it.withRouteContinuation(continuation) }
        recordRouteContinuation(samples, step, unit, continuation, estimate, RouteContinuationStage.REQUESTED)
        return continuation
    }

    internal fun recordRouteContinuation(
        samples: MutableList<RouteContinuationSample>?,
        step: Long,
        unit: MutableUnit,
        continuation: RouteContinuation,
        remaining: Double,
        stage: RouteContinuationStage,
    ) {
        samples?.add(
            RouteContinuationSample(
                step,
                unit.unitId,
                checkNotNull(unit.originMoveId),
                continuation.anchor,
                continuation.successor,
                remaining,
                stage,
            ),
        )
    }

    internal fun continuationFits(
        terrain: PlanningTerrain,
        start: Position,
        target: Position,
        heading: Double,
        hull: HullRoute?,
        radius: Double,
        occupancy: RouteOccupancy? = null,
    ): Boolean {
        val arrival = when {
            hull == null -> {
                if (!PlanningSegmentClearance.allows(terrain, start, target, radius)) return false
                heading
            }
            hull is RectangularDeparture && !hull.canTurnInPlace -> {
                val capR = hull.shape.capRadius
                val checkR = maxOf(radius, capR)
                if (!PlanningSegmentClearance.allows(terrain, start, target, checkR, capR)) return false
                val grid = HullTerrainGrid.authorized(terrain)
                val disk = CircularTerrain(capR, capR)
                if (!disk.contains(grid, start) || disk.resolve(grid, start, target) != target) return false
                val to = hull.headingTowards(start, target, heading)
                if (capR > minOf(terrain.tileWidth, terrain.tileHeight) * 0.5) {
                    val rect = RectangularTerrain(hull.shape, to)
                    if (!rect.contains(grid, target) || !UnitContact.poseFits(hull.shape, target, to, grid)) return false
                    if (rect.contains(grid, start) && UnitContact.poseFits(hull.shape, start, to, grid) &&
                        rect.resolve(grid, start, target) != target
                    ) {
                        return false
                    }
                }
                to
            }
            else -> hull.arrival(HullTerrainGrid.authorized(terrain), start, target, heading) ?: return false
        }
        return occupancy?.allows(start, target, heading, arrival) != false
    }

    internal fun preparesRouteSuccessor(unit: MutableUnit): Boolean =
        unit.alive && unit.carriedBy == null && unit.attachment == null && unit.birthRemaining == 0f &&
            !unit.followsManeuverRoute && unit.motionContract?.preparesRouteSuccessor == true && unit.pathPoints.size > 1 &&
            UnitLocomotion.movement(unit).type != MovementType.AIR
}
