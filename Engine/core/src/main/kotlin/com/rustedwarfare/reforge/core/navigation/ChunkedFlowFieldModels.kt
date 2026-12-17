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


internal class WavefrontHeap internal constructor(
    internal var keys: FloatArray,
    internal var cells: IntArray,
    var size: Int,
) {
    constructor(initialCapacity: Int = 256) : this(
        FloatArray(initialCapacity),
        IntArray(initialCapacity),
        0,
    )

    fun push(cell: Int, priority: Float) {
        if (size >= keys.size) {
            val nextCap = max(256, keys.size * 2)
            keys = keys.copyOf(nextCap)
            cells = cells.copyOf(nextCap)
        }
        var idx = size++
        while (idx > 0) {
            val parent = (idx - 1) ushr 1
            if (keys[parent] <= priority) break
            keys[idx] = keys[parent]
            cells[idx] = cells[parent]
            idx = parent
        }
        keys[idx] = priority
        cells[idx] = cell
    }

    fun peekKey(): Float = keys[0]

    fun clear() {
        size = 0
    }

    fun popCell(): Int {
        val top = cells[0]
        size--
        if (size > 0) {
            val lastKey = keys[size]
            val lastCell = cells[size]
            var idx = 0
            val half = size ushr 1
            while (idx < half) {
                var child = (idx shl 1) + 1
                val right = child + 1
                if (right < size && keys[right] < keys[child]) child = right
                if (lastKey <= keys[child]) break
                keys[idx] = keys[child]
                cells[idx] = cells[child]
                idx = child
            }
            keys[idx] = lastKey
            cells[idx] = lastCell
        }
        return top
    }

    fun copy(): WavefrontHeap = WavefrontHeap(
        keys = if (size == 0) FloatArray(min(64, keys.size.coerceAtLeast(16))) else keys.copyOf(max(16, size)),
        cells = if (size == 0) IntArray(min(64, cells.size.coerceAtLeast(16))) else cells.copyOf(max(16, size)),
        size = size,
    )
}

