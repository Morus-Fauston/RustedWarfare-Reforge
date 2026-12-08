package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.max

/**
 * Zero-hash, epoch-stamped `navSlot`-indexed state table for [UnitContact.Translations]
 * (`ADR-024 §2.1` / `ENG-P027-003`).
 *
 * Replaces all 8 per-step `HashMap<String, ...>` / `HashSet<String>` structures in
 * `UnitContact.Translations` with contiguous primitive arrays cleared in O(1) via monotonic
 * epoch-stamp bump. Units present in the active step's [WorldSpatialIndex] frozen snapshot
 * index directly by `navSlot in 0 until baseSlotCount` with zero hashing or boxing; units
 * spawned mid-step or exercised in standalone tests without `beginStep()` transparently use
 * extension slots (`>= baseSlotCount`) via a cold fallback table that remains empty in steady state.
 */
internal class ContactSlotState(initialCapacity: Int = 128) {
    private var capacity: Int = max(32, initialCapacity)
    private var stamp: Int = 1
    private var boundFrozenEpoch: Int = EPOCH_UNBOUND
    private var baseSlotCount: Int = 0
    private var nextExtraSlot: Int = 0
    private var highWaterSlot: Int = 0

    private var slotStamp: IntArray = IntArray(capacity)
    private var slotUnitId: Array<String?> = arrayOfNulls(capacity)
    private var flags: ByteArray = ByteArray(capacity)
    private var startX: DoubleArray = DoubleArray(capacity)
    private var startY: DoubleArray = DoubleArray(capacity)
    private var pushLimitVal: DoubleArray = DoubleArray(capacity)
    private var maxSpeedVal: DoubleArray = DoubleArray(capacity)
    private var pushedDispX: DoubleArray = DoubleArray(capacity)
    private var pushedDispY: DoubleArray = DoubleArray(capacity)

    /** Cold fallback ONLY for units absent from the current `beginStep()` frozen snapshot. */
    private val coldExtraSlots: HashMap<String, Int> = HashMap(8)

    fun reset(spatialIndex: WorldSpatialIndex) {
        if (stamp == Int.MAX_VALUE) {
            slotStamp.fill(0)
            stamp = 1
        } else {
            stamp++
        }
        if (spatialIndex.frozenValid) {
            boundFrozenEpoch = spatialIndex.frozenEpoch
            baseSlotCount = spatialIndex.frozenCount
        } else {
            boundFrozenEpoch = EPOCH_UNBOUND
            baseSlotCount = 0
        }
        nextExtraSlot = baseSlotCount
        if (coldExtraSlots.isNotEmpty()) coldExtraSlots.clear()
        if (baseSlotCount > capacity) ensureCapacity(baseSlotCount)
    }

    fun clearForRecycle() {
        if (highWaterSlot > 0) {
            slotUnitId.fill(null, 0, minOf(highWaterSlot, slotUnitId.size))
            highWaterSlot = 0
        }
        if (stamp == Int.MAX_VALUE) {
            slotStamp.fill(0)
            stamp = 1
        } else {
            stamp++
        }
        boundFrozenEpoch = EPOCH_UNBOUND
        baseSlotCount = 0
        nextExtraSlot = 0
        if (coldExtraSlots.isNotEmpty()) coldExtraSlots.clear()
    }

    fun slotOf(unitId: String, spatialIndex: WorldSpatialIndex, createIfMissing: Boolean): Int {
        if (boundFrozenEpoch == EPOCH_UNBOUND && spatialIndex.frozenValid && coldExtraSlots.isEmpty()) {
            boundFrozenEpoch = spatialIndex.frozenEpoch
            baseSlotCount = spatialIndex.frozenCount
            nextExtraSlot = baseSlotCount
            if (baseSlotCount > capacity) ensureCapacity(baseSlotCount)
        }
        if (boundFrozenEpoch >= 0) {
            if (spatialIndex.frozenValid && spatialIndex.frozenEpoch == boundFrozenEpoch) {
                val navSlot = spatialIndex.navSlotOf(unitId)
                if (navSlot in 0 until baseSlotCount) {
                    if (navSlot >= capacity) ensureCapacity(navSlot + 1)
                    if (createIfMissing) {
                        slotUnitId[navSlot] = unitId
                        if (navSlot + 1 > highWaterSlot) highWaterSlot = navSlot + 1
                    }
                    return navSlot
                }
            } else {
                detachBoundSlotsToCold()
            }
        }
        return resolveColdSlot(unitId, createIfMissing)
    }

    private fun detachBoundSlotsToCold() {
        val limit = minOf(baseSlotCount, capacity, highWaterSlot)
        for (s in 0 until limit) {
            if (slotStamp[s] == stamp) {
                val id = slotUnitId[s]
                if (id != null && !coldExtraSlots.containsKey(id)) {
                    coldExtraSlots[id] = s
                }
            }
        }
        boundFrozenEpoch = EPOCH_DETACHED
    }

    private fun resolveColdSlot(unitId: String, createIfMissing: Boolean): Int {
        val existing = coldExtraSlots[unitId]
        if (existing != null) return existing
        if (!createIfMissing) return -1
        val assigned = nextExtraSlot++
        if (assigned >= capacity) ensureCapacity(assigned + 1)
        slotUnitId[assigned] = unitId
        if (assigned + 1 > highWaterSlot) highWaterSlot = assigned + 1
        coldExtraSlots[unitId] = assigned
        return assigned
    }

    private fun ensureSlotFresh(slot: Int) {
        if (slotStamp[slot] != stamp) {
            slotStamp[slot] = stamp
            flags[slot] = 0
        }
    }

