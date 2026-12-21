package com.rustedwarfare.reforge.core.sim.runtime

import java.util.AbstractMap.SimpleImmutableEntry

/**
 * A published snapshot never borrows a writable buffer. Stable keys share one directory
 * and unchanged immutable entries. Only the references array and changed rows are new.
 * Iteration follows the directory (hash order for sight, insertion order for factories).
 */
internal class FrozenRows<V : Any> private constructor(
    private val index: Map<String, Int>,
    private val rows: Array<SimpleImmutableEntry<String, V>>,
) : AbstractMap<String, V>() {
    override val size get() = rows.size
    override fun containsKey(key: String) = index.containsKey(key)
    override fun get(key: String): V? = index[key]?.let { rows[it].value }

    override val entries: Set<Map.Entry<String, V>> = object : AbstractSet<Map.Entry<String, V>>() {
        override val size get() = rows.size
        override fun iterator(): Iterator<Map.Entry<String, V>> = object : Iterator<Map.Entry<String, V>> {
            private val order = index.values.iterator()
            override fun hasNext() = order.hasNext()
            override fun next(): Map.Entry<String, V> = rows[order.next()]
        }
    }

    private fun replaced(id: String, next: V): FrozenRows<V> {
        val copy = rows.copyOf()
        copy[index.getValue(id)] = SimpleImmutableEntry(id, next)
        return FrozenRows(index, copy)
    }

    companion object {
        fun <V : Any> replace(source: Map<String, V>, id: String, next: V): FrozenRows<V> {
            if (source is FrozenRows) return source.replaced(id, next)
            val index = LinkedHashMap<String, Int>()
            val iterator = source.entries.iterator()
            val rows = Array(source.size) { i ->
                val entry = iterator.next()
                index[entry.key] = i
                SimpleImmutableEntry(entry.key, if (entry.key == id) next else entry.value)
            }
            check(id in index)
            return FrozenRows(index, rows)
        }

        /** Keys are unique unit and temporary source IDs, in parallel with values. */
        fun <V : Any> snapshot(
            previous: Map<String, V>?, keys: List<String>, values: List<V>, capacity: Int,
        ): FrozenRows<V> {
            if (previous is FrozenRows && previous.size == keys.size) {
                val rows = previous.rows
                var same = true
                for (i in rows.indices) if (rows[i].key != keys[i]) {
                    same = false
                    break
                }
                if (same) {
                    val updated = rows.copyOf()
                    for (i in updated.indices) {
                        if (rows[i].value !== values[i]) updated[i] = SimpleImmutableEntry(keys[i], values[i])
                    }
                    return FrozenRows(previous.index, updated)
                }
            }
            val index = HashMap<String, Int>(capacity)
            val rows = Array(keys.size) { i ->
                index[keys[i]] = i
                SimpleImmutableEntry(keys[i], values[i])
            }
            check(index.size == keys.size)
            return FrozenRows(index, rows)
        }
    }
}
