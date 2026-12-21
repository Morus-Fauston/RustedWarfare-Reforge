package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure closed-form capsule geometry primitives (ADR-018 / ENG-P020-001).
 *
 * Unifies all non-circular slender units across LAND, WATER, HOVER, and AMPHIBIOUS media
 * as closed-form capsules: spine segment `[-halfSeg * axis, +halfSeg * axis]` inflated by
 * hemispherical end-caps of radius `capRadius` (`min(length, width) * 0.5`).
 * When `length == width`, `halfSeg == 0.0` and the capsule degenerates identically to a circle.
 *
 * Every query is O(1) closed-form with zero binary-search loops and zero heap allocations on 60Hz hot paths.
 */
internal object CapsuleGeometry {
    const val CAP_ARC_SEGMENTS: Int = 12

    /** Unit spine vector in world coordinates (`forward` when `length >= width`, `right` when `length < width`). */
    fun spineAxis(shape: MovementCollisionShape.Rectangle, headingDeg: Double): Position {
        val radians = Math.toRadians(headingDeg)
        return if (shape.length >= shape.width) Position(sin(radians), -cos(radians))
        else Position(cos(radians), sin(radians))
    }

    fun spineAxisX(shape: MovementCollisionShape.Rectangle, headingDeg: Double): Double {
        val norm = ScreenPlane.normalize(headingDeg)
        return if (shape.length >= shape.width) {
            when (norm) {
                0.0, 180.0 -> 0.0
                90.0 -> 1.0
                270.0 -> -1.0
                else -> sin(Math.toRadians(norm))
            }
        } else {
            when (norm) {
                90.0, 270.0 -> 0.0
                0.0 -> 1.0
                180.0 -> -1.0
                else -> cos(Math.toRadians(norm))
            }
        }
    }

    fun spineAxisY(shape: MovementCollisionShape.Rectangle, headingDeg: Double): Double {
        val norm = ScreenPlane.normalize(headingDeg)
        return if (shape.length >= shape.width) {
            when (norm) {
                90.0, 270.0 -> 0.0
                0.0 -> -1.0
                180.0 -> 1.0
                else -> -cos(Math.toRadians(norm))
            }
        } else {
            when (norm) {
                0.0, 180.0 -> 0.0
                90.0 -> 1.0
                270.0 -> -1.0
                else -> sin(Math.toRadians(norm))
            }
        }
    }

    /** Exact axis-aligned world half-extents `(extentX, extentY)` of a capsule at [headingDeg]. */
    fun extentX(shape: MovementCollisionShape.Rectangle, headingDeg: Double): Double =
        shape.halfSegment * abs(spineAxisX(shape, headingDeg)) + shape.capRadius

    fun extentY(shape: MovementCollisionShape.Rectangle, headingDeg: Double): Double =
        shape.halfSegment * abs(spineAxisY(shape, headingDeg)) + shape.capRadius

    /** Closed-form Euclidean distance from [point] outside [shape] at ([center], [headingDeg]); `0.0` inside or on boundary. */
    fun pointDistanceOutside(
        shape: MovementCollisionShape,
        center: Position,
        headingDeg: Double,
        point: Position,
    ): Double = when (shape) {
        is MovementCollisionShape.Circle -> max(0.0, hypot(point.x - center.x, point.y - center.y) - shape.radius)
        is MovementCollisionShape.Rectangle -> {
            val ax = spineAxisX(shape, headingDeg)
            val ay = spineAxisY(shape, headingDeg)
            val hs = shape.halfSegment
            val dx = point.x - center.x
            val dy = point.y - center.y
            val s = (dx * ax + dy * ay).coerceIn(-hs, hs)
            max(0.0, hypot(dx - ax * s, dy - ay * s) - shape.capRadius)
        }
    }

    /**
     * Exact closed-form signed clearance between two shapes (`< 0` penetrating, `== 0` tangent, `> 0` separated).
     * Continuous and strictly monotone even under deep spine-crossing overlap.
     */
    fun clearance(
        first: MovementCollisionShape,
        c1: Position,
        h1Deg: Double,
        second: MovementCollisionShape,
        c2: Position,
        h2Deg: Double,
    ): Double {
        val ax1: Double
        val ay1: Double
        val hs1: Double
        val r1: Double
        when (first) {
            is MovementCollisionShape.Circle -> {
                ax1 = 1.0; ay1 = 0.0; hs1 = 0.0; r1 = first.radius
            }
            is MovementCollisionShape.Rectangle -> {
                ax1 = spineAxisX(first, h1Deg); ay1 = spineAxisY(first, h1Deg)
                hs1 = first.halfSegment; r1 = first.capRadius
            }
        }
        val ax2: Double
        val ay2: Double
        val hs2: Double
        val r2: Double
        when (second) {
            is MovementCollisionShape.Circle -> {
                ax2 = 1.0; ay2 = 0.0; hs2 = 0.0; r2 = second.radius
            }
            is MovementCollisionShape.Rectangle -> {
                ax2 = spineAxisX(second, h2Deg); ay2 = spineAxisY(second, h2Deg)
                hs2 = second.halfSegment; r2 = second.capRadius
            }
        }
        return clearancePrim(c1.x - c2.x, c1.y - c2.y, ax1, ay1, hs1, r1, ax2, ay2, hs2, r2)
    }

