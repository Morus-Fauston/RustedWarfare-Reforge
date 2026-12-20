package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.navigation.GroupMoveRequest
import com.rustedwarfare.reforge.core.sim.tactics.UnitTaskQueue

/**
 * Dense, insertion-ordered keys with a reusable open-addressed directory. Iteration through the
 * Map interface is for checkpoints and diagnostics. The simulation uses indices. Deletions
 * compact entries in order, so never hold indices across structural changes.
 */
internal class OrderedIdTable<V : Any> : AbstractMutableMap<String, V>() {
    private var ids = arrayOfNulls<String>(4)
    private var items = arrayOfNulls<Any>(4)
    private var directory = IntArray(8)
    private var count = 0
    var layoutRevision = 0L
        private set

    override val size get() = count
    fun id(i: Int) = checkNotNull(ids[i])
    @Suppress("UNCHECKED_CAST")
    fun item(i: Int) = items[i] as V

    private fun probe(key: String): Int {
        val mask = directory.size - 1
        val hash = key.hashCode()
        var bucket = (hash xor (hash ushr 16)) and mask
        while (true) {
            val i = directory[bucket] - 1
            if (i < 0 || ids[i] == key) return bucket
            bucket = (bucket + 1) and mask
        }
    }

    fun index(key: String) = directory[probe(key)] - 1
    override fun containsKey(key: String) = index(key) >= 0
    override fun get(key: String): V? {
        val i = index(key)
        return if (i < 0) null else item(i)
    }

    private fun ensure(n: Int) {
        if (n <= ids.size) return
        var capacity = ids.size * 2
        while (capacity < n) capacity *= 2
        ids = ids.copyOf(capacity)
        items = items.copyOf(capacity)
        directory = IntArray(capacity * 2)
        reindex()
    }

    private fun reindex() {
        directory.fill(0)
        for (i in 0 until count) directory[probe(id(i))] = i + 1
    }

    override fun put(key: String, value: V): V? {
        ensure(count + 1)
        val bucket = probe(key)
        val i = directory[bucket] - 1
        if (i >= 0) {
            val old = item(i)
            items[i] = value
            return old
        }
        layoutRevision++
        ids[count] = key
        items[count] = value
        directory[bucket] = ++count
        return null
    }

    override fun clear() {
        if (count > 0) {
            layoutRevision++
            ids.fill(null, 0, count)
            items.fill(null, 0, count)
            count = 0
            directory.fill(0)
        }
    }

    override fun remove(key: String): V? {
        val i = index(key)
        if (i < 0) return null
        val old = item(i)
        layoutRevision++
        ids.copyInto(ids, i, i + 1, count)
        items.copyInto(items, i, i + 1, count)
        ids[--count] = null
        items[count] = null
        reindex()
        return old
    }

    fun copyFrom(source: OrderedIdTable<V>) {
        clear()
        ensure(source.count)
        layoutRevision = source.layoutRevision
        count = source.count
        if (count == 0) return
        source.ids.copyInto(ids, endIndex = count)
        source.items.copyInto(items, endIndex = count)
        if (directory.size == source.directory.size) source.directory.copyInto(directory) else reindex()
    }

    fun retain(marked: StepMarks) {
        var dst = 0
        for (i in 0 until count) if (i in marked) {
            ids[dst] = ids[i]
            items[dst++] = items[i]
        }
        if (dst == count) return
        layoutRevision++
        ids.fill(null, dst, count)
        items.fill(null, dst, count)
        count = dst
        reindex()
    }

    override val entries: MutableSet<MutableMap.MutableEntry<String, V>>
        get() = object : AbstractMutableSet<MutableMap.MutableEntry<String, V>>() {
            override val size get() = count
            override fun add(element: MutableMap.MutableEntry<String, V>): Boolean = throw UnsupportedOperationException()
            override fun iterator() = object : MutableIterator<MutableMap.MutableEntry<String, V>> {
                var next = 0
                var removable = false
                override fun hasNext() = next < count
                override fun next(): MutableMap.MutableEntry<String, V> {
                    if (!hasNext()) throw NoSuchElementException()
                    removable = true
                    val i = next++
                    return object : java.util.AbstractMap.SimpleEntry<String, V>(id(i), item(i)) {
                        override fun setValue(value: V): V {
                            put(key, value)
                            return super.setValue(value)
                        }
                    }
                }
                override fun remove() {
                    check(removable)
                    this@OrderedIdTable.remove(id(--next))
                    removable = false
                }
            }
        }
}

internal class OrderedIds : AbstractMutableSet<String>() {
    private val table = OrderedIdTable<Unit>()
    override val size get() = table.size
    override fun contains(element: String) = table.containsKey(element)
    override fun add(element: String) = table.put(element, Unit) == null
    override fun remove(element: String) = table.remove(element) != null
    override fun iterator() = table.keys.iterator()
    override fun clear() = table.clear()
    fun id(i: Int) = table.id(i)
    fun retain(marked: StepMarks) = table.retain(marked)
    fun copyFrom(source: OrderedIds) = table.copyFrom(source.table)
}

/**
 * Work-slot-local memoization. A queue is immutable. The directory's layout revision is inherited
 * from the committed state and only changes when an ID is inserted or removed. A failed candidate
 * is discarded, including its cache. Values can change in place without moving any ID.
 */
internal class TaskGroupIndex {
    private class Row {
        var queue: UnitTaskQueue? = null
        var revision = -1L
        var positions = IntArray(0)
    }

    private var rows = arrayOfNulls<Row>(0)
    private val active = StepMarks()
    var rebuiltRows = 0L
        private set

    fun release(cell: Int) {
        if (cell in rows.indices) rows[cell]?.queue = null
    }

    fun prune(groups: OrderedIdTable<GroupMoveRequest>, slots: UnitSlots) {
        if (groups.isEmpty()) return
        if (rows.size < slots.limit) rows = rows.copyOf(slots.limit * 2)
        active.begin(groups.size)
        for (cell in 0 until slots.limit) {
            val unit = slots[cell]
            if (unit == null || !unit.alive || unit.taskQueue.size == 0) {
                release(cell)
                continue
            }
            val queue = unit.taskQueue
            val row = rows[cell] ?: Row().also { rows[cell] = it }
            if (row.queue !== queue || row.revision != groups.layoutRevision) {
                if (row.positions.size < queue.size) row.positions = IntArray(queue.size * 2)
                for (i in 0 until queue.size) row.positions[i] = groups.index(queue.tasks[i].actionId)
                row.queue = queue
                row.revision = groups.layoutRevision
                rebuiltRows++
            }
            for (i in 0 until queue.size) {
                val group = row.positions[i]
                if (group >= 0) active.add(group)
            }
        }
        groups.retain(active)
    }
}
