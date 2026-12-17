package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import kotlin.math.abs
import kotlin.math.sqrt

internal enum class RouteReason { STALLED_ASSAULT, LOST_ASSAULT, SCOUT_FLANK, FLANK_ADVANCE, DIRECT_ROUTE_REOPENED }
internal data class RouteEvent(val reason: RouteReason, val sector: Int, val strength: Double)
internal data class BlockedApproach(val origin: Position, val point: Position, val target: Position)

internal fun TacticalSector.threat(movement: MovementType) = when (movement) {
    MovementType.AIR -> air
    MovementType.WATER -> maxOf(water, ground)
    else -> ground
}

/** Coarsen long routes uniformly. Reserve the whole sample before scanning, including both ends. */
internal fun TacticalSectorMap.corridor(from: Position, to: Position): List<Int> {
    val start = index(from)
    val end = index(to)
    val length = maxOf(abs(start % columns - end % columns), abs(start / columns - end / columns))
    val n = minOf(63, 2 * (length + 1))
    if (!reserveSamples(n + 1)) return emptyList()
    val cells = ArrayList<Int>(n + 1)
    for (i in 0..n) {
        val cell = index(Position(from.x + (to.x - from.x) * i / n, from.y + (to.y - from.y) * i / n))
        if (cells.lastOrNull() != cell) cells.add(cell)
    }
    return cells
}

/** A unit belongs to exactly one accepted offensive order. Death, transport and reassignment differ. */
internal class AttackWaveTracker(private val intel: AiIntelAndThreatTracker) {
    private val grid get() = intel.sectors
    internal class Member(val cost: Double, var hp: Double, var position: Position)
    internal class Wave(
        val from: Position, val target: Position, var path: List<Int>, val movement: MovementType,
        val members: MutableMap<String, Member>, var progressStep: Long,
    ) {
        var initialCost = members.values.sumOf { it.cost }
        var loss = 0.0
        var distance = sqrt(aiDistSq(from, target))
        var contact: Position? = null
        var peakDefense = 0.0
        var front = from
    }

    internal val waves = ArrayList<Wave>()
    internal val assignments = HashMap<String, Wave>()
    private val alive = HashMap<String, UnitObservation>()
    private val passengers = HashSet<String>()
    val events = ArrayList<RouteEvent>()
    val blocked = LinkedHashMap<Int, BlockedApproach>()
    var pendingRecon: BlockedApproach? = null
        internal set

    fun reset() {
        waves.clear()
        assignments.clear()
        alive.clear()
        passengers.clear()
        events.clear()
        blocked.clear()
        pendingRecon = null
    }

    fun event(reason: RouteReason, point: Position) {
        val cell = grid.index(point)
        events.add(RouteEvent(reason, cell, grid.resistance(cell)))
        if (reason == RouteReason.SCOUT_FLANK) pendingRecon = null
    }

    fun release(ids: Collection<String>) {
        for (id in ids) assignments.remove(id)?.members?.remove(id)
    }

    private fun UnitObservation.hpFraction(): Double =
        ((health ?: maxHealth ?: 1.0) / (maxHealth ?: 1.0).coerceAtLeast(1.0)).coerceIn(0.0, 1.0)

    val activeCount get() = waves.count { it.members.isNotEmpty() }

    // A full roster may redirect an existing wave, but may not split off a new one.
    fun canDispatch(units: List<UnitObservation>, limit: Int): Boolean {
        if (activeCount < limit) return true
        val ids = units.mapTo(HashSet()) { it.unitId }
        return waves.any { it.members.isNotEmpty() && ids.containsAll(it.members.keys) }
    }

