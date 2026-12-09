package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.AttackMovementProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MaintenanceProfile
import com.rustedwarfare.reforge.core.content.MechKind
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.navigation.*

/**
 * Per-step continuous tactical task state-machine driver (PATROL / ATTACK / ATTACK_MOVE /
 * GUARD / UNLOAD) extracted from legacy CommandExecution (ENG-P024-001 / ADR-020).
 */
internal class TacticalTaskDriver(private val context: SimulationContext) {
    fun updatePatrolRoute(unit: MutableUnit, map: MapDefinition, executionStep: Long, previousRequest: Boolean) {
        val enemy = context.combat.retainedPatrolTarget(unit)
        val task = unit.tasks.first()
        var target = checkNotNull(task.target)
        val multiple = unit.tasks.size > 1
        val capture = if (!previousRequest || context.combatFrame == 0 || context.combatFrame == 1)
            (if (multiple) 70.0 else 80.0) else 30.0
        val captureX = unit.position.x.toFloat() - target.x.toFloat()
        val captureY = unit.position.y.toFloat() - target.y.toFloat()
        if (captureX * captureX + captureY * captureY < capture.toFloat() * capture.toFloat()) {
            if (multiple) unit.taskQueue = unit.taskQueue.append(task).pop()
            context.currentStepState.movePlanning.cancel(unit.unitId)
            unit.cancelRoute()
            if (multiple || enemy == null) return
        }
        if (enemy != null) {
            val stopRange = UnitCombat.range(unit).toFloat() - 1f
            if (CombatTargetQuery.patrolDistanceSquared(unit, enemy) < stopRange * stopRange) {
                context.currentStepState.movePlanning.cancel(unit.unitId)
                unit.cancelRoute()
                return
            }
            target = enemy.position
        }
        unit.requestMovement(target)
        if (unit.moveTarget == target && unit.pathPoints.isNotEmpty()) return
        if (enemy != null && trySpliceMovingTargetTail(unit, map, target)) return
        if (unit.birthRemaining > 0f) {
            val fits = MapBounds.contains(
                map.widthTiles.toDouble() * map.tileWidth,
                map.heightTiles.toDouble() * map.tileHeight,
                target,
                context.routeRadius(unit),
            )
            if (!fits) {
                unit.cancelRoute()
            } else {
                val baseContract = task.motionContract
                    ?: if (enemy == null) MotionContract.patrolLeg(target) else MotionContract.pursuitPoint(target)
                val contract = if (task.cohortEscort) baseContract.copy(traversalMode = TraversalMode.COHORT_ESCORT) else baseContract
                unit.updateNavigation {
                    it.bindCommandTarget(target = target, originMoveId = task.actionId, originAtStep = task.atStep, contract = contract)
                }
                unit.adoptRoute(
                    listOf(target),
                    context.commands.logicalRouteTarget(unit, target),
                    context.plannedKnowledgeRevision(unit),
                    context.plannedBuildingRevision(unit),
                )
            }
            return
        }
        val res = context.resolveBudgetedTacticalRoute(
            unit = unit,
            map = map,
            actionId = task.actionId,
            atStep = task.atStep,
            target = target,
            reason = if (enemy == null) PathSearchReason.USER_MOVE else PathSearchReason.ATTACK_PURSUIT,
            executionStep = executionStep,
            isRepair = false,
        )
        when (res) {
            TacticalRouteResolution.Pending -> Unit
            is TacticalRouteResolution.Unreachable -> unit.cancelRoute()
            is TacticalRouteResolution.Ready -> {
                val baseContract = task.motionContract
                    ?: if (enemy == null) MotionContract.patrolLeg(target) else MotionContract.pursuitPoint(target)
                val contract = if (task.cohortEscort) baseContract.copy(traversalMode = TraversalMode.COHORT_ESCORT) else baseContract
                unit.updateNavigation {
                    it.bindCommandTarget(
                        target = target,
                        originMoveId = task.actionId,
                        originAtStep = task.atStep,
                        contract = contract,
                    )
                }
                unit.adoptRoute(
                    res.points,
                    context.commands.logicalRouteTarget(unit, target),
                    context.plannedKnowledgeRevision(unit),
                    context.plannedBuildingRevision(unit),
                )
            }
        }
    }

    /**
     * O(1) tail line-of-sight splice + multi-leg cell hysteresis for moving combat targets (ENG-P017-005).
     */
    private fun trySpliceMovingTargetTail(
        unit: MutableUnit,
        map: MapDefinition,
        destination: Position,
        executionStep: Long = -1L,
        allowDetourHysteresis: Boolean = false,
        attackRange: Double = 0.0,
    ): Boolean {
        val routeEnd = unit.moveTarget ?: return false
        val pts = unit.pathPoints
        if (pts.isEmpty() || unit.birthRemaining > 0f) return false
        if (routeEnd == destination) return true

        val terrain = context.planningTerrainFor(unit, map)
        val radius = context.routeRadius(unit)
        val mapW = map.widthTiles.toDouble() * map.tileWidth
        val mapH = map.heightTiles.toDouble() * map.tileHeight
        if (MapBounds.contains(mapW, mapH, destination, radius) &&
            !PlanningCenterTerrain.intersects(terrain, destination, radius)
        ) {
            val anchor = if (pts.size >= 2) pts[pts.size - 2] else Transport.queryPosition(unit, map)
            val hull = HullRoute.forUnit(unit, map)
            val refHeading = if (pts.size >= 2) ScreenPlane.desired(anchor, pts.last()) else unit.heading
            val tailClear = if (hull == null) {
                PlanningSegmentClearance.allows(terrain, anchor, destination, radius)
            } else {
                hull.arrival(HullTerrainGrid.authorized(terrain), anchor, destination, refHeading) != null
            }
            if (tailClear && context.routeOccupancy(unit)?.allows(anchor, destination, refHeading, refHeading) != false) {
                unit.updateNavigation { it.spliceTailTarget(destination) }
                return true
            }
        }

        if (allowDetourHysteresis && pts.size >= 2) {
            val endCol = MapBounds.cell(routeEnd.x, map.tileWidth, map.widthTiles)
            val endRow = MapBounds.cell(routeEnd.y, map.tileHeight, map.heightTiles)
            val destCol = MapBounds.cell(destination.x, map.tileWidth, map.widthTiles)
            val destRow = MapBounds.cell(destination.y, map.tileHeight, map.heightTiles)
            if (endCol == destCol && endRow == destRow) {
                return true
            }
            val cellDelta = maxOf(kotlin.math.abs(endCol - destCol), kotlin.math.abs(endRow - destRow))
            val farThreshold = maxOf(attackRange + 80.0, 160.0)
            val lastAttempt = unit.lastAttackPathAttemptStep
            if (pts.size >= 3 &&
                cellDelta <= 2 &&
                ScreenPlane.distanceSquared(unit.position, destination) > farThreshold * farThreshold &&
                lastAttempt != null &&
                executionStep >= 0L &&
                executionStep - lastAttempt < 15L
            ) {
                return true
            }
        }
        return false
    }

