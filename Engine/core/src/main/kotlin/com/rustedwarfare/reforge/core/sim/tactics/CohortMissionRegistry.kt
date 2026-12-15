package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.navigation.GroupMoveRequest
import com.rustedwarfare.reforge.core.sim.CohortMissionKind
import com.rustedwarfare.reforge.core.sim.CohortMissionSummary
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RallyReleaseReason
import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
import com.rustedwarfare.reforge.core.sim.UnitTask
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import java.util.IdentityHashMap

internal enum class CohortDetachReason {
    DEAD,
    UNAVAILABLE,
    REORDERED,
    COMPLETED,
}

internal class CohortMissionRecord(
    val missionId: Long,
    val actorPlayerId: String,
    val kind: CohortMissionKind,
    initialMembers: Set<String>,
    waypoints: List<Position> = emptyList(),
) {
    val initialMemberIds: Set<String> = LinkedHashSet(initialMembers)
    val activeMembers: LinkedHashSet<String> = LinkedHashSet(initialMembers)
    var currentLegIndex: Int = 0
    var lapIndex: Int = 0
    var lastLegAdvanceStep: Long = -1L
    val arrivedUnitIds: LinkedHashSet<String> = LinkedHashSet()
    val individualArrivalCountByUnit: LinkedHashMap<String, Int> = LinkedHashMap()
    val unreachableUnitIds: LinkedHashSet<String> = LinkedHashSet()
    val detachedReasons: LinkedHashMap<String, CohortDetachReason> = LinkedHashMap()
    val decoupledPacingUnitIds: LinkedHashSet<String> = LinkedHashSet()
    val stragglerLagTicksByUnit: LinkedHashMap<String, Int> = LinkedHashMap()
    val waypoints: MutableList<Position> = ArrayList(waypoints)
    var rallyTier: RallyThresholdTier = RallyThresholdTier.STANDARD_85
    var rallyTimeoutSteps: Long? = null
    var rallyStartedStep: Long = -1L
    var rallyReleaseReason: RallyReleaseReason = RallyReleaseReason.WAITING
    var rallyEngagedCount: Int = 0
    var rallyMissingShortfallCount: Int = 0
    var rallyAnchor: Position? = waypoints.firstOrNull()

    fun recordRealArrival(unitId: String) {
        if (arrivedUnitIds.add(unitId)) {
            individualArrivalCountByUnit[unitId] = (individualArrivalCountByUnit[unitId] ?: 0) + 1
        }
    }

    fun copyForFork(): CohortMissionRecord =
        CohortMissionRecord(missionId, actorPlayerId, kind, initialMemberIds, waypoints).also { copy ->
            copy.activeMembers.clear()
            copy.activeMembers.addAll(activeMembers)
            copy.currentLegIndex = currentLegIndex
            copy.lapIndex = lapIndex
            copy.lastLegAdvanceStep = lastLegAdvanceStep
            copy.arrivedUnitIds.addAll(arrivedUnitIds)
            copy.individualArrivalCountByUnit.putAll(individualArrivalCountByUnit)
            copy.unreachableUnitIds.addAll(unreachableUnitIds)
            copy.detachedReasons.putAll(detachedReasons)
            copy.decoupledPacingUnitIds.addAll(decoupledPacingUnitIds)
            copy.stragglerLagTicksByUnit.putAll(stragglerLagTicksByUnit)
            copy.rallyTier = rallyTier
            copy.rallyTimeoutSteps = rallyTimeoutSteps
            copy.rallyStartedStep = rallyStartedStep
            copy.rallyReleaseReason = rallyReleaseReason
            copy.rallyEngagedCount = rallyEngagedCount
            copy.rallyMissingShortfallCount = rallyMissingShortfallCount
            copy.rallyAnchor = rallyAnchor
        }

    fun toSummary(): CohortMissionSummary {
        var arrived = 0
        for (uid in arrivedUnitIds) {
            if (uid in activeMembers) arrived++
        }
        val activeCount = activeMembers.size
        val inTransit = (activeCount - arrived).coerceAtLeast(0)
        return CohortMissionSummary(
            missionId = missionId,
            kind = kind,
            activeMemberCount = activeCount,
            arrivedCount = arrived,
            inTransitCount = inTransit,
            currentLegIndex = currentLegIndex,
            lapIndex = lapIndex,
            rallyTier = if (kind == CohortMissionKind.RALLY_WAIT) rallyTier else null,
            rallyReleaseReason = if (kind == CohortMissionKind.RALLY_WAIT) rallyReleaseReason else null,
            decoupledCount = decoupledPacingUnitIds.count { it in activeMembers },
            unreachableCount = unreachableUnitIds.count { it in activeMembers },
            engagedCount = rallyEngagedCount,
            missingShortfallCount = rallyMissingShortfallCount,
            rallyAnchor = if (kind == CohortMissionKind.RALLY_WAIT) rallyAnchor else null,
        )
    }
}

