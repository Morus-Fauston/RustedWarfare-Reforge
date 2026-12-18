package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.immutable

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Bucket layer for the step-authoritative spatial index. */
internal enum class SpatialLayer {
    SURFACE,
    SUBMERGED,
    AIR;

    companion object {
        fun fromContact(layer: ContactLayer): SpatialLayer = when (layer) {
            ContactLayer.SURFACE -> SURFACE
            ContactLayer.SUBMERGED -> SUBMERGED
        }
    }
}

/**
 * Frozen step-start unit pose & kinematic snapshot for strictly update-order-independent
 * local-avoidance neighbor sampling. Instances are owned per [WorldSpatialIndex] (never shared
 * across [WorldSpatialIndex.fork]) and updated in-place during [WorldSpatialIndex.beginStep]
 * for zero steady-state heap allocation.
 */
internal class FrozenSpatialUnit(
    var unitId: String,
    var updateKey: String,
    var ownerPlayerId: String,
    var layer: SpatialLayer,
    var position: Position,
    var heading: Double,
    var speed: Double,
    var flightVelocity: Position,
    var hardRadius: Double,
    var bufferRadius: Double,
    var nativeTransportPlacement: Boolean,
    var moving: Boolean,
    var anchored: Boolean = !moving,
    var displaceableInContact: Boolean = true,
    var hasMoveOrder: Boolean = moving,
    var collisionShape: MovementCollisionShape = MovementCollisionShape.Circle(hardRadius),
    var mass: Double? = null,
    var moveSpeed: Double = 1.0,
    var maxTurnSpeed: Double = 3.0,
    var slidingMode: Boolean = false,
    var hasAttachments: Boolean = false,
    var definitionRadius: Double = hardRadius,
    var height: Double = 0.0,
    var flightTargetHeight: Double = 0.0,
    var parkedClusterKey: Any? = null,
    var activeClusterKey: Any? = null,
    var velX: Double = 0.0,
    var velY: Double = 0.0,
    var velSpeed: Double = 0.0,
    var factoryExitPhasing: Boolean = false,
    var posX: Double = position.x,
    var posY: Double = position.y,
) {
    /** Compares core pose and kinematic snapshot fields (aux traits like [collisionShape], [mass], [parkedClusterKey] are refreshed in [WorldSpatialIndex.beginStep]). */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FrozenSpatialUnit) return false
        return unitId == other.unitId &&
            updateKey == other.updateKey &&
            ownerPlayerId == other.ownerPlayerId &&
            layer == other.layer &&
            position == other.position &&
            heading == other.heading &&
            speed == other.speed &&
            flightVelocity == other.flightVelocity &&
            hardRadius == other.hardRadius &&
            bufferRadius == other.bufferRadius &&
            nativeTransportPlacement == other.nativeTransportPlacement &&
            moving == other.moving &&
            anchored == other.anchored &&
            displaceableInContact == other.displaceableInContact &&
            hasMoveOrder == other.hasMoveOrder &&
            factoryExitPhasing == other.factoryExitPhasing
    }

    override fun hashCode(): Int {
        var result = unitId.hashCode()
        result = 31 * result + layer.hashCode()
        result = 31 * result + position.hashCode()
        result = 31 * result + heading.hashCode()
        result = 31 * result + speed.hashCode()
        result = 31 * result + moving.hashCode()
        result = 31 * result + anchored.hashCode()
        result = 31 * result + factoryExitPhasing.hashCode()
        return result
    }
}

/**
 * Primitive open-addressing `Long -> V` hash table with zero `java.lang.Long` boxing on lookup,
 * insert, or removal.
 */
internal class LongObjectTable<V : Any>(initialCapacity: Int = 64) {
    private var cap: Int = tableCapacity(initialCapacity)
    internal val logicalCapacity: Int get() = cap
    private var mask: Int = cap - 1
    private var shift: Int = 64 - Integer.numberOfTrailingZeros(cap)
    private var keys: LongArray = LongArray(cap) { EMPTY_KEY }
    @Suppress("UNCHECKED_CAST")
    private var values: Array<V?> = arrayOfNulls<Any?>(cap) as Array<V?>
    var size: Int = 0
        private set

