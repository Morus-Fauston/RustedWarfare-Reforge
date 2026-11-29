package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScreenPlane
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Closed-form continuous rotation of a capsule hull against map edges, blocked grid tiles,
 * circles, and other capsules (ADR-018 / ENG-P020-001, zero 52-iteration binary search loops).
 */
internal object RectangularTurn {
    fun resolve(
        map: HullTerrainGrid,
        shape: MovementCollisionShape.Rectangle,
        center: Position,
        from: Double,
        requested: Double,
    ): Double {
        val change = ScreenPlane.difference(requested, from)
        if (change == 0.0) {
            return if (requested == from || UnitContact.poseFits(shape, center, requested, map)) requested else from
        }
        val halfSeg = shape.halfSegment
        val capR = shape.capRadius
        if (halfSeg <= 0.0) {
            // Degenerate circle (length == width): rotationally invariant around center!
            return if (UnitContact.poseFits(shape, center, requested, map)) requested else from
        }

        // Convert spine orientation into effective heading so spineAxis = (sin(alpha), -cos(alpha))
        val spineOffsetDeg = if (shape.length >= shape.width) 0.0 else 90.0
        val arc = Arc(Math.toRadians(from + spineOffsetDeg), Math.toRadians(change))
        val edgeX = min(center.x, map.width - center.x) - capR
        val edgeY = min(center.y, map.height - center.y) - capR
        if (edgeX < -4.0 * Math.ulp(map.width) || edgeY < -4.0 * Math.ulp(map.height)) return from

        var fraction = arc.firstMatch(1.0) { s, _ -> listOf(Crossing(halfSeg * s, 0.0, max(0.0, edgeX))) }
        fraction = arc.firstMatch(fraction) { _, c -> listOf(Crossing(0.0, halfSeg * c, max(0.0, edgeY))) }

        if (fraction > 0.0) {
            val reach = shape.boundingRadius
            val tileHalfW = map.tileWidth * 0.5
            val tileHalfH = map.tileHeight * 0.5
            map.anyBlocked(center.x - reach, center.x + reach, center.y - reach, center.y + reach) { column, row ->
                val cellCx = (column + 0.5) * map.tileWidth - center.x
                val cellCy = (row + 0.5) * map.tileHeight - center.y
                fraction = arc.firstCapsuleTileOverlap(
                    fraction, halfSeg, capR, cellCx, cellCy, tileHalfW, tileHalfH,
                    scale = maxOf(map.width, map.height, reach),
                )
                fraction == 0.0
            }
        }

        fun at(progress: Double) =
            if (progress == 1.0) requested else ScreenPlane.normalize(from + change * progress)

        val candidate = at(fraction)
        if (candidate != requested && ScreenPlane.difference(requested, candidate) == 0.0 &&
            UnitContact.poseFits(shape, center, requested, map)
        ) return requested
        if (UnitContact.poseFits(shape, center, candidate, map)) return candidate

        // Closed-form IEEE-754 trigonometric ULP backoff (at most 4 ULP steps, zero 52-step binary search)
        return closedFormUlpBackoff(from, change, fraction) { h -> UnitContact.poseFits(shape, center, h, map) }
    }

    fun againstCircle(
        shape: MovementCollisionShape.Rectangle,
        radius: Double,
        offset: Position,
        from: Double,
        requested: Double,
    ): Double {
        val change = ScreenPlane.difference(requested, from)
        if (change == 0.0) return from
        val halfSeg = shape.halfSegment
        val capR = shape.capRadius
        if (halfSeg <= 0.0) return requested

        val spineOffsetDeg = if (shape.length >= shape.width) 0.0 else 90.0
        val arc = Arc(Math.toRadians(from + spineOffsetDeg), Math.toRadians(change))
        val x = offset.x
        val y = offset.y
        // Spine axis u = (s, -c), right axis r = (c, s):
        // localFwd = offset dot u = x * s - y * c; localRight = offset dot r = x * c + y * s
        fun capsuleCircleClearance(s: Double, c: Double, effRadius: Double): Double {
            val fwd = (x * s - y * c).coerceIn(-halfSeg, halfSeg)
            val dx = x - s * fwd
            val dy = y - (-c * fwd)
            return hypot(dx, dy) - effRadius
        }
        val baseR = capR + radius
        val startingClearance = capsuleCircleClearance(sin(arc.start), cos(arc.start), baseR)
        val rounding = 4.0 * Math.ulp(maxOf(shape.boundingRadius, radius, abs(x), abs(y)))
        val dSq = x * x + y * y

        val fraction = contactLimit(1.0, (-startingClearance).coerceAtLeast(0.0)) { begin, end, penetration, overlaps ->
            val effR = (baseR - penetration - rounding).coerceAtLeast(0.0)
            if (effR <= 0.0) return@contactLimit if (overlaps) end else begin
            val boundaries = ArrayList<Crossing>(6)
            // 1. Parallel side tangents: |localRight| = |x * c + y * s| = effR
            boundaries += Crossing(y, x, effR, false)
            boundaries += Crossing(-y, -x, effR, false)
            // 2. Semicircular end-cap intersections: |localFwd| = |x * s - y * c| = (D^2 + h^2 - effR^2) / (2 * h)
            val capThreshold = (dSq + halfSeg * halfSeg - effR * effR) / (2.0 * halfSeg)
            boundaries += Crossing(x, -y, capThreshold, false)
            boundaries += Crossing(-x, y, capThreshold, false)
            arc.firstWhere(begin, end, boundaries) { s, c ->
                (capsuleCircleClearance(s, c, effR) < 0.0) == overlaps
            }
        }
        return if (fraction == 1.0) requested else ScreenPlane.normalize(from + fraction * change)
    }

