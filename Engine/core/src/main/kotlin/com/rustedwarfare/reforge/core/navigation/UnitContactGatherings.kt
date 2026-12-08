package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScreenPlane
import com.rustedwarfare.reforge.core.sim.MapBounds
import com.rustedwarfare.reforge.core.sim.MutableUnit

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.PI


internal data class GatheringGoal(val playerId: String, val layer: ContactLayer, val position: Position)

internal fun UnitContact.gatheringGoal(unit: MutableUnit, movePending: (String) -> Boolean): GatheringGoal? {
    if (movePending(unit.unitId)) return null
    val target = unit.motionContract?.gatheringTarget ?: return null
    val layer = layer(unit) ?: return null
    return GatheringGoal(unit.ownerPlayerId, layer, target)
}

/** Opposing pressure on an occupied shared target supports a stationary cluster.
 * Closing the contact component over successive rings lets the next step release it when that support opens. */
internal fun UnitContact.supportedGatherings(spatialIndex: WorldSpatialIndex,
                                movePending: (String) -> Boolean): Map<GatheringGoal, Set<String>> {
    val groups = linkedMapOf<GatheringGoal, MutableList<MutableUnit>>()
    spatialIndex.forEachInLayerUnordered(SpatialLayer.SURFACE) { unit ->
        val goal = gatheringGoal(unit, movePending) ?: return@forEachInLayerUnordered
        groups.getOrPut(goal) { mutableListOf() }.add(unit)
    }
    spatialIndex.forEachInLayerUnordered(SpatialLayer.SUBMERGED) { unit ->
        val goal = gatheringGoal(unit, movePending) ?: return@forEachInLayerUnordered
        groups.getOrPut(goal) { mutableListOf() }.add(unit)
    }
    val result = mutableMapOf<GatheringGoal, Set<String>>()
    for ((goal, approaching) in groups) {
        if (approaching.size < 3) continue
        val sLayer = SpatialLayer.fromContact(goal.layer)
        val bodyCache = HashMap<String, UnitContact.Body>()
        fun bodyOf(u: MutableUnit): UnitContact.Body = bodyCache.getOrPut(u.unitId) { UnitContact.Body(u.definition.movementCollision, u.heading) }
        val point = UnitContact.Body(MovementCollisionShape.Circle(0.0), 0.0)
        val nearGoal = spatialIndex.queryBounds(sLayer, goal.position.x, goal.position.x, goal.position.y, goal.position.y)
        val occupied = nearGoal.firstOrNull { unit ->
            if (unit.ownerPlayerId != goal.playerId || layer(unit) != goal.layer) return@firstOrNull false
            val body = bodyOf(unit)
            distance(unit.position, goal.position) <= body.reach &&
                body.clearance(point, subtract(unit.position, goal.position)) <= 0.0
        } ?: continue
        val connectedIds = HashSet<String>().apply { add(occupied.unitId) }
        val open = ArrayDeque<MutableUnit>()
        open.addLast(occupied)
        while (open.isNotEmpty()) {
            val from = open.removeFirst()
            val body = bodyOf(from)
            val margin = body.reach + 1.0
            val neighbors = spatialIndex.queryBounds(
                sLayer,
                from.position.x - margin, from.position.x + margin,
                from.position.y - margin, from.position.y + margin,
            )
            for (other in neighbors) {
                if (other.unitId in connectedIds || other.ownerPlayerId != goal.playerId || layer(other) != goal.layer) continue
                val outline = bodyOf(other)
                val offset = subtract(from.position, other.position)
                val reach = body.reach + outline.reach
                val roundoff = positionRoundoff(from.position, other.position)
                if (abs(offset.x) > reach + roundoff || abs(offset.y) > reach + roundoff ||
                    body.clearance(outline, offset) > roundoff) continue
                connectedIds += other.unitId
                open.addLast(other)
            }
        }
        val bearings = approaching.asSequence().filter { it.unitId in connectedIds && it.position != goal.position }
            .map { atan2(it.position.y - goal.position.y, it.position.x - goal.position.x) }.sorted().toList()
        if (bearings.size < 3) continue
        var prior = bearings.last() - 2.0 * PI
        val surrounded = bearings.all { bearing ->
            (bearing - prior <= PI).also { prior = bearing }
        }
        if (surrounded) result[goal] = connectedIds
    }
    return result
}

