package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.tactics.approach

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt


internal fun ChunkedFlowFieldAdapter.resolveSeedCell(field: ChunkedField): Pair<Int, Int>? {
    val w = field.width
    val h = field.height
    val cf = field.terrain.clearanceField()
    val goalCol = field.key.goalCol
    val goalRow = field.key.goalRow
    val req = field.requiredRings
    val srcComp = field.key.sourceComponentId
    val goalPassable = cf.clearanceRings(goalCol, goalRow) >= req
    if (goalPassable && (srcComp == 0 || cf.componentId(goalCol, goalRow, req) == srcComp)) {
        return goalCol to goalRow
    }
    // Guardrail 3 (SPEC §4.3.3): When `srcComp != 0` lies inside a known-enclosed island with zero
    // unexplored fog boundary gaps and the group click targets unexplored black fog, return `null`
    // (unseeded completed field) so `pendingFlowStart` / `isUnreachableInCompletedField` immediately
    // emits `path-unreachable` instead of coast-rushing toward the nearest shoreline.
    if (srcComp != 0 && field.terrain.isUnknownCell(goalCol, goalRow) &&
        !cf.bandComponentTouchesUnknown(req, srcComp, field.terrain.fogState)
    ) {
        return null
    }
    var bestDistSq = Double.POSITIVE_INFINITY
    var bestCol = -1
    var bestRow = -1
    for (r in 0 until h) {
        val base = r * w
        val wy = (r + 0.5) * field.tileHeight
        val dy = wy - field.goalWorld.y
        val dy2 = dy * dy
        if (dy2 > bestDistSq) continue
        for (c in 0 until w) {
            val idx = base + c
            if (cf.clearanceRingsAt(idx) < req) continue
            if (srcComp != 0 && cf.componentId(c, r, req) != srcComp) continue
            val wx = (c + 0.5) * field.tileWidth
            val dx = wx - field.goalWorld.x
            val d2 = dx * dx + dy2
            if (d2 < bestDistSq) {
                bestDistSq = d2
                bestCol = c
                bestRow = r
            }
        }
    }
    return if (bestCol >= 0) bestCol to bestRow else null
}

internal fun ChunkedFlowFieldAdapter.seedGoalCells(field: ChunkedField, intoShadow: Boolean) {
    val w = field.width
    val costArr = if (intoShadow) field.shadowCost else field.cost

    fun seed(idx: Int, c: Float) {
        if (c < costArr[idx]) {
            costArr[idx] = c
            if (intoShadow) field.pushShadowHeap(idx, c) else field.pushHeap(idx, c)
        }
    }

    val resolved = resolveSeedCell(field) ?: run {
        if (intoShadow) {
            commitShadowSwap(field)
        } else {
            field.liveValid = true
            field.completed = true
        }
        return
    }
    val (seedCol, seedRow) = resolved
    if (seedCol == field.key.goalCol && seedRow == field.key.goalRow) {
        field.effectiveGoalWorld = field.goalWorld
        field.goalWasNearestFallback = false
        seed(seedRow * w + seedCol, 0f)
        return
    }

    // Seed ONLY the single unique nearest-reachable cell matching effectiveGoalWorld so all
    // units converge cleanly around one consistent boundary target instead of splitting across
    // equidistant rock corners.
    field.effectiveGoalWorld = Position((seedCol + 0.5) * field.tileWidth, (seedRow + 0.5) * field.tileHeight)
    field.goalWasNearestFallback = true
    seed(seedRow * w + seedCol, 0f)
}

internal fun ChunkedFlowFieldAdapter.cellSlowness(field: ChunkedField, idx: Int): Float {
    var f = ChunkedFlowFieldAdapter.BASE_STEP_COST
    if (field.key.smallYieldsWideCorridor && field.wideYieldMask[idx]) {
        f += ChunkedFlowFieldAdapter.WIDE_CORRIDOR_YIELD_SURCHARGE
    }
    val cong = field.congestionPenalty[idx].toFloat()
    f += cong
    val mod = flowCostModulator
    if (mod != null) {
        val col = idx % field.width
        val row = idx / field.width
        val extra = mod.additionalSlowness(
            ownerPlayerId = field.key.ownerId,
            movementType = field.key.movementType,
            clearanceBand = field.key.clearanceBand,
            col = col,
            row = row,
            baseSlowness = f,
            congestionPenalty = cong,
        )
        if (extra.isFinite() && extra > 0f) {
            f += min(extra, 1_000_000f)
        }
    }
    return f
}

