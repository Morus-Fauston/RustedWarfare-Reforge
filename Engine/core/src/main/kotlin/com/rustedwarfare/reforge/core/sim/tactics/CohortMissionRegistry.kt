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
import kotlin.math.hypot

internal enum class CohortDetachReason {
    DEAD,
    UNAVAILABLE,
    REORDERED,
    COMPLETED,
}

internal data class CohortMissionKey(
    val ownerPlayerId: String,
    val missionId: Long,
)

internal data class BatchScopeKey(
    val ownerPlayerId: String,
    val batchId: String,
)

internal class PatrolLegSpec(
    val slotByUnitId: LinkedHashMap<String, Position> = LinkedHashMap(),
    val headingByUnitId: LinkedHashMap<String, Double> = LinkedHashMap(),
) {
    var commonAnchor: Position = Position(0.0, 0.0)
        private set
    var hasDistinctSlots: Boolean = false
        private set

    fun addMemberSlot(unitId: String, target: Position, heading: Double?) {
        slotByUnitId[unitId] = target
        if (heading != null && heading.isFinite()) {
            headingByUnitId[unitId] = heading
        }
        recomputeAnchor()
    }

    fun recomputeAnchor() {
        if (slotByUnitId.isEmpty()) return
        var sx = 0.0
        var sy = 0.0
        var first: Position? = null
        var distinct = false
        for (p in slotByUnitId.values) {
            sx += p.x
            sy += p.y
            if (first == null) {
                first = p
            } else if (hypot(p.x - first.x, p.y - first.y) > 1.0) {
                distinct = true
            }
        }
        commonAnchor = Position(sx / slotByUnitId.size, sy / slotByUnitId.size)
        hasDistinctSlots = distinct
    }

    fun copyForFork(): PatrolLegSpec = PatrolLegSpec(
        slotByUnitId = LinkedHashMap(slotByUnitId),
        headingByUnitId = LinkedHashMap(headingByUnitId),
    ).also {
        it.commonAnchor = commonAnchor
        it.hasDistinctSlots = hasDistinctSlots
    }
}