internal data class ChainLink(
    val unit: MutableUnit,
    val contactOffset: Double,
    val depth: Int,
    val massRatio: Double,
    val pushDrift: Position,
) {
    fun travel(share: Double): Double = (share - contactOffset).coerceAtLeast(0.0)
}
internal data class ConstrainedLink(val link: ChainLink, val start: Position, val maxTravel: Double, val body: UnitContact.Body,
                                   val terrain: MovementType, val grid: HullTerrainGrid)

internal fun UnitContact.positiveMass(unit: MutableUnit): Double? = unit.definition.mass?.takeIf { it.isFinite() && it > 0.0 }

internal fun UnitContact.shareForPressure(pressure: Double, members: List<ChainLink>): Double {
    var weightedPressure = pressure
    var relativeMass = 1.0
    var share = pressure
    var sorted = true
    for (i in 1 until members.size) {
        if (members[i].contactOffset < members[i - 1].contactOffset) {
            sorted = false
            break
        }
    }
    val ordered = if (sorted) members else members.sortedBy { it.contactOffset }
    for (i in 0 until ordered.size) {
        val member = ordered[i]
        if (member.contactOffset >= share) break
        // Each member consumes mass-weighted travel only once the previous links close its gap.
        weightedPressure += member.massRatio * member.contactOffset
        relativeMass += member.massRatio
        share = weightedPressure / relativeMass
    }
    return share
}

internal fun UnitContact.bufferPressure(unit: MutableUnit, blocker: MutableUnit, target: Position): Double {
    val first = unit.definition.movementCollision
    val second = blocker.definition.movementCollision
    val firstBuf = unit.definition.contactBufferCollision
    val secondBuf = blocker.definition.contactBufferCollision
    if (first is MovementCollisionShape.Circle && second is MovementCollisionShape.Circle &&
        firstBuf is MovementCollisionShape.Circle && secondBuf is MovementCollisionShape.Circle
    ) {
        val d = hypot(target.x - blocker.position.x, target.y - blocker.position.y)
        val bufferGap = d - (firstBuf.radius + secondBuf.radius)
        if (bufferGap >= 0.0) return 0.0
        val hardGap = d - (first.radius + second.radius)
        return -bufferGap / (hardGap.coerceAtLeast(0.0) - bufferGap)
    }
    val offset = subtract(target, blocker.position)
    val hardGap = UnitContact.Body(first, unit.heading).clearance(UnitContact.Body(second, blocker.heading), offset)
    val bufferGap = UnitContact.Body(firstBuf, unit.heading)
        .clearance(UnitContact.Body(secondBuf, blocker.heading), offset)
    if (bufferGap >= 0.0) return 0.0
    return -bufferGap / (hardGap.coerceAtLeast(0.0) - bufferGap)
}

internal fun UnitContact.clearRelative(first: UnitContact.Body, start: Position, end: Position,
                          second: UnitContact.Body, otherStart: Position, otherEnd: Position, requireClearEnd: Boolean = false,
                          allowExistingOverlap: Boolean = false): Boolean =
    clearRelativePrim(
        first, start.x, start.y, end.x, end.y,
        second, otherStart.x, otherStart.y, otherEnd.x, otherEnd.y,
        requireClearEnd = requireClearEnd,
        allowExistingOverlap = allowExistingOverlap,
    )

