package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.UnitObservation
import java.util.Collections

/** Session-local presentation IDs; callers admit members through the authorized selection boundary. */
class SelectionState(private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private val selected = linkedSetOf<String>()
    private var selectedSnapshot: Set<String> = Collections.emptySet()
    private var explicitPrimary: String? = null
    private val groups = Array(10) { linkedSetOf<String>() }
    private val liveGroupCounts = IntArray(10)
    private var totalGroupMembersCount: Int = 0
    private val lastRecallMillis = arrayOfNulls<Long>(10)
    val selectedIds: Set<String> get() = selectedSnapshot
    val primaryId: String? get() = explicitPrimary?.takeIf { it in selected } ?: selected.lastOrNull()
    var revision: Long = 0L
        private set
    var groupCountsRevision: Long = 0L
        private set

    fun hasAnyGroupMembers(): Boolean = totalGroupMembersCount > 0

    fun liveGroupCount(index: Int): Int {
        require(index in groups.indices)
        return liveGroupCounts[index]
    }

    private fun refreshSnapshot() {
        selectedSnapshot = if (selected.isEmpty()) Collections.emptySet()
        else Collections.unmodifiableSet(LinkedHashSet(selected))
    }

    private fun updateGroupCount(index: Int, unitsById: Map<String, UnitObservation>?) {
        val grp = groups[index]
        val aliveCount = if (grp.isEmpty()) {
            0
        } else if (unitsById != null) {
            var count = 0
            for (id in grp) {
                if (unitsById[id]?.alive == true) count++
            }
            count
        } else {
            grp.size
        }
        if (liveGroupCounts[index] != aliveCount) {
            liveGroupCounts[index] = aliveCount
            groupCountsRevision++
        }
    }

    fun select(ids: Collection<String>, mode: SelectionMode = SelectionMode.REPLACE) {
        val beforeSize = selected.size
        val beforePrimary = primaryId
        val beforeOrder = if (beforeSize == 0) emptyList() else selected.toList()
        when (mode) {
            SelectionMode.REPLACE -> {
                selected.clear()
                selected.addAll(ids)
                explicitPrimary = null
            }
            SelectionMode.ADD -> {
                val addedAny = selected.addAll(ids)
                if (addedAny || ids.isNotEmpty()) explicitPrimary = null
            }
            SelectionMode.TOGGLE -> {
                val unique = if (ids is Set<String>) ids else ids.toSet()
                for (id in unique) {
                    if (!selected.remove(id)) selected.add(id)
                }
                if (explicitPrimary !in selected) explicitPrimary = null
            }
        }
        val orderChanged = if (beforeOrder.size != selected.size) true else {
            var diff = false
            var idx = 0
            for (item in selected) {
                if (beforeOrder[idx++] != item) {
                    diff = true
                    break
                }
            }
            diff
        }
        if (orderChanged || beforePrimary != primaryId) {
            refreshSnapshot()
            revision++
        }
    }

    /** Explicitly switches the primary unit inside the existing [selectedIds] set without mutating membership. */
    fun setPrimary(unitId: String): Boolean {
        if (unitId !in selected) return false
        if (primaryId == unitId) return true
        explicitPrimary = unitId
        revision++
        return true
    }

    fun saveGroup(index: Int, unitsById: Map<String, UnitObservation>? = null) {
        require(index in groups.indices)
        val grp = groups[index]
        totalGroupMembersCount -= grp.size
        grp.clear()
        grp.addAll(selected)
        totalGroupMembersCount += grp.size
        updateGroupCount(index, unitsById)
    }

    /** Appends current [selectedIds] to group [index] without clearing existing members. */
    fun appendGroup(index: Int, unitsById: Map<String, UnitObservation>? = null) {
        require(index in groups.indices)
        val grp = groups[index]
        val before = grp.size
        grp.addAll(selected)
        totalGroupMembersCount += (grp.size - before)
        updateGroupCount(index, unitsById)
    }

    fun groupMembers(index: Int): Set<String> {
        require(index in groups.indices)
        val grp = groups[index]
        if (grp.isEmpty()) return Collections.emptySet()
        return Collections.unmodifiableSet(LinkedHashSet(grp))
    }

    fun recallGroup(index: Int, eligibleIds: Set<String>, additive: Boolean = false): String? {
        require(index in groups.indices)
        val grp = groups[index]
        val members = if (grp.isEmpty()) emptyList() else grp.filter { it in eligibleIds }
        select(members, if (additive) SelectionMode.ADD else SelectionMode.REPLACE)
        val now = clockMillis()
        val previous = lastRecallMillis[index]
        lastRecallMillis[index] = now
        return if (previous != null && now - previous in 0L until 700L) members.lastOrNull() else null
    }

    /**
     * Zero-Set fast-path reconciliation for `SandboxSession.publishFrame()` (`ENG-P023-004`).
     * Short-circuits in O(1) when neither [selected] nor any control group has members, and updates
     * cached [liveGroupCounts] in a single pass without intermediate Set/List allocations.
     */
    fun reconcile(observation: PlayerObservation, unitsById: Map<String, UnitObservation>) {
        if (selected.isEmpty() && totalGroupMembersCount == 0) return

        if (selected.isNotEmpty()) {
            var changed = false
            val iter = selected.iterator()
            while (iter.hasNext()) {
                val id = iter.next()
                val unit = unitsById[id]
                if (unit == null || !unit.alive) {
                    iter.remove()
                    changed = true
                }
            }
            if (explicitPrimary != null && explicitPrimary !in selected) {
                explicitPrimary = null
            }
            if (changed) {
                refreshSnapshot()
                revision++
            }
        }

        if (totalGroupMembersCount > 0) {
            val events = observation.events
            val hasRemovalEvents = events.any {
                it.kind == "building-reclaimed" || it.kind == "construction-cancelled"
            }
            for (g in groups.indices) {
                val grp = groups[g]
                if (grp.isEmpty()) {
                    if (liveGroupCounts[g] != 0) {
                        liveGroupCounts[g] = 0
                        groupCountsRevision++
                    }
                    continue
                }
                var aliveCount = 0
                val iter = grp.iterator()
                while (iter.hasNext()) {
                    val id = iter.next()
                    val unit = unitsById[id]
                    val removedByEvent = hasRemovalEvents && events.any { ev ->
                        ev.unitId == id && (ev.kind == "building-reclaimed" || ev.kind == "construction-cancelled")
                    }
                    if ((unit != null && !unit.alive) || removedByEvent) {
                        iter.remove()
                        totalGroupMembersCount--
                    } else if (unit != null && unit.alive) {
                        aliveCount++
                    }
                }
                if (liveGroupCounts[g] != aliveCount) {
                    liveGroupCounts[g] = aliveCount
                    groupCountsRevision++
                }
            }
        }
    }

    fun reconcile(visibleAliveIds: Set<String>, observedDeadIds: Set<String>) {
        val changed = selected.retainAll(visibleAliveIds)
        if (explicitPrimary != null && explicitPrimary !in selected) {
            explicitPrimary = null
        }
        if (changed) {
            refreshSnapshot()
            revision++
        }
        var total = 0
        for (g in groups.indices) {
            val grp = groups[g]
            if (grp.isNotEmpty()) {
                grp.removeAll(observedDeadIds)
            }
            total += grp.size
            val aliveCount = if (grp.isEmpty()) 0 else grp.count { it in visibleAliveIds }
            if (liveGroupCounts[g] != aliveCount) {
                liveGroupCounts[g] = aliveCount
                groupCountsRevision++
            }
        }
        totalGroupMembersCount = total
    }

    fun clear() {
        if (selected.isNotEmpty() || explicitPrimary != null) revision++
        selected.clear()
        selectedSnapshot = Collections.emptySet()
        explicitPrimary = null
        var hadCounts = false
        for (g in groups.indices) {
            groups[g].clear()
            if (liveGroupCounts[g] != 0) {
                liveGroupCounts[g] = 0
                hadCounts = true
            }
        }
        if (hadCounts) groupCountsRevision++
        totalGroupMembersCount = 0
        lastRecallMillis.fill(null)
    }
}

enum class SelectionMode { REPLACE, ADD, TOGGLE }
