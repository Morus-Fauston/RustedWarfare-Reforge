package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.MutableUnit
import com.rustedwarfare.reforge.core.sim.approach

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


internal fun ChunkedFlowFieldAdapter.markDirtyHaloFor(field: ChunkedField): Int =
    if (field.key.smallYieldsWideCorridor) {
        max(field.wideCorridorRings + 3, NavigationTopologyMasks.MAX_GATE_SPAN_TILES + 1)
    } else {
        max(field.requiredRings + 1, 2)
    }

internal fun ChunkedFlowFieldAdapter.markDirtyHaloArea(field: ChunkedField): Long {
    val h = markDirtyHaloFor(field).toLong()
    return (2L * h + 1L) * (2L * h + 1L)
}

internal fun ChunkedFlowFieldAdapter.markChangedTerrainDirtyImpl(
    field: ChunkedField,
    newTerrain: PlanningTerrain,
    precomputedDeltaCells: IntArray? = newTerrain.deltaCellsSince(field.terrain.terrainId),
) {
    val oldTerrain = field.terrain
    val w = field.width
    val h = field.height
    val oldCf = oldTerrain.clearanceField()
    val newCf = newTerrain.clearanceField()
    val oldWideYield = field.wideYieldMask
    val newGateThroat = newTerrain.gateThroatBits()
    val newWideYield = newTerrain.wideYieldBits(field.wideCorridorRings, field.key.smallYieldsWideCorridor)
    val deltaCells = precomputedDeltaCells

    var anyDirty = false
    var anyTouchedBuilt = false
    var anyCongActive = field.anyCongestionActive
    var minAffectedCost = ChunkedFlowFieldAdapter.INF_COST_F
    var dirtyChunks: BooleanArray? = null

    val rb = undo
    val needsFieldUndo = rb != null && backedUpKeys?.contains(field.key) != true
    val origActiveCongCount = field.activeCongestionCount
    val origActiveCongCells = if (needsFieldUndo && origActiveCongCount > 0) {
        field.activeCongestionCells.copyOf(origActiveCongCount)
    } else null

    var clearedPenIdx: IntArray? = null
    var clearedPenOld: ShortArray? = null
    var clearedPenCount = 0
    fun clearPenaltyCell(idx: Int) {
        val oldVal = field.congestionPenalty[idx]
        if (oldVal <= 0) return
        var pIdx = clearedPenIdx
        var pOld = clearedPenOld
        if (pIdx == null || pOld == null) {
            pIdx = IntArray(8)
            pOld = ShortArray(8)
            clearedPenIdx = pIdx
            clearedPenOld = pOld
        } else if (clearedPenCount == pIdx.size) {
            val nc = pIdx.size shl 1
            pIdx = pIdx.copyOf(nc)
            pOld = pOld.copyOf(nc)
            clearedPenIdx = pIdx
            clearedPenOld = pOld
        }
        pIdx[clearedPenCount] = idx
        pOld[clearedPenCount] = oldVal
        clearedPenCount++
        field.congestionPenalty[idx] = 0
    }

    val checkWideYield = field.key.smallYieldsWideCorridor && oldWideYield !== newWideYield
    val deltaHalo = markDirtyHaloFor(field)
    val haloArea = markDirtyHaloArea(field)
    if (deltaCells != null && deltaCells.size.toLong() * haloArea < field.cellCount.toLong()) {
        // Fast O(changedCells * halo) dirty scan: only inspect cells within clearance/wide-yield halo
        // of the exact flipped cells plus any active congestion cells.
        for (dIdx in deltaCells) {
            val dc = dIdx % w
            val dr = dIdx / w
            val rLo = max(0, dr - deltaHalo)
            val rHi = min(h - 1, dr + deltaHalo)
            val cLo = max(0, dc - deltaHalo)
            val cHi = min(w - 1, dc + deltaHalo)
            for (row in rLo..rHi) {
                val base = row * w
                for (col in cLo..cHi) {
                    val idx = base + col
                    val oldBlocked = oldTerrain.isBlocked(col, row)
                    val newBlocked = newTerrain.isBlocked(col, row)
                    val oldRings = oldCf.clearanceRingsAt(idx)
                    val newRings = newCf.clearanceRingsAt(idx)
                    val wideChanged = checkWideYield && oldWideYield[idx] != newWideYield[idx]
                    val penCleared = field.congestionPenalty[idx] > 0 && !newGateThroat[idx]
                    if (oldBlocked != newBlocked ||
                        (oldRings >= field.requiredRings) != (newRings >= field.requiredRings) ||
                        wideChanged || penCleared
                    ) {
                        var touchesBuilt = field.cost[idx] < ChunkedFlowFieldAdapter.INF_COST_F ||
                            (field.shadowActive && field.shadowCost[idx] < ChunkedFlowFieldAdapter.INF_COST_F)
                        val ownC = field.cost[idx]
                        if (ownC < minAffectedCost) minAffectedCost = ownC
                        for (d in 0 until 4) {
                            val nc = col + ChunkedFlowFieldAdapter.ORTHO_DX[d]
                            val nr = row + ChunkedFlowFieldAdapter.ORTHO_DY[d]
                            if (nc in 0 until w && nr in 0 until h) {
                                val nIdx = nr * w + nc
                                val nC = field.cost[nIdx]
                                if (nC < ChunkedFlowFieldAdapter.INF_COST_F || (field.shadowActive && field.shadowCost[nIdx] < ChunkedFlowFieldAdapter.INF_COST_F)) {
                                    touchesBuilt = true
                                }
                                if (nC < minAffectedCost) minAffectedCost = nC
                            }
                        }
                        if (touchesBuilt) anyTouchedBuilt = true
                        if (!touchesBuilt && field.liveValid && !penCleared) {
                            // Flipped cell lies entirely outside both live and shadow cost basins (e.g.
                            // newly revealed fog on a disconnected island) — zero field invalidation needed!
                            continue
                        }
                        if (penCleared) {
                            clearPenaltyCell(idx)
                        }
                        val dcArr = dirtyChunks ?: BooleanArray(field.chunksX * field.chunksY).also { dirtyChunks = it }
                        val cx = col / ChunkedFlowFieldAdapter.CHUNK_SIZE
                        val cy = row / ChunkedFlowFieldAdapter.CHUNK_SIZE
                        for (dy in -1..1) {
                            val ny = cy + dy
                            if (ny !in 0 until field.chunksY) continue
                            for (dx in -1..1) {
                                val nx = cx + dx
                                if (nx !in 0 until field.chunksX) continue
                                dcArr[ny * field.chunksX + nx] = true
                                anyDirty = true
                            }
                        }
                    }
                }
            }
        }
        if (field.activeCongestionCount > 0) {
            var kept = 0
            for (k in 0 until field.activeCongestionCount) {
                val idx = field.activeCongestionCells[k]
                if (field.congestionPenalty[idx] > 0 && !newGateThroat[idx]) {
                    clearPenaltyCell(idx)
                    val col = idx % w
                    val row = idx / w
                    val ownC = field.cost[idx]
                    if (ownC < minAffectedCost) minAffectedCost = ownC
                    for (d in 0 until 4) {
                        val nc = col + ChunkedFlowFieldAdapter.ORTHO_DX[d]
                        val nr = row + ChunkedFlowFieldAdapter.ORTHO_DY[d]
                        if (nc in 0 until w && nr in 0 until h) {
                            val nC = field.cost[nr * w + nc]
                            if (nC < minAffectedCost) minAffectedCost = nC
                        }
                    }
                    val dcArr = dirtyChunks ?: BooleanArray(field.chunksX * field.chunksY).also { dirtyChunks = it }
                    val cx = col / ChunkedFlowFieldAdapter.CHUNK_SIZE
                    val cy = row / ChunkedFlowFieldAdapter.CHUNK_SIZE
                    for (dy in -1..1) {
                        val ny = cy + dy
                        if (ny !in 0 until field.chunksY) continue
                        for (dx in -1..1) {
                            val nx = cx + dx
                            if (nx !in 0 until field.chunksX) continue
                            dcArr[ny * field.chunksX + nx] = true
                            anyDirty = true
                        }
                    }
                } else if (field.congestionPenalty[idx] > 0) {
                    field.activeCongestionCells[kept++] = idx
                }
            }
            field.activeCongestionCount = kept
            anyCongActive = kept > 0
        }
    } else {
        fullTerrainScanCountForTest++
        anyCongActive = false
        for (row in 0 until h) {
            val base = row * w
            for (col in 0 until w) {
                val idx = base + col
                val oldBlocked = oldTerrain.isBlocked(col, row)
                val newBlocked = newTerrain.isBlocked(col, row)
                val oldRings = oldCf.clearanceRingsAt(idx)
                val newRings = newCf.clearanceRingsAt(idx)
                val wideChanged = checkWideYield && oldWideYield[idx] != newWideYield[idx]
                val penCleared = field.congestionPenalty[idx] > 0 && !newGateThroat[idx]
                if (penCleared) {
                    clearPenaltyCell(idx)
                } else if (field.congestionPenalty[idx] > 0) {
                    anyCongActive = true
                }
                if (oldBlocked != newBlocked ||
                    (oldRings >= field.requiredRings) != (newRings >= field.requiredRings) ||
                    wideChanged || penCleared
                ) {
                    var touchesBuilt = field.cost[idx] < ChunkedFlowFieldAdapter.INF_COST_F ||
                        (field.shadowActive && field.shadowCost[idx] < ChunkedFlowFieldAdapter.INF_COST_F)
                    val ownC = field.cost[idx]
                    if (ownC < minAffectedCost) minAffectedCost = ownC
                    for (d in 0 until 4) {
                        val nc = col + ChunkedFlowFieldAdapter.ORTHO_DX[d]
                        val nr = row + ChunkedFlowFieldAdapter.ORTHO_DY[d]
                        if (nc in 0 until w && nr in 0 until h) {
                            val nIdx = nr * w + nc
                            val nC = field.cost[nIdx]
                            if (nC < ChunkedFlowFieldAdapter.INF_COST_F || (field.shadowActive && field.shadowCost[nIdx] < ChunkedFlowFieldAdapter.INF_COST_F)) {
                                touchesBuilt = true
                            }
                            if (nC < minAffectedCost) minAffectedCost = nC
                        }
                    }
                    if (touchesBuilt) anyTouchedBuilt = true
                    if (!touchesBuilt && field.liveValid && !penCleared) {
                        continue
                    }
                    val dcArr = dirtyChunks ?: BooleanArray(field.chunksX * field.chunksY).also { dirtyChunks = it }
                    val cx = col / ChunkedFlowFieldAdapter.CHUNK_SIZE
                    val cy = row / ChunkedFlowFieldAdapter.CHUNK_SIZE
                    for (dy in -1..1) {
                        val ny = cy + dy
                        if (ny !in 0 until field.chunksY) continue
                        for (dx in -1..1) {
                            val nx = cx + dx
                            if (nx !in 0 until field.chunksX) continue
                            dcArr[ny * field.chunksX + nx] = true
                            anyDirty = true
                        }
                    }
                }
            }
        }
    }

    if (!anyDirty) {
        // Lightweight terrain pointer swap with zero array cloning when no built cell was affected.
        val fKey = field.key
        val prevTerrain = field.terrain
        val prevGate = field.gateThroatMask
        val prevWide = field.wideYieldMask
        val prevCong = field.anyCongestionActive
        undo?.record {
            fields[fKey]?.let { f ->
                f.terrain = prevTerrain
                f.gateThroatMask = prevGate
                f.wideYieldMask = prevWide
                f.anyCongestionActive = prevCong
            }
        }
        field.terrain = newTerrain
        field.gateThroatMask = newGateThroat
        field.wideYieldMask = newWideYield
        field.anyCongestionActive = anyCongActive
        return
    }

    val prevLiveCostForCut = field.cost
    val prevLiveDirXForCut = field.dirX
    val prevLiveDirYForCut = field.dirY
    // Zero-clone rollback path across ALL flow-field states (`!liveValid`, `liveValid && !shadowActive`,
    // and `liveValid && shadowActive`): instead of calling `copyForRollback()` (`3.19 MB` per field on
    // `350x350`), detach any buffer triplet about to be overwritten into pooled `FloatArray`s so the
    // pre-step arrays stay 100% untouched for O(1) reference restore on rollback and return to
    // `floatBufferPool` on commit.
    if (needsFieldUndo) {
        val fKey = field.key
        val prevTerrain = field.terrain
        val prevGate = field.gateThroatMask
        val prevWide = field.wideYieldMask
        val prevCong = field.anyCongestionActive
        val prevDirtyCount = field.dirtyRebuildCount
        val prevTerrainRebuilds = field.terrainRebuildCount
        val prevCompleted = field.completed
        val prevLiveValid = field.liveValid
        val prevShadowActive = field.shadowActive
        val prevShadowMinCut = field.shadowMinCut
        val prevEffGoal = field.effectiveGoalWorld
        val prevGoalFallback = field.goalWasNearestFallback
        val prevReusedMask = field.reusedMask
        val prevHasReusedMask = field.hasReusedMask
        val prevLiveHeap = if (!prevLiveValid) field.liveHeap.copy() else null
        val prevShadowHeap = if (prevLiveValid && prevShadowActive) field.shadowHeap?.copy() else null
        val origCost = field.cost
        val origDirX = field.dirX
        val origDirY = field.dirY
        val origSCost = field.shadowCost
        val origSDirX = field.shadowDirX
        val origSDirY = field.shadowDirY
        val prevChunkDirty = field.chunkDirty.copyOf()
        val prevChunkBuilt = field.chunkBuilt.copyOf()
        val prevPenIdx = clearedPenIdx
        val prevPenOld = clearedPenOld
        val prevPenCount = clearedPenCount

        var swappedA: FloatArray = ChunkedFlowFieldAdapter.EMPTY_FLOAT_ARRAY
        var swappedB: FloatArray = ChunkedFlowFieldAdapter.EMPTY_FLOAT_ARRAY
        var swappedC: FloatArray = ChunkedFlowFieldAdapter.EMPTY_FLOAT_ARRAY
        if (!prevLiveValid) {
            swappedA = acquireFloatBuffer(field.cellCount)
            swappedB = acquireFloatBuffer(field.cellCount)
            swappedC = acquireFloatBuffer(field.cellCount)
            field.cost = swappedA
            field.dirX = swappedB
            field.dirY = swappedC
        } else if (origSCost.size == field.cellCount) {
            swappedA = acquireFloatBuffer(field.cellCount)
            swappedB = acquireFloatBuffer(field.cellCount).also { it.fill(0f) }
            swappedC = acquireFloatBuffer(field.cellCount).also { it.fill(0f) }
            field.shadowCost = swappedA
            field.shadowDirX = swappedB
            field.shadowDirY = swappedC
        }

        val rbNonNull = checkNotNull(rb)
        rbNonNull.record {
            fields[fKey]?.let { f ->
                val postC = f.cost
                val postDX = f.dirX
                val postDY = f.dirY
                val postSC = f.shadowCost
                val postSDX = f.shadowDirX
                val postSDY = f.shadowDirY
                f.cost = origCost
                f.dirX = origDirX
                f.dirY = origDirY
                f.shadowCost = origSCost
                f.shadowDirX = origSDirX
                f.shadowDirY = origSDirY
                fun recyclePostIfDetached(arr: FloatArray) {
                    if (arr.isEmpty()) return
                    if (arr === origCost || arr === origDirX || arr === origDirY ||
                        arr === origSCost || arr === origSDirX || arr === origSDirY
                    ) return
                    recycleFloatBuffer(arr)
                }
                recyclePostIfDetached(postC)
                recyclePostIfDetached(postDX)
                recyclePostIfDetached(postDY)
                recyclePostIfDetached(postSC)
                recyclePostIfDetached(postSDX)
                recyclePostIfDetached(postSDY)
                if (prevLiveHeap != null) f.liveHeap = prevLiveHeap
                if (prevShadowHeap != null) f.shadowHeap = prevShadowHeap
                else if (!prevShadowActive) f.shadowHeap?.clear()
                f.reusedMask = prevReusedMask
                f.hasReusedMask = prevHasReusedMask
                f.terrain = prevTerrain
                f.gateThroatMask = prevGate
                f.wideYieldMask = prevWide
                f.anyCongestionActive = prevCong
                f.dirtyRebuildCount = prevDirtyCount
                f.terrainRebuildCount = prevTerrainRebuilds
                f.completed = prevCompleted
                f.liveValid = prevLiveValid
                f.shadowActive = prevShadowActive
                f.shadowMinCut = prevShadowMinCut
                f.effectiveGoalWorld = prevEffGoal
                f.goalWasNearestFallback = prevGoalFallback
                System.arraycopy(prevChunkDirty, 0, f.chunkDirty, 0, prevChunkDirty.size)
                System.arraycopy(prevChunkBuilt, 0, f.chunkBuilt, 0, prevChunkBuilt.size)
                if (prevPenIdx != null && prevPenOld != null) {
                    for (k in 0 until prevPenCount) {
                        f.congestionPenalty[prevPenIdx[k]] = prevPenOld[k]
                    }
                }
                if (origActiveCongCells != null) {
                    if (f.activeCongestionCells.size < origActiveCongCount) {
                        f.activeCongestionCells = origActiveCongCells.copyOf()
                    } else {
                        System.arraycopy(origActiveCongCells, 0, f.activeCongestionCells, 0, origActiveCongCount)
                    }
                    f.activeCongestionCount = origActiveCongCount
                } else if (origActiveCongCount == 0) {
                    f.activeCongestionCount = 0
                }
            }
            recycleFloatBuffer(swappedA)
            recycleFloatBuffer(swappedB)
            recycleFloatBuffer(swappedC)
        }
        rbNonNull.onCommit {
            val cur = fields[fKey]
            fun recycleIfDetached(arr: FloatArray) {
                if (arr.isEmpty()) return
                if (cur != null && (arr === cur.cost || arr === cur.dirX || arr === cur.dirY ||
                        arr === cur.shadowCost || arr === cur.shadowDirX || arr === cur.shadowDirY)
                ) return
                recycleFloatBuffer(arr)
            }
            recycleIfDetached(origCost)
            recycleIfDetached(origDirX)
            recycleIfDetached(origDirY)
            recycleIfDetached(origSCost)
            recycleIfDetached(origSDirX)
            recycleIfDetached(origSDirY)
        }
    }
    field.terrain = newTerrain
    field.gateThroatMask = newGateThroat
    field.wideYieldMask = newWideYield
    field.anyCongestionActive = anyCongActive

    field.dirtyRebuildCount++
    field.terrainRebuildCount++
    field.completed = false

    val dirtyChunksArr = checkNotNull(dirtyChunks)
    // Mark only chunks touched by direct dirty halo as dirty so clean upstream chunks stay built.
    for (cy in 0 until field.chunksY) {
        for (cx in 0 until field.chunksX) {
            val cIdx = cy * field.chunksX + cx
            if (dirtyChunksArr[cIdx]) {
                field.chunkDirty[cIdx] = true
                field.chunkBuilt[cIdx] = false
            }
        }
    }

    if (!field.liveValid) {
        // Still in initial live build: preserve strictly-upstream cells via the pure monotonic cut-cost
        // invariant (or keep the entire intact wavefront when flipped cells lie strictly outside it)
        // so large-map fog reveals by vanguard units never reset an expanding wavefront back to 0%
        // and starve rear units in `pendingFlowStart`.
        val resolvedSeed = resolveSeedCell(field)
        val goalIntact = !field.goalWasNearestFallback &&
            !field.hasReusedMask &&
            resolvedSeed != null &&
            resolvedSeed.first == field.key.goalCol &&
            resolvedSeed.second == field.key.goalRow
        if (goalIntact && !anyTouchedBuilt && field.heapSize > 0) {
            if (field.cost !== prevLiveCostForCut) {
                System.arraycopy(prevLiveCostForCut, 0, field.cost, 0, field.cellCount)
                System.arraycopy(prevLiveDirXForCut, 0, field.dirX, 0, field.cellCount)
                System.arraycopy(prevLiveDirYForCut, 0, field.dirY, 0, field.cellCount)
            }
            return
        }
        val canPreserveUpstream = goalIntact &&
            minAffectedCost < ChunkedFlowFieldAdapter.INF_COST_F &&
            minAffectedCost > ChunkedFlowFieldAdapter.BASE_STEP_COST * 2.5f
        if (canPreserveUpstream) {
            val cCut = max(0f, minAffectedCost - ChunkedFlowFieldAdapter.BASE_STEP_COST * 1.5f)
            val req = field.requiredRings
            val dstCost = field.cost
            val dstDirX = field.dirX
            val dstDirY = field.dirY
            val sameArr = dstCost === prevLiveCostForCut
            for (i in 0 until field.cellCount) {
                val c = prevLiveCostForCut[i]
                if (c < cCut && newCf.clearanceRingsAt(i) >= req) {
                    if (!sameArr) {
                        dstCost[i] = c
                        dstDirX[i] = prevLiveDirXForCut[i]
                        dstDirY[i] = prevLiveDirYForCut[i]
                    }
                } else {
                    dstCost[i] = ChunkedFlowFieldAdapter.INF_COST_F
                    dstDirX[i] = 0f
                    dstDirY[i] = 0f
                }
            }
            field.clearHeap()
            var pushed = 0
            for (r in 0 until h) {
                val base = r * w
                for (c in 0 until w) {
                    val idx = base + c
                    val own = dstCost[idx]
                    if (own >= cCut) continue
                    var frontier = false
                    for (d in 0 until 4) {
                        val nc = c + ChunkedFlowFieldAdapter.ORTHO_DX[d]
                        val nr = r + ChunkedFlowFieldAdapter.ORTHO_DY[d]
                        if (nc in 0 until w && nr in 0 until h) {
                            val nIdx = nr * w + nc
                            if (newCf.clearanceRingsAt(nIdx) >= req && dstCost[nIdx] >= ChunkedFlowFieldAdapter.INF_COST_F) {
                                frontier = true
                                break
                            }
                        }
                    }
                    if (frontier) {
                        field.pushHeap(idx, own)
                        pushed++
                    }
                }
            }
            if (pushed == 0) {
                seedGoalCells(field, intoShadow = false)
            }
            return
        }
        // Goal changed or obstacle directly touched the goal halo: restart cleanly from seeds.
        field.cost.fill(ChunkedFlowFieldAdapter.INF_COST_F)
        field.dirX.fill(0f)
        field.dirY.fill(0f)
        field.hasReusedMask = false
        field.reusedMask = ChunkedFlowFieldAdapter.EMPTY_BOOLEAN_ARRAY
        field.clearHeap()
        field.chunkDirty.fill(true)
        field.chunkBuilt.fill(false)
        seedGoalCells(field, intoShadow = false)
        return
    }

    // Shadow double-buffer pure monotonic rebuild: live buffers stay tear-free until shadow finishes and swaps atomically!
    startShadowMonotonicRebuild(field, minAffectedCost, terrainChanged = true)
}