internal class ChunkedField internal constructor(
    val key: ChunkedFlowFieldAdapter.FieldKey,
    val width: Int,
    val height: Int,
    val tileWidth: Int,
    val tileHeight: Int,
    val chunksX: Int,
    val chunksY: Int,
    val requiredRings: Int,
    val wideCorridorRings: Int,
    var terrain: PlanningTerrain,
    val goalWorld: Position,
    var effectiveGoalWorld: Position,
    var goalWasNearestFallback: Boolean,
    var lastAccessStep: Long,
    var completed: Boolean,
    var totalExpansions: Long,
    var dirtyRebuildCount: Int,
    var reusedTrunkChunks: Int,
    var initialDiagnosticEmitted: Boolean,
    var terrainRebuildCount: Int,
    var reportedTerrainRebuilds: Int,
    var cost: FloatArray,
    var dirX: FloatArray,
    var dirY: FloatArray,
    var liveValid: Boolean,
    val chunkDirty: BooleanArray,
    val chunkBuilt: BooleanArray,
    var gateThroatMask: TopologyBitMask,
    var wideYieldMask: TopologyBitMask,
    val congestionPenalty: ShortArray,
    var anyCongestionActive: Boolean,
    var liveHeap: WavefrontHeap,
    var reusedMask: BooleanArray,
    var hasReusedMask: Boolean,
    var shadowActive: Boolean,
    var shadowMinCut: Float,
    var shadowCost: FloatArray,
    var shadowDirX: FloatArray,
    var shadowDirY: FloatArray,
    var shadowHeap: WavefrontHeap?,
    var activeSubscribers: Int,
    var anyModulatorTollActive: Boolean = false,
    var forceFullGradRecompute: Boolean = false,
) {
    val cellCount: Int = width * height
    val heapSize: Int get() = liveHeap.size
    val shadowHeapSize: Int get() = shadowHeap?.size ?: 0

    // Reusable per-field sparse congestion refresh buffers (zero 350x350 full-map scans)
    var activeCongestionCells: IntArray = ChunkedFlowFieldAdapter.EMPTY_INT_ARRAY
    var activeCongestionCount: Int = 0
    // Ephemeral per-call counter used strictly inside advanceP1Budget (never persisted across steps)
    @Transient
    var pendingSubs: Int = 0

    fun addActiveCongestionCell(idx: Int) {
        for (i in 0 until activeCongestionCount) {
            if (activeCongestionCells[i] == idx) return
        }
        if (activeCongestionCount >= activeCongestionCells.size) {
            val nextCap = max(16, activeCongestionCells.size * 2)
            activeCongestionCells = activeCongestionCells.copyOf(nextCap)
        }
        activeCongestionCells[activeCongestionCount++] = idx
    }

    fun ensureShadowBuffers(acquire: (Int) -> FloatArray = { FloatArray(it) }) {
        if (shadowCost.size != cellCount) {
            shadowCost = acquire(cellCount).also { it.fill(ChunkedFlowFieldAdapter.INF_COST_F) }
            shadowDirX = acquire(cellCount).also { it.fill(0f) }
            shadowDirY = acquire(cellCount).also { it.fill(0f) }
        }
        if (shadowHeap == null) {
            shadowHeap = WavefrontHeap()
        }
    }

    fun pushHeap(cell: Int, priority: Float) = liveHeap.push(cell, priority)
    fun peekHeapKey(): Float = liveHeap.peekKey()
    fun clearHeap() = liveHeap.clear()
    fun popHeapCell(): Int = liveHeap.popCell()

    fun pushShadowHeap(cell: Int, priority: Float) {
        (shadowHeap ?: WavefrontHeap().also { shadowHeap = it }).push(cell, priority)
    }
    fun peekShadowHeapKey(): Float = checkNotNull(shadowHeap).peekKey()
    fun clearShadowHeap() { shadowHeap?.clear() }
    fun popShadowHeapCell(): Int = checkNotNull(shadowHeap).popCell()

    fun copyForRollback(): ChunkedField = ChunkedField(
        key = key,
        width = width,
        height = height,
        tileWidth = tileWidth,
        tileHeight = tileHeight,
        chunksX = chunksX,
        chunksY = chunksY,
        requiredRings = requiredRings,
        wideCorridorRings = wideCorridorRings,
        terrain = terrain,
        goalWorld = goalWorld,
        effectiveGoalWorld = effectiveGoalWorld,
        goalWasNearestFallback = goalWasNearestFallback,
        lastAccessStep = lastAccessStep,
        completed = completed,
        totalExpansions = totalExpansions,
        dirtyRebuildCount = dirtyRebuildCount,
        reusedTrunkChunks = reusedTrunkChunks,
        initialDiagnosticEmitted = initialDiagnosticEmitted,
        terrainRebuildCount = terrainRebuildCount,
        reportedTerrainRebuilds = reportedTerrainRebuilds,
        cost = cost.copyOf(),
        dirX = dirX.copyOf(),
        dirY = dirY.copyOf(),
        liveValid = liveValid,
        chunkDirty = chunkDirty.copyOf(),
        chunkBuilt = chunkBuilt.copyOf(),
        gateThroatMask = gateThroatMask,
        wideYieldMask = wideYieldMask,
        congestionPenalty = congestionPenalty.copyOf(),
        anyCongestionActive = anyCongestionActive,
        liveHeap = liveHeap.copy(),
        reusedMask = if (hasReusedMask && reusedMask.isNotEmpty()) reusedMask.copyOf() else ChunkedFlowFieldAdapter.EMPTY_BOOLEAN_ARRAY,
        hasReusedMask = hasReusedMask,
        shadowActive = shadowActive,
        shadowMinCut = shadowMinCut,
        shadowCost = if (shadowActive && shadowCost.isNotEmpty()) shadowCost.copyOf() else ChunkedFlowFieldAdapter.EMPTY_FLOAT_ARRAY,
        shadowDirX = if (shadowActive && shadowDirX.isNotEmpty()) shadowDirX.copyOf() else ChunkedFlowFieldAdapter.EMPTY_FLOAT_ARRAY,
        shadowDirY = if (shadowActive && shadowDirY.isNotEmpty()) shadowDirY.copyOf() else ChunkedFlowFieldAdapter.EMPTY_FLOAT_ARRAY,
        shadowHeap = if (shadowActive) shadowHeap?.copy() else null,
        activeSubscribers = activeSubscribers,
        anyModulatorTollActive = anyModulatorTollActive,
        forceFullGradRecompute = forceFullGradRecompute,
    ).also { copy ->
        if (activeCongestionCount > 0) {
            copy.activeCongestionCells = activeCongestionCells.copyOf(activeCongestionCount)
            copy.activeCongestionCount = activeCongestionCount
        }
    }

    companion object {
        fun create(
            key: ChunkedFlowFieldAdapter.FieldKey,
            width: Int,
            height: Int,
            tileWidth: Int,
            tileHeight: Int,
            chunksX: Int,
            chunksY: Int,
            requiredRings: Int,
            wideCorridorRings: Int,
            terrain: PlanningTerrain,
            goalWorld: Position,
            effectiveGoalWorld: Position,
            goalWasNearestFallback: Boolean,
            lastAccessStep: Long,
        ): ChunkedField {
            val cellCount = width * height
            val gateMask = terrain.gateThroatBits()
            val wideMask = terrain.wideYieldBits(wideCorridorRings, key.smallYieldsWideCorridor)
            return ChunkedField(
                key = key,
                width = width,
                height = height,
                tileWidth = tileWidth,
                tileHeight = tileHeight,
                chunksX = chunksX,
                chunksY = chunksY,
                requiredRings = requiredRings,
                wideCorridorRings = wideCorridorRings,
                terrain = terrain,
                goalWorld = goalWorld,
                effectiveGoalWorld = effectiveGoalWorld,
                goalWasNearestFallback = goalWasNearestFallback,
                lastAccessStep = lastAccessStep,
                completed = false,
                totalExpansions = 0L,
                dirtyRebuildCount = 0,
                reusedTrunkChunks = 0,
                initialDiagnosticEmitted = false,
                terrainRebuildCount = 0,
                reportedTerrainRebuilds = 0,
                cost = FloatArray(cellCount) { ChunkedFlowFieldAdapter.INF_COST_F },
                dirX = FloatArray(cellCount),
                dirY = FloatArray(cellCount),
                liveValid = false,
                chunkDirty = BooleanArray(chunksX * chunksY) { true },
                chunkBuilt = BooleanArray(chunksX * chunksY) { false },
                gateThroatMask = gateMask,
                wideYieldMask = wideMask,
                congestionPenalty = ShortArray(cellCount),
                anyCongestionActive = false,
                liveHeap = WavefrontHeap(),
                reusedMask = ChunkedFlowFieldAdapter.EMPTY_BOOLEAN_ARRAY,
                hasReusedMask = false,
                shadowActive = false,
                shadowMinCut = ChunkedFlowFieldAdapter.INF_COST_F,
                shadowCost = ChunkedFlowFieldAdapter.EMPTY_FLOAT_ARRAY,
                shadowDirX = ChunkedFlowFieldAdapter.EMPTY_FLOAT_ARRAY,
                shadowDirY = ChunkedFlowFieldAdapter.EMPTY_FLOAT_ARRAY,
                shadowHeap = null,
                activeSubscribers = 0,
            )
        }
    }
}

