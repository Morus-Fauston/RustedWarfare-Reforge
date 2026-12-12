package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.WorldHandle

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt


/**
 * One-shot local reverse-BFS topological classifier around a group click point (Cul-de-sac Stage A, ENG-P017-007).
 *
 * Built at most once per `(SharedLandingSites, PlanningTerrain)` in O(localWindow) (~<= 0.05 ms) and cached
 * immutably so 60Hz ticks query `(isInterior, topologicalDepth, isInMouthBand)` in pure O(1) with zero
 * allocation and zero rollback cost:
 * - Detects confined blind/narrow-mouth pockets by checking lateral wall confinement along expanding BFS shells
 *   from the click cell outward until the wavefront breaks into an unconfined exterior domain;
 * - Tags interior cells (`isInterior = true`) with `topologicalDepth` strictly increasing toward the back wall
 *   (deepest-first fill) and exterior cells (`isInterior = false`) with topological distance from the mouth
 *   (outer wings farther from the mouth fill cleanly while keeping mouth approach open until interior saturates).
 */
internal class PocketTopology private constructor(
    val terrain: PlanningTerrain,
    val minCol: Int,
    val minRow: Int,
    val localW: Int,
    val localH: Int,
    val hasPocket: Boolean,
    val mouthShellDist: Int,
    val interiorCellCount: Int,
    val mouthCenter: Position,
    private val topoDist: IntArray,
    private val interiorMask: BooleanArray,
    private val depthArr: IntArray,
    private val mouthBandMask: BooleanArray,
) {
    private fun localIndex(pos: Position): Int {
        val c = floor(pos.x / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1) - minCol
        val r = floor(pos.y / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1) - minRow
        if (c !in 0 until localW || r !in 0 until localH) return -1
        return r * localW + c
    }

    fun withUpdatedTerrain(nextTerrain: PlanningTerrain): PocketTopology = PocketTopology(
        terrain = nextTerrain,
        minCol = minCol,
        minRow = minRow,
        localW = localW,
        localH = localH,
        hasPocket = hasPocket,
        mouthShellDist = mouthShellDist,
        interiorCellCount = interiorCellCount,
        mouthCenter = mouthCenter,
        topoDist = topoDist,
        interiorMask = interiorMask,
        depthArr = depthArr,
        mouthBandMask = mouthBandMask,
    )

    fun touchesLocalWindow(changedCells: IntArray, widthTiles: Int): Boolean {
        val maxCol = minCol + localW - 1
        val maxRow = minRow + localH - 1
        val pad = MAX_CONFINED_SPAN_TILES
        for (idx in changedCells) {
            val c = idx % widthTiles
            val r = idx / widthTiles
            if (c in (minCol - pad)..(maxCol + pad) && r in (minRow - pad)..(maxRow + pad)) {
                return true
            }
        }
        return false
    }

    fun isReachable(pos: Position): Boolean {
        val idx = localIndex(pos)
        return idx >= 0 && topoDist[idx] >= 0
    }

    fun isInteriorAt(pos: Position): Boolean {
        if (!hasPocket) return false
        val idx = localIndex(pos)
        return idx >= 0 && interiorMask[idx]
    }

    fun isInMouthBand(pos: Position): Boolean {
        if (!hasPocket) return false
        val idx = localIndex(pos)
        return idx >= 0 && mouthBandMask[idx]
    }

    fun topologicalDepthAt(pos: Position): Int {
        val idx = localIndex(pos)
        return if (idx >= 0) depthArr[idx] else Int.MIN_VALUE
    }

    fun bfsStepsFromClick(pos: Position): Int {
        val idx = localIndex(pos)
        return if (idx >= 0) topoDist[idx] else -1
    }

    fun estimatedInteriorCapacity(unitRadius: Double): Int {
        if (!hasPocket || interiorCellCount <= 0) return 0
        val tileArea = terrain.tileWidth.toDouble() * terrain.tileHeight.toDouble()
        // Account for finite-corridor wall margins + contact-buffer packing density (~0.55-0.60 packing factor)
        val effectiveSide = 2.35 * unitRadius + 2.0
        val unitFootprint = max(25.0, effectiveSide * effectiveSide)
        return max(1, floor((interiorCellCount * tileArea) / unitFootprint).toInt())
    }

    companion object {
        private const val MAX_LOCAL_RADIUS_TILES = 24
        private const val MAX_CONFINED_SPAN_TILES = 6
        private val ORTHO_DC = intArrayOf(1, -1, 0, 0)
        private val ORTHO_DR = intArrayOf(0, 0, 1, -1)

        fun analyze(terrain: PlanningTerrain, click: Position, groupSize: Int): PocketTopology {
            val w = terrain.widthTiles
            val h = terrain.heightTiles
            val rawCol = floor(click.x / terrain.tileWidth).toInt().coerceIn(0, w - 1)
            val rawRow = floor(click.y / terrain.tileHeight).toInt().coerceIn(0, h - 1)
            val radius = min(MAX_LOCAL_RADIUS_TILES, max(10, ceil(sqrt(groupSize.toDouble()) * 1.8).toInt() + 4))
            val minC = max(0, rawCol - radius)
            val maxC = min(w - 1, rawCol + radius)
            val minR = max(0, rawRow - radius)
            val maxR = min(h - 1, rawRow + radius)
            val lw = maxC - minC + 1
            val lh = maxR - minR + 1
            val total = lw * lh

            val dist = IntArray(total) { -1 }
            val interior = BooleanArray(total)
            val depth = IntArray(total) { Int.MIN_VALUE }
            val mouthBand = BooleanArray(total)

            // Resolve seed cell (click cell or nearest passable cell inside window)
            var seedC = rawCol
            var seedR = rawRow
            if (terrain.isBlocked(seedC, seedR)) {
                var bestD2 = Int.MAX_VALUE
                var found = false
                for (r in minR..maxR) {
                    for (c in minC..maxC) {
                        if (terrain.isBlocked(c, r)) continue
                        val dc = c - rawCol
                        val dr = r - rawRow
                        val d2 = dc * dc + dr * dr
                        if (d2 < bestD2) {
                            bestD2 = d2
                            seedC = c
                            seedR = r
                            found = true
                        }
                    }
                }
                if (!found) {
                    return PocketTopology(
                        terrain, minC, minR, lw, lh, false, -1, 0, click,
                        dist, interior, depth, mouthBand,
                    )
                }
            }

            fun blockedGlobal(c: Int, r: Int): Boolean =
                c !in 0 until w || r !in 0 until h || terrain.isBlocked(c, r)

            fun isConfinedCell(c: Int, r: Int): Boolean {
                var left = 0
                var leftWall = false
                while (left < MAX_CONFINED_SPAN_TILES) {
                    if (blockedGlobal(c - left - 1, r)) { leftWall = true; break }
                    left++
                }
                var right = 0
                var rightWall = false
                while (right < MAX_CONFINED_SPAN_TILES) {
                    if (blockedGlobal(c + right + 1, r)) { rightWall = true; break }
                    right++
                }
                if (leftWall && rightWall && left + 1 + right <= MAX_CONFINED_SPAN_TILES) return true

                var up = 0
                var upWall = false
                while (up < MAX_CONFINED_SPAN_TILES) {
                    if (blockedGlobal(c, r - up - 1)) { upWall = true; break }
                    up++
                }
                var down = 0
                var downWall = false
                while (down < MAX_CONFINED_SPAN_TILES) {
                    if (blockedGlobal(c, r + down + 1)) { downWall = true; break }
                    down++
                }
                return upWall && downWall && up + 1 + down <= MAX_CONFINED_SPAN_TILES
            }

            // One-shot bounded local BFS from seed cell
            val queue = IntArray(total)
            var head = 0
            var tail = 0
            val seedLocal = (seedR - minR) * lw + (seedC - minC)
            dist[seedLocal] = 0
            queue[tail++] = seedLocal
            var maxShell = 0

            while (head < tail) {
                val cur = queue[head++]
                val cd = dist[cur]
                if (cd > maxShell) maxShell = cd
                val lc = cur % lw
                val lr = cur / lw
                val gc = minC + lc
                val gr = minR + lr
                for (d in 0 until 4) {
                    val nlc = lc + ORTHO_DC[d]
                    val nlr = lr + ORTHO_DR[d]
                    if (nlc !in 0 until lw || nlr !in 0 until lh) continue
                    val nIdx = nlr * lw + nlc
                    if (dist[nIdx] >= 0) continue
                    if (terrain.isBlocked(minC + nlc, minR + nlr)) continue
                    dist[nIdx] = cd + 1
                    queue[tail++] = nIdx
                }
            }

            // Classify per-shell confinement vs open exterior expansion
            val shellTotal = IntArray(maxShell + 1)
            val shellOpen = IntArray(maxShell + 1)
            val confinedMask = BooleanArray(total)
            for (i in 0 until tail) {
                val idx = queue[i]
                val d = dist[idx]
                val gc = minC + (idx % lw)
                val gr = minR + (idx / lw)
                shellTotal[d]++
                val conf = isConfinedCell(gc, gr)
                confinedMask[idx] = conf
                if (!conf) shellOpen[d]++
            }

            val seedConfined = confinedMask[seedLocal]
            var mouthDist = -1
            if (seedConfined) {
                // Find the first shell where the BFS wave exits the confined pocket into unconfined exterior space
                for (d in 1..maxShell) {
                    if (shellOpen[d] > 0) {
                        // Verify exterior truly expands (at least one later shell has broader open width)
                        val laterOpen = (d..min(maxShell, d + 3)).maxOfOrNull { shellOpen[it] } ?: 0
                        if (laterOpen >= 3) {
                            mouthDist = d
                            break
                        }
                    }
                }
            }

            if (mouthDist <= 0) {
                // Ordinary open ground or blind closed corridor without an exterior opening
                for (i in 0 until tail) {
                    val idx = queue[i]
                    depth[idx] = -dist[idx]
                }
                return PocketTopology(
                    terrain, minC, minR, lw, lh, false, -1, 0, click,
                    dist, interior, depth, mouthBand,
                )
            }

            var interiorCount = 0
            var mouthSumX = 0.0
            var mouthSumY = 0.0
            var mouthCount = 0
            for (i in 0 until tail) {
                val idx = queue[i]
                val d = dist[idx]
                val gc = minC + (idx % lw)
                val gr = minR + (idx / lw)
                val isInt = confinedMask[idx] && d < mouthDist
                interior[idx] = isInt
                if (isInt) {
                    interiorCount++
                    // Deeper inside the pocket (smaller BFS distance from back click, or larger distance from mouth) => higher depth
                    depth[idx] = mouthDist - d
                } else {
                    // Exterior overflow: cells farther from the mouth get higher rank than immediate mouth entrance
                    depth[idx] = -(d - mouthDist + 1)
                }
                if (d in (mouthDist - 1)..(mouthDist + 1)) {
                    mouthBand[idx] = true
                    if (d == mouthDist) {
                        mouthSumX += (gc + 0.5) * terrain.tileWidth
                        mouthSumY += (gr + 0.5) * terrain.tileHeight
                        mouthCount++
                    }
                }
            }

            val mouthPos = if (mouthCount > 0) Position(mouthSumX / mouthCount, mouthSumY / mouthCount) else click
            return PocketTopology(
                terrain, minC, minR, lw, lh,
                hasPocket = interiorCount >= 4,
                mouthShellDist = mouthDist,
                interiorCellCount = interiorCount,
                mouthCenter = mouthPos,
                topoDist = dist,
                interiorMask = interior,
                depthArr = depth,
                mouthBandMask = mouthBand,
            )
        }
    }
}

