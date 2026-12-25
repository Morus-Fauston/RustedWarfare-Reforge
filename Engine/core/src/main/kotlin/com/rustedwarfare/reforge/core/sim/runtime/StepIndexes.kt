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
    private var unindexedHostileActive = false
    private val unindexedHostileBox = DoubleArray(4)
    private var passiveActive = false
    private val passiveBox = DoubleArray(4)

    private fun indexOpponents(seats: List<Player>) {
        players = seats
        if (seats.size > Long.SIZE_BITS) return
        if (opponents.size < seats.size) opponents = LongArray(seats.size)
        for (i in seats.indices) {
            val ownerId = seats[i].playerId
            if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(ownerId)) {
                opponents[i] = 0L
                continue
            }
            val isHostileNeutral = com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isHostile(ownerId)
            val team = seats[i].teamId
            var mask = 0L
            for (j in seats.indices) {
                if (i == j) continue
                val otherId = seats[j].playerId
                if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(otherId)) continue
                if (isHostileNeutral) {
                    if (!com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(otherId)) {
                        mask = mask or (1L shl j)
                    }
                } else if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isHostile(otherId) ||
                    team == null || team != seats[j].teamId
                ) {
                    mask = mask or (1L shl j)
                }
            }
            opponents[i] = mask
        }
    }

    fun begin(slots: UnitSlots, seats: List<Player>): Boolean {
        if (players !== seats) indexOpponents(seats)
        present = 0L
        unindexedHostileActive = false
        passiveActive = false
        active.begin(seats.size)
        if (boxes.size < seats.size * 4) boxes = DoubleArray(seats.size * 4)
        for (i in 0 until slots.limit) {
            val u = slots[i] ?: continue
            if (u.alive && u.carriedBy == null && u.health != null) {
                if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(u.ownerPlayerId)) {
                    expandPassive(u.position)
                }
                val pi = slots.playerIndex(i)
                if (pi >= 0) {
                    expand(pi, u.position)
                } else if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isHostile(u.ownerPlayerId)) {
                    expandUnindexedHostile(u.position)
                }
            }
        }
        var firstNonPassive = -1
        for (i in seats.indices) {
            if (i !in active) continue
            if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(seats[i].playerId)) continue
            if (unindexedHostileActive && !com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(seats[i].playerId)) {
                return true
            }
            if (firstNonPassive < 0) firstNonPassive = i
            else if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isHostile(seats[i].playerId) ||
                com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isHostile(seats[firstNonPassive].playerId) ||
                seats[i].teamId == null || seats[i].teamId != seats[firstNonPassive].teamId
            ) return true
        }
        return false
    }

    fun clear() {
        players = emptyList()
        unindexedHostileActive = false
        passiveActive = false
    }

    fun expand(owner: String, pos: Position) {
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(owner)) {
            expandPassive(pos)
        }
        for (i in players.indices) if (players[i].playerId == owner) return expand(i, pos)
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isHostile(owner)) {
            expandUnindexedHostile(pos)
        }
    }

    private fun expandPassive(pos: Position) {
        if (!passiveActive) {
            passiveActive = true
            passiveBox[0] = pos.x
            passiveBox[1] = pos.x
            passiveBox[2] = pos.y
            passiveBox[3] = pos.y
        } else {
            if (pos.x < passiveBox[0]) passiveBox[0] = pos.x
            if (pos.x > passiveBox[1]) passiveBox[1] = pos.x
            if (pos.y < passiveBox[2]) passiveBox[2] = pos.y
            if (pos.y > passiveBox[3]) passiveBox[3] = pos.y
        }
    }

    private fun expandUnindexedHostile(pos: Position) {
        if (!unindexedHostileActive) {
            unindexedHostileActive = true
            unindexedHostileBox[0] = pos.x
            unindexedHostileBox[1] = pos.x
            unindexedHostileBox[2] = pos.y
            unindexedHostileBox[3] = pos.y
        } else {
            if (pos.x < unindexedHostileBox[0]) unindexedHostileBox[0] = pos.x
            if (pos.x > unindexedHostileBox[1]) unindexedHostileBox[1] = pos.x
            if (pos.y < unindexedHostileBox[2]) unindexedHostileBox[2] = pos.y
            if (pos.y > unindexedHostileBox[3]) unindexedHostileBox[3] = pos.y
        }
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
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(actor.ownerPlayerId)) return false
        val owner = if (slots[actor.slotIndex] === actor) slots.playerIndex(actor.slotIndex) else -1
        if (owner < 0) {
            return hostile(actor.ownerPlayerId, null, actor.position, radius, players)
        }
        if (players.size > Long.SIZE_BITS) {
            return hostile(actor.ownerPlayerId, players[owner].teamId, actor.position, radius, players)
        }
        var mask = opponents[owner] and present
        while (mask != 0L) {
            if (intersects(mask.countTrailingZeroBits(), actor.position, radius)) return true
            mask = mask and (mask - 1)
        }
        if (unindexedHostileActive && !com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(actor.ownerPlayerId) &&
            intersectsUnindexedHostile(actor.position, radius)
        ) {
            return true
        }
        return false
    }

    private fun intersects(i: Int, center: Position, radius: Double): Boolean {
        val k = i * 4
        return center.x >= boxes[k] - radius && center.x <= boxes[k + 1] + radius &&
            center.y >= boxes[k + 2] - radius && center.y <= boxes[k + 3] + radius
    }

    private fun intersectsUnindexedHostile(center: Position, radius: Double): Boolean =
        center.x >= unindexedHostileBox[0] - radius && center.x <= unindexedHostileBox[1] + radius &&
            center.y >= unindexedHostileBox[2] - radius && center.y <= unindexedHostileBox[3] + radius

    private fun intersectsPassive(center: Position, radius: Double): Boolean =
        center.x >= passiveBox[0] - radius && center.x <= passiveBox[1] + radius &&
            center.y >= passiveBox[2] - radius && center.y <= passiveBox[3] + radius

    fun hostile(
        owner: String,
        team: String?,
        center: Position,
        radius: Double,
        seats: List<Player>,
        includePassive: Boolean = false,
    ): Boolean {
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(owner)) return false
        val isHostileNeutral = com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isHostile(owner)
        if (includePassive && !isHostileNeutral && passiveActive && intersectsPassive(center, radius)) {
            return true
        }
        for (i in players.indices) {
            if (i !in active) continue
            val other = players[i]
            if (other.playerId == owner) continue
            if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(other.playerId)) {
                if (includePassive && !isHostileNeutral && intersects(i, center, radius)) return true
                continue
            }
            if (isHostileNeutral) {
                if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(other.playerId)) continue
            } else if (!com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isHostile(other.playerId) &&
                team != null && team == seats[i].teamId
            ) {
                continue
            }
            if (intersects(i, center, radius)) return true
        }
        if (unindexedHostileActive && !com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(owner) &&
            intersectsUnindexedHostile(center, radius)
        ) {
            return true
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
