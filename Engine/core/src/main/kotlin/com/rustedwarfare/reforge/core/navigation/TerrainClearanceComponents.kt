package com.rustedwarfare.reforge.core.navigation

import kotlin.math.max
import kotlin.math.min

/**
 * 4-connected component labeling, incremental drop carry-forward, and fog-border AABB queries
 * extracted from [TerrainClearanceField].
 */
internal object TerrainClearanceComponents {
    @PublishedApi
    internal val ORTHO_DX = intArrayOf(0, 1, 0, -1)
    @PublishedApi
    internal val ORTHO_DY = intArrayOf(-1, 0, 1, 0)

    fun collectThresholdCandidates(
        width: Int,
        height: Int,
        changedIndices: IntArray,
        halo: Int,
        scratch: TerrainClearanceField.Companion.BrushfireScratch,
    ): Int {
        val total = width * height
        scratch.ensureStampBudget(total, requiredStamps = 4)
        val stamp = scratch.nextStampUnchecked()
        val marks = scratch.markStamp
        var count = 0
        for (center in changedIndices) {
            val cx = center % width
            val cy = center / width
            val rLo = max(0, cy - halo)
            val rHi = min(height - 1, cy + halo)
            val cLo = max(0, cx - halo)
            val cHi = min(width - 1, cx + halo)
            for (r in rLo..rHi) {
                val base = r * width
                for (c in cLo..cHi) {
                    val idx = base + c
                    if (marks[idx] != stamp) {
                        marks[idx] = stamp
                        if (count >= TerrainClearanceField.MAX_COMPONENT_INCREMENTAL_DELTA) return -1
                        scratch.ensureCandCapacity(count + 1)
                        scratch.candBuf[count++] = idx
                    }
                }
            }
        }
        return count
    }

    inline fun tryUpdateComponentsOnThresholdDrop(
        width: Int,
        height: Int,
        prior: TerrainClearanceField.ComponentTable,
        candidateIndices: IntArray,
        candidateCount: Int,
        isNowPassable: (Int) -> Boolean,
    ): TerrainClearanceField.ComponentTable? {
        if (candidateCount == 0) return prior
        val total = width * height
        val scratch = TerrainClearanceField.scratchPool.get()
        scratch.ensureStampBudget(total, requiredStamps = 2 * TerrainClearanceField.MAX_COMPONENT_INCREMENTAL_DELTA + 8)
        val dropStamp = scratch.nextStampUnchecked()
        val marks = scratch.markStamp
        val dropped = scratch.clusterBuf
        var droppedCount = 0

        for (i in 0 until candidateCount) {
            val idx = candidateIndices[i]
            if (marks[idx] == dropStamp) continue
            val wasPassable = prior.get(idx) != 0
            val nowPassable = isNowPassable(idx)
            if (wasPassable == nowPassable) continue
            if (nowPassable) return null
            val oldComp = prior.get(idx)
            if (idx == prior.minSeed[oldComp]) return null
            if (droppedCount >= dropped.size) return null
            marks[idx] = dropStamp
            dropped[droppedCount++] = idx
        }
        if (droppedCount == 0) return prior

        val visitedDropStamp = scratch.nextStampUnchecked()
        for (i in 0 until droppedCount) {
            val startDrop = dropped[i]
            if (marks[startDrop] != dropStamp) continue
            marks[startDrop] = visitedDropStamp
            var qHead = 0
            var qTail = 0
            scratch.queue[qTail++] = startDrop
            var nbCount = 0
            val nbStamp = scratch.nextStampUnchecked()

            while (qHead < qTail) {
                val u = scratch.queue[qHead++]
                val ux = u % width
                val uy = u / width
                for (dir in 0 until 4) {
                    val nx = ux + ORTHO_DX[dir]
                    val ny = uy + ORTHO_DY[dir]
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val ni = ny * width + nx
                    val m = marks[ni]
                    if (m == dropStamp) {
                        marks[ni] = visitedDropStamp
                        scratch.queue[qTail++] = ni
                    } else if (m != visitedDropStamp && m != nbStamp && isNowPassable(ni)) {
                        if (nbCount >= scratch.neighborBuf.size) return null
                        marks[ni] = nbStamp
                        scratch.neighborBuf[nbCount++] = ni
                    }
                }
            }

            if (nbCount >= 2 && !areSurvivingNeighborsConnected(width, height, scratch, nbCount, nbStamp, isNowPassable)) {
                return null
            }
        }

        val nextCompChunks = prior.chunks.clone()
        var staged = 0
        // The neighbor queue is no longer needed after the connectivity test.
        scratch.ensureQueueCapacity(droppedCount)
        for (i in 0 until droppedCount) {
            val u = dropped[i]
            val cIdx = u ushr TerrainClearanceField.CHUNK_SHIFT
            val old = prior.chunks[cIdx]
            if (nextCompChunks[cIdx] === old) {
                nextCompChunks[cIdx] = scratch.stageIds(staged, old.size, old)
                scratch.queue[staged++] = cIdx
            }
            nextCompChunks[cIdx][u and TerrainClearanceField.CHUNK_MASK] = 0
        }
        for (i in 0 until staged) {
            val index = scratch.queue[i]
            nextCompChunks[index] = scratch.sealIds(i, nextCompChunks[index])
        }
        return TerrainClearanceField.ComponentTable(
            chunks = nextCompChunks,
            maxId = prior.maxId,
            minSeed = prior.minSeed,
            bounds = prior.bounds,
            toBase = prior.toBase,
        )
    }