    /**
     * Primitive zero-allocation signed clearance where `offset = c1 - c2`.
     */
    fun clearancePrim(
        offX: Double,
        offY: Double,
        ax1: Double,
        ay1: Double,
        hs1: Double,
        r1: Double,
        ax2: Double,
        ay2: Double,
        hs2: Double,
        r2: Double,
    ): Double {
        val rSum = r1 + r2
        if (hs1 <= 0.0 && hs2 <= 0.0) {
            return hypot(offX, offY) - rSum
        }
        if (hs2 <= 0.0) {
            // c2 - c1 = (-offX, -offY)
            val u = (-offX * ax1 - offY * ay1).coerceIn(-hs1, hs1)
            return hypot(offX + ax1 * u, offY + ay1 * u) - rSum
        }
        if (hs1 <= 0.0) {
            // c1 - c2 = (offX, offY)
            val v = (offX * ax2 + offY * ay2).coerceIn(-hs2, hs2)
            return hypot(offX - ax2 * v, offY - ay2 * v) - rSum
        }
        // Both segments have positive half-length: r = c2 - c1 = (-offX, -offY)
        val rx = -offX
        val ry = -offY
        val denom = ax1 * ay2 - ay1 * ax2
        val absDenom = abs(denom)
        if (absDenom > 1e-12) {
            val uInt = (rx * ay2 - ry * ax2) / denom
            val vInt = (rx * ay1 - ry * ax1) / denom
            if (abs(uInt) <= hs1 && abs(vInt) <= hs2) {
                val depth1 = (hs1 - abs(uInt)) * absDenom
                val depth2 = (hs2 - abs(vInt)) * absDenom
                return -min(depth1, depth2) - rSum
            }
        }
        var bestDistSq = Double.POSITIVE_INFINITY
        // Unrolled endpoint projections (zero Ref$DoubleRef allocation on 60Hz hot paths).
        run {
            val u1 = -hs1
            val px1 = offX + ax1 * u1; val py1 = offY + ay1 * u1
            val v1 = (px1 * ax2 + py1 * ay2).coerceIn(-hs2, hs2)
            val dx1 = px1 - ax2 * v1; val dy1 = py1 - ay2 * v1
            val d1 = dx1 * dx1 + dy1 * dy1
            if (d1 < bestDistSq) bestDistSq = d1

            val u2 = hs1
            val px2 = offX + ax1 * u2; val py2 = offY + ay1 * u2
            val v2 = (px2 * ax2 + py2 * ay2).coerceIn(-hs2, hs2)
            val dx2 = px2 - ax2 * v2; val dy2 = py2 - ay2 * v2
            val d2 = dx2 * dx2 + dy2 * dy2
            if (d2 < bestDistSq) bestDistSq = d2

            val v3 = -hs2
            val qx3 = ax2 * v3 - offX; val qy3 = ay2 * v3 - offY
            val u3 = (qx3 * ax1 + qy3 * ay1).coerceIn(-hs1, hs1)
            val dx3 = offX + ax1 * u3 - ax2 * v3; val dy3 = offY + ay1 * u3 - ay2 * v3
            val d3 = dx3 * dx3 + dy3 * dy3
            if (d3 < bestDistSq) bestDistSq = d3

            val v4 = hs2
            val qx4 = ax2 * v4 - offX; val qy4 = ay2 * v4 - offY
            val u4 = (qx4 * ax1 + qy4 * ay1).coerceIn(-hs1, hs1)
            val dx4 = offX + ax1 * u4 - ax2 * v4; val dy4 = offY + ay1 * u4 - ay2 * v4
            val d4 = dx4 * dx4 + dy4 * dy4
            if (d4 < bestDistSq) bestDistSq = d4
        }
        return sqrt(bestDistSq) - rSum
    }

