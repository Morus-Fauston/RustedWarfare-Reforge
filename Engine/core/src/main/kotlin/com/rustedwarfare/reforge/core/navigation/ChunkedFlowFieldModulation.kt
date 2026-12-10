package com.rustedwarfare.reforge.core.navigation

import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max

/**
 * Step-refresh modulation host bridge for [ChunkedFlowFieldAdapter].
 *
 * Exposes read-only flow-field queries and rollback-safe monotonic rebuild triggers to external
 * [FlowCostModulator.onStepRefresh] plugins without leaking internal mutable wavefront buffers.
 */
internal fun ChunkedFlowFieldAdapter.dispatchModulatorStepRefresh(
    stepIndex: Long,
    spatialIndex: WorldSpatialIndex,
    movementHost: UnitMovementHost?,
    fieldList: ArrayList<ChunkedField>,
) {
    val mod = flowCostModulator ?: return
    val host = movementHost ?: return
    if (fieldList.isEmpty()) return
    spatialIndex.ensureFrozenReady()
    val soa = spatialIndex.soaSnapshot()
    val soaView = NavStepSoAReadOnlyAdapter(host, soa, terrain = null)
    val modHost = ChunkedFlowFieldModulationHostImpl(this, fieldList)
    mod.onStepRefresh(stepIndex, soaView, modHost)
}

private class ChunkedFlowFieldModulationHostImpl(
    private val adapter: ChunkedFlowFieldAdapter,
    private val fieldList: ArrayList<ChunkedField>,
) : FlowFieldModulationHost {
    private var cachedKeys: List<ActiveFlowFieldKey>? = null

    private fun toPublicKey(k: ChunkedFlowFieldAdapter.FieldKey): ActiveFlowFieldKey =
        ActiveFlowFieldKey(
            ownerPlayerId = k.ownerId,
            movementType = k.movementType,
            clearanceBand = k.clearanceBand,
            goalCol = k.goalCol,
            goalRow = k.goalRow,
            smallYieldsWideCorridor = k.smallYieldsWideCorridor,
            sourceComponentId = k.sourceComponentId,
        )

    private fun toInternalKey(k: ActiveFlowFieldKey): ChunkedFlowFieldAdapter.FieldKey =
        ChunkedFlowFieldAdapter.FieldKey(
            ownerId = k.ownerPlayerId,
            movementType = k.movementType,
            clearanceBand = k.clearanceBand,
            goalCol = k.goalCol,
            goalRow = k.goalRow,
            smallYieldsWideCorridor = k.smallYieldsWideCorridor,
            sourceComponentId = k.sourceComponentId,
        )

    override fun activeFields(): List<ActiveFlowFieldKey> {
        cachedKeys?.let { return it }
        val keys = ArrayList<ActiveFlowFieldKey>(fieldList.size)
        for (i in 0 until fieldList.size) {
            keys.add(toPublicKey(fieldList[i].key))
        }
        cachedKeys = keys
        return keys
    }

    override fun authorizedTerrain(field: ActiveFlowFieldKey): AuthorizedNavigationTerrain? =
        adapter.fields[toInternalKey(field)]?.terrain

    override fun sampleFlowDirection(
        field: ActiveFlowFieldKey,
        worldX: Double,
        worldY: Double,
        outDir2: DoubleArray,
    ): Boolean {
        require(outDir2.size >= 2) { "outDir2 must have length >= 2" }
        if (!worldX.isFinite() || !worldY.isFinite()) return false
        val f = adapter.fields[toInternalKey(field)] ?: return false
        val w = f.width
        val h = f.height
        val tw = f.tileWidth.toDouble()
        val th = f.tileHeight.toDouble()
        if (worldX < 0.0 || worldY < 0.0 || worldX >= w * tw || worldY >= h * th) return false
        val col = floor(worldX / tw).toInt().coerceIn(0, w - 1)
        val row = floor(worldY / th).toInt().coerceIn(0, h - 1)
        val idx = row * w + col
        if (f.cost[idx] >= ChunkedFlowFieldAdapter.INF_COST_F) return false
        val dx = f.dirX[idx].toDouble()
        val dy = f.dirY[idx].toDouble()
        val len = hypot(dx, dy)
        if (len <= 1e-6) return false
        outDir2[0] = dx / len
        outDir2[1] = dy / len
        return true
    }

    override fun sampleCellCost(field: ActiveFlowFieldKey, col: Int, row: Int): Float {
        val f = adapter.fields[toInternalKey(field)] ?: return Float.POSITIVE_INFINITY
        if (col !in 0 until f.width || row !in 0 until f.height) return Float.POSITIVE_INFINITY
        val c = f.cost[row * f.width + col]
        return if (c >= ChunkedFlowFieldAdapter.INF_COST_F) Float.POSITIVE_INFINITY else c
    }

    override fun notifyCostChanged(
        field: ActiveFlowFieldKey,
        minChangedCost: Float,
        modulatorTollActive: Boolean,
    ) {
        val internalKey = toInternalKey(field)
        val target = adapter.fields[internalKey] ?: return
        adapter.recordFieldMutation(internalKey)
        target.anyModulatorTollActive = modulatorTollActive
        target.forceFullGradRecompute = true
        val safeCut = if (minChangedCost.isFinite() && minChangedCost > 0f) {
            max(0f, minChangedCost - ChunkedFlowFieldAdapter.BASE_STEP_COST * 1.5f)
        } else {
            0f
        }
        if (target.liveValid) {
            adapter.startShadowMonotonicRebuild(target, safeCut, terrainChanged = false)
        } else {
            restartLiveWavefrontFromCut(target, safeCut)
        }
    }

    private fun restartLiveWavefrontFromCut(field: ChunkedField, cCut: Float) {
        val w = field.width
        val h = field.height
        val cf = field.terrain.clearanceField()
        val req = field.requiredRings
        if (cCut <= 1e-3f) {
            field.cost.fill(ChunkedFlowFieldAdapter.INF_COST_F)
            field.dirX.fill(0f)
            field.dirY.fill(0f)
            field.hasReusedMask = false
            field.reusedMask = ChunkedFlowFieldAdapter.EMPTY_BOOLEAN_ARRAY
            field.clearHeap()
            field.completed = false
            adapter.seedGoalCells(field, intoShadow = false)
            return
        }
        val costArr = field.cost
        for (i in 0 until field.cellCount) {
            if (costArr[i] >= cCut) {
                costArr[i] = ChunkedFlowFieldAdapter.INF_COST_F
                field.dirX[i] = 0f
                field.dirY[i] = 0f
            }
        }
        field.clearHeap()
        field.completed = false
        var pushed = 0
        for (r in 0 until h) {
            val base = r * w
            for (c in 0 until w) {
                val idx = base + c
                val own = costArr[idx]
                if (own >= cCut) continue
                var touchesOpen = false
                for (d in 0 until 4) {
                    val nc = c + ChunkedFlowFieldAdapter.ORTHO_DX[d]
                    val nr = r + ChunkedFlowFieldAdapter.ORTHO_DY[d]
                    if (nc in 0 until w && nr in 0 until h) {
                        val nIdx = nr * w + nc
                        if (cf.clearanceRingsAt(nIdx) >= req && costArr[nIdx] >= ChunkedFlowFieldAdapter.INF_COST_F) {
                            touchesOpen = true
                            break
                        }
                    }
                }
                if (touchesOpen) {
                    field.pushHeap(idx, own)
                    pushed++
                }
            }
        }
        if (pushed == 0) {
            adapter.seedGoalCells(field, intoShadow = false)
        }
    }
}
