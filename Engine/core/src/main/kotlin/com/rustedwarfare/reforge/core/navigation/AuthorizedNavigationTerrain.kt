package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.ceil
import kotlin.math.min

/**
 * Player-knowledge-isolated read-only navigation terrain contract (ADR-016 / ENG-P017-004).
 *
 * Maintained incrementally per `(playerId, movementType)` without retaining any reference to
 * hidden truth maps. Supplies O(1) Chebyshev clearance rings, multi-band 4-connected component
 * topology, static gate-throat / wide-corridor yield masks, unified radius-aware grid segment
 * clearance raycasts, and cached building-overlap safe escape views.
 */
interface AuthorizedNavigationTerrain {
    val widthTiles: Int
    val heightTiles: Int
    val tileWidth: Int
    val tileHeight: Int

    fun isBlocked(column: Int, row: Int): Boolean

    /** O(1) Chebyshev obstacle clearance in tile rings (`0` if blocked, `1` if touching an obstacle). */
    fun clearanceRings(column: Int, row: Int): Int

    /** Required Chebyshev clearance ring band (`>= 1`) for a circular hull of [radius] world units. */
    fun clearanceBandFor(radius: Double): Int {
        val minTile = min(tileWidth, tileHeight).toDouble()
        if (radius <= minTile * 0.5) return 1
        return 1 + ceil((radius - minTile * 0.5) / minTile).toInt()
    }

    /** True iff cell `(column, row)` is passable and its center lies at least [radius] inside map edges. */
    fun allowsCenter(column: Int, row: Int, radius: Double): Boolean

    /** True iff a disk of [radius] centered at `(column, row)` clears both map edges and all obstacles. */
    fun allowsDiskClearance(column: Int, row: Int, radius: Double): Boolean

    /** O(1) 4-connected component ID under minimum clearance band [minRings] (`0` if below threshold). */
    fun componentId(column: Int, row: Int, minRings: Int = 1): Int

    /** O(1) 4-connected reachability test between two grid cells under minimum clearance band [minRings]. */
    fun isConnected(
        startCol: Int,
        startRow: Int,
        goalCol: Int,
        goalRow: Int,
        minRings: Int = 1,
    ): Boolean

    /** True iff passable cell `(column, row)` lies inside a bounded interior gate throat (`<= 8` tiles wide). */
    fun isGateThroat(column: Int, row: Int): Boolean

    /**
     * Returns `1` for a horizontal 1-tile pinhole (blocked above & below),
     * `2` for a vertical 1-tile pinhole (blocked left & right), or `0` otherwise.
     */
    fun singleTilePinholeAxis(column: Int, row: Int): Int

    /** Unified radius-aware segment clearance check (`clearanceRadius = 0.0` tests exact center-line). */
    fun allowsSegment(
        start: Position,
        end: Position,
        clearanceRadius: Double,
        boundaryRadius: Double = clearanceRadius,
    ): Boolean

    /**
     * True iff `(column, row)` is an unexplored fog cell under player-knowledge isolation
     * (`false` in no-fog mode or once terrain at `(column, row)` has been observed).
     */
    fun isUnknownCell(column: Int, row: Int): Boolean = false

    /**
     * Guardrail 3 (SPEC §4.3.3): True when `(goalCol, goalRow)` lies in unexplored black fog,
     * `(startCol, startRow)` is disconnected from `(goalCol, goalRow)`, AND `(startCol, startRow)`'s
     * reachable passable component is 100% enclosed by known impassable terrain (zero unknown fog
     * boundary gaps).
     */
    fun isClosedKnownIslandToFogTarget(
        startCol: Int,
        startRow: Int,
        goalCol: Int,
        goalRow: Int,
    ): Boolean = false
}

/**
 * Immutable L1-cache-resident flat `LongArray` bitmask (`15.3 KB` for `350x350 = 122,500` cells)
 * for terrain blocking, gate-throat, and wide-corridor yield topology (`ENG-P023-005` H-09).
 *
 * Replaces `122.5 KB` `BooleanArray` clones and `BlockedCellIndex` rebuilds with a single flat
 * `64`-bit word array (`8x` smaller, single-dereference `O(1)` lookup and word-level `anySetInRect`
 * broad-phase scan with zero jagged-array pointer chasing).
 */