    fun launch(context: AiMatchContext, units: List<UnitObservation>, target: Position) {
        if (units.isEmpty()) return
        val members = units.associateTo(LinkedHashMap()) {
            val cost = context.unitIntrospections[it.typeId]?.cost ?: 0L
            it.unitId to Member(maxOf(cost, 1L).toDouble(), it.hpFraction(), it.position)
        }
        release(members.keys)
        val from = Position(units.sumOf { it.position.x } / units.size, units.sumOf { it.position.y } / units.size)
        val movement = context.unitDefinitions.getValue(units.first().typeId).movement.type
        val wave = Wave(from, target, grid.corridor(from, target), movement, members, grid.step)
        for (id in members.keys) assignments[id] = wave
        waves.add(wave)
        observeDefense(wave)
    }

    private fun observeDefense(wave: Wave) {
        if (wave.path.isEmpty()) wave.path = grid.corridor(wave.from, wave.target)
        val point = grid.closestDefense(wave.front, wave.path, wave.movement) ?: return
        val strength = grid.at(point).threat(wave.movement)
        if (wave.contact?.let { grid.index(it) } != grid.index(point)) wave.peakDefense = 0.0
        wave.contact = point
        wave.peakDefense = maxOf(wave.peakDefense, strength)
    }

    fun update(own: List<UnitObservation>, orders: MutableMap<String, SquadOrderRecord>) {
        events.clear()
        val active = blocked.entries.iterator()
        while (active.hasNext()) {
            val (cell, approach) = active.next()
            if (grid.resistance(cell) == 0.0) {
                event(RouteReason.DIRECT_ROUTE_REOPENED, approach.point)
                if (pendingRecon == approach) pendingRecon = null
                active.remove()
            }
        }
        if (waves.isEmpty()) return
        alive.clear()
        passengers.clear()
        for (u in own) {
            alive[u.unitId] = u
            u.transport?.passengerIds?.let { passengers.addAll(it) }
        }
        val iter = waves.iterator()
        while (iter.hasNext()) {
            val wave = iter.next()
            val setback = assess(wave, orders)
            if (setback != null) {
                grid.recordSetback(setback.point)
                blocked[grid.index(setback.point)] = setback
                pendingRecon = setback
                event(if (wave.members.isEmpty()) RouteReason.LOST_ASSAULT else RouteReason.STALLED_ASSAULT, setback.point)
                for (id in wave.members.keys) orders.remove(id)
            }
            if (setback != null || wave.members.isEmpty()) {
                for (id in wave.members.keys) assignments.remove(id)
                iter.remove()
            }
        }
    }

    private fun assess(wave: Wave, orders: Map<String, SquadOrderRecord>): BlockedApproach? {
        if (wave.members.isEmpty()) return null
        var lostAll = true
        var nearest = Double.POSITIVE_INFINITY
        val iter = wave.members.entries.iterator()
        while (iter.hasNext()) {
            val (id, member) = iter.next()
            val unit = alive[id]
            if (id in passengers || orders[id]?.isDefenseOrder != false || unit == null) {
                if (id !in passengers && unit == null && orders[id]?.isDefenseOrder == false) {
                    wave.loss += member.cost * member.hp
                    wave.front = member.position
                } else {
                    lostAll = false
                }
                iter.remove()
                assignments.remove(id)
                continue
            }
            lostAll = false
            val hp = unit.hpFraction()
            wave.loss = (wave.loss + member.cost * (member.hp - hp)).coerceAtLeast(0.0)
            member.hp = hp
            member.position = unit.position
            val distance = sqrt(aiDistSq(unit.position, wave.target))
            if (distance < nearest) {
                nearest = distance
                wave.front = unit.position
            }
        }
        if (nearest + 40.0 < wave.distance) {
            wave.progressStep = grid.step
            wave.distance = nearest
        }
        observeDefense(wave)
        val front = wave.contact ?: return null
        val stalled = wave.members.isNotEmpty() && grid.step - wave.progressStep >= 150 && wave.loss >= wave.initialCost * 0.45
        if (!lostAll && !stalled) return null
        if (!grid.reserveSamples(1)) return null
        if (aiDistSq(front, wave.front) > 560.0 * 560.0) return null
        if (grid.at(front).threat(wave.movement) < wave.peakDefense * 0.65) return null
        return BlockedApproach(wave.from, front, wave.target)
    }
}
