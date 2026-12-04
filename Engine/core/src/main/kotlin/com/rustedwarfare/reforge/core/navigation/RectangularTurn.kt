package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScreenPlane
import java.util.Arrays
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Closed-form continuous rotation of a capsule hull against map edges, blocked grid tiles,
 * circles, and other capsules (ADR-018 / ENG-P020-001, zero 52-iteration binary search loops
 * and zero per-call heap allocations on hot paths).
 */
internal object RectangularTurn {
    private val ULP_BACKOFF_STEPS = doubleArrayOf(4.0, 16.0, 64.0, 256.0, 1024.0, 4096.0)

    private class Scratch {
        val quadrants = DoubleArray(10)
        val splits = DoubleArray(12)
        val crossSin = DoubleArray(40)
        val crossCos = DoubleArray(40)
        val crossLim = DoubleArray(40)
        val candidates = DoubleArray(420)
    }

    private val tlScratch = ThreadLocal.withInitial { Scratch() }

    private fun computeQuadrants(start: Double, change: Double, out: DoubleArray): Int {
        var n = 0
        for (k in -3..6) {
            val t = (k * PI / 2.0 - start) / change
            if (t > 0.0 && t < 1.0) out[n++] = t
        }
        if (n > 1) Arrays.sort(out, 0, n)
        return n
    }

    private fun crossingLimit(sine: Double, cosine: Double, threshold: Double, tolerateRoundoff: Boolean): Double =
        if (tolerateRoundoff) threshold + 4.0 * Math.ulp(maxOf(abs(threshold), abs(sine), abs(cosine)))
        else threshold

    private fun addCrossingPoints(
        sine: Double,
        cosine: Double,
        limit: Double,
        start: Double,
        change: Double,
        begin: Double,
        end: Double,
        out: DoubleArray,
        count: Int,
    ): Int {
        val radius = hypot(sine, cosine)
        if (radius == 0.0 || abs(limit) >= radius) return count
        val phase = atan2(cosine, sine)
        val principal = asin(limit / radius)
        val r0 = principal - phase
        val r1 = PI - principal - phase
        var n = count
        for (cycle in -2..2) {
            val shift = cycle * (2.0 * PI) - start
            val t0 = (r0 + shift) / change
            if (t0 > begin && t0 < end) out[n++] = t0
            val t1 = (r1 + shift) / change
            if (t1 > begin && t1 < end) out[n++] = t1
        }
        return n
    }

    private inline fun firstWhereScratch(
        start: Double,
        change: Double,
        begin: Double,
        end: Double,
        crossCount: Int,
        scratch: Scratch,
        contains: (Double, Double) -> Boolean,
    ): Double {
        val cand = scratch.candidates
        var n = 0
        cand[n++] = begin
        cand[n++] = end
        val cSin = scratch.crossSin
        val cCos = scratch.crossCos
        val cLim = scratch.crossLim
        for (i in 0 until crossCount) {
            n = addCrossingPoints(cSin[i], cCos[i], cLim[i], start, change, begin, end, cand, n)
        }
        Arrays.sort(cand, 0, n)
        for (i in 0 until n - 1) {
            val low = cand[i]
            val high = cand[i + 1]
            if (low == high) continue
            val angle = start + change * ((low + high) * 0.5)
            if (contains(sin(angle), cos(angle))) return low
        }
        return end
    }