    private fun activeFlags(slot: Int): Int =
        if (slot >= 0 && slot < capacity && slotStamp[slot] == stamp) flags[slot].toInt() and 0xFF else 0

    fun getOrPutStartPosition(slot: Int, current: Position): Position {
        ensureSlotFresh(slot)
        val f = flags[slot].toInt() and 0xFF
        if ((f and FLAG_HAS_START) != 0) {
            val sx = startX[slot]
            val sy = startY[slot]
            return if (sx == current.x && sy == current.y) current else Position(sx, sy)
        }
        startX[slot] = current.x
        startY[slot] = current.y
        flags[slot] = (f or FLAG_HAS_START).toByte()
        return current
    }

    fun putStartPositionIfAbsent(slot: Int, pos: Position) {
        ensureSlotFresh(slot)
        val f = flags[slot].toInt() and 0xFF
        if ((f and FLAG_HAS_START) == 0) {
            startX[slot] = pos.x
            startY[slot] = pos.y
            flags[slot] = (f or FLAG_HAS_START).toByte()
        }
    }

    fun hasPushLimit(slot: Int): Boolean = (activeFlags(slot) and FLAG_HAS_PUSH_LIMIT) != 0
    fun getPushLimit(slot: Int): Double = pushLimitVal[slot]
    fun setPushLimit(slot: Int, value: Double) {
        ensureSlotFresh(slot)
        pushLimitVal[slot] = value
        flags[slot] = ((flags[slot].toInt() and 0xFF) or FLAG_HAS_PUSH_LIMIT).toByte()
    }

    fun hasMaxSpeed(slot: Int): Boolean = (activeFlags(slot) and FLAG_HAS_MAX_SPEED) != 0
    fun getMaxSpeed(slot: Int): Double = maxSpeedVal[slot]
    fun setMaxSpeed(slot: Int, value: Double) {
        ensureSlotFresh(slot)
        maxSpeedVal[slot] = value
        flags[slot] = ((flags[slot].toInt() and 0xFF) or FLAG_HAS_MAX_SPEED).toByte()
    }

    fun isSettled(slot: Int): Boolean = (activeFlags(slot) and FLAG_SETTLED) != 0
    fun markSettled(slot: Int) {
        ensureSlotFresh(slot)
        flags[slot] = ((flags[slot].toInt() and 0xFF) or FLAG_SETTLED).toByte()
    }

    fun isHardLimited(slot: Int): Boolean = (activeFlags(slot) and FLAG_HARD_LIMITED) != 0
    fun markHardLimited(slot: Int) {
        ensureSlotFresh(slot)
        flags[slot] = ((flags[slot].toInt() and 0xFF) or FLAG_HARD_LIMITED).toByte()
    }

    fun isPlanningWait(slot: Int): Boolean = (activeFlags(slot) and FLAG_PLANNING_WAIT) != 0
    fun markPlanningWait(slot: Int) {
        ensureSlotFresh(slot)
        flags[slot] = ((flags[slot].toInt() and 0xFF) or FLAG_PLANNING_WAIT).toByte()
    }

    fun hasOwnProgress(slot: Int): Boolean = (activeFlags(slot) and FLAG_OWN_PROGRESS) != 0
    fun markOwnProgress(slot: Int) {
        ensureSlotFresh(slot)
        flags[slot] = ((flags[slot].toInt() and 0xFF) or FLAG_OWN_PROGRESS).toByte()
    }

    fun hasPushedDisplacement(slot: Int): Boolean = (activeFlags(slot) and FLAG_HAS_PUSHED_DISP) != 0
    fun getPushedDisplacement(slot: Int): Position {
        if ((activeFlags(slot) and FLAG_HAS_PUSHED_DISP) == 0) return ZERO_POS
        return Position(pushedDispX[slot], pushedDispY[slot])
    }

    fun addPushedDisplacement(slot: Int, dx: Double, dy: Double) {
        ensureSlotFresh(slot)
        val f = flags[slot].toInt() and 0xFF
        if ((f and FLAG_HAS_PUSHED_DISP) == 0) {
            pushedDispX[slot] = dx
            pushedDispY[slot] = dy
            flags[slot] = (f or FLAG_HAS_PUSHED_DISP).toByte()
        } else {
            pushedDispX[slot] += dx
            pushedDispY[slot] += dy
        }
    }

    private fun ensureCapacity(required: Int) {
        if (required <= capacity) return
        var next = capacity
        while (next < required) next = next shl 1
        capacity = next
        slotStamp = slotStamp.copyOf(next)
        slotUnitId = slotUnitId.copyOf(next)
        flags = flags.copyOf(next)
        startX = startX.copyOf(next)
        startY = startY.copyOf(next)
        pushLimitVal = pushLimitVal.copyOf(next)
        maxSpeedVal = maxSpeedVal.copyOf(next)
        pushedDispX = pushedDispX.copyOf(next)
        pushedDispY = pushedDispY.copyOf(next)
    }

    companion object {
        private const val EPOCH_UNBOUND: Int = -1
        private const val EPOCH_DETACHED: Int = -2
        private const val FLAG_HAS_START: Int = 1 shl 0
        private const val FLAG_SETTLED: Int = 1 shl 1
        private const val FLAG_HARD_LIMITED: Int = 1 shl 2
        private const val FLAG_PLANNING_WAIT: Int = 1 shl 3
        private const val FLAG_OWN_PROGRESS: Int = 1 shl 4
        private const val FLAG_HAS_PUSH_LIMIT: Int = 1 shl 5
        private const val FLAG_HAS_PUSHED_DISP: Int = 1 shl 6
        private const val FLAG_HAS_MAX_SPEED: Int = 1 shl 7
        private val ZERO_POS = Position(0.0, 0.0)
    }
}