/**
 * Exact 2D orthogonal upwind Eikonal quadratic update:
 * `max(u - ux, 0)^2 + max(u - uy, 0)^2 = f^2` with `f >= 10f > 0`.
 * Guaranteed strictly greater than `min(ux, uy)`, preserving Fast Marching monotonicity.
 */
internal fun ChunkedFlowFieldAdapter.solveEikonal(ux: Float, uy: Float, f: Float): Float {
    val lo = min(ux, uy)
    if (lo >= ChunkedFlowFieldAdapter.INF_COST_F) return ChunkedFlowFieldAdapter.INF_COST_F
    val hi = max(ux, uy)
    if (hi >= ChunkedFlowFieldAdapter.INF_COST_F || hi - lo >= f) {
        return lo + f
    }
    val diff = hi - lo
    val disc = max(0f, 2f * f * f - diff * diff)
    return 0.5f * (lo + hi + sqrt(disc))
}

internal fun ChunkedFlowFieldAdapter.expandLiveWavefront(field: ChunkedField, maxExpansions: Int): Int {
    val w = field.width
    val h = field.height
    val cf = field.terrain.clearanceField()
    val reqRings = field.requiredRings
    val costArr = field.cost
    val hasReused = field.hasReusedMask
    val reusedMask = field.reusedMask
    var expanded = 0
    var pops = 0
    val uniform = uniform(field)
    val maxPops = maxExpansions * 4

    while (expanded < maxExpansions && pops < maxPops && field.heapSize > 0) {
        pops++
        val poppedKey = field.peekHeapKey()
        val cell = field.popHeapCell()
        val curCost = costArr[cell]
        if (poppedKey > curCost + 1e-4f || curCost >= ChunkedFlowFieldAdapter.INF_COST_F) continue
        val col = cell % w
        val row = cell / w
        expanded++
        field.totalExpansions++

        val chunkIdx = (row / ChunkedFlowFieldAdapter.CHUNK_SIZE) * field.chunksX + (col / ChunkedFlowFieldAdapter.CHUNK_SIZE)
        field.chunkBuilt[chunkIdx] = true
        field.chunkDirty[chunkIdx] = false

        if (uniform && interior(col, row, w, h) && cf.clearanceRingsAt(cell) >= reqRings + 2) {
            expandInterior(field, costArr, field.liveHeap, cell, col, row, true) { _, _ -> }
            continue
        }
        for (d in 0 until 4) {
            val nc = col + ChunkedFlowFieldAdapter.ORTHO_DX[d]
            val nr = row + ChunkedFlowFieldAdapter.ORTHO_DY[d]
            if (nc !in 0 until w || nr !in 0 until h) continue
            val nIdx = nr * w + nc
            if (cf.clearanceRingsAt(nIdx) < reqRings) continue
            if (hasReused && reusedMask[nIdx]) continue
            val ux = min(
                if (nc > 0 && cf.clearanceRingsAt(nIdx - 1) >= reqRings && (!hasReused || !reusedMask[nIdx - 1])) costArr[nIdx - 1] else ChunkedFlowFieldAdapter.INF_COST_F,
                if (nc + 1 < w && cf.clearanceRingsAt(nIdx + 1) >= reqRings && (!hasReused || !reusedMask[nIdx + 1])) costArr[nIdx + 1] else ChunkedFlowFieldAdapter.INF_COST_F,
            )
            val uy = min(
                if (nr > 0 && cf.clearanceRingsAt(nIdx - w) >= reqRings && (!hasReused || !reusedMask[nIdx - w])) costArr[nIdx - w] else ChunkedFlowFieldAdapter.INF_COST_F,
                if (nr + 1 < h && cf.clearanceRingsAt(nIdx + w) >= reqRings && (!hasReused || !reusedMask[nIdx + w])) costArr[nIdx + w] else ChunkedFlowFieldAdapter.INF_COST_F,
            )
            val nextCost = solveEikonal(ux, uy, cellSlowness(field, nIdx))
            if (nextCost + 1e-3f < costArr[nIdx]) {
                costArr[nIdx] = nextCost
                field.pushHeap(nIdx, nextCost)
            }
        }
        recomputeCellGradientOn(field, col, row, costArr)
    }
    if (field.heapSize == 0) {
        if (hasReused) {
            // Smoothly align reused-chunk boundary cells downhill into the freshly expanded halo.
            for (r in 0 until h) {
                val base = r * w
                for (c in 0 until w) {
                    val idx = base + c
                    if (!reusedMask[idx] || costArr[idx] >= ChunkedFlowFieldAdapter.INF_COST_F) continue
                    val bordersNew =
                        (c > 0 && !reusedMask[idx - 1]) ||
                        (c + 1 < w && !reusedMask[idx + 1]) ||
                        (r > 0 && !reusedMask[idx - w]) ||
                        (r + 1 < h && !reusedMask[idx + w])
                    if (bordersNew) {
                        recomputeCellGradientOn(field, c, r, costArr)
                    }
                }
            }
            field.hasReusedMask = false
            field.cost.clearReused()
        }
        field.liveValid = true
        field.completed = true
    }
    return expanded
}