    fun isEmpty(): Boolean = size == 0

    /** A pooled table must probe and iterate like a fresh fork, regardless of its backing array size. */
    fun resetForFork(expectedSize: Int) {
        check(size == 0)
        val target = tableCapacity(forkCapacity(expectedSize))
        if (target > keys.size) {
            rehash(target)
        } else {
            useCapacity(target)
        }
    }

    private fun useCapacity(capacity: Int) {
        cap = capacity
        mask = cap - 1
        shift = 64 - Integer.numberOfTrailingZeros(cap)
    }

    operator fun get(key: Long): V? {
        if (size == 0) return null
        if (key == EMPTY_KEY) return getMinKeyFallback()
        var idx = hashIndex(key)
        while (true) {
            val k = keys[idx]
            if (k == key) return values[idx]
            if (k == EMPTY_KEY) return null
            idx = (idx + 1) and mask
        }
    }

    private var minKeyVal: V? = null
    private fun getMinKeyFallback(): V? = minKeyVal

    operator fun set(key: Long, value: V) {
        if (key == EMPTY_KEY) {
            if (minKeyVal == null) size++
            minKeyVal = value
            return
        }
        if ((size + 1) * 4 >= cap * 3) rehash(cap shl 1)
        var idx = hashIndex(key)
        while (true) {
            val k = keys[idx]
            if (k == EMPTY_KEY) {
                keys[idx] = key
                values[idx] = value
                size++
                return
            }
            if (k == key) {
                values[idx] = value
                return
            }
            idx = (idx + 1) and mask
        }
    }

    inline fun getOrPut(key: Long, defaultValue: () -> V): V {
        val existing = get(key)
        if (existing != null) return existing
        val created = defaultValue()
        set(key, created)
        return created
    }

    fun remove(key: Long): V? {
        if (size == 0) return null
        if (key == EMPTY_KEY) {
            val old = minKeyVal ?: return null
            minKeyVal = null
            size--
            return old
        }
        var idx = hashIndex(key)
        while (true) {
            val k = keys[idx]
            if (k == EMPTY_KEY) return null
            if (k == key) {
                val old = values[idx]
                removeAtSlot(idx)
                size--
                return old
            }
            idx = (idx + 1) and mask
        }
    }

    private fun removeAtSlot(deleteIdx: Int) {
        var hole = deleteIdx
        var scan = (hole + 1) and mask
        while (true) {
            val k = keys[scan]
            if (k == EMPTY_KEY) {
                keys[hole] = EMPTY_KEY
                values[hole] = null
                return
            }
            val natural = hashIndex(k)
            // Move scan into hole if natural does not lie cyclically in (hole, scan]
            val shouldMove = if (hole <= scan) {
                natural <= hole || natural > scan
            } else {
                natural <= hole && natural > scan
            }
            if (shouldMove) {
                keys[hole] = k
                values[hole] = values[scan]
                hole = scan
            }
            scan = (scan + 1) and mask
        }
    }

    fun clear() {
        if (size == 0) return
        keys.fill(EMPTY_KEY, 0, cap)
        values.fill(null, 0, cap)
        minKeyVal = null
        size = 0
    }

    internal fun visitSlots(visitor: (Int, Long, V) -> Unit) {
        minKeyVal?.let { visitor(-1, EMPTY_KEY, it) }
        for (i in 0 until cap) if (keys[i] != EMPTY_KEY) visitor(i, keys[i], checkNotNull(values[i]))
    }

    internal fun installSlot(index: Int, key: Long, value: V) {
        if (index == -1) {
            require(key == EMPTY_KEY && minKeyVal == null)
            minKeyVal = value
        } else {
            require(index in 0 until cap && key != EMPTY_KEY && keys[index] == EMPTY_KEY)
            keys[index] = key
            values[index] = value
        }
        size++
    }

    inline fun forEachEntry(visitor: (key: Long, value: V) -> Unit) {
        if (size == 0) return
        minKeyVal?.let { visitor(EMPTY_KEY, it) }
        val ks = keys
        val vs = values
        for (i in 0 until cap) {
            val k = ks[i]
            if (k != EMPTY_KEY) {
                visitor(k, checkNotNull(vs[i]))
            }
        }
    }