internal class TopologyBitMask(
    val size: Int,
    val words: LongArray,
) {
    operator fun get(index: Int): Boolean =
        (words[index ushr 6] and (1L shl (index and 63))) != 0L

    fun toBooleanArray(): BooleanArray {
        if (size == 0) return NavigationTopologyMasks.EMPTY_BOOLEAN_ARRAY
        val out = BooleanArray(size)
        val wArr = words
        for (wIdx in wArr.indices) {
            var bits = wArr[wIdx]
            val base = wIdx shl 6
            while (bits != 0L) {
                val idx = base + java.lang.Long.numberOfTrailingZeros(bits)
                if (idx < size) out[idx] = true
                bits = bits and (bits - 1L)
            }
        }
        return out
    }

    /**
     * Zero-allocation broad-phase scan over `[firstColumn..lastColumn] × [firstRow..lastRow]`
     * directly over the flat `64`-bit [words] array in L1 cache.
     */
    fun anySetInRect(
        width: Int,
        firstColumn: Int,
        lastColumn: Int,
        firstRow: Int,
        lastRow: Int,
        predicate: IntCellPredicate,
    ): Boolean {
        if (firstColumn > lastColumn || firstRow > lastRow || size == 0) return false
        val wArr = words
        val area = (lastColumn.toLong() - firstColumn + 1L) * (lastRow.toLong() - firstRow + 1L)
        if (area <= 16L) {
            for (row in firstRow..lastRow) {
                val origin = row * width
                for (column in firstColumn..lastColumn) {
                    val idx = origin + column
                    if ((wArr[idx ushr 6] and (1L shl (idx and 63))) != 0L && predicate.test(column, row)) return true
                }
            }
            return false
        }
        for (row in firstRow..lastRow) {
            val origin = row * width
            val first = origin + firstColumn
            val last = origin + lastColumn
            val firstWord = first ushr 6
            val lastWord = last ushr 6
            for (word in firstWord..lastWord) {
                var bits = wArr[word]
                if (word == firstWord) bits = bits and (-1L shl (first and 63))
                if (word == lastWord) bits = bits and (-1L ushr (63 - (last and 63)))
                while (bits != 0L) {
                    val column = (word shl 6) + java.lang.Long.numberOfTrailingZeros(bits) - origin
                    if (predicate.test(column, row)) return true
                    bits = bits and (bits - 1L)
                }
            }
        }
        return false
    }

    class CowEditor(private val base: TopologyBitMask) {
        private var nextWords: LongArray? = null

        fun set(index: Int, value: Boolean): Boolean {
            val wIdx = index ushr 6
            val bit = 1L shl (index and 63)
            val curArr = nextWords ?: base.words
            val oldWord = curArr[wIdx]
            val newWord = if (value) (oldWord or bit) else (oldWord and bit.inv())
            if (newWord == oldWord) return false
            val target = nextWords ?: base.words.copyOf().also { nextWords = it }
            target[wIdx] = newWord
            return true
        }

        fun get(index: Int): Boolean {
            val curArr = nextWords ?: base.words
            return (curArr[index ushr 6] and (1L shl (index and 63))) != 0L
        }

        fun build(): TopologyBitMask {
            val mutated = nextWords ?: return base
            return TopologyBitMask(base.size, mutated)
        }

        val hasChanges: Boolean get() = nextWords != null
    }

    companion object {
        private val EMPTY_LONG_ARRAY = LongArray(0)
        val EMPTY: TopologyBitMask = TopologyBitMask(0, EMPTY_LONG_ARRAY)

        fun createEmpty(size: Int): TopologyBitMask {
            if (size <= 0) return EMPTY
            return TopologyBitMask(size, LongArray((size + 63) ushr 6))
        }

        fun fromBooleanArray(source: BooleanArray): TopologyBitMask {
            val total = source.size
            if (total == 0) return EMPTY
            val words = LongArray((total + 63) ushr 6)
            for (i in 0 until total) {
                if (source[i]) {
                    words[i ushr 6] = words[i ushr 6] or (1L shl (i and 63))
                }
            }
            return TopologyBitMask(total, words)
        }

        inline fun build(size: Int, predicate: (Int) -> Boolean): TopologyBitMask {
            if (size <= 0) return EMPTY
            val words = LongArray((size + 63) ushr 6)
            for (i in 0 until size) {
                if (predicate(i)) {
                    words[i ushr 6] = words[i ushr 6] or (1L shl (i and 63))
                }
            }
            return TopologyBitMask(size, words)
        }
    }
}