/**
 * Pure monotonic cut-cost shadow rebuild theorem:
 * Every passable cell with `liveCost < effectiveCut` is mathematically invariant under all
 * cost/passability changes occurring at `>= effectiveCut` (accumulated across any overlapping
 * mid-shadow mutations via `shadowMinCut = min(shadowMinCut, cCut)`). Copying ALL strictly-upstream
 * cells into `shadowCost` (without chunk-level exclusion, so `cost == 0` goal cells are preserved
 * unconditionally even when an edit lies in the goal chunk) and seeding the shadow min-heap from
 * their frontier guarantees the exact global Eikonal fixed point with zero backfeed cycles.
 */
internal fun ChunkedFlowFieldAdapter.startShadowMonotonicRebuild(
    field: ChunkedField,
    cCut: Float,
    terrainChanged: Boolean,
) {
    field.ensureShadowBuffers(::acquireFloatBuffer)
    val effectiveCut = if (field.shadowActive) min(field.shadowMinCut, cCut) else cCut
    field.shadowMinCut = effectiveCut
    field.shadowActive = true
    field.completed = false
    field.clearShadowHeap()
    val w = field.width
    val h = field.height
    val cf = field.terrain.clearanceField()
    val req = field.requiredRings
    val sCost = field.shadowCost
    val lCost = field.cost
    sCost.fill(ChunkedFlowFieldAdapter.INF_COST_F)

    val effCol = floor(field.effectiveGoalWorld.x / field.tileWidth).toInt().coerceIn(0, w - 1)
    val effRow = floor(field.effectiveGoalWorld.y / field.tileHeight).toInt().coerceIn(0, h - 1)

    if (!terrainChanged) {
        // Congestion-only refresh: terrain passability and fallback seed `(effCol, effRow)` are unchanged!
        // Symmetric with normal goals: only re-seed `(effCol, effRow)` directly when `effectiveCut <= 1e-3f`;
        // otherwise preserve all strictly-upstream `liveCost < effectiveCut` cells (including the 0-cost fallback seed).
        if (effectiveCut <= 1e-3f) {
            val seedIdx = effRow * w + effCol
            if (cf.clearanceRingsAt(seedIdx) >= req) {
                sCost[seedIdx] = 0f
                field.pushShadowHeap(seedIdx, 0f)
            } else {
                seedGoalCells(field, intoShadow = true)
            }
            return
        }
    } else {
        val goalInvalidated = if (!field.goalWasNearestFallback) {
            effectiveCut <= 1e-3f ||
                cf.clearanceRings(field.key.goalCol, field.key.goalRow) < req ||
                (field.key.sourceComponentId != 0 && cf.componentId(field.key.goalCol, field.key.goalRow, req) != field.key.sourceComponentId)
        } else {
            val resolved = resolveSeedCell(field)
            effectiveCut <= 1e-3f || resolved == null || resolved.first != effCol || resolved.second != effRow
        }
        if (goalInvalidated) {
            seedGoalCells(field, intoShadow = true)
            return
        }
    }

    // Step 1: Copy ALL strictly-upstream invariant cells (liveCost < effectiveCut and still passable)
    // while tracking the tight copied bounding box so Step 2 skips uncopied map regions on large maps.
    var copiedAny = false
    var minR = h
    var maxR = -1
    var minC = w
    var maxC = -1
    for (r in 0 until h) {
        val base = r * w
        for (c in 0 until w) {
            val idx = base + c
            val lc = lCost[idx]
            if (lc < effectiveCut && cf.clearanceRingsAt(idx) >= req) {
                sCost[idx] = lc
                field.shadowDirX[idx] = field.dirX[idx]
                field.shadowDirY[idx] = field.dirY[idx]
                copiedAny = true
                if (r < minR) minR = r
                if (r > maxR) maxR = r
                if (c < minC) minC = c
                if (c > maxC) maxC = c
            }
        }
    }

    if (!copiedAny) {
        seedGoalCells(field, intoShadow = true)
        return
    }

    // Step 2: Seed shadow heap with strictly-upstream cells bordering any uncopied passable cell.
    for (r in minR..maxR) {
        val base = r * w
        for (c in minC..maxC) {
            val idx = base + c
            val sc = sCost[idx]
            if (sc >= ChunkedFlowFieldAdapter.INF_COST_F) continue
            var touchesOpen = false
            for (d in 0 until 4) {
                val nc = c + ChunkedFlowFieldAdapter.ORTHO_DX[d]
                val nr = r + ChunkedFlowFieldAdapter.ORTHO_DY[d]
                if (nc !in 0 until w || nr !in 0 until h) continue
                val nIdx = nr * w + nc
                if (sCost[nIdx] >= ChunkedFlowFieldAdapter.INF_COST_F && cf.clearanceRingsAt(nIdx) >= req) {
                    touchesOpen = true
                    break
                }
            }
            if (touchesOpen) {
                field.pushShadowHeap(idx, sc)
            }
        }
    }

    if (field.shadowHeapSize == 0) {
        // All reachable cells were strictly upstream of the changed cells -> finalize swap immediately.
        commitShadowSwap(field)
    }
}