    fun updateAttackRoute(unit: MutableUnit, map: MapDefinition, executionStep: Long) {
        var command = unit.attackCommand ?: return
        val weapon = UnitCombat.profile(unit) ?: return
        val input = checkNotNull(context.currentScenario)
        val vision = context.matchRules.visionFor(unit.ownerPlayerId)
        fun eligible(target: MutableUnit) =
            CombatTargetQuery.canEngageTarget(unit, target, input.players, input.map, vision)
        var target = context.units[command.targetUnitId]?.takeIf(::eligible)
        if (target == null) {
            val ownTeam = CombatTargetQuery.teamId(unit, input.players)
            target = if (context.combat.hasHostileOwnerBoxInRange(unit.ownerPlayerId, ownTeam, unit.position, UnitCombat.range(unit) + 64.0, input.players)) {
                CombatTargetQuery.nearestEnemyInSpatialIndex(
                    actor = unit,
                    spatialIndex = context.spatialIndex,
                    players = input.players,
                    map = input.map,
                    vision = vision,
                )
            } else {
                null
            }
            context.currentStepState.movePlanning.cancel(unit.unitId)
            unit.cancelRoute()
            unit.bomberApproach = null
            if (target == null) {
                unit.attackCommand = null
                if (unit.tasks.firstOrNull()?.kind == UnitTaskKind.ATTACK) unit.taskQueue = unit.taskQueue.pop()
                context.pendingEvents += Event("attack-ended", unit.unitId)
                return
            }
            command = command.copy(targetUnitId = target.unitId)
            unit.attackCommand = command
            unit.tasks.firstOrNull()?.takeIf { it.kind == UnitTaskKind.ATTACK }?.let {
                unit.taskQueue = unit.taskQueue.replaceHead(it.copy(targetUnitId = target.unitId))
            }
            unit.lastAttackPathAttemptStep = null
        }
        if (unit.definition.movement.type == MovementType.NONE || unit.holdPosition) {
            context.currentStepState.movePlanning.cancel(unit.unitId)
            unit.cancelRoute()
            return
        }
        val compositeRange = unit.definition.mech?.kind == MechKind.FOUR_LEGGED
        val bomber = unit.definition.attackMovement == AttackMovementProfile.BOMBER
        if (!bomber && ScreenPlane.distanceSquared(unit.position, target.position) < weapon.attackRange * weapon.attackRange &&
            (!compositeRange || NamedWeaponRuntime.inRange(unit, target, input.players, input.map))
        ) {
            context.currentStepState.movePlanning.cancel(unit.unitId)
            if (unit.moveTarget != null) unit.cancelRoute()
            return
        }
        val destination = if (bomber) FlightMotion.bomberAttackDestination(unit, target.position, map) else target.position
        unit.requestMovement(destination)
        val minTile = minOf(map.tileWidth, map.tileHeight).toDouble()
        val targetRange = when {
            bomber -> 0.0
            target.definition.building != null -> weapon.attackRange
            weapon.attackRange > minTile && isDestinationDisconnected(unit, map, destination) ->
                maxOf(0.0, weapon.attackRange - 8.0)
            else -> 0.0
        }
        val routeEnd = unit.moveTarget
        val reusable = if (routeEnd != null && unit.pathPoints.isNotEmpty()) {
            if (unit.birthRemaining > 0f || bomber) {
                routeEnd == destination
            } else if (targetRange > 0.0) {
                ScreenPlane.distanceSquared(routeEnd, destination) < targetRange * targetRange &&
                    !PlanningCenterTerrain.intersects(context.planningTerrainFor(unit, map), routeEnd, context.routeRadius(unit))
            } else {
                trySpliceMovingTargetTail(
                    unit = unit,
                    map = map,
                    destination = destination,
                    executionStep = executionStep,
                    allowDetourHysteresis = true,
                    attackRange = weapon.attackRange,
                )
            }
        } else false
        if (reusable) return
        val lastAttempt = unit.lastAttackPathAttemptStep
        if (lastAttempt != null && executionStep <= lastAttempt && !context.currentStepState.movePlanning.hasPendingTactical(unit.unitId)) return

        if (unit.birthRemaining > 0f) {
            unit.lastAttackPathAttemptStep = executionStep
            val fits = MapBounds.contains(
                map.widthTiles.toDouble() * map.tileWidth,
                map.heightTiles.toDouble() * map.tileHeight,
                destination,
                context.routeRadius(unit),
            )
            if (!fits) {
                unit.cancelRoute()
                context.pendingEvents += Event("path-unreachable", unit.unitId)
            } else {
                val headContract = unit.tasks.firstOrNull()?.motionContract ?: MotionContract.pursuitPoint(destination)
                unit.updateNavigation {
                    it.bindCommandTarget(
                        target = destination,
                        originMoveId = command.actionId,
                        originAtStep = command.atStep,
                        contract = headContract,
                        nearTargetTime = 0.0,
                    )
                }
                unit.adoptRoute(
                    listOf(destination),
                    context.commands.logicalRouteTarget(unit, destination),
                    context.plannedKnowledgeRevision(unit),
                    context.plannedBuildingRevision(unit),
                )
            }
            return
        }

        val res = context.resolveBudgetedTacticalRoute(
            unit = unit,
            map = map,
            actionId = command.actionId,
            atStep = command.atStep,
            target = destination,
            reason = PathSearchReason.ATTACK_PURSUIT,
            executionStep = executionStep,
            targetRange = targetRange,
            isRepair = false,
        )
        when (res) {
            TacticalRouteResolution.Pending -> Unit
            is TacticalRouteResolution.Unreachable -> {
                val disconnected = isDestinationDisconnected(unit, map, destination, attackRange = targetRange)
                unit.lastAttackPathAttemptStep = if (disconnected) {
                    executionStep + UNREACHABLE_BACKOFF_STEPS
                } else {
                    executionStep
                }
                unit.cancelRoute()
                if (unit.tasks.size > 1 && unit.tasks.firstOrNull()?.kind == UnitTaskKind.ATTACK) {
                    unit.attackCommand = null
                    unit.taskQueue = unit.taskQueue.pop()
                }
                context.pendingEvents += Event("path-unreachable", unit.unitId)
            }
            is TacticalRouteResolution.Ready -> {
                unit.lastAttackPathAttemptStep = executionStep
                val endPos = res.points.last()
                val headContract = unit.tasks.firstOrNull()?.motionContract ?: if (targetRange > 0.0) {
                    MotionContract.rangeApproach(destination, targetRange, tracksRouteStall = false, enableLocalAvoidance = true)
                } else {
                    MotionContract.pursuitPoint(endPos)
                }
                unit.updateNavigation {
                    it.bindCommandTarget(
                        target = endPos,
                        originMoveId = command.actionId,
                        originAtStep = command.atStep,
                        contract = headContract,
                        nearTargetTime = 0.0,
                    )
                }
                unit.adoptRoute(
                    res.points,
                    context.commands.logicalRouteTarget(unit, endPos),
                    context.plannedKnowledgeRevision(unit),
                    context.plannedBuildingRevision(unit),
                )
            }
        }
    }

