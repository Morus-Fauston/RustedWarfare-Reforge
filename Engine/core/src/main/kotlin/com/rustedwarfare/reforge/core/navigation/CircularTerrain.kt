package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/** Continuous circle sweep against a tile's rounded clearance boundary, with verified contact-normal slide. */
internal class CircularTerrain(
    val radius: Double,
    val boundaryRadius: Double = radius,
) {
    fun canReach(map: HullTerrainGrid, start: Position, end: Position): Boolean {
        if (!contains(map, start)) return false
        if (start == end) return true
        val dx = end.x - start.x
        val dy = end.y - start.y
        fun edge(value: Double, delta: Double, maximum: Double): Double = when {
            delta > 0.0 -> ((maximum - boundaryRadius - value) / delta).coerceIn(0.0, 1.0)
            delta < 0.0 -> ((boundaryRadius - value) / delta).coerceIn(0.0, 1.0)
            else -> 1.0
        }
        val bFrac = minOf(edge(start.x, dx, map.width), edge(start.y, dy, map.height))
        if (bFrac < 1.0 && (start.x + bFrac * dx != end.x || start.y + bFrac * dy != end.y)) return false
        if (dx == 0.0 && dy == 0.0) return true
        val rounding = 4.0 * Math.ulp(maxOf(map.width, map.height, radius))
        val reach = radius - rounding
        if (reach <= 0.0) return true
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val minX = minOf(start.x, end.x) - radius
        val maxX = maxOf(start.x, end.x) + radius
        val minY = minOf(start.y, end.y) - radius
        val maxY = maxOf(start.y, end.y) + radius
        // O(1) offshore clearance-ring fast path followed by O(words) open-interior bitmask check
        if (map.isBoxClearByRings(start.x, start.y, minX, maxX, minY, maxY)) return true
        if (!map.anyBlockedPrim(minX, maxX, minY, maxY, ALWAYS_TRUE_CELL)) return true
        val length = hypot(dx, dy)
        if (length == 0.0) return true
        val drift = Position(dx, dy)
        val firstCol = kotlin.math.floor(minX / tw).toInt().coerceIn(0, map.columns - 1)
        val lastCol = kotlin.math.floor(maxX / tw).toInt().coerceIn(0, map.columns - 1)
        val firstRow = kotlin.math.floor(minY / th).toInt().coerceIn(0, map.rows - 1)
        val lastRow = kotlin.math.floor(maxY / th).toInt().coerceIn(0, map.rows - 1)
        fun blocks(col: Int, row: Int): Boolean {
            val left = col * tw
            val top = row * th
            val f = roundRectangleEntry(start, drift, reach, left, left + tw, top, top + th, 1.0)
            return f < 1.0 && (start.x + f * dx != end.x || start.y + f * dy != end.y)
        }
        val boxArea = (lastCol - firstCol + 1L) * (lastRow - firstRow + 1L)
        if (boxArea <= 32L) {
            return !map.anyBlockedPrim(minX, maxX, minY, maxY) { c, r -> blocks(c, r) }
        }
        // O(1) quartile probes to immediately reject obstructed long-range segments
        val endCol = kotlin.math.floor(end.x / tw).toInt().coerceIn(0, map.columns - 1)
        val endRow = kotlin.math.floor(end.y / th).toInt().coerceIn(0, map.rows - 1)
        if (map.isCellBlocked(endCol, endRow) && blocks(endCol, endRow)) return false
        val midCol = kotlin.math.floor((start.x + dx * 0.5) / tw).toInt().coerceIn(0, map.columns - 1)
        val midRow = kotlin.math.floor((start.y + dy * 0.5) / th).toInt().coerceIn(0, map.rows - 1)
        if (map.isCellBlocked(midCol, midRow) && blocks(midCol, midRow)) return false
        val q1Col = kotlin.math.floor((start.x + dx * 0.25) / tw).toInt().coerceIn(0, map.columns - 1)
        val q1Row = kotlin.math.floor((start.y + dy * 0.25) / th).toInt().coerceIn(0, map.rows - 1)
        if (map.isCellBlocked(q1Col, q1Row) && blocks(q1Col, q1Row)) return false
        val q3Col = kotlin.math.floor((start.x + dx * 0.75) / tw).toInt().coerceIn(0, map.columns - 1)
        val q3Row = kotlin.math.floor((start.y + dy * 0.75) / th).toInt().coerceIn(0, map.rows - 1)
        if (map.isCellBlocked(q3Col, q3Row) && blocks(q3Col, q3Row)) return false

        val eps = 1e-9
        if (abs(dx) / tw >= abs(dy) / th) {
            val step = if (dx >= 0.0) 1 else -1
            val cStart = if (step > 0) firstCol else lastCol
            val cEnd = if (step > 0) lastCol else firstCol
            val padY = radius + eps
            var col = cStart
            while (true) {
                val cellMinX = col * tw - radius
                val cellMaxX = (col + 1) * tw + radius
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
                    val rLo = kotlin.math.floor((minOf(ya, yb) - padY) / th).toInt().coerceIn(firstRow, lastRow)
                    val rHi = kotlin.math.floor((maxOf(ya, yb) + padY) / th).toInt().coerceIn(firstRow, lastRow)
                    for (row in rLo..rHi) {
                        if (map.isCellBlocked(col, row) && blocks(col, row)) return false
                    }
                }
                if (col == cEnd) break
                col += step
            }
        } else {
            val step = if (dy >= 0.0) 1 else -1
            val rStart = if (step > 0) firstRow else lastRow
            val rEnd = if (step > 0) lastRow else firstRow
            val padX = radius + eps
            var row = rStart
            while (true) {
                val cellMinY = row * th - radius
                val cellMaxY = (row + 1) * th + radius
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
                    val cLo = kotlin.math.floor((minOf(xa, xb) - padX) / tw).toInt().coerceIn(firstCol, lastCol)
                    val cHi = kotlin.math.floor((maxOf(xa, xb) + padX) / tw).toInt().coerceIn(firstCol, lastCol)
                    for (col in cLo..cHi) {
                        if (map.isCellBlocked(col, row) && blocks(col, row)) return false
                    }
                }
                if (row == rEnd) break
                row += step
            }
        }
        return true
    }

    fun resolve(map: HullTerrainGrid, start: Position, end: Position): Position {
        if (start == end || !contains(map, start)) return start
        val dx = end.x - start.x
        val dy = end.y - start.y
        fun edge(value: Double, delta: Double, maximum: Double): Double = when {
            delta > 0.0 -> ((maximum - boundaryRadius - value) / delta).coerceIn(0.0, 1.0)
            delta < 0.0 -> ((boundaryRadius - value) / delta).coerceIn(0.0, 1.0)
            else -> 1.0
        }
        var fraction = minOf(edge(start.x, dx, map.width), edge(start.y, dy, map.height))
        if (fraction == 0.0) return start
        val far = if (fraction == 1.0) end else Position(start.x + fraction * dx, start.y + fraction * dy)
        if (dx == 0.0 && dy == 0.0) return end
        val rounding = 4.0 * Math.ulp(maxOf(map.width, map.height, radius))
        val reach = radius - rounding
        if (reach <= 0.0) return far
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val minX = minOf(start.x, far.x) - radius
        val maxX = maxOf(start.x, far.x) + radius
        val minY = minOf(start.y, far.y) - radius
        val maxY = maxOf(start.y, far.y) + radius
        // O(1) offshore clearance-ring fast path followed by O(words) open-interior bitmask check
        if (map.isBoxClearByRings(start.x, start.y, minX, maxX, minY, maxY)) return far
        if (!map.anyBlockedPrim(minX, maxX, minY, maxY, ALWAYS_TRUE_CELL)) return far
        val length = hypot(dx, dy)
        if (length == 0.0) return end
        val drift = Position(dx, dy)
        val vx = dx / length
        val vy = dy / length
        val firstCol = kotlin.math.floor(minX / tw).toInt().coerceIn(0, map.columns - 1)
        val lastCol = kotlin.math.floor(maxX / tw).toInt().coerceIn(0, map.columns - 1)
        val firstRow = kotlin.math.floor(minY / th).toInt().coerceIn(0, map.rows - 1)
        val lastRow = kotlin.math.floor(maxY / th).toInt().coerceIn(0, map.rows - 1)
        val boxArea = (lastCol - firstCol + 1L) * (lastRow - firstRow + 1L)
        if (boxArea > 32L) {
            // Exact corridor-band walk from `start` toward `far` along the dominant axis with monotonic
            // early-exit: once `t0 >= fraction`, no further column/row can produce an entry < `fraction`.
            val eps = 1e-9
            if (abs(dx) / tw >= abs(dy) / th) {
                val step = if (dx >= 0.0) 1 else -1
                val cStart = if (step > 0) firstCol else lastCol
                val cEnd = if (step > 0) lastCol else firstCol
                val padY = radius + eps
                var col = cStart
                while (true) {
                    val cellMinX = col * tw - radius
                    val cellMaxX = (col + 1) * tw + radius
                    val t0: Double
                    val t1: Double
                    if (dx == 0.0) {
                        t0 = 0.0
                        t1 = fraction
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
                        val rLo = kotlin.math.floor((minOf(ya, yb) - padY) / th).toInt().coerceIn(firstRow, lastRow)
                        val rHi = kotlin.math.floor((maxOf(ya, yb) + padY) / th).toInt().coerceIn(firstRow, lastRow)
                        val left = col * tw
                        val right = left + tw
                        for (row in rLo..rHi) {
                            if (!map.isCellBlocked(col, row)) continue
                            val top = row * th
                            fraction = roundRectangleEntryUnit(start, drift, length, vx, vy, reach, left, right, top, top + th, fraction)
                            if (fraction == 0.0) break
                        }
                        if (fraction == 0.0) break
                    }
                    if (col == cEnd) break
                    col += step
                }
            } else {
                val step = if (dy >= 0.0) 1 else -1
                val rStart = if (step > 0) firstRow else lastRow
                val rEnd = if (step > 0) lastRow else firstRow
                val padX = radius + eps
                var row = rStart
                while (true) {
                    val cellMinY = row * th - radius
                    val cellMaxY = (row + 1) * th + radius
                    val t0: Double
                    val t1: Double
                    if (dy == 0.0) {
                        t0 = 0.0
                        t1 = fraction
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
                        val cLo = kotlin.math.floor((minOf(xa, xb) - padX) / tw).toInt().coerceIn(firstCol, lastCol)
                        val cHi = kotlin.math.floor((maxOf(xa, xb) + padX) / tw).toInt().coerceIn(firstCol, lastCol)
                        val top = row * th
                        val bottom = top + th
                        for (col in cLo..cHi) {
                            if (!map.isCellBlocked(col, row)) continue
                            val left = col * tw
                            fraction = roundRectangleEntryUnit(start, drift, length, vx, vy, reach, left, left + tw, top, bottom, fraction)
                            if (fraction == 0.0) break
                        }
                        if (fraction == 0.0) break
                    }
                    if (row == rEnd) break
                    row += step
                }
            }
        } else {
            map.anyBlockedPrim(minX, maxX, minY, maxY) { column, row ->
                val left = column.toDouble() * tw
                val right = left + tw
                val top = row.toDouble() * th
                val bottom = top + th
                fraction = roundRectangleEntryUnit(start, drift, length, vx, vy, reach, left, right, top, bottom, fraction)
                fraction == 0.0
            }
        }
        return when (fraction) {
            0.0 -> start
            1.0 -> end
            else -> Position(start.x + fraction * dx, start.y + fraction * dy)
        }
    }

    /**
     * Sweeps [start] -> [end] and, when clipped by a blocked tile face or corner, projects the
     * remaining displacement onto the contact tangent and runs a second verified sweep so circular
     * units glide smoothly along walls and around convex corners with zero penetration.
     */
    fun resolveWithSlide(map: HullTerrainGrid, start: Position, end: Position): Position {
        val result = slideEndpoint(map, start, end)
        if (result == start || !map.anyBlockedPrim(
                result.x - radius, result.x + radius, result.y - radius, result.y + radius, ALWAYS_TRUE_CELL,
            )
        ) return result

        // The sweep rounds at map scale. A grazing endpoint can still lie just inside
        // the cell-scale contact boundary. Preserve escape from pre-existing overlaps.
        val shape = MovementCollisionShape.Circle(radius)
        if (UnitContact.poseFits(shape, result, 0.0, map) || !UnitContact.poseFits(shape, start, 0.0, map)) return result
        return UnitContact.lastLegalPoint(start, result) { UnitContact.poseFits(shape, it, 0.0, map) }
    }

    private fun slideEndpoint(map: HullTerrainGrid, start: Position, end: Position): Position {
        val first = resolve(map, start, end)
        if (first == end || !contains(map, first)) return first
        val remX = end.x - first.x
        val remY = end.y - first.y
        if (remX * remX + remY * remY <= 1e-18) return first

        var hitNormalX = 0.0
        var hitNormalY = 0.0
        var bestGap = Double.POSITIVE_INFINITY
        val probePad = radius + 2.0
        map.anyBlocked(
            first.x - probePad, first.x + probePad,
            first.y - probePad, first.y + probePad,
        ) { column, row ->
            val left = column.toDouble() * map.tileWidth
            val right = left + map.tileWidth
            val top = row.toDouble() * map.tileHeight
            val bottom = top + map.tileHeight
            val cx = first.x.coerceIn(left, right)
            val cy = first.y.coerceIn(top, bottom)
            val nx = first.x - cx
            val ny = first.y - cy
            val d = hypot(nx, ny)
            val gap = abs(d - radius)
            if (d > 1e-9 && gap <= 1e-3 && (nx * remX + ny * remY) < 0.0 && gap < bestGap) {
                bestGap = gap
                hitNormalX = nx / d
                hitNormalY = ny / d
            }
            false
        }
        if (bestGap.isFinite()) {
            val into = remX * hitNormalX + remY * hitNormalY
            if (into < 0.0) {
                val rounding = 4.0 * Math.ulp(maxOf(map.width, map.height, radius))
                val slideEnd = Position(
                    first.x + (remX - hitNormalX * into) + hitNormalX * (2.0 * rounding),
                    first.y + (remY - hitNormalY * into) + hitNormalY * (2.0 * rounding),
                )
                return resolve(map, first, slideEnd)
            }
        }
        return first
    }

    fun contains(map: HullTerrainGrid, position: Position): Boolean =
        MapBounds.contains(map.width, map.height, position, boundaryRadius)

    companion object {
        private val ALWAYS_TRUE_CELL = IntCellPredicate { _, _ -> true }

        fun separatesFrom(start: Position, dx: Double, dy: Double, radius: Double,
                          left: Double, right: Double, top: Double, bottom: Double): Boolean {
            val ox = start.x - start.x.coerceIn(left, right)
            val oy = start.y - start.y.coerceIn(top, bottom)
            if (ox != 0.0 || oy != 0.0) return hypot(ox, oy) < radius && ox * dx + oy * dy >= 0.0

            val nearest = minOf(start.x - left, right - start.x, start.y - top, bottom - start.y)
            return (start.x - left == nearest && dx <= 0.0) || (right - start.x == nearest && dx >= 0.0) ||
                (start.y - top == nearest && dy <= 0.0) || (bottom - start.y == nearest && dy >= 0.0)
        }
    }
}

