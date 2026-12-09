package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.floor
import kotlin.math.hypot

/**
 * Shared exact geometric rules and 2x2-quad corridor topology helpers for `PlanningTerrain`
 * (`ARC-005` G1/G3). Single source of truth shared by `ClearPathSearch`, `RangePathSearch`,
 * and `TacticalTaskDriver` so clearance-ring thresholds never drift across callers.
 */
internal object WideCorridorTopology {

    /**
     * Strict zero-false-negative Chebyshev `minRings` lower bound for a unit with continuous
     * half-width [corridorHalfWidth] on a grid of tile size `(tileWidth, tileHeight)`.
     *
     * Any cell with `clearanceRings <= k - 1` has Euclidean distance at most
     * `(k - 1) * hypot(tileWidth, tileHeight)` from its nearest blocked corner (attained along
     * 45-degree diagonal corridors), so `k >= 2` is strictly necessary only when
     * `corridorHalfWidth > (k - 1) * tileDiag`.
     */
    fun safeStrictRingsForHalfWidth(
        tileWidth: Int,
        tileHeight: Int,
        isSubdivided: Boolean,
        corridorHalfWidth: Double,
    ): Int {
        if (isSubdivided || corridorHalfWidth <= 0.0) return 1
        val tileDiag = hypot(tileWidth.toDouble(), tileHeight.toDouble())
        if (corridorHalfWidth <= tileDiag + 1e-6) return 1
        return (floor((corridorHalfWidth - 1e-6) / tileDiag).toInt() + 1).coerceAtLeast(2)
    }

    /**
     * True when [corridorHalfWidth] is strictly wider than a single base tile (`2 * halfWidth > maxTile`)
     * yet below the strict `k = 2` Euclidean diagonal threshold (`safeStrictRingsForHalfWidth == 1`).
     * Every continuous path of such a unit must traverse cells belonging to at least one 2x2 clear quad.
     */
    fun usesTwoByTwoForHalfWidth(
        tileWidth: Int,
        tileHeight: Int,
        isSubdivided: Boolean,
        corridorHalfWidth: Double,
    ): Boolean {
        if (isSubdivided || corridorHalfWidth <= 0.0) return false
        if (safeStrictRingsForHalfWidth(tileWidth, tileHeight, isSubdivided = false, corridorHalfWidth) >= 2) {
            return false
        }
        val maxTile = maxOf(tileWidth, tileHeight).toDouble()
        return 2.0 * corridorHalfWidth > maxTile + 1e-6
    }

