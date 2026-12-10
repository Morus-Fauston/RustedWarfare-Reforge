package com.rustedwarfare.reforge.core.navigation

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Branchless unified degenerate-capsule geometry kernel (`ADR-024 §2.1` / `ENG-P027-003`).
 *
 * Encodes every circle as a degenerate capsule with `halfSpine = 0.0`, `spineAx = 1.0`,
 * `spineAy = 0.0`, and `capRadius = radius`. Circle-circle, circle-capsule, capsule-circle,
 * and capsule-capsule pairs all execute the exact same closed-form clamped segment-segment
 * kernel with zero shape-type polymorphism and zero `if (hs == 0)` dispatch branches.
 */
object UnifiedCapsuleKernel {
    private const val PARALLEL_DET_EPS = 1e-12

    /**
     * Exact closed-form signed clearance between two capsules where `off = c1 - c2`:
     * - `> 0.0`: separated surface gap
     * - `== 0.0`: tangent
     * - `< 0.0`: penetrating (strictly monotone even when spines cross in their interiors)
     *
     * Circles pass `(ax = 1.0, ay = 0.0, hs = 0.0, r = radius)`.
     */
    fun signedClearance(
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
        // Minimize ||off + u * a1 - v * a2||^2 over u in [-hs1, hs1], v in [-hs2, hs2]
        // with |a1| = |a2| = 1. Uses exact 2D Cramer's rule to avoid det^2 cancellation near parallel.
        val b = ax1 * ax2 + ay1 * ay2
        val c = ax1 * offX + ay1 * offY
        val f = ax2 * offX + ay2 * offY
        val det = ax1 * ay2 - ay1 * ax2
        val absDet = abs(det)

        // Safe reciprocal (0.0 when parallel): avoids any `if (hs1 == 0)` / `if (hs2 == 0)` branch.
        val nonParallel = absDet > PARALLEL_DET_EPS
        val invDet = if (nonParallel) 1.0 / det else 0.0
        val uRaw = (offY * ax2 - offX * ay2) * invDet
        val vRaw = (offY * ax1 - offX * ay1) * invDet

        // Exact KKT projection onto [-hs1, hs1] x [-hs2, hs2] (also handles parallel det == 0 via u=0 seed).
        val u0 = uRaw.coerceIn(-hs1, hs1)
        val v = (b * u0 + f).coerceIn(-hs2, hs2)
        val u = (b * v - c).coerceIn(-hs1, hs1)

        val dx = offX + ax1 * u - ax2 * v
        val dy = offY + ay1 * u - ay2 * v
        val segDist = sqrt(dx * dx + dy * dy)

        // Deep spine-crossing penetration depth: strictly positive iff both segments are non-degenerate,
        // non-parallel, and their unconstrained intersection `(uRaw, vRaw)` lies strictly inside both spines;
        // identically `0.0` for any circle (`hs == 0`), parallel pair (`absDet == 0`), or non-crossing pair.
        val crossMargin = min(hs1 - abs(uRaw), hs2 - abs(vRaw))
        val deepCrossing = max(0.0, crossMargin) * absDet * (if (nonParallel) 1.0 else 0.0)
        return segDist - deepCrossing - (r1 + r2)
    }

    /**
     * Branchless closest spine-point pair `(p1x, p1y, p2x, p2y)` written into [out4] plus exact
     * signed clearance (`< 0` overlapping). When two non-degenerate parallel segments overlap
     * longitudinally, shifts the closest pair to the symmetric midpoint of their overlap interval
     * so contact normals act cleanly at the center of overlap.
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
        require(out4.size >= 4) { "out4 must have length >= 4" }
        val offX = c1x - c2x
        val offY = c1y - c2y
        val b = ax1 * ax2 + ay1 * ay2
        val c = ax1 * offX + ay1 * offY
        val f = ax2 * offX + ay2 * offY
        val det = ax1 * ay2 - ay1 * ax2
        val absDet = abs(det)
        val nonParallel = absDet > PARALLEL_DET_EPS

        val u: Double
        val v: Double
        val deepCrossing: Double
        if (nonParallel) {
            val invDet = 1.0 / det
            val uRaw = (offY * ax2 - offX * ay2) * invDet
            val vRaw = (offY * ax1 - offX * ay1) * invDet
            val u0 = uRaw.coerceIn(-hs1, hs1)
            v = (b * u0 + f).coerceIn(-hs2, hs2)
            u = (b * v - c).coerceIn(-hs1, hs1)
            val crossMargin = min(hs1 - abs(uRaw), hs2 - abs(vRaw))
            deepCrossing = max(0.0, crossMargin) * absDet
        } else {
            // Parallel or degenerate-circle case: project segment 2 interval onto axis 1.
            // Note: for circles (`hs1 == 0` or `hs2 == 0`), the midpoint interval collapses cleanly
            // to the exact circle center (`0.0`) and clamped projection onto the other spine.
            val proj2Center = -c
            val lo = max(-hs1, proj2Center - hs2)
            val hi = min(hs1, proj2Center + hs2)
            u = if (lo <= hi) {
                0.5 * (lo + hi)
            } else {
                proj2Center.coerceIn(-hs1, hs1)
            }
            v = (b * u + f).coerceIn(-hs2, hs2)
            deepCrossing = 0.0
        }

        val p1x = c1x + ax1 * u
        val p1y = c1y + ay1 * u
        val p2x = c2x + ax2 * v
        val p2y = c2y + ay2 * v
        out4[0] = p1x
        out4[1] = p1y
        out4[2] = p2x
        out4[3] = p2y
        val dx = p1x - p2x
        val dy = p1y - p2y
        return sqrt(dx * dx + dy * dy) - deepCrossing - (r1 + r2)
    }

    /** Branchless half-width projected onto lateral unit axis `(rightX, rightY)` (`hs = 0` yields `capR`). */
    fun transverseHalfWidth(
        ax: Double,
        ay: Double,
        hs: Double,
        capR: Double,
        rightX: Double,
        rightY: Double,
    ): Double = abs(ax * rightX + ay * rightY) * hs + capR
}
