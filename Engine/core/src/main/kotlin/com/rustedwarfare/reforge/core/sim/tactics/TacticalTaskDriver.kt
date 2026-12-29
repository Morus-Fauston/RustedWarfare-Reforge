package com.rustedwarfare.reforge.core.sim.tactics
import com.rustedwarfare.reforge.core.content.AttackMovementProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MechKind
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Per-step continuous tactical task state-machine driver (PATROL / ATTACK / ATTACK_MOVE /
 * GUARD / UNLOAD) extracted from legacy CommandExecution (ENG-P024-001 / ADR-020).
 */
internal class TacticalTaskDriver(private val context: SimulationContext) {
    private val guardAndUnload = GuardAndUnloadTaskDriver(context, this)
    private val reachability = TacticalEngagementReachability(context)
    fun updatePatrolRoute(unit: MutableUnit, map: MapDefinition, executionStep: Long, previousRequest: Boolean) {
        val enemy = context.combat.retainedPatrolTarget(unit)
        var task = unit.tasks.first()
        val multiple = unit.tasks.size > 1
        val leadingPatrolLegs = run {
            var c = 0
            for (t in unit.tasks) {
                if (t.kind == UnitTaskKind.PATROL && t.cohortMissionId == task.cohortMissionId) c++ else break
            }
            c
        }
        val cohortMission = if (leadingPatrolLegs > 1) {
            task.cohortMissionId?.let { context.currentStepState.cohortMissions.missionByPlayerAndId(unit.ownerPlayerId, it) }
                ?.takeIf { it.kind == CohortMissionKind.PATROL }
        } else null
        if (cohortMission != null) {
            val currentLegId = cohortMission.currentPatrolLeg()?.legId
            if (currentLegId != null && task.patrolLegId != null && task.patrolLegId != currentLegId) {
                val aligned = unit.taskQueue.rotatePatrolSegmentToLeg(cohortMission.missionId, currentLegId)
                if (aligned !== unit.taskQueue) {
                    unit.taskQueue = aligned
                    context.currentStepState.movePlanning.cancel(unit.unitId)
                    unit.cancelRoute()
                    task = unit.tasks.first()
                }
            }
        }
        var target = checkNotNull(task.target)
        if (cohortMission != null) {
            if (unit.unitId in cohortMission.currentlyInZoneUnitIds && enemy == null) {
                context.currentStepState.movePlanning.cancel(unit.unitId)
                unit.cancelRoute()
                return
            }
        } else {
            val rotateTrailingNonPatrol = leadingPatrolLegs == 1 && multiple &&
                (unit.tasks[1].kind != UnitTaskKind.PATROL || unit.tasks[1].cohortMissionId != task.cohortMissionId)
            val hasRotation = leadingPatrolLegs > 1 || rotateTrailingNonPatrol
            val capture = if (!previousRequest || context.combatFrame == 0 || context.combatFrame == 1)
                (if (hasRotation) 70.0 else 80.0) else 30.0
            val captureX = unit.position.x.toFloat() - target.x.toFloat()
            val captureY = unit.position.y.toFloat() - target.y.toFloat()
            if (captureX * captureX + captureY * captureY < capture.toFloat() * capture.toFloat()) {
                when {
                    leadingPatrolLegs > 1 -> unit.taskQueue = unit.taskQueue.rotatePatrolSegment(null)
                    rotateTrailingNonPatrol -> unit.taskQueue = unit.taskQueue.rotateHeadToTail()
                }
                context.currentStepState.movePlanning.cancel(unit.unitId)
                unit.cancelRoute()
                if (hasRotation || enemy == null) return
            }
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
                    it.bindCommandTarget(
                        target = target,
                        originMoveId = task.actionId,
                        originAtStep = task.atStep,
                        contract = contract,
                        landingMember = null,
                    )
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
            is TacticalRouteResolution.Unreachable -> {
                if (cohortMission != null && enemy == null) {
                    cohortMission.unreachableUnitIds.add(unit.unitId)
                    cohortMission.tempBlockedRevisionByUnit[unit.unitId] =
                        CohortReceptionEvaluator.terrainRevisionKey(context, unit)
                }
                unit.cancelRoute()
            }
            is TacticalRouteResolution.Ready -> {
                val baseContract = task.motionContract
                    ?: if (enemy == null) MotionContract.patrolLeg(target) else MotionContract.pursuitPoint(target)
                val contract = if (task.cohortEscort) baseContract.copy(traversalMode = TraversalMode.COHORT_ESCORT) else baseContract
                val queuedGroup = if (enemy == null) context.currentStepState.queuedTaskGroups[task.actionId] else null
                val landingMember = queuedGroup?.let { g ->
                    unit.landingMember?.takeIf { it.group === g && !it.parked } ?: LandingMember(g)
                }
                unit.updateNavigation {
                    it.bindCommandTarget(
                        target = target,
                        originMoveId = task.actionId,
                        originAtStep = task.atStep,
                        contract = contract,
                        landingMember = landingMember,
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
            CombatTargetQuery.canEngageTarget(unit, target, input.players, input.map, vision, context.currentStepState.slots)
        var target = context.units[command.targetUnitId]?.takeIf(::eligible)
        if (target == null) {
            val ownTeam = CombatTargetQuery.teamId(unit, input.players)
            target = if (unit.effectiveStats?.traits?.holdFire != true &&
                context.combat.hasHostileOwnerBoxInRange(unit.ownerPlayerId, ownTeam, unit.position, UnitCombat.range(unit) + 64.0, input.players)) {
                CombatTargetQuery.nearestEnemyInSpatialIndex(
                    actor = unit,
                    spatialIndex = context.spatialIndex,
                    players = input.players,
                    map = input.map,
                    vision = vision, slots = context.currentStepState.slots,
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
        val reach = UnitCombat.reach(unit, target, weapon.attackRange)
        if (!bomber && ScreenPlane.distanceSquared(unit.position, target.position) < reach * reach &&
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
            target.definition.building != null -> reach
            reach > minTile && isDestinationDisconnected(unit, map, destination) ->
                maxOf(0.0, reach - 8.0)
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
                UnitTaskKind.RALLY_WAIT -> {
                    if (head.queuedPendingStart) {
                        unit.taskQueue = unit.taskQueue.replaceHead(head.copy(queuedPendingStart = false))
                    }
                    val beforeSize = unit.taskQueue.size
                    updateRallyWaitRoute(unit, map, step.stepIndex)
                    if (unit.taskQueue.size < beforeSize) continue
                    return
                }
                UnitTaskKind.ATTACK -> {
                    if (head.queuedPendingStart) {
                        val targetId = head.targetUnitId
                        val vision = context.matchRules.visionFor(unit.ownerPlayerId)
                        val target = targetId?.let { context.units[it] }?.takeIf {
                            canUnitEngageTarget(unit, it, currentScenario, vision, manual = true)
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
                    guardAndUnload.updateGuardRoute(unit, currentScenario, step)
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                    if (unit.taskQueue.size < beforeSize) continue
                    return
                }
                UnitTaskKind.UNLOAD -> {
                    val beforeSize = unit.taskQueue.size
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    guardAndUnload.advanceUnloadTask(unit, currentScenario, step.stepIndex)
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                    if (unit.taskQueue.size < beforeSize) continue
                    return
                }
            }
        }
    }

    private fun updateRallyWaitRoute(unit: MutableUnit, map: MapDefinition, executionStep: Long) {
        val task = unit.tasks.firstOrNull() ?: return
        val target = checkNotNull(task.target)
        val mission = task.cohortMissionId?.let {
            context.currentStepState.cohortMissions.missionByPlayerAndId(unit.ownerPlayerId, it)
        }
        if (mission == null) {
            if (CohortReceptionEvaluator.isUnitInConnectedReceptionZone(context, unit, target, map, 75.0)) {
                context.currentStepState.movePlanning.cancel(unit.unitId)
                unit.cancelRoute()
                unit.taskQueue = unit.taskQueue.pop()
                return
            }
        } else if (unit.unitId in mission.currentlyInZoneUnitIds &&
            kotlin.math.hypot(unit.position.x - target.x, unit.position.y - target.y) <= 36.0
        ) {
            context.currentStepState.movePlanning.cancel(unit.unitId)
            unit.cancelRoute()
            return
        }
        unit.requestMovement(target)
        if (unit.moveTarget == target && unit.pathPoints.isNotEmpty()) return
        val res = context.resolveBudgetedTacticalRoute(
            unit = unit,
            map = map,
            actionId = task.actionId,
            atStep = task.atStep,
            target = target,
            reason = PathSearchReason.USER_MOVE,
            executionStep = executionStep,
            isRepair = false,
        )
        when (res) {
            TacticalRouteResolution.Pending -> Unit
            is TacticalRouteResolution.Unreachable -> {
                if (mission != null) {
                    mission.unreachableUnitIds.add(unit.unitId)
                    mission.tempBlockedRevisionByUnit[unit.unitId] =
                        CohortReceptionEvaluator.terrainRevisionKey(context, unit)
                }
                unit.cancelRoute()
            }
            is TacticalRouteResolution.Ready -> {
                val queuedGroup = context.currentStepState.queuedTaskGroups[task.actionId]
                val landingMember = queuedGroup?.let { g ->
                    unit.landingMember?.takeIf { it.group === g && !it.parked } ?: LandingMember(g)
                }
                val baseContract = task.motionContract ?: if (queuedGroup != null && task.cohortEscort) {
                    MotionContract.sharedCluster(target, traversalMode = TraversalMode.COHORT_ESCORT)
                } else {
                    MotionContract.patrolLeg(target)
                }
                val contract = if (task.cohortEscort) baseContract.copy(traversalMode = TraversalMode.COHORT_ESCORT) else baseContract
                unit.updateNavigation {
                    it.bindCommandTarget(
                        target = target,
                        originMoveId = task.actionId,
                        originAtStep = task.atStep,
                        contract = contract,
                        landingMember = landingMember,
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

    internal fun maxDirectWeaponRange(unit: MutableUnit): Double {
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

    internal fun canUnitEngageTarget(
        attacker: MutableUnit,
        candidate: MutableUnit,
        input: Scenario,
        vision: com.rustedwarfare.reforge.core.knowledge.VisionSnapshot?,
        manual: Boolean = false,
    ): Boolean {
        if (attacker.definition.combat != null &&
            CombatTargetQuery.canEngageTarget(attacker, candidate, input.players, input.map, vision, context.currentStepState.slots, manual)
        ) return true
        if (attacker.attachmentIds.isNotEmpty()) {
            for (cid in attacker.attachmentIds.values) {
                val child = context.units[cid] ?: continue
                if (child.alive && child.definition.combat != null && BuildingWork.isReady(child) &&
                    CombatTargetQuery.canEngageTarget(child, candidate, input.players, input.map, vision, context.currentStepState.slots, manual)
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

    internal fun steerTacticalApproach(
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
                FormationHoldCoordinator.recordOnTaskComplete(stepState.cohortMissions, unit, task)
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

    private fun isOutsideComponentAttackRange(
        unit: MutableUnit,
        map: MapDefinition,
        destination: Position,
        attackRange: Double,
    ): Boolean = reachability.isOutsideComponentAttackRange(unit, map, destination, attackRange)

    private fun isDestinationDisconnected(
        unit: MutableUnit,
        map: MapDefinition,
        destination: Position,
        attackRange: Double = 0.0,
    ): Boolean = reachability.isDestinationDisconnected(unit, map, destination, attackRange)

    private companion object {
        const val UNREACHABLE_BACKOFF_STEPS: Long = 50L
    }
}
