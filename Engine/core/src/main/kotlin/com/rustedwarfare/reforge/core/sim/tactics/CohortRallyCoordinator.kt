package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.navigation.CohortCoordinator
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.sim.CohortMissionEvent
import com.rustedwarfare.reforge.core.sim.CohortMissionEventKind
import com.rustedwarfare.reforge.core.sim.CohortMissionKind
import com.rustedwarfare.reforge.core.sim.RallyReleaseReason
import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.UnitTask
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import kotlin.math.hypot

/**
 * Evaluates explicit rally wait queue nodes (`FAST_60`, `STANDARD_85`, `FULL_100`) and
 * maintains double-layer straggler decoupling wired into [CohortCoordinator] escort pacing.
 */
internal object CohortRallyCoordinator {
    private const val RECOUPLE_RADIUS = 180.0
    private const val STRAGGLER_LAG_DISTANCE = 220.0
    private const val STRAGGLER_DECOUPLE_TICKS = 90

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
        // Only evaluate straggler lag among members whose active head task is THIS mission.
        val headUnits = ArrayList<MutableUnit>(mission.activeMembers.size)
        for (uid in mission.activeMembers) {
            val u = state.units[uid] ?: continue
            if (!u.alive || u.carriedBy != null || u.ownerPlayerId != mission.actorPlayerId) continue
            val head = u.taskQueue.head
            if (head?.cohortMissionId == mission.missionId) {
                headUnits.add(u)
            }
        }
        if (headUnits.size < 2) {
            for (i in 0 until headUnits.size) {
                val u = headUnits[i]
                if (mission.decoupledPacingUnitIds.remove(u.unitId)) {
                    registry.bumpPlayerRevision(mission.actorPlayerId)
                }
                mission.stragglerLagTicksByUnit.remove(u.unitId)
                u.cohortPacingDecoupled = false
            }
            return
        }

        // Choose the active vanguard (smallest remaining distance to its head target) among non-decoupled peers.
        var vanguardUnit: MutableUnit? = null
        var bestRemaining = Double.POSITIVE_INFINITY
        for (i in 0 until headUnits.size) {
            val u = headUnits[i]
            if (CohortCoordinator.isPeerPacingDecoupled(u) || u.unitId in mission.decoupledPacingUnitIds) continue
            val goal = u.moveTarget ?: u.taskQueue.head?.target ?: continue
            val rem = if (u.unitId in mission.currentlyInZoneUnitIds && u.moveTarget == null) {
                0.0
            } else {
                hypot(goal.x - u.position.x, goal.y - u.position.y)
            }
            if (rem < bestRemaining) {
                bestRemaining = rem
                vanguardUnit = u
            }
        }