internal fun ChunkedFlowFieldAdapter.expandLiveWavefrontDeltaUndo(field: ChunkedField, maxExpansions: Int, rb: PathSearchRollback): Int {
    // Rare completion with reusedMask cleanup falls back to full backup for exactness.
    if (field.hasReusedMask) {
        recordFieldMutation(field.key)
        return expandLiveWavefront(field, maxExpansions)
    }
    val w = field.width
    val h = field.height
    val cf = field.terrain.clearanceField()
    val reqRings = field.requiredRings
    val costArr = field.cost
    val liveCount = costArr.count
    val prevHeap = field.liveHeap.copy()
    val prevCompleted = field.completed
    val prevLiveValid = field.liveValid
    val prevTotalExpansions = field.totalExpansions
    val prevChunkBuilt = field.chunkBuilt.copyOf()
    val prevChunkDirty = field.chunkDirty.copyOf()

    var costCap = min(maxExpansions * 2, 1024).coerceAtLeast(64)
    var costIdxLog = IntArray(costCap)
    var costOldLog = FloatArray(costCap)
    var costLogCount = 0

    var gradCap = min(maxExpansions, 512).coerceAtLeast(64)
    var gradIdxLog = IntArray(gradCap)
    var oldCodes = ShortArray(gradCap)
    var gradLogCount = 0

    var expanded = 0
    var pops = 0
    val uniform = uniform(field)
    val maxPops = maxExpansions * 4
    while (expanded < maxExpansions && pops < maxPops && field.heapSize > 0) {
        pops++
        val poppedKey = field.peekHeapKey()
        val cell = field.popHeapCell()
        val curCost = costArr[cell]
        if (poppedKey > curCost + 1e-4f || curCost >= ChunkedFlowFieldAdapter.INF_COST_F) continue
        val col = cell % w
        val row = cell / w
        expanded++
        field.totalExpansions++

        val chunkIdx = (row / ChunkedFlowFieldAdapter.CHUNK_SIZE) * field.chunksX + (col / ChunkedFlowFieldAdapter.CHUNK_SIZE)
        field.chunkBuilt[chunkIdx] = true
        field.chunkDirty[chunkIdx] = false

        if (gradLogCount == gradCap) {
            gradCap = gradCap shl 1
            gradIdxLog = gradIdxLog.copyOf(gradCap)
            oldCodes = oldCodes.copyOf(gradCap)
        }
        gradIdxLog[gradLogCount] = cell
        oldCodes[gradLogCount] = costArr.packed(cell)
        gradLogCount++
        if (uniform && interior(col, row, w, h) && cf.clearanceRingsAt(cell) >= reqRings + 2) {
            expandInterior(field, costArr, field.liveHeap, cell, col, row, true) { nIdx, old ->
                if (costLogCount == costCap) {
                    costCap = costCap shl 1
                    costIdxLog = costIdxLog.copyOf(costCap)
                    costOldLog = costOldLog.copyOf(costCap)
                }
                costIdxLog[costLogCount] = nIdx
                costOldLog[costLogCount] = old
                costLogCount++
            }
            continue
        }
        for (d in 0 until 4) {
            val nc = col + ChunkedFlowFieldAdapter.ORTHO_DX[d]
            val nr = row + ChunkedFlowFieldAdapter.ORTHO_DY[d]
            if (nc !in 0 until w || nr !in 0 until h) continue
            val nIdx = nr * w + nc
            if (cf.clearanceRingsAt(nIdx) < reqRings) continue
            val ux = min(
                if (nc > 0 && cf.clearanceRingsAt(nIdx - 1) >= reqRings) costArr[nIdx - 1] else ChunkedFlowFieldAdapter.INF_COST_F,
                if (nc + 1 < w && cf.clearanceRingsAt(nIdx + 1) >= reqRings) costArr[nIdx + 1] else ChunkedFlowFieldAdapter.INF_COST_F,
            )
            val uy = min(
                if (nr > 0 && cf.clearanceRingsAt(nIdx - w) >= reqRings) costArr[nIdx - w] else ChunkedFlowFieldAdapter.INF_COST_F,
                if (nr + 1 < h && cf.clearanceRingsAt(nIdx + w) >= reqRings) costArr[nIdx + w] else ChunkedFlowFieldAdapter.INF_COST_F,
            )
            val nextCost = solveEikonal(ux, uy, cellSlowness(field, nIdx))
            if (nextCost + 1e-3f < costArr[nIdx]) {
                if (costLogCount == costCap) {
                    costCap = costCap shl 1
                    costIdxLog = costIdxLog.copyOf(costCap)
                    costOldLog = costOldLog.copyOf(costCap)
                }
                costIdxLog[costLogCount] = nIdx
                costOldLog[costLogCount] = costArr[nIdx]
                costLogCount++
                costArr[nIdx] = nextCost
                field.pushHeap(nIdx, nextCost)
            }
        }
        recomputeCellGradientOn(field, col, row, costArr)
    }
    if (field.heapSize == 0) {
        field.liveValid = true
        field.completed = true
    }
    val fKey = field.key
    val finalCostCount = costLogCount
    val finalGradCount = gradLogCount
    val finalCostIdx = costIdxLog
    val finalCostOld = costOldLog
    val finalGradIdx = gradIdxLog
    val finalCodes = oldCodes
    rb.record {
        val target = fields[fKey] ?: return@record
        for (i in finalCostCount - 1 downTo 0) {
            target.cost[finalCostIdx[i]] = finalCostOld[i]
        }
        for (i in finalGradCount - 1 downTo 0) {
            val c = finalGradIdx[i]
            target.cost.putPacked(c, finalCodes[i])
        }
        target.cost.release(liveCount)
        System.arraycopy(prevChunkBuilt, 0, target.chunkBuilt, 0, prevChunkBuilt.size)
        System.arraycopy(prevChunkDirty, 0, target.chunkDirty, 0, prevChunkDirty.size)
        target.liveHeap = prevHeap
        target.completed = prevCompleted
        target.liveValid = prevLiveValid
        target.totalExpansions = prevTotalExpansions
    }
    return expanded
}