    /**
     * Writes the closest spine point pair `(p1x, p1y)` on body 1 and `(p2x, p2y)` on body 2 into [out4]
     * (`[p1x, p1y, p2x, p2y]`) and returns the signed clearance (`< 0` overlapping).
     * When the two capsules are parallel side-by-side, selects the symmetric midpoint of their overlapping
     * longitudinal projection so the contact normal acts cleanly at the center of overlap.
     */
    fun closestSpinePairInto(
        c1x: Double,
        c1y: Double,
        ax1: Double,
        ay1: Double,
        hs1: Double,
        r1: Double,
        c2x: Double,
        c2y: Double,
        ax2: Double,
        ay2: Double,
        hs2: Double,
        r2: Double,
        out4: DoubleArray,
    ): Double {
        val rSum = r1 + r2
        if (hs1 <= 0.0 && hs2 <= 0.0) {
            out4[0] = c1x; out4[1] = c1y; out4[2] = c2x; out4[3] = c2y
            return hypot(c1x - c2x, c1y - c2y) - rSum
        }
        if (hs2 <= 0.0) {
            val rx = c2x - c1x
            val ry = c2y - c1y
            val u = (rx * ax1 + ry * ay1).coerceIn(-hs1, hs1)
            val p1x = c1x + ax1 * u
            val p1y = c1y + ay1 * u
            out4[0] = p1x; out4[1] = p1y; out4[2] = c2x; out4[3] = c2y
            return hypot(p1x - c2x, p1y - c2y) - rSum
        }
        if (hs1 <= 0.0) {
            val offX = c1x - c2x
            val offY = c1y - c2y
            val v = (offX * ax2 + offY * ay2).coerceIn(-hs2, hs2)
            val p2x = c2x + ax2 * v
            val p2y = c2y + ay2 * v
            out4[0] = c1x; out4[1] = c1y; out4[2] = p2x; out4[3] = p2y
            return hypot(c1x - p2x, c1y - p2y) - rSum
        }

        val rx = c2x - c1x
        val ry = c2y - c1y
        val denom = ax1 * ay2 - ay1 * ax2
        val absDenom = abs(denom)
        if (absDenom > 1e-12) {
            val uInt = (rx * ay2 - ry * ax2) / denom
            val vInt = (rx * ay1 - ry * ax1) / denom
            if (abs(uInt) <= hs1 && abs(vInt) <= hs2) {
                val ix = c1x + ax1 * uInt
                val iy = c1y + ay1 * uInt
                out4[0] = ix; out4[1] = iy; out4[2] = ix; out4[3] = iy
                val depth1 = (hs1 - abs(uInt)) * absDenom
                val depth2 = (hs2 - abs(vInt)) * absDenom
                return -min(depth1, depth2) - rSum
            }
        }

        var bestDistSq = Double.POSITIVE_INFINITY
        var bestU = 0.0
        var bestV = 0.0

        // Symmetric overlap midpoint first (wins exact ties for parallel side-by-side capsules)
        val dots = ax1 * ax2 + ay1 * ay2
        val o = rx * ax1 + ry * ay1
        val lo = max(-hs1, o - hs2 * abs(dots))
        val hi = min(hs1, o + hs2 * abs(dots))
        if (lo <= hi) {
            val uMid = (lo + hi) * 0.5
            val p1x = c1x + ax1 * uMid
            val p1y = c1y + ay1 * uMid
            val vMid = ((p1x - c2x) * ax2 + (p1y - c2y) * ay2).coerceIn(-hs2, hs2)
            val dx = p1x - (c2x + ax2 * vMid)
            val dy = p1y - (c2y + ay2 * vMid)
            bestDistSq = dx * dx + dy * dy
            bestU = uMid
            bestV = vMid
        }

        // Unrolled endpoint checks (fixes checkV ay1 typo and avoids Ref$DoubleRef allocation on 60Hz hot paths).
        run {
            val u1 = -hs1
            val p1x1 = c1x + ax1 * u1; val p1y1 = c1y + ay1 * u1
            val v1 = ((p1x1 - c2x) * ax2 + (p1y1 - c2y) * ay2).coerceIn(-hs2, hs2)
            val dx1 = p1x1 - (c2x + ax2 * v1); val dy1 = p1y1 - (c2y + ay2 * v1)
            val d1 = dx1 * dx1 + dy1 * dy1
            if (d1 + 1e-18 < bestDistSq) { bestDistSq = d1; bestU = u1; bestV = v1 }

            val u2 = hs1
            val p1x2 = c1x + ax1 * u2; val p1y2 = c1y + ay1 * u2
            val v2 = ((p1x2 - c2x) * ax2 + (p1y2 - c2y) * ay2).coerceIn(-hs2, hs2)
            val dx2 = p1x2 - (c2x + ax2 * v2); val dy2 = p1y2 - (c2y + ay2 * v2)
            val d2 = dx2 * dx2 + dy2 * dy2
            if (d2 + 1e-18 < bestDistSq) { bestDistSq = d2; bestU = u2; bestV = v2 }

            val v3 = -hs2
            val p2x3 = c2x + ax2 * v3; val p2y3 = c2y + ay2 * v3
            val u3 = ((p2x3 - c1x) * ax1 + (p2y3 - c1y) * ay1).coerceIn(-hs1, hs1)
            val dx3 = (c1x + ax1 * u3) - p2x3; val dy3 = (c1y + ay1 * u3) - p2y3
            val d3 = dx3 * dx3 + dy3 * dy3
            if (d3 + 1e-18 < bestDistSq) { bestDistSq = d3; bestU = u3; bestV = v3 }

            val v4 = hs2
            val p2x4 = c2x + ax2 * v4; val p2y4 = c2y + ay2 * v4
            val u4 = ((p2x4 - c1x) * ax1 + (p2y4 - c1y) * ay1).coerceIn(-hs1, hs1)
            val dx4 = (c1x + ax1 * u4) - p2x4; val dy4 = (c1y + ay1 * u4) - p2y4
            val d4 = dx4 * dx4 + dy4 * dy4
            if (d4 + 1e-18 < bestDistSq) { bestDistSq = d4; bestU = u4; bestV = v4 }
        }

        out4[0] = c1x + ax1 * bestU
        out4[1] = c1y + ay1 * bestU
        out4[2] = c2x + ax2 * bestV
        out4[3] = c2y + ay2 * bestV
        return sqrt(bestDistSq) - rSum
    }

    /**
     * Unit contact normal pointing from [first] toward [second] at their closest spine points
     * (generalizing `(c2 - c1) / |c2 - c1|` from circles to capsules).
     */
    fun contactNormalFirstToSecond(
        first: MovementCollisionShape,
        c1: Position,
        h1Deg: Double,
        second: MovementCollisionShape,
        c2: Position,
        h2Deg: Double,
    ): Position = withContactNormal(first, c1, h1Deg, second, c2, h2Deg) { x, y -> Position(x, y) }