internal data class FormationHoldEntry(
    val slot: Position,
    val headingDeg: Double,
)

internal class CohortMissionRegistry private constructor(
    var nextMissionId: Long,
    var revision: Long,
    val missions: LinkedHashMap<Long, CohortMissionRecord>,
    val unitToMissionId: HashMap<String, Long>,
    private val pendingGroupSingletons: IdentityHashMap<GroupMoveRequest, PendingCohortUnit>,
    private val activeGroupMissions: IdentityHashMap<GroupMoveRequest, Long>,
    private val pendingBatchSingletons: HashMap<String, PendingCohortUnit>,
    private val activeBatchMissions: HashMap<String, Long>,
    val formationHoldByUnit: LinkedHashMap<String, FormationHoldEntry> = LinkedHashMap(),
) {
    constructor() : this(
        nextMissionId = 1L,
        revision = 0L,
        missions = LinkedHashMap(),
        unitToMissionId = HashMap(),
        pendingGroupSingletons = IdentityHashMap(),
        activeGroupMissions = IdentityHashMap(),
        pendingBatchSingletons = HashMap(),
        activeBatchMissions = HashMap(),
    )

    internal data class PendingCohortUnit(
        val unitId: String,
        val actorPlayerId: String,
        val kind: CohortMissionKind,
        val actionId: String,
        val target: Position?,
        val append: Boolean,
        val rallyTier: RallyThresholdTier = RallyThresholdTier.STANDARD_85,
        val rallyTimeoutSteps: Long? = null,
    )

    fun fork(): CohortMissionRegistry {
        val forkedMissions = LinkedHashMap<Long, CohortMissionRecord>(missions.size)
        for ((id, rec) in missions) {
            forkedMissions[id] = rec.copyForFork()
        }
        return CohortMissionRegistry(
            nextMissionId = nextMissionId,
            revision = revision,
            missions = forkedMissions,
            unitToMissionId = HashMap(unitToMissionId),
            pendingGroupSingletons = IdentityHashMap(pendingGroupSingletons),
            activeGroupMissions = IdentityHashMap(activeGroupMissions),
            pendingBatchSingletons = HashMap(pendingBatchSingletons),
            activeBatchMissions = HashMap(activeBatchMissions),
            formationHoldByUnit = LinkedHashMap(formationHoldByUnit),
        )
    }

    fun onReplacementOrder(unit: MutableUnit, state: StepState) {
        formationHoldByUnit.remove(unit.unitId)
        val existingId = unitToMissionId.remove(unit.unitId)
        if (existingId != null) {
            detachMember(existingId, unit.unitId, CohortDetachReason.REORDERED)
        }
        val tasks = unit.taskQueue.tasks
        for (i in 0 until tasks.size) {
            val mid = tasks[i].cohortMissionId ?: continue
            if (mid != existingId) {
                detachMember(mid, unit.unitId, CohortDetachReason.REORDERED)
            }
        }
        if (pendingBatchSingletons.isNotEmpty()) {
            pendingBatchSingletons.entries.removeIf { it.value.unitId == unit.unitId }
        }
        if (pendingGroupSingletons.isNotEmpty()) {
            val iter = pendingGroupSingletons.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().value.unitId == unit.unitId) iter.remove()
            }
        }
    }

    fun registerUnitTask(
        unit: MutableUnit,
        task: UnitTask,
        group: GroupMoveRequest?,
        cohortBatchId: String?,
        append: Boolean,
        state: StepState,
    ): UnitTask {
        val kind = when (task.kind) {
            UnitTaskKind.MOVE -> CohortMissionKind.MOVE
            UnitTaskKind.ATTACK_MOVE -> CohortMissionKind.ATTACK_MOVE
            UnitTaskKind.PATROL -> CohortMissionKind.PATROL
            UnitTaskKind.RALLY_WAIT -> CohortMissionKind.RALLY_WAIT
            else -> return task
        }
        if (group == null && cohortBatchId == null) {
            return task
        }

        // Appending a patrol waypoint to an existing active patrol cohort keeps the shared patrol mission.
        if (append && kind == CohortMissionKind.PATROL && cohortBatchId != null) {
            val existingHeadMid = unit.taskQueue.head?.takeIf { it.kind == UnitTaskKind.PATROL }?.cohortMissionId
            val existingMission = existingHeadMid?.let { missions[it] }?.takeIf { it.kind == CohortMissionKind.PATROL }
            if (existingMission != null) {
                val target = task.target
                if (target != null && (existingMission.waypoints.isEmpty() || existingMission.waypoints.last() != target)) {
                    existingMission.waypoints.add(target)
                }
                revision++
                return task.copy(cohortMissionId = existingMission.missionId)
            }
        }

        if (group != null) {
            val activeMid = activeGroupMissions[group]
            if (activeMid != null) {
                val mission = missions[activeMid]
                if (mission != null) {
                    addMemberToMission(mission, unit.unitId, append)
                    return task.copy(cohortMissionId = activeMid)
                }
            }
            val pending = pendingGroupSingletons[group]
            if (pending != null && pending.unitId != unit.unitId) {
                val firstUnit = state.units[pending.unitId]
                if (firstUnit != null && firstUnit.alive && hasTaskWithActionId(firstUnit, pending.actionId)) {
                    val mid = createMission(pending, unit.unitId, task.target)
                    pendingGroupSingletons.remove(group)
                    activeGroupMissions[group] = mid
                    tagUnitTaskWithMission(firstUnit, pending.actionId, mid, pending.append)
                    if (!append || unit.taskQueue.size == 0) {
                        unitToMissionId[unit.unitId] = mid
                    }
                    return task.copy(cohortMissionId = mid)
                }
            }
            pendingGroupSingletons[group] = PendingCohortUnit(
                unitId = unit.unitId,
                actorPlayerId = unit.ownerPlayerId,
                kind = kind,
                actionId = task.actionId,
                target = task.target,
                append = append,
            )
            return task
        }

        val batchKey = checkNotNull(cohortBatchId)
        val activeMid = activeBatchMissions[batchKey]
        if (activeMid != null) {
            val mission = missions[activeMid]
            if (mission != null) {
                addMemberToMission(mission, unit.unitId, append)
                return task.copy(cohortMissionId = activeMid)
            }
        }
        val pending = pendingBatchSingletons[batchKey]
        if (pending != null && pending.unitId != unit.unitId) {
            val firstUnit = state.units[pending.unitId]
            if (firstUnit != null && firstUnit.alive && hasTaskWithActionId(firstUnit, pending.actionId)) {
                val mid = createMission(pending, unit.unitId, task.target)
                pendingBatchSingletons.remove(batchKey)
                activeBatchMissions[batchKey] = mid
                tagUnitTaskWithMission(firstUnit, pending.actionId, mid, pending.append)
                if (!append || unit.taskQueue.size == 0) {
                    unitToMissionId[unit.unitId] = mid
                }
                return task.copy(cohortMissionId = mid)
            }
        }
        pendingBatchSingletons[batchKey] = PendingCohortUnit(
            unitId = unit.unitId,
            actorPlayerId = unit.ownerPlayerId,
            kind = kind,
            actionId = task.actionId,
            target = task.target,
            append = append,
            rallyTier = task.rallyTier,
            rallyTimeoutSteps = task.rallyTimeoutSteps,
        )
        return task
    }

    private fun createMission(first: PendingCohortUnit, secondUnitId: String, secondTarget: Position?): Long {
        val mid = nextMissionId++
        val initialMembers = linkedSetOf(first.unitId, secondUnitId)
        val waypoints = ArrayList<Position>(2)
        first.target?.let { waypoints.add(it) }
        if (secondTarget != null && secondTarget !in waypoints) {
            waypoints.add(secondTarget)
        }
        val record = CohortMissionRecord(
            missionId = mid,
            actorPlayerId = first.actorPlayerId,
            kind = first.kind,
            initialMembers = initialMembers,
            waypoints = waypoints,
        ).also {
            it.rallyTier = first.rallyTier
            it.rallyTimeoutSteps = first.rallyTimeoutSteps
            it.rallyAnchor = first.target
        }
        missions[mid] = record
        revision++
        return mid
    }

    fun releaseRallyManually(playerId: String, missionId: Long): Boolean {
        val mission = missions[missionId] ?: return false
        if (mission.actorPlayerId != playerId || mission.kind != CohortMissionKind.RALLY_WAIT) return false
        mission.rallyReleaseReason = RallyReleaseReason.RELEASED_MANUALLY
        revision++
        return true
    }

    private fun addMemberToMission(mission: CohortMissionRecord, unitId: String, append: Boolean) {
        if (mission.activeMembers.add(unitId)) {
            revision++
        }
        if (!append) {
            unitToMissionId[unitId] = mission.missionId
        }
    }

    private fun hasTaskWithActionId(unit: MutableUnit, actionId: String): Boolean {
        val tasks = unit.taskQueue.tasks
        for (i in 0 until tasks.size) {
            if (tasks[i].actionId == actionId) return true
        }
        return false
    }

    private fun tagUnitTaskWithMission(unit: MutableUnit, actionId: String, missionId: Long, append: Boolean) {
        val tasks = unit.taskQueue.tasks
        if (tasks.isEmpty()) return
        var rebuilt = UnitTaskQueue()
        var found = false
        for (i in 0 until tasks.size) {
            val t = tasks[i]
            if (!found && t.actionId == actionId) {
                rebuilt = rebuilt.append(t.copy(cohortMissionId = missionId))
                found = true
            } else {
                rebuilt = rebuilt.append(t)
            }
        }
        if (found) {
            unit.taskQueue = rebuilt
            if (!append || unit.taskQueue.head?.cohortMissionId == missionId) {
                unitToMissionId[unit.unitId] = missionId
            }
        }
    }

    private fun detachMember(missionId: Long, unitId: String, reason: CohortDetachReason) {
        val mission = missions[missionId] ?: return
        if (mission.activeMembers.remove(unitId)) {
            mission.arrivedUnitIds.remove(unitId)
            mission.unreachableUnitIds.remove(unitId)
            mission.decoupledPacingUnitIds.remove(unitId)
            mission.stragglerLagTicksByUnit.remove(unitId)
            mission.detachedReasons[unitId] = reason
            revision++
        }
        if (mission.activeMembers.isEmpty()) {
            missions.remove(missionId)
            activeBatchMissions.entries.removeIf { it.value == missionId }
            val grpIter = activeGroupMissions.entries.iterator()
            while (grpIter.hasNext()) {
                if (grpIter.next().value == missionId) grpIter.remove()
            }
            revision++
        }
    }

    fun reconcileStep(state: StepState) {
        if (missions.isEmpty() && pendingBatchSingletons.isEmpty() && pendingGroupSingletons.isEmpty()) return

        if (pendingBatchSingletons.isNotEmpty()) {
            pendingBatchSingletons.entries.removeIf { (_, p) ->
                val u = state.units[p.unitId]
                u == null || !u.alive || u.reclaimed || u.carriedBy != null || !hasTaskWithActionId(u, p.actionId)
            }
        }
        if (pendingGroupSingletons.isNotEmpty()) {
            val iter = pendingGroupSingletons.entries.iterator()
            while (iter.hasNext()) {
                val p = iter.next().value
                val u = state.units[p.unitId]
                if (u == null || !u.alive || u.reclaimed || u.carriedBy != null || !hasTaskWithActionId(u, p.actionId)) {
                    iter.remove()
                }
            }
        }

        if (missions.isEmpty()) return

        val deadOrGone = ArrayList<Pair<Long, Pair<String, CohortDetachReason>>>()
        for ((mid, mission) in missions) {
            for (uid in mission.activeMembers) {
                val unit = state.units[uid]
                when {
                    unit == null || !unit.alive -> deadOrGone.add(mid to (uid to CohortDetachReason.DEAD))
                    unit.reclaimed || unit.carriedBy != null -> deadOrGone.add(mid to (uid to CohortDetachReason.UNAVAILABLE))
                    !unitHasMissionTask(unit, mid) -> {
                        val reason = if (unit.taskQueue.size == 0) CohortDetachReason.COMPLETED else CohortDetachReason.REORDERED
                        deadOrGone.add(mid to (uid to reason))
                    }
                }
            }
        }
        for (i in 0 until deadOrGone.size) {
            val (mid, pair) = deadOrGone[i]
            val (uid, reason) = pair
            if (unitToMissionId[uid] == mid) {
                unitToMissionId.remove(uid)
            }
            detachMember(mid, uid, reason)
        }
        // Refresh unitToMissionId for active head tasks
        for (mission in missions.values) {
            for (uid in mission.activeMembers) {
                val headMid = state.units[uid]?.taskQueue?.head?.cohortMissionId
                if (headMid != null && headMid in missions) {
                    unitToMissionId[uid] = headMid
                }
            }
        }
    }

    private fun unitHasMissionTask(unit: MutableUnit, missionId: Long): Boolean {
        val tasks = unit.taskQueue.tasks
        for (i in 0 until tasks.size) {
            if (tasks[i].cohortMissionId == missionId) return true
        }
        return false
    }

    fun summariesForPlayer(playerId: String): List<CohortMissionSummary> {
        if (missions.isEmpty()) return emptyList()
        val out = ArrayList<CohortMissionSummary>()
        for (mission in missions.values) {
            if (mission.actorPlayerId == playerId && mission.activeMembers.isNotEmpty()) {
                out.add(mission.toSummary())
            }
        }
        return out
    }

    fun unitMissionMapForPlayer(playerId: String): Map<String, Long> {
        if (missions.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Long>()
        for (mission in missions.values) {
            if (mission.actorPlayerId != playerId) continue
            for (uid in mission.activeMembers) {
                val headMid = unitToMissionId[uid]
                if (headMid == mission.missionId || uid !in out) {
                    out[uid] = headMid ?: mission.missionId
                }
            }
        }
        return out
    }

    fun missionForUnit(unitId: String): CohortMissionRecord? {
        val mid = unitToMissionId[unitId] ?: return null
        return missions[mid]
    }
}