    private fun firstEdgeLimit(
        start: Double,
        change: Double,
        quadCount: Int,
        limit: Double,
        halfSeg: Double,
        edgeLimit: Double,
        isX: Boolean,
        scratch: Scratch,
    ): Double {
        val splits = scratch.splits
        var sn = 0
        splits[sn++] = 0.0
        val quads = scratch.quadrants
        for (i in 0 until quadCount) {
            val q = quads[i]
            if (q > 0.0 && q < limit) splits[sn++] = q
        }
        splits[sn++] = limit
        val threshold = max(0.0, edgeLimit)
        for (i in 0 until sn - 1) {
            val low = splits[i]
            val high = splits[i + 1]
            if (high <= low) continue
            val middle = start + change * ((low + high) * 0.5)
            val sCoef: Double
            val cCoef: Double
            if (isX) {
                sCoef = halfSeg * (if (sin(middle) >= 0.0) 1.0 else -1.0)
                cCoef = 0.0
            } else {
                sCoef = 0.0
                cCoef = halfSeg * (if (cos(middle) >= 0.0) 1.0 else -1.0)
            }
            val lim = crossingLimit(sCoef, cCoef, threshold, tolerateRoundoff = true)
            scratch.crossSin[0] = sCoef
            scratch.crossCos[0] = cCoef
            scratch.crossLim[0] = lim
            val match = firstWhereScratch(start, change, low, high, 1, scratch) { s, c ->
                sCoef * s + cCoef * c > lim
            }
            if (match < high) return match
        }
        return limit
    }

    private fun firstCapsuleTileOverlap(
        start: Double,
        change: Double,
        limit: Double,
        halfSeg: Double,
        capR: Double,
        cellCx: Double,
        cellCy: Double,
        tileHalfW: Double,
        tileHalfH: Double,
        scale: Double,
        scratch: Scratch,
    ): Double {
        val left = cellCx - tileHalfW
        val right = cellCx + tileHalfW
        val top = cellCy - tileHalfH
        val bottom = cellCy + tileHalfH
        // Exact rotation-disk cull: if closest point of tile to origin (0,0) is >= halfSeg + capR,
        // the rotating capsule can NEVER intersect this tile at any angle.
        val nearX = 0.0.coerceIn(left, right)
        val nearY = 0.0.coerceIn(top, bottom)
        val boundR = halfSeg + capR
        if (nearX * nearX + nearY * nearY >= boundR * boundR) return limit

        val rounding = 4.0 * Math.ulp(scale)
        fun spineDistToTile(s: Double, c: Double): Double =
            sqrt(
                PlanningSegmentClearance.segmentDistanceSquaredToRectPrim(
                    -halfSeg * s, halfSeg * c, halfSeg * s, -halfSeg * c, left, right, top, bottom,
                ),
            )

        val startDist = spineDistToTile(sin(start), cos(start))
        val initialOverlap = (capR - startDist).coerceAtLeast(0.0)
        val effR = (capR - initialOverlap - rounding).coerceAtLeast(0.0)
        if (effR <= 0.0 && initialOverlap > 0.0) return limit

        val cSin = scratch.crossSin
        val cCos = scratch.crossCos
        val cLim = scratch.crossLim
        var cn = 0
        fun add(s: Double, c: Double, l: Double) {
            cSin[cn] = s; cCos[cn] = c; cLim[cn] = l; cn++
        }
        // 1. Spine endpoints ±halfSeg * (s, -c) entering expanded strips
        val x0 = left - effR; val x1 = left; val x2 = right; val x3 = right + effR
        add(halfSeg, 0.0, x0); add(-halfSeg, 0.0, x0)
        add(halfSeg, 0.0, x1); add(-halfSeg, 0.0, x1)
        add(halfSeg, 0.0, x2); add(-halfSeg, 0.0, x2)
        add(halfSeg, 0.0, x3); add(-halfSeg, 0.0, x3)

        val y0 = top - effR; val y1 = top; val y2 = bottom; val y3 = bottom + effR
        add(0.0, -halfSeg, y0); add(0.0, halfSeg, y0)
        add(0.0, -halfSeg, y1); add(0.0, halfSeg, y1)
        add(0.0, -halfSeg, y2); add(0.0, halfSeg, y2)
        add(0.0, -halfSeg, y3); add(0.0, halfSeg, y3)

        // 2. Spine endpoints entering the 4 corner disks of radius effR, and spine line tangent to them
        for (xi in 0..1) {
            val cx = if (xi == 0) left else right
            val cxH = cx * halfSeg
            for (yi in 0..1) {
                val cy = if (yi == 0) top else bottom
                val rhs = (halfSeg * halfSeg + cx * cx + cy * cy - effR * effR) * 0.5
                val cyH = cy * halfSeg
                add(cxH, -cyH, rhs)
                add(-cxH, cyH, rhs)
                add(cy, cx, effR)
                add(-cy, -cx, effR)
            }
        }
        return firstWhereScratch(start, change, 0.0, limit, cn, scratch) { s, c ->
            spineDistToTile(s, c) < effR
        }
    }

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