internal fun ChunkedFlowFieldAdapter.expandShadowWavefrontDeltaUndo(field: ChunkedField, maxExpansions: Int, rb: PathSearchRollback): Int {
    val w = field.width
    val h = field.height
    val cf = field.terrain.clearanceField()
    val reqRings = field.requiredRings
    val sCost = field.shadowCost
    val shadowCount = sCost.count
    val prevShadowHeap = field.shadowHeap?.copy()
    val prevTotalExpansions = field.totalExpansions

    var costCap = min(maxExpansions * 2, 1024).coerceAtLeast(64)
    var costIdxLog = IntArray(costCap)
    var costOldLog = FloatArray(costCap)
    var costLogCount = 0

    var expanded = 0
    var pops = 0
    val uniform = uniform(field)
    val maxPops = maxExpansions * 4
    while (expanded < maxExpansions && pops < maxPops && field.shadowHeapSize > 0) {
        pops++
        val poppedKey = field.peekShadowHeapKey()
        val cell = field.popShadowHeapCell()
        val curCost = sCost[cell]
        if (poppedKey > curCost + 1e-4f || curCost >= ChunkedFlowFieldAdapter.INF_COST_F) continue
        val col = cell % w
        val row = cell / w
        expanded++
        field.totalExpansions++

        if (uniform && interior(col, row, w, h) && cf.clearanceRingsAt(cell) >= reqRings + 2) {
            expandInterior(field, sCost, checkNotNull(field.shadowHeap), cell, col, row, false) { nIdx, old ->
                if (costLogCount == costCap) {
                    costCap = costCap shl 1
                    costIdxLog = costIdxLog.copyOf(costCap)
                    costOldLog = costOldLog.copyOf(costCap)
                }
                costIdxLog[costLogCount] = nIdx
                costOldLog[costLogCount] = old
                costLogCount++
            }
            continue
        }
        for (d in 0 until 4) {
            val nc = col + ChunkedFlowFieldAdapter.ORTHO_DX[d]
            val nr = row + ChunkedFlowFieldAdapter.ORTHO_DY[d]
            if (nc !in 0 until w || nr !in 0 until h) continue
            val nIdx = nr * w + nc
            if (cf.clearanceRingsAt(nIdx) < reqRings) continue
            val ux = min(
                if (nc > 0 && cf.clearanceRingsAt(nIdx - 1) >= reqRings) sCost[nIdx - 1] else ChunkedFlowFieldAdapter.INF_COST_F,
                if (nc + 1 < w && cf.clearanceRingsAt(nIdx + 1) >= reqRings) sCost[nIdx + 1] else ChunkedFlowFieldAdapter.INF_COST_F,
            )
            val uy = min(
                if (nr > 0 && cf.clearanceRingsAt(nIdx - w) >= reqRings) sCost[nIdx - w] else ChunkedFlowFieldAdapter.INF_COST_F,
                if (nr + 1 < h && cf.clearanceRingsAt(nIdx + w) >= reqRings) sCost[nIdx + w] else ChunkedFlowFieldAdapter.INF_COST_F,
            )
            val nextCost = solveEikonal(ux, uy, cellSlowness(field, nIdx))
            if (nextCost + 1e-3f < sCost[nIdx]) {
                if (costLogCount == costCap) {
                    costCap = costCap shl 1
                    costIdxLog = costIdxLog.copyOf(costCap)
                    costOldLog = costOldLog.copyOf(costCap)
                }
                costIdxLog[costLogCount] = nIdx
                costOldLog[costLogCount] = sCost[nIdx]
                costLogCount++
                sCost[nIdx] = nextCost
                field.pushShadowHeap(nIdx, nextCost)
            }
        }
    }
    val fKey = field.key
    val finalCostCount = costLogCount
    val finalCostIdx = costIdxLog
    val finalCostOld = costOldLog
    rb.record {
        val target = fields[fKey] ?: return@record
        for (i in finalCostCount - 1 downTo 0) {
            target.shadowCost[finalCostIdx[i]] = finalCostOld[i]
        }
        target.shadowCost.release(shadowCount)
        target.shadowHeap = prevShadowHeap
        target.totalExpansions = prevTotalExpansions
    }
    if (field.shadowHeapSize == 0) {
        commitShadowSwap(field)
    }
    return expanded
}

