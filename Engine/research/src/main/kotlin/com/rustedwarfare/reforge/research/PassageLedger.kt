package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.sim.DiagnosticGateLine
import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.max
import kotlin.math.min
import org.hjson.JsonObject

internal fun laneRatio(a: Int, b: Int): Double? {
    val high = max(a, b)
    return if (high == 0) null else min(a, b).toDouble() / high
}

/** A segment between two published centers, not the continuous swept hull. Fraction is within that segment. */
data class PassageEvent(
    val step: Long,
    val gate: String,
    val unit: String,
    val forward: Boolean,
    val round: Int,
    val kind: String,
    val fraction: Double,
) {
    fun json(): JsonObject = JsonObject().add("gate", gate).add("unit", unit).add("forward", forward)
        .add("round", round).add("kind", kind).add("fraction", InputCodec.value(fraction))
}

data class PassageSummary(
    val gate: String,
    val forward: Boolean,
    val unique: Int,
    val trips: Int,
    val firstStep: Long?,
    val lastStep: Long?,
    val open: Int,
    val centers: Int,
    val singleStep: Int,
    val withTurn: Int,
) {
    fun json(): JsonObject = JsonObject().add("gate", gate).add("forward", forward)
        .add("unique", unique).add("trips", trips).add("firstStep", InputCodec.value(firstStep))
        .add("lastStep", InputCodec.value(lastStep)).add("open", open).add("centers", centers)
        .add("singleStep", singleStep).add("withTurn", withTurn)
}

/**
 * Count full geometric traversals separately from center crossings. Keep both directions and all
 * attempts. A side entry never inherits an upstream entry. Turning inside the band is recorded
 * separately so downstream reports can exclude those traversals without losing observations.
 */
internal class PassageLedger(gates: List<DiagnosticGateLine>) {
    private class Attempt {
        var round = 0
        var start: Long? = null
        var turned = false
        var returning = false
    }

    private class Direction(val gate: DiagnosticGateLine, val forward: Boolean) {
        val attempts = mutableMapOf<String, Attempt>()
        val completed = mutableSetOf<String>()
        var first: Long? = null
        var last: Long? = null
        var trips = 0
        var centers = 0
        var singleStep = 0
        var withTurn = 0

        fun summary() = PassageSummary(
            gate.id, forward, completed.size, trips, first, last,
            attempts.values.count { it.start != null }, centers, singleStep, withTurn,
        )
    }

    private val lanes = gates.flatMap { listOf(Direction(it, true), Direction(it, false)) }
    private val previous = mutableMapOf<String, Position>()
    private val seen = mutableSetOf<String>()
    private val events = mutableListOf<PassageEvent>()
    private var step = -1L

    init {
        require(gates.map { it.id }.distinct().size == gates.size)
        for (g in gates) {
            require(g.minOrtho <= g.maxOrtho)
            require(if (g.positiveDirection) g.entryThreshold < g.exitThreshold else g.entryThreshold > g.exitThreshold)
        }
    }

    fun begin(index: Long) {
        require(index == step + 1) { "Missing or repeated step $index after $step" }
        step = index
        events.clear()
        seen.clear()
    }

    fun position(id: String, at: Position) {
        if (lanes.isEmpty()) return
        require(seen.add(id)) { "Duplicate position for $id at $step" }
        val old = previous.put(id, at) ?: return
        if (old == at) return
        for (lane in lanes) segment(id, old, at, lane)
    }

    private fun segment(id: String, old: Position, at: Position, lane: Direction) {
        val g = lane.gate
        val sign = if (lane.forward == g.positiveDirection) 1.0 else -1.0
        val origin = if (lane.forward) g.entryThreshold else g.exitThreshold
        val width = kotlin.math.abs(g.exitThreshold - g.entryThreshold)
        val a = sign * ((if (g.axisX) old.x else old.y) - origin)
        val b = sign * ((if (g.axisX) at.x else at.y) - origin)
        if (max(a, b) < 0 || min(a, b) > width) return
        val p = if (g.axisX) old.y else old.x
        val q = if (g.axisX) at.y else at.x
        val span = g.minOrtho..g.maxOrtho
        val state = lane.attempts.getOrPut(id) { Attempt() }
        fun emit(kind: String, fraction: Double) {
            events.add(PassageEvent(step, g.id, id, lane.forward, state.round, kind, fraction))
        }
        fun crosses(line: Double): Boolean {
            if (a >= line || b < line) return false
            return p + (q - p) * ((line - a) / (b - a)) in span
        }

        if (state.start != null && a != b && state.returning != (b < a)) {
            state.returning = b < a
            state.turned = true
            emit("TURN", 0.0)
        }
        if (crosses(0.0)) {
            state.round++
            state.start = step
            state.turned = false
            state.returning = false
            emit("ENTER", -a / (b - a))
        }
        if (crosses(width / 2)) {
            lane.centers++
            emit("CENTER", (width / 2 - a) / (b - a))
        }
        if (p !in span && q != p) {
            val side = if (p < g.minOrtho) g.minOrtho else g.maxOrtho
            val t = (side - p) / (q - p)
            if (t in 0.0..1.0 && a + t * (b - a) in 0.0..width) emit("SIDE_ENTRY", t)
        }
        if (state.start == null) return
        if (crosses(width)) {
            emit("EXIT", (width - a) / (b - a))
            lane.completed.add(id)
            lane.trips++
            if (state.start == step) lane.singleStep++
            if (state.turned) lane.withTurn++
            if (lane.first == null) lane.first = step
            lane.last = step
            state.start = null
        } else if (b < 0.0 && p + (q - p) * (-a / (b - a)) in span) {
            emit("RETURN", -a / (b - a))
            state.start = null
        } else if (q !in span) {
            val side = if (q < g.minOrtho) g.minOrtho else g.maxOrtho
            emit("SIDE_EXIT", (side - p) / (q - p))
            state.start = null
        }
    }

    fun end(): List<PassageEvent> {
        val iterator = previous.keys.iterator()
        while (iterator.hasNext()) {
            val id = iterator.next()
            if (id in seen) continue
            iterator.remove()
            for (lane in lanes) {
                val state = lane.attempts[id] ?: continue
                if (state.start != null) {
                    events.add(PassageEvent(step, lane.gate.id, id, lane.forward, state.round, "LOST", 1.0))
                    state.start = null
                }
            }
        }
        return events.sortedBy { it.fraction }
    }

    fun summary() = lanes.map { it.summary() }
}
