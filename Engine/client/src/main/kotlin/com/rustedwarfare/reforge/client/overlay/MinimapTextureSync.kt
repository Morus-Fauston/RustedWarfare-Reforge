package com.rustedwarfare.reforge.client.overlay
import com.rustedwarfare.reforge.core.content.GroundRules
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.knowledge.CellKnowledge
import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Pure-CPU minimap pixel compositor & dirty-block incremental synchronizer (`ENG-P023-003` H-06):
 * - Directly consumes [KnowledgeSnapshot.forEachCellChangeFrom] so unchanged 64-cell COW blocks are skipped in `O(1)`
 *   pointer comparisons (`beforeBlock === afterBlock`), eliminating `122,500`-cell per-frame scans.
 * - Caches full-brightness composited cell RGBA per `(cellIndex, cleanGid)` so toggling between `visible` and
 *   `explored dim` (`darkenRgba(full, 0.45f)`) avoids re-running multi-layer `compositeCellRgb`.
 */
internal class MinimapTextureSync(
    val widthTiles: Int,
    val heightTiles: Int,
    private val visualLayers: List<MapVisualLayer>,
    private val tileColors: Map<Int, TileAverageColor>,
    private val resourcePoolFlags: BooleanArray,
) {
    val cellCount: Int = (widthTiles * heightTiles).coerceAtLeast(0)
    private val stateCache = ByteArray(cellCount) { -1 }
    private val gidCache = IntArray(cellCount) { -1 }
    private val fullRgbaGidCache = IntArray(cellCount) { -1 }
    private val fullRgbaCache = IntArray(cellCount)
    private val currentRgba = IntArray(cellCount) { RGBA_UNEXPLORED }

    var initialized: Boolean = false
        private set
    private var lastKnowledge: KnowledgeSnapshot? = null
    private var lastNoFogGroundDone: Boolean = false
    private var lastPlayableZoneRevision: Long = Long.MIN_VALUE

    var lastScanCellVisits: Int = 0
        private set
    var incrementalSyncCount: Long = 0L
        private set
    var fullSyncCount: Long = 0L
        private set

    fun rgbaAt(index: Int): Int = currentRgba[index]

    /**
     * Synchronizes minimap RGBA pixels against [frame]. Returns `true` if at least one pixel changed.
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
        val pz = frame.observation.playableZone?.takeIf { !it.isFullOpen }
        val pzRev = pz?.revision ?: -1L
        val pzChanged = pzRev != lastPlayableZoneRevision
        if (knowledge == null) {
            if (!pzChanged && initialized && lastNoFogGroundDone && lastKnowledge == null && !frame.isExplicitSyntheticTerrain) {
                if (frame.isCellKnownAt(0) && frame.isCellVisibleAt(0)) {
                    val sampleGid0 = frame.cellGroundGidAt(0)?.let(GroundRules::stripFlipFlags) ?: 0
                    if (gidCache[0] == sampleGid0) {
                        lastScanCellVisits = 0
                        return false
                    }
                }
            }
            var dirty = false
            var visits = 0
            for (idx in 0 until cellCount) {
                visits++
                val locked = pz != null && !pz.isPlayableIndex(idx)
                val known = !locked && frame.isCellKnownAt(idx)
                val stateByte: Byte = when {
                    locked -> STATE_LOCKED_ZONE
                    !known -> STATE_UNEXPLORED
                    frame.isCellVisibleAt(idx) -> STATE_VISIBLE
                    else -> STATE_EXPLORED_DIM
                }
                val cleanGid = if (known) (frame.cellGroundGidAt(idx)?.let(GroundRules::stripFlipFlags) ?: 0) else 0
                if (updateCell(idx, stateByte, cleanGid, onPixelDirty)) dirty = true
            }
            initialized = true
            lastKnowledge = null
            lastNoFogGroundDone = true
            lastPlayableZoneRevision = pzRev
            lastScanCellVisits = visits
            fullSyncCount++
            return dirty
        }

        val prev = lastKnowledge
        if (!pzChanged && initialized && prev != null &&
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
                if (updateFromKnowledgeCell(idx, cell, pz, onPixelDirty)) {
                    dirty = true
                }
            }
            lastKnowledge = knowledge
            lastNoFogGroundDone = false
            lastScanCellVisits = visits
            incrementalSyncCount++
            return dirty
        }

        var dirty = false
        var visits = 0
        for (idx in 0 until cellCount) {
            visits++
            if (updateFromKnowledgeCell(idx, knowledge.cellAt(idx), pz, onPixelDirty)) {
                dirty = true
            }
        }
        initialized = true
        lastKnowledge = knowledge
        lastNoFogGroundDone = false
        lastPlayableZoneRevision = pzRev
        lastScanCellVisits = visits
        fullSyncCount++
        return dirty
    }

    private fun updateFromKnowledgeCell(
        index: Int,
        cell: CellKnowledge,
        pz: com.rustedwarfare.reforge.core.sim.PlayableZoneObservation?,
        onPixelDirty: ((col: Int, row: Int, rgba: Int) -> Unit)?,
    ): Boolean {
        if (pz != null && !pz.isPlayableIndex(index)) {
            return updateCell(index, STATE_LOCKED_ZONE, 0, onPixelDirty)
        }
        val rawGid = cell.lastKnownGroundGid
        val stateByte: Byte = when {
            rawGid == null -> STATE_UNEXPLORED
            cell.visible -> STATE_VISIBLE
            else -> STATE_EXPLORED_DIM
        }
        val cleanGid = if (rawGid != null) GroundRules.stripFlipFlags(rawGid) else 0
        return updateCell(index, stateByte, cleanGid, onPixelDirty)
    }

    private fun updateCell(
        index: Int,
        stateByte: Byte,
        cleanGid: Int,
        onPixelDirty: ((col: Int, row: Int, rgba: Int) -> Unit)?,
    ): Boolean {
        if (stateCache[index] == stateByte && gidCache[index] == cleanGid) return false
        stateCache[index] = stateByte
        gidCache[index] = cleanGid
        val col = index % widthTiles
        val row = index / widthTiles
        val rgba = when (stateByte) {
            STATE_UNEXPLORED -> RGBA_UNEXPLORED
            STATE_LOCKED_ZONE -> if (((col + row) and 1) == 0) RGBA_LOCKED_STEEL_STRIPE else RGBA_LOCKED_STEEL_DARK
            else -> {
                val full = if (fullRgbaGidCache[index] == cleanGid) {
                    fullRgbaCache[index]
                } else {
                    TerrainTileColorSampler.compositeCellRgb(
                        cellIndex = index,
                        groundGid = cleanGid,
                        visualLayers = visualLayers,
                        tileColors = tileColors,
                        isResourcePool = index < resourcePoolFlags.size && resourcePoolFlags[index],
                    ).also {
                        fullRgbaGidCache[index] = cleanGid
                        fullRgbaCache[index] = it
                    }
                }
                if (stateByte == STATE_VISIBLE) full else TerrainTileColorSampler.darkenRgba(full, 0.45f)
            }
        }
        currentRgba[index] = rgba
        onPixelDirty?.invoke(col, row, rgba)
        return true
    }

    companion object {
        private const val STATE_UNEXPLORED: Byte = 0
        private const val STATE_EXPLORED_DIM: Byte = 1
        private const val STATE_VISIBLE: Byte = 2
        private const val STATE_LOCKED_ZONE: Byte = 3
        const val RGBA_UNEXPLORED: Int = 0x000000FF
        const val RGBA_LOCKED_STEEL_DARK: Int = 0x151F2AFF
        const val RGBA_LOCKED_STEEL_STRIPE: Int = 0x2B3D4FFF
    }
}
