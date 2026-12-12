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

    fun canReach(map: HullTerrainGrid, start: Position, end: Position): Boolean {
        if (!contains(map, start)) return false
        if (start == end) return true
        val dx = end.x - start.x
        val dy = end.y - start.y
        val bFrac = minOf(
            boundaryFraction(start.x, dx, extentX, map.width),
            boundaryFraction(start.y, dy, extentY, map.height),
        )
        if (bFrac < 1.0 && (start.x + dx * bFrac != end.x || start.y + dy * bFrac != end.y)) return false
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val halfTileW = tw * 0.5
        val halfTileH = th * 0.5
        val rounding = 4.0 * Math.ulp(maxOf(map.width, map.height, shape.boundingRadius))

        fun blocksReach(col: Int, row: Int): Boolean {
            val cellCx = (col + 0.5) * tw
            val cellCy = (row + 0.5) * th
            if (!tileOverlapsSweptBox(start.x, start.y, dx, dy, cellCx, cellCy, halfTileW + extentX, halfTileH + extentY, 1.0)) {
                return false
            }
            val frac = CapsuleGeometry.sweepCapsuleAgainstBoxPrim(
                start.x - cellCx, start.y - cellCy, dx, dy,
                ax, ay, halfSeg, capRadius, halfTileW, halfTileH, rounding, 1.0,
            )
            return frac < 1.0 && (start.x + dx * frac != end.x || start.y + dy * frac != end.y)
        }

        val minX = minOf(start.x, end.x) - extentX
        val maxX = maxOf(start.x, end.x) + extentX
        val minY = minOf(start.y, end.y) - extentY
        val maxY = maxOf(start.y, end.y) + extentY
        if (map.isBoxClearByRings(start.x, start.y, minX, maxX, minY, maxY)) return true

        val cMin = floor(minX / tw).toInt().coerceIn(0, map.columns - 1)
        val cMax = floor(maxX / tw).toInt().coerceIn(0, map.columns - 1)
        val rMin = floor(minY / th).toInt().coerceIn(0, map.rows - 1)
        val rMax = floor(maxY / th).toInt().coerceIn(0, map.rows - 1)
        val spanCols = cMax - cMin + 1
        val spanRows = rMax - rMin + 1

        if (spanCols.toLong() * spanRows.toLong() <= 36L) {
            return !map.anyBlockedPrim(
                minOf(start.x, end.x) - extentX,
                maxOf(start.x, end.x) + extentX,
                minOf(start.y, end.y) - extentY,
                maxOf(start.y, end.y) + extentY,
            ) { col, row -> blocksReach(col, row) }
        }

        // Fast O(1) probe at endpoint and quartiles to reject obstructed long-range segments immediately
        val endCol = floor(end.x / tw).toInt().coerceIn(0, map.columns - 1)
        val endRow = floor(end.y / th).toInt().coerceIn(0, map.rows - 1)
        if (map.isCellBlocked(endCol, endRow) && blocksReach(endCol, endRow)) return false
        val midCol = floor((start.x + dx * 0.5) / tw).toInt().coerceIn(0, map.columns - 1)
        val midRow = floor((start.y + dy * 0.5) / th).toInt().coerceIn(0, map.rows - 1)
        if (map.isCellBlocked(midCol, midRow) && blocksReach(midCol, midRow)) return false
        val q1Col = floor((start.x + dx * 0.25) / tw).toInt().coerceIn(0, map.columns - 1)
        val q1Row = floor((start.y + dy * 0.25) / th).toInt().coerceIn(0, map.rows - 1)
        if (map.isCellBlocked(q1Col, q1Row) && blocksReach(q1Col, q1Row)) return false
        val q3Col = floor((start.x + dx * 0.75) / tw).toInt().coerceIn(0, map.columns - 1)
        val q3Row = floor((start.y + dy * 0.75) / th).toInt().coerceIn(0, map.rows - 1)
        if (map.isCellBlocked(q3Col, q3Row) && blocksReach(q3Col, q3Row)) return false

        // Walk only the exact swept slab corridor along the dominant tile axis (O(L) instead of O(L^2))
        val eps = 1e-9
        if (abs(dx) / tw >= abs(dy) / th) {
            val step = if (dx >= 0.0) 1 else -1
            val cStart = if (step > 0) cMin else cMax
            val cEnd = if (step > 0) cMax else cMin
            val padY = extentY + eps
            var col = cStart
            while (true) {
                val cellMinX = col * tw - extentX
                val cellMaxX = (col + 1) * tw + extentX
                val t0: Double
                val t1: Double
                if (dx == 0.0) {
                    t0 = 0.0; t1 = 1.0
                } else {
                    val ta = (cellMinX - start.x) / dx
                    val tb = (cellMaxX - start.x) / dx
                    t0 = maxOf(0.0, minOf(ta, tb))
                    t1 = minOf(1.0, maxOf(ta, tb))
                }
                if (t0 <= t1) {
                    val ya = start.y + dy * t0
                    val yb = start.y + dy * t1
                    val colLeft = col * tw + 0.5
                    if (map.anyBlockedPrim(colLeft, colLeft, minOf(ya, yb) - padY, maxOf(ya, yb) + padY) { c, r ->
                        blocksReach(c, r)
                    }) return false
                }
                if (col == cEnd) break
                col += step
            }
        } else {
            val step = if (dy >= 0.0) 1 else -1
            val rStart = if (step > 0) rMin else rMax
            val rEnd = if (step > 0) rMax else rMin
            val padX = extentX + eps
            var row = rStart
            while (true) {
                val cellMinY = row * th - extentY
                val cellMaxY = (row + 1) * th + extentY
                val t0: Double
                val t1: Double
                if (dy == 0.0) {
                    t0 = 0.0; t1 = 1.0
                } else {
                    val ta = (cellMinY - start.y) / dy
                    val tb = (cellMaxY - start.y) / dy
                    t0 = maxOf(0.0, minOf(ta, tb))
                    t1 = minOf(1.0, maxOf(ta, tb))
                }
                if (t0 <= t1) {
                    val xa = start.x + dx * t0
                    val xb = start.x + dx * t1
                    val rowTop = row * th + 0.5
                    if (map.anyBlockedPrim(minOf(xa, xb) - padX, maxOf(xa, xb) + padX, rowTop, rowTop) { c, r ->
                        blocksReach(c, r)
                    }) return false
                }
                if (row == rEnd) break
                row += step
            }
        }
        return true
    }

    private fun tileOverlapsSweptBox(
        sx: Double, sy: Double, dx: Double, dy: Double,
        cellCx: Double, cellCy: Double,
        reachX: Double, reachY: Double,
        limit: Double,
    ): Boolean {
        var tMin = 0.0
        var tMax = limit
        val minX = cellCx - reachX
        val maxX = cellCx + reachX
        if (dx == 0.0) {
            if (sx < minX || sx > maxX) return false
        } else {
            val ta = (minX - sx) / dx
            val tb = (maxX - sx) / dx
            val lo = minOf(ta, tb)
            val hi = maxOf(ta, tb)
            if (lo > tMin) tMin = lo
            if (hi < tMax) tMax = hi
            if (tMin > tMax) return false
        }
        val minY = cellCy - reachY
        val maxY = cellCy + reachY
        if (dy == 0.0) {
            if (sy < minY || sy > maxY) return false
        } else {
            val ta = (minY - sy) / dy
            val tb = (maxY - sy) / dy
            val lo = minOf(ta, tb)
            val hi = maxOf(ta, tb)
            if (lo > tMin) tMin = lo
            if (hi < tMax) tMax = hi
            if (tMin > tMax) return false
        }
        return true
    }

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
            val minX = minOf(start.x, farX) - extentX
            val maxX = maxOf(start.x, farX) + extentX
            val minY = minOf(start.y, farY) - extentY
            val maxY = maxOf(start.y, farY) + extentY
            if (map.isBoxClearByRings(start.x, start.y, minX, maxX, minY, maxY) ||
                !map.anyBlockedPrim(minX, maxX, minY, maxY) { _, _ -> true }
            ) {
                return if (fraction == 1.0) end else Position(farX, farY)
            }
            val tw = map.tileWidth.toDouble()
            val th = map.tileHeight.toDouble()
            val halfTileW = tw * 0.5
            val halfTileH = th * 0.5
            val reachX = halfTileW + extentX
            val reachY = halfTileH + extentY
            val rounding = 4.0 * Math.ulp(maxOf(map.width, map.height, shape.boundingRadius))
            val cMin = floor(minX / tw).toInt().coerceIn(0, map.columns - 1)
            val cMax = floor(maxX / tw).toInt().coerceIn(0, map.columns - 1)
            val rMin = floor(minY / th).toInt().coerceIn(0, map.rows - 1)
            val rMax = floor(maxY / th).toInt().coerceIn(0, map.rows - 1)
            val boxArea = (cMax - cMin + 1L) * (rMax - rMin + 1L)
            if (boxArea <= 36L) {
                map.anyBlockedPrim(minX, maxX, minY, maxY) { col, row ->
                    val cellCx = (col + 0.5) * tw
                    val cellCy = (row + 0.5) * th
                    if (!tileOverlapsSweptBox(start.x, start.y, dx, dy, cellCx, cellCy, reachX, reachY, fraction)) {
                        return@anyBlockedPrim false
                    }
                    fraction = CapsuleGeometry.sweepCapsuleAgainstBoxPrim(
                        start.x - cellCx, start.y - cellCy, dx, dy,
                        ax, ay, halfSeg, capRadius, halfTileW, halfTileH, rounding, fraction,
                    )
                    fraction == 0.0
                }
            } else {
                // Walk from `start` toward `far` along dominant axis with monotonic early-exit (`t0 > fraction`),
                // cutting long-range obstructed sweeps from O(L^2) to O(dist-to-first-obstacle).
                val eps = 1e-9
                if (abs(dx) / tw >= abs(dy) / th) {
                    val step = if (dx >= 0.0) 1 else -1
                    val cStart = if (step > 0) cMin else cMax
                    val cEnd = if (step > 0) cMax else cMin
                    val padY = extentY + eps
                    var col = cStart
                    while (true) {
                        val cellMinX = col * tw - extentX
                        val cellMaxX = (col + 1) * tw + extentX
                        val t0: Double
                        val t1: Double
                        if (dx == 0.0) {
                            t0 = 0.0; t1 = fraction
                        } else {
                            val ta = (cellMinX - start.x) / dx
                            val tb = (cellMaxX - start.x) / dx
                            t0 = maxOf(0.0, minOf(ta, tb))
                            t1 = minOf(fraction, maxOf(ta, tb))
                        }
                        if (t0 > fraction) break
                        if (t0 <= t1) {
                            val ya = start.y + dy * t0
                            val yb = start.y + dy * t1
                            val colX = col * tw + 0.5
                            map.anyBlockedPrim(colX, colX, minOf(ya, yb) - padY, maxOf(ya, yb) + padY) { c, r ->
                                val cellCx = (c + 0.5) * tw
                                val cellCy = (r + 0.5) * th
                                if (tileOverlapsSweptBox(start.x, start.y, dx, dy, cellCx, cellCy, reachX, reachY, fraction)) {
                                    fraction = CapsuleGeometry.sweepCapsuleAgainstBoxPrim(
                                        start.x - cellCx, start.y - cellCy, dx, dy,
                                        ax, ay, halfSeg, capRadius, halfTileW, halfTileH, rounding, fraction,
                                    )
                                }
                                fraction == 0.0
                            }
                            if (fraction == 0.0) break
                        }
                        if (col == cEnd) break
                        col += step
                    }
                } else {
                    val step = if (dy >= 0.0) 1 else -1
                    val rStart = if (step > 0) rMin else rMax
                    val rEnd = if (step > 0) rMax else rMin
                    val padX = extentX + eps
                    var row = rStart
                    while (true) {
                        val cellMinY = row * th - extentY
                        val cellMaxY = (row + 1) * th + extentY
                        val t0: Double
                        val t1: Double
                        if (dy == 0.0) {
                            t0 = 0.0; t1 = fraction
                        } else {
                            val ta = (cellMinY - start.y) / dy
                            val tb = (cellMaxY - start.y) / dy
                            t0 = maxOf(0.0, minOf(ta, tb))
                            t1 = minOf(fraction, maxOf(ta, tb))
                        }
                        if (t0 > fraction) break
                        if (t0 <= t1) {
                            val xa = start.x + dx * t0
                            val xb = start.x + dx * t1
                            val rowY = row * th + 0.5
                            map.anyBlockedPrim(minOf(xa, xb) - padX, maxOf(xa, xb) + padX, rowY, rowY) { c, r ->
                                val cellCx = (c + 0.5) * tw
                                val cellCy = (r + 0.5) * th
                                if (tileOverlapsSweptBox(start.x, start.y, dx, dy, cellCx, cellCy, reachX, reachY, fraction)) {
                                    fraction = CapsuleGeometry.sweepCapsuleAgainstBoxPrim(
                                        start.x - cellCx, start.y - cellCy, dx, dy,
                                        ax, ay, halfSeg, capRadius, halfTileW, halfTileH, rounding, fraction,
                                    )
                                }
                                fraction == 0.0
                            }
                            if (fraction == 0.0) break
                        }
                        if (row == rEnd) break
                        row += step
                    }
                }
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
