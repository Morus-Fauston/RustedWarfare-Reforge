package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.navigation.CohortCoordinator
import com.rustedwarfare.reforge.core.sim.CohortMissionKind
import com.rustedwarfare.reforge.core.sim.Event
import com.rustedwarfare.reforge.core.sim.RallyReleaseReason
import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import kotlin.math.hypot

/**
 * Evaluates explicit rally wait queue nodes (`FAST_60`, `STANDARD_85`, `FULL_100`) and
 * maintains double-layer straggler decoupling (`decoupledPacingUnitIds` vs `activeMembers`)
 * across cohort missions (`ENG-P032-003` / `ADR-026`).
 */
internal object CohortRallyCoordinator {
    private const val RECOUPLE_RADIUS = 180.0

    fun advanceCohortRalliesAndDecoupling(
        context: SimulationContext,
        state: StepState,
        map: MapDefinition,
        executionStep: Long,
    ) {
        val registry = state.cohortMissions
        if (registry.missions.isEmpty()) return

        for (mission in registry.missions.values) {
            updateDecoupledPacing(mission, state, registry)
            if (mission.kind != CohortMissionKind.RALLY_WAIT) continue
            evaluateRallyMission(context, state, map, executionStep, mission, registry)
        }
    }

    private fun updateDecoupledPacing(
        mission: CohortMissionRecord,
        state: StepState,
        registry: CohortMissionRegistry,
    ) {
        var anchorUnit: MutableUnit? = null
        for (uid in mission.activeMembers) {
            val u = state.units[uid] ?: continue
            if (!u.alive || u.carriedBy != null) continue
            if (!CohortCoordinator.isPeerPacingDecoupled(u) && uid !in mission.decoupledPacingUnitIds) {
                anchorUnit = u
                break
            }
        }
        for (uid in mission.activeMembers) {
            val u = state.units[uid] ?: continue
            if (!u.alive || u.carriedBy != null) continue
            val farBehind = anchorUnit != null && hypot(
                u.position.x - anchorUnit.position.x,
                u.position.y - anchorUnit.position.y,
            ) > 220.0
            val isLagging = !u.cohortEscortYielding &&
                u.moveTarget != null &&
                (u.stalledRouteTicks > 0L || u.speed < 0.15 || farBehind)
            val lagTicks = if (isLagging) {
                ((mission.stragglerLagTicksByUnit[uid] ?: 0) + 1).also {
                    mission.stragglerLagTicksByUnit[uid] = it
                }
            } else {
                if (u.stalledRouteTicks == 0L && !farBehind) {
                    mission.stragglerLagTicksByUnit.remove(uid)
                }
                mission.stragglerLagTicksByUnit[uid] ?: 0
            }
            val isStalledDecoupled = CohortCoordinator.isPeerPacingDecoupled(u) || lagTicks >= 90
            if (isStalledDecoupled) {
                if (mission.decoupledPacingUnitIds.add(uid)) {
                    registry.revision++
                }
            } else if (uid in mission.decoupledPacingUnitIds && u.stalledRouteTicks == 0L && lagTicks == 0) {
                val caughtUp = anchorUnit == null || hypot(
                    u.position.x - anchorUnit.position.x,
                    u.position.y - anchorUnit.position.y,
                ) <= RECOUPLE_RADIUS
                if (caughtUp && mission.decoupledPacingUnitIds.remove(uid)) {
                    registry.revision++
                }
            }
        }
    }

