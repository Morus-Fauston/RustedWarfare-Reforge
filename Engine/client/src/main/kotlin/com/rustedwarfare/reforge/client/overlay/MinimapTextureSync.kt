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
    private var effectiveVisualLayers: List<MapVisualLayer> = visualLayers
    private var effectiveResourcePoolFlags: BooleanArray = resourcePoolFlags
    private var lastTileDeltaRevision: Long = 0L
    private var lastTileDeltaCount: Int = 0
    private var lastTileDeltaKnowledgeRev: Long = -1L
    private val appliedTileDeltas = HashMap<Long, com.rustedwarfare.reforge.core.sim.TileCellDeltaObservation>()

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

    private fun applyTileDeltasIfNeeded(frame: SandboxFrame): List<Int> {
        val rev = frame.observation.tileDeltaRevision
        if (rev == 0L && appliedTileDeltas.isEmpty()) return emptyList()
        val deltas = frame.observation.tileDeltas
        val knowledgeRev = frame.observation.knowledge?.revision ?: -1L
        if (rev == lastTileDeltaRevision &&
            knowledgeRev == lastTileDeltaKnowledgeRev &&
            deltas.size == lastTileDeltaCount
        ) {
            return emptyList()
        }
        lastTileDeltaRevision = rev
        lastTileDeltaKnowledgeRev = knowledgeRev
        lastTileDeltaCount = deltas.size
        if (deltas.isEmpty()) return emptyList()
        val changedDeltas = ArrayList<com.rustedwarfare.reforge.core.sim.TileCellDeltaObservation>()
        for (d in deltas) {
            if (d.col !in 0 until widthTiles || d.row !in 0 until heightTiles) continue
            val key = (d.col.toLong() shl 32) or (d.row.toLong() and 0xFFFFFFFFL)
            if (appliedTileDeltas[key] != d) {
                appliedTileDeltas[key] = d
                changedDeltas.add(d)
            }
        }
        if (changedDeltas.isEmpty()) return emptyList()
        val byKind = LinkedHashMap<com.rustedwarfare.reforge.core.content.MapVisualLayerKind, IntArray>(4)
        val names = LinkedHashMap<com.rustedwarfare.reforge.core.content.MapVisualLayerKind, String>(4)
        for (layer in effectiveVisualLayers) {
            byKind[layer.kind] = layer.rawGids
            names[layer.kind] = layer.name
        }
        val groundArr = byKind.getOrPut(com.rustedwarfare.reforge.core.content.MapVisualLayerKind.GROUND) { IntArray(cellCount) }
        names.putIfAbsent(com.rustedwarfare.reforge.core.content.MapVisualLayerKind.GROUND, "Ground")
        val nextPools = effectiveResourcePoolFlags.copyOf()
        val changedIndices = ArrayList<Int>(changedDeltas.size)
        for (d in changedDeltas) {
            val idx = d.row * widthTiles + d.col
            groundArr[idx] = d.groundGid
            if (d.detailsGid != 0 || com.rustedwarfare.reforge.core.content.MapVisualLayerKind.GROUND_DETAILS in byKind) {
                val arr = byKind.getOrPut(com.rustedwarfare.reforge.core.content.MapVisualLayerKind.GROUND_DETAILS) { IntArray(cellCount) }
                names.putIfAbsent(com.rustedwarfare.reforge.core.content.MapVisualLayerKind.GROUND_DETAILS, "GroundDetails")
                arr[idx] = d.detailsGid
            }
            if (d.details2Gid != 0 || com.rustedwarfare.reforge.core.content.MapVisualLayerKind.GROUND_DETAILS_2 in byKind) {
                val arr = byKind.getOrPut(com.rustedwarfare.reforge.core.content.MapVisualLayerKind.GROUND_DETAILS_2) { IntArray(cellCount) }
                names.putIfAbsent(com.rustedwarfare.reforge.core.content.MapVisualLayerKind.GROUND_DETAILS_2, "GroundDetails2")
                arr[idx] = d.details2Gid
            }
            if (d.itemsGid != 0 || com.rustedwarfare.reforge.core.content.MapVisualLayerKind.ITEMS in byKind) {
                val arr = byKind.getOrPut(com.rustedwarfare.reforge.core.content.MapVisualLayerKind.ITEMS) { IntArray(cellCount) }
                names.putIfAbsent(com.rustedwarfare.reforge.core.content.MapVisualLayerKind.ITEMS, "Items")
                arr[idx] = d.itemsGid
            }
            if (idx < nextPools.size) {
                nextPools[idx] = (d.semantics.toInt() and com.rustedwarfare.reforge.core.content.TilesBinCodec.SEM_RESOURCE_POOL) != 0
            }
            stateCache[idx] = -1
            gidCache[idx] = -1
            fullRgbaGidCache[idx] = -1
            changedIndices.add(idx)
        }
        val ordered = ArrayList<MapVisualLayer>(byKind.size)
        for (k in com.rustedwarfare.reforge.core.content.MapVisualLayerKind.values()) {
            val arr = byKind[k] ?: continue
            ordered.add(MapVisualLayer(names[k] ?: k.name, k, arr))
        }
        effectiveVisualLayers = ordered
        effectiveResourcePoolFlags = nextPools
        return changedIndices
    }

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
        val deltaChangedIndices = applyTileDeltasIfNeeded(frame)
        val knowledge = frame.knowledge
        val pz = frame.observation.playableZone?.takeIf { !it.isFullOpen }
        val pzRev = pz?.revision ?: -1L
        val pzChanged = pzRev != lastPlayableZoneRevision
        if (knowledge == null) {
            if (deltaChangedIndices.isNotEmpty() && !pzChanged && initialized && lastNoFogGroundDone && lastKnowledge == null) {
                var dirty = false
                val groundLayer = effectiveVisualLayers.firstOrNull {
                    it.kind == com.rustedwarfare.reforge.core.content.MapVisualLayerKind.GROUND
                }
                for (idx in deltaChangedIndices) {
                    val locked = pz != null && !pz.isPlayableIndex(idx)
                    val known = !locked && frame.isCellKnownAt(idx)
                    val stateByte: Byte = when {
                        locked -> STATE_LOCKED_ZONE
                        !known -> STATE_UNEXPLORED
                        frame.isCellVisibleAt(idx) -> STATE_VISIBLE
                        else -> STATE_EXPLORED_DIM
                    }
                    val rawGid = groundLayer?.rawGidAt(idx) ?: (frame.cellGroundGidAt(idx) ?: 0)
                    val cleanGid = if (known) GroundRules.stripFlipFlags(rawGid) else 0
                    if (updateCell(idx, stateByte, cleanGid, onPixelDirty)) dirty = true
                }
                lastScanCellVisits = deltaChangedIndices.size
                incrementalSyncCount++
                return dirty
            }
            if (deltaChangedIndices.isEmpty() && !pzChanged && initialized && lastNoFogGroundDone && lastKnowledge == null && !frame.isExplicitSyntheticTerrain) {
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
            val groundLayer = effectiveVisualLayers.firstOrNull {
                it.kind == com.rustedwarfare.reforge.core.content.MapVisualLayerKind.GROUND
            }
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
                val rawGid = if (lastTileDeltaRevision > 0L && groundLayer != null) {
                    groundLayer.rawGidAt(idx)
                } else {
                    frame.cellGroundGidAt(idx) ?: 0
                }
                val cleanGid = if (known) GroundRules.stripFlipFlags(rawGid) else 0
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
            if (deltaChangedIndices.isEmpty() && (prev === knowledge ||
                    (prev.revision == knowledge.revision && prev.terrainRevision == knowledge.terrainRevision))
            ) {
                lastKnowledge = knowledge
                lastScanCellVisits = 0
                return false
            }
            var dirty = false
            var visits = 0
            if (prev !== knowledge && (prev.revision != knowledge.revision || prev.terrainRevision != knowledge.terrainRevision)) {
                knowledge.forEachCellChangeFrom(prev) { idx, cell ->
                    visits++
                    if (updateFromKnowledgeCell(idx, cell, pz, onPixelDirty)) {
                        dirty = true
                    }
                }
            }
            for (idx in deltaChangedIndices) {
                visits++
                if (updateFromKnowledgeCell(idx, knowledge.cellAt(idx), pz, onPixelDirty)) {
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
                        visualLayers = effectiveVisualLayers,
                        tileColors = tileColors,
                        isResourcePool = index < effectiveResourcePoolFlags.size && effectiveResourcePoolFlags[index],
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
