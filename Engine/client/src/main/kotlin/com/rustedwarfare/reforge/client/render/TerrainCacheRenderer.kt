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
) {
    private val fogMaskSync = TerrainFogMaskSync(resources.widthTiles, resources.heightTiles, TERRAIN_CACHE_CHUNK_TILES)
    private val fogEffectShader = FogEffectShaderHolder()
    private var fogMaskPixmap: Pixmap? = null
    private var fogMaskTexture: Texture? = null
    private var terrainCacheBuilt: Boolean = false
    private var terrainSpriteCache: SpriteCache? = null
    private var terrainChunkIds: IntArray = IntArray(0)
    private var terrainChunksX: Int = 0
    private var terrainChunksY: Int = 0
    private val terrainCacheTransform = Matrix4()

    var terrainSpriteCacheBuildCount: Int = 0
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
        val layers = resources.visualLayers
        val hasVisualLayers = layers.isNotEmpty() && frame.cellCount == resources.widthTiles * resources.heightTiles
        if (hasVisualLayers && !frame.isExplicitSyntheticTerrain && Gdx.gl != null && tryDrawCachedStaticTerrain(
                batch, frame, bounds.minCol, bounds.maxCol, bounds.minRow, bounds.maxRow, layers,
                fogEffectMode, mistTimeSec,
            )
        ) {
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
    ): Boolean {
        if (!terrainCacheBuilt) {
            rebuildStaticTerrainSpriteCache(frame, layers)
            terrainCacheBuilt = true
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
            cache.begin()
            for (cy in cMinY..cMaxY) {
                val rowOff = cy * terrainChunksX
                for (cx in cMinX..cMaxX) {
                    if (hasFog && !fogMaskSync.chunkHasAnyKnownCell(cx, cy)) continue
                    val id = terrainChunkIds[rowOff + cx]
                    if (id >= 0) cache.draw(id)
                }
            }
            cache.end()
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
        terrainSpriteCache = null
        terrainCacheBuilt = false
        terrainChunkIds = IntArray(0)
        terrainSpriteCacheBuildCount = 0
        fogMaskPixmap = null
        fogMaskTexture = null
        return failure
    }

    companion object {
        internal const val TERRAIN_CACHE_CHUNK_TILES = 32
    }
}