    inline fun forEachValue(visitor: (value: V) -> Unit) {
        if (size == 0) return
        minKeyVal?.let(visitor)
        val ks = keys
        val vs = values
        for (i in 0 until cap) {
            if (ks[i] != EMPTY_KEY) {
                visitor(checkNotNull(vs[i]))
            }
        }
    }

    private fun hashIndex(key: Long): Int = ((key * -7046029254386353131L) ushr shift).toInt()

    private fun rehash(nextCapacity: Int) {
        val oldKeys = keys
        val oldVals = values
        val oldCapacity = cap
        useCapacity(tableCapacity(nextCapacity))
        keys = LongArray(cap) { EMPTY_KEY }
        @Suppress("UNCHECKED_CAST")
        values = arrayOfNulls<Any?>(cap) as Array<V?>
        val hadMin = if (minKeyVal != null) 1 else 0
        size = hadMin
        for (i in 0 until oldCapacity) {
            val k = oldKeys[i]
            if (k != EMPTY_KEY) {
                set(k, checkNotNull(oldVals[i]))
            }
        }
    }

    companion object {
        const val EMPTY_KEY: Long = Long.MIN_VALUE

        fun forkCapacity(size: Int): Int = max(16, (size * 4) / 3 + 2)

        private fun tableCapacity(requested: Int): Int {
            var c = 16
            val target = max(16, requested)
            while (c < target) c = c shl 1
            return c
        }
    }
}

/**
 * Primitive flat cell head table for the frozen step-start snapshot:
 * - Zero `Long` boxing on `headOf(key)` or `prepend(key, unitIdx)`
 * - `O(touchedSlots)` `reset()` at `beginStep()` without clearing untouched table capacity
 */
internal class FrozenCellTable(initialCapacity: Int = 32) {
    private var cap: Int = pow2(initialCapacity)
    private var mask: Int = cap - 1
    private var shift: Int = 64 - Integer.numberOfTrailingZeros(cap)
    private var keys: LongArray = LongArray(cap) { EMPTY_KEY }
    private var heads: IntArray = IntArray(cap) { -1 }
    private var tails: IntArray = IntArray(cap) { -1 }
    private var touched: IntArray = IntArray(cap)
    private var flatHeads: IntArray? = null
    private var flatActive: Boolean = false
    private var flatTouched: IntArray = IntArray(0)
    private var flatMinX: Int = 0
    private var flatMinY: Int = 0
    private var flatSpanX: Int = 0
    private var flatSpanY: Int = 0
    var touchedCount: Int = 0
        private set

    fun isEmpty(): Boolean = touchedCount == 0

    fun reset() {
        if (flatActive) {
            val fh = flatHeads
            if (fh != null) {
                for (i in 0 until touchedCount) {
                    fh[flatTouched[i]] = -1
                }
            }
            flatActive = false
            flatSpanX = 0
            flatSpanY = 0
            touchedCount = 0
            return
        }
        for (i in 0 until touchedCount) {
            val slot = touched[i]
            keys[slot] = EMPTY_KEY
            heads[slot] = -1
            tails[slot] = -1
        }
        touchedCount = 0
    }

    fun beginFlat(minX: Int, minY: Int, spanX: Int, spanY: Int, expectedBuckets: Int) {
        flatMinX = minX
        flatMinY = minY
        flatSpanX = spanX
        flatSpanY = spanY
        val needed = spanX * spanY
        val existing = flatHeads
        if (existing == null || existing.size < needed) {
            flatHeads = IntArray(needed) { -1 }
        }
        flatActive = true
        if (flatTouched.size < expectedBuckets) {
            flatTouched = IntArray(max(16, expectedBuckets))
        }
        touchedCount = 0
    }

    fun setFlatBucketHead(cx: Int, cy: Int, headIdx: Int) {
        val fh = checkNotNull(flatHeads)
        val slot = (cy - flatMinY) * flatSpanX + (cx - flatMinX)
        if (fh[slot] < 0) {
            if (touchedCount == flatTouched.size) flatTouched = flatTouched.copyOf(max(16, flatTouched.size shl 1))
            flatTouched[touchedCount++] = slot
        }
        fh[slot] = headIdx
    }