    /**
     * Bounded per-step tactical task dispatcher (`ENG-P018-005`):
     * - Automatically skips dead/completed/invalid intermediate tasks (`ATTACK`, `UNLOAD`, `GUARD` with dead ward)
     *   in O(1) with strict queue-shrink termination (`<= 30` pops);
     * - Executes `PATROL`, `ATTACK`, `ATTACK_MOVE`, `GUARD`, and `UNLOAD` active head tasks cleanly.
     */
    fun advanceTacticalTasks(
        unit: MutableUnit,
        currentScenario: Scenario,
        step: Step,
        @Suppress("UNUSED_PARAMETER") candidate: CandidateStep,
        previousRequest: Boolean,
        loopTimers: LongArray?,
    ) {
        val map = currentScenario.map
        for (iteration in 0 until 32) {
            val head = unit.headTask
            if (head == null) {
                if (unit.attackCommand != null) {
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    updateAttackRoute(unit, map, step.stepIndex)
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                } else {
                    unit.tacticalCombatTargetId = null
                    unit.lastAttackPathAttemptStep = null
                }
                return
            }
            if (head.kind != UnitTaskKind.ATTACK && unit.attackCommand != null) {
                unit.attackCommand = null
            }
            if (head.kind != UnitTaskKind.ATTACK_MOVE && head.kind != UnitTaskKind.GUARD && unit.tacticalCombatTargetId != null) {
                unit.tacticalCombatTargetId = null
                unit.lastAttackPathAttemptStep = null
            }
            when (head.kind) {
                UnitTaskKind.BUILD, UnitTaskKind.CONSTRUCT, UnitTaskKind.RECLAIM -> {
                    // If a queued construction task popped into head after an earlier tactical task finished in the same tick,
                    // updateConstruction will service it on the next step (or already serviced it earlier in this step).
                    return
                }
                UnitTaskKind.LOAD_INTO, UnitTaskKind.LOAD_UP -> return
                UnitTaskKind.MOVE -> return
                UnitTaskKind.PATROL -> {
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    updatePatrolRoute(unit, map, step.stepIndex, previousRequest)
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                    return
                }
                UnitTaskKind.ATTACK -> {
                    if (head.queuedPendingStart) {
                        val targetId = head.targetUnitId
                        val vision = context.matchRules.visionFor(unit.ownerPlayerId)
                        val target = targetId?.let { context.units[it] }?.takeIf {
                            canUnitEngageTarget(unit, it, currentScenario, vision)
                        }
                        if (target == null) {
                            unit.attackCommand = null
                            unit.taskQueue = unit.taskQueue.pop()
                            continue
                        }
                        unit.taskQueue = unit.taskQueue.replaceHead(head.copy(queuedPendingStart = false))
                        unit.attackCommand = ManualAttackCommand(target.unitId, head.actionId, head.atStep)
                        unit.lastAttackPathAttemptStep = null
                        context.pendingEvents += Event("attack-started", unit.unitId)
                    }
                    if (unit.attackCommand == null) return
                    val beforeSize = unit.taskQueue.size
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    updateAttackRoute(unit, map, step.stepIndex)
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                    if (unit.taskQueue.size < beforeSize) continue
                    return
                }
                UnitTaskKind.ATTACK_MOVE -> {
                    val beforeSize = unit.taskQueue.size
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    updateAttackMoveRoute(unit, currentScenario, step)
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                    if (unit.taskQueue.size < beforeSize) continue
                    return
                }
                UnitTaskKind.GUARD -> {
                    val beforeSize = unit.taskQueue.size
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    updateGuardRoute(unit, currentScenario, step)
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                    if (unit.taskQueue.size < beforeSize) continue
                    return
                }
                UnitTaskKind.UNLOAD -> {
                    val beforeSize = unit.taskQueue.size
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    advanceUnloadTask(unit, currentScenario, step.stepIndex)
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                    if (unit.taskQueue.size < beforeSize) continue
                    return
                }
            }
        }
    }

    private fun maxDirectWeaponRange(unit: MutableUnit): Double {
        val ownRange = if (unit.definition.combat != null) UnitCombat.range(unit) else 0.0
        if (unit.attachmentIds.isEmpty()) return ownRange
        var best = ownRange
        for (cid in unit.attachmentIds.values) {
            val child = context.units[cid] ?: continue
            if (child.alive && child.definition.combat != null && BuildingWork.isReady(child)) {
                val r = UnitCombat.range(child)
                if (r > best) best = r
            }
        }
        return best
    }

    private fun canUnitEngageTarget(
        attacker: MutableUnit,
        candidate: MutableUnit,
        input: Scenario,
        vision: com.rustedwarfare.reforge.core.knowledge.VisionSnapshot?,
    ): Boolean {
        if (attacker.definition.combat != null &&
            CombatTargetQuery.canEngageTarget(attacker, candidate, input.players, input.map, vision)
        ) return true
        if (attacker.attachmentIds.isNotEmpty()) {
            for (cid in attacker.attachmentIds.values) {
                val child = context.units[cid] ?: continue
                if (child.alive && child.definition.combat != null && BuildingWork.isReady(child) &&
                    CombatTargetQuery.canEngageTarget(child, candidate, input.players, input.map, vision)
                ) return true
            }
        }
        return false
    }

    private fun sightRadiusPx(unit: MutableUnit, map: MapDefinition): Double =
        (unit.definition.fogOfWarSightRange.coerceAtLeast(0) * map.tileWidth).toDouble()

    fun guardAlertRadius(unit: MutableUnit, map: MapDefinition): Double =
        maxOf(maxDirectWeaponRange(unit) + 120.0, sightRadiusPx(unit, map))

    fun guardLeashRadius(unit: MutableUnit, map: MapDefinition): Double =
        guardAlertRadius(unit, map) + 160.0

    private fun steerTacticalApproach(
        unit: MutableUnit,
        originMoveId: String,
        atStep: Long?,
        destination: Position,
        targetRange: Double,
        map: MapDefinition,
        executionStep: Long,
        reason: PathSearchReason,
        cohortEscort: Boolean = false,
        allowUnreachableBackoff: Boolean = (reason == PathSearchReason.ATTACK_PURSUIT),
    ): Boolean {
        if (unit.definition.movement.type == MovementType.NONE || UnitLocomotion.movement(unit).moveSpeed <= 0.0) return true
        unit.requestMovement(destination)
        val routeEnd = unit.moveTarget
        val reusable = if (routeEnd != null && unit.pathPoints.isNotEmpty()) {
            if (unit.birthRemaining > 0f) {
                routeEnd == destination
            } else if (targetRange > 0.0) {
                ScreenPlane.distanceSquared(routeEnd, destination) <= (targetRange + 12.0) * (targetRange + 12.0) &&
                    !PlanningCenterTerrain.intersects(context.planningTerrainFor(unit, map), routeEnd, context.routeRadius(unit))
            } else {
                trySpliceMovingTargetTail(
                    unit = unit,
                    map = map,
                    destination = destination,
                    executionStep = executionStep,
                    allowDetourHysteresis = true,
                    attackRange = targetRange,
                )
            }
        } else false
        if (reusable) return true
        val lastAttempt = unit.lastAttackPathAttemptStep
        if (lastAttempt != null && !context.currentStepState.movePlanning.hasPendingTactical(unit.unitId)) {
            if (lastAttempt == executionStep) return true
            if (allowUnreachableBackoff && executionStep < lastAttempt) return false
        }
        val mode = if (cohortEscort) TraversalMode.COHORT_ESCORT else TraversalMode.INDEPENDENT
        if (unit.birthRemaining > 0f) {
            unit.lastAttackPathAttemptStep = executionStep
            val baseContract = if (targetRange > 0.0) {
                MotionContract.rangeApproach(destination, targetRange, tracksRouteStall = false, enableLocalAvoidance = true)
            } else {
                MotionContract.pursuitPoint(destination)
            }
            val contract = if (mode == TraversalMode.INDEPENDENT) baseContract else baseContract.copy(traversalMode = mode)
            val hadLanding = unit.landingMember != null
            unit.updateNavigation {
                it.bindCommandTarget(
                    target = destination,
                    originMoveId = originMoveId,
                    originAtStep = atStep,
                    contract = contract,
                    followsManeuverRoute = false,
                    nearestMoveTarget = null,
                    nearestMoveIsGroup = false,
                    nearTargetTime = 0.0,
                    landingMember = null,
                )
            }
            if (hadLanding) context.currentStepState.landingOccupancy.update(unit)
            unit.adoptRoute(listOf(destination), context.commands.logicalRouteTarget(unit, destination), context.plannedKnowledgeRevision(unit), context.plannedBuildingRevision(unit))
            return true
        }
        val res = context.resolveBudgetedTacticalRoute(
            unit = unit,
            map = map,
            actionId = originMoveId,
            atStep = atStep,
            target = destination,
            reason = reason,
            executionStep = executionStep,
            targetRange = targetRange,
            isRepair = false,
        )
        return when (res) {
            TacticalRouteResolution.Pending -> true
            is TacticalRouteResolution.Unreachable -> {
                val disconnected = allowUnreachableBackoff && isDestinationDisconnected(unit, map, destination, attackRange = targetRange)
                unit.lastAttackPathAttemptStep = if (disconnected) {
                    executionStep + UNREACHABLE_BACKOFF_STEPS
                } else {
                    executionStep
                }
                unit.cancelRoute()
                false
            }
            is TacticalRouteResolution.Ready -> {
                unit.lastAttackPathAttemptStep = executionStep
                val endPos = res.points.last()
                val baseContract = if (targetRange > 0.0) {
                    MotionContract.rangeApproach(destination, targetRange, tracksRouteStall = false, enableLocalAvoidance = true)
                } else {
                    MotionContract.pursuitPoint(endPos)
                }
                val contract = if (mode == TraversalMode.INDEPENDENT) baseContract else baseContract.copy(traversalMode = mode)
                val hadLanding = unit.landingMember != null
                unit.updateNavigation {
                    it.bindCommandTarget(
                        target = endPos,
                        originMoveId = originMoveId,
                        originAtStep = atStep,
                        contract = contract,
                        followsManeuverRoute = false,
                        nearestMoveTarget = null,
                        nearestMoveIsGroup = false,
                        nearTargetTime = 0.0,
                        landingMember = null,
                    )
                }
                if (hadLanding) context.currentStepState.landingOccupancy.update(unit)
                unit.adoptRoute(
                    res.points,
                    context.commands.logicalRouteTarget(unit, endPos),
                    context.plannedKnowledgeRevision(unit),
                    context.plannedBuildingRevision(unit),
                )
                true
            }
        }
    }

