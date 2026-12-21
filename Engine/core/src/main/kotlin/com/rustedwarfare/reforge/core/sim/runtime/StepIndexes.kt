package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.Position

internal class StepMarks {
    private var stamps = IntArray(0)
    private var epoch = 0

    fun begin(size: Int) {
        if (size > stamps.size) stamps = IntArray(maxOf(size, stamps.size * 2))
        if (++epoch == 0) {
            stamps.fill(0)
            epoch = 1
        }
    }

    operator fun contains(i: Int): Boolean = i in stamps.indices && stamps[i] == epoch

    fun add(i: Int) { stamps[i] = epoch }
}

/** Only the union of owner boxes matters. No damage or event ordering depends on cell order. */
internal class OwnerBounds {
    private val active = StepMarks()
    private var boxes = DoubleArray(0)
    private var players: List<Player> = emptyList()
    private var opponents = LongArray(0)
    private var present = 0L

    private fun indexOpponents(seats: List<Player>) {
        players = seats
        if (seats.size > Long.SIZE_BITS) return
        if (opponents.size < seats.size) opponents = LongArray(seats.size)
        for (i in seats.indices) {
            val team = seats[i].teamId
            var mask = 0L
            for (j in seats.indices) {
                if (i != j && (team == null || team != seats[j].teamId)) mask = mask or (1L shl j)
            }
            opponents[i] = mask
        }
    }

    fun begin(slots: UnitSlots, seats: List<Player>): Boolean {
        if (players !== seats) indexOpponents(seats)
        present = 0L
        active.begin(seats.size)
        if (boxes.size < seats.size * 4) boxes = DoubleArray(seats.size * 4)
        for (i in 0 until slots.limit) {
            val u = slots[i] ?: continue
            if (u.alive && u.carriedBy == null && u.health != null) expand(slots.playerIndex(i), u.position)
        }
        var first = -1
        for (i in seats.indices) {
            if (i !in active) continue
            if (first < 0) first = i
            else if (seats[i].teamId == null || seats[i].teamId != seats[first].teamId) return true
        }
        return false
    }

    fun clear() { players = emptyList() }

    fun expand(owner: String, pos: Position) {
        for (i in players.indices) if (players[i].playerId == owner) return expand(i, pos)
    }

    private fun expand(i: Int, pos: Position) {
        if (i < 0) return
        val k = i * 4
        val b = boxes
        if (i !in active) {
            active.add(i)
            present = present or (1L shl i)
            b[k] = pos.x
            b[k + 1] = pos.x
            b[k + 2] = pos.y
            b[k + 3] = pos.y
        } else {
            if (pos.x < b[k]) b[k] = pos.x
            if (pos.x > b[k + 1]) b[k + 1] = pos.x
            if (pos.y < b[k + 2]) b[k + 2] = pos.y
            if (pos.y > b[k + 3]) b[k + 3] = pos.y
        }
    }

    fun hostile(actor: MutableUnit, slots: UnitSlots, radius: Double): Boolean {
        val owner = if (slots[actor.slotIndex] === actor) slots.playerIndex(actor.slotIndex) else -1
        if (owner < 0) return true
        if (players.size > Long.SIZE_BITS) {
            return hostile(actor.ownerPlayerId, players[owner].teamId, actor.position, radius, players)
        }
        var mask = opponents[owner] and present
        while (mask != 0L) {
            if (intersects(mask.countTrailingZeroBits(), actor.position, radius)) return true
            mask = mask and (mask - 1)
        }
        return false
    }

    private fun intersects(i: Int, center: Position, radius: Double): Boolean {
        val k = i * 4
        return center.x >= boxes[k] - radius && center.x <= boxes[k + 1] + radius &&
            center.y >= boxes[k + 2] - radius && center.y <= boxes[k + 3] + radius
    }

    fun hostile(owner: String, team: String?, center: Position, radius: Double, seats: List<Player>): Boolean {
        for (i in players.indices) {
            if (i !in active) continue
            val other = players[i]
            if (other.playerId == owner || team != null && team == seats[i].teamId) continue
            if (intersects(i, center, radius)) return true
        }
        return false
    }
}

/** A target can have multiple boarders. Buckets live for one step and never follow a reused cell. */
internal class BoardingBuckets {
    private var buckets = arrayOfNulls<ArrayList<MutableUnit>>(0)
    private var generations = LongArray(0)
    private var occupied = IntArray(0)
    private var used = 0

    fun clear() {
        for (i in 0 until used) buckets[occupied[i]]!!.clear()
        used = 0
    }

    fun add(target: MutableUnit, actor: MutableUnit, slots: UnitSlots) {
        val i = target.slotIndex
        if (i < 0) return
        if (i >= buckets.size) {
            val n = maxOf(i + 1, buckets.size * 2)
            buckets = buckets.copyOf(n)
            occupied = occupied.copyOf(n)
            generations = generations.copyOf(n)
        }
        val list = buckets[i] ?: ArrayList<MutableUnit>(2).also { buckets[i] = it }
        if (list.isEmpty()) {
            occupied[used++] = i
            generations[i] = slots.slotGeneration(i)
        }
        if (list.lastOrNull() !== actor) list.add(actor)
    }

    operator fun get(target: MutableUnit, slots: UnitSlots): List<MutableUnit>? {
        val i = target.slotIndex
        return if (i in buckets.indices && generations[i] == slots.slotGeneration(i)) buckets[i] else null
    }
}

/** Stable updateKey order, including ties. Only the left run needs scratch during a merge. */
internal class TargetOrder {
    private var scratch = arrayOfNulls<MutableUnit>(32)

    fun sort(units: ArrayList<MutableUnit>) {
        if (units.size < 2) return
        val half = units.size / 2
        if (half > scratch.size) scratch = arrayOfNulls(half * 2)
        sort(units, 0, units.size)
        scratch.fill(null, 0, half)
    }

    private fun sort(units: ArrayList<MutableUnit>, start: Int, end: Int) {
        if (end - start <= 12) {
            for (i in start + 1 until end) {
                val u = units[i]
                var dst = i
                while (dst > start && u.updateKey < units[dst - 1].updateKey) {
                    units[dst] = units[dst - 1]
                    dst--
                }
                if (dst != i) units[dst] = u
            }
            return
        }
        val mid = (start + end) ushr 1
        sort(units, start, mid)
        sort(units, mid, end)
        if (units[mid - 1].updateKey <= units[mid].updateKey) return
        val n = mid - start
        for (i in 0 until n) scratch[i] = units[start + i]
        var left = 0
        var right = mid
        var dst = start
        while (left < n) {
            val u = scratch[left]!!
            if (right < end && units[right].updateKey < u.updateKey) {
                units[dst++] = units[right++]
            } else {
                units[dst++] = u
                left++
            }
        }
    }
}
