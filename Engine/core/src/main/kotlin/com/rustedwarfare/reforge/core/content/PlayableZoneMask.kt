package com.rustedwarfare.reforge.core.content

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Immutable per-sub-world active playable area mask (`ADR-031 §2` / `ENG-P039-005`).
 *
 * `true` marks a tile cell inside the currently open playable zone; `false` marks a void or
 * locked-zone cell that is impassable to ALL movement layers (including `MovementType.AIR`),
 * rejects building/blueprint/unload/spawn placement, and holds preset entities in authoritative
 * dormancy until unlocked via `/zone unlock`.
 *
 * Standard rectangular maps with empty `initialZones` keep `MapDefinition.playableZoneMask == null`
 * for a zero-overhead fast path.
 */
class PlayableZoneMask private constructor(
    val widthTiles: Int,
    val heightTiles: Int,
    private val cells: BooleanArray,
    val revision: Long,
    val playableCellCount: Int,
    val isFullOpen: Boolean,
    val activeMinCol: Int,
    val activeMinRow: Int,
    val activeMaxCol: Int,
    val activeMaxRow: Int,
) {
    val cellCount: Int get() = cells.size

    fun isPlayableCell(col: Int, row: Int): Boolean {
        if (col !in 0 until widthTiles || row !in 0 until heightTiles) return false
        return cells[row * widthTiles + col]
    }

    fun isPlayableIndex(index: Int): Boolean = index in cells.indices && cells[index]

    fun copyCells(): BooleanArray = cells.copyOf()

    fun activeWorldMinX(tileWidth: Int): Double = activeMinCol.toDouble() * tileWidth
    fun activeWorldMinY(tileHeight: Int): Double = activeMinRow.toDouble() * tileHeight
    fun activeWorldMaxX(tileWidth: Int): Double = (activeMaxCol + 1).toDouble() * tileWidth
    fun activeWorldMaxY(tileHeight: Int): Double = (activeMaxRow + 1).toDouble() * tileHeight

    fun isPlayableWorldPoint(x: Double, y: Double, tileWidth: Int, tileHeight: Int): Boolean {
        if (!x.isFinite() || !y.isFinite() || tileWidth <= 0 || tileHeight <= 0) return false
        if (x < 0.0 || y < 0.0) return false
        val col = floor(x / tileWidth.toDouble()).toInt()
        val row = floor(y / tileHeight.toDouble()).toInt()
        return isPlayableCell(col, row)
    }

    /**
     * Exact circle-vs-tile containment: returns `true` iff the centroid AND the entire disk of
     * radius [radius] lie inside playable cells without crossing into any non-playable tile or
     * past the outer map border.
     */
    fun isCircleInsidePlayable(
        cx: Double,
        cy: Double,
        radius: Double,
        tileWidth: Int,
        tileHeight: Int,
    ): Boolean {
        if (!cx.isFinite() || !cy.isFinite() || !radius.isFinite() || tileWidth <= 0 || tileHeight <= 0) {
            return false
        }
        val r = radius.coerceAtLeast(0.0)
        val mapW = widthTiles.toDouble() * tileWidth
        val mapH = heightTiles.toDouble() * tileHeight
        if (cx < r - EPSILON || cy < r - EPSILON || cx > mapW - r + EPSILON || cy > mapH - r + EPSILON) {
            return false
        }
        val tw = tileWidth.toDouble()
        val th = tileHeight.toDouble()
        val centerCol = floor(cx / tw).toInt().coerceIn(0, widthTiles - 1)
        val centerRow = floor(cy / th).toInt().coerceIn(0, heightTiles - 1)
        if (!cells[centerRow * widthTiles + centerCol]) return false
        if (r <= EPSILON) return true

        val minCol = floor((cx - r) / tw).toInt().coerceAtLeast(0)
        val maxCol = floor((cx + r) / tw).toInt().coerceAtMost(widthTiles - 1)
        val minRow = floor((cy - r) / th).toInt().coerceAtLeast(0)
        val maxRow = floor((cy + r) / th).toInt().coerceAtMost(heightTiles - 1)
        val rShrink = (r - EPSILON).coerceAtLeast(0.0)
        val rSq = rShrink * rShrink
        for (row in minRow..maxRow) {
            val rowBase = row * widthTiles
            val tileMinY = row * th
            val tileMaxY = (row + 1) * th
            val dy = when {
                cy < tileMinY -> tileMinY - cy
                cy > tileMaxY -> cy - tileMaxY
                else -> 0.0
            }
            val dy2 = dy * dy
            if (dy2 > rSq) continue
            for (col in minCol..maxCol) {
                if (cells[rowBase + col]) continue
                val tileMinX = col * tw
                val tileMaxX = (col + 1) * tw
                val dx = when {
                    cx < tileMinX -> tileMinX - cx
                    cx > tileMaxX -> cx - tileMaxX
                    else -> 0.0
                }
                if (dx * dx + dy2 < rSq) {
                    return false
                }
            }
        }
        return true
    }

    /**
     * Exact containment check for a [MovementCollisionShape] (circle or oriented rectangle).
     * Rectangles test their bounding circle first and fall back to tight corner/edge samples so
     * hull corners can never protrude into non-playable tiles.
     */
    fun isHullInsidePlayable(
        cx: Double,
        cy: Double,
        headingDeg: Double,
        shape: MovementCollisionShape,
        tileWidth: Int,
        tileHeight: Int,
    ): Boolean = when (shape) {
        is MovementCollisionShape.Circle -> isCircleInsidePlayable(cx, cy, shape.radius, tileWidth, tileHeight)
        is MovementCollisionShape.Rectangle -> {
            val boundR = shape.boundingRadius
            if (isCircleInsidePlayable(cx, cy, boundR, tileWidth, tileHeight)) {
                true
            } else {
                val rad = Math.toRadians(headingDeg)
                val cosH = kotlin.math.cos(rad)
                val sinH = kotlin.math.sin(rad)
                val hw = shape.width * 0.5
                val hl = shape.length * 0.5
                val cr = shape.capRadius.coerceAtLeast(0.0)
                val minorR = min(hw, hl)
                // Check center, 4 corners, 4 edge midpoints, and centerline disks along the long axis
                // so slender ships cannot clip single-tile concave corners along their flanks.
                var ok = isCircleInsidePlayable(cx, cy, minorR, tileWidth, tileHeight) &&
                    isPlayableWorldPoint(cx + cosH * hl - sinH * hw, cy + sinH * hl + cosH * hw, tileWidth, tileHeight) &&
                    isPlayableWorldPoint(cx + cosH * hl + sinH * hw, cy + sinH * hl - cosH * hw, tileWidth, tileHeight) &&
                    isPlayableWorldPoint(cx - cosH * hl - sinH * hw, cy - sinH * hl + cosH * hw, tileWidth, tileHeight) &&
                    isPlayableWorldPoint(cx - cosH * hl + sinH * hw, cy - sinH * hl - cosH * hw, tileWidth, tileHeight) &&
                    isPlayableWorldPoint(cx + cosH * hl, cy + sinH * hl, tileWidth, tileHeight) &&
                    isPlayableWorldPoint(cx - cosH * hl, cy - sinH * hl, tileWidth, tileHeight) &&
                    isPlayableWorldPoint(cx - sinH * hw, cy + cosH * hw, tileWidth, tileHeight) &&
                    isPlayableWorldPoint(cx + sinH * hw, cy - cosH * hw, tileWidth, tileHeight) &&
                    (cr <= EPSILON || isCircleInsidePlayable(cx, cy, cr, tileWidth, tileHeight))
                if (ok && hl > minorR + EPSILON) {
                    val step = max(1.0, min(tileWidth, tileHeight).toDouble() * 0.5)
                    val span = (hl - minorR).coerceAtLeast(0.0)
                    var d = step
                    while (d <= span + EPSILON && ok) {
                        val s = min(d, span)
                        ok = isCircleInsidePlayable(cx + cosH * s, cy + sinH * s, minorR, tileWidth, tileHeight) &&
                            isCircleInsidePlayable(cx - cosH * s, cy - sinH * s, minorR, tileWidth, tileHeight)
                        d += step
                    }
                }
                ok
            }
        }
    }

    /**
     * Projects a moving unit's desired coordinate `(targetX, targetY)` back inside the playable
     * mask with wall-sliding so that neither centroid nor collision disk of radius [radius] ever
     * enters a non-playable cell. Returns `(outX, outY)` packed into [outXY] (`length >= 2`) and
     * returns `true` iff the coordinate was adjusted.
     */
    fun clampCircleToPlayable(
        targetX: Double,
        targetY: Double,
        radius: Double,
        tileWidth: Int,
        tileHeight: Int,
        fallbackX: Double,
        fallbackY: Double,
        outXY: DoubleArray,
    ): Boolean {
        val r = radius.coerceAtLeast(0.0)
        if (isCircleInsidePlayable(targetX, targetY, r, tileWidth, tileHeight)) {
            outXY[0] = targetX
            outXY[1] = targetY
            return false
        }
        // Try clean axis slides first (handles straight N/L corridors smoothly without jitter).
        val slideXLegal = isCircleInsidePlayable(targetX, fallbackY, r, tileWidth, tileHeight)
        val slideYLegal = isCircleInsidePlayable(fallbackX, targetY, r, tileWidth, tileHeight)
        if (slideXLegal && slideYLegal) {
            if (kotlin.math.abs(targetX - fallbackX) >= kotlin.math.abs(targetY - fallbackY)) {
                outXY[0] = targetX
                outXY[1] = fallbackY
            } else {
                outXY[0] = fallbackX
                outXY[1] = targetY
            }
            return true
        }
        if (slideXLegal) {
            outXY[0] = targetX
            outXY[1] = fallbackY
            return true
        }
        if (slideYLegal) {
            outXY[0] = fallbackX
            outXY[1] = targetY
            return true
        }

        // Iterative push-out from intersecting non-playable tiles & map edges.
        val tw = tileWidth.toDouble()
        val th = tileHeight.toDouble()
        val mapW = widthTiles.toDouble() * tileWidth
        val mapH = heightTiles.toDouble() * tileHeight
        var px = targetX.coerceIn(r + PUSH_MARGIN, (mapW - r - PUSH_MARGIN).coerceAtLeast(r))
        var py = targetY.coerceIn(r + PUSH_MARGIN, (mapH - r - PUSH_MARGIN).coerceAtLeast(r))
        val targetDist = r + PUSH_MARGIN
        repeat(4) {
            val minCol = floor((px - targetDist) / tw).toInt().coerceAtLeast(0)
            val maxCol = floor((px + targetDist) / tw).toInt().coerceAtMost(widthTiles - 1)
            val minRow = floor((py - targetDist) / th).toInt().coerceAtLeast(0)
            val maxRow = floor((py + targetDist) / th).toInt().coerceAtMost(heightTiles - 1)
            var pushed = false
            for (row in minRow..maxRow) {
                val rowBase = row * widthTiles
                val tileMinY = row * th
                val tileMaxY = (row + 1) * th
                for (col in minCol..maxCol) {
                    if (cells[rowBase + col]) continue
                    val tileMinX = col * tw
                    val tileMaxX = (col + 1) * tw
                    val nearestX = px.coerceIn(tileMinX, tileMaxX)
                    val nearestY = py.coerceIn(tileMinY, tileMaxY)
                    val dx = px - nearestX
                    val dy = py - nearestY
                    val dist = hypot(dx, dy)
                    if (dist < targetDist) {
                        if (dist > 1e-6) {
                            val push = targetDist - dist
                            px += (dx / dist) * push
                            py += (dy / dist) * push
                        } else {
                            // Inside blocked tile: push toward fallback direction.
                            val fdx = fallbackX - px
                            val fdy = fallbackY - py
                            val fDist = hypot(fdx, fdy)
                            if (fDist > 1e-6) {
                                px += (fdx / fDist) * targetDist
                                py += (fdy / fDist) * targetDist
                            }
                        }
                        pushed = true
                    }
                }
            }
            px = px.coerceIn(r + PUSH_MARGIN, (mapW - r - PUSH_MARGIN).coerceAtLeast(r))
            py = py.coerceIn(r + PUSH_MARGIN, (mapH - r - PUSH_MARGIN).coerceAtLeast(r))
            if (!pushed) return@repeat
        }
        if (isCircleInsidePlayable(px, py, r, tileWidth, tileHeight)) {
            outXY[0] = px
            outXY[1] = py
            return true
        }
        // Binary search along segment from fallback -> target to get as close to the wall as legally possible.
        if (isCircleInsidePlayable(fallbackX, fallbackY, r, tileWidth, tileHeight)) {
            var lo = 0.0
            var hi = 1.0
            repeat(8) {
                val mid = (lo + hi) * 0.5
                val mx = fallbackX + (targetX - fallbackX) * mid
                val my = fallbackY + (targetY - fallbackY) * mid
                if (isCircleInsidePlayable(mx, my, r, tileWidth, tileHeight)) {
                    lo = mid
                } else {
                    hi = mid
                }
            }
            outXY[0] = fallbackX + (targetX - fallbackX) * lo
            outXY[1] = fallbackY + (targetY - fallbackY) * lo
            return true
        }
        // Fallback itself is outside playable mask (e.g. unit is in a narrow corridor or newly locked zone):
        // try keeping centroid inside playable cell if possible, otherwise hold fallback.
        if (isPlayableWorldPoint(px, py, tileWidth, tileHeight)) {
            outXY[0] = px
            outXY[1] = py
            return true
        }
        outXY[0] = fallbackX
        outXY[1] = fallbackY
        return true
    }

    /** Returns a new mask with all cells where [regionCells] is `true` set to playable (`revision + 1`). */
    fun union(regionCells: BooleanArray): PlayableZoneMask {
        require(regionCells.size == cells.size) { "Region mask size must match map cell count" }
        var changed = false
        for (i in cells.indices) {
            if (regionCells[i] && !cells[i]) {
                changed = true
                break
            }
        }
        if (!changed) return this
        val next = cells.copyOf()
        for (i in next.indices) {
            if (regionCells[i]) next[i] = true
        }
        return fromOwnedArray(widthTiles, heightTiles, next, revision + 1L)
    }

    /** Returns a new mask with all cells where [regionCells] is `true` set to non-playable (`revision + 1`). */
    fun subtract(regionCells: BooleanArray): PlayableZoneMask {
        require(regionCells.size == cells.size) { "Region mask size must match map cell count" }
        var changed = false
        for (i in cells.indices) {
            if (regionCells[i] && cells[i]) {
                changed = true
                break
            }
        }
        if (!changed) return this
        val next = cells.copyOf()
        for (i in next.indices) {
            if (regionCells[i]) next[i] = false
        }
        return fromOwnedArray(widthTiles, heightTiles, next, revision + 1L)
    }

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is PlayableZoneMask &&
                widthTiles == other.widthTiles &&
                heightTiles == other.heightTiles &&
                revision == other.revision &&
                cells.contentEquals(other.cells)
            )

    override fun hashCode(): Int {
        var result = widthTiles
        result = 31 * result + heightTiles
        result = 31 * result + revision.hashCode()
        result = 31 * result + cells.contentHashCode()
        return result
    }

    companion object {
        private const val EPSILON: Double = 1e-4
        private const val PUSH_MARGIN: Double = 0.05

        fun fullOpen(widthTiles: Int, heightTiles: Int, revision: Long = 0L): PlayableZoneMask {
            val count = (widthTiles * heightTiles).coerceAtLeast(0)
            return fromOwnedArray(widthTiles, heightTiles, BooleanArray(count) { true }, revision)
        }

        fun fromBooleanArray(
            widthTiles: Int,
            heightTiles: Int,
            playableCells: BooleanArray,
            revision: Long = 0L,
        ): PlayableZoneMask {
            require(widthTiles > 0 && heightTiles > 0) { "Map dimensions must be positive" }
            require(playableCells.size == widthTiles * heightTiles) {
                "PlayableZoneMask length ${playableCells.size} != $widthTiles * $heightTiles"
            }
            return fromOwnedArray(widthTiles, heightTiles, playableCells.copyOf(), revision)
        }

        /**
         * Derives the opening [PlayableZoneMask] from `initialZoneNames` referencing `rect` or
         * `polygon` [MapObjectDefinition]s. Returns `null` when [initialZoneNames] is empty so
         * standard rectangular maps take the zero-overhead all-open fast path.
         */
        fun fromInitialZones(
            widthTiles: Int,
            heightTiles: Int,
            tileWidth: Int,
            tileHeight: Int,
            mapObjects: List<MapObjectDefinition>,
            initialZoneNames: List<String>,
        ): PlayableZoneMask? {
            if (initialZoneNames.isEmpty() || widthTiles <= 0 || heightTiles <= 0 || tileWidth <= 0 || tileHeight <= 0) {
                return null
            }
            val byName = HashMap<String, MapObjectDefinition>(mapObjects.size * 2)
            for (obj in mapObjects) {
                val n = obj.name
                if (!n.isNullOrBlank()) byName[n] = obj
            }
            val cells = BooleanArray(widthTiles * heightTiles)
            for (zoneName in initialZoneNames) {
                val obj = byName[zoneName] ?: continue
                if (!isSupportedZoneShape(obj.shape)) continue
                rasterizeShapeInto(obj.shape, widthTiles, heightTiles, tileWidth, tileHeight, cells)
            }
            return fromOwnedArray(widthTiles, heightTiles, cells, revision = 1L)
        }

        fun isSupportedZoneShape(shape: MapObjectShape): Boolean =
            shape is MapObjectShape.Rect || shape is MapObjectShape.Polygon

        fun rasterizeShape(
            shape: MapObjectShape,
            widthTiles: Int,
            heightTiles: Int,
            tileWidth: Int,
            tileHeight: Int,
        ): BooleanArray {
            val out = BooleanArray(widthTiles * heightTiles)
            rasterizeShapeInto(shape, widthTiles, heightTiles, tileWidth, tileHeight, out)
            return out
        }

        private fun rasterizeShapeInto(
            shape: MapObjectShape,
            widthTiles: Int,
            heightTiles: Int,
            tileWidth: Int,
            tileHeight: Int,
            out: BooleanArray,
        ) {
            val b = shape.bounds()
            val tw = tileWidth.toDouble()
            val th = tileHeight.toDouble()
            val minCol = max(0, floor(b.minX / tw).toInt() - 1)
            val maxCol = min(widthTiles - 1, ceil(b.maxX / tw).toInt() + 1)
            val minRow = max(0, floor(b.minY / th).toInt() - 1)
            val maxRow = min(heightTiles - 1, ceil(b.maxY / th).toInt() + 1)
            for (row in minRow..maxRow) {
                val cy = (row + 0.5) * th
                val rowBase = row * widthTiles
                for (col in minCol..maxCol) {
                    if (out[rowBase + col]) continue
                    val cx = (col + 0.5) * tw
                    if (shape.containsPoint(cx, cy)) {
                        out[rowBase + col] = true
                    }
                }
            }
        }

        private fun fromOwnedArray(
            widthTiles: Int,
            heightTiles: Int,
            cells: BooleanArray,
            revision: Long,
        ): PlayableZoneMask {
            var count = 0
            var minCol = widthTiles
            var minRow = heightTiles
            var maxCol = -1
            var maxRow = -1
            for (row in 0 until heightTiles) {
                val rowBase = row * widthTiles
                for (col in 0 until widthTiles) {
                    if (cells[rowBase + col]) {
                        count++
                        if (col < minCol) minCol = col
                        if (col > maxCol) maxCol = col
                        if (row < minRow) minRow = row
                        if (row > maxRow) maxRow = row
                    }
                }
            }
            val fullOpen = count == cells.size
            if (count == 0) {
                val midC = (widthTiles / 2).coerceIn(0, (widthTiles - 1).coerceAtLeast(0))
                val midR = (heightTiles / 2).coerceIn(0, (heightTiles - 1).coerceAtLeast(0))
                minCol = midC
                maxCol = midC
                minRow = midR
                maxRow = midR
            }
            return PlayableZoneMask(
                widthTiles = widthTiles,
                heightTiles = heightTiles,
                cells = cells,
                revision = revision,
                playableCellCount = count,
                isFullOpen = fullOpen,
                activeMinCol = minCol,
                activeMinRow = minRow,
                activeMaxCol = maxCol,
                activeMaxRow = maxRow,
            )
        }
    }
}