    private fun updateAttackMoveRoute(unit: MutableUnit, input: Scenario, step: Step) {
        var task = unit.headTask ?: return
        val stepState = context.currentStepState
        val startedFromQueue = task.queuedPendingStart
        if (startedFromQueue) {
            task = task.copy(queuedPendingStart = false)
            unit.taskQueue = unit.taskQueue.replaceHead(task)
        }
        val goal = checkNotNull(task.target)
        val map = input.map
        val weaponRange = maxDirectWeaponRange(unit)

        if (weaponRange > 0.0) {
            val vision = context.matchRules.visionFor(unit.ownerPlayerId)
            val scanRadius = maxOf(weaponRange + 120.0, sightRadiusPx(unit, map))
            val retained = unit.tacticalCombatTargetId?.let { context.units[it] }?.takeIf {
                canUnitEngageTarget(unit, it, input, vision) &&
                    ScreenPlane.distanceSquared(unit.position, it.position) <= (scanRadius + 32.0) * (scanRadius + 32.0)
            }
            val enemy = retained ?: run {
                val ownTeam = CombatTargetQuery.teamId(unit, input.players)
                if (!context.combat.hasHostileOwnerBoxInRange(unit.ownerPlayerId, ownTeam, unit.position, scanRadius + 64.0, input.players)) {
                    null
                } else {
                    val scanRadiusSq = scanRadius * scanRadius
                    var best: MutableUnit? = null
                    var bestDistSq = Double.POSITIVE_INFINITY
                    context.spatialIndex.forEachInAllLayersCenterBoxUnordered(unit.position, scanRadius) { candidate ->
                        if (!canUnitEngageTarget(unit, candidate, input, vision)) return@forEachInAllLayersCenterBoxUnordered
                        val distSq = ScreenPlane.distanceSquared(unit.position, candidate.position)
                        if (distSq > scanRadiusSq) return@forEachInAllLayersCenterBoxUnordered
                        val cur = best
                        if (cur == null || distSq < bestDistSq || (distSq == bestDistSq && candidate.unitId < cur.unitId)) {
                            best = candidate
                            bestDistSq = distSq
                        }
                    }
                    best
                }
            }
            if (enemy != null) {
                val bomber = unit.definition.attackMovement == AttackMovementProfile.BOMBER
                val compositeRange = unit.definition.mech?.kind == MechKind.FOUR_LEGGED
                val stopRange = maxOf(12.0, weaponRange - 4.0)
                val enemyDistSq = ScreenPlane.distanceSquared(unit.position, enemy.position)
                if (!bomber && enemyDistSq <= stopRange * stopRange &&
                    (!compositeRange || NamedWeaponRuntime.inRange(unit, enemy, input.players, map))
                ) {
                    if (unit.tacticalCombatTargetId != enemy.unitId) {
                        unit.tacticalCombatTargetId = enemy.unitId
                        unit.lastAttackPathAttemptStep = null
                    }
                    stepState.movePlanning.cancel(unit.unitId)
                    stepState.pendingFlowStart.remove(unit.unitId)
                    val hadLanding = unit.landingMember != null
                    if (unit.moveTarget != null) {
                        unit.cancelRoute()
                    } else if (hadLanding) {
                        unit.updateNavigation { it.withLandingMember(null) }
                    }
                    if (hadLanding) stepState.landingOccupancy.update(unit)
                    if (unit.definition.combat?.rotateWithBody == true) {
                        AcceleratedSteering.turn(unit, enemy.position, step.delta, context.steeringFaultHook)
                    }
                    return
                }
                // ADR-022 / ENG-P026-004: Preserve shared flow-field guidance during medium/long-range ATTACK_MOVE
                // closing when the enemy lies roughly ahead along our active march direction, preventing hundreds of
                // units from abandoning the shared flow field on the same tick and triggering an A* pursuit storm.
                // Keep tacticalCombatTargetId unset while holding the shared flow field so an early ally kill
                // never triggers an unnecessary cancelRoute() on the still-valid shared march.
                val lm = unit.landingMember
                val activeMarchTarget = unit.moveTarget
                if (!bomber && context.trafficSeparationEnabled &&
                    lm != null && lm.claimed == null && !lm.parked &&
                    activeMarchTarget != null &&
                    lm.group.members.size >= ChunkedFlowFieldAdapter.MIN_GROUP_SIZE
                ) {
                    val holdFlowMinDist = maxOf(weaponRange * 1.45, 160.0)
                    if (enemyDistSq > holdFlowMinDist * holdFlowMinDist) {
                        val edx = enemy.position.x - unit.position.x
                        val edy = enemy.position.y - unit.position.y
                        val mdx = activeMarchTarget.x - unit.position.x
                        val mdy = activeMarchTarget.y - unit.position.y
                        val eLenSq = edx * edx + edy * edy
                        val mLenSq = mdx * mdx + mdy * mdy
                        val dot = edx * mdx + edy * mdy
                        // cos(35 deg) ~= 0.819 -> cos^2 >= 0.67
                        if (dot > 0.0 && dot * dot >= 0.67 * eLenSq * mLenSq &&
                            stepState.flowFields.fieldForUnit(unit, context.planningTerrainFor(unit, map)) != null
                        ) {
                            return
                        }
                    }
                }
                val targetChanged = unit.tacticalCombatTargetId != enemy.unitId
                if (targetChanged) {
                    unit.tacticalCombatTargetId = enemy.unitId
                    unit.lastAttackPathAttemptStep = null
                }
                // Throttle collective pursuit replanning for large ATTACK_MOVE cohorts once a route is already active.
                val savedGroup = stepState.queuedTaskGroups[task.actionId]
                val lastAttempt = unit.lastAttackPathAttemptStep
                if (!targetChanged && !bomber &&
                    savedGroup != null && savedGroup.members.size >= 8 &&
                    activeMarchTarget != null &&
                    unit.originMoveId == "${task.actionId}:engage" &&
                    lastAttempt != null &&
                    step.stepIndex - lastAttempt < 6L &&
                    !stepState.movePlanning.hasPendingTactical(unit.unitId)
                ) {
                    return
                }
                if (targetChanged || !stepState.movePlanning.hasPendingTactical(unit.unitId)) {
                    stepState.movePlanning.cancel(unit.unitId)
                }
                stepState.pendingFlowStart.remove(unit.unitId)
                val dest = if (bomber) FlightMotion.bomberAttackDestination(unit, enemy.position, map) else enemy.position
                val minTile = minOf(map.tileWidth, map.tileHeight).toDouble()
                val crossBankRange = maxOf(0.0, weaponRange - 8.0)
                val crossBankFallback = !bomber &&
                    enemy.definition.building == null &&
                    weaponRange > minTile &&
                    enemy.definition.movement.type != MovementType.AIR &&
                    enemy.definition.movement.type == unit.definition.movement.type &&
                    isDestinationDisconnected(unit, map, dest) &&
                    !isOutsideComponentAttackRange(unit, map, dest, crossBankRange)
                val approachRange = when {
                    bomber -> 0.0
                    enemy.definition.building != null -> crossBankRange
                    crossBankFallback -> crossBankRange
                    else -> 0.0
                }
                steerTacticalApproach(
                    unit = unit,
                    originMoveId = "${task.actionId}:engage",
                    atStep = task.atStep,
                    destination = dest,
                    targetRange = approachRange,
                    map = map,
                    executionStep = step.stepIndex,
                    reason = PathSearchReason.ATTACK_PURSUIT,
                    cohortEscort = task.cohortEscort,
                )
                return
            }
        }

        val wasEngaging = unit.tacticalCombatTargetId != null
        if (wasEngaging) {
            unit.tacticalCombatTargetId = null
            unit.lastAttackPathAttemptStep = null
            unit.cancelRoute()
        }
        if (unit.moveTarget == null && !stepState.movePlanning.pending(unit.unitId) && unit.unitId !in stepState.pendingFlowStart) {
            if (ScreenPlane.distanceSquared(unit.position, goal) <= 256.0) {
                stepState.queuedTaskGroups.remove(task.actionId)
                unit.taskQueue = unit.taskQueue.pop()
                return
            }
            if (wasEngaging || startedFromQueue) {
                val savedGroup = stepState.queuedTaskGroups[task.actionId]
                val resumeTask = if (savedGroup != null && task.target != savedGroup.click) {
                    task.copy(target = savedGroup.click).also { unit.taskQueue = unit.taskQueue.replaceHead(it) }
                } else {
                    task
                }
                context.commands.activatePointMarchTask(
                    unit,
                    resumeTask,
                    input,
                    stepState,
                    groupOverride = savedGroup,
                    emitOptimisticSteer = startedFromQueue,
                )
            } else {
                stepState.queuedTaskGroups.remove(task.actionId)
                unit.taskQueue = unit.taskQueue.pop()
            }
        }
    }