    inline fun <T> withContactNormal(
        first: MovementCollisionShape, c1: Position, h1Deg: Double,
        second: MovementCollisionShape, c2: Position, h2Deg: Double,
        consume: (Double, Double) -> T,
    ): T {
        val ax1: Double; val ay1: Double; val hs1: Double; val r1: Double
        when (first) {
            is MovementCollisionShape.Circle -> { ax1 = 1.0; ay1 = 0.0; hs1 = 0.0; r1 = first.radius }
            is MovementCollisionShape.Rectangle -> {
                ax1 = spineAxisX(first, h1Deg); ay1 = spineAxisY(first, h1Deg)
                hs1 = first.halfSegment; r1 = first.capRadius
            }
        }
        val ax2: Double; val ay2: Double; val hs2: Double; val r2: Double
        when (second) {
            is MovementCollisionShape.Circle -> { ax2 = 1.0; ay2 = 0.0; hs2 = 0.0; r2 = second.radius }
            is MovementCollisionShape.Rectangle -> {
                ax2 = spineAxisX(second, h2Deg); ay2 = spineAxisY(second, h2Deg)
                hs2 = second.halfSegment; r2 = second.capRadius
            }
        }
        val buf = tlOut4.get()
        closestSpinePairInto(c1.x, c1.y, ax1, ay1, hs1, r1, c2.x, c2.y, ax2, ay2, hs2, r2, buf)
        val dx = buf[2] - buf[0]
        val dy = buf[3] - buf[1]
        val len = hypot(dx, dy)
        if (len > 1e-9) return consume(dx / len, dy / len)
        val cDx = c2.x - c1.x
        val cDy = c2.y - c1.y
        val cLen = hypot(cDx, cDy)
        return if (cLen > 1e-9) consume(cDx / cLen, cDy / cLen) else consume(ax1, ay1)
    }

    private val tlOut4: ThreadLocal<DoubleArray> = ThreadLocal.withInitial { DoubleArray(4) }

    /**
     * Closed-form linear sweep entry fraction `t in [0.0, limit]` where moving shape 1 (`offset = c1 - c2`,
     * translating by `drift`) first enters open overlap with stationary shape 2 (`radius = r1 + r2 - rounding`).
     *
     * By convexity of Euclidean distance to the Minkowski parallelogram `P = [-hs1 a1, hs1 a1] + [-hs2 a2, hs2 a2]`,
     * any non-approaching start (`(p1_0 - p2_0) dot drift >= 0`) is guaranteed monotonically non-worsening for all `t >= 0`.
     */
    fun sweepEntryPrim(
        offX: Double,
        offY: Double,
        driftX: Double,
        driftY: Double,
        ax1: Double,
        ay1: Double,
        hs1: Double,
        r1: Double,
        ax2: Double,
        ay2: Double,
        hs2: Double,
        r2: Double,
        rounding: Double,
        limit: Double,
    ): Double {
        val driftLen = hypot(driftX, driftY)
        if (driftLen == 0.0 || limit <= 0.0) return limit
        val rSum = (r1 + r2).coerceAtLeast(0.0)
        val startReach = (rSum - rounding).coerceAtLeast(0.0)
        val reach = rSum
        if (hs1 <= 0.0 && hs2 <= 0.0) {
            return sweepDiskPrim(offX, offY, driftX, driftY, startReach, limit)
        }

        val buf = tlOut4.get()
        closestSpinePairInto(offX, offY, ax1, ay1, hs1, r1, 0.0, 0.0, ax2, ay2, hs2, r2, buf)
        val sepX = buf[0] - buf[2]
        val sepY = buf[1] - buf[3]
        val spineDist = hypot(sepX, sepY)

        if (spineDist > 1e-12) {
            // Convexity of dist(p0 + t * drift, P): if g'(0) >= 0, distance never decreases for any t >= 0.
            if (sepX * driftX + sepY * driftY >= 0.0) return limit
            if (spineDist < startReach) {
                // Deeply overlapped nearly-parallel capsules (or capsule vs circle) whose spines overlap
                // longitudinally produce a tiny purely lateral `sep` sliver, so a sub-degree steering angle
                // makes `sep · drift < 0` even while the front hull is pulling cleanly away along the center
                // line (`off · drift > 0`). Only bypass for true sub-pixel lateral spine slivers so
                // genuine separation/push contacts (like NativeSeaDepartureTest) keep exact convex normals.
                val centerDot = offX * driftX + offY * driftY
                if (centerDot > 1e-9 && spineDist < 0.05) {
                    val denom = ax1 * ay2 - ay1 * ax2
                    if (hs1 <= 0.0 || hs2 <= 0.0 || abs(denom) <= 0.05) {
                        val offLen = hypot(offX, offY)
                        if (offLen > 1e-9 && centerDot >= driftLen * offLen * 0.85) {
                            return limit
                        }
                    }
                }
                return 0.0
            }
        } else {
            // Spines intersect or coincide at t = 0 (already deeply inside P)
            if (hs1 <= 0.0 && hs2 <= 0.0) return limit
            val denom = ax1 * ay2 - ay1 * ax2
            if (hs1 <= 0.0 || hs2 <= 0.0 || abs(denom) <= 1e-12) {
                val ax = if (hs1 > 0.0) ax1 else ax2
                val ay = if (hs1 > 0.0) ay1 else ay2
                val lat = abs(driftX * (-ay) + driftY * ax)
                val alongStart = offX * ax + offY * ay
                val alongDrift = driftX * ax + driftY * ay
                return if (lat > 0.0 || alongStart * alongDrift >= 0.0) limit else 0.0
            }
            // Near-parallel overlapping spines (e.g. two departing capsules with a tiny heading delta like 0.04°):
            // the Minkowski parallelogram collapses into a razor-thin sliver whose side normal points sideways,
            // which would falsely reject clean longitudinal separation (`off · drift > 0`). Allow escape when
            // moving strictly away from the other capsule's center along their nearly-shared axis.
            if (abs(denom) <= 0.25 && offX * driftX + offY * driftY > 1e-9) {
                return limit
            }
            // Parallelogram interior: allow escape only along outward normal of nearest edge
            val b1x = hs1 * ax1; val b1y = hs1 * ay1
            val s2 = if (denom > 0.0) 1.0 else -1.0
            val b2x = s2 * hs2 * ax2; val b2y = s2 * hs2 * ay2
            // Edge normals (pointing outward when cross(b1, b2) > 0):
            val n1x = ay1; val n1y = -ax1 // perpendicular to a1
            val n2x = -s2 * ay2; val n2y = s2 * ax2 // perpendicular to b2
            val h1Proj = abs((b1x + b2x) * n1x + (b1y + b2y) * n1y)
            val h2Proj = abs((b1x + b2x) * n2x + (b1y + b2y) * n2y)
            val p1 = offX * n1x + offY * n1y
            val p2 = offX * n2x + offY * n2y
            val d1 = h1Proj - abs(p1)
            val d2 = h2Proj - abs(p2)
            val outDot = if (d1 <= d2) {
                (if (p1 >= 0.0) 1.0 else -1.0) * (driftX * n1x + driftY * n1y)
            } else {
                (if (p2 >= 0.0) 1.0 else -1.0) * (driftX * n2x + driftY * n2y)
            }
            return if (outDot >= 0.0) limit else 0.0
        }

        // Separated at t = 0 and approaching (`sep dot drift < 0`):
        val denom = ax1 * ay2 - ay1 * ax2
        if (hs1 <= 0.0 || hs2 <= 0.0 || abs(denom) <= 1e-12) {
            val ax = if (hs1 > 0.0) ax1 else ax2
            val ay = if (hs1 > 0.0) ay1 else ay2
            val rx = -ay
            val ry = ax
            val totalH = hs1 + hs2
            return roundedBoxEntry(offX * ax + offY * ay, offX * rx + offY * ry,
                driftX * ax + driftY * ay, driftX * rx + driftY * ry, reach, totalH, 0.0, limit)
        }

        // General non-parallel capsule-vs-capsule: rounded parallelogram P + Disk(reach)
        val b1x = hs1 * ax1; val b1y = hs1 * ay1
        val s2 = if (denom > 0.0) 1.0 else -1.0
        val b2x = s2 * hs2 * ax2; val b2y = s2 * hs2 * ay2
        // Vertices in CCW order (cross(b1, b2) > 0 => outward normal of edge V_k -> V_{k+1} is (ey, -ex))
        val v0x = -b1x - b2x; val v0y = -b1y - b2y
        val v1x = b1x - b2x;  val v1y = b1y - b2y
        val v2x = b1x + b2x;  val v2y = b1y + b2y
        val v3x = -b1x + b2x; val v3y = -b1y + b2y

        val vx = driftX / driftLen
        val vy = driftY / driftLen
        var best = limit
        if (reach > 0.0) {
            best = sweepDiskPrimUnit(offX - v0x, offY - v0y, vx, vy, driftLen, reach, best)
            best = sweepDiskPrimUnit(offX - v1x, offY - v1y, vx, vy, driftLen, reach, best)
            best = sweepDiskPrimUnit(offX - v2x, offY - v2y, vx, vy, driftLen, reach, best)
            best = sweepDiskPrimUnit(offX - v3x, offY - v3y, vx, vy, driftLen, reach, best)
        }

        best = sweepOuterEdgePrim(offX, offY, driftX, driftY, v0x, v0y, v1x, v1y, reach, best)
        best = sweepOuterEdgePrim(offX, offY, driftX, driftY, v1x, v1y, v2x, v2y, reach, best)
        best = sweepOuterEdgePrim(offX, offY, driftX, driftY, v2x, v2y, v3x, v3y, reach, best)
        best = sweepOuterEdgePrim(offX, offY, driftX, driftY, v3x, v3y, v0x, v0y, reach, best)
        return best
    }

