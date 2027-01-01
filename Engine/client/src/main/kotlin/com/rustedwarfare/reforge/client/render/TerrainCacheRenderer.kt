package com.rustedwarfare.reforge.client.render
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.SpriteCache
import com.badlogic.gdx.math.Matrix4
import com.rustedwarfare.reforge.core.content.GroundRules
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Deep module owning static chunked terrain [SpriteCache] construction, incremental fog-of-war mask
 * texture synchronization, and fallback dynamic tile rendering (`ENG-P024-006`).
 */
internal class TerrainCacheRenderer(
    private val resources: SandboxRenderResources,
    private val projection: MapProjection,
    private val atlases: BattlefieldAtlasStore,
    private val onEnsureDynamicTileGidsLoaded: (Set<Int>) -> Unit = {},
) {
    private val fogMaskSync = TerrainFogMaskSync(resources.widthTiles, resources.heightTiles, TERRAIN_CACHE_CHUNK_TILES)
    private val fogEffectShader = FogEffectShaderHolder()
    private var fogMaskPixmap: Pixmap? = null
    private var fogMaskTexture: Texture? = null
    private var lockedZoneHatchTexture: Texture? = null
    private var terrainCacheBuilt: Boolean = false
    private var terrainSpriteCache: SpriteCache? = null
    private var terrainChunkIds: IntArray = IntArray(0)
    private var dirtyChunkCaches: Array<SpriteCache?> = emptyArray()
    private var dirtyChunkIds: IntArray = IntArray(0)
    private var effectiveVisualLayers: List<MapVisualLayer>? = null
    private var lastAppliedTileDeltaRevision: Long = 0L
    private var lastAppliedTileDeltaCount: Int = 0
    private var lastAppliedKnowledgeRevision: Long = -1L
    private val appliedTileDeltas = HashMap<Long, com.rustedwarfare.reforge.core.sim.TileCellDeltaObservation>()
    private var terrainChunksX: Int = 0
    private var terrainChunksY: Int = 0
    private val terrainCacheTransform = Matrix4()

    var terrainSpriteCacheBuildCount: Int = 0
        private set

    var dirtyChunkRebuildCount: Int = 0
        private set

    var lastRebuiltDirtyChunks: Set<Pair<Int, Int>> = emptySet()
        private set

    val isStaticTerrainCacheActive: Boolean
        get() = terrainSpriteCache != null

    val fogMaskLastScanCellVisits: Int
        get() = fogMaskSync.lastScanCellVisits

    internal val activeFogMistTimeSec: Float
        get() = fogEffectShader.controller.mistTimeSec

    internal val isDynamicMistFallbackActive: Boolean
        get() = fogEffectShader.controller.shaderFallbackActive

    fun drawTerrain(
        batch: SpriteBatch,
        frame: SandboxFrame,
        fogEffectMode: FogEffectMode = FogEffectMode.DYNAMIC_MIST,
        paused: Boolean = false,
        deltaSec: Float = 0f,
    ) {
        val mistTimeSec = fogEffectShader.controller.advance(deltaSec, paused, fogEffectMode)
        val bounds = TerrainTileColorSampler.visibleBounds(
            projection, resources.widthTiles, resources.heightTiles, resources.tileWidth, resources.tileHeight, padTiles = 1,
        )
        val dirtyChunksThisFrame = syncDynamicTileDeltas(frame)
        val layers = effectiveVisualLayers ?: resources.visualLayers
        val hasVisualLayers = layers.isNotEmpty() && frame.cellCount == resources.widthTiles * resources.heightTiles
        if (hasVisualLayers && !frame.isExplicitSyntheticTerrain && Gdx.gl != null && tryDrawCachedStaticTerrain(
                batch, frame, bounds.minCol, bounds.maxCol, bounds.minRow, bounds.maxRow, layers,
                fogEffectMode, mistTimeSec, dirtyChunksThisFrame,
            )
        ) {
            drawPlayableZoneSteelHatchOverlay(batch, frame, bounds.minCol, bounds.maxCol, bounds.minRow, bounds.maxRow)
            return
        }
        val drawW = (resources.tileWidth * projection.scale).toFloat()
        val drawH = (resources.tileHeight * projection.scale).toFloat()
        val tileArr = atlases.tileByGid
        val tileArrSize = tileArr.size
        var lastShade = -1f
        if (hasVisualLayers) {
            val widthTiles = resources.widthTiles
            val tileW = resources.tileWidth.toDouble()
            val tileH = resources.tileHeight.toDouble()
            val minCol = bounds.minCol
            val maxCol = bounds.maxCol
            val minRow = bounds.minRow
            val maxRow = bounds.maxRow
            val startX = projection.x(minCol.toDouble() * tileW)
            val groundLayer = layers.firstOrNull { it.kind == MapVisualLayerKind.GROUND }
            for (layerIdx in 0 until layers.size) {
                val layer = layers[layerIdx]
                val isGround = layer === groundLayer
                for (row in minRow..maxRow) {
                    val rowOffset = row * widthTiles
                    val y = projection.y((row + 1.0) * tileH)
                    var x = startX
                    for (col in minCol..maxCol) {
                        val index = rowOffset + col
                        val rawGid: Int
                        val visibleCell: Boolean
                        if (isGround) {
                            if (!frame.isCellKnownAt(index)) { x += drawW; continue }
                            val cellGid = frame.cellGroundGidAt(index)
                            if (cellGid == null) { x += drawW; continue }
                            visibleCell = frame.isCellVisibleAt(index)
                            val layerRaw = layer.rawGidAt(index)
                            rawGid = if (layerRaw == cellGid || GroundRules.stripFlipFlags(layerRaw) == GroundRules.stripFlipFlags(cellGid)) {
                                layerRaw
                            } else {
                                cellGid
                            }
                        } else {
                            val layerRaw = layer.rawGidAt(index)
                            if (layerRaw == 0 || !frame.isCellKnownAt(index)) { x += drawW; continue }
                            visibleCell = frame.isCellVisibleAt(index)
                            rawGid = layerRaw
                        }
                        val flags = GroundRules.flipFlags(rawGid)
                        val cleanGid = if (flags == 0) rawGid else GroundRules.stripFlipFlags(rawGid)
                        if (cleanGid == 0) { x += drawW; continue }
                        val region = if (cleanGid in 0 until tileArrSize) tileArr[cleanGid] else atlases.tiles[cleanGid]
                        if (region == null) { x += drawW; continue }
                        val shade = if (visibleCell) 1f else 0.3f
                        if (shade != lastShade) {
                            batch.setColor(shade, shade, shade, 1f)
                            lastShade = shade
                        }
                        if (flags == 0) {
                            batch.draw(region, x, y, drawW, drawH)
                        } else {
                            val (rot, sx, sy) = TerrainTileColorSampler.decodeTiledTransform(flags)
                            batch.draw(region, x, y, drawW * 0.5f, drawH * 0.5f, drawW, drawH, sx, sy, rot)
                        }
                        x += drawW
                    }
                }
            }
        } else {
            val widthTiles = resources.widthTiles
            if (widthTiles > 0 && frame.cellCount == widthTiles * resources.heightTiles && !frame.isExplicitSyntheticTerrain) {
                for (row in bounds.minRow..bounds.maxRow) {
                    val rowOff = row * widthTiles
                    val y = projection.y((row + 1.0) * resources.tileHeight)
                    for (col in bounds.minCol..bounds.maxCol) {
                        val idx = rowOff + col
                        val rawGid = frame.cellGroundGidAt(idx) ?: continue
                        val flags = GroundRules.flipFlags(rawGid)
                        val cleanGid = if (flags == 0) rawGid else GroundRules.stripFlipFlags(rawGid)
                        if (cleanGid == 0) continue
                        val region = (if (cleanGid in 0 until tileArrSize) tileArr[cleanGid] else atlases.tiles[cleanGid]) ?: continue
                        val shade = if (frame.isCellVisibleAt(idx)) 1f else 0.3f
                        if (shade != lastShade) {
                            batch.setColor(shade, shade, shade, 1f)
                            lastShade = shade
                        }
                        val x = projection.x(col.toDouble() * resources.tileWidth)
                        if (flags == 0) {
                            batch.draw(region, x, y, drawW, drawH)
                        } else {
                            val (rot, sx, sy) = TerrainTileColorSampler.decodeTiledTransform(flags)
                            batch.draw(region, x, y, drawW * 0.5f, drawH * 0.5f, drawW, drawH, sx, sy, rot)
                        }
                    }
                }
            } else {
                for (cell in frame.terrain) {
                    if (cell.column !in bounds.minCol..bounds.maxCol || cell.row !in bounds.minRow..bounds.maxRow) continue
                    val rawGid = cell.gid ?: continue
                    val flags = GroundRules.flipFlags(rawGid)
                    val cleanGid = if (flags == 0) rawGid else GroundRules.stripFlipFlags(rawGid)
                    if (cleanGid == 0) continue
                    val region = (if (cleanGid in 0 until tileArrSize) tileArr[cleanGid] else atlases.tiles[cleanGid]) ?: continue
                    val shade = if (cell.visible) 1f else 0.3f
                    if (shade != lastShade) {
                        batch.setColor(shade, shade, shade, 1f)
                        lastShade = shade
                    }
                    val x = projection.x(cell.column.toDouble() * resources.tileWidth)
                    val y = projection.y((cell.row + 1.0) * resources.tileHeight)
                    if (flags == 0) {
                        batch.draw(region, x, y, drawW, drawH)
                    } else {
                        val (rot, sx, sy) = TerrainTileColorSampler.decodeTiledTransform(flags)
                        batch.draw(region, x, y, drawW * 0.5f, drawH * 0.5f, drawW, drawH, sx, sy, rot)
                    }
                }
            }
        }
        batch.color = Color.WHITE
        drawPlayableZoneSteelHatchOverlay(batch, frame, bounds.minCol, bounds.maxCol, bounds.minRow, bounds.maxRow)
    }

    /**
     * Zero-FBO constructivist dark-steel diagonal hatch mask over non-playable / locked zone cells
     * plus crisp hazard perimeter edges so locked territory is visually unmistakable from black fog
     * of war (`ADR-031 §2` / `ENG-P039-005`). Short-circuits in O(1) on standard full-open maps.
     */
    private fun drawPlayableZoneSteelHatchOverlay(
        batch: SpriteBatch,
        frame: SandboxFrame,
        minCol: Int,
        maxCol: Int,
        minRow: Int,
        maxRow: Int,
    ) {
        val pz = frame.observation.playableZone ?: return
        if (pz.isFullOpen || Gdx.gl == null) return
        val hatchTex = ensureLockedZoneHatchTexture()
        val tileW = resources.tileWidth.toDouble()
        val tileH = resources.tileHeight.toDouble()
        val drawW = (tileW * projection.scale).toFloat()
        val drawH = (tileH * projection.scale).toFloat()
        if (drawW <= 0f || drawH <= 0f) return

        val previousShader = batch.shader
        if (previousShader != null) {
            batch.shader = null
        }
        try {
            batch.color = Color.WHITE
            val uvPerTile = 1.25f
            // 1. Run-length batched repeating dark-steel diagonal hatch over every non-playable cell.
            for (row in minRow..maxRow) {
                val y = projection.y((row + 1.0) * tileH)
                val v1 = row * uvPerTile
                val v2 = (row + 1) * uvPerTile
                var col = minCol
                while (col <= maxCol) {
                    if (pz.isPlayableCell(col, row)) {
                        col++
                        continue
                    }
                    val runStart = col
                    while (col <= maxCol && !pz.isPlayableCell(col, row)) {
                        col++
                    }
                    val runCols = col - runStart
                    val x = projection.x(runStart.toDouble() * tileW)
                    val u1 = runStart * uvPerTile
                    val u2 = (runStart + runCols) * uvPerTile
                    batch.draw(hatchTex, x, y, drawW * runCols, drawH, u1, v2, u2, v1)
                }
            }
            // 2. Constructivist steel-amber hazard border along every playable / non-playable edge.
            val white = atlases.white
            val edgeThick = (drawW * 0.14f).coerceIn(2f, 5f)
            batch.setColor(0.82f, 0.57f, 0.17f, 0.92f)
            for (row in minRow..maxRow) {
                val yBottom = projection.y((row + 1.0) * tileH)
                val yTop = yBottom + drawH
                for (col in minCol..maxCol) {
                    if (pz.isPlayableCell(col, row)) continue
                    val xLeft = projection.x(col.toDouble() * tileW)
                    val xRight = xLeft + drawW
                    if (pz.isPlayableCell(col, row - 1)) {
                        batch.draw(white, xLeft, yTop - edgeThick, drawW, edgeThick)
                    }
                    if (pz.isPlayableCell(col, row + 1)) {
                        batch.draw(white, xLeft, yBottom, drawW, edgeThick)
                    }
                    if (pz.isPlayableCell(col - 1, row)) {
                        batch.draw(white, xLeft, yBottom, edgeThick, drawH)
                    }
                    if (pz.isPlayableCell(col + 1, row)) {
                        batch.draw(white, xRight - edgeThick, yBottom, edgeThick, drawH)
                    }
                }
            }
            batch.color = Color.WHITE
        } finally {
            if (previousShader != null) {
                batch.shader = previousShader
            }
        }
    }

    private fun ensureLockedZoneHatchTexture(): Texture {
        lockedZoneHatchTexture?.let { return it }
        val size = 16
        val pm = Pixmap(size, size, Pixmap.Format.RGBA8888)
        try {
            pm.blending = Pixmap.Blending.None
            val steelBase = 0x131B24F5
            val steelDark = 0x0E151CF5
            val hatchMid = 0x293A4CF5
            val hatchHighlight = 0x3D546CF5
            for (py in 0 until size) {
                for (px in 0 until size) {
                    val diag = (px + py) and 7
                    val rgba = when (diag) {
                        0 -> hatchHighlight
                        1, 2 -> hatchMid
                        3 -> steelDark
                        else -> steelBase
                    }
                    pm.drawPixel(px, py, rgba)
                }
            }
            val tex = Texture(pm)
            tex.setWrap(Texture.TextureWrap.Repeat, Texture.TextureWrap.Repeat)
            tex.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
            atlases.ownedTextures += tex
            lockedZoneHatchTexture = tex
            return tex
        } finally {
            pm.dispose()
        }
    }

    private fun syncFogMaskTexture(frame: SandboxFrame): Texture? {
        val w = resources.widthTiles
        val h = resources.heightTiles
        if (w <= 0 || h <= 0) return null
        if (frame.knowledge == null && !frame.isExplicitSyntheticTerrain && frame.isCellKnownAt(0) && frame.isCellVisibleAt(0)) {
            return null
        }
        val pixmap = fogMaskPixmap ?: Pixmap(w, h, Pixmap.Format.RGBA8888).also {
            it.blending = Pixmap.Blending.None
            it.setColor(7f / 255f, 9f / 255f, 11f / 255f, 1f)
            it.fill()
            fogMaskPixmap = it
        }
        val dirty = fogMaskSync.sync(frame) { col, row, rgba ->
            pixmap.drawPixel(col, row, rgba)
        }
        val existing = fogMaskTexture
        if (existing == null) {
            return Texture(pixmap).also {
                it.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear)
                it.setWrap(Texture.TextureWrap.ClampToEdge, Texture.TextureWrap.ClampToEdge)
                atlases.ownedTextures += it
                fogMaskTexture = it
            }
        }
        if (dirty) {
            existing.draw(pixmap, 0, 0)
        }
        return existing
    }

    private fun syncDynamicTileDeltas(frame: SandboxFrame): Set<Pair<Int, Int>> {
        val rev = frame.observation.tileDeltaRevision
        if (rev == 0L && appliedTileDeltas.isEmpty()) return emptySet()
        val deltas = frame.observation.tileDeltas
        val knowledgeRev = frame.observation.knowledge?.revision ?: -1L
        if (rev == lastAppliedTileDeltaRevision &&
            knowledgeRev == lastAppliedKnowledgeRevision &&
            deltas.size == lastAppliedTileDeltaCount
        ) {
            return emptySet()
        }
        lastAppliedTileDeltaRevision = rev
        lastAppliedKnowledgeRevision = knowledgeRev
        lastAppliedTileDeltaCount = deltas.size
        if (deltas.isEmpty()) return emptySet()

        val w = resources.widthTiles
        val h = resources.heightTiles
        val cellCount = w * h
        val changedDeltas = ArrayList<com.rustedwarfare.reforge.core.sim.TileCellDeltaObservation>()
        for (d in deltas) {
            if (d.col !in 0 until w || d.row !in 0 until h) continue
            val key = (d.col.toLong() shl 32) or (d.row.toLong() and 0xFFFFFFFFL)
            if (appliedTileDeltas[key] != d) {
                appliedTileDeltas[key] = d
                changedDeltas.add(d)
            }
        }
        if (changedDeltas.isEmpty()) return emptySet()

        val missingGids = LinkedHashSet<Int>()
        for (d in changedDeltas) {
            for (raw in intArrayOf(d.groundGid, d.detailsGid, d.details2Gid, d.itemsGid)) {
                val clean = GroundRules.stripFlipFlags(raw)
                if (clean != 0 && clean !in atlases.tiles) missingGids.add(clean)
            }
        }
        if (missingGids.isNotEmpty()) {
            onEnsureDynamicTileGidsLoaded(missingGids)
        }

        val sourceLayers = effectiveVisualLayers ?: resources.visualLayers
        val byKind = LinkedHashMap<MapVisualLayerKind, IntArray>(4)
        val names = LinkedHashMap<MapVisualLayerKind, String>(4)
        for (layer in sourceLayers) {
            byKind[layer.kind] = layer.rawGids
            names[layer.kind] = layer.name
        }
        val groundArr = byKind.getOrPut(MapVisualLayerKind.GROUND) { IntArray(cellCount) }
        names.putIfAbsent(MapVisualLayerKind.GROUND, "Ground")
        val dirtyChunks = LinkedHashSet<Pair<Int, Int>>()
        for (d in changedDeltas) {
            val idx = d.row * w + d.col
            groundArr[idx] = d.groundGid
            if (d.detailsGid != 0 || MapVisualLayerKind.GROUND_DETAILS in byKind) {
                val arr = byKind.getOrPut(MapVisualLayerKind.GROUND_DETAILS) { IntArray(cellCount) }
                names.putIfAbsent(MapVisualLayerKind.GROUND_DETAILS, "GroundDetails")
                arr[idx] = d.detailsGid
            }
            if (d.details2Gid != 0 || MapVisualLayerKind.GROUND_DETAILS_2 in byKind) {
                val arr = byKind.getOrPut(MapVisualLayerKind.GROUND_DETAILS_2) { IntArray(cellCount) }
                names.putIfAbsent(MapVisualLayerKind.GROUND_DETAILS_2, "GroundDetails2")
                arr[idx] = d.details2Gid
            }
            if (d.itemsGid != 0 || MapVisualLayerKind.ITEMS in byKind) {
                val arr = byKind.getOrPut(MapVisualLayerKind.ITEMS) { IntArray(cellCount) }
                names.putIfAbsent(MapVisualLayerKind.ITEMS, "Items")
                arr[idx] = d.itemsGid
            }
            dirtyChunks.add((d.col / TERRAIN_CACHE_CHUNK_TILES) to (d.row / TERRAIN_CACHE_CHUNK_TILES))
        }
        val ordered = ArrayList<MapVisualLayer>(byKind.size)
        for (kind in MapVisualLayerKind.values()) {
            val arr = byKind[kind] ?: continue
            ordered.add(MapVisualLayer(names[kind] ?: kind.name, kind, arr))
        }
        effectiveVisualLayers = ordered
        return dirtyChunks
    }

    private fun rebuildSingleDirtyChunkCache(
        cx: Int,
        cy: Int,
        frame: SandboxFrame,
        layers: List<MapVisualLayer>,
    ) {
        val w = resources.widthTiles
        val h = resources.heightTiles
        val chunkTiles = TERRAIN_CACHE_CHUNK_TILES
        val r0 = cy * chunkTiles
        val r1 = minOf(h - 1, r0 + chunkTiles - 1)
        val c0 = cx * chunkTiles
        val c1 = minOf(w - 1, c0 + chunkTiles - 1)
        val tileW = resources.tileWidth.toFloat()
        val tileH = resources.tileHeight.toFloat()
        val worldH = h * tileH
        val tileArr = atlases.tileByGid
        val tileArrSize = tileArr.size
        val groundLayer = layers.firstOrNull { it.kind == MapVisualLayerKind.GROUND }
        val maxSprites = ((r1 - r0 + 1) * (c1 - c0 + 1) * layers.size).coerceAtLeast(1)
        val chunkIdx = cy * terrainChunksX + cx
        if (dirtyChunkCaches.size != terrainChunksX * terrainChunksY) {
            dirtyChunkCaches = arrayOfNulls(terrainChunksX * terrainChunksY)
            dirtyChunkIds = IntArray(terrainChunksX * terrainChunksY) { -1 }
        }
        dirtyChunkCaches[chunkIdx]?.dispose()
        dirtyChunkCaches[chunkIdx] = null
        dirtyChunkIds[chunkIdx] = -1

        val cache = SpriteCache(maxSprites, false)
        val pages = linkedMapOf<Texture, com.badlogic.gdx.utils.IntArray>()
        fun flushCells() {
            for (cells in pages.values) {
                var i = 0
                while (i < cells.size) {
                    val gid = cells[i++]
                    val region = if (gid in 0 until tileArrSize) tileArr[gid] else atlases.tiles[gid]
                    val x = cells[i++] * tileW
                    val y = worldH - (cells[i++] + 1) * tileH
                    if (region != null) cache.add(region, x, y, tileW, tileH)
                }
                cells.clear()
            }
        }
        var count = 0
        cache.setColor(1f, 1f, 1f, 1f)
        cache.beginCache()
        for (layerIdx in 0 until layers.size) {
            val layer = layers[layerIdx]
            val isGround = layer === groundLayer
            for (row in r0..r1) {
                val rowOffset = row * w
                val y = worldH - (row + 1) * tileH
                for (col in c0..c1) {
                    val index = rowOffset + col
                    val rawGid = if (isGround) {
                        val layerRaw = layer.rawGidAt(index)
                        if (layerRaw != 0) layerRaw else (frame.cellGroundGidAt(index) ?: continue)
                    } else {
                        val layerRaw = layer.rawGidAt(index)
                        if (layerRaw == 0) continue
                        layerRaw
                    }
                    val flags = GroundRules.flipFlags(rawGid)
                    val cleanGid = if (flags == 0) rawGid else GroundRules.stripFlipFlags(rawGid)
                    if (cleanGid == 0) continue
                    val region = (if (cleanGid in 0 until tileArrSize) tileArr[cleanGid] else atlases.tiles[cleanGid]) ?: continue
                    if (flags == 0) {
                        pages.getOrPut(region.texture) { com.badlogic.gdx.utils.IntArray() }.add(cleanGid, col, row)
                    } else {
                        flushCells()
                        val x = col * tileW
                        val (rot, sx, sy) = TerrainTileColorSampler.decodeTiledTransform(flags)
                        cache.add(region, x, y, tileW * 0.5f, tileH * 0.5f, tileW, tileH, sx, sy, rot)
                    }
                    count++
                }
            }
            flushCells()
        }
        val id = cache.endCache()
        if (count > 0) {
            dirtyChunkCaches[chunkIdx] = cache
            dirtyChunkIds[chunkIdx] = id
        } else {
            cache.dispose()
        }
    }

    private fun tryDrawCachedStaticTerrain(
        batch: SpriteBatch,
        frame: SandboxFrame,
        minCol: Int,
        maxCol: Int,
        minRow: Int,
        maxRow: Int,
        layers: List<MapVisualLayer>,
        fogEffectMode: FogEffectMode,
        mistTimeSec: Float,
        dirtyChunksThisFrame: Set<Pair<Int, Int>>,
    ): Boolean {
        if (!terrainCacheBuilt) {
            rebuildStaticTerrainSpriteCache(frame, layers)
            terrainCacheBuilt = true
        } else if (dirtyChunksThisFrame.isNotEmpty() && terrainChunksX > 0 && terrainChunksY > 0) {
            val rebuilt = LinkedHashSet<Pair<Int, Int>>(dirtyChunksThisFrame.size * 2)
            for ((cx, cy) in dirtyChunksThisFrame) {
                if (cx in 0 until terrainChunksX && cy in 0 until terrainChunksY) {
                    rebuildSingleDirtyChunkCache(cx, cy, frame, layers)
                    rebuilt.add(cx to cy)
                }
            }
            if (rebuilt.isNotEmpty()) {
                dirtyChunkRebuildCount += rebuilt.size
                lastRebuiltDirtyChunks = rebuilt
            }
        }
        val cache = terrainSpriteCache ?: return false
        val fogTex = syncFogMaskTexture(frame)
        val hasFog = fogTex != null && !fogMaskSync.allKnownAndVisible
        val chunkTiles = TERRAIN_CACHE_CHUNK_TILES
        val cMinX = (minCol / chunkTiles).coerceIn(0, terrainChunksX - 1)
        val cMaxX = (maxCol / chunkTiles).coerceIn(0, terrainChunksX - 1)
        val cMinY = (minRow / chunkTiles).coerceIn(0, terrainChunksY - 1)
        val cMaxY = (maxRow / chunkTiles).coerceIn(0, terrainChunksY - 1)

        var anyVisibleChunkHasKnownTerrain = !hasFog
        if (hasFog) {
            for (cy in cMinY..cMaxY) {
                for (cx in cMinX..cMaxX) {
                    if (fogMaskSync.chunkHasAnyKnownCell(cx, cy)) {
                        anyVisibleChunkHasKnownTerrain = true
                        break
                    }
                }
                if (anyVisibleChunkHasKnownTerrain) break
            }
        }

        if (anyVisibleChunkHasKnownTerrain) {
            val scale = projection.scale.toFloat()
            terrainCacheTransform
                .setToTranslation(projection.x(0.0), projection.y(projection.worldHeight), 0f)
                .scale(scale, scale, 1f)
            batch.end()
            Gdx.gl.glEnable(GL20.GL_BLEND)
            Gdx.gl.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
            cache.projectionMatrix = batch.projectionMatrix
            cache.transformMatrix = terrainCacheTransform
            atlases.terrainPages.drawChunks {
                cache.begin()
                var hasVisibleDirtyChunk = false
                for (cy in cMinY..cMaxY) {
                    val rowOff = cy * terrainChunksX
                    for (cx in cMinX..cMaxX) {
                        if (hasFog && !fogMaskSync.chunkHasAnyKnownCell(cx, cy)) continue
                        val idx = rowOff + cx
                        if (idx < dirtyChunkCaches.size && dirtyChunkCaches[idx] != null) {
                            hasVisibleDirtyChunk = true
                            continue
                        }
                        val id = terrainChunkIds[idx]
                        if (id >= 0) cache.draw(id)
                    }
                }
                cache.end()
                if (hasVisibleDirtyChunk) {
                    for (cy in cMinY..cMaxY) {
                        val rowOff = cy * terrainChunksX
                        for (cx in cMinX..cMaxX) {
                            if (hasFog && !fogMaskSync.chunkHasAnyKnownCell(cx, cy)) continue
                            val idx = rowOff + cx
                            val dirtyCache = if (idx < dirtyChunkCaches.size) dirtyChunkCaches[idx] else null
                            val dirtyId = if (idx < dirtyChunkIds.size) dirtyChunkIds[idx] else -1
                            if (dirtyCache != null && dirtyId >= 0) {
                                dirtyCache.projectionMatrix = batch.projectionMatrix
                                dirtyCache.transformMatrix = terrainCacheTransform
                                dirtyCache.begin()
                                dirtyCache.draw(dirtyId)
                                dirtyCache.end()
                            }
                        }
                    }
                }
            }
            batch.begin()
            batch.color = Color.WHITE
            if (hasFog && fogMaskSync.viewportNeedsFogOverlay(cMinX, cMaxX, cMinY, cMaxY)) {
                val mistShader = fogEffectShader.resolveDynamicMistShader(fogEffectMode)
                if (mistShader != null) {
                    val previous = batch.shader
                    batch.shader = mistShader
                    try {
                        mistShader.setUniformf(FogEffectShader.UNIFORM_TIME, mistTimeSec)
                        mistShader.setUniformf(
                            FogEffectShader.UNIFORM_MAP_TILES,
                            resources.widthTiles.toFloat().coerceAtLeast(1f),
                            resources.heightTiles.toFloat().coerceAtLeast(1f),
                        )
                        batch.draw(
                            fogTex,
                            projection.x(0.0),
                            projection.y(projection.worldHeight),
                            (projection.worldWidth * projection.scale).toFloat(),
                            (projection.worldHeight * projection.scale).toFloat(),
                        )
                    } finally {
                        batch.shader = previous
                    }
                } else {
                    batch.draw(
                        fogTex,
                        projection.x(0.0),
                        projection.y(projection.worldHeight),
                        (projection.worldWidth * projection.scale).toFloat(),
                        (projection.worldHeight * projection.scale).toFloat(),
                    )
                }
            }
        }
        batch.color = Color.WHITE
        return true
    }

    private fun rebuildStaticTerrainSpriteCache(
        frame: SandboxFrame,
        layers: List<MapVisualLayer>,
    ) {
        terrainSpriteCache?.dispose()
        terrainSpriteCache = null
        val w = resources.widthTiles
        val h = resources.heightTiles
        val tileW = resources.tileWidth.toFloat()
        val tileH = resources.tileHeight.toFloat()
        val worldH = h * tileH
        val tileArr = atlases.tileByGid
        val tileArrSize = tileArr.size
        val groundLayer = layers.firstOrNull { it.kind == MapVisualLayerKind.GROUND }
        if (groundLayer == null && frame.knowledge != null) {
            terrainChunkIds = IntArray(0)
            terrainChunksX = 0
            terrainChunksY = 0
            return
        }
        var totalSprites = 0
        for (layerIdx in 0 until layers.size) {
            val layer = layers[layerIdx]
            val isGround = layer === groundLayer
            for (idx in 0 until w * h) {
                val rawGid = if (isGround) {
                    val layerRaw = layer.rawGidAt(idx)
                    if (layerRaw != 0) layerRaw else (frame.cellGroundGidAt(idx) ?: continue)
                } else {
                    val layerRaw = layer.rawGidAt(idx)
                    if (layerRaw == 0) continue
                    layerRaw
                }
                val cleanGid = GroundRules.stripFlipFlags(rawGid)
                if (cleanGid == 0) continue
                val region = if (cleanGid in 0 until tileArrSize) tileArr[cleanGid] else atlases.tiles[cleanGid]
                if (region != null) totalSprites++
            }
        }
        if (totalSprites <= 0) {
            terrainChunkIds = IntArray(0)
            terrainChunksX = 0
            terrainChunksY = 0
            return
        }
        val chunkTiles = TERRAIN_CACHE_CHUNK_TILES
        val cxCount = (w + chunkTiles - 1) / chunkTiles
        val cyCount = (h + chunkTiles - 1) / chunkTiles
        val cache = SpriteCache(totalSprites, false)
        // Only ordinary, disjoint cells within one layer of a single chunk commute.
        // Transformed tiles (potential overhang), layer changes and culling boundaries are barriers.
        val pages = linkedMapOf<Texture, com.badlogic.gdx.utils.IntArray>()
        fun flushCells() {
            for (cells in pages.values) {
                var i = 0
                while (i < cells.size) {
                    val gid = cells[i++]
                    val region = if (gid in 0 until tileArrSize) tileArr[gid] else atlases.tiles[gid]
                    val x = cells[i++] * tileW
                    val y = worldH - (cells[i++] + 1) * tileH
                    cache.add(checkNotNull(region), x, y, tileW, tileH)
                }
                cells.clear()
            }
        }
        val ids = IntArray(cxCount * cyCount) { -1 }
        cache.setColor(1f, 1f, 1f, 1f)
        for (cy in 0 until cyCount) {
            val r0 = cy * chunkTiles
            val r1 = minOf(h - 1, r0 + chunkTiles - 1)
            for (cx in 0 until cxCount) {
                val c0 = cx * chunkTiles
                val c1 = minOf(w - 1, c0 + chunkTiles - 1)
                var chunkCount = 0
                cache.beginCache()
                for (layerIdx in 0 until layers.size) {
                    val layer = layers[layerIdx]
                    val isGround = layer === groundLayer
                    for (row in r0..r1) {
                        val rowOffset = row * w
                        val y = worldH - (row + 1) * tileH
                        for (col in c0..c1) {
                            val index = rowOffset + col
                            val rawGid = if (isGround) {
                                val layerRaw = layer.rawGidAt(index)
                                if (layerRaw != 0) layerRaw else (frame.cellGroundGidAt(index) ?: continue)
                            } else {
                                val layerRaw = layer.rawGidAt(index)
                                if (layerRaw == 0) continue
                                layerRaw
                            }
                            val flags = GroundRules.flipFlags(rawGid)
                            val cleanGid = if (flags == 0) rawGid else GroundRules.stripFlipFlags(rawGid)
                            if (cleanGid == 0) continue
                            val region = (if (cleanGid in 0 until tileArrSize) tileArr[cleanGid] else atlases.tiles[cleanGid]) ?: continue
                            if (flags == 0) {
                                pages.getOrPut(region.texture) { com.badlogic.gdx.utils.IntArray() }.add(cleanGid, col, row)
                            } else {
                                flushCells()
                                val x = col * tileW
                                val (rot, sx, sy) = TerrainTileColorSampler.decodeTiledTransform(flags)
                                cache.add(region, x, y, tileW * 0.5f, tileH * 0.5f, tileW, tileH, sx, sy, rot)
                            }
                            chunkCount++
                        }
                    }
                    flushCells()
                }
                val cacheId = cache.endCache()
                if (chunkCount > 0) ids[cy * cxCount + cx] = cacheId
            }
        }
        terrainSpriteCache = cache
        terrainChunkIds = ids
        terrainChunksX = cxCount
        terrainChunksY = cyCount
        terrainSpriteCacheBuildCount++
    }

    fun dispose(): Exception? {
        var failure: Exception? = null
        fogEffectShader.dispose()?.let { error ->
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        fogMaskPixmap?.let { pm ->
            try { pm.dispose() } catch (error: Exception) { if (failure == null) failure = error else failure.addSuppressed(error) }
        }
        terrainSpriteCache?.let { sc ->
            try { sc.dispose() } catch (error: Exception) { if (failure == null) failure = error else failure.addSuppressed(error) }
        }
        for (dc in dirtyChunkCaches) {
            dc?.let {
                try { it.dispose() } catch (error: Exception) { if (failure == null) failure = error else failure.addSuppressed(error) }
            }
        }
        dirtyChunkCaches = emptyArray()
        dirtyChunkIds = IntArray(0)
        effectiveVisualLayers = null
        lastAppliedTileDeltaRevision = 0L
        lastAppliedTileDeltaCount = 0
        lastAppliedKnowledgeRevision = -1L
        appliedTileDeltas.clear()
        dirtyChunkRebuildCount = 0
        lastRebuiltDirtyChunks = emptySet()
        terrainSpriteCache = null
        terrainCacheBuilt = false
        terrainChunkIds = IntArray(0)
        terrainSpriteCacheBuildCount = 0
        fogMaskPixmap = null
        fogMaskTexture = null
        lockedZoneHatchTexture = null
        return failure
    }

    companion object {
        internal const val TERRAIN_CACHE_CHUNK_TILES = 32
    }
}
