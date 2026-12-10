package com.rustedwarfare.reforge.client.render
import com.rustedwarfare.reforge.core.knowledge.CellKnowledge
import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Pure-CPU fog-of-war mask state & dirty-block incremental synchronizer (`ENG-P023-003` H-06):
 * - Decouples static terrain `SpriteCache` lifetime from fog-of-war state so `SandboxGraphics` never disposes or
 *   rebuilds its chunked static terrain `SpriteCache` during fog skirmishes.
 * - Consumes [KnowledgeSnapshot.forEachCellChangeFrom] (`O(Δ)` over dirty 64-cell COW blocks) to update only the
 *   cells whose visibility or exploration changed.
 * - Tracks per-chunk (`32×32`) `known` and `visible` counts so 100%-unexplored chunks skip `SpriteCache.draw(id)`
 *   altogether, and 100%-visible viewports skip drawing the fog mask quad.
 */
internal class TerrainFogMaskSync(
    val widthTiles: Int,
    val heightTiles: Int,
    val chunkTiles: Int = DEFAULT_CHUNK_TILES,
) {
    val cellCount: Int = (widthTiles * heightTiles).coerceAtLeast(0)
    val chunksX: Int = if (widthTiles > 0) (widthTiles + chunkTiles - 1) / chunkTiles else 0
    val chunksY: Int = if (heightTiles > 0) (heightTiles + chunkTiles - 1) / chunkTiles else 0

    private val stateBytes = ByteArray(cellCount) { -1 }
    private val rgbaBuffer = IntArray(cellCount)
    private val chunkCellTotals = IntArray(chunksX * chunksY) { idx ->
        val cx = idx % chunksX
        val cy = idx / chunksX
        val w = minOf(chunkTiles, widthTiles - cx * chunkTiles).coerceAtLeast(0)
        val h = minOf(chunkTiles, heightTiles - cy * chunkTiles).coerceAtLeast(0)
        w * h
    }
    private val chunkKnownCounts = IntArray(chunksX * chunksY)
    private val chunkVisibleCounts = IntArray(chunksX * chunksY)

    var totalKnownCells: Int = 0
        private set
    var totalVisibleCells: Int = 0
        private set
    var initialized: Boolean = false
        private set

    private var lastKnowledge: KnowledgeSnapshot? = null
    private var lastWasNoFog: Boolean = false

    var lastScanCellVisits: Int = 0
        private set
    var incrementalSyncCount: Long = 0L
        private set
    var fullSyncCount: Long = 0L
        private set

    val allKnownAndVisible: Boolean
        get() = initialized && totalVisibleCells == cellCount

    fun stateAt(index: Int): Byte = stateBytes[index]
    fun rgbaAt(index: Int): Int = rgbaBuffer[index]

    fun chunkHasAnyKnownCell(cx: Int, cy: Int): Boolean {
        if (cx !in 0 until chunksX || cy !in 0 until chunksY) return false
        return chunkKnownCounts[cy * chunksX + cx] > 0
    }

    fun viewportNeedsFogOverlay(cMinX: Int, cMaxX: Int, cMinY: Int, cMaxY: Int): Boolean {
        if (!initialized || allKnownAndVisible || chunksX == 0 || chunksY == 0) return false
        val x0 = cMinX.coerceIn(0, chunksX - 1)
        val x1 = cMaxX.coerceIn(0, chunksX - 1)
        val y0 = cMinY.coerceIn(0, chunksY - 1)
        val y1 = cMaxY.coerceIn(0, chunksY - 1)
        for (cy in y0..y1) {
            val rowOff = cy * chunksX
            for (cx in x0..x1) {
                val idx = rowOff + cx
                if (chunkVisibleCounts[idx] < chunkCellTotals[idx]) return true
            }
        }
        return false
    }

    /**
     * Synchronizes fog state against [frame]. Returns `true` if at least one texel changed.
     * [onPixelDirty] is invoked with `(col, row, rgba8888)` for each updated cell.
     */
    fun sync(
        frame: SandboxFrame,
        onPixelDirty: ((col: Int, row: Int, rgba: Int) -> Unit)? = null,
    ): Boolean {
        if (cellCount == 0 || frame.cellCount != cellCount) {
            lastScanCellVisits = 0
            return false
        }
        val knowledge = frame.knowledge
        if (knowledge == null) {
            if (initialized && lastWasNoFog && lastKnowledge == null && !frame.isExplicitSyntheticTerrain && allKnownAndVisible) {
                lastScanCellVisits = 0
                return false
            }
            var dirty = false
            var visits = 0
            for (idx in 0 until cellCount) {
                visits++
                val nextState = when {
                    !frame.isCellKnownAt(idx) -> STATE_UNEXPLORED
                    frame.isCellVisibleAt(idx) -> STATE_VISIBLE
                    else -> STATE_EXPLORED_DIM
                }
                if (applyCellState(idx, nextState, onPixelDirty)) dirty = true
            }
            initialized = true
            lastKnowledge = null
            lastWasNoFog = true
            lastScanCellVisits = visits
            fullSyncCount++
            return dirty
        }

        val prev = lastKnowledge
        if (initialized && prev != null &&
            prev.worldId == knowledge.worldId &&
            prev.playerId == knowledge.playerId &&
            prev.width == knowledge.width &&
            prev.height == knowledge.height
        ) {
            if (prev === knowledge ||
                (prev.revision == knowledge.revision && prev.terrainRevision == knowledge.terrainRevision)
            ) {
                lastKnowledge = knowledge
                lastScanCellVisits = 0
                return false
            }
            var dirty = false
            var visits = 0
            knowledge.forEachCellChangeFrom(prev) { idx, cell ->
                visits++
                if (applyCellState(idx, stateForCell(cell), onPixelDirty)) {
                    dirty = true
                }
            }
            lastKnowledge = knowledge
            lastWasNoFog = false
            lastScanCellVisits = visits
            incrementalSyncCount++
            return dirty
        }

        var dirty = false
        var visits = 0
        for (idx in 0 until cellCount) {
            visits++
            val cell = knowledge.cellAt(idx)
            if (applyCellState(idx, stateForCell(cell), onPixelDirty)) {
                dirty = true
            }
        }
        initialized = true
        lastKnowledge = knowledge
        lastWasNoFog = false
        lastScanCellVisits = visits
        fullSyncCount++
        return dirty
    }

    private fun stateForCell(cell: CellKnowledge): Byte = when {
        cell.lastKnownGroundGid == null -> STATE_UNEXPLORED
        cell.visible -> STATE_VISIBLE
        else -> STATE_EXPLORED_DIM
    }

    private fun applyCellState(
        index: Int,
        nextState: Byte,
        onPixelDirty: ((col: Int, row: Int, rgba: Int) -> Unit)?,
    ): Boolean {
        val prevState = stateBytes[index]
        if (prevState == nextState) return false
        val col = index % widthTiles
        val row = index / widthTiles
        val chunkIdx = (row / chunkTiles) * chunksX + (col / chunkTiles)

        if (prevState >= STATE_EXPLORED_DIM) {
            totalKnownCells--
            chunkKnownCounts[chunkIdx]--
        }
        if (prevState == STATE_VISIBLE) {
            totalVisibleCells--
            chunkVisibleCounts[chunkIdx]--
        }
        if (nextState >= STATE_EXPLORED_DIM) {
            totalKnownCells++
            chunkKnownCounts[chunkIdx]++
        }
        if (nextState == STATE_VISIBLE) {
            totalVisibleCells++
            chunkVisibleCounts[chunkIdx]++
        }

        stateBytes[index] = nextState
        val rgba = when (nextState) {
            STATE_UNEXPLORED -> RGBA_UNEXPLORED
            STATE_EXPLORED_DIM -> RGBA_EXPLORED_DIM
            else -> RGBA_VISIBLE
        }
        rgbaBuffer[index] = rgba
        onPixelDirty?.invoke(col, row, rgba)
        return true
    }

    companion object {
        const val DEFAULT_CHUNK_TILES: Int = 32
        const val STATE_UNEXPLORED: Byte = 0
        const val STATE_EXPLORED_DIM: Byte = 1
        const val STATE_VISIBLE: Byte = 2

        /** Pitch-black fog matching `TacticalBattlefieldOverlay` map fog base (`0.027f, 0.035f, 0.043f, 1.0f`). */
        const val RGBA_UNEXPLORED: Int = (7 shl 24) or (9 shl 16) or (11 shl 8) or 0xFF
        /** `alpha = 179/255` (`~0.702f`) -> multiplies underlying static terrain RGB by `~0.30f` (exact match to `shade = 0.3f`). */
        const val RGBA_EXPLORED_DIM: Int = 0x000000B3
        /** Fully transparent over live visible cells (`1.0f` terrain brightness). */
        const val RGBA_VISIBLE: Int = 0x00000000
    }
}