    /** Exact overlap test between [shape] at ([center], [headingDeg]) and closed axis-aligned rect `[left, right] x [top, bottom]`. */
    fun overlapsAxisAlignedRect(
        shape: MovementCollisionShape,
        center: Position,
        headingDeg: Double,
        left: Double,
        right: Double,
        top: Double,
        bottom: Double,
        toleranceScale: Double = 0.0,
    ): Boolean = when (shape) {
        is MovementCollisionShape.Circle -> {
            val r = shape.radius
            val scale = maxOf(r, toleranceScale, hypot((right - left) * 0.5, (bottom - top) * 0.5))
            val effR = r - 4.0 * Math.ulp(scale)
            if (effR <= 0.0) {
                center.x in left..right && center.y in top..bottom
            } else {
                val cx = center.x.coerceIn(left, right)
                val cy = center.y.coerceIn(top, bottom)
                val dx = center.x - cx
                val dy = center.y - cy
                dx * dx + dy * dy < effR * effR
            }
        }
        is MovementCollisionShape.Rectangle -> {
            val ax = spineAxisX(shape, headingDeg)
            val ay = spineAxisY(shape, headingDeg)
            overlapsCapsuleAxisAlignedRectPrim(
                ax, ay, shape.halfSegment, shape.capRadius, shape.boundingRadius,
                center.x, center.y, left, right, top, bottom, toleranceScale,
            )
        }
    }

