package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.navigation.FormationChokepointCoordinator
import com.rustedwarfare.reforge.core.sim.Position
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
 * Post-arrival formation heading alignment and flexible hold/return coordinator (`ENG-P032-005`).
 *
 * - Records terminal `(slot, headingDeg)` only when a formation task finishes with NO follow-up queued task.
 * - Smoothly aligns body heading using real `maxTurnSpeed` via [FormationChokepointCoordinator].
 * - Allows combat engagement while idle, then returns the unit to its slot once combat ends.
 * - Immediately releases hold on any new replacement order.
 */
internal object FormationHoldCoordinator {

    private const val RETURN_TO_SLOT_THRESHOLD = 18.0

    fun recordOnTaskComplete(registry: CohortMissionRegistry, unit: MutableUnit, completedTask: UnitTask) {
        val heading = completedTask.formationTargetHeading ?: return
        val target = completedTask.target ?: return
        if (unit.tasks.size > 1) {
            // Follow-up Shift-queued task exists; never block queue with formation hold.
            registry.formationHoldByUnit.remove(unit.unitId)
            return
        }
        registry.formationHoldByUnit[unit.unitId] = FormationHoldEntry(target, heading)
    }

    fun clearOnNewOrder(registry: CohortMissionRegistry, unitId: String) {
        registry.formationHoldByUnit.remove(unitId)
    }

    fun stepHoldAndAlignment(
        context: SimulationContext,
        unit: MutableUnit,
        currentScenario: Scenario,
        step: Step,
        stepState: StepState,
    ) {
        if (!unit.alive || unit.carriedBy != null || unit.reclaimed) return
        val head = unit.headTask
        if (head != null) {
            val targetHeading = head.formationTargetHeading
            val goal = head.target
            if (targetHeading != null && goal != null && unit.moveTarget == null && unit.tasks.size <= 1) {
                if (hypot(unit.position.x - goal.x, unit.position.y - goal.y) <= 20.0) {
                    FormationChokepointCoordinator.stepTerminalHeadingAlignment(unit, targetHeading, step.delta)
                }
            }
            return
        }
        val hold = stepState.cohortMissions.formationHoldByUnit[unit.unitId] ?: return
        if (unit.tacticalCombatTargetId != null || unit.attackCommand != null || unit.moveTarget != null) return
        if (stepState.movePlanning.pending(unit.unitId) || unit.unitId in stepState.pendingFlowStart) return

        val dist = hypot(unit.position.x - hold.slot.x, unit.position.y - hold.slot.y)
        if (dist > RETURN_TO_SLOT_THRESHOLD) {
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
            return
        }
        if (abs(ScreenPlane.difference(hold.headingDeg, unit.heading)) > 0.5) {
            FormationChokepointCoordinator.stepTerminalHeadingAlignment(unit, hold.headingDeg, step.delta)
        }
    }
}
