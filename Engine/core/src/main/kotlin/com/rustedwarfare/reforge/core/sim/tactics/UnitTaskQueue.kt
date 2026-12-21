package com.rustedwarfare.reforge.core.sim.tactics
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*

/** Immutable value: 30 physical slots, at most 29 active. Slot 29 is still written at capacity. */
internal class UnitTaskQueue private constructor(private val slots: List<UnitTask?>, val size: Int) {
    constructor() : this(List(30) { null }, 0)

    val head: UnitTask? get() = if (size > 0) slots[0] else null
    val second: UnitTask? get() = if (size > 1) slots[1] else null
    val tasks: List<UnitTask> = immutable(slots.take(size).map { checkNotNull(it) })

    fun append(task: UnitTask): UnitTaskQueue {
        val next = slots.toMutableList()
        next[size] = task
        return UnitTaskQueue(next, if (size < 29) size + 1 else size)
    }

    fun pop(): UnitTaskQueue {
        check(size > 0)
        return UnitTaskQueue(slots.drop(1) + null, size - 1)
    }
    fun replaceHead(task: UnitTask): UnitTaskQueue {
        check(size > 0)
        val next = slots.toMutableList()
        next[0] = task
        return UnitTaskQueue(next, size)
    }

    /**
     * Rotates the leading contiguous patrol segment matching [missionId] (including null for
     * solo patrol chains) by one leg in place without dropping the head at full capacity (29 active tasks)
     * or disturbing trailing non-patrol tasks.
     */
    fun rotatePatrolSegment(missionId: Long? = null): UnitTaskQueue {
        check(size > 0)
        var segLen = 0
        while (segLen < size) {
            val t = slots[segLen] ?: break
            if (t.kind != UnitTaskKind.PATROL) break
            if (t.cohortMissionId != missionId) break
            segLen++
        }
        if (segLen <= 1) return this
        val next = slots.toMutableList()
        val first = next[0]
        for (i in 0 until segLen - 1) {
            next[i] = next[i + 1]
        }
        next[segLen - 1] = first
        return UnitTaskQueue(next, size)
    }

    /**
     * Rotates the leading contiguous patrol segment matching [missionId] in place so the leg
     * bearing [targetLegId] becomes the head task (preserving all 29 tasks at capacity).
     */
    fun rotatePatrolSegmentToLeg(missionId: Long, targetLegId: Int): UnitTaskQueue {
        if (size <= 1) return this
        var segLen = 0
        var targetIdx = -1
        while (segLen < size) {
            val t = slots[segLen] ?: break
            if (t.kind != UnitTaskKind.PATROL || t.cohortMissionId != missionId) break
            if (targetIdx < 0 && t.patrolLegId == targetLegId) targetIdx = segLen
            segLen++
        }
        if (segLen <= 1 || targetIdx <= 0) return this
        val next = slots.toMutableList()
        for (i in 0 until segLen) {
            next[i] = slots[(i + targetIdx) % segLen]
        }
        return UnitTaskQueue(next, size)
    }

    /**
     * Strips cohort patrol binding from the trailing contiguous PATROL tasks matching [missionId]
     * when a single member is independently appended a new personal patrol waypoint.
     */
    /**
     * Re-tags a trailing contiguous cohort `PATROL` segment belonging to [oldMissionId] with [newMissionId]
     * and aligned [newLegIds] when a multi-unit subset splits off into an independent cohort patrol.
     */
    fun retagTrailingPatrolMission(oldMissionId: Long, newMissionId: Long, newLegIds: List<Int>): UnitTaskQueue {
        if (size == 0) return this
        var start = size
        while (start > 0) {
            val t = slots[start - 1]
            if (t != null && t.kind == UnitTaskKind.PATROL && t.cohortMissionId == oldMissionId) {
                start--
            } else {
                break
            }
        }
        if (start == size) return this
        val next = slots.toMutableList()
        var legIdx = 0
        for (i in start until size) {
            val t = next[i] ?: continue
            val assignedLegId = newLegIds.getOrNull(legIdx) ?: t.patrolLegId
            next[i] = t.copy(cohortMissionId = newMissionId, patrolLegId = assignedLegId)
            legIdx++
        }
        return UnitTaskQueue(next, size)
    }