    /** Zero-allocation primitive capsule-vs-AABB overlap test using precomputed unit spine `(ax, ay)`. */
    fun overlapsCapsuleAxisAlignedRectPrim(
        ax: Double,
        ay: Double,
        hs: Double,
        capR: Double,
        boundR: Double,
        cx: Double,
        cy: Double,
        left: Double,
        right: Double,
        top: Double,
        bottom: Double,
        toleranceScale: Double = 0.0,
    ): Boolean {
        val scale = maxOf(
            maxOf(boundR, toleranceScale),
            maxOf(abs(cx), abs(cy)),
            maxOf(maxOf(abs(left), abs(right)), maxOf(abs(top), abs(bottom))),
        )
        val effR = capR - 4.0 * Math.ulp(scale)
        val distSq = PlanningSegmentClearance.segmentDistanceSquaredToRectPrim(
            cx - ax * hs, cy - ay * hs,
            cx + ax * hs, cy + ay * hs,
            left, right, top, bottom,
        )
        return if (effR <= 0.0) distSq <= 0.0 else distSq < effR * effR
    }

    /** Returns true iff moving [shape] from [start] to [next] at constant [headingDeg] separates from an already-overlapped AABB. */
    fun separatesFromAxisAlignedRect(
        shape: MovementCollisionShape,
        start: Position,
        headingDeg: Double,
        next: Position,
        left: Double,
        right: Double,
        top: Double,
        bottom: Double,
    ): Boolean {
        val dx = next.x - start.x
        val dy = next.y - start.y
        if (dx == 0.0 && dy == 0.0) return false
        return when (shape) {
            is MovementCollisionShape.Circle ->
                CircularTerrain.separatesFrom(start, dx, dy, shape.radius, left, right, top, bottom)
            is MovementCollisionShape.Rectangle -> {
                val ax = spineAxisX(shape, headingDeg)
                val ay = spineAxisY(shape, headingDeg)
                val hs = shape.halfSegment
                val capR = shape.capRadius
                val cellCx = (left + right) * 0.5
                val cellCy = (top + bottom) * 0.5
                val hx = (right - left) * 0.5
                val hy = (bottom - top) * 0.5
                sweepCapsuleAgainstBoxPrim(
                    start.x - cellCx, start.y - cellCy, dx, dy,
                    ax, ay, hs, capR, hx, hy, 4.0 * Math.ulp(maxOf(shape.boundingRadius, hx, hy)), 1.0,
                ) == 1.0
            }
        }
    }

    /**
     * Closed-form linear sweep of a capsule `(ax, ay, hs, capR)` from `offset = start - boxCenter` by `(driftX, driftY)`
     * against an axis-aligned box `[-hx, hx] x [-hy, hy]` (`t in [0.0, limit]`).
     *
     * The Minkowski sum `[-hx, hx] x [-hy, hy] + [-hs * a, hs * a]` is a 6-vertex convex zonotope (hexagon),
     * so its `Disk(reach)` offset consists of 6 outer tangent edges and 6 corner disks — 100% closed-form O(1).
     */
    fun sweepCapsuleAgainstBoxPrim(
        offX: Double,
        offY: Double,
        driftX: Double,
        driftY: Double,
        ax: Double,
        ay: Double,
        hs: Double,
        capR: Double,
        hx: Double,
        hy: Double,
        rounding: Double,
        limit: Double,
    ): Double {
        if (driftX == 0.0 && driftY == 0.0 || limit <= 0.0) return limit
        val startReach = (capR - rounding).coerceAtLeast(0.0)
        if (hs <= 0.0) {
            return roundedBoxEntry(offX, offY, driftX, driftY, startReach, hx, hy, limit)
        }
        val reach = capR.coerceAtLeast(0.0)
        val sx = abs(ax) * hs
        val sy = abs(ay) * hs
        val v0x: Double; val v0y: Double
        val v1x: Double; val v1y: Double
        val v2x: Double; val v2y: Double
        val v3x: Double; val v3y: Double
        val v4x: Double; val v4y: Double
        val v5x: Double; val v5y: Double
        if (ax * ay >= 0.0) {
            v0x = -hx - sx; v0y = -hy - sy
            v1x = hx - sx;  v1y = -hy - sy
            v2x = hx + sx;  v2y = -hy + sy
            v3x = hx + sx;  v3y = hy + sy
            v4x = -hx + sx; v4y = hy + sy
            v5x = -hx - sx; v5y = hy - sy
        } else {
            v0x = -hx + sx; v0y = -hy - sy
            v1x = hx + sx;  v1y = -hy - sy
            v2x = hx + sx;  v2y = hy - sy
            v3x = hx - sx;  v3y = hy + sy
            v4x = -hx - sx; v4y = hy + sy
            v5x = -hx - sx; v5y = -hy + sy
        }

        // Check initial distance & separation derivative at t = 0 against the convex hexagon Z
        val buf2 = tlClosest2.get()
        val distSq0 = closestPointOnHexagonPrim(offX, offY, v0x, v0y, v1x, v1y, v2x, v2y, v3x, v3y, v4x, v4y, v5x, v5y, buf2)
        val sepX = offX - buf2[0]
        val sepY = offY - buf2[1]
        val dist0 = sqrt(distSq0)
        if (dist0 > 1e-12) {
            if (sepX * driftX + sepY * driftY >= 0.0) return limit
            if (dist0 < startReach) return 0.0
        } else {
            // Inside hexagon Z: check nearest edge outward normal
            val outDot = hexagonInteriorEscapeDot(offX, offY, driftX, driftY, v0x, v0y, v1x, v1y, v2x, v2y, v3x, v3y, v4x, v4y, v5x, v5y)
            return if (outDot >= 0.0) limit else 0.0
        }

        val driftLen = hypot(driftX, driftY)
        if (driftLen == 0.0) return limit
        val vx = driftX / driftLen
        val vy = driftY / driftLen
        var best = limit
        if (reach > 0.0) {
            best = sweepDiskPrimUnit(offX - v0x, offY - v0y, vx, vy, driftLen, reach, best)
            best = sweepDiskPrimUnit(offX - v1x, offY - v1y, vx, vy, driftLen, reach, best)
            best = sweepDiskPrimUnit(offX - v2x, offY - v2y, vx, vy, driftLen, reach, best)
            best = sweepDiskPrimUnit(offX - v3x, offY - v3y, vx, vy, driftLen, reach, best)
            best = sweepDiskPrimUnit(offX - v4x, offY - v4y, vx, vy, driftLen, reach, best)
            best = sweepDiskPrimUnit(offX - v5x, offY - v5y, vx, vy, driftLen, reach, best)
        }

        // 4 axis-aligned box edges are exact (0 hypot); 2 tilted spine edges keep exact sweepOuterEdgePrim
        if (ax * ay >= 0.0) {
            best = sweepOuterEdgeUnitPrim(offX, offY, driftX, driftY, v0x, v0y, 1.0, 0.0, v1x - v0x, reach, best)
            best = sweepOuterEdgePrim(offX, offY, driftX, driftY, v1x, v1y, v2x, v2y, reach, best)
            best = sweepOuterEdgeUnitPrim(offX, offY, driftX, driftY, v2x, v2y, 0.0, 1.0, v3y - v2y, reach, best)
            best = sweepOuterEdgeUnitPrim(offX, offY, driftX, driftY, v3x, v3y, -1.0, 0.0, v3x - v4x, reach, best)
            best = sweepOuterEdgePrim(offX, offY, driftX, driftY, v4x, v4y, v5x, v5y, reach, best)
            best = sweepOuterEdgeUnitPrim(offX, offY, driftX, driftY, v5x, v5y, 0.0, -1.0, v5y - v0y, reach, best)
        } else {
            best = sweepOuterEdgeUnitPrim(offX, offY, driftX, driftY, v0x, v0y, 1.0, 0.0, v1x - v0x, reach, best)
            best = sweepOuterEdgeUnitPrim(offX, offY, driftX, driftY, v1x, v1y, 0.0, 1.0, v2y - v1y, reach, best)
            best = sweepOuterEdgePrim(offX, offY, driftX, driftY, v2x, v2y, v3x, v3y, reach, best)
            best = sweepOuterEdgeUnitPrim(offX, offY, driftX, driftY, v3x, v3y, -1.0, 0.0, v3x - v4x, reach, best)
            best = sweepOuterEdgeUnitPrim(offX, offY, driftX, driftY, v4x, v4y, 0.0, -1.0, v4y - v5y, reach, best)
            best = sweepOuterEdgePrim(offX, offY, driftX, driftY, v5x, v5y, v0x, v0y, reach, best)
        }
        return best
    }