internal fun ChunkedFlowFieldAdapter.expandShadowWavefront(field: ChunkedField, maxExpansions: Int): Int {
    val w = field.width
    val h = field.height
    val cf = field.terrain.clearanceField()
    val reqRings = field.requiredRings
    val sCost = field.shadowCost
    var expanded = 0
    var pops = 0
    val uniform = uniform(field)
    val maxPops = maxExpansions * 4

    while (expanded < maxExpansions && pops < maxPops && field.shadowHeapSize > 0) {
        pops++
        val poppedKey = field.peekShadowHeapKey()
        val cell = field.popShadowHeapCell()
        val curCost = sCost[cell]
        if (poppedKey > curCost + 1e-4f || curCost >= ChunkedFlowFieldAdapter.INF_COST_F) continue
        val col = cell % w
        val row = cell / w
        expanded++
        field.totalExpansions++

        if (uniform && interior(col, row, w, h) && cf.clearanceRingsAt(cell) >= reqRings + 2) {
            expandInterior(field, sCost, checkNotNull(field.shadowHeap), cell, col, row, false) { _, _ -> }
            continue
        }
        for (d in 0 until 4) {
            val nc = col + ChunkedFlowFieldAdapter.ORTHO_DX[d]
            val nr = row + ChunkedFlowFieldAdapter.ORTHO_DY[d]
            if (nc !in 0 until w || nr !in 0 until h) continue
            val nIdx = nr * w + nc
            if (cf.clearanceRingsAt(nIdx) < reqRings) continue
            val ux = min(
                if (nc > 0 && cf.clearanceRingsAt(nIdx - 1) >= reqRings) sCost[nIdx - 1] else ChunkedFlowFieldAdapter.INF_COST_F,
                if (nc + 1 < w && cf.clearanceRingsAt(nIdx + 1) >= reqRings) sCost[nIdx + 1] else ChunkedFlowFieldAdapter.INF_COST_F,
            )
            val uy = min(
                if (nr > 0 && cf.clearanceRingsAt(nIdx - w) >= reqRings) sCost[nIdx - w] else ChunkedFlowFieldAdapter.INF_COST_F,
                if (nr + 1 < h && cf.clearanceRingsAt(nIdx + w) >= reqRings) sCost[nIdx + w] else ChunkedFlowFieldAdapter.INF_COST_F,
            )
            val nextCost = solveEikonal(ux, uy, cellSlowness(field, nIdx))
            if (nextCost + 1e-3f < sCost[nIdx]) {
                sCost[nIdx] = nextCost
                field.pushShadowHeap(nIdx, nextCost)
            }
        }
    }
    if (field.shadowHeapSize == 0) {
        commitShadowSwap(field)
    }
    return expanded
}