internal class CohortMissionRecord(
    val missionId: Long,
    val actorPlayerId: String,
    val kind: CohortMissionKind,
    initialMembers: Set<String>,
    waypoints: List<Position> = emptyList(),
) {
    val key: CohortMissionKey = CohortMissionKey(actorPlayerId, missionId)
    val initialMemberIds: LinkedHashSet<String> = LinkedHashSet(initialMembers)
    val activeMembers: LinkedHashSet<String> = LinkedHashSet(initialMembers)
    var currentLegIndex: Int = 0
    var lapIndex: Int = 0
    var lastLegAdvanceStep: Long = -1L
    val arrivedUnitIds: LinkedHashSet<String> = LinkedHashSet()
    val currentlyInZoneUnitIds: LinkedHashSet<String> = LinkedHashSet()
    val individualArrivalCountByUnit: LinkedHashMap<String, Int> = LinkedHashMap()
    val unreachableUnitIds: LinkedHashSet<String> = LinkedHashSet()
    val tempBlockedRevisionByUnit: LinkedHashMap<String, Long> = LinkedHashMap()
    val detachedReasons: LinkedHashMap<String, CohortDetachReason> = LinkedHashMap()
    val decoupledPacingUnitIds: LinkedHashSet<String> = LinkedHashSet()
    val stragglerLagTicksByUnit: LinkedHashMap<String, Int> = LinkedHashMap()
    val waypoints: MutableList<Position> = ArrayList(waypoints)
    val patrolLegs: MutableList<PatrolLegSpec> = ArrayList()
    var rallyTier: RallyThresholdTier = RallyThresholdTier.STANDARD_85
    var rallyTimeoutSteps: Long? = null
    var rallyStartedStep: Long = -1L
    var rallyReleaseReason: RallyReleaseReason = RallyReleaseReason.WAITING
    var rallyEngagedCount: Int = 0
    var rallyMissingShortfallCount: Int = 0
    var rallyAnchor: Position? = waypoints.firstOrNull()
    var hasFormationSlots: Boolean = false

    fun currentPatrolLeg(): PatrolLegSpec? =
        if (patrolLegs.isEmpty()) null else patrolLegs[currentLegIndex.coerceIn(0, patrolLegs.lastIndex)]

    fun syncWaypointsFromLegs() {
        if (patrolLegs.isEmpty()) return
        waypoints.clear()
        for (i in 0 until patrolLegs.size) {
            waypoints.add(patrolLegs[i].commonAnchor)
        }
    }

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
            copy.currentlyInZoneUnitIds.addAll(currentlyInZoneUnitIds)
            copy.individualArrivalCountByUnit.putAll(individualArrivalCountByUnit)
            copy.unreachableUnitIds.addAll(unreachableUnitIds)
            copy.tempBlockedRevisionByUnit.putAll(tempBlockedRevisionByUnit)
            copy.detachedReasons.putAll(detachedReasons)
            copy.decoupledPacingUnitIds.addAll(decoupledPacingUnitIds)
            copy.stragglerLagTicksByUnit.putAll(stragglerLagTicksByUnit)
            for (i in 0 until patrolLegs.size) {
                copy.patrolLegs.add(patrolLegs[i].copyForFork())
            }
            copy.rallyTier = rallyTier
            copy.rallyTimeoutSteps = rallyTimeoutSteps
            copy.rallyStartedStep = rallyStartedStep
            copy.rallyReleaseReason = rallyReleaseReason
            copy.rallyEngagedCount = rallyEngagedCount
            copy.rallyMissingShortfallCount = rallyMissingShortfallCount
            copy.rallyAnchor = rallyAnchor
            copy.hasFormationSlots = hasFormationSlots
        }

    fun toSummary(): CohortMissionSummary {
        val activeCount = activeMembers.size
        var unreachableCount = 0
        for (uid in unreachableUnitIds) {
            if (uid in activeMembers) unreachableCount++
        }
        val arrivedSource = if (kind == CohortMissionKind.RALLY_WAIT && rallyTier == RallyThresholdTier.FULL_100) {
            currentlyInZoneUnitIds
        } else {
            arrivedUnitIds
        }
        var arrived = 0
        for (uid in arrivedSource) {
            if (uid in activeMembers && uid !in unreachableUnitIds) arrived++
        }
        val effectiveCount = (activeCount - unreachableCount).coerceAtLeast(0)
        val inTransit = (effectiveCount - arrived).coerceAtLeast(0)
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
            unreachableCount = unreachableCount,
            engagedCount = rallyEngagedCount,
            missingShortfallCount = rallyMissingShortfallCount,
            rallyAnchor = if (kind == CohortMissionKind.RALLY_WAIT) rallyAnchor else null,
            effectiveMemberCount = effectiveCount,
            isFormationDeployment = hasFormationSlots,
        )
    }
}

internal data class FormationHoldEntry(
    val slot: Position,
    val headingDeg: Double,
)