internal object NavigationTopologyMasks {
    const val MAX_GATE_SPAN_TILES: Int = 8
    val EMPTY_BOOLEAN_ARRAY: BooleanArray = BooleanArray(0)

    fun singleTilePinholeAxis(terrain: AuthorizedNavigationTerrain, col: Int, row: Int): Int {
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        if (col !in 0 until w || row !in 0 until h || terrain.isBlocked(col, row)) return 0
        val upB = row == 0 || terrain.isBlocked(col, row - 1)
        val downB = row == h - 1 || terrain.isBlocked(col, row + 1)
        val leftB = col == 0 || terrain.isBlocked(col - 1, row)
        val rightB = col == w - 1 || terrain.isBlocked(col + 1, row)
        if (upB && downB && !leftB && !rightB) return 1
        if (leftB && rightB && !upB && !downB) return 2
        return 0
    }

    fun isVerticallyBoundedThroat(terrain: AuthorizedNavigationTerrain, c: Int, r: Int): Boolean {
        val h = terrain.heightTiles
        var upDist = -1
        for (d in 1..MAX_GATE_SPAN_TILES) {
            val nr = r - d
            if (nr <= 0 || terrain.isBlocked(c, nr)) {
                if (nr > 0 && terrain.isBlocked(c, nr)) upDist = d
                break
            }
        }
        if (upDist < 0) return false
        var downDist = -1
        for (d in 1..MAX_GATE_SPAN_TILES) {
            val nr = r + d
            if (nr >= h - 1 || terrain.isBlocked(c, nr)) {
                if (nr < h - 1 && terrain.isBlocked(c, nr)) downDist = d
                break
            }
        }
        return downDist > 0 && (upDist + downDist - 1) <= MAX_GATE_SPAN_TILES
    }

    fun isHorizontallyBoundedThroat(terrain: AuthorizedNavigationTerrain, c: Int, r: Int): Boolean {
        val w = terrain.widthTiles
        var leftDist = -1
        for (d in 1..MAX_GATE_SPAN_TILES) {
            val nc = c - d
            if (nc <= 0 || terrain.isBlocked(nc, r)) {
                if (nc > 0 && terrain.isBlocked(nc, r)) leftDist = d
                break
            }
        }
        if (leftDist < 0) return false
        var rightDist = -1
        for (d in 1..MAX_GATE_SPAN_TILES) {
            val nc = c + d
            if (nc >= w - 1 || terrain.isBlocked(nc, r)) {
                if (nc < w - 1 && terrain.isBlocked(nc, r)) rightDist = d
                break
            }
        }
        return rightDist > 0 && (leftDist + rightDist - 1) <= MAX_GATE_SPAN_TILES
    }

    fun computeGateThroatBits(terrain: PlanningTerrain): TopologyBitMask {
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        return TopologyBitMask.build(w * h) { idx ->
            val c = idx % w
            val r = idx / w
            c in 1 until (w - 1) &&
                r in 1 until (h - 1) &&
                !terrain.isBlocked(c, r) &&
                (isVerticallyBoundedThroat(terrain, c, r) || isHorizontallyBoundedThroat(terrain, c, r))
        }
    }

    fun updateGateThroatBitsIncremental(
        terrain: PlanningTerrain,
        priorMask: TopologyBitMask,
        changedIndices: IntArray,
    ): TopologyBitMask {
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        val total = w * h
        if (priorMask.size != total || changedIndices.isEmpty()) return priorMask
        if (changedIndices.size * 32 >= total) return computeGateThroatBits(terrain)
        val editor = TopologyBitMask.CowEditor(priorMask)
        val span = MAX_GATE_SPAN_TILES
        for (idx in changedIndices) {
            val cc = idx % w
            val cr = idx / w
            if (cr in 1 until h - 1) {
                val cLo = maxOf(1, cc - span)
                val cHi = minOf(w - 2, cc + span)
                val base = cr * w
                for (c in cLo..cHi) {
                    val v = !terrain.isBlocked(c, cr) &&
                        (isVerticallyBoundedThroat(terrain, c, cr) || isHorizontallyBoundedThroat(terrain, c, cr))
                    editor.set(base + c, v)
                }
            }
            if (cc in 1 until w - 1) {
                val rLo = maxOf(1, cr - span)
                val rHi = minOf(h - 2, cr + span)
                for (r in rLo..rHi) {
                    val v = !terrain.isBlocked(cc, r) &&
                        (isVerticallyBoundedThroat(terrain, cc, r) || isHorizontallyBoundedThroat(terrain, cc, r))
                    editor.set(r * w + cc, v)
                }
            }
        }
        return editor.build()
    }

