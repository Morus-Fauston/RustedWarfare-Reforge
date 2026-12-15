package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.CohortMissionKind
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.StepState

/**
 * Coordinates 70% effective-body collective patrol leg rotation (`ENG-P032-002` / `ADR-026`).
 *
 * - Single-unit patrols and single-waypoint patrols preserve original individual semantics.
 * - Multi-waypoint cohort patrols advance at most 1 leg per step once >= 1 and >= 70% of
 *   effective reachable members enter the connected reception zone (with < 50% engaged,
 *   unless 100% of effective members have arrived).
 * - Trailing members redirect immediately without falsifying their individual arrival ledger.
 */
internal object CohortPatrolCoordinator {
    private const val PATROL_ARRIVAL_RATIO = 0.70
    private const val ENGAGED_HOLD_RATIO = 0.50

    fun advanceCohortPatrols(
        context: SimulationContext,
        state: StepState,
        map: MapDefinition,
        executionStep: Long,
    ) {
        val registry = state.cohortMissions
        if (registry.missions.isEmpty()) return

        for (mission in registry.missions.values) {
            if (mission.kind != CohortMissionKind.PATROL) continue
            if (mission.lastLegAdvanceStep == executionStep) continue

            val activeUnits = ArrayList<MutableUnit>(mission.activeMembers.size)
            for (uid in mission.activeMembers) {
                val u = state.units[uid] ?: continue
                if (!u.alive || u.carriedBy != null) continue
                val head = u.taskQueue.head ?: continue
                if (head.kind != UnitTaskKind.PATROL || head.cohortMissionId != mission.missionId) continue
                if (u.taskQueue.size <= 1) continue
                activeUnits.add(u)
            }
            if (activeUnits.isEmpty()) continue

            val anchor = activeUnits[0].taskQueue.head?.target ?: continue
            val status = CohortReceptionEvaluator.evaluate(context, mission, anchor, activeUnits, map)
            val effectiveCount = status.effectiveMembers.size
            if (effectiveCount == 0) continue

            val arrivedCount = status.arrivedEffectiveCount
            if (arrivedCount < 1) continue
            if (arrivedCount.toDouble() / effectiveCount < PATROL_ARRIVAL_RATIO) continue

            var engagedCount = 0
            for (i in 0 until effectiveCount) {
                val u = status.effectiveMembers[i]
                if (u.tacticalCombatTargetId != null || context.combat.retainedPatrolTarget(u) != null) {
                    engagedCount++
                }
            }
            val majorityEngaged = engagedCount.toDouble() / effectiveCount >= ENGAGED_HOLD_RATIO
            if (majorityEngaged && arrivedCount < effectiveCount) continue

            // Collective leg rotation: at most 1 leg per step, reset current-leg bitmaps cleanly.
            mission.lastLegAdvanceStep = executionStep
            val legCount = maxOf(2, activeUnits[0].taskQueue.size)
            val nextLeg = (mission.currentLegIndex + 1) % legCount
            if (nextLeg == 0) {
                mission.lapIndex++
            }
            mission.currentLegIndex = nextLeg
            mission.arrivedUnitIds.clear()
            mission.unreachableUnitIds.clear()

            for (i in 0 until activeUnits.size) {
                val u = activeUnits[i]
                val head = u.taskQueue.head ?: continue
                u.taskQueue = u.taskQueue.append(head).pop()
                state.movePlanning.cancel(u.unitId)
                u.cancelRoute()
            }
            registry.revision++
        }
    }
}