        for (i in 0 until headUnits.size) {
            val u = headUnits[i]
            val uid = u.unitId
            val goal = u.moveTarget ?: u.taskQueue.head?.target
            if (goal == null || (u.moveTarget == null && uid in mission.currentlyInZoneUnitIds)) {
                u.cohortPacingDecoupled = false
                mission.stragglerLagTicksByUnit.remove(uid)
                if (mission.decoupledPacingUnitIds.remove(uid)) {
                    registry.bumpPlayerRevision(mission.actorPlayerId)
                }
                continue
            }
            if (u.moveTarget == null) {
                u.cohortPacingDecoupled = false
                continue
            }
            val ownRem = hypot(goal.x - u.position.x, goal.y - u.position.y)
            val progressLag = if (vanguardUnit != null && vanguardUnit !== u) {
                (ownRem - bestRemaining) > STRAGGLER_LAG_DISTANCE
            } else {
                false
            }
            val genuinelyLagging = !u.cohortEscortYielding && (u.stalledRouteTicks > 0L || progressLag)
            val lagTicks = if (genuinelyLagging) {
                ((mission.stragglerLagTicksByUnit[uid] ?: 0) + 1).also {
                    mission.stragglerLagTicksByUnit[uid] = it
                }
            } else {
                if (u.stalledRouteTicks == 0L && !progressLag) {
                    mission.stragglerLagTicksByUnit.remove(uid)
                }
                mission.stragglerLagTicksByUnit[uid] ?: 0
            }
            val shouldDecouple = CohortCoordinator.isPeerPacingDecoupled(u) || lagTicks >= STRAGGLER_DECOUPLE_TICKS
            if (shouldDecouple) {
                u.cohortPacingDecoupled = true
                if (mission.decoupledPacingUnitIds.add(uid)) {
                    registry.bumpPlayerRevision(mission.actorPlayerId)
                }
            } else if (uid in mission.decoupledPacingUnitIds && u.stalledRouteTicks == 0L && lagTicks == 0) {
                val caughtUp = vanguardUnit == null ||
                    hypot(u.position.x - vanguardUnit.position.x, u.position.y - vanguardUnit.position.y) <= RECOUPLE_RADIUS ||
                    (ownRem - bestRemaining) <= RECOUPLE_RADIUS
                if (caughtUp) {
                    u.cohortPacingDecoupled = false
                    if (mission.decoupledPacingUnitIds.remove(uid)) {
                        registry.bumpPlayerRevision(mission.actorPlayerId)
                    }
                }
            } else if (uid !in mission.decoupledPacingUnitIds) {
                u.cohortPacingDecoupled = false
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
            if (!u.alive || u.carriedBy != null || u.ownerPlayerId != mission.actorPlayerId) continue
            if (!hasRallyTask(u, mission.missionId)) continue
            allActiveUnits.add(u)
            val head = u.taskQueue.head
            if (head?.kind == UnitTaskKind.RALLY_WAIT && head.cohortMissionId == mission.missionId) {
                rallyHeadUnits.add(u)
            }
        }
        if (allActiveUnits.isEmpty()) return

        val manualReleasePending = mission.rallyReleaseReason == RallyReleaseReason.RELEASED_MANUALLY
        if (!manualReleasePending && rallyHeadUnits.isEmpty()) return

        if (!manualReleasePending && mission.rallyStartedStep < 0L) {
            mission.rallyStartedStep = executionStep
            registry.bumpPlayerRevision(mission.actorPlayerId)
        }

        val anchor = mission.rallyAnchor
            ?: rallyHeadUnits.firstOrNull()?.taskQueue?.head?.target
            ?: allActiveUnits.firstOrNull()?.taskQueue?.tasks?.firstOrNull {
                it.kind == UnitTaskKind.RALLY_WAIT && it.cohortMissionId == mission.missionId
            }?.target
            ?: return
        val effectiveMembers = ArrayList<MutableUnit>(allActiveUnits.size)
        val unreachableNow = HashSet<String>()
        for (i in 0 until allActiveUnits.size) {
            val u = allActiveUnits[i]
            val revKey = context.plannedKnowledgeRevision(u) xor (context.plannedBuildingRevision(u) shl 16)
            val prevTempRev = mission.tempBlockedRevisionByUnit[u.unitId]
            if (prevTempRev != null && prevTempRev != revKey) {
                mission.tempBlockedRevisionByUnit.remove(u.unitId)
                mission.unreachableUnitIds.remove(u.unitId)
            }
            val disconnected = CohortReceptionEvaluator.isUnitGloballyDisconnected(context, u, anchor, map)
            if (disconnected || u.unitId in mission.tempBlockedRevisionByUnit) {
                unreachableNow.add(u.unitId)
                mission.unreachableUnitIds.add(u.unitId)
                mission.currentlyInZoneUnitIds.remove(u.unitId)
            } else {
                mission.unreachableUnitIds.remove(u.unitId)
                effectiveMembers.add(u)
            }
        }

        val radius = CohortReceptionEvaluator.computeReceptionRadius(effectiveMembers)
        var arrivedEffectiveCount = 0
        var currentlyInZoneEffectiveCount = 0
        for (i in 0 until effectiveMembers.size) {
            val u = effectiveMembers[i]
            val isHead = u.taskQueue.head?.let {
                it.kind == UnitTaskKind.RALLY_WAIT && it.cohortMissionId == mission.missionId
            } == true
            val alreadyArrived = u.unitId in mission.arrivedUnitIds
            val inZone = isHead && CohortReceptionEvaluator.isUnitInConnectedReceptionZone(context, u, anchor, map, radius)
            if (inZone) {
                mission.currentlyInZoneUnitIds.add(u.unitId)
                currentlyInZoneEffectiveCount++
                if (!alreadyArrived) {
                    mission.recordRealArrival(u.unitId)
                    registry.bumpPlayerRevision(mission.actorPlayerId)
                }
            } else {
                if (mission.currentlyInZoneUnitIds.remove(u.unitId)) {
                    registry.bumpPlayerRevision(mission.actorPlayerId)
                }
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
            registry.bumpPlayerRevision(mission.actorPlayerId)
        }

        val reachedThreshold = when (mission.rallyTier) {
            RallyThresholdTier.FULL_100 -> {
                val allInHead = rallyHeadUnits.size == allActiveUnits.size
                val allReachable = unreachableNow.isEmpty()
                // FULL_100 strictly requires ALL active members currently inside the zone simultaneously.
                val allPresent = allInHead && allReachable && currentlyInZoneEffectiveCount == allActiveUnits.size
                val shortfall = if (allPresent) 0 else (allActiveUnits.size - currentlyInZoneEffectiveCount).coerceAtLeast(0)
                if (mission.rallyMissingShortfallCount != shortfall) {
                    mission.rallyMissingShortfallCount = shortfall
                    registry.bumpPlayerRevision(mission.actorPlayerId)
                }
                allPresent
            }
            RallyThresholdTier.FAST_60, RallyThresholdTier.STANDARD_85 -> {
                val eff = effectiveMembers.size
                val shortfall = unreachableNow.size
                if (mission.rallyMissingShortfallCount != shortfall) {
                    mission.rallyMissingShortfallCount = shortfall
                    registry.bumpPlayerRevision(mission.actorPlayerId)
                }
                eff > 0 && arrivedEffectiveCount >= 1 &&
                    arrivedEffectiveCount.toDouble() / eff >= mission.rallyTier.ratio
            }
        }

        if (manualReleasePending) {
            val reportedArrived = if (mission.rallyTier == RallyThresholdTier.FULL_100) {
                currentlyInZoneEffectiveCount
            } else {
                arrivedEffectiveCount
            }
            releaseMission(
                units = allActiveUnits,
                mission = mission,
                reason = RallyReleaseReason.RELEASED_MANUALLY,
                executionStep = executionStep,
                arrivedCount = reportedArrived,
                effectiveCount = effectiveMembers.size,
                state = state,
                registry = registry,
            )
            return
        }

        if (reachedThreshold) {
            val reportedArrived = if (mission.rallyTier == RallyThresholdTier.FULL_100) {
                currentlyInZoneEffectiveCount
            } else {
                arrivedEffectiveCount
            }
            releaseMission(
                units = allActiveUnits,
                mission = mission,
                reason = RallyReleaseReason.THRESHOLD_REACHED,
                executionStep = executionStep,
                arrivedCount = reportedArrived,
                effectiveCount = effectiveMembers.size,
                state = state,
                registry = registry,
            )
            return
        }

        val effectiveTimeout = if (mission.rallyTier == RallyThresholdTier.FULL_100) {
            null
        } else {
            mission.rallyTimeoutSteps ?: mission.rallyTier.defaultTimeoutSteps
        }
        if (effectiveTimeout != null && executionStep - mission.rallyStartedStep >= effectiveTimeout) {
            releaseMission(
                units = allActiveUnits,
                mission = mission,
                reason = RallyReleaseReason.RELEASED_BY_TIMEOUT,
                executionStep = executionStep,
                arrivedCount = arrivedEffectiveCount,
                effectiveCount = effectiveMembers.size,
                state = state,
                registry = registry,
            )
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

    private fun isSameCohortPreRallyMove(
        task: UnitTask,
        rallyMission: CohortMissionRecord,
        registry: CohortMissionRegistry,
    ): Boolean {
        if (task.kind != UnitTaskKind.MOVE && task.kind != UnitTaskKind.ATTACK_MOVE) return false
        val preMid = task.cohortMissionId ?: return false
        val preMission = registry.missionByPlayerAndId(rallyMission.actorPlayerId, preMid) ?: return false
        return preMission.initialMemberIds.size >= 2 &&
            preMission.initialMemberIds == rallyMission.initialMemberIds
    }

    private fun releaseMission(
        units: List<MutableUnit>,
        mission: CohortMissionRecord,
        reason: RallyReleaseReason,
        executionStep: Long,
        arrivedCount: Int,
        effectiveCount: Int,
        state: StepState,
        registry: CohortMissionRegistry,
    ) {
        mission.rallyReleaseReason = reason
        for (i in 0 until units.size) {
            val u = units[i]
            if (u.ownerPlayerId != mission.actorPlayerId) continue
            u.cohortPacingDecoupled = false
            val tasks = u.taskQueue.tasks
            val rallyIdx = tasks.indexOfFirst { it.kind == UnitTaskKind.RALLY_WAIT && it.cohortMissionId == mission.missionId }
            if (rallyIdx < 0) continue

            // Skip stale pre-rally point-march legs ONLY when all preceding tasks belong to the exact same
            // cohort approach; never delete independent solo/foreign Move or Guard/Build/Repair/Load work.
            val skipPrecedingPointMarches = rallyIdx > 0 && (0 until rallyIdx).all {
                isSameCohortPreRallyMove(tasks[it], mission, registry)
            }
            val affectedHead = rallyIdx == 0 || skipPrecedingPointMarches

            var rebuilt = UnitTaskQueue()
            for (ti in 0 until tasks.size) {
                if (ti == rallyIdx) {
                    state.queuedTaskGroups.remove(tasks[ti].actionId)
                    continue
                }
                if (skipPrecedingPointMarches && ti < rallyIdx) {
                    state.queuedTaskGroups.remove(tasks[ti].actionId)
                    continue
                }
                rebuilt = rebuilt.append(tasks[ti])
            }
            u.taskQueue = rebuilt
            if (affectedHead) {
                state.movePlanning.cancel(u.unitId)
                state.pendingFlowStart.remove(u.unitId)
                u.cancelRoute()
            }
        }
        state.pendingCohortMissionEvents.add(
            CohortMissionEvent(
                kind = CohortMissionEventKind.RALLY_RELEASED,
                missionId = mission.missionId,
                ownerPlayerId = mission.actorPlayerId,
                stepIndex = executionStep,
                rallyTier = mission.rallyTier,
                releaseReason = reason,
                arrivedCount = arrivedCount,
                effectiveCount = effectiveCount,
                missingShortfallCount = mission.rallyMissingShortfallCount,
            ),
        )
        registry.bumpPlayerRevision(mission.actorPlayerId)
    }
}