        val edgeX = min(center.x, map.width - center.x) - capR
        val edgeY = min(center.y, map.height - center.y) - capR
        if (edgeX < -4.0 * Math.ulp(map.width) || edgeY < -4.0 * Math.ulp(map.height)) return from

        val needsEdgeX = edgeX < halfSeg
        val needsEdgeY = edgeY < halfSeg
        val reach = shape.boundingRadius
        // Zero-allocation open-interior fast path: when neither map border nor any blocked tile lies
        // within the capsule's swept rotation disk `Disk(halfSeg + capR)`, every angle is guaranteed clear.
        if (!needsEdgeX && !needsEdgeY &&
            !map.anyBlockedPrim(center.x - reach, center.x + reach, center.y - reach, center.y + reach) { _, _ -> true }
        ) {
            return requested
        }

        val spineOffsetDeg = if (shape.length >= shape.width) 0.0 else 90.0
        val startRad = Math.toRadians(from + spineOffsetDeg)
        val changeRad = Math.toRadians(change)
        val scratch = tlScratch.get()

        var fraction = 1.0
        if (needsEdgeX || needsEdgeY) {
            val quadCount = computeQuadrants(startRad, changeRad, scratch.quadrants)
            if (needsEdgeX) {
                fraction = firstEdgeLimit(startRad, changeRad, quadCount, fraction, halfSeg, edgeX, isX = true, scratch)
            }
            if (needsEdgeY && fraction > 0.0) {
                fraction = firstEdgeLimit(startRad, changeRad, quadCount, fraction, halfSeg, edgeY, isX = false, scratch)
            }
        }

        if (fraction > 0.0) {
            val tileHalfW = map.tileWidth * 0.5
            val tileHalfH = map.tileHeight * 0.5
            val scale = maxOf(map.width, map.height, reach)
            map.anyBlockedPrim(center.x - reach, center.x + reach, center.y - reach, center.y + reach) { column, row ->
                val cellCx = (column + 0.5) * map.tileWidth - center.x
                val cellCy = (row + 0.5) * map.tileHeight - center.y
                fraction = firstCapsuleTileOverlap(
                    startRad, changeRad, fraction, halfSeg, capR, cellCx, cellCy, tileHalfW, tileHalfH, scale, scratch,
                )
                fraction == 0.0
            }
        }

        val candidate = if (fraction == 1.0) requested else ScreenPlane.normalize(from + change * fraction)
        if (candidate != requested && ScreenPlane.difference(requested, candidate) == 0.0 &&
            UnitContact.poseFits(shape, center, requested, map)
        ) return requested
        if (UnitContact.poseFits(shape, center, candidate, map)) return candidate

        // Closed-form IEEE-754 trigonometric ULP backoff (at most 6 ULP steps, zero 52-step binary search)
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

        val x = offset.x
        val y = offset.y
        val baseR = capR + radius
        val dSq = x * x + y * y
        val maxReach = halfSeg + baseR
        if (dSq >= maxReach * maxReach) return requested

        val spineOffsetDeg = if (shape.length >= shape.width) 0.0 else 90.0
        val startRad = Math.toRadians(from + spineOffsetDeg)
        val changeRad = Math.toRadians(change)
        fun capsuleCircleClearance(s: Double, c: Double, effRadius: Double): Double {
            val fwd = (x * s - y * c).coerceIn(-halfSeg, halfSeg)
            val dx = x - s * fwd
            val dy = y - (-c * fwd)
            return hypot(dx, dy) - effRadius
        }
        val startingClearance = capsuleCircleClearance(sin(startRad), cos(startRad), baseR)
        val rounding = 4.0 * Math.ulp(maxOf(shape.boundingRadius, radius, abs(x), abs(y)))
        val scratch = tlScratch.get()

