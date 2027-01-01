package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.navigation.GroupMoveRequest
import com.rustedwarfare.reforge.core.sim.Action

/** Submission order is also checkpoint order. A fork shares immutable entries, never the list. */
internal class ScheduledOrderQueue {
    class Entry(
        val action: Action,
        val group: GroupMoveRequest?,
        val batchToken: String?,
        val worldId: String?,
    )

    private val pending = ArrayList<Entry>()
    val entries: List<Entry> get() = pending
    val actions: List<Action> = object : AbstractList<Action>() {
        override val size get() = pending.size
        override fun get(index: Int) = pending[index].action
    }

    fun enqueue(action: Action, group: GroupMoveRequest? = null, batchToken: String? = null, worldId: String? = null) {
        pending.add(Entry(action, group, batchToken, worldId))
    }

    /** Drain only on the candidate, so a failed advance can retry the same batch. */
    fun pollDue(step: Long): List<Entry> {
        var due: ArrayList<Entry>? = null
        for (i in pending.indices) {
            val entry = pending[i]
            val at = checkNotNull(entry.action.atStep)
            require(at >= step) { "advance cannot skip a scheduled action step" }
            if (at == step) {
                if (due == null) due = ArrayList()
                due.add(entry)
            }
        }
        if (due == null) return emptyList()
        pending.removeAll { it.action.atStep == step }
        return due
    }

    fun cancelActor(actor: String) {
        pending.removeAll { it.action.actorPlayerId == actor }
    }

    fun cancelWorld(worldId: String, resolve: (Action) -> String) {
        pending.removeAll { (it.worldId ?: resolve(it.action)) == worldId }
    }

    fun clear() = pending.clear()

    fun forkInto(destination: ScheduledOrderQueue) {
        destination.clear()
        for (i in pending.indices) destination.pending.add(pending[i])
    }
}