/**
 * Wall-safe upwind negative gradient:
 * Only takes drops toward lower-cost passable orthogonal neighbors (`drop > 0`); blocked walls
 * contribute 0 drop, so vectors never point into wall faces, remain isotropic in open fields,
 * align strictly along 1-tile narrow gates, and stay transversely uniform inside wide gates.
 */
internal fun ChunkedFlowFieldAdapter.recomputeCellGradientOn(
    field: ChunkedField,
    col: Int,
    row: Int,
    costArr: FlowPages,
) {
    val w = field.width
    val h = field.height
    val idx = row * w + col
    val ownCost = costArr[idx]
    if (ownCost <= 0f || ownCost >= ChunkedFlowFieldAdapter.INF_COST_F) {
        costArr.putPacked(idx, 0)
        return
    }
    val cf = field.terrain.clearanceField()
    val req = field.requiredRings

    val dropL = if (col > 0 && cf.clearanceRingsAt(idx - 1) >= req) max(0f, ownCost - costArr[idx - 1]) else 0f
    val dropR = if (col + 1 < w && cf.clearanceRingsAt(idx + 1) >= req) max(0f, ownCost - costArr[idx + 1]) else 0f
    val dropU = if (row > 0 && cf.clearanceRingsAt(idx - w) >= req) max(0f, ownCost - costArr[idx - w]) else 0f
    val dropD = if (row + 1 < h && cf.clearanceRingsAt(idx + w) >= req) max(0f, ownCost - costArr[idx + w]) else 0f

    // On a watershed ridge where BOTH opposite directions descend toward different gates, pick the
    // steeper downhill branch instead of subtracting them into a zero vector (prevents wall-face stalls!).
    var gx = when {
        dropL > 0f && dropR > 0f -> if (dropR >= dropL) dropR.toDouble() else -dropL.toDouble()
        else -> (dropR - dropL).toDouble()
    }
    var gy = when {
        dropU > 0f && dropD > 0f -> if (dropU >= dropD) -dropU.toDouble() else dropD.toDouble()
        else -> (dropD - dropU).toDouble()
    }
    var mag = gx * gx + gy * gy
    if (mag <= 1e-8) {
        // Tie-break on rare saddle cell via best single passable orthogonal neighbor
        var bestDrop = 0f
        for (d in 0 until 4) {
            val nc = col + ChunkedFlowFieldAdapter.ORTHO_DX[d]
            val nr = row + ChunkedFlowFieldAdapter.ORTHO_DY[d]
            if (nc !in 0 until w || nr !in 0 until h) continue
            val nIdx = nr * w + nc
            if (cf.clearanceRingsAt(nIdx) < req) continue
            val drop = ownCost - costArr[nIdx]
            if (drop > bestDrop) {
                bestDrop = drop
                gx = ChunkedFlowFieldAdapter.ORTHO_DX[d].toDouble()
                gy = ChunkedFlowFieldAdapter.ORTHO_DY[d].toDouble()
            }
        }
        mag = gx * gx + gy * gy
    }
    val code = if (mag > 1e-8) FlowDirCodec.encode(gx.toFloat(), gy.toFloat()) else 0
    costArr.putPacked(idx, code.toShort())
}


