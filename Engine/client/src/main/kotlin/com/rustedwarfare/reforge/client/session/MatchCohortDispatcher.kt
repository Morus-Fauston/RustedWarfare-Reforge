package com.rustedwarfare.reforge.client.session

import com.rustedwarfare.reforge.client.overlay.OrderRippleKind
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.AttackMoveAction
import com.rustedwarfare.reforge.core.sim.FormationSpec
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.PatrolAction
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
import com.rustedwarfare.reforge.core.sim.RallyWaitAction
import com.rustedwarfare.reforge.core.sim.ReleaseRallyAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.tactics.FormationPlanResult
import com.rustedwarfare.reforge.core.sim.tactics.FormationSlotPlanner

/**
 * Client-side cohort rally-wait, patrol, transport eligibility, and formation dispatch helper
 * extracted from [MatchOrderDispatcher] to keep dispatcher line counts well below the 950-line guard.
 */
internal class MatchCohortDispatcher(
    private val host: OrderDispatcherHost,
    private val orders: MatchOrderDispatcher,
) {
    val canFormationMove: Boolean
        get() {
            if (!host.isOpen || host.selectedIds.size < 2) return false
            var count = 0
            for (id in host.selectedIds) {
                val unit = host.frame.unitsById[id] ?: continue
                if (orders.canMove(unit) && orders.hasCombatWeapon(unit)) {
                    count++
                    if (count >= 2) return true
                }
            }
            return false
        }

    /** True when 2+ controllable mobile units (armed or unarmed) are selected for cohort commands. */
    val canCohortCommand: Boolean
        get() {
            if (!host.isOpen || host.selectedIds.size < 2) return false
            var count = 0
            for (id in host.selectedIds) {
                val unit = host.frame.unitsById[id] ?: continue
                if (orders.canMove(unit)) {
                    count++
                    if (count >= 2) return true
                }
            }
            return false
        }

    fun canBoardOwnTransport(transport: UnitObservation): Boolean {
        if (!host.isOpen || transport.transport == null) return false
        if (transport.unitId in host.selectedIds) return false
        return host.selectedIds.any { id ->
            val u = host.frame.unitsById[id] ?: return@any false
            orders.canMove(u) && host.scenario.unitDefinitions[u.typeId]?.building == null
        }
    }

    fun hasSelectedTransportForUnit(target: UnitObservation): Boolean {
        if (!host.isOpen || target.unitId in host.selectedIds) return false
        val targetDef = host.scenario.unitDefinitions[target.typeId] ?: return false
        if (targetDef.building != null || targetDef.movement.type == MovementType.NONE) return false
        return host.selectedIds.any { id ->
            val u = host.frame.unitsById[id] ?: return@any false
            host.isControllable(u) && u.transport != null
        }
    }

    fun patrol(
        position: Position,
        append: Boolean,
        members: Set<String> = host.selectedIds,
        cohortEscort: Boolean = false,
    ): ActionResult? {
        val batchId = if (members.size > 1) "cohort-patrol-${host.nextActionId()}" else null
        val res = orders.dispatch(members, orders::canMove) { id ->
            PatrolAction(
                actionId = host.nextActionId(),
                actorPlayerId = host.localPlayerId,
                unitId = id,
                target = position,
                append = append,
                world = host.world,
                cohortEscort = cohortEscort,
                cohortBatchId = batchId,
                worldId = host.activeWorldId,
            )
        }
        if (res is ActionResult.Accepted) {
            host.emitOrderRipple(position, OrderRippleKind.PATROL)
        }
        return res
    }
    fun rallyWait(
        position: Position,
        tier: RallyThresholdTier = RallyThresholdTier.STANDARD_85,
        append: Boolean = false,
        cohortEscort: Boolean = false,
        members: Set<String> = host.selectedIds,
    ): ActionResult? {
        val eligible = members.filterTo(LinkedHashSet()) { id ->
            host.frame.unitsById[id]?.let(orders::canMove) == true
        }
        val batchId = if (eligible.size > 1) "cohort-rally-${host.nextActionId()}" else null
        val moveGroup = if (cohortEscort && eligible.size >= 2) {
            host.requestGroupMove(eligible, position, cohortEscort = true)
        } else null
        val res = orders.dispatch(members, orders::canMove, moveGroup = moveGroup) { id ->
            RallyWaitAction(
                actionId = host.nextActionId(),
                actorPlayerId = host.localPlayerId,
                unitId = id,
                target = position,
                tier = tier,
                timeoutSteps = tier.defaultTimeoutSteps,
                world = host.world,
                cohortEscort = cohortEscort,
                append = append,
                cohortBatchId = batchId,
                worldId = host.activeWorldId,
            )
        }
        if (res is ActionResult.Accepted) {
            host.emitOrderRipple(position, OrderRippleKind.RALLY)
        }
        return res
    }

    fun releaseRally(missionId: Long): ActionResult? {
        if (!host.isOpen) return null
        return host.submitAction(
            ReleaseRallyAction(
                actionId = host.nextActionId(),
                actorPlayerId = host.localPlayerId,
                missionId = missionId,
                world = host.world,
                worldId = host.activeWorldId,
            ),
        )
    }

    fun previewFormation(
        spec: FormationSpec,
        members: Set<String> = host.selectedIds,
    ): FormationPlanResult {
        val selectedUnits = members.mapNotNull { host.frame.unitsById[it] }.filter { orders.canMove(it) }
        val inputs = FormationSlotPlanner.memberInputsFromObservations(selectedUnits, host.scenario.unitDefinitions)
        val mapW = host.activeMap.widthTiles.toDouble() * host.activeMap.tileWidth
        val mapH = host.activeMap.heightTiles.toDouble() * host.activeMap.tileHeight
        val isPassable = FormationSlotPlanner.fogSafePassable(host.observation, mapW, mapH)
        return FormationSlotPlanner.plan(inputs, spec, mapW, mapH, isPassable)
    }

    fun deployFormation(
        spec: FormationSpec,
        orderKind: UnitTaskKind = UnitTaskKind.MOVE,
        append: Boolean = false,
        cohortEscort: Boolean = false,
        members: Set<String> = host.selectedIds,
    ): ActionResult? {
        if (!host.isOpen) return null
        val plan = previewFormation(spec, members)
        if (plan.assignments.isEmpty()) {
            orders.clearLastCommandBatch()
            return null
        }
        val reachableAssignments = plan.assignments.filter { it.reachable }
        if (reachableAssignments.isEmpty()) {
            orders.clearLastCommandBatch()
            host.updateFeedback("path-unreachable", rejected = true)
            return null
        }
        val unplacedCount = plan.assignments.size - reachableAssignments.size
        val byId = reachableAssignments.associateBy { it.unitId }
        val batchId = if (byId.size > 1) "cohort-form-${host.nextActionId()}" else null
        val moveGroup = if (byId.size >= 2) {
            host.requestFormationGroupMove(
                slotsByUnit = byId.mapValues { it.value.slotPosition },
                midpoint = plan.midpoint,
                cohortEscort = cohortEscort,
            )
        } else null
        val res = orders.dispatch(byId.keys, orders::canMove, moveGroup = moveGroup) { id ->
            val slot = byId.getValue(id)
            when (orderKind) {
                UnitTaskKind.ATTACK_MOVE -> AttackMoveAction(
                    actionId = host.nextActionId(),
                    actorPlayerId = host.localPlayerId,
                    unitId = id,
                    target = slot.slotPosition,
                    world = host.world,
                    cohortEscort = cohortEscort,
                    append = append,
                    cohortBatchId = batchId,
                    formationTargetHeading = slot.facingAngle,
                    worldId = host.activeWorldId,
                )
                UnitTaskKind.PATROL -> PatrolAction(
                    actionId = host.nextActionId(),
                    actorPlayerId = host.localPlayerId,
                    unitId = id,
                    target = slot.slotPosition,
                    append = append,
                    world = host.world,
                    cohortEscort = cohortEscort,
                    cohortBatchId = batchId,
                    formationTargetHeading = slot.facingAngle,
                    worldId = host.activeWorldId,
                )
                else -> MoveAction(
                    actionId = host.nextActionId(),
                    actorPlayerId = host.localPlayerId,
                    unitId = id,
                    target = slot.slotPosition,
                    world = host.world,
                    cohortEscort = cohortEscort,
                    append = append,
                    cohortBatchId = batchId,
                    formationTargetHeading = slot.facingAngle,
                    worldId = host.activeWorldId,
                )
            }
        }
        if (res is ActionResult.Accepted) {
            val ripple = when (orderKind) {
                UnitTaskKind.ATTACK_MOVE -> OrderRippleKind.ATTACK_MOVE
                UnitTaskKind.PATROL -> OrderRippleKind.PATROL
                else -> OrderRippleKind.MOVE
            }
            host.emitOrderRipple(plan.midpoint, ripple)
            if (unplacedCount > 0) {
                host.updateFeedback("No destination for $unplacedCount", rejected = false)
            }
        }
        return res
    }
}