    fun againstRectangle(
        shape: MovementCollisionShape.Rectangle,
        other: MovementCollisionShape.Rectangle,
        offset: Position,
        otherHeading: Double,
        from: Double,
        requested: Double,
    ): Double {
        val change = ScreenPlane.difference(requested, from)
        if (change == 0.0) return from
        val h1 = shape.halfSegment
        val r1 = shape.capRadius
        if (h1 <= 0.0) return requested
        val h2 = other.halfSegment
        val r2 = other.capRadius
        // Note: here `offset = selfCenter - otherCenter`, so `otherCenter - selfCenter = -offset`.
        if (h2 <= 0.0) {
            return againstCircle(shape, r2, Position(-offset.x, -offset.y), from, requested)
        }

        // Express in `other`'s spine frame where other's spine is fixed along Y: [(0, -h2), (0, +h2)],
        // and self's center is at (cx, cy) relative to other's center.
        val oAx = CapsuleGeometry.spineAxisX(other, otherHeading)
        val oAy = CapsuleGeometry.spineAxisY(other, otherHeading)
        val oRx = -oAy
        val oRy = oAx
        // Relative center of other wrt self: q = otherCenter - selfCenter = -offset
        val qxWorld = -offset.x
        val qyWorld = -offset.y
        // In other's local frame (X = oR, Y = -oA so localFrom matches ScreenPlane convention `u = (sin, -cos)`):
        val qx = qxWorld * oRx + qyWorld * oRy
        val qy = -(qxWorld * oAx + qyWorld * oAy)

        val selfSpineOffset = if (shape.length >= shape.width) 0.0 else 90.0
        val otherSpineOffset = if (other.length >= other.width) 0.0 else 90.0
        val localFrom = ScreenPlane.normalize((from + selfSpineOffset) - (otherHeading + otherSpineOffset))
        val arc = Arc(Math.toRadians(localFrom), Math.toRadians(change))

        val baseR = r1 + r2
        val rounding = 4.0 * Math.ulp(maxOf(shape.boundingRadius, other.boundingRadius, abs(offset.x), abs(offset.y)))

        fun clearanceAt(s: Double, c: Double, effR: Double): Double {
            // Self at (0, 0) with spine u = (s, -c) of half-length h1;
            // Other at (qx, qy) with spine (0, -1) of half-length h2:
            return CapsuleGeometry.clearancePrim(-qx, -qy, s, -c, h1, effR, 0.0, -1.0, h2, 0.0)
        }

        val startClearance = clearanceAt(sin(arc.start), cos(arc.start), baseR)
        val fraction = contactLimit(1.0, (-startClearance).coerceAtLeast(0.0)) { begin, end, penetration, overlaps ->
            val effR = (baseR - penetration - rounding).coerceAtLeast(0.0)
            if (effR <= 0.0) return@contactLimit if (overlaps) end else begin
            val boundaries = buildCapsuleVsVerticalCapsuleCrossings(h1, qx, qy, h2, effR)
            arc.firstWhere(begin, end, boundaries) { s, c ->
                (clearanceAt(s, c, effR) < 0.0) == overlaps
            }
        }
        return if (fraction == 1.0) requested else ScreenPlane.normalize(from + fraction * change)
    }