    @PublishedApi
    internal inline fun areSurvivingNeighborsConnected(
        width: Int,
        height: Int,
        scratch: TerrainClearanceField.Companion.BrushfireScratch,
        nbCount: Int,
        nbStamp: Int,
        isNowPassable: (Int) -> Boolean,
    ): Boolean {
        val marks = scratch.markStamp
        val bfsStamp = scratch.nextStampUnchecked()
        val root = scratch.neighborBuf[0]
        var remainingTargets = nbCount - 1
        marks[root] = bfsStamp
        var bHead = 0
        var bTail = 0
        scratch.queue[bTail++] = root
        while (bHead < bTail && remainingTargets > 0) {
            if (bTail >= TerrainClearanceField.LOCAL_CONNECTIVITY_BFS_LIMIT) return false
            val cur = scratch.queue[bHead++]
            val cx = cur % width
            val cy = cur / width
            for (dir in 0 until 4) {
                val nx = cx + ORTHO_DX[dir]
                val ny = cy + ORTHO_DY[dir]
                if (nx !in 0 until width || ny !in 0 until height) continue
                val ni = ny * width + nx
                val prevMark = marks[ni]
                if (prevMark == bfsStamp || !isNowPassable(ni)) continue
                if (prevMark == nbStamp) {
                    remainingTargets--
                    if (remainingTargets == 0) break
                }
                marks[ni] = bfsStamp
                scratch.ensureQueueCapacity(bTail + 1)
                scratch.queue[bTail++] = ni
            }
        }
        return remainingTargets == 0
    }

