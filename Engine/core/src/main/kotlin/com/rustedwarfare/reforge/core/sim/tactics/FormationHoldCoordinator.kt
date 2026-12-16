package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.UnitTask
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Post-arrival formation heading alignment query and flexible hold/return coordinator.
 *
 * - Never writes `unit.heading` directly: exposes [desiredTerminalHeading] so
 *   `UnitMovementOrchestrator` executes real `maxTurnSpeed`, `canTurnInPlace`, capsule sweep
 *   collision, and turret/attachment synchronization.
 * - Immediately clears holds on death/reclaim/new order/unreachable return slot to avoid loops.
 */
internal object FormationHoldCoordinator {

    private const val RETURN_TO_SLOT_THRESHOLD = 18.0

    fun recordOnTaskComplete(registry: CohortMissionRegistry, unit: MutableUnit, completedTask: UnitTask) {
        val heading = completedTask.formationTargetHeading?.takeIf { it.isFinite() } ?: return
        val target = completedTask.target ?: return
        if (unit.tasks.size > 1) {
            registry.formationHoldByUnit.remove(unit.unitId)
            return
        }
        registry.formationHoldByUnit[unit.unitId] = FormationHoldEntry(target, ScreenPlane.normalize(heading))
    }

    fun clearOnNewOrder(registry: CohortMissionRegistry, unitId: String) {
        registry.formationHoldByUnit.remove(unitId)
    }

    fun desiredTerminalHeading(unit: MutableUnit, stepState: StepState): Double? {
        if (!unit.alive || unit.carriedBy != null || unit.reclaimed) return null
        if (unit.moveTarget != null || unit.speed != 0.0) return null
        if (unit.tacticalCombatTargetId != null || unit.attackCommand != null || unit.primaryCombatTargetId != null) {
            return null
        }
        val head = unit.headTask
        if (head != null) {
            val targetHeading = head.formationTargetHeading?.takeIf { it.isFinite() } ?: return null
            val goal = head.target ?: return null
            val allowedToAlign = when {
                head.kind == UnitTaskKind.PATROL -> {
                    val mid = head.cohortMissionId
                    val mission = mid?.let { stepState.cohortMissions.missionByPlayerAndId(unit.ownerPlayerId, it) }
                    mission != null && unit.unitId in mission.arrivedUnitIds
                }
                else -> unit.tasks.size <= 1
            }
            if (!allowedToAlign) return null
            if (hypot(unit.position.x - goal.x, unit.position.y - goal.y) > 48.0) return null
            val normalized = ScreenPlane.normalize(targetHeading)
            return normalized.takeIf { abs(ScreenPlane.difference(it, unit.heading)) > 0.5 }
        }
        val hold = stepState.cohortMissions.formationHoldByUnit[unit.unitId] ?: return null
        if (hypot(unit.position.x - hold.slot.x, unit.position.y - hold.slot.y) > RETURN_TO_SLOT_THRESHOLD) {
            return null
        }
        return hold.headingDeg.takeIf { abs(ScreenPlane.difference(it, unit.heading)) > 0.5 }
    }

    fun stepHoldReturn(
        context: SimulationContext,
        unit: MutableUnit,
        currentScenario: Scenario,
        step: Step,
        stepState: StepState,
    ) {
        if (!unit.alive || unit.carriedBy != null || unit.reclaimed) {
            stepState.cohortMissions.formationHoldByUnit.remove(unit.unitId)
            return
        }
        if (unit.headTask != null) return
        val hold = stepState.cohortMissions.formationHoldByUnit[unit.unitId] ?: return
        if (unit.tacticalCombatTargetId != null || unit.attackCommand != null || unit.moveTarget != null) return
        if (stepState.movePlanning.pending(unit.unitId) || unit.unitId in stepState.pendingFlowStart) return

        val dist = hypot(unit.position.x - hold.slot.x, unit.position.y - hold.slot.y)
        if (dist <= RETURN_TO_SLOT_THRESHOLD) return

        if (CohortReceptionEvaluator.isUnitGloballyDisconnected(context, unit, hold.slot, currentScenario.map)) {
            stepState.cohortMissions.formationHoldByUnit.remove(unit.unitId)
            return
        }
        val returnTask = UnitTask(
            actionId = "form-return:${step.stepIndex}:${unit.unitId}",
            kind = UnitTaskKind.MOVE,
            target = hold.slot,
            atStep = step.stepIndex,
            formationTargetHeading = hold.headingDeg,
        )
        unit.taskQueue = unit.taskQueue.append(returnTask)
        context.commands.activatePointMarchTask(
            unit = unit,
            task = returnTask,
            currentScenario = currentScenario,
            stepState = stepState,
        )
    }
}