        val fraction = contactLimit(1.0, (-startingClearance).coerceAtLeast(0.0)) { begin, end, penetration, overlaps ->
            val effR = (baseR - penetration - rounding).coerceAtLeast(0.0)
            if (effR <= 0.0) return@contactLimit if (overlaps) end else begin
            val cSin = scratch.crossSin
            val cCos = scratch.crossCos
            val cLim = scratch.crossLim
            // 1. Parallel side tangents: |localRight| = |x * c + y * s| = effR
            cSin[0] = y;  cCos[0] = x;  cLim[0] = effR
            cSin[1] = -y; cCos[1] = -x; cLim[1] = effR
            // 2. Semicircular end-cap intersections: |localFwd| = |x * s - y * c| = (D^2 + h^2 - effR^2) / (2 * h)
            val capThreshold = (dSq + halfSeg * halfSeg - effR * effR) / (2.0 * halfSeg)
            cSin[2] = x;  cCos[2] = -y; cLim[2] = capThreshold
            cSin[3] = -x; cCos[3] = y;  cLim[3] = capThreshold
            firstWhereScratch(startRad, changeRad, begin, end, 4, scratch) { s, c ->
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

        // Express in `other`'s spine frame where other's spine is fixed along Y: [(0, -h2), (0, +h2)]
        val oAx = CapsuleGeometry.spineAxisX(other, otherHeading)
        val oAy = CapsuleGeometry.spineAxisY(other, otherHeading)
        val oRx = -oAy
        val oRy = oAx
        val qxWorld = -offset.x
        val qyWorld = -offset.y
        val qx = qxWorld * oRx + qyWorld * oRy
        val qy = -(qxWorld * oAx + qyWorld * oAy)

        val baseR = r1 + r2
        // Exact rotation-disk cull: rotating self around (0,0) stays within Disk(h1 + r1).
        // If distance from (0,0) to other's vertical spine [(qx, qy - h2), (qx, qy + h2)] >= h1 + r1 + r2,
        // the two capsules can NEVER overlap at any angle.
        val closestSpineY = 0.0.coerceIn(qy - h2, qy + h2)
        val maxReach = h1 + baseR
        if (qx * qx + closestSpineY * closestSpineY >= maxReach * maxReach) return requested

        val selfSpineOffset = if (shape.length >= shape.width) 0.0 else 90.0
        val otherSpineOffset = if (other.length >= other.width) 0.0 else 90.0
        val localFrom = ScreenPlane.normalize((from + selfSpineOffset) - (otherHeading + otherSpineOffset))
        val startRad = Math.toRadians(localFrom)
        val changeRad = Math.toRadians(change)
        val rounding = 4.0 * Math.ulp(maxOf(shape.boundingRadius, other.boundingRadius, abs(offset.x), abs(offset.y)))
        val scratch = tlScratch.get()

        fun clearanceAt(s: Double, c: Double, effR: Double): Double =
            CapsuleGeometry.clearancePrim(-qx, -qy, s, -c, h1, effR, 0.0, -1.0, h2, 0.0)

        val startClearance = clearanceAt(sin(startRad), cos(startRad), baseR)
        val fraction = contactLimit(1.0, (-startClearance).coerceAtLeast(0.0)) { begin, end, penetration, overlaps ->
            val effR = (baseR - penetration - rounding).coerceAtLeast(0.0)
            if (effR <= 0.0) return@contactLimit if (overlaps) end else begin
            val cn = fillCapsuleVsVerticalCapsuleCrossings(h1, qx, qy, h2, effR, scratch)
            firstWhereScratch(startRad, changeRad, begin, end, cn, scratch) { s, c ->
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
        val startRad = Math.toRadians(from)
        val changeRad = Math.toRadians(change)
        val scratch = tlScratch.get()
        val cSin = scratch.crossSin
        val cCos = scratch.crossCos
        val cLim = scratch.crossLim
        cSin[0] = -offset.y; cCos[0] = -offset.x; cLim[0] = center.x - radius
        cSin[1] = offset.y;  cCos[1] = offset.x;  cLim[1] = width - radius - center.x
        cSin[2] = -offset.x; cCos[2] = offset.y;  cLim[2] = center.y - radius
        cSin[3] = offset.x;  cCos[3] = -offset.y; cLim[3] = height - radius - center.y
        val fraction = firstWhereScratch(startRad, changeRad, 0.0, 1.0, 4, scratch) { s, c ->
            (cSin[0] * s + cCos[0] * c > cLim[0]) ||
                (cSin[1] * s + cCos[1] * c > cLim[1]) ||
                (cSin[2] * s + cCos[2] * c > cLim[2]) ||
                (cSin[3] * s + cCos[3] * c > cLim[3])
        }
        val heading = if (fraction == 1.0) requested else ScreenPlane.normalize(from + fraction * change)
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
        val baseUlp = Math.ulp(max(1.0, abs(from) + abs(change))) / max(1e-12, abs(change))
        for (i in ULP_BACKOFF_STEPS.indices) {
            val f = (fraction - ULP_BACKOFF_STEPS[i] * baseUlp).coerceAtLeast(0.0)
            val h = if (f <= 0.0) from else if (f >= 1.0) ScreenPlane.normalize(from + change) else ScreenPlane.normalize(from + change * f)
            if (fits(h)) return h
        }
        return from
    }

    private inline fun contactLimit(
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
     * Fills scratch arrays with exact trig crossings where rotating spine `[-h1 * u, +h1 * u]` (`u = (s, -c)`)
     * enters or leaves the fixed vertical capsule `[(qx, qy - h2), (qx, qy + h2)] + Disk(effR)`.
     */
    private fun fillCapsuleVsVerticalCapsuleCrossings(
        h1: Double,
        qx: Double,
        qy: Double,
        h2: Double,
        effR: Double,
        scratch: Scratch,
    ): Int {
        val cSin = scratch.crossSin
        val cCos = scratch.crossCos
        val cLim = scratch.crossLim
        var cn = 0
        fun add(s: Double, c: Double, l: Double) {
            cSin[cn] = s; cCos[cn] = c; cLim[cn] = l; cn++
        }
        // 1. Endpoints ±h1 * (s, -c) crossing vertical side lines x = qx ± effR
        val xl = qx - effR; val xr = qx + effR
        add(h1, 0.0, xl); add(-h1, 0.0, xl)
        add(h1, 0.0, xr); add(-h1, 0.0, xr)
        // 2. Endpoints ±h1 * (s, -c) crossing horizontal cap bounds y = qy ± h2 and y = qy ± (h2 + effR)
        val y0 = qy - h2; val y1 = qy + h2; val y2 = qy - h2 - effR; val y3 = qy + h2 + effR
        add(0.0, -h1, y0); add(0.0, h1, y0)
        add(0.0, -h1, y1); add(0.0, h1, y1)
        add(0.0, -h1, y2); add(0.0, h1, y2)
        add(0.0, -h1, y3); add(0.0, h1, y3)
        // 3. Endpoints entering the 2 end-cap disks and spine tangent to them
        val qxH1 = qx * h1
        for (i in 0..1) {
            val cyCap = if (i == 0) qy - h2 else qy + h2
            val rhs = (h1 * h1 + qx * qx + cyCap * cyCap - effR * effR) * 0.5
            val cyH1 = cyCap * h1
            add(qxH1, -cyH1, rhs)
            add(-qxH1, cyH1, rhs)
            add(cyCap, qx, effR)
            add(-cyCap, -qx, effR)
        }
        return cn
    }
}