    fun detachTrailingPatrolMission(missionId: Long): UnitTaskQueue {
        if (size == 0) return this
        var idx = size - 1
        var changed = false
        val next = slots.toMutableList()
        while (idx >= 0) {
            val t = next[idx] ?: break
            if (t.kind != UnitTaskKind.PATROL || t.cohortMissionId != missionId) break
            next[idx] = t.copy(cohortMissionId = null, patrolLegId = null)
            changed = true
            idx--
        }
        return if (changed) UnitTaskQueue(next, size) else this
    }

    /** Losslessly moves the head task to the tail of the active queue (preserves all 29 tasks at capacity). */
    fun rotateHeadToTail(): UnitTaskQueue {
        if (size <= 1) return this
        val next = slots.toMutableList()
        val first = next[0]
        for (i in 0 until size - 1) {
            next[i] = next[i + 1]
        }
        next[size - 1] = first
        return UnitTaskQueue(next, size)
    }

    // Every edit constructs a new queue, including an append into the inactive slot.
    // Only cache a successful check of this immutable value, never a unit or its world.
    private var validated = false

    fun validateCandidate() {
        if (validated) return
        require(slots.size == 30 && size in 0..29) {
            "Invalid task queue capacity"
        }
        for (i in 0 until size) {
            require(slots[i] != null) { "Invalid task queue capacity" }
        }
        // Include the inactive capacity slot: it is written by a full append and later shifted.
        for (i in 0 until 30) {
            val task = slots[i] ?: continue
            require(task.extraWorkRange == 0f && (!task.automaticRepair || task.kind == UnitTaskKind.CONSTRUCT)) {
                "Invalid automatic repair task"
            }
            require(task.actionId.isNotEmpty() && (task.atStep == null || task.atStep >= 0)) {
                "Invalid task identity"
            }
            require(task.formationTargetHeading == null || task.formationTargetHeading.isFinite()) {
                "Invalid formation target heading"
            }
            require(task.rallyTimeoutSteps == null || task.rallyTimeoutSteps > 0L) {
                "Invalid rally timeout steps"
            }
            when (task.kind) {
                UnitTaskKind.MOVE, UnitTaskKind.ATTACK_MOVE, UnitTaskKind.PATROL, UnitTaskKind.RALLY_WAIT -> require(task.target?.let {
                    it.x.isFinite() && it.y.isFinite()
                } == true && task.targetUnitId == null) { "Invalid point task" }
                UnitTaskKind.GUARD -> require(
                    ((task.target != null) xor (!task.targetUnitId.isNullOrEmpty())) &&
                        (task.target?.let { it.x.isFinite() && it.y.isFinite() } != false),
                ) { "Invalid guard task" }
                UnitTaskKind.ATTACK, UnitTaskKind.LOAD_INTO, UnitTaskKind.LOAD_UP -> require(task.target == null && !task.targetUnitId.isNullOrEmpty()) {
                    "Invalid attack task"
                }
                UnitTaskKind.UNLOAD -> require(
                    task.targetUnitId == null &&
                        (task.target?.let { it.x.isFinite() && it.y.isFinite() } != false),
                ) { "Invalid unload task" }
                UnitTaskKind.BUILD -> require(task.target?.let { it.x.isFinite() && it.y.isFinite() } == true &&
                    !task.buildingTypeId.isNullOrEmpty() && isLowerHex32(task.buildingNonce) &&
                    task.targetUnitId == null) { "Invalid construction intent" }
                UnitTaskKind.CONSTRUCT, UnitTaskKind.RECLAIM -> require(!task.targetUnitId.isNullOrEmpty() && task.target == null) {
                    "Invalid construction target"
                }
            }
        }
        validated = true
    }

    companion object {
        private fun isLowerHex32(value: String?): Boolean {
            if (value == null || value.length != 32) return false
            for (i in 0 until 32) {
                val c = value[i]
                if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) return false
            }
            return true
        }
    }
}
