package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.sim.runtime.syncLookup
import com.rustedwarfare.reforge.core.sim.runtime.sameOrder
import com.rustedwarfare.reforge.core.sim.runtime.syncOrdered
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

internal class CohortMissionRegistry(
    internal val nextMissionIdByPlayer: HashMap<String, Long>,
    internal val revisionByPlayer: HashMap<String, Long>,
    internal val nextAutoBatchSeqByPlayer: HashMap<String, Long>,
    internal val nextSubmissionSeqByPlayer: HashMap<String, Long>,
    val missions: LinkedHashMap<CohortMissionKey, CohortMissionRecord>,
    val unitToMissionKey: HashMap<String, CohortMissionKey>,
    internal val pendingGroupSingletons: IdentityHashMap<GroupMoveRequest, PendingCohortUnit>,
    internal val activeGroupMissions: IdentityHashMap<GroupMoveRequest, ActiveBatchBinding>,
    internal val pendingBatchSingletons: HashMap<BatchScopeKey, PendingCohortUnit>,
    internal val activeBatchMissions: HashMap<BatchScopeKey, ActiveBatchBinding>,
    internal val activePatrolAppendLegs: HashMap<PatrolAppendScopeKey, PatrolAppendBinding>,
    val formationHoldByUnit: LinkedHashMap<String, FormationHoldEntry> = LinkedHashMap(),
) {
    constructor() : this(
        nextMissionIdByPlayer = HashMap(),
        revisionByPlayer = HashMap(),
        nextAutoBatchSeqByPlayer = HashMap(),
        nextSubmissionSeqByPlayer = HashMap(),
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
        val batchAppend: Boolean,
        val queuedBehindPrior: Boolean,
        val rallyTier: RallyThresholdTier = RallyThresholdTier.STANDARD_85,
        val rallyTimeoutSteps: Long? = null,
    )

    internal data class ActiveBatchBinding(
        val key: CohortMissionKey,
        val kind: CohortMissionKind,
        val batchAppend: Boolean,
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
        val legId: Int,
    )

    fun nextAutoBatchId(ownerPlayerId: String): String {
        val next = (nextAutoBatchSeqByPlayer[ownerPlayerId] ?: 0L) + 1L
        nextAutoBatchSeqByPlayer[ownerPlayerId] = next
        return "cohort-auto:$ownerPlayerId:$next"
    }

    /**
     * Allocates a per-player monotonic submission instance token so distinct `submitCohortBatch`
     * calls never merge even when they share actor, external batchId, target, and future `atStep`.
     */
    fun allocateSubmissionBatchToken(ownerPlayerId: String): String {
        val next = (nextSubmissionSeqByPlayer[ownerPlayerId] ?: 0L) + 1L
        nextSubmissionSeqByPlayer[ownerPlayerId] = next
        return "cohort-sub:$ownerPlayerId:$next"
    }

    fun revisionForPlayer(playerId: String): Long = revisionByPlayer[playerId] ?: 0L

    fun bumpPlayerRevision(playerId: String) {
        revisionByPlayer[playerId] = (revisionByPlayer[playerId] ?: 0L) + 1L
    }

    fun missionByPlayerAndId(playerId: String, missionId: Long): CohortMissionRecord? =
        missions[CohortMissionKey(playerId, missionId)]

    fun fork(recycle: CohortMissionRegistry? = null): CohortMissionRegistry {
        val dst = recycle ?: CohortMissionRegistry()
        if (dst.missions.keys.sameOrder(missions.keys)) {
            val work = dst.missions.entries.iterator()
            for (mission in missions.values) {
                val row = work.next()
                val copy = mission.copyForFork(row.value)
                if (copy !== row.value) row.setValue(copy)
            }
        } else {
            val previous = HashMap(dst.missions)
            dst.missions.clear()
            for ((key, mission) in missions) dst.missions[key] = mission.copyForFork(previous[key])
        }
        dst.nextMissionIdByPlayer.syncLookup(nextMissionIdByPlayer)
        dst.revisionByPlayer.syncLookup(revisionByPlayer)
        dst.nextAutoBatchSeqByPlayer.syncLookup(nextAutoBatchSeqByPlayer)
        dst.nextSubmissionSeqByPlayer.syncLookup(nextSubmissionSeqByPlayer)
        dst.unitToMissionKey.syncLookup(unitToMissionKey)
        dst.pendingGroupSingletons.syncLookup(pendingGroupSingletons)
        dst.activeGroupMissions.syncLookup(activeGroupMissions)
        dst.pendingBatchSingletons.syncLookup(pendingBatchSingletons)
        dst.activeBatchMissions.syncLookup(activeBatchMissions)
        dst.activePatrolAppendLegs.syncLookup(activePatrolAppendLegs)
        dst.formationHoldByUnit.syncOrdered(formationHoldByUnit)
        return dst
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
        val outSubSeq = HashMap<String, Long>()
        for (owner in authorizedOwners) {
            nextMissionIdByPlayer[owner]?.let { outNextId[owner] = it }
            nextAutoBatchSeqByPlayer[owner]?.let { outAutoSeq[owner] = it }
            nextSubmissionSeqByPlayer[owner]?.let { outSubSeq[owner] = it }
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
            nextSubmissionSeqByPlayer = outSubSeq,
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
        batchAppend: Boolean,
        queuedBehindPrior: Boolean,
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
            return registerRallyWaitTask(unit, task, cohortBatchId, batchAppend, queuedBehindPrior)
        }

        // Solo Shift+Patrol appended onto a unit whose trailing patrol belonged to a cohort detaches
        // that member cleanly into an executable solo multi-waypoint patrol without stalling peers.
        if (batchAppend && kind == CohortMissionKind.PATROL && group == null && cohortBatchId == null) {
            val tail = unit.taskQueue.tasks.lastOrNull()
            val oldMid = if (tail?.kind == UnitTaskKind.PATROL) tail.cohortMissionId else null
            if (oldMid != null) {
                val oldKey = CohortMissionKey(owner, oldMid)
                if (unitToMissionKey[unit.unitId] == oldKey) {
                    unitToMissionKey.remove(unit.unitId)
                }
                detachMember(oldKey, unit.unitId, CohortDetachReason.REORDERED, unit)
                unit.taskQueue = unit.taskQueue.detachTrailingPatrolMission(oldMid)
            }
            return task
        }

        if (group == null && cohortBatchId == null) {
            return task
        }

        // Shift+Patrol appended immediately after an existing PATROL task (even after Move / RallyWait) merges into one patrol route.
        if (batchAppend && kind == CohortMissionKind.PATROL && cohortBatchId != null) {
            val merged = tryAppendPatrolLeg(unit, task, BatchScopeKey(owner, cohortBatchId))
            if (merged != null) return merged
        }

        if (group != null && cohortBatchId == null) {
            return registerGroupTask(unit, task, group, kind, batchAppend, queuedBehindPrior, state)
        }

        val batchKey = BatchScopeKey(owner, checkNotNull(cohortBatchId))
        val activeBinding = activeBatchMissions[batchKey]
        if (activeBinding != null) {
            if (!matchesBinding(activeBinding, kind, batchAppend, task)) {
                return task
            }
            val mission = missions[activeBinding.key]
            if (mission != null && mission.actorPlayerId == owner) {
                val legId = addMemberToMission(mission, unit, task.target, task.formationTargetHeading, queuedBehindPrior, inCreationBatch = true)
                return task.copy(cohortMissionId = mission.missionId, patrolLegId = legId)
            }
        }
        val pending = pendingBatchSingletons[batchKey]
        if (pending != null && pending.unitId != unit.unitId) {
            if (pending.actorPlayerId == owner && pending.kind == kind && pending.batchAppend == batchAppend) {
                val firstUnit = state.units[pending.unitId]
                if (firstUnit != null && firstUnit.alive && firstUnit.ownerPlayerId == owner &&
                    hasTaskWithActionId(firstUnit, pending.actionId)
                ) {
                    val (mission, leg0Id) = createTwoUnitMission(pending, unit, task.target, task.formationTargetHeading)
                    pendingBatchSingletons.remove(batchKey)
                    activeBatchMissions[batchKey] = ActiveBatchBinding(
                        key = mission.key,
                        kind = kind,
                        batchAppend = batchAppend,
                        rallyTier = task.rallyTier,
                        rallyTimeoutSteps = task.rallyTimeoutSteps,
                    )
                    tagUnitTaskWithMission(firstUnit, pending.actionId, mission.missionId, pending.queuedBehindPrior, leg0Id)
                    if (!queuedBehindPrior || unit.taskQueue.size == 0) {
                        unitToMissionKey[unit.unitId] = mission.key
                    }
                    return task.copy(cohortMissionId = mission.missionId, patrolLegId = leg0Id)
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
            batchAppend = batchAppend,
            queuedBehindPrior = queuedBehindPrior,
            rallyTier = task.rallyTier,
            rallyTimeoutSteps = task.rallyTimeoutSteps,
        )
        return task
    }

    private fun registerRallyWaitTask(
        unit: MutableUnit,
        task: UnitTask,
        cohortBatchId: String?,
        batchAppend: Boolean,
        queuedBehindPrior: Boolean,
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
            if (activeBinding != null && matchesBinding(activeBinding, CohortMissionKind.RALLY_WAIT, batchAppend, normalizedTask)) {
                val mission = missions[activeBinding.key]
                if (mission != null && mission.actorPlayerId == owner) {
                    addMemberToMission(mission, unit, normalizedTask.target, null, queuedBehindPrior, inCreationBatch = true)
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
            it.rallyApproachLinkId = normalizedTask.rallyApproachLinkId?.takeIf { link -> link.isNotBlank() }
        }
        missions[record.key] = record
        if (!queuedBehindPrior || unit.taskQueue.size == 0) {
            unitToMissionKey[unit.unitId] = record.key
        }
        if (batchKey != null) {
            activeBatchMissions[batchKey] = ActiveBatchBinding(
                key = record.key,
                kind = CohortMissionKind.RALLY_WAIT,
                batchAppend = batchAppend,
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
        val assignedLegId: Int
        if (binding != null && binding.missionKey == existingKey && binding.legIndex in existingMission.patrolLegs.indices) {
            val leg = existingMission.patrolLegs[binding.legIndex]
            leg.addMemberSlot(unit.unitId, target, task.formationTargetHeading)
            assignedLegId = binding.legId
        } else {
            val newLegId = existingMission.allocatePatrolLegId()
            val newLeg = PatrolLegSpec(legId = newLegId).apply { addMemberSlot(unit.unitId, target, task.formationTargetHeading) }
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
            activePatrolAppendLegs[appendKey] = PatrolAppendBinding(existingKey, newIdx, newLegId)
            assignedLegId = newLegId
        }
        if (task.formationTargetHeading != null && task.formationTargetHeading.isFinite()) {
            existingMission.hasFormationSlots = true
        }
        bumpPlayerRevision(owner)
        return task.copy(cohortMissionId = existingMid, patrolLegId = assignedLegId)
    }

    private fun registerGroupTask(
        unit: MutableUnit,
        task: UnitTask,
        group: GroupMoveRequest,
        kind: CohortMissionKind,
        batchAppend: Boolean,
        queuedBehindPrior: Boolean,
        state: StepState,
    ): UnitTask {
        val owner = unit.ownerPlayerId
        val activeBinding = activeGroupMissions[group]
        if (activeBinding != null && matchesBinding(activeBinding, kind, batchAppend, task)) {
            val mission = missions[activeBinding.key]
            if (mission != null && mission.actorPlayerId == owner) {
                val legId = addMemberToMission(mission, unit, task.target, task.formationTargetHeading, queuedBehindPrior, inCreationBatch = true)
                return task.copy(cohortMissionId = mission.missionId, patrolLegId = legId)
            }
        }
        val pending = pendingGroupSingletons[group]
        if (pending != null && pending.unitId != unit.unitId) {
            if (pending.actorPlayerId == owner && pending.kind == kind && pending.batchAppend == batchAppend) {
                val firstUnit = state.units[pending.unitId]
                if (firstUnit != null && firstUnit.alive && firstUnit.ownerPlayerId == owner &&
                    hasTaskWithActionId(firstUnit, pending.actionId)
                ) {
                    val (mission, leg0Id) = createTwoUnitMission(pending, unit, task.target, task.formationTargetHeading)
                    pendingGroupSingletons.remove(group)
                    activeGroupMissions[group] = ActiveBatchBinding(
                        key = mission.key,
                        kind = kind,
                        batchAppend = batchAppend,
                        rallyTier = task.rallyTier,
                        rallyTimeoutSteps = task.rallyTimeoutSteps,
                    )
                    tagUnitTaskWithMission(firstUnit, pending.actionId, mission.missionId, pending.queuedBehindPrior, leg0Id)
                    if (!queuedBehindPrior || unit.taskQueue.size == 0) {
                        unitToMissionKey[unit.unitId] = mission.key
                    }
                    return task.copy(cohortMissionId = mission.missionId, patrolLegId = leg0Id)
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
            batchAppend = batchAppend,
            queuedBehindPrior = queuedBehindPrior,
        )
        return task
    }

    private fun matchesBinding(
        binding: ActiveBatchBinding,
        kind: CohortMissionKind,
        batchAppend: Boolean,
        task: UnitTask,
    ): Boolean {
        if (binding.kind != kind || binding.batchAppend != batchAppend) return false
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
    ): Pair<CohortMissionRecord, Int?> {
        val owner = first.actorPlayerId
        val mid = allocateMissionId(owner)
        val initialMembers = linkedSetOf(first.unitId, secondUnit.unitId)
        val record = CohortMissionRecord(
            missionId = mid,
            actorPlayerId = owner,
            kind = first.kind,
            initialMembers = initialMembers,
        )
        val leg0Id = if (first.kind == CohortMissionKind.PATROL) record.allocatePatrolLegId() else null
        val leg0 = PatrolLegSpec(legId = leg0Id ?: 0)
        first.target?.let { leg0.addMemberSlot(first.unitId, it, first.heading) }
        secondTarget?.let { leg0.addMemberSlot(secondUnit.unitId, it, secondHeading) }
        if (first.kind == CohortMissionKind.PATROL && leg0.slotByUnitId.isNotEmpty()) {
            record.patrolLegs.add(leg0)
        }
        record.rallyTier = first.rallyTier
        record.rallyTimeoutSteps = first.rallyTimeoutSteps
        record.rallyAnchor = if (leg0.slotByUnitId.isNotEmpty()) leg0.commonAnchor else first.target
        record.hasFormationSlots = (first.heading != null && first.heading.isFinite()) ||
            (secondHeading != null && secondHeading.isFinite()) ||
            leg0.hasDistinctSlots
        missions[record.key] = record
        bumpPlayerRevision(owner)
        return record to leg0Id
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
        queuedBehindPrior: Boolean,
        inCreationBatch: Boolean,
    ): Int? {
        if (inCreationBatch) {
            mission.initialMemberIds.add(unit.unitId)
        }
        if (mission.activeMembers.add(unit.unitId)) {
            bumpPlayerRevision(mission.actorPlayerId)
        }
        if (heading != null && heading.isFinite()) {
            mission.hasFormationSlots = true
        }
        var legId: Int? = null
        if (mission.kind == CohortMissionKind.PATROL && target != null) {
            val leg0 = mission.patrolLegs.firstOrNull() ?: PatrolLegSpec(mission.allocatePatrolLegId()).also {
                mission.patrolLegs.add(it)
            }
            leg0.addMemberSlot(unit.unitId, target, heading)
            legId = leg0.legId
        }
        if (!queuedBehindPrior || unit.taskQueue.size == 0) {
            unitToMissionKey[unit.unitId] = mission.key
        }
        return legId
    }

    private fun hasTaskWithActionId(unit: MutableUnit, actionId: String): Boolean {
        val tasks = unit.taskQueue.tasks
        for (i in 0 until tasks.size) {
            if (tasks[i].actionId == actionId) return true
        }
        return false
    }

    private fun tagUnitTaskWithMission(
        unit: MutableUnit,
        actionId: String,
        missionId: Long,
        queuedBehindPrior: Boolean,
        patrolLegId: Int?,
    ) {
        val tasks = unit.taskQueue.tasks
        if (tasks.isEmpty()) return
        var rebuilt = UnitTaskQueue()
        var found = false
        for (i in 0 until tasks.size) {
            val t = tasks[i]
            if (!found && t.actionId == actionId) {
                rebuilt = rebuilt.append(t.copy(cohortMissionId = missionId, patrolLegId = patrolLegId ?: t.patrolLegId))
                found = true
            } else {
                rebuilt = rebuilt.append(t)
            }
        }
        if (found) {
            unit.taskQueue = rebuilt
            if (!queuedBehindPrior || unit.taskQueue.head?.cohortMissionId == missionId) {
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

    fun sealBatchKey(ownerPlayerId: String, batchId: String, state: StepState) {
        val key = BatchScopeKey(ownerPlayerId, batchId)
        pendingBatchSingletons.remove(key)
        val active = activeBatchMissions.remove(key)
        if (active != null) {
            missions[active.key]?.let { finalizeMissionPatrolAnchors(it) }
        }
        sealPatrolAppends(state, key)
    }

    private fun sealPatrolAppends(state: StepState, batch: BatchScopeKey? = null) {
        if (activePatrolAppendLegs.isEmpty()) return
        // Subset splits consume mission IDs. A restored linked map and a warmed hash map
        // must use the same checkpoint key order, independent of capacity or insertion.
        val keys = activePatrolAppendLegs.keys.filterTo(ArrayList()) { batch == null || it.batchKey == batch }
        if (keys.size > 1) keys.sortWith(compareBy(
            { it.batchKey.ownerPlayerId }, { it.batchKey.batchId },
            { it.missionKey.ownerPlayerId }, { it.missionKey.missionId },
        ))
        // Remove all selected entries before finalization, which may itself detach a mission.
        val pending = keys.map { activePatrolAppendLegs.getValue(it) }
        for (key in keys) activePatrolAppendLegs.remove(key)
        for (binding in pending) finalizePatrolAppendBinding(binding, state)
    }

    private fun finalizePatrolAppendBinding(binding: PatrolAppendBinding, state: StepState) {
        val mission = missions[binding.missionKey] ?: return
        val legIdx = mission.patrolLegs.indexOfFirst { it.legId == binding.legId }
        if (legIdx < 0) {
            finalizeMissionPatrolAnchors(mission)
            return
        }
        val addedLeg = mission.patrolLegs[legIdx]
        val addedMembers = LinkedHashSet<String>(addedLeg.slotByUnitId.keys)
        if (addedMembers.containsAll(mission.activeMembers)) {
            finalizeMissionPatrolAnchors(mission)
            return
        }

        // Partial subset append (solo or true subset): undo partial leg mutation on the shared mission first.
        mission.patrolLegs.removeAt(legIdx)
        if (legIdx < mission.currentLegIndex) {
            mission.currentLegIndex = (mission.currentLegIndex - 1).coerceAtLeast(0)
        }
        finalizeMissionPatrolAnchors(mission)

        val owner = mission.actorPlayerId
        val oldMid = mission.missionId
        if (addedMembers.size <= 1) {
            for (uid in addedMembers) {
                val unit = state.units[uid]
                if (unitToMissionKey[uid] == mission.key) {
                    unitToMissionKey.remove(uid)
                }
                detachMember(mission.key, uid, CohortDetachReason.REORDERED, unit)
                if (unit != null) {
                    unit.taskQueue = unit.taskQueue.detachTrailingPatrolMission(oldMid)
                }
            }
            return
        }

        // Multi-unit true subset (>= 2 members): split cleanly into a new cohort patrol mission so neither
        // the subset nor the remaining members of the original mission can deadlock.
        val subsetUnits = ArrayList<MutableUnit>(addedMembers.size)
        for (uid in addedMembers) {
            val u = state.units[uid] ?: continue
            if (u.alive && u.ownerPlayerId == owner) subsetUnits.add(u)
        }
        if (subsetUnits.size <= 1) {
            for (uid in addedMembers) {
                val u = state.units[uid]
                if (unitToMissionKey[uid] == mission.key) unitToMissionKey.remove(uid)
                detachMember(mission.key, uid, CohortDetachReason.REORDERED, u)
                if (u != null) u.taskQueue = u.taskQueue.detachTrailingPatrolMission(oldMid)
            }
            return
        }
        val newMid = allocateMissionId(owner)
        val subsetIds = subsetUnits.mapTo(LinkedHashSet(subsetUnits.size * 2)) { it.unitId }
        val newMission = CohortMissionRecord(newMid, owner, CohortMissionKind.PATROL, subsetIds)
        val templateTasks = trailingPatrolTasksForMission(subsetUnits[0], oldMid)
        val newLegIds = ArrayList<Int>(templateTasks.size)
        for (k in 0 until templateTasks.size) {
            val lid = newMission.allocatePatrolLegId()
            newLegIds.add(lid)
            val spec = PatrolLegSpec(legId = lid)
            for (uIdx in 0 until subsetUnits.size) {
                val u = subsetUnits[uIdx]
                val uTasks = trailingPatrolTasksForMission(u, oldMid)
                val t = uTasks.getOrNull(k) ?: templateTasks[k]
                val pt = t.target ?: continue
                spec.addMemberSlot(u.unitId, pt, t.formationTargetHeading)
                if (t.formationTargetHeading != null && t.formationTargetHeading.isFinite()) {
                    newMission.hasFormationSlots = true
                }
            }
            newMission.patrolLegs.add(spec)
        }
        for (uIdx in 0 until subsetUnits.size) {
            val u = subsetUnits[uIdx]
            detachMember(mission.key, u.unitId, CohortDetachReason.REORDERED, u)
            u.taskQueue = u.taskQueue.retagTrailingPatrolMission(oldMid, newMid, newLegIds)
            if (u.taskQueue.head?.cohortMissionId == newMid) {
                unitToMissionKey[u.unitId] = newMission.key
            } else if (unitToMissionKey[u.unitId] == mission.key) {
                unitToMissionKey.remove(u.unitId)
            }
        }
        missions[newMission.key] = newMission
        finalizeMissionPatrolAnchors(newMission)
        bumpPlayerRevision(owner)
    }

    private fun trailingPatrolTasksForMission(unit: MutableUnit, missionId: Long): List<UnitTask> {
        val tasks = unit.taskQueue.tasks
        var start = tasks.size
        while (start > 0) {
            val t = tasks[start - 1]
            if (t.kind == UnitTaskKind.PATROL && t.cohortMissionId == missionId) start-- else break
        }
        return if (start < tasks.size) tasks.subList(start, tasks.size) else emptyList()
    }

    private fun finalizeMissionPatrolAnchors(mission: CohortMissionRecord) {
        if (mission.kind != CohortMissionKind.PATROL || mission.patrolLegs.isEmpty()) return
        mission.syncWaypointsFromLegs()
        if (!mission.hasFormationSlots) {
            for (i in 0 until mission.patrolLegs.size) {
                if (mission.patrolLegs[i].hasDistinctSlots) {
                    mission.hasFormationSlots = true
                    break
                }
            }
        }
    }

    fun sealBatchBindingsOnStep(state: StepState) {
        for (active in activeBatchMissions.values) {
            missions[active.key]?.let { finalizeMissionPatrolAnchors(it) }
        }
        sealPatrolAppends(state)
        pendingBatchSingletons.clear()
        activeBatchMissions.clear()
        pendingGroupSingletons.clear()
        activeGroupMissions.clear()
    }

    internal val pacingScratch = ArrayList<MutableUnit>()

    fun reconcileStep(state: StepState) {
        // Always prune dead/reclaimed/carried formation hold entries even when no cohort mission is active.
        if (formationHoldByUnit.isNotEmpty()) {
            formationHoldByUnit.entries.removeIf { (uid, _) ->
                val u = state.units[uid]
                u == null || !u.alive || u.reclaimed || u.carriedBy != null
            }
        }
        sealBatchBindingsOnStep(state)
        if (missions.isEmpty()) return

        val deadOrGone = ArrayList<Pair<CohortMissionKey, Pair<String, CohortDetachReason>>>()
        for ((mKey, mission) in missions) {
            for (index in 0 until mission.activeMembers.size) {
                val uid = mission.activeMembers.id(index)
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
            for (index in 0 until mission.activeMembers.size) {
                val uid = mission.activeMembers.id(index)
                val u = state.units[uid] ?: continue
                val headMid = u.taskQueue.head?.cohortMissionId
                if (headMid != null) {
                    val cached = unitToMissionKey[uid]
                    if (cached != null && cached.missionId == headMid && cached.ownerPlayerId == u.ownerPlayerId) continue
                    if (headMid == mKey.missionId && u.ownerPlayerId == mKey.ownerPlayerId) {
                        unitToMissionKey[uid] = mKey
                    } else {
                        val headKey = CohortMissionKey(u.ownerPlayerId, headMid)
                        if (headKey in missions) unitToMissionKey[uid] = headKey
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
            for (index in 0 until mission.activeMembers.size) {
                val uid = mission.activeMembers.id(index)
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