    private val tlClosest2: ThreadLocal<DoubleArray> = ThreadLocal.withInitial { DoubleArray(2) }

    private fun closestPointOnHexagonPrim(
        px: Double, py: Double,
        v0x: Double, v0y: Double,
        v1x: Double, v1y: Double,
        v2x: Double, v2y: Double,
        v3x: Double, v3y: Double,
        v4x: Double, v4y: Double,
        v5x: Double, v5y: Double,
        out2: DoubleArray,
    ): Double {
        var insideAll = true
        var bestD2 = Double.POSITIVE_INFINITY
        var bx = px
        var by = py
        fun checkEdge(ax: Double, ay: Double, ex: Double, ey: Double) {
            val dx = ex - ax
            val dy = ey - ay
            val lenSq = dx * dx + dy * dy
            if (lenSq <= 1e-18) return
            // Outward normal is (dy, -dx); outside if (p - a) dot (dy, -dx) > 0
            if ((px - ax) * dy - (py - ay) * dx > 0.0) insideAll = false
            val t = (((px - ax) * dx + (py - ay) * dy) / lenSq).coerceIn(0.0, 1.0)
            val cx = ax + dx * t
            val cy = ay + dy * t
            val d2 = (px - cx) * (px - cx) + (py - cy) * (py - cy)
            if (d2 < bestD2) {
                bestD2 = d2
                bx = cx
                by = cy
            }
        }
        checkEdge(v0x, v0y, v1x, v1y)
        checkEdge(v1x, v1y, v2x, v2y)
        checkEdge(v2x, v2y, v3x, v3y)
        checkEdge(v3x, v3y, v4x, v4y)
        checkEdge(v4x, v4y, v5x, v5y)
        checkEdge(v5x, v5y, v0x, v0y)
        if (insideAll) {
            out2[0] = px
            out2[1] = py
            return 0.0
        }
        out2[0] = bx
        out2[1] = by
        return bestD2
    }

    private fun hexagonInteriorEscapeDot(
        px: Double, py: Double, driftX: Double, driftY: Double,
        v0x: Double, v0y: Double,
        v1x: Double, v1y: Double,
        v2x: Double, v2y: Double,
        v3x: Double, v3y: Double,
        v4x: Double, v4y: Double,
        v5x: Double, v5y: Double,
    ): Double {
        var minDepth = Double.POSITIVE_INFINITY
        var bestNx = 0.0
        var bestNy = 0.0
        fun edgeDepth(ax: Double, ay: Double, bx: Double, by: Double) {
            val dx = bx - ax
            val dy = by - ay
            val len = hypot(dx, dy)
            if (len <= 1e-12) return
            val nx = dy / len
            val ny = -dx / len
            val depth = -((px - ax) * nx + (py - ay) * ny)
            if (depth < minDepth) {
                minDepth = depth
                bestNx = nx
                bestNy = ny
            }
        }
        edgeDepth(v0x, v0y, v1x, v1y)
        edgeDepth(v1x, v1y, v2x, v2y)
        edgeDepth(v2x, v2y, v3x, v3y)
        edgeDepth(v3x, v3y, v4x, v4y)
        edgeDepth(v4x, v4y, v5x, v5y)
        edgeDepth(v5x, v5y, v0x, v0y)
        return driftX * bestNx + driftY * bestNy
    }