// Chebyshev clearance is 1-Lipschitz. Two extra clear rings cover every sample in the
// four upwind stencils. Keep the order of heap insertions identical to the boundary path.
private inline fun ChunkedFlowFieldAdapter.expandInterior(
    field: ChunkedField,
    grid: FlowPages,
    heap: WavefrontHeap,
    cell: Int,
    col: Int,
    row: Int,
    gradient: Boolean,
    beforeWrite: (Int, Float) -> Unit,
) {
    val offset = grid.offset(col, row)
    val page = checkNotNull(grid.pages[grid.pageIndex(col, row)])
    val costs = page.cost
    val width = field.width
    for (d in 0 until 4) {
        val x = ChunkedFlowFieldAdapter.ORTHO_DX[d]
        val y = ChunkedFlowFieldAdapter.ORTHO_DY[d]
        val i = offset + x + y * 32
        val index = cell + x + y * width
        val ux = min(costs[i - 1], costs[i + 1])
        val uy = min(costs[i - 32], costs[i + 32])
        val next = solveEikonal(ux, uy, ChunkedFlowFieldAdapter.BASE_STEP_COST)
        val old = costs[i]
        if (next + 1e-3f < old) {
            beforeWrite(index, old)
            costs[i] = next
            heap.push(index, next)
        }
    }
    if (gradient) {
        val center = costs[offset]
        val left = costs[offset - 1]
        val right = costs[offset + 1]
        val up = costs[offset - 32]
        val down = costs[offset + 32]
        val gx = if (left < right) min(0f, left - center) else max(0f, center - right)
        val gy = if (up <= down) min(0f, up - center) else max(0f, center - down)
        page.packedDir[offset] = if (gx * gx + gy * gy > 1e-8f) FlowDirCodec.encode(gx, gy) else 0
    }
}

private fun ChunkedFlowFieldAdapter.uniform(field: ChunkedField): Boolean =
    !field.hasReusedMask && !field.anyCongestionActive && !field.key.smallYieldsWideCorridor && flowCostModulator == null

private fun interior(col: Int, row: Int, width: Int, height: Int): Boolean =
    (col and 31) in 2..29 && (row and 31) in 2..29 && col + 2 < width && row + 2 < height