    fun pointWithinMap(
        center: Position,
        offset: Position,
        radius: Double,
        width: Double,
        height: Double,
        from: Double,
        requested: Double,
        fits: (Double) -> Boolean,
    ): Double {
        val change = ScreenPlane.difference(requested, from)
        if (change == 0.0) return requested
        val arc = Arc(Math.toRadians(from), Math.toRadians(change))
        val left = Crossing(-offset.y, -offset.x, center.x - radius, false)
        val right = Crossing(offset.y, offset.x, width - radius - center.x, false)
        val top = Crossing(-offset.x, offset.y, center.y - radius, false)
        val bottom = Crossing(offset.x, -offset.y, height - radius - center.y, false)
        val edges = listOf(left, right, top, bottom)
        val fraction = arc.firstWhere(0.0, 1.0, edges) { sine, cosine -> edges.any { it.contains(sine, cosine) } }
        fun at(progress: Double) =
            if (progress == 1.0) requested else ScreenPlane.normalize(from + progress * change)
        val heading = at(fraction)
        if (fits(heading)) return heading
        return closedFormUlpBackoff(from, change, fraction, fits)
    }

    /** Closed-form trig ULP backoff replacing legacy 52-step binary search when asin/acos rounds by 1-2 ULPs. */
    internal fun closedFormUlpBackoff(
        from: Double,
        change: Double,
        fraction: Double,
        fits: (Double) -> Boolean,
    ): Double {
        if (fraction <= 0.0) return from
        fun at(progress: Double) =
            if (progress <= 0.0) from else if (progress >= 1.0) ScreenPlane.normalize(from + change) else ScreenPlane.normalize(from + change * progress)
        val baseUlp = Math.ulp(max(1.0, abs(from) + abs(change))) / max(1e-12, abs(change))
        val steps = doubleArrayOf(4.0, 16.0, 64.0, 256.0, 1024.0, 4096.0)
        for (mult in steps) {
            val f = (fraction - mult * baseUlp).coerceAtLeast(0.0)
            val h = at(f)
            if (fits(h)) return h
        }
        return from
    }

    private fun contactLimit(
        limit: Double,
        initialOverlap: Double,
        firstMatch: (Double, Double, Double, Boolean) -> Double,
    ): Double {
        val cap = firstMatch(0.0, limit, initialOverlap, true)
        if (initialOverlap == 0.0) return cap
        val cleared = firstMatch(0.0, cap, 0.0, false)
        return if (cleared == cap) cap else firstMatch(cleared, cap, 0.0, true)
    }

    /**
     * Exact trig crossings where rotating spine `[-h1 * u, +h1 * u]` (`u = (s, -c)`) enters or leaves
     * the fixed vertical capsule `[(qx, qy - h2), (qx, qy + h2)] + Disk(effR)`.
     */
    private fun buildCapsuleVsVerticalCapsuleCrossings(
        h1: Double,
        qx: Double,
        qy: Double,
        h2: Double,
        effR: Double,
    ): List<Crossing> {
        val list = ArrayList<Crossing>(16)
        // 1. Endpoints ±h1 * (s, -c) crossing vertical side lines x = qx - effR and x = qx + effR
        for (xEdge in doubleArrayOf(qx - effR, qx + effR)) {
            list += Crossing(h1, 0.0, xEdge, false)
            list += Crossing(-h1, 0.0, xEdge, false)
        }
        // 2. Endpoints ±h1 * (s, -c) crossing horizontal cap bounds y = qy ± h2 and y = qy ± (h2 + effR)
        for (yEdge in doubleArrayOf(qy - h2, qy + h2, qy - h2 - effR, qy + h2 + effR)) {
            list += Crossing(0.0, -h1, yEdge, false)
            list += Crossing(0.0, h1, yEdge, false)
        }
        // 3. Endpoints ±h1 * (s, -c) entering the 2 end-cap disks at (qx, qy - h2) and (qx, qy + h2)
        //    plus line u = (s, -c) becoming tangent to those 2 end-cap disks: |qx * c + cyCap * s| = effR
        for (cyCap in doubleArrayOf(qy - h2, qy + h2)) {
            val rhs = (h1 * h1 + qx * qx + cyCap * cyCap - effR * effR) * 0.5
            list += Crossing(qx * h1, -cyCap * h1, rhs, false)
            list += Crossing(-qx * h1, cyCap * h1, rhs, false)
            list += Crossing(cyCap, qx, effR, false)
            list += Crossing(-cyCap, -qx, effR, false)
        }
        return list
    }

    private class Arc(val start: Double, private val change: Double) {
        private val quadrants = (-3..6).map { (it * PI / 2.0 - start) / change }.filter { it > 0.0 && it < 1.0 }.sorted()