    fun headOfXY(cx: Int, cy: Int): Int {
        if (touchedCount == 0) return -1
        if (flatActive) {
            val fh = flatHeads!!
            val dx = cx - flatMinX
            val dy = cy - flatMinY
            if (dx < 0 || dx >= flatSpanX || dy < 0 || dy >= flatSpanY) return -1
            return fh[dy * flatSpanX + dx]
        }
        return headOf((cx.toLong() shl 32) or (cy.toLong() and 0xFFFFFFFFL))
    }

    fun headOf(key: Long): Int {
        if (touchedCount == 0) return -1
        if (flatActive) {
            val fh = flatHeads!!
            val cx = (key shr 32).toInt()
            val cy = key.toInt()
            val dx = cx - flatMinX
            val dy = cy - flatMinY
            if (dx < 0 || dx >= flatSpanX || dy < 0 || dy >= flatSpanY) return -1
            return fh[dy * flatSpanX + dx]
        }
        var idx = hashIndex(key)
        while (true) {
            val k = keys[idx]
            if (k == key) return heads[idx]
            if (k == EMPTY_KEY) return -1
            idx = (idx + 1) and mask
        }
    }

    /** Appends [frozenIdx] to the tail of cell [key] in `nextInCell`, preserving bucket `updateKey` order. */
    fun append(key: Long, frozenIdx: Int, nextInCell: IntArray) {
        if ((touchedCount + 1) * 4 >= cap * 3) grow(cap shl 1)
        var idx = hashIndex(key)
        while (true) {
            val k = keys[idx]
            if (k == EMPTY_KEY) {
                keys[idx] = key
                heads[idx] = frozenIdx
                tails[idx] = frozenIdx
                nextInCell[frozenIdx] = -1
                touched[touchedCount++] = idx
                return
            }
            if (k == key) {
                val prevTail = tails[idx]
                nextInCell[prevTail] = frozenIdx
                tails[idx] = frozenIdx
                nextInCell[frozenIdx] = -1
                return
            }
            idx = (idx + 1) and mask
        }
    }

    fun headAtTouched(index: Int): Int =
        if (flatActive) flatHeads!![flatTouched[index]] else heads[touched[index]]

    inline fun forEachHead(visitor: (headIdx: Int) -> Unit) {
        if (flatActive) {
            val fh = flatHeads!!
            for (i in 0 until touchedCount) {
                val h = fh[flatTouched[i]]
                if (h >= 0) visitor(h)
            }
            return
        }
        for (i in 0 until touchedCount) {
            val h = heads[touched[i]]
            if (h >= 0) visitor(h)
        }
    }

    private fun hashIndex(key: Long): Int = ((key * -7046029254386353131L) ushr shift).toInt()

    private fun grow(nextCapacity: Int) {
        val oldKeys = keys
        val oldHeads = heads
        val oldTails = tails
        val oldTouched = touched
        val oldCount = touchedCount
        cap = pow2(nextCapacity)
        mask = cap - 1
        shift = 64 - Integer.numberOfTrailingZeros(cap)
        keys = LongArray(cap) { EMPTY_KEY }
        heads = IntArray(cap) { -1 }
        tails = IntArray(cap) { -1 }
        touched = IntArray(cap)
        touchedCount = 0
        for (i in 0 until oldCount) {
            val oldSlot = oldTouched[i]
            val k = oldKeys[oldSlot]
            var idx = hashIndex(k)
            while (keys[idx] != EMPTY_KEY) idx = (idx + 1) and mask
            keys[idx] = k
            heads[idx] = oldHeads[oldSlot]
            tails[idx] = oldTails[oldSlot]
            touched[touchedCount++] = idx
        }
    }

    companion object {
        private const val EMPTY_KEY: Long = Long.MIN_VALUE
        private fun pow2(requested: Int): Int {
            var c = 32
            while (c < requested) c = c shl 1
            return c
        }
    }
}