    fun computeComponents(
        width: Int,
        height: Int,
        clearanceChunks: Array<ShortArray>,
        minRings: Int,
        baseComponents: TerrainClearanceField.ComponentTable? = null,
    ): TerrainClearanceField.ComponentTable {
        val n = width * height
        val chunkCount = (n + TerrainClearanceField.CHUNK_SIZE - 1) ushr TerrainClearanceField.CHUNK_SHIFT
        val scratch = TerrainClearanceField.scratchPool.get()
        val compChunks = Array(chunkCount) { cIdx ->
            val start = cIdx shl TerrainClearanceField.CHUNK_SHIFT
            scratch.stageIds(cIdx, min(n - start, TerrainClearanceField.CHUNK_SIZE))
        }
        scratch.ensureQueueCapacity(n)
        val queue = scratch.queue

        var minSeed = IntArray(16)
        var bounds = IntArray(64)
        var toBase = if (baseComponents != null) IntArray(16) else null
        var nextId = 0

        for (start in 0 until n) {
            val scIdx = start ushr TerrainClearanceField.CHUNK_SHIFT
            val sOff = start and TerrainClearanceField.CHUNK_MASK
            if (compChunks[scIdx][sOff] != 0 ||
                (clearanceChunks[scIdx][sOff].toInt() and 0xFFFF) < minRings
            ) continue

            val id = ++nextId
            if (id >= minSeed.size) {
                val nextCap = minSeed.size shl 1
                minSeed = minSeed.copyOf(nextCap)
                bounds = bounds.copyOf(nextCap * 4)
            }
            minSeed[id] = start
            if (toBase != null && baseComponents != null) {
                if (id >= toBase.size) toBase = toBase.copyOf(toBase.size shl 1)
                toBase[id] = baseComponents.get(start)
            }
            val startX = start % width
            val startY = start / width
            var minCol = startX
            var maxCol = startX
            var minRow = startY
            var maxRow = startY

            compChunks[scIdx][sOff] = id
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
                    val nc = ni ushr TerrainClearanceField.CHUNK_SHIFT
                    val no = ni and TerrainClearanceField.CHUNK_MASK
                    if (compChunks[nc][no] == 0 && (clearanceChunks[nc][no].toInt() and 0xFFFF) >= minRings) {
                        compChunks[nc][no] = id; queue[tail++] = ni
                    }
                }
                if (cx > 0) {
                    val ni = cur - 1
                    val nc = ni ushr TerrainClearanceField.CHUNK_SHIFT
                    val no = ni and TerrainClearanceField.CHUNK_MASK
                    if (compChunks[nc][no] == 0 && (clearanceChunks[nc][no].toInt() and 0xFFFF) >= minRings) {
                        compChunks[nc][no] = id; queue[tail++] = ni
                    }
                }
                if (cx + 1 < width) {
                    val ni = cur + 1
                    val nc = ni ushr TerrainClearanceField.CHUNK_SHIFT
                    val no = ni and TerrainClearanceField.CHUNK_MASK
                    if (compChunks[nc][no] == 0 && (clearanceChunks[nc][no].toInt() and 0xFFFF) >= minRings) {
                        compChunks[nc][no] = id; queue[tail++] = ni
                    }
                }
                if (cy + 1 < height) {
                    val ni = cur + width
                    val nc = ni ushr TerrainClearanceField.CHUNK_SHIFT
                    val no = ni and TerrainClearanceField.CHUNK_MASK
                    if (compChunks[nc][no] == 0 && (clearanceChunks[nc][no].toInt() and 0xFFFF) >= minRings) {
                        compChunks[nc][no] = id; queue[tail++] = ni
                    }
                }
            }
            val bOff = id shl 2
            bounds[bOff] = minCol
            bounds[bOff + 1] = maxCol
            bounds[bOff + 2] = minRow
            bounds[bOff + 3] = maxRow
        }
        for (i in compChunks.indices) compChunks[i] = scratch.sealIds(i, compChunks[i])
        return TerrainClearanceField.ComponentTable(
            chunks = compChunks,
            maxId = nextId,
            minSeed = minSeed.copyOf(nextId + 1),
            bounds = bounds.copyOf((nextId + 1) * 4),
            toBase = toBase?.copyOf(nextId + 1),
        )
    }

    fun computeSingleComponentTouchesUnknown(
        width: Int,
        height: Int,
        comp: TerrainClearanceField.ComponentTable,
        targetId: Int,
        fog: FogKnowledgeState,
    ): Boolean {
        val bOff = targetId shl 2
        val rLo = max(0, comp.bounds[bOff + 2] - 1)
        val rHi = min(height - 1, comp.bounds[bOff + 3] + 1)
        val cLo = max(0, comp.bounds[bOff] - 1)
        val cHi = min(width - 1, comp.bounds[bOff + 1] + 1)
        for (y in rLo..rHi) {
            val rowOff = y * width
            for (x in cLo..cHi) {
                if (!fog.isUnknownBaseCell(x, y)) continue
                val idx = rowOff + x
                if (comp.get(idx) == targetId) return true
                if (y > 0 && comp.get(idx - width) == targetId) return true
                if (x > 0 && comp.get(idx - 1) == targetId) return true
                if (x + 1 < width && comp.get(idx + 1) == targetId) return true
                if (y + 1 < height && comp.get(idx + width) == targetId) return true
            }
        }
        return false
    }
}