internal fun roundedRectangleClearance(point: Position, halfLength: Double, halfWidth: Double, radius: Double): Double {
    val x = abs(point.x) - halfLength
    val y = abs(point.y) - halfWidth
    return hypot(x.coerceAtLeast(0.0), y.coerceAtLeast(0.0)) + minOf(0.0, maxOf(x, y)) - radius
}

/** The open interior of a rounded rectangle consists of two strips and four corner disks. */
internal fun roundRectangleEntry(start: Position, drift: Position, radius: Double, left: Double, right: Double,
                                 top: Double, bottom: Double, limit: Double): Double {
    val length = hypot(drift.x, drift.y)
    if (length == 0.0) return limit
    return roundRectangleEntryUnit(start, drift, length, drift.x / length, drift.y / length, radius, left, right, top, bottom, limit)
}

internal fun roundRectangleEntryUnit(start: Position, drift: Position, length: Double, vx: Double, vy: Double,
                                     radius: Double, left: Double, right: Double,
                                     top: Double, bottom: Double, limit: Double): Double {
    if (CircularTerrain.separatesFrom(start, vx, vy, radius, left, right, top, bottom)) return limit
    if (radius == 0.0) return insideRectangle(start, drift, left, right, top, bottom, limit)

    // A disk has a single corner center and no strips with a nonempty interior.
    var fraction = if (left == right && top == bottom) limit else minOf(limit,
        insideRectangle(start, drift, left - radius, right + radius, top, bottom, limit),
        insideRectangle(start, drift, left, right, top - radius, bottom + radius, limit))
    val iMax = if (left == right) 0 else 1
    val jMax = if (top == bottom) 0 else 1
    for (i in 0..iMax) {
        val x = if (i == 0) left else right
        val toX = x - start.x
        for (j in 0..jMax) {
            val y = if (j == 0) top else bottom
            val toY = y - start.y
            val perpendicular = abs(toX * vy - toY * vx)
            if (perpendicular >= radius) continue
            val parallel = toX * vx + toY * vy
            val spread = sqrt((radius - perpendicular) * (radius + perpendicular))
            if (parallel + spread <= 0.0) continue
            fraction = minOf(fraction, (parallel - spread).coerceAtLeast(0.0) / length)
        }
    }
    return fraction
}

private fun insideRectangle(start: Position, drift: Position, left: Double, right: Double,
                            top: Double, bottom: Double, limit: Double): Double {
    var enter = 0.0
    var leave = limit
    fun clip(value: Double, velocity: Double, low: Double, high: Double): Boolean {
        if (velocity == 0.0) return value > low && value < high
        val a = (low - value) / velocity
        val b = (high - value) / velocity
        enter = maxOf(enter, minOf(a, b))
        leave = minOf(leave, maxOf(a, b))
        return enter < leave
    }
    return if (clip(start.x, drift.x, left, right) && clip(start.y, drift.y, top, bottom)) enter else limit
}