    private fun hasGuardRepairOrBuild(unit: MutableUnit): Boolean =
        BuildingWork.isReady(unit) &&
            unit.definition.maintenance != MaintenanceProfile.SCOUT_BOT &&
            (unit.definition.builder != null || unit.definition.maintenance == MaintenanceProfile.NATIVE_REPAIR_BAY)

    private fun guardWorkRange(unit: MutableUnit): Double {
        if (unit.definition.maintenance == MaintenanceProfile.NATIVE_REPAIR_BAY) return 230.0
        unit.definition.builder?.let { return it.range.toDouble() }
        return 0.0
    }

    private fun canGuardAssistUnit(worker: MutableUnit, target: MutableUnit, input: Scenario): Boolean {
        if (target === worker || !target.alive || target.reclaimed || target.carriedBy != null || target.attachment != null) return false
        if (target.health == null || target.definition.maximumHealth == null) return false
        if (!context.commands.isFriendly(worker.ownerPlayerId, target.ownerPlayerId, input.players)) return false
        val unfinished = !BuildingWork.isReady(target)
        val damaged = target.health!! < target.definition.maximumHealth!!
        if (!unfinished && !damaged) return false
        val builder = worker.definition.builder
        val authored = worker.definition.authoredMaintenance
        if (unfinished) {
            if (builder == null) return false
            return target.typeId in builder.buildingTypeIds || target.definition.building != null
        }
        if (authored != null) {
            return authored.canRepair(target.definition)
        }
        return builder != null
    }

    private fun findGuardAssistTarget(
        worker: MutableUnit,
        anchorPos: Position,
        preferredWard: MutableUnit?,
        searchRadius: Double,
        input: Scenario,
    ): MutableUnit? {
        if (preferredWard != null && canGuardAssistUnit(worker, preferredWard, input)) {
            return preferredWard
        }
        val searchRadiusSq = searchRadius * searchRadius
        var best: MutableUnit? = null
        var bestRank = Int.MAX_VALUE
        var bestDistSq = Double.POSITIVE_INFINITY
        context.spatialIndex.forEachInAllLayersCenterBoxUnordered(anchorPos, searchRadius) { candidate ->
            if (!canGuardAssistUnit(worker, candidate, input)) return@forEachInAllLayersCenterBoxUnordered
            if (ScreenPlane.distanceSquared(anchorPos, candidate.position) > searchRadiusSq) return@forEachInAllLayersCenterBoxUnordered
            val rank = if (!BuildingWork.isReady(candidate)) 0 else 1
            val distSq = ScreenPlane.distanceSquared(worker.position, candidate.position)
            val cur = best
            val better = if (cur == null) {
                true
            } else if (rank != bestRank) {
                rank < bestRank
            } else if (distSq != bestDistSq) {
                distSq < bestDistSq
            } else {
                candidate.unitId < cur.unitId
            }
            if (better) {
                best = candidate
                bestRank = rank
                bestDistSq = distSq
            }
        }
        return best
    }

