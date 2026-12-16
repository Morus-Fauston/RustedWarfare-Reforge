package com.rustedwarfare.reforge.client.session

import com.rustedwarfare.reforge.client.overlay.OrderRippleKind
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.AttackMoveAction
import com.rustedwarfare.reforge.core.sim.FormationSpec
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.PatrolAction
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
import com.rustedwarfare.reforge.core.sim.RallyWaitAction
import com.rustedwarfare.reforge.core.sim.ReleaseRallyAction
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.tactics.FormationPlanResult
import com.rustedwarfare.reforge.core.sim.tactics.FormationSlotPlanner

/**
 * Client-side cohort rally-wait and formation dispatch helper extracted from [MatchOrderDispatcher]
 * to keep dispatcher line counts well below the 950-line monolith guard (`ENG-P032-003` / `004`).
 */
internal class MatchCohortDispatcher(
    private val host: OrderDispatcherHost,
    private val orders: MatchOrderDispatcher,
) {
    fun rallyWait(
        position: Position,
        tier: RallyThresholdTier = RallyThresholdTier.STANDARD_85,
        append: Boolean = false,
        cohortEscort: Boolean = false,
        members: Set<String> = host.selectedIds,
    ): ActionResult? {
        val batchId = if (members.size > 1) "cohort-rally-${host.nextActionId()}" else null
        val res = orders.dispatch(members, orders::canMove) { id ->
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
            ),
        )
    }

    fun previewFormation(
        spec: FormationSpec,
        members: Set<String> = host.selectedIds,
    ): FormationPlanResult {
        val selectedUnits = members.mapNotNull { host.frame.unitsById[it] }.filter { orders.canMove(it) }
        val inputs = FormationSlotPlanner.memberInputsFromObservations(selectedUnits, host.scenario.unitDefinitions)
        val mapW = host.scenario.map.widthTiles.toDouble() * host.scenario.map.tileWidth
        val mapH = host.scenario.map.heightTiles.toDouble() * host.scenario.map.tileHeight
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
        if (plan.assignments.isEmpty()) return null
        val reachableAssignments = plan.assignments.filter { it.reachable }
        if (reachableAssignments.isEmpty()) return null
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
                )
            }
        }
        if (res is ActionResult.Accepted) {
            val ripple = when (orderKind) {
                UnitTaskKind.ATTACK_MOVE -> OrderRippleKind.ATTACK_MOVE
                UnitTaskKind.PATROL -> OrderRippleKind.RALLY
                else -> OrderRippleKind.MOVE
            }
            host.emitOrderRipple(plan.midpoint, ripple)
        }
        return res
    }
}