        fun firstCapsuleTileOverlap(
            limit: Double,
            halfSeg: Double,
            capR: Double,
            cellCx: Double,
            cellCy: Double,
            tileHalfW: Double,
            tileHalfH: Double,
            scale: Double,
        ): Double {
            val left = cellCx - tileHalfW
            val right = cellCx + tileHalfW
            val top = cellCy - tileHalfH
            val bottom = cellCy + tileHalfH
            val rounding = 4.0 * Math.ulp(scale)

            fun spineDistToTile(s: Double, c: Double): Double {
                val a = Position(-halfSeg * s, halfSeg * c)
                val b = Position(halfSeg * s, -halfSeg * c)
                return kotlin.math.sqrt(PlanningSegmentClearance.segmentDistanceSquaredToRect(a, b, left, right, top, bottom))
            }

            val startDist = spineDistToTile(sin(start), cos(start))
            val initialOverlap = (capR - startDist).coerceAtLeast(0.0)
            val effR = (capR - initialOverlap - rounding).coerceAtLeast(0.0)
            if (effR <= 0.0 && initialOverlap > 0.0) return limit

            val boundaries = ArrayList<Crossing>(24)
            // 1. Spine endpoints ±halfSeg * (s, -c) entering expanded strips [left - effR, right + effR] x [top, bottom]
            //    and [left, right] x [top - effR, bottom + effR]
            for (xVal in doubleArrayOf(left - effR, left, right, right + effR)) {
                boundaries += Crossing(halfSeg, 0.0, xVal, false)
                boundaries += Crossing(-halfSeg, 0.0, xVal, false)
            }
            for (yVal in doubleArrayOf(top - effR, top, bottom, bottom + effR)) {
                boundaries += Crossing(0.0, -halfSeg, yVal, false)
                boundaries += Crossing(0.0, halfSeg, yVal, false)
            }
            // 2. Spine endpoints entering the 4 corner disks of radius effR, and spine line tangent to the 4 corner disks
            val cornersX = doubleArrayOf(left, right)
            val cornersY = doubleArrayOf(top, bottom)
            for (cx in cornersX) {
                for (cy in cornersY) {
                    val rhs = (halfSeg * halfSeg + cx * cx + cy * cy - effR * effR) * 0.5
                    boundaries += Crossing(cx * halfSeg, -cy * halfSeg, rhs, false)
                    boundaries += Crossing(-cx * halfSeg, cy * halfSeg, rhs, false)
                    boundaries += Crossing(cy, cx, effR, false)
                    boundaries += Crossing(-cy, -cx, effR, false)
                }
            }
            return firstWhere(0.0, limit, boundaries) { s, c ->
                spineDistToTile(s, c) < effR
            }
        }

        fun firstMatch(
            limit: Double,
            begin: Double = 0.0,
            overlaps: Boolean = true,
            constraints: (Double, Double) -> List<Crossing>,
        ): Double {
            val split = listOf(begin) + quadrants.filter { it > begin && it < limit } + limit
            for ((low, high) in split.zipWithNext()) {
                if (high <= low) continue
                val middle = start + change * ((low + high) / 2.0)
                val axes = constraints(if (sin(middle) >= 0.0) 1.0 else -1.0, if (cos(middle) >= 0.0) 1.0 else -1.0)
                val match = firstWhere(low, high, axes) { sine, cosine -> axes.all { it.contains(sine, cosine) } == overlaps }
                if (match < high) return match
            }
            return limit
        }

        fun firstWhere(
            begin: Double,
            end: Double,
            boundaries: List<Crossing>,
            contains: (Double, Double) -> Boolean,
        ): Double {
            val candidates = ArrayList<Double>(boundaries.size * 2 + 2)
            candidates.add(begin)
            candidates.add(end)
            for (i in 0 until boundaries.size) {
                boundaries[i].addCrossings(start, change, begin, end, candidates)
            }
            candidates.sort()
            for (i in 0 until candidates.size - 1) {
                val low = candidates[i]
                val high = candidates[i + 1]
                if (low == high) continue
                val angle = start + change * ((low + high) * 0.5)
                if (contains(sin(angle), cos(angle))) return low
            }
            return end
        }
    }

    private class Crossing(
        private val sine: Double,
        private val cosine: Double,
        threshold: Double,
        tolerateRoundoff: Boolean = true,
    ) {
        private val limit = if (tolerateRoundoff) threshold + 4.0 * Math.ulp(maxOf(abs(threshold), abs(sine), abs(cosine)))
        else threshold

        fun contains(s: Double, c: Double): Boolean = sine * s + cosine * c > limit

        fun addCrossings(start: Double, change: Double, begin: Double, end: Double, points: MutableList<Double>) {
            val radius = hypot(sine, cosine)
            if (radius == 0.0 || abs(limit) >= radius) return
            val phase = atan2(cosine, sine)
            val principal = asin(limit / radius)
            val r0 = principal - phase
            val r1 = PI - principal - phase
            for (cycle in -2..2) {
                val shift = cycle * (2.0 * PI) - start
                val t0 = (r0 + shift) / change
                if (t0 > begin && t0 < end) points.add(t0)
                val t1 = (r1 + shift) / change
                if (t1 > begin && t1 < end) points.add(t1)
            }
        }
    }
}
