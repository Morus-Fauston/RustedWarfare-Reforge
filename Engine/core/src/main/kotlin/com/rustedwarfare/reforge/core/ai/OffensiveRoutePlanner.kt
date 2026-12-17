package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import kotlin.math.abs
import kotlin.math.sqrt

internal data class AttackApproach(val point: Position, val onward: Position? = null)

/** Alternative approaches are temporary waypoints. Reaching one resumes normal objective selection. */
internal class OffensiveRoutePlanner(
    private val intel: AiIntelAndThreatTracker,
    private val reachability: AiReachabilityAndGeometry,
    val waves: AttackWaveTracker = AttackWaveTracker(intel),
) {
    var flanking = 0.5
    private val grid get() = intel.sectors
    val strengthMultiplier get() = if (waves.blocked.isEmpty()) 1.0 else 1.2

    private fun flanks(approach: BlockedApproach): List<Int> {
        val i = grid.index(approach.point)
        val col = i % grid.columns
        val row = i / grid.columns
        val horizontal = abs(approach.target.x - approach.origin.x) >= abs(approach.target.y - approach.origin.y)
        val cells = ArrayList<Int>(4)
        for (offset in intArrayOf(-1, 1, -2, 2)) {
            val x = if (horizontal) col else col + offset
            val y = if (horizontal) row + offset else row
            if (x !in 0 until grid.columns || y !in 0 until grid.rows) continue
            if (!grid.takeCandidate()) break
            cells.add(y * grid.columns + x)
        }
        return cells
    }

    private fun waypoint(
        context: AiMatchContext, obs: PlayerObservation, unit: UnitObservation, i: Int,
    ): Position? {
        if (!grid.takeQuery()) return null
        val p = reachability.resolveReachableCombatTarget(context, obs, unit, grid.center(i)) ?: return null
        return p.takeIf { grid.index(it) == i }
    }

    fun scout(context: AiMatchContext, obs: PlayerObservation, unit: UnitObservation): Position? {
        val approach = waves.pendingRecon ?: return null
        val movement = context.unitDefinitions.getValue(unit.typeId).movement.type
        val center = grid.index(approach.point)
        val choices = flanks(approach).filter { i ->
            val point = grid.center(i)
            obs.vision?.contains((point.x / obs.tileWidth).toInt(), (point.y / obs.tileHeight).toInt()) == false
        }.sortedWith(
            compareBy<Int> { abs(it % grid.columns - center % grid.columns) + abs(it / grid.columns - center / grid.columns) }
                .thenByDescending { grid.staleness(it) }
                .thenBy { grid.at(it).threat(movement) + 2000.0 * grid.resistance(it) },
        )
        return choices.firstNotNullOfOrNull { waypoint(context, obs, unit, it) }
    }

    private fun distance(a: Position, b: Position) = sqrt(aiDistSq(a, b))

    private fun penalty(route: List<Int>, movement: MovementType): Double {
        if (!grid.reserveSamples(route.size)) return Double.POSITIVE_INFINITY
        var cost = 0.0
        for ((offset, i) in route.withIndex()) {
            if (offset == 0 && route.size > 1) continue
            val state = grid.at(i)
            cost += 1600.0 * state.resistance + minOf(300.0, state.threat(movement) * 0.075)
        }
        return cost
    }

    fun objectivePenalty(from: Position, point: Position, movement: MovementType): Double {
        if (waves.blocked.isEmpty()) return 0.0
        if (grid.candidates >= TacticalSectorMap.MAX_CANDIDATES - 12 || !grid.takeCandidate()) return 2000.0
        return penalty(grid.corridor(from, point), movement)
    }

    fun target(
        context: AiMatchContext, obs: PlayerObservation, units: List<UnitObservation>, objective: Position,
        audit: DecisionRecorder? = null,
    ): AttackApproach {
        val original = AttackApproach(objective)
        if (waves.blocked.isEmpty() || !grid.takeCandidate()) return original
        val from = reachability.averagePosition(units) ?: return original
        val path = grid.corridor(from, objective)
        if (!grid.reserveSamples(path.size)) return original
        val approach = path.firstNotNullOfOrNull { waves.blocked[it] } ?: return original
        val leader = units.first()
        val movement = context.unitDefinitions.getValue(leader.typeId).movement.type
        var best = original
        var cost = distance(from, objective) + penalty(path, movement)
        if (!cost.isFinite()) return original
        audit?.score(objective, cost)
        // Consider the base behind the line when the nearest objective is itself the bottleneck.
        val base = if (grid.index(approach.point) == grid.index(objective)) {
            intel.unvisitedHostileSpawns(context, obs, from).firstOrNull { grid.index(it) != grid.index(objective) }
        } else null
        val next = if (base != null && grid.takeCandidate() && grid.takeQuery()) {
            reachability.resolveReachableCombatTarget(context, obs, leader, base) ?: objective
        } else objective
        if (next != objective) {
            val direct = distance(from, next) + penalty(grid.corridor(from, next), movement) - 180.0
            audit?.score(next, direct)
            if (direct < cost) {
                cost = direct
                best = AttackApproach(next)
            }
        }
        for (i in flanks(approach)) {
            val p = waypoint(context, obs, leader, i) ?: continue
            if (distance(from, p) <= 165.0) continue
            val approachCost = distance(from, p) + penalty(grid.corridor(from, p), movement)
            val onwardCost = distance(p, next) + penalty(grid.corridor(p, next).dropLast(1), movement)
            val flank = approachCost + onwardCost + (0.5 - flanking) * 420.0 - if (next != objective) 180.0 else 0.0
            audit?.score(p, flank)
            if (flank < cost) {
                cost = flank
                best = AttackApproach(p, onward = next)
            }
        }
        return best
    }
}