internal fun UnitContact.clearRelativePrim(
    first: UnitContact.Body, s1x: Double, s1y: Double, e1x: Double, e1y: Double,
    second: UnitContact.Body, s2x: Double, s2y: Double, e2x: Double, e2y: Double,
    requireClearEnd: Boolean = false,
    allowExistingOverlap: Boolean = false,
): Boolean {
    val endOx = e1x - e2x
    val endOy = e1y - e2y
    val roundoff = positionRoundoffPrim(e1x, e1y, e2x, e2y)
    val endClearance = first.clearancePrim(second, endOx, endOy)
    val ox = s1x - s2x
    val oy = s1y - s2y
    val endClear = if (requireClearEnd) {
        endClearance >= -4.0 * Math.ulp(maxOf(first.reach, second.reach))
    } else {
        // Monotonically non-worsening sub-ULP contact across IEEE-754 2^k exponent steps (e.g. y = 256.0 -> < 256.0):
        // never permits squeezing closer into a pinned blocker (`endClearance < startClearance` still fails), while
        // preventing co-moving pairs from freezing when `positionRoundoff(end, otherEnd)` halves across 2^k.
        if (!allowExistingOverlap && endClearance >= -roundoff) {
            true
        } else {
            val startClearance = first.clearancePrim(second, ox, oy)
            val minimum = if (allowExistingOverlap) minOf(0.0, startClearance) else 0.0
            endClearance >= minimum - roundoff ||
                (startClearance < -roundoff && startClearance >= -1e-11 && endClearance >= startClearance)
        }
    }
    if (!endClear) return false
    val driftX = endOx - ox
    val driftY = endOy - oy
    if (driftX == 0.0 && driftY == 0.0) return true
    val entry = first.entryPrim(second, ox, oy, driftX, driftY, 1.0)
    return (1.0 - entry) * hypot(driftX, driftY) <= roundoff
}

internal fun UnitContact.offsetAlong(point: Position, drift: Position, fraction: Double): Position =
    Position(point.x + drift.x * fraction, point.y + drift.y * fraction)



internal fun UnitContact.pointAt(start: Position, end: Position, fraction: Double): Position = when (fraction) {
    0.0 -> start
    1.0 -> end
    else -> Position(start.x + (end.x - start.x) * fraction, start.y + (end.y - start.y) * fraction)
}

internal fun UnitContact.lastLegalPointImpl(start: Position, end: Position, legal: (Position) -> Boolean): Position {
    if (start == end) return end
    return pointAt(start, end, lastLegalFraction(1.0) { legal(pointAt(start, end, it)) })
}

internal fun UnitContact.lastLegalFraction(maximum: Double, legal: (Double) -> Boolean): Double {
    if (maximum == 0.0 || legal(maximum)) return maximum
    var clear = 0.0
    var blocked = maximum
    repeat(48) {
        val fraction = (clear + blocked) * .5
        if (legal(fraction)) clear = fraction else blocked = fraction
    }
    return clear
}

internal fun UnitContact.distance(a: Position, b: Position): Double = hypot(a.x - b.x, a.y - b.y)

/** Exact bit-preserving equivalent of `distance(a, b) > limit + positionRoundoff(a, b)` avoiding `Math.hypot` outside a 1e-6 band. */
internal fun UnitContact.exceedsDistancePrim(ax: Double, ay: Double, bx: Double, by: Double, limit: Double): Boolean {
    val dx = ax - bx
    val dy = ay - by
    val dSq = dx * dx + dy * dy
    val lo = limit - 1e-6
    if (lo > 0.0 && dSq < lo * lo) return false
    val hi = limit + 1e-6
    if (hi >= 0.0 && dSq > hi * hi) return true
    return hypot(dx, dy) > limit + positionRoundoffPrim(ax, ay, bx, by)
}

internal fun UnitContact.positionRoundoff(a: Position, b: Position): Double =
    positionRoundoffPrim(a.x, a.y, b.x, b.y)

internal fun UnitContact.positionRoundoffPrim(ax: Double, ay: Double, bx: Double, by: Double): Double =
    4.0 * Math.ulp(maxOf(abs(ax), abs(ay), abs(bx), abs(by)))