    private fun performGuardAssistTick(worker: MutableUnit, target: MutableUnit, input: Scenario, delta: Double) {
        val profile = worker.definition.builder
        val headingDiff = if (profile != null) {
            val independentTurn = profile.independentNanoTurnSpeed
            if (independentTurn != null) {
                val cur = worker.nanoHeading ?: worker.heading
                val desired = ScreenPlane.desired(worker.position, target.position)
                val lim = independentTurn * delta
                val diff = ScreenPlane.difference(desired, cur)
                val next = ScreenPlane.normalize(cur + diff.coerceIn(-lim, lim))
                worker.nanoHeading = next
                ScreenPlane.difference(desired, next)
            } else {
                val turretName = profile.mainNanoTurret
                val slots = worker.namedWeaponSlots
                val combat = worker.definition.combat
                if (turretName != null && slots != null && combat?.namedWeapons != null) {
                    val assembly = combat.weaponAssembly
                    val slot = assembly.byName.getValue(turretName)
                    val st = slots[slot.index]
                    st.idleHold = 70f
                    val origin = NamedWeaponRuntime.pivotSlot(worker, assembly, slot, st)
                    OrdinaryWeapon.turnTo(worker, ScreenPlane.desired(origin, target.position), delta, st, slot.profile)
                } else {
                    AcceleratedSteering.turn(worker, target.position, delta, context.steeringFaultHook)
                }
            }
        } else 0.0
        if (kotlin.math.abs(headingDiff) >= 30.0) return

        worker.constructionWorking = true
        if (!BuildingWork.isReady(target)) {
            val site = target.definition.siteConstruction ?: return
            val techMult = when (target.definition.techLevel) {
                2 -> 0.5f
                3 -> 0.25f
                else -> 1f
            }
            val speedMult = profile?.buildSpeedMultiplier ?: 1f
            target.constructionProgress = minOf(1f, target.constructionProgress + site.rate * techMult * speedMult * delta.toFloat())
            if (BuildingWork.isReady(target)) {
                if (target.definition.building != null) {
                    context.matchRules.recordBuildingConstructedFromAssist(target.ownerPlayerId)
                }
                context.pendingEvents += Event("construction-completed", target.unitId)
            }
            return
        }
        val curHp = target.health ?: return
        val maxHp = target.definition.maximumHealth ?: return
        if (curHp >= maxHp) return
        val rate = if (worker.definition.maintenance == MaintenanceProfile.NATIVE_REPAIR_BAY) {
            0.2f
        } else {
            profile?.repairRate ?: 0.5f
        }
        val authored = worker.definition.authoredMaintenance != null
        val nextHp = if (authored) curHp + rate.toDouble() * delta else (curHp.toFloat() + rate * delta.toFloat()).toDouble()
        val capHp = if (authored) maxHp else maxHp.toFloat().toDouble()
        target.health = minOf(capHp, nextHp)
    }