    /** Sweeps ray `start + t * drift` (`t in [0, best]`) against open disk of [radius] at origin. */
    fun sweepDiskPrim(
        sx: Double,
        sy: Double,
        dx: Double,
        dy: Double,
        radius: Double,
        best: Double,
    ): Double {
        if (radius <= 0.0) return best
        val length = hypot(dx, dy)
        if (length == 0.0) return best
        return sweepDiskPrimUnit(sx, sy, dx / length, dy / length, length, radius, best)
    }

    private fun sweepDiskPrimUnit(
        sx: Double,
        sy: Double,
        vx: Double,
        vy: Double,
        length: Double,
        radius: Double,
        best: Double,
    ): Double {
        if (sx * sx + sy * sy < radius * radius && (sx * vx + sy * vy) >= 0.0) return best
        val toX = -sx
        val toY = -sy
        val perpendicular = abs(toX * vy - toY * vx)
        if (perpendicular >= radius) return best
        val parallel = toX * vx + toY * vy
        val spread = sqrt((radius - perpendicular) * (radius + perpendicular))
        if (parallel + spread <= 0.0) return best
        return min(best, (parallel - spread).coerceAtLeast(0.0) / length)
    }

    private fun sweepOuterEdgeUnitPrim(
        sx: Double,
        sy: Double,
        dx: Double,
        dy: Double,
        ax: Double,
        ay: Double,
        ux: Double,
        uy: Double,
        edgeLen: Double,
        reach: Double,
        best: Double,
    ): Double {
        if (edgeLen <= 1e-12) return best
        val nx = uy
        val ny = -ux
        val vn = dx * nx + dy * ny
        if (vn >= 0.0) return best
        val distOut = (sx - ax) * nx + (sy - ay) * ny - reach
        if (distOut <= 0.0) {
            if (distOut >= -reach) {
                val sAlong = (sx - ax) * ux + (sy - ay) * uy
                if (sAlong > 0.0 && sAlong < edgeLen) return 0.0
            }
            return best
        }
        val t = -distOut / vn
        if (t < 0.0 || t >= best) return best
        val hitX = sx + dx * t - ax
        val hitY = sy + dy * t - ay
        val along = hitX * ux + hitY * uy
        return if (along > 0.0 && along < edgeLen) t else best
    }

    /**
     * Sweeps ray `start + t * drift` inward across the outer tangent segment `[A + R * n, B + R * n]`
     * where `n = (ey, -ex)` is the unit outward normal of directed edge `A -> B`.
     */
    private fun sweepOuterEdgePrim(
        sx: Double,
        sy: Double,
        dx: Double,
        dy: Double,
        ax: Double,
        ay: Double,
        bx: Double,
        by: Double,
        reach: Double,
        best: Double,
    ): Double {
        val ex = bx - ax
        val ey = by - ay
        val edgeLen = hypot(ex, ey)
        if (edgeLen <= 1e-12) return best
        return sweepOuterEdgeUnitPrim(sx, sy, dx, dy, ax, ay, ex / edgeLen, ey / edgeLen, edgeLen, reach, best)
    }

    /**
     * Generates smooth closed-loop world vertices for a capsule (`2 * (CAP_ARC_SEGMENTS + 1) = 26` vertices)
     * with exact cardinal tangents at bow, stern, port, and starboard for F3+B and offline contact sheets.
     */
    fun buildCapsuleOutlineVertices(
        center: Position,
        headingDeg: Double,
        shape: MovementCollisionShape.Rectangle,
        arcSegments: Int = CAP_ARC_SEGMENTS,
    ): List<Position> {
        val ax = spineAxisX(shape, headingDeg)
        val ay = spineAxisY(shape, headingDeg)
        val rx = -ay
        val ry = ax
        val hs = shape.halfSegment
        val r = shape.capRadius
        val n = max(4, if (arcSegments % 2 == 0) arcSegments else arcSegments + 1)
        val out = ArrayList<Position>(2 * (n + 1))
        val bowCx = center.x + ax * hs
        val bowCy = center.y + ay * hs
        // Front semicircle: from -right (-90 deg) through +axis (0 deg) to +right (+90 deg)
        for (i in 0..n) {
            val theta = -0.5 * PI + PI * (i.toDouble() / n.toDouble())
            val ca = cos(theta)
            val sa = sin(theta)
            out.add(
                Position(
                    bowCx + (ax * ca + rx * sa) * r,
                    bowCy + (ay * ca + ry * sa) * r,
                )
            )
        }
        val sternCx = center.x - ax * hs
        val sternCy = center.y - ay * hs
        // Rear semicircle: from +right (+90 deg) through -axis (180 deg) to -right (+270 deg)
        for (i in 0..n) {
            val theta = 0.5 * PI + PI * (i.toDouble() / n.toDouble())
            val ca = cos(theta)
            val sa = sin(theta)
            out.add(
                Position(
                    sternCx + (ax * ca + rx * sa) * r,
                    sternCy + (ay * ca + ry * sa) * r,
                )
            )
        }
        return out
    }
}
