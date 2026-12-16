package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.CohortMissionKind
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.StepState

/**
 * Coordinates 70% effective-body collective patrol leg rotation.
 *
 * - Supports both shared-waypoint patrols and wide multi-slot formation patrols.
 * - Uses in-place patrol-segment rotation so full 29-item queues never drop the head waypoint
 *   and non-patrol trailing tasks never pollute lap leg counts.
 * - Holds rotation when >= 50% of effective members are engaged unless 100% of effective members
 *   have genuinely arrived in the current leg reception zone.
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
                if (!ScheduledCommandCapacityValidator.isUnitCommandActive(u) || u.carriedBy != null || u.ownerPlayerId != mission.actorPlayerId) continue
                val head = u.taskQueue.head ?: continue
                if (head.kind != UnitTaskKind.PATROL || head.cohortMissionId != mission.missionId) continue
                if (leadingPatrolLegCount(u, mission.missionId) <= 1) continue
                activeUnits.add(u)
            }
            if (activeUnits.isEmpty()) continue

            val currentLeg = mission.currentPatrolLeg()
            val targetLegId = currentLeg?.legId
            if (targetLegId != null) {
                for (i in 0 until activeUnits.size) {
                    val u = activeUnits[i]
                    val head = u.taskQueue.head ?: continue
                    if (head.patrolLegId != null && head.patrolLegId != targetLegId) {
                        val aligned = u.taskQueue.rotatePatrolSegmentToLeg(mission.missionId, targetLegId)
                        if (aligned !== u.taskQueue) {
                            u.taskQueue = aligned
                            state.movePlanning.cancel(u.unitId)
                            u.cancelRoute()
                        }
                    }
                }
            }
            val sharedAnchor: Position = currentLeg?.commonAnchor ?: activeUnits[0].taskQueue.head?.target ?: continue
            val perUnitAnchors: Map<String, Position>? = if (currentLeg != null && currentLeg.hasDistinctSlots) {
                val mapSlots = HashMap<String, Position>(activeUnits.size * 2)
                for (i in 0 until activeUnits.size) {
                    val u = activeUnits[i]
                    val slot = u.taskQueue.head?.target ?: currentLeg.slotByUnitId[u.unitId] ?: sharedAnchor
                    mapSlots[u.unitId] = slot
                }
                mapSlots
            } else null

            val status = CohortReceptionEvaluator.evaluate(
                context = context,
                mission = mission,
                sharedAnchor = sharedAnchor,
                activeUnits = activeUnits,
                map = map,
                perUnitAnchors = perUnitAnchors,
            )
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
            if (majorityEngaged && status.currentlyInZoneEffectiveCount < effectiveCount) continue

            val legCount = maxOf(
                2,
                if (mission.patrolLegs.size >= 2) mission.patrolLegs.size else leadingPatrolLegCount(activeUnits[0], mission.missionId),
            )
            mission.lastLegAdvanceStep = executionStep
            val nextLeg = (mission.currentLegIndex + 1) % legCount
            if (nextLeg == 0) {
                mission.sealCurrentLapAndAdvance()
            }
            mission.currentLegIndex = nextLeg
            mission.arrivedUnitIds.clear()
            mission.currentlyInZoneUnitIds.clear()
            mission.unreachableUnitIds.clear()
            mission.tempBlockedRevisionByUnit.clear()

            for (i in 0 until activeUnits.size) {
                val u = activeUnits[i]
                u.taskQueue = u.taskQueue.rotatePatrolSegment(mission.missionId)
                state.movePlanning.cancel(u.unitId)
                u.cancelRoute()
            }
            registry.bumpPlayerRevision(mission.actorPlayerId)
        }
    }

    internal fun leadingPatrolLegCount(unit: MutableUnit, missionId: Long): Int {
        val tasks = unit.taskQueue.tasks
        var count = 0
        while (count < tasks.size) {
            val t = tasks[count]
            if (t.kind != UnitTaskKind.PATROL || t.cohortMissionId != missionId) break
            count++
        }
        return count
    }
}