internal class CohortMissionRegistry private constructor(
    private val nextMissionIdByPlayer: HashMap<String, Long>,
    private val revisionByPlayer: HashMap<String, Long>,
    private val nextAutoBatchSeqByPlayer: HashMap<String, Long>,
    val missions: LinkedHashMap<CohortMissionKey, CohortMissionRecord>,
    val unitToMissionKey: HashMap<String, CohortMissionKey>,
    private val pendingGroupSingletons: IdentityHashMap<GroupMoveRequest, PendingCohortUnit>,
    private val activeGroupMissions: IdentityHashMap<GroupMoveRequest, ActiveBatchBinding>,
    private val pendingBatchSingletons: HashMap<BatchScopeKey, PendingCohortUnit>,
    private val activeBatchMissions: HashMap<BatchScopeKey, ActiveBatchBinding>,
    private val activePatrolAppendLegs: HashMap<PatrolAppendScopeKey, PatrolAppendBinding>,
    val formationHoldByUnit: LinkedHashMap<String, FormationHoldEntry> = LinkedHashMap(),
) {
    constructor() : this(
        nextMissionIdByPlayer = HashMap(),
        revisionByPlayer = HashMap(),
        nextAutoBatchSeqByPlayer = HashMap(),
        missions = LinkedHashMap(),
        unitToMissionKey = HashMap(),
        pendingGroupSingletons = IdentityHashMap(),
        activeGroupMissions = IdentityHashMap(),
        pendingBatchSingletons = HashMap(),
        activeBatchMissions = HashMap(),
        activePatrolAppendLegs = HashMap(),
    )

    internal data class PendingCohortUnit(
        val unitId: String,
        val actorPlayerId: String,
        val kind: CohortMissionKind,
        val actionId: String,
        val target: Position?,
        val heading: Double?,
        val append: Boolean,
        val rallyTier: RallyThresholdTier = RallyThresholdTier.STANDARD_85,
        val rallyTimeoutSteps: Long? = null,
    )

    internal data class ActiveBatchBinding(
        val key: CohortMissionKey,
        val kind: CohortMissionKind,
        val append: Boolean,
        val rallyTier: RallyThresholdTier,
        val rallyTimeoutSteps: Long?,
    )

    internal data class PatrolAppendScopeKey(
        val batchKey: BatchScopeKey,
        val missionKey: CohortMissionKey,
    )

    internal data class PatrolAppendBinding(
        val missionKey: CohortMissionKey,
        val legIndex: Int,
    )

    fun nextAutoBatchId(ownerPlayerId: String): String {
        val next = (nextAutoBatchSeqByPlayer[ownerPlayerId] ?: 0L) + 1L
        nextAutoBatchSeqByPlayer[ownerPlayerId] = next
        return "cohort-auto:$ownerPlayerId:$next"
    }

    fun revisionForPlayer(playerId: String): Long = revisionByPlayer[playerId] ?: 0L

    fun bumpPlayerRevision(playerId: String) {
        revisionByPlayer[playerId] = (revisionByPlayer[playerId] ?: 0L) + 1L
    }

    fun missionByPlayerAndId(playerId: String, missionId: Long): CohortMissionRecord? =
        missions[CohortMissionKey(playerId, missionId)]

    fun fork(): CohortMissionRegistry {
        val forkedMissions = LinkedHashMap<CohortMissionKey, CohortMissionRecord>(missions.size)
        for ((k, rec) in missions) {
            forkedMissions[k] = rec.copyForFork()
        }
        return CohortMissionRegistry(
            nextMissionIdByPlayer = HashMap(nextMissionIdByPlayer),
            revisionByPlayer = HashMap(revisionByPlayer),
            nextAutoBatchSeqByPlayer = HashMap(nextAutoBatchSeqByPlayer),
            missions = forkedMissions,
            unitToMissionKey = HashMap(unitToMissionKey),
            pendingGroupSingletons = IdentityHashMap(pendingGroupSingletons),
            activeGroupMissions = IdentityHashMap(activeGroupMissions),
            pendingBatchSingletons = HashMap(pendingBatchSingletons),
            activeBatchMissions = HashMap(activeBatchMissions),
            activePatrolAppendLegs = HashMap(activePatrolAppendLegs),
            formationHoldByUnit = LinkedHashMap(formationHoldByUnit),
        )
    }

    /**
     * Fog-safe perspective clone for forward-search forks: preserves only authorized players'
     * cohort missions, holds, and per-player local mission counters with zero enemy leakage.
     */
    fun scrubForPerspective(
        authorizedOwners: Set<String>,
        survivingUnits: Map<String, MutableUnit>,
    ): CohortMissionRegistry {
        val outNextId = HashMap<String, Long>()
        val outAutoSeq = HashMap<String, Long>()
        for (owner in authorizedOwners) {
            nextMissionIdByPlayer[owner]?.let { outNextId[owner] = it }
            nextAutoBatchSeqByPlayer[owner]?.let { outAutoSeq[owner] = it }
        }
        val outMissions = LinkedHashMap<CohortMissionKey, CohortMissionRecord>()
        val outUnitMap = HashMap<String, CohortMissionKey>()
        for ((k, rec) in missions) {
            if (k.ownerPlayerId !in authorizedOwners) continue
            val copy = rec.copyForFork()
            copy.activeMembers.retainAll { uid -> survivingUnits[uid]?.let { it.alive && it.ownerPlayerId == k.ownerPlayerId } == true }
            if (copy.activeMembers.isEmpty()) continue
            copy.arrivedUnitIds.retainAll(copy.activeMembers)
            copy.currentlyInZoneUnitIds.retainAll(copy.activeMembers)
            copy.unreachableUnitIds.retainAll(copy.activeMembers)
            copy.decoupledPacingUnitIds.retainAll(copy.activeMembers)
            copy.stragglerLagTicksByUnit.keys.retainAll(copy.activeMembers)
            copy.tempBlockedRevisionByUnit.keys.retainAll(copy.activeMembers)
            outMissions[k] = copy
            for (uid in copy.activeMembers) {
                val u = survivingUnits[uid]
                if (u?.taskQueue?.head?.cohortMissionId == copy.missionId) {
                    outUnitMap[uid] = k
                }
            }
        }
        val outHolds = LinkedHashMap<String, FormationHoldEntry>()
        for ((uid, entry) in formationHoldByUnit) {
            val u = survivingUnits[uid] ?: continue
            if (u.alive && u.ownerPlayerId in authorizedOwners) {
                outHolds[uid] = entry
            }
        }
        return CohortMissionRegistry(
            nextMissionIdByPlayer = outNextId,
            revisionByPlayer = HashMap(),
            nextAutoBatchSeqByPlayer = outAutoSeq,
            missions = outMissions,
            unitToMissionKey = outUnitMap,
            pendingGroupSingletons = IdentityHashMap(),
            activeGroupMissions = IdentityHashMap(),
            pendingBatchSingletons = HashMap(),
            activeBatchMissions = HashMap(),
            activePatrolAppendLegs = HashMap(),
            formationHoldByUnit = outHolds,
        )
    }

    fun onReplacementOrder(unit: MutableUnit) {
        formationHoldByUnit.remove(unit.unitId)
        unit.cohortPacingDecoupled = false
        val existingKey = unitToMissionKey.remove(unit.unitId)
        if (existingKey != null) {
            detachMember(existingKey, unit.unitId, CohortDetachReason.REORDERED, unit)
        }
        val tasks = unit.taskQueue.tasks
        for (i in 0 until tasks.size) {
            val mid = tasks[i].cohortMissionId ?: continue
            val mKey = CohortMissionKey(unit.ownerPlayerId, mid)
            if (mKey != existingKey) {
                detachMember(mKey, unit.unitId, CohortDetachReason.REORDERED, unit)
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
        val owner = unit.ownerPlayerId

        // Single-unit or multi-unit RALLY_WAIT ALWAYS creates/joins a mission so timers & manual release never deadlock.
        if (kind == CohortMissionKind.RALLY_WAIT) {
            return registerRallyWaitTask(unit, task, cohortBatchId, append)
        }

        if (group == null && cohortBatchId == null) {
            return task
        }

        // Shift+Patrol appended immediately after an existing PATROL task (even after Move / RallyWait) merges into one patrol route.
        if (append && kind == CohortMissionKind.PATROL && cohortBatchId != null) {
            val merged = tryAppendPatrolLeg(unit, task, BatchScopeKey(owner, cohortBatchId))
            if (merged != null) return merged
        }

        if (group != null) {
            return registerGroupTask(unit, task, group, kind, append, state)
        }

        val batchKey = BatchScopeKey(owner, checkNotNull(cohortBatchId))
        val activeBinding = activeBatchMissions[batchKey]
        if (activeBinding != null) {
            if (!matchesBinding(activeBinding, kind, append, task)) {
                return task
            }
            val mission = missions[activeBinding.key]
            if (mission != null && mission.actorPlayerId == owner) {
                addMemberToMission(mission, unit, task.target, task.formationTargetHeading, append, inCreationBatch = true)
                return task.copy(cohortMissionId = mission.missionId)
            }
        }
        val pending = pendingBatchSingletons[batchKey]
        if (pending != null && pending.unitId != unit.unitId) {
            if (pending.actorPlayerId == owner && pending.kind == kind && pending.append == append) {
                val firstUnit = state.units[pending.unitId]
                if (firstUnit != null && firstUnit.alive && firstUnit.ownerPlayerId == owner &&
                    hasTaskWithActionId(firstUnit, pending.actionId)
                ) {
                    val mission = createTwoUnitMission(pending, unit, task.target, task.formationTargetHeading)
                    pendingBatchSingletons.remove(batchKey)
                    activeBatchMissions[batchKey] = ActiveBatchBinding(
                        key = mission.key,
                        kind = kind,
                        append = append,
                        rallyTier = task.rallyTier,
                        rallyTimeoutSteps = task.rallyTimeoutSteps,
                    )
                    tagUnitTaskWithMission(firstUnit, pending.actionId, mission.missionId, pending.append)
                    if (!append || unit.taskQueue.size == 0) {
                        unitToMissionKey[unit.unitId] = mission.key
                    }
                    return task.copy(cohortMissionId = mission.missionId)
                }
            }
            return task
        }
        pendingBatchSingletons[batchKey] = PendingCohortUnit(
            unitId = unit.unitId,
            actorPlayerId = owner,
            kind = kind,
            actionId = task.actionId,
            target = task.target,
            heading = task.formationTargetHeading,
            append = append,
            rallyTier = task.rallyTier,
            rallyTimeoutSteps = task.rallyTimeoutSteps,
        )
        return task
    }

    private fun registerRallyWaitTask(
        unit: MutableUnit,
        task: UnitTask,
        cohortBatchId: String?,
        append: Boolean,
    ): UnitTask {
        val owner = unit.ownerPlayerId
        val resolvedTimeout = when (task.rallyTier) {
            RallyThresholdTier.FULL_100 -> null
            RallyThresholdTier.FAST_60, RallyThresholdTier.STANDARD_85 ->
                task.rallyTimeoutSteps ?: task.rallyTier.defaultTimeoutSteps
        }
        val normalizedTask = if (task.rallyTimeoutSteps == resolvedTimeout) task else task.copy(rallyTimeoutSteps = resolvedTimeout)
        val batchKey = cohortBatchId?.let { BatchScopeKey(owner, it) }
        if (batchKey != null) {
            val activeBinding = activeBatchMissions[batchKey]
            if (activeBinding != null && matchesBinding(activeBinding, CohortMissionKind.RALLY_WAIT, append, normalizedTask)) {
                val mission = missions[activeBinding.key]
                if (mission != null && mission.actorPlayerId == owner) {
                    addMemberToMission(mission, unit, normalizedTask.target, null, append, inCreationBatch = true)
                    return normalizedTask.copy(cohortMissionId = mission.missionId)
                }
            }
        }
        val mid = allocateMissionId(owner)
        val waypoints = normalizedTask.target?.let { listOf(it) } ?: emptyList()
        val record = CohortMissionRecord(
            missionId = mid,
            actorPlayerId = owner,
            kind = CohortMissionKind.RALLY_WAIT,
            initialMembers = linkedSetOf(unit.unitId),
            waypoints = waypoints,
        ).also {
            it.rallyTier = normalizedTask.rallyTier
            it.rallyTimeoutSteps = resolvedTimeout
            it.rallyAnchor = normalizedTask.target
        }
        missions[record.key] = record
        if (!append || unit.taskQueue.size == 0) {
            unitToMissionKey[unit.unitId] = record.key
        }
        if (batchKey != null) {
            activeBatchMissions[batchKey] = ActiveBatchBinding(
                key = record.key,
                kind = CohortMissionKind.RALLY_WAIT,
                append = append,
                rallyTier = normalizedTask.rallyTier,
                rallyTimeoutSteps = resolvedTimeout,
            )
        }
        bumpPlayerRevision(owner)
        return normalizedTask.copy(cohortMissionId = mid)
    }

    private fun tryAppendPatrolLeg(
        unit: MutableUnit,
        task: UnitTask,
        batchKey: BatchScopeKey,
    ): UnitTask? {
        val owner = unit.ownerPlayerId
        val tailTask = unit.taskQueue.tasks.lastOrNull() ?: return null
        if (tailTask.kind != UnitTaskKind.PATROL) return null
        val existingMid = tailTask.cohortMissionId ?: return null
        val existingKey = CohortMissionKey(owner, existingMid)
        val existingMission = missions[existingKey]?.takeIf {
            it.kind == CohortMissionKind.PATROL && it.actorPlayerId == owner
        } ?: return null
        val target = task.target ?: return null

        val appendKey = PatrolAppendScopeKey(batchKey, existingKey)
        val binding = activePatrolAppendLegs[appendKey]
        if (binding != null && binding.missionKey == existingKey && binding.legIndex in existingMission.patrolLegs.indices) {
            existingMission.patrolLegs[binding.legIndex].addMemberSlot(unit.unitId, target, task.formationTargetHeading)
            existingMission.syncWaypointsFromLegs()
        } else {
            val newLeg = PatrolLegSpec().apply { addMemberSlot(unit.unitId, target, task.formationTargetHeading) }
            val curIdx = existingMission.currentLegIndex
            val newIdx = if (curIdx in 1..existingMission.patrolLegs.lastIndex) {
                existingMission.patrolLegs.add(curIdx, newLeg)
                existingMission.currentLegIndex = curIdx + 1
                curIdx
            } else {
                val idx = existingMission.patrolLegs.size
                existingMission.patrolLegs.add(newLeg)
                idx
            }
            existingMission.syncWaypointsFromLegs()
            activePatrolAppendLegs[appendKey] = PatrolAppendBinding(existingKey, newIdx)
        }
        bumpPlayerRevision(owner)
        return task.copy(cohortMissionId = existingMid)
    }

    private fun registerGroupTask(
        unit: MutableUnit,
        task: UnitTask,
        group: GroupMoveRequest,
        kind: CohortMissionKind,
        append: Boolean,
        state: StepState,
    ): UnitTask {
        val owner = unit.ownerPlayerId
        val activeBinding = activeGroupMissions[group]
        if (activeBinding != null && matchesBinding(activeBinding, kind, append, task)) {
            val mission = missions[activeBinding.key]
            if (mission != null && mission.actorPlayerId == owner) {
                addMemberToMission(mission, unit, task.target, task.formationTargetHeading, append, inCreationBatch = true)
                return task.copy(cohortMissionId = mission.missionId)
            }
        }
        val pending = pendingGroupSingletons[group]
        if (pending != null && pending.unitId != unit.unitId) {
            if (pending.actorPlayerId == owner && pending.kind == kind && pending.append == append) {
                val firstUnit = state.units[pending.unitId]
                if (firstUnit != null && firstUnit.alive && firstUnit.ownerPlayerId == owner &&
                    hasTaskWithActionId(firstUnit, pending.actionId)
                ) {
                    val mission = createTwoUnitMission(pending, unit, task.target, task.formationTargetHeading)
                    pendingGroupSingletons.remove(group)
                    activeGroupMissions[group] = ActiveBatchBinding(
                        key = mission.key,
                        kind = kind,
                        append = append,
                        rallyTier = task.rallyTier,
                        rallyTimeoutSteps = task.rallyTimeoutSteps,
                    )
                    tagUnitTaskWithMission(firstUnit, pending.actionId, mission.missionId, pending.append)
                    if (!append || unit.taskQueue.size == 0) {
                        unitToMissionKey[unit.unitId] = mission.key
                    }
                    return task.copy(cohortMissionId = mission.missionId)
                }
            }
            return task
        }
        pendingGroupSingletons[group] = PendingCohortUnit(
            unitId = unit.unitId,
            actorPlayerId = owner,
            kind = kind,
            actionId = task.actionId,
            target = task.target,
            heading = task.formationTargetHeading,
            append = append,
        )
        return task
    }

    private fun matchesBinding(
        binding: ActiveBatchBinding,
        kind: CohortMissionKind,
        append: Boolean,
        task: UnitTask,
    ): Boolean {
        if (binding.kind != kind || binding.append != append) return false
        if (kind == CohortMissionKind.RALLY_WAIT) {
            if (binding.rallyTier != task.rallyTier || binding.rallyTimeoutSteps != task.rallyTimeoutSteps) return false
        }
        return true
    }

    private fun allocateMissionId(ownerPlayerId: String): Long {
        val next = (nextMissionIdByPlayer[ownerPlayerId] ?: 0L) + 1L
        nextMissionIdByPlayer[ownerPlayerId] = next
        return next
    }

    private fun createTwoUnitMission(
        first: PendingCohortUnit,
        secondUnit: MutableUnit,
        secondTarget: Position?,
        secondHeading: Double?,
    ): CohortMissionRecord {
        val owner = first.actorPlayerId
        val mid = allocateMissionId(owner)
        val initialMembers = linkedSetOf(first.unitId, secondUnit.unitId)
        val leg0 = PatrolLegSpec()
        first.target?.let { leg0.addMemberSlot(first.unitId, it, first.heading) }
        secondTarget?.let { leg0.addMemberSlot(secondUnit.unitId, it, secondHeading) }
        val waypoints = if (leg0.slotByUnitId.isNotEmpty()) listOf(leg0.commonAnchor) else emptyList()
        val record = CohortMissionRecord(
            missionId = mid,
            actorPlayerId = owner,
            kind = first.kind,
            initialMembers = initialMembers,
            waypoints = waypoints,
        ).also {
            if (first.kind == CohortMissionKind.PATROL && leg0.slotByUnitId.isNotEmpty()) {
                it.patrolLegs.add(leg0)
            }
            it.rallyTier = first.rallyTier
            it.rallyTimeoutSteps = first.rallyTimeoutSteps
            it.rallyAnchor = leg0.commonAnchor.takeIf { _ -> leg0.slotByUnitId.isNotEmpty() } ?: first.target
            it.hasFormationSlots = (first.heading != null && first.heading.isFinite()) ||
                (secondHeading != null && secondHeading.isFinite()) ||
                leg0.hasDistinctSlots
        }
        missions[record.key] = record
        bumpPlayerRevision(owner)
        return record
    }

    fun releaseRallyManually(playerId: String, missionId: Long): CohortMissionRecord? {
        val mission = missions[CohortMissionKey(playerId, missionId)] ?: return null
        if (mission.actorPlayerId != playerId || mission.kind != CohortMissionKind.RALLY_WAIT) return null
        if (mission.rallyReleaseReason != RallyReleaseReason.WAITING) return null
        mission.rallyReleaseReason = RallyReleaseReason.RELEASED_MANUALLY
        bumpPlayerRevision(playerId)
        return mission
    }

    private fun addMemberToMission(
        mission: CohortMissionRecord,
        unit: MutableUnit,
        target: Position?,
        heading: Double?,
        append: Boolean,
        inCreationBatch: Boolean,
    ) {
        if (inCreationBatch) {
            mission.initialMemberIds.add(unit.unitId)
        }
        if (mission.activeMembers.add(unit.unitId)) {
            bumpPlayerRevision(mission.actorPlayerId)
        }
        if (heading != null && heading.isFinite()) {
            mission.hasFormationSlots = true
        }
        if (mission.kind == CohortMissionKind.PATROL && target != null) {
            val leg0 = mission.patrolLegs.firstOrNull() ?: PatrolLegSpec().also { mission.patrolLegs.add(it) }
            leg0.addMemberSlot(unit.unitId, target, heading)
            mission.syncWaypointsFromLegs()
        }
        if (!append || unit.taskQueue.size == 0) {
            unitToMissionKey[unit.unitId] = mission.key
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
                unitToMissionKey[unit.unitId] = CohortMissionKey(unit.ownerPlayerId, missionId)
            }
        }
    }

    private fun detachMember(
        missionKey: CohortMissionKey,
        unitId: String,
        reason: CohortDetachReason,
        unit: MutableUnit? = null,
    ) {
        unit?.cohortPacingDecoupled = false
        val mission = missions[missionKey] ?: return
        if (mission.activeMembers.remove(unitId)) {
            mission.arrivedUnitIds.remove(unitId)
            mission.currentlyInZoneUnitIds.remove(unitId)
            mission.unreachableUnitIds.remove(unitId)
            mission.tempBlockedRevisionByUnit.remove(unitId)
            mission.decoupledPacingUnitIds.remove(unitId)
            mission.stragglerLagTicksByUnit.remove(unitId)
            mission.detachedReasons[unitId] = reason
            bumpPlayerRevision(mission.actorPlayerId)
        }
        if (mission.activeMembers.isEmpty()) {
            missions.remove(missionKey)
            activeBatchMissions.entries.removeIf { it.value.key == missionKey }
            activePatrolAppendLegs.entries.removeIf { it.value.missionKey == missionKey }
            val grpIter = activeGroupMissions.entries.iterator()
            while (grpIter.hasNext()) {
                if (grpIter.next().value.key == missionKey) grpIter.remove()
            }
            bumpPlayerRevision(mission.actorPlayerId)
        }
    }

    fun sealBatchKey(ownerPlayerId: String, batchId: String) {
        val key = BatchScopeKey(ownerPlayerId, batchId)
        pendingBatchSingletons.remove(key)
        activeBatchMissions.remove(key)
        if (activePatrolAppendLegs.isNotEmpty()) {
            activePatrolAppendLegs.entries.removeIf { it.key.batchKey == key }
        }
    }

    fun sealBatchBindingsOnStep() {
        pendingBatchSingletons.clear()
        activeBatchMissions.clear()
        activePatrolAppendLegs.clear()
        pendingGroupSingletons.clear()
        activeGroupMissions.clear()
    }

    fun reconcileStep(state: StepState) {
        // Always prune dead/reclaimed/carried formation hold entries even when no cohort mission is active.
        if (formationHoldByUnit.isNotEmpty()) {
            formationHoldByUnit.entries.removeIf { (uid, _) ->
                val u = state.units[uid]
                u == null || !u.alive || u.reclaimed || u.carriedBy != null
            }
        }
        sealBatchBindingsOnStep()
        if (missions.isEmpty()) return

        val deadOrGone = ArrayList<Pair<CohortMissionKey, Pair<String, CohortDetachReason>>>()
        for ((mKey, mission) in missions) {
            for (uid in mission.activeMembers) {
                val unit = state.units[uid]
                when {
                    unit == null || !unit.alive -> deadOrGone.add(mKey to (uid to CohortDetachReason.DEAD))
                    unit.reclaimed || unit.carriedBy != null -> deadOrGone.add(mKey to (uid to CohortDetachReason.UNAVAILABLE))
                    unit.ownerPlayerId != mission.actorPlayerId -> deadOrGone.add(mKey to (uid to CohortDetachReason.REORDERED))
                    !unitHasMissionTask(unit, mission.missionId) -> {
                        val reason = if (unit.taskQueue.size == 0) CohortDetachReason.COMPLETED else CohortDetachReason.REORDERED
                        deadOrGone.add(mKey to (uid to reason))
                    }
                }
            }
        }
        for (i in 0 until deadOrGone.size) {
            val (mKey, pair) = deadOrGone[i]
            val (uid, reason) = pair
            if (unitToMissionKey[uid] == mKey) {
                unitToMissionKey.remove(uid)
            }
            detachMember(mKey, uid, reason, state.units[uid])
        }
        for ((mKey, mission) in missions) {
            for (uid in mission.activeMembers) {
                val u = state.units[uid] ?: continue
                val headMid = u.taskQueue.head?.cohortMissionId
                if (headMid != null) {
                    val headKey = CohortMissionKey(u.ownerPlayerId, headMid)
                    if (headKey in missions) {
                        unitToMissionKey[uid] = headKey
                    }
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
                val headKey = unitToMissionKey[uid]
                val effectiveMid = if (headKey != null && headKey.ownerPlayerId == playerId) {
                    headKey.missionId
                } else {
                    mission.missionId
                }
                if (headKey?.missionId == mission.missionId || uid !in out) {
                    out[uid] = effectiveMid
                }
            }
        }
        return out
    }

    fun missionForUnit(unitId: String): CohortMissionRecord? {
        val key = unitToMissionKey[unitId] ?: return null
        return missions[key]
    }
}