    fun buildTwoByTwoComponentTable(
        width: Int,
        height: Int,
        blockedBits: TopologyBitMask,
    ): TerrainClearanceField.ComponentTable {
        val total = width * height
        val mask = BooleanArray(total)
        for (r in 0 until height - 1) {
            val r0 = r * width
            val r1 = (r + 1) * width
            for (c in 0 until width - 1) {
                if (!blockedBits[r0 + c] && !blockedBits[r0 + c + 1] &&
                    !blockedBits[r1 + c] && !blockedBits[r1 + c + 1]
                ) {
                    mask[r0 + c] = true
                    mask[r0 + c + 1] = true
                    mask[r1 + c] = true
                    mask[r1 + c + 1] = true
                }
            }
        }
        val chunkCount = (total + 1023) ushr 10
        val compChunks = Array(chunkCount) { cIdx ->
            val start = cIdx shl 10
            IntArray(minOf(1024, total - start))
        }
        val queue = IntArray(total)
        var minSeed = IntArray(16)
        var bounds = IntArray(64)
        var nextId = 0
        for (start in 0 until total) {
            if (!mask[start] || compChunks[start ushr 10][start and 1023] != 0) continue
            val id = ++nextId
            if (id >= minSeed.size) {
                val nextCap = minSeed.size shl 1
                minSeed = minSeed.copyOf(nextCap)
                bounds = bounds.copyOf(nextCap * 4)
            }
            minSeed[id] = start
            var minCol = start % width
            var maxCol = minCol
            var minRow = start / width
            var maxRow = minRow
            compChunks[start ushr 10][start and 1023] = id
            var head = 0
            var tail = 0
            queue[tail++] = start
            while (head < tail) {
                val cur = queue[head++]
                val cx = cur % width
                val cy = cur / width
                if (cx < minCol) minCol = cx else if (cx > maxCol) maxCol = cx
                if (cy < minRow) minRow = cy else if (cy > maxRow) maxRow = cy
                if (cy > 0) {
                    val ni = cur - width
                    if (mask[ni] && compChunks[ni ushr 10][ni and 1023] == 0) {
                        compChunks[ni ushr 10][ni and 1023] = id; queue[tail++] = ni
                    }
                }
                if (cx > 0) {
                    val ni = cur - 1
                    if (mask[ni] && compChunks[ni ushr 10][ni and 1023] == 0) {
                        compChunks[ni ushr 10][ni and 1023] = id; queue[tail++] = ni
                    }
                }
                if (cx + 1 < width) {
                    val ni = cur + 1
                    if (mask[ni] && compChunks[ni ushr 10][ni and 1023] == 0) {
                        compChunks[ni ushr 10][ni and 1023] = id; queue[tail++] = ni
                    }
                }
                if (cy + 1 < height) {
                    val ni = cur + width
                    if (mask[ni] && compChunks[ni ushr 10][ni and 1023] == 0) {
                        compChunks[ni ushr 10][ni and 1023] = id; queue[tail++] = ni
                    }
                }
            }
            val bOff = id shl 2
            bounds[bOff] = minCol
            bounds[bOff + 1] = maxCol
            bounds[bOff + 2] = minRow
            bounds[bOff + 3] = maxRow
        }
        return TerrainClearanceField.ComponentTable(
            chunks = compChunks,
            maxId = nextId,
            minSeed = minSeed.copyOf(nextId + 1),
            bounds = bounds.copyOf((nextId + 1) * 4),
        )
    }

    fun boundsMinDistSq(
        table: TerrainClearanceField.ComponentTable,
        compId: Int,
        baseWidth: Int,
        baseHeight: Int,
        tileWidth: Int,
        tileHeight: Int,
        subdivision: Int,
        target: Position,
        padTiles: Int,
    ): Double {
        val bOff = compId shl 2
        val baseTw = tileWidth * subdivision.toDouble()
        val baseTh = tileHeight * subdivision.toDouble()
        val minX = ((table.bounds[bOff] - padTiles).coerceAtLeast(0)) * baseTw
        val maxX = ((table.bounds[bOff + 1] + 1 + padTiles).coerceAtMost(baseWidth)) * baseTw
        val minY = ((table.bounds[bOff + 2] - padTiles).coerceAtLeast(0)) * baseTh
        val maxY = ((table.bounds[bOff + 3] + 1 + padTiles).coerceAtMost(baseHeight)) * baseTh
        val dx = when {
            target.x < minX -> minX - target.x
            target.x > maxX -> target.x - maxX
            else -> 0.0
        }
        val dy = when {
            target.y < minY -> minY - target.y
            target.y > maxY -> target.y - maxY
            else -> 0.0
        }
        return dx * dx + dy * dy
    }

    fun boundsColsRows(
        table: TerrainClearanceField.ComponentTable,
        compId: Int,
        baseWidth: Int,
        baseHeight: Int,
        widthTiles: Int,
        heightTiles: Int,
        subdivision: Int,
        padTiles: Int,
    ): IntArray {
        val bOff = compId shl 2
        val minC = ((table.bounds[bOff] - padTiles).coerceAtLeast(0)) * subdivision
        val maxC = (((table.bounds[bOff + 1] + 1 + padTiles).coerceAtMost(baseWidth)) * subdivision - 1)
            .coerceIn(0, widthTiles - 1)
        val minR = ((table.bounds[bOff + 2] - padTiles).coerceAtLeast(0)) * subdivision
        val maxR = (((table.bounds[bOff + 3] + 1 + padTiles).coerceAtMost(baseHeight)) * subdivision - 1)
            .coerceIn(0, heightTiles - 1)
        return intArrayOf(minC, maxC, minR, maxR)
    }
}