    private fun evaluateRallyMission(
        context: SimulationContext,
        state: StepState,
        map: MapDefinition,
        executionStep: Long,
        mission: CohortMissionRecord,
        registry: CohortMissionRegistry,
    ) {
        val allActiveUnits = ArrayList<MutableUnit>(mission.activeMembers.size)
        val rallyHeadUnits = ArrayList<MutableUnit>(mission.activeMembers.size)
        for (uid in mission.activeMembers) {
            val u = state.units[uid] ?: continue
            if (!u.alive || u.carriedBy != null) continue
            if (!hasRallyTask(u, mission.missionId)) continue
            allActiveUnits.add(u)
            val head = u.taskQueue.head
            if (head?.kind == UnitTaskKind.RALLY_WAIT && head.cohortMissionId == mission.missionId) {
                rallyHeadUnits.add(u)
            }
        }
        if (allActiveUnits.isEmpty()) return

        if (mission.rallyReleaseReason == RallyReleaseReason.RELEASED_MANUALLY) {
            releaseMission(allActiveUnits, mission, RallyReleaseReason.RELEASED_MANUALLY, state, registry)
            return
        }

        if (rallyHeadUnits.isEmpty()) return

        if (mission.rallyStartedStep < 0L) {
            mission.rallyStartedStep = executionStep
            registry.revision++
        }

        val anchor = mission.rallyAnchor ?: rallyHeadUnits[0].taskQueue.head?.target ?: return
        val radius = CohortReceptionEvaluator.computeReceptionRadius(allActiveUnits)
        val effectiveMembers = ArrayList<MutableUnit>(allActiveUnits.size)
        var arrivedEffectiveCount = 0
        for (i in 0 until allActiveUnits.size) {
            val u = allActiveUnits[i]
            if (u.unitId in mission.unreachableUnitIds) continue
            if (CohortReceptionEvaluator.isUnitGloballyDisconnected(context, u, anchor, map)) {
                mission.unreachableUnitIds.add(u.unitId)
                continue
            }
            effectiveMembers.add(u)
            val isHead = u.taskQueue.head?.let {
                it.kind == UnitTaskKind.RALLY_WAIT && it.cohortMissionId == mission.missionId
            } == true
            val alreadyArrived = u.unitId in mission.arrivedUnitIds
            val inZone = isHead && CohortReceptionEvaluator.isUnitInConnectedReceptionZone(context, u, anchor, map, radius)
            if (inZone && !alreadyArrived) {
                mission.recordRealArrival(u.unitId)
            }
            if (alreadyArrived || inZone) {
                arrivedEffectiveCount++
            }
        }

        var engagedCount = 0
        for (i in 0 until rallyHeadUnits.size) {
            val u = rallyHeadUnits[i]
            if (u.tacticalCombatTargetId != null || u.primaryCombatTargetId != null) {
                engagedCount++
            }
        }
        if (mission.rallyEngagedCount != engagedCount) {
            mission.rallyEngagedCount = engagedCount
            registry.revision++
        }

        val reachedThreshold = when (mission.rallyTier) {
            RallyThresholdTier.FULL_100 -> {
                val allInHead = rallyHeadUnits.size == allActiveUnits.size
                val allReachable = mission.unreachableUnitIds.isEmpty()
                val allArrived = allInHead && allReachable && arrivedEffectiveCount == allActiveUnits.size
                val shortfall = if (allArrived) 0 else (allActiveUnits.size - arrivedEffectiveCount).coerceAtLeast(0)
                if (mission.rallyMissingShortfallCount != shortfall) {
                    mission.rallyMissingShortfallCount = shortfall
                    registry.revision++
                }
                allArrived
            }
            RallyThresholdTier.FAST_60, RallyThresholdTier.STANDARD_85 -> {
                val eff = effectiveMembers.size
                val shortfall = mission.unreachableUnitIds.size
                if (mission.rallyMissingShortfallCount != shortfall) {
                    mission.rallyMissingShortfallCount = shortfall
                    registry.revision++
                }
                eff > 0 && arrivedEffectiveCount >= 1 &&
                    arrivedEffectiveCount.toDouble() / eff >= mission.rallyTier.ratio
            }
        }

        if (reachedThreshold) {
            releaseMission(allActiveUnits, mission, RallyReleaseReason.THRESHOLD_REACHED, state, registry)
            return
        }

        val timeout = mission.rallyTimeoutSteps
        if (mission.rallyTier != RallyThresholdTier.FULL_100 &&
            timeout != null &&
            executionStep - mission.rallyStartedStep >= timeout
        ) {
            releaseMission(allActiveUnits, mission, RallyReleaseReason.RELEASED_BY_TIMEOUT, state, registry)
        }
    }

    private fun hasRallyTask(unit: MutableUnit, missionId: Long): Boolean {
        val tasks = unit.taskQueue.tasks
        for (i in 0 until tasks.size) {
            val t = tasks[i]
            if (t.kind == UnitTaskKind.RALLY_WAIT && t.cohortMissionId == missionId) return true
        }
        return false
    }

    private fun releaseMission(
        units: List<MutableUnit>,
        mission: CohortMissionRecord,
        reason: RallyReleaseReason,
        state: StepState,
        registry: CohortMissionRegistry,
    ) {
        mission.rallyReleaseReason = reason
        for (i in 0 until units.size) {
            val u = units[i]
            val head = u.taskQueue.head
            val wasHead = head?.kind == UnitTaskKind.RALLY_WAIT && head.cohortMissionId == mission.missionId
            val tasks = u.taskQueue.tasks
            var rebuilt = UnitTaskQueue()
            for (ti in 0 until tasks.size) {
                val t = tasks[ti]
                if (!(t.kind == UnitTaskKind.RALLY_WAIT && t.cohortMissionId == mission.missionId)) {
                    rebuilt = rebuilt.append(t)
                }
            }
            u.taskQueue = rebuilt
            if (wasHead) {
                state.movePlanning.cancel(u.unitId)
                u.cancelRoute()
            }
        }
        state.pendingEvents.add(Event("cohort-rally-released:${reason.name.lowercase()}", mission.missionId.toString()))
        registry.revision++
    }
}