    private fun updateGuardRoute(unit: MutableUnit, input: Scenario, step: Step) {
        var task = unit.headTask ?: return
        val map = input.map
        val stepState = context.currentStepState
        val alertRadius = guardAlertRadius(unit, map)
        val leashRadius = alertRadius + 160.0
        val weaponRange = maxDirectWeaponRange(unit)
        val vision = context.matchRules.visionFor(unit.ownerPlayerId)

        if (task.targetUnitId != null) {
            val rawWard = context.units[task.targetUnitId]
            val effectiveWard = rawWard?.let { rw -> rw.carriedBy?.let { context.units[it]?.takeIf { c -> c.alive } } ?: rw }
            if (rawWard == null || !rawWard.alive || rawWard.reclaimed ||
                effectiveWard == null ||
                !context.commands.isFriendly(unit.ownerPlayerId, rawWard.ownerPlayerId, input.players) ||
                !context.matchRules.isVisibleTo(unit.ownerPlayerId, effectiveWard.position, effectiveWard.nativeTransportPlacement)
            ) {
                unit.tacticalCombatTargetId = null
                unit.lastAttackPathAttemptStep = null
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                unit.cancelRoute()
                unit.taskQueue = unit.taskQueue.pop()
                return
            }
            val wardPos = Transport.queryPosition(effectiveWard, map)
            val escortRadius = maxOf(52.0, unit.definition.radius + effectiveWard.definition.radius + 26.0)
            val distToWard = kotlin.math.hypot(unit.position.x - wardPos.x, unit.position.y - wardPos.y)

            var returning = task.guardReturningToAnchor
            if (!returning && distToWard > alertRadius) {
                returning = true
                unit.tacticalCombatTargetId = null
                unit.lastAttackPathAttemptStep = null
                task = task.copy(guardReturningToAnchor = true)
                unit.taskQueue = unit.taskQueue.replaceHead(task)
            } else if (returning && distToWard <= escortRadius + 24.0) {
                returning = false
                task = task.copy(guardReturningToAnchor = false)
                unit.taskQueue = unit.taskQueue.replaceHead(task)
            }

            if (returning) {
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                steerTacticalApproach(
                    unit = unit,
                    originMoveId = "${task.actionId}:pullback",
                    atStep = task.atStep,
                    destination = wardPos,
                    targetRange = escortRadius,
                    map = map,
                    executionStep = step.stepIndex,
                    reason = PathSearchReason.USER_MOVE,
                    cohortEscort = task.cohortEscort,
                )
                return
            }

            if (weaponRange > 0.0) {
                val retained = unit.tacticalCombatTargetId?.let { context.units[it] }?.takeIf {
                    canUnitEngageTarget(unit, it, input, vision) &&
                        distToWard <= alertRadius
                }
                val enemy = retained ?: run {
                    val ownTeam = CombatTargetQuery.teamId(unit, input.players)
                    if (!context.combat.hasHostileOwnerBoxInRange(unit.ownerPlayerId, ownTeam, wardPos, alertRadius + 64.0, input.players)) {
                        null
                    } else {
                        val alertRadiusSq = alertRadius * alertRadius
                        var best: MutableUnit? = null
                        var bestDistSq = Double.POSITIVE_INFINITY
                        context.spatialIndex.forEachInAllLayersCenterBoxUnordered(wardPos, alertRadius) { candidate ->
                            if (!canUnitEngageTarget(unit, candidate, input, vision)) return@forEachInAllLayersCenterBoxUnordered
                            val distSq = ScreenPlane.distanceSquared(wardPos, candidate.position)
                            if (distSq > alertRadiusSq) return@forEachInAllLayersCenterBoxUnordered
                            val cur = best
                            if (cur == null || distSq < bestDistSq || (distSq == bestDistSq && candidate.unitId < cur.unitId)) {
                                best = candidate
                                bestDistSq = distSq
                            }
                        }
                        best
                    }
                }
                if (enemy != null) {
                    if (unit.tacticalCombatTargetId != enemy.unitId) {
                        unit.tacticalCombatTargetId = enemy.unitId
                        unit.lastAttackPathAttemptStep = null
                    }
                    stepState.movePlanning.cancel(unit.unitId)
                    stepState.pendingFlowStart.remove(unit.unitId)
                    val bomber = unit.definition.attackMovement == AttackMovementProfile.BOMBER
                    val stopRange = maxOf(12.0, weaponRange - 4.0)
                    if (!bomber && ScreenPlane.distanceSquared(unit.position, enemy.position) <= stopRange * stopRange) {
                        if (unit.moveTarget != null) unit.cancelRoute()
                        if (unit.definition.combat?.rotateWithBody == true) {
                            AcceleratedSteering.turn(unit, enemy.position, step.delta, context.steeringFaultHook)
                        }
                        return
                    }
                    val dest = if (bomber) FlightMotion.bomberAttackDestination(unit, enemy.position, map) else enemy.position
                    steerTacticalApproach(
                        unit = unit,
                        originMoveId = "${task.actionId}:intercept",
                        atStep = task.atStep,
                        destination = dest,
                        targetRange = if (bomber || enemy.definition.building == null) 0.0 else maxOf(0.0, weaponRange - 8.0),
                        map = map,
                        executionStep = step.stepIndex,
                        reason = PathSearchReason.ATTACK_PURSUIT,
                        cohortEscort = task.cohortEscort,
                    )
                    return
                } else if (unit.tacticalCombatTargetId != null) {
                    unit.tacticalCombatTargetId = null
                    unit.lastAttackPathAttemptStep = null
                    unit.cancelRoute()
                }
            }

            if (hasGuardRepairOrBuild(unit)) {
                val workRange = guardWorkRange(unit)
                val assistScan = minOf(alertRadius, maxOf(workRange + 48.0, escortRadius + workRange))
                val assist = findGuardAssistTarget(unit, wardPos, effectiveWard, assistScan, input)
                if (assist != null) {
                    val seaBonus = if (assist.definition.production?.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_SEA) 110.0 else 0.0
                    val effRange = workRange + seaBonus
                    if (ScreenPlane.distanceSquared(unit.position, assist.position) <= effRange * effRange) {
                        stepState.movePlanning.cancel(unit.unitId)
                        stepState.pendingFlowStart.remove(unit.unitId)
                        if (unit.moveTarget != null) unit.cancelRoute()
                        performGuardAssistTick(unit, assist, input, step.delta)
                        return
                    } else if (ScreenPlane.distanceSquared(wardPos, assist.position) <= alertRadius * alertRadius) {
                        steerTacticalApproach(
                            unit = unit,
                            originMoveId = "${task.actionId}:assist",
                            atStep = task.atStep,
                            destination = assist.position,
                            targetRange = maxOf(24.0, effRange * 0.85),
                            map = map,
                            executionStep = step.stepIndex,
                            reason = PathSearchReason.CONSTRUCTION_APPROACH,
                            cohortEscort = task.cohortEscort,
                        )
                        return
                    }
                }
            }

            if (distToWard > escortRadius + 16.0) {
                steerTacticalApproach(
                    unit = unit,
                    originMoveId = "${task.actionId}:escort",
                    atStep = task.atStep,
                    destination = wardPos,
                    targetRange = escortRadius,
                    map = map,
                    executionStep = step.stepIndex,
                    reason = PathSearchReason.USER_MOVE,
                    cohortEscort = task.cohortEscort,
                )
            } else {
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                if (unit.moveTarget != null) unit.cancelRoute()
            }
            return
        }

        // Ground point guard (`task.target != null`)
        val anchor = checkNotNull(task.target)
        val distToAnchor = kotlin.math.hypot(unit.position.x - anchor.x, unit.position.y - anchor.y)
        val settleRadius = 28.0
        val hysteresisResetRadius = maxOf(48.0, minOf(100.0, alertRadius * 0.4))

        var returning = task.guardReturningToAnchor
        if (!returning && distToAnchor > leashRadius) {
            returning = true
            unit.tacticalCombatTargetId = null
            unit.lastAttackPathAttemptStep = null
            task = task.copy(guardReturningToAnchor = true)
            unit.taskQueue = unit.taskQueue.replaceHead(task)
        } else if (returning && distToAnchor <= hysteresisResetRadius) {
            returning = false
            task = task.copy(guardReturningToAnchor = false)
            unit.taskQueue = unit.taskQueue.replaceHead(task)
        }

        if (returning) {
            stepState.movePlanning.cancel(unit.unitId)
            stepState.pendingFlowStart.remove(unit.unitId)
            steerTacticalApproach(
                unit = unit,
                originMoveId = "${task.actionId}:leash",
                atStep = task.atStep,
                destination = anchor,
                targetRange = settleRadius * 0.5,
                map = map,
                executionStep = step.stepIndex,
                reason = PathSearchReason.USER_MOVE,
                cohortEscort = task.cohortEscort,
            )
            return
        }

        if (weaponRange > 0.0) {
            val retained = unit.tacticalCombatTargetId?.let { context.units[it] }?.takeIf {
                canUnitEngageTarget(unit, it, input, vision) &&
                    distToAnchor <= leashRadius
            }
            val enemy = retained ?: run {
                val ownTeam = CombatTargetQuery.teamId(unit, input.players)
                if (!context.combat.hasHostileOwnerBoxInRange(unit.ownerPlayerId, ownTeam, anchor, alertRadius + 64.0, input.players)) {
                    null
                } else {
                    val alertRadiusSq = alertRadius * alertRadius
                    var best: MutableUnit? = null
                    var bestDistSq = Double.POSITIVE_INFINITY
                    context.spatialIndex.forEachInAllLayersCenterBoxUnordered(anchor, alertRadius) { candidate ->
                        if (!canUnitEngageTarget(unit, candidate, input, vision)) return@forEachInAllLayersCenterBoxUnordered
                        if (ScreenPlane.distanceSquared(anchor, candidate.position) > alertRadiusSq) return@forEachInAllLayersCenterBoxUnordered
                        val distSq = ScreenPlane.distanceSquared(unit.position, candidate.position)
                        val cur = best
                        if (cur == null || distSq < bestDistSq || (distSq == bestDistSq && candidate.unitId < cur.unitId)) {
                            best = candidate
                            bestDistSq = distSq
                        }
                    }
                    best
                }
            }
            if (enemy != null) {
                if (unit.tacticalCombatTargetId != enemy.unitId) {
                    unit.tacticalCombatTargetId = enemy.unitId
                    unit.lastAttackPathAttemptStep = null
                }
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                val bomber = unit.definition.attackMovement == AttackMovementProfile.BOMBER
                val stopRange = maxOf(12.0, weaponRange - 4.0)
                if (!bomber && ScreenPlane.distanceSquared(unit.position, enemy.position) <= stopRange * stopRange) {
                    if (unit.moveTarget != null) unit.cancelRoute()
                    if (unit.definition.combat?.rotateWithBody == true) {
                        AcceleratedSteering.turn(unit, enemy.position, step.delta, context.steeringFaultHook)
                    }
                    return
                }
                val dest = if (bomber) FlightMotion.bomberAttackDestination(unit, enemy.position, map) else enemy.position
                steerTacticalApproach(
                    unit = unit,
                    originMoveId = "${task.actionId}:intercept",
                    atStep = task.atStep,
                    destination = dest,
                    targetRange = if (bomber || enemy.definition.building == null) 0.0 else maxOf(0.0, weaponRange - 8.0),
                    map = map,
                    executionStep = step.stepIndex,
                    reason = PathSearchReason.ATTACK_PURSUIT,
                    cohortEscort = task.cohortEscort,
                )
                return
            } else if (unit.tacticalCombatTargetId != null) {
                unit.tacticalCombatTargetId = null
                unit.lastAttackPathAttemptStep = null
                unit.cancelRoute()
            }
        }

        if (distToAnchor > settleRadius + 8.0) {
            steerTacticalApproach(
                unit = unit,
                originMoveId = "${task.actionId}:anchor",
                atStep = task.atStep,
                destination = anchor,
                targetRange = settleRadius * 0.5,
                map = map,
                executionStep = step.stepIndex,
                reason = PathSearchReason.USER_MOVE,
                cohortEscort = task.cohortEscort,
            )
            return
        }

        stepState.movePlanning.cancel(unit.unitId)
        stepState.pendingFlowStart.remove(unit.unitId)
        if (unit.moveTarget != null) unit.cancelRoute()
        if (hasGuardRepairOrBuild(unit)) {
            val workRange = guardWorkRange(unit)
            val assist = findGuardAssistTarget(unit, unit.position, null, workRange + 110.0, input)
            if (assist != null) {
                val seaBonus = if (assist.definition.production?.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_SEA) 110.0 else 0.0
                val effRange = workRange + seaBonus
                if (ScreenPlane.distanceSquared(unit.position, assist.position) <= effRange * effRange) {
                    performGuardAssistTick(unit, assist, input, step.delta)
                }
            }
        }
    }