internal fun ChunkedFlowFieldAdapter.commitShadowSwap(field: ChunkedField) {
    val w = field.width
    val h = field.height
    val cf = field.terrain.clearanceField()
    val req = field.requiredRings
    val sCost = field.shadowCost
    val sDirX = field.shadowDirX
    val sDirY = field.shadowDirY
    // Cells strictly upstream of `shadowMinCut - (2.5 * ChunkedFlowFieldAdapter.BASE_STEP_COST + ChunkedFlowFieldAdapter.MAX_CONGESTION_PENALTY + ChunkedFlowFieldAdapter.WIDE_CORRIDOR_YIELD_SURCHARGE)`
    // kept their exact copied `shadowDirX/Y` and cannot be adjacent to any cell whose cost changed during the rebuild.
    val gradGuardMargin = ChunkedFlowFieldAdapter.BASE_STEP_COST * 2.5f + ChunkedFlowFieldAdapter.MAX_CONGESTION_PENALTY.toFloat() + ChunkedFlowFieldAdapter.WIDE_CORRIDOR_YIELD_SURCHARGE
    val minDirtyGradCost = if (flowCostModulator == null &&
        !field.anyModulatorTollActive &&
        !field.forceFullGradRecompute &&
        field.shadowMinCut < ChunkedFlowFieldAdapter.INF_COST_F &&
        field.shadowMinCut > gradGuardMargin
    ) {
        field.shadowMinCut - gradGuardMargin
    } else {
        -1f
    }
    for (r in 0 until h) {
        val base = r * w
        for (c in 0 until w) {
            val idx = base + c
            val sc = sCost[idx]
            if (sc < ChunkedFlowFieldAdapter.INF_COST_F) {
                if (sc >= minDirtyGradCost && cf.clearanceRingsAt(idx) >= req) {
                    recomputeCellGradientOn(field, c, r, sCost, sDirX, sDirY)
                } else if (cf.clearanceRingsAt(idx) < req) {
                    sDirX[idx] = 0f
                    sDirY[idx] = 0f
                }
            } else {
                if (sDirX[idx] != 0f) sDirX[idx] = 0f
                if (sDirY[idx] != 0f) sDirY[idx] = 0f
            }
        }
    }
    val tmpCost = field.cost; field.cost = field.shadowCost; field.shadowCost = tmpCost
    val tmpDx = field.dirX; field.dirX = field.shadowDirX; field.shadowDirX = tmpDx
    val tmpDy = field.dirY; field.dirY = field.shadowDirY; field.shadowDirY = tmpDy
    field.liveValid = true
    field.shadowActive = false
    field.shadowMinCut = ChunkedFlowFieldAdapter.INF_COST_F
    field.forceFullGradRecompute = false
    field.completed = true
    field.chunkDirty.fill(false)
    field.chunkBuilt.fill(true)
}


internal fun ChunkedFlowFieldAdapter.copyChunkFrom(src: ChunkedField, dst: ChunkedField, cx: Int, cy: Int, shiftBias: Float) {
    val r0 = cy * ChunkedFlowFieldAdapter.CHUNK_SIZE
    val r1 = min(dst.height, r0 + ChunkedFlowFieldAdapter.CHUNK_SIZE)
    val c0 = cx * ChunkedFlowFieldAdapter.CHUNK_SIZE
    val c1 = min(dst.width, c0 + ChunkedFlowFieldAdapter.CHUNK_SIZE)
    val w = dst.width
    val dstReused = dst.reusedMask
    for (r in r0 until r1) {
        val start = r * w + c0
        val len = c1 - c0
        for (k in 0 until len) {
            val idx = start + k
            val sc = src.cost[idx]
            dst.cost[idx] = if (sc < ChunkedFlowFieldAdapter.INF_COST_F) sc + shiftBias else ChunkedFlowFieldAdapter.INF_COST_F
            dstReused[idx] = true
        }
        System.arraycopy(src.dirX, start, dst.dirX, start, len)
        System.arraycopy(src.dirY, start, dst.dirY, start, len)
    }
}

