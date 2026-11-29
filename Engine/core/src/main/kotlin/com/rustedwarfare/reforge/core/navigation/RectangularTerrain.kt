package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.abs
import kotlin.math.floor

/**
 * Sweeps a centered closed-form capsule at constant heading against the map edge and solid grid cells
 * (ADR-018 / ENG-P020-001, replacing legacy 4-axis sharp-rectangle SAT).
 */
internal class RectangularTerrain(
    private val shape: MovementCollisionShape.Rectangle,
    private val heading: Double,
) {
    private val ax = CapsuleGeometry.spineAxisX(shape, heading)
    private val ay = CapsuleGeometry.spineAxisY(shape, heading)
    private val halfSeg = shape.halfSegment
    private val capRadius = shape.capRadius
    private val extentX = halfSeg * abs(ax) + capRadius
    private val extentY = halfSeg * abs(ay) + capRadius

    fun resolve(map: HullTerrainGrid, start: Position, end: Position): Position {
        if (start == end) return start
        if (!contains(map, start)) return start
        val dx = end.x - start.x
        val dy = end.y - start.y
        var fraction = minOf(
            boundaryFraction(start.x, dx, extentX, map.width),
            boundaryFraction(start.y, dy, extentY, map.height),
        )
        if (fraction > 0.0) {
            val farX = start.x + dx * fraction
            val farY = start.y + dy * fraction
            val halfTileW = map.tileWidth * 0.5
            val halfTileH = map.tileHeight * 0.5
            val rounding = 4.0 * Math.ulp(maxOf(map.width, map.height, shape.boundingRadius))
            map.anyBlocked(
                minOf(start.x, farX) - extentX,
                maxOf(start.x, farX) + extentX,
                minOf(start.y, farY) - extentY,
                maxOf(start.y, farY) + extentY,
            ) { col, row ->
                val cellCx = (col + 0.5) * map.tileWidth
                val cellCy = (row + 0.5) * map.tileHeight
                fraction = CapsuleGeometry.sweepCapsuleAgainstBoxPrim(
                    start.x - cellCx, start.y - cellCy, dx, dy,
                    ax, ay, halfSeg, capRadius, halfTileW, halfTileH, rounding, fraction,
                )
                fraction == 0.0
            }
        }
        return when (fraction) {
            0.0 -> start
            1.0 -> end
            else -> Position(start.x + dx * fraction, start.y + dy * fraction)
        }
    }

    /**
     * Sweeps [start] -> [end] and, when grazing an oblique terrain face (`0 < -dot(n, dir) < 0.96`),
     * preserves the tangential displacement component along the bank with zero penetration.
     */
    fun resolveWithSlide(map: HullTerrainGrid, start: Position, end: Position): Position {
        val first = resolve(map, start, end)
        if (first == end || !contains(map, first)) return first
        val remX = end.x - first.x
        val remY = end.y - first.y
        val remLen = kotlin.math.hypot(remX, remY)
        if (remLen <= 1e-9) return first

        var hitNx = 0.0
        var hitNy = 0.0
        var bestGap = Double.POSITIVE_INFINITY
        val pad = extentX.coerceAtLeast(extentY) + 2.0
        val segAx = first.x - ax * halfSeg
        val segAy = first.y - ay * halfSeg
        val segBx = first.x + ax * halfSeg
        val segBy = first.y + ay * halfSeg
        val segDx = segBx - segAx
        val segDy = segBy - segAy
        val segLenSq = segDx * segDx + segDy * segDy

        map.anyBlocked(first.x - pad, first.x + pad, first.y - pad, first.y + pad) { col, row ->
            val left = col.toDouble() * map.tileWidth
            val right = left + map.tileWidth
            val top = row.toDouble() * map.tileHeight
            val bottom = top + map.tileHeight
            // Closest point between capsule spine [segA, segB] and tile [left, right] x [top, bottom]
            var bestD2 = Double.POSITIVE_INFINITY
            var bestPx = first.x
            var bestPy = first.y
            var bestCx = first.x.coerceIn(left, right)
            var bestCy = first.y.coerceIn(top, bottom)
            fun testSpinePt(px: Double, py: Double) {
                val cx = px.coerceIn(left, right)
                val cy = py.coerceIn(top, bottom)
                val d2 = (px - cx) * (px - cx) + (py - cy) * (py - cy)
                if (d2 < bestD2) { bestD2 = d2; bestPx = px; bestPy = py; bestCx = cx; bestCy = cy }
            }
            testSpinePt(segAx, segAy)
            testSpinePt(segBx, segBy)
            if (segLenSq > 1e-18) {
                fun testCorner(cx: Double, cy: Double) {
                    val t = (((cx - segAx) * segDx + (cy - segAy) * segDy) / segLenSq).coerceIn(0.0, 1.0)
                    val px = segAx + segDx * t
                    val py = segAy + segDy * t
                    val rx = px.coerceIn(left, right)
                    val ry = py.coerceIn(top, bottom)
                    val d2 = (px - rx) * (px - rx) + (py - ry) * (py - ry)
                    if (d2 < bestD2) { bestD2 = d2; bestPx = px; bestPy = py; bestCx = rx; bestCy = ry }
                }
                testCorner(left, top)
                testCorner(right, top)
                testCorner(left, bottom)
                testCorner(right, bottom)
            }
            val d = kotlin.math.sqrt(bestD2)
            val gap = abs(d - capRadius)
            val nx = bestPx - bestCx
            val ny = bestPy - bestCy
            if (d > 1e-9 && gap <= 1e-3 && (nx * remX + ny * remY) < 0.0 && gap < bestGap) {
                bestGap = gap
                hitNx = nx / d
                hitNy = ny / d
            }
            false
        }
        if (bestGap.isFinite()) {
            val into = remX * hitNx + remY * hitNy
            val cosIncidence = -into / remLen
            // Only slide on genuine oblique wall approaches (not pure head-on or cardinal corner graze with 0 transverse intent)
            val cardinalMove = remX == 0.0 || remY == 0.0
            val cardinalNormal = abs(hitNx) >= 0.999 || abs(hitNy) >= 0.999
            if (into < 0.0 && cosIncidence < 0.96 && !(cardinalMove && cardinalNormal)) {
                val rounding = 4.0 * Math.ulp(maxOf(map.width, map.height, shape.boundingRadius))
                val slideEnd = Position(
                    first.x + (remX - hitNx * into) + hitNx * (2.0 * rounding),
                    first.y + (remY - hitNy * into) + hitNy * (2.0 * rounding),
                )
                return resolve(map, first, slideEnd)
            }
        }
        return first
    }

    fun contains(map: HullTerrainGrid, position: Position): Boolean = contains(map.width, map.height, position)

    fun contains(width: Double, height: Double, position: Position): Boolean =
        position.x >= extentX && position.x <= width - extentX &&
            position.y >= extentY && position.y <= height - extentY

    private fun boundaryFraction(start: Double, drift: Double, extent: Double, maximum: Double): Double {
        if (start < extent || start > maximum - extent) return 0.0
        return when {
            drift > 0.0 -> ((maximum - extent - start) / drift).coerceIn(0.0, 1.0)
            drift < 0.0 -> ((extent - start) / drift).coerceIn(0.0, 1.0)
            else -> 1.0
        }
    }
}