    private fun advanceUnloadTask(unit: MutableUnit, input: Scenario, executionStep: Long) {
        val task = unit.headTask ?: return
        val trState = unit.transportState
        if (trState == null || trState.passengerIds.isEmpty()) {
            context.currentStepState.movePlanning.cancel(unit.unitId)
            unit.cancelRoute()
            unit.taskQueue = unit.taskQueue.pop()
            return
        }
        val target = task.target
        if (target != null && !trState.unloading && ScreenPlane.distanceSquared(unit.position, target) > 24.0 * 24.0) {
            val reachable = steerTacticalApproach(
                unit = unit,
                originMoveId = "${task.actionId}:unload-approach",
                atStep = task.atStep,
                destination = target,
                targetRange = 16.0,
                map = input.map,
                executionStep = executionStep,
                reason = PathSearchReason.USER_MOVE,
            )
            if (!reachable) {
                unit.taskQueue = unit.taskQueue.pop()
                context.pendingEvents += Event("path-unreachable", unit.unitId)
            }
            return
        }
        context.currentStepState.movePlanning.cancel(unit.unitId)
        if (unit.moveTarget != null) unit.cancelRoute()
        if (!trState.unloading) {
            val err = Transport.requestUnload(unit, true, input.map)
            if (err != null) {
                unit.taskQueue = unit.taskQueue.pop()
                context.pendingEvents += Event("unload-blocked", unit.unitId)
            } else {
                context.pendingEvents += Event("unload-started", unit.unitId)
            }
        }
    }

    /**
     * Returns true only when [destination] (and its immediate building-footprint perimeter) has no
     * passable cell in the same connected terrain component as [unit]. Prevents false backoff when
     * targeting a reachable building whose center tile is blocked by its own footprint.
     */
    private fun corridorHalfWidthOf(unit: MutableUnit): Double = when (val shape = unit.definition.movementCollision) {
        is MovementCollisionShape.Rectangle -> minOf(shape.length, shape.width) * 0.5
        is MovementCollisionShape.Circle -> shape.radius
    }

    /**
     * O(1) bounding-box range pre-check: returns true when [destination] lies strictly beyond
     * [attackRange] from the entire bounding box of [unit]'s connected navigable component.
     */
    private fun isOutsideComponentAttackRange(
        unit: MutableUnit,
        map: MapDefinition,
        destination: Position,
        attackRange: Double,
    ): Boolean {
        if (attackRange <= 0.0) return false
        val terrain = context.planningTerrainFor(unit, map)
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        val uCol = MapBounds.cell(unit.position.x, terrain.tileWidth, w)
        val uRow = MapBounds.cell(unit.position.y, terrain.tileHeight, h)
        val corridorHalfW = corridorHalfWidthOf(unit)
        val useTwoByTwo = terrain.usesTwoByTwoForHalfWidth(corridorHalfW)
        val effRings = terrain.safeStrictRingsForHalfWidth(corridorHalfW)
        fun compAt(c: Int, r: Int): Int =
            if (useTwoByTwo) terrain.twoByTwoComponentId(c, r) else terrain.componentId(c, r, effRings)

        var startCol = uCol
        var startRow = uRow
        var startComp = compAt(uCol, uRow)
        if (startComp == 0) {
            outer@ for (dy in -2..2) {
                val nr = uRow + dy
                if (nr !in 0 until h) continue
                for (dx in -2..2) {
                    val nc = uCol + dx
                    if (nc !in 0 until w) continue
                    val c = compAt(nc, nr)
                    if (c != 0) {
                        startComp = c
                        startCol = nc
                        startRow = nr
                        break@outer
                    }
                }
            }
        }
        if (startComp == 0) return false
        val padTiles = if (effRings >= 2 || useTwoByTwo) 1 else 0
        val minDistSq = if (useTwoByTwo) {
            terrain.twoByTwoBoundsMinDistSq(startCol, startRow, destination, padTiles = padTiles)
        } else {
            terrain.componentBoundsMinDistSq(startCol, startRow, effRings, destination, padTiles = padTiles)
        }
        return minDistSq != null && minDistSq >= attackRange * attackRange
    }

    private fun isDestinationDisconnected(
        unit: MutableUnit,
        map: MapDefinition,
        destination: Position,
        attackRange: Double = 0.0,
    ): Boolean {
        if (attackRange > 0.0 && isOutsideComponentAttackRange(unit, map, destination, attackRange)) {
            return true
        }
        val terrain = context.planningTerrainFor(unit, map)
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        val uCol = MapBounds.cell(unit.position.x, terrain.tileWidth, w)
        val uRow = MapBounds.cell(unit.position.y, terrain.tileHeight, h)
        val corridorHalfW = corridorHalfWidthOf(unit)
        val useTwoByTwo = terrain.usesTwoByTwoForHalfWidth(corridorHalfW)
        val effRings = terrain.safeStrictRingsForHalfWidth(corridorHalfW)
        fun compAt(c: Int, r: Int): Int =
            if (useTwoByTwo) terrain.twoByTwoComponentId(c, r) else terrain.componentId(c, r, effRings)

        var startCol = uCol
        var startRow = uRow
        var startComp = compAt(uCol, uRow)
        if (startComp == 0) {
            outer@ for (dy in -2..2) {
                val nr = uRow + dy
                if (nr !in 0 until h) continue
                for (dx in -2..2) {
                    val nc = uCol + dx
                    if (nc !in 0 until w) continue
                    val c = compAt(nc, nr)
                    if (c != 0) {
                        startComp = c
                        startCol = nc
                        startRow = nr
                        break@outer
                    }
                }
            }
        }
        if (startComp == 0) return false
        val dCol = MapBounds.cell(destination.x, terrain.tileWidth, w)
        val dRow = MapBounds.cell(destination.y, terrain.tileHeight, h)
        val destBlocked = terrain.isBlocked(dCol, dRow)
        if (!destBlocked) {
            val startBaseComp = terrain.componentId(startCol, startRow, 1)
            val destBaseComp = terrain.componentId(dCol, dRow, 1)
            if (startBaseComp > 0 && destBaseComp > 0 && startBaseComp != destBaseComp) {
                return true
            }
            val destComp = compAt(dCol, dRow)
            if (destComp == startComp) return false
            if (destComp > 0) return true
            val minR = maxOf(0, dRow - 1)
            val maxR = minOf(h - 1, dRow + 1)
            val minC = maxOf(0, dCol - 1)
            val maxC = minOf(w - 1, dCol + 1)
            for (nr in minR..maxR) {
                for (nc in minC..maxC) {
                    if (compAt(nc, nr) == startComp &&
                        (destBaseComp == 0 || terrain.componentId(nc, nr, 1) == destBaseComp)
                    ) {
                        return false
                    }
                }
            }
            return true
        }
        val perimeterRadius = 4
        val minRow = maxOf(0, dRow - perimeterRadius)
        val maxRow = minOf(h - 1, dRow + perimeterRadius)
        val minCol = maxOf(0, dCol - perimeterRadius)
        val maxCol = minOf(w - 1, dCol + perimeterRadius)
        for (nr in minRow..maxRow) {
            for (nc in minCol..maxCol) {
                if (compAt(nc, nr) == startComp) return false
            }
        }
        return true
    }

    private companion object {
        const val UNREACHABLE_BACKOFF_STEPS: Long = 50L
    }
}