    fun computeWideYieldBits(
        terrain: PlanningTerrain,
        wideRings: Int,
        throat: TopologyBitMask,
    ): TopologyBitMask {
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        val cf = terrain.clearanceField()
        return TopologyBitMask.build(w * h) { idx ->
            val c = idx % w
            val r = idx / w
            if (c !in 1 until (w - 1) || r !in 1 until (h - 1)) {
                false
            } else {
                val rings = cf.clearanceRingsAt(idx)
                when {
                    rings == 0 -> false
                    rings in wideRings..(wideRings + 2) -> true
                    rings == 1 && throat[idx] && singleTilePinholeAxis(terrain, c, r) == 0 -> {
                        (c > 0 && cf.clearanceRingsAt(idx - 1) >= wideRings) ||
                            (c + 1 < w && cf.clearanceRingsAt(idx + 1) >= wideRings) ||
                            (r > 0 && cf.clearanceRingsAt(idx - w) >= wideRings) ||
                            (r + 1 < h && cf.clearanceRingsAt(idx + w) >= wideRings)
                    }
                    else -> false
                }
            }
        }
    }

    fun updateWideYieldBitsIncremental(
        terrain: PlanningTerrain,
        priorMask: TopologyBitMask,
        wideRings: Int,
        throat: TopologyBitMask,
        changedIndices: IntArray,
    ): TopologyBitMask {
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        val total = w * h
        if (priorMask.size != total || changedIndices.isEmpty()) return priorMask
        val halo = maxOf(wideRings + 3, MAX_GATE_SPAN_TILES + 1)
        val singleWindowArea = (2L * halo + 1L) * (2L * halo + 1L)
        if (changedIndices.size.toLong() * singleWindowArea >= total.toLong()) {
            return computeWideYieldBits(terrain, wideRings, throat)
        }
        val editor = TopologyBitMask.CowEditor(priorMask)
        val cf = terrain.clearanceField()

        fun refreshWindow(rLo: Int, rHi: Int, cLo: Int, cHi: Int) {
            for (r in rLo..rHi) {
                val base = r * w
                for (c in cLo..cHi) {
                    val idx = base + c
                    val rings = cf.clearanceRingsAt(idx)
                    var v = false
                    if (rings > 0 && rings in wideRings..(wideRings + 2)) {
                        v = true
                    } else if (rings == 1 && throat[idx] && singleTilePinholeAxis(terrain, c, r) == 0) {
                        v = (c > 0 && cf.clearanceRingsAt(idx - 1) >= wideRings) ||
                            (c + 1 < w && cf.clearanceRingsAt(idx + 1) >= wideRings) ||
                            (r > 0 && cf.clearanceRingsAt(idx - w) >= wideRings) ||
                            (r + 1 < h && cf.clearanceRingsAt(idx + w) >= wideRings)
                    }
                    editor.set(idx, v)
                }
            }
        }

        if (changedIndices.size > 1) {
            var minC = w
            var maxC = -1
            var minR = h
            var maxR = -1
            for (changedIdx in changedIndices) {
                val cc = changedIdx % w
                val cr = changedIdx / w
                if (cc < minC) minC = cc
                if (cc > maxC) maxC = cc
                if (cr < minR) minR = cr
                if (cr > maxR) maxR = cr
            }
            val rLo = maxOf(1, minR - halo)
            val rHi = minOf(h - 2, maxR + halo)
            val cLo = maxOf(1, minC - halo)
            val cHi = minOf(w - 2, maxC + halo)
            if (rLo <= rHi && cLo <= cHi) {
                val bboxArea = (rHi - rLo + 1L) * (cHi - cLo + 1L)
                if (bboxArea <= changedIndices.size.toLong() * singleWindowArea) {
                    refreshWindow(rLo, rHi, cLo, cHi)
                    return editor.build()
                }
            }
        }

        for (changedIdx in changedIndices) {
            val cc = changedIdx % w
            val cr = changedIdx / w
            val rLo = maxOf(1, cr - halo)
            val rHi = minOf(h - 2, cr + halo)
            val cLo = maxOf(1, cc - halo)
            val cHi = minOf(w - 2, cc + halo)
            if (rLo <= rHi && cLo <= cHi) {
                refreshWindow(rLo, rHi, cLo, cHi)
            }
        }
        return editor.build()
    }
}
