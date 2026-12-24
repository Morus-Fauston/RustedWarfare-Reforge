package com.rustedwarfare.reforge.client.outgame
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.utils.GdxNativesLoader
import com.rustedwarfare.reforge.core.content.GroundRules
import com.rustedwarfare.reforge.core.content.MapDefinition
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.render.*

/**
 * Aspect-preserving centered fit rectangle (`fitRect`) shared across all out-game map preview surfaces
 * (`TacticalBattlefieldPreviewActor`, `MapPickerScreen`, `MatchLoadingScreen`, `SkirmishMapPanel`) so
 * map terrain textures and Reforge spawn badges share the exact same coordinate frame (`ENG-P025-006`).
 */
internal data class MapPreviewFitRect(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
) {
    /** Maps normalized top-down spawn X (`[0..1]`) to screen X inside this fit rectangle. */
    fun spawnCenterX(nx: Float): Float = x + nx.coerceIn(0f, 1f) * width

    /** Maps normalized top-down spawn Y (`[0..1]`) to LibGDX bottom-up screen Y inside this fit rectangle. */
    fun spawnCenterY(ny: Float): Float = y + (1f - ny.coerceIn(0f, 1f)) * height

    companion object {
        fun compute(
            containerX: Float,
            containerY: Float,
            containerW: Float,
            containerH: Float,
            mapWorldW: Float,
            mapWorldH: Float,
        ): MapPreviewFitRect {
            val safeContainerW = containerW.coerceAtLeast(1f)
            val safeContainerH = containerH.coerceAtLeast(1f)
            val safeWorldW = mapWorldW.coerceAtLeast(1f)
            val safeWorldH = mapWorldH.coerceAtLeast(1f)
            val scale = min(safeContainerW / safeWorldW, safeContainerH / safeWorldH)
            val fitW = (safeWorldW * scale).roundToInt().toFloat().coerceIn(1f, safeContainerW)
            val fitH = (safeWorldH * scale).roundToInt().toFloat().coerceIn(1f, safeContainerH)
            val fitX = containerX + ((safeContainerW - fitW) * 0.5f).roundToInt().toFloat()
            val fitY = containerY + ((safeContainerH - fitH) * 0.5f).roundToInt().toFloat()
            return MapPreviewFitRect(fitX, fitY, fitW, fitH)
        }

        fun forMap(
            containerX: Float,
            containerY: Float,
            containerW: Float,
            containerH: Float,
            map: MapDefinition,
        ): MapPreviewFitRect {
            val worldW = (map.widthTiles * map.tileWidth).coerceAtLeast(1).toFloat()
            val worldH = (map.heightTiles * map.tileHeight).coerceAtLeast(1).toFloat()
            return compute(containerX, containerY, containerW, containerH, worldW, worldH)
        }
    }
}

/**
 * Pure Kotlin + LibGDX `Pixmap` real-biome map preview synthesizer with process-level shared CPU
 * tileset average-color caching (`ENG-P025-006`, zero `java.awt` dependencies for full PC + Android
 * compatibility).
 *
 * Reuses the exact same ADR-013 tileset resolver ([TilesetAtlasResolver]) and cell color compositor
 * ([TerrainTileColorSampler]) as the in-game minimap, completely eliminating official `*_map.png`
 * baked thumbnails while keeping 48+ map grid scrolling fast and leak-free.
 */
internal object RealBiomeMapPreviewSynthesizer {
    init {
        runCatching { GdxNativesLoader.load() }
    }

    /** Normalized process-level cache key per resolved tileset sheet & transparent mask. */
    data class TilesetPaletteKey(
        val imagePath: Path,
        val normalizedTransparentColor: String?,
        val pixelTileWidth: Int,
        val pixelTileHeight: Int,
        val margin: Int,
        val spacing: Int,
        val isPlaceholderFallback: Boolean,
        val fileLastModifiedMillis: Long,
        val fileSizeBytes: Long,
        val embeddedImageSha256: String? = null,
    )

    /** Pure-CPU cached average color table for one tileset image (zero retained native Pixmap). */
    data class CachedTilesetColors(
        val availCols: Int,
        val availRows: Int,
        val tileColors: Array<TileAverageColor>,
        val textureWidth: Int = 0,
        val textureHeight: Int = 0,
    ) {
        val capacity: Int get() = tileColors.size
    }

    /** Pure-CPU synthesized aspect-preserving RGBA8888 preview image. */
    data class SynthesizedPreviewBuffer(
        val width: Int,
        val height: Int,
        val pixels: IntArray,
        val usedTilesetSampling: Boolean,
    )

    private const val MAX_CACHED_TILESETS: Int = 256
    private const val ORE_BORDER_RGBA: Int = 0x261B0AFF
    private const val ORE_FILL_RGBA: Int = 0xF4C842FF.toInt()
    private const val ORE_SHINE_RGBA: Int = 0xFFF3B0FF.toInt()

    private val cacheLock = Any()
    private val tilesetColorCache = object : LinkedHashMap<TilesetPaletteKey, CachedTilesetColors>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TilesetPaletteKey, CachedTilesetColors>?): Boolean =
            size > MAX_CACHED_TILESETS
    }

    @Volatile
    internal var decodeCountForTest: Int = 0
        private set

    @Volatile
    internal var cacheHitCountForTest: Int = 0
        private set

    data class CacheMetrics(
        val entries: Int,
        val decodes: Int,
        val hits: Int,
    )

    internal val cacheEntryCountForTest: Int
        get() = synchronized(cacheLock) { tilesetColorCache.size }

    fun cacheMetrics(): CacheMetrics = synchronized(cacheLock) {
        CacheMetrics(tilesetColorCache.size, decodeCountForTest, cacheHitCountForTest)
    }

    fun clearCache() {
        synchronized(cacheLock) {
            tilesetColorCache.clear()
        }
    }

    fun resetMetricsForTest() {
        synchronized(cacheLock) {
            decodeCountForTest = 0
            cacheHitCountForTest = 0
        }
    }

    /** Stable visual-context signature so GPU preview caches automatically refresh on pack/dir/tileset switches. */
    fun visualContextSignature(
        visuals: PreparedVisualAssets? = null,
        originalDirectory: Path? = OutGameMapCatalog.defaultOriginalDirectory,
    ): String {
        PickerIo.current.lookups++
        val normOrig = originalDirectory?.toAbsolutePath()?.normalize()?.toString().orEmpty()
        val visId = visuals?.identity.orEmpty()
        val visProfile = visuals?.profileId.orEmpty()
        val resolved = visuals?.resolvedImages
        val terrainSig = if (resolved == null) {
            ""
        } else {
            val packSig = resolved.packOrder.joinToString(",")
            val overrideSig = resolved.images.entries
                .filter { (id, _) -> id.value.startsWith("reforge:tileset/") || id.value.startsWith("reforge:terrain/") }
                .sortedBy { it.key.value }
                .joinToString(";") { (id, img) ->
                    val provider = resolved.providers[id].orEmpty()
                    "${id.value}=$provider:${img.path.toAbsolutePath().normalize()}:${img.pixelWidth}x${img.pixelHeight}"
                }
            "$packSig#$overrideSig"
        }
        return "$visProfile|$visId|$normOrig|$terrainSig"
    }

    /** Computes aspect-preserving preview pixel dimensions fitting inside [maxEdgePx] x [maxEdgePx]. */
    fun computeOutputDimensions(map: MapDefinition, maxEdgePx: Int): Pair<Int, Int> {
        val safeMax = maxEdgePx.coerceIn(64, 1024)
        val worldW = (map.widthTiles * map.tileWidth).coerceAtLeast(1).toFloat()
        val worldH = (map.heightTiles * map.tileHeight).coerceAtLeast(1).toFloat()
        val scale = safeMax.toFloat() / max(worldW, worldH)
        val outW = (worldW * scale).roundToInt().coerceIn(32, safeMax)
        val outH = (worldH * scale).roundToInt().coerceIn(32, safeMax)
        return outW to outH
    }

    /**
     * Synthesizes a pure-CPU RGBA8888 preview buffer for [map] with exact aspect ratio:
     * 1. Resolves active tilesets via [TilesetAtlasResolver.resolveAtlasImage] (ADR-013 four-tier priority);
     * 2. Samples each unique tileset once via LibGDX `Pixmap` into [tilesetColorCache] and disposes `Pixmap` immediately;
     * 3. Composites real-biome terrain via [TerrainTileColorSampler.compositeCellRgb], scales aspect-preservingly,
     *    and overlays crisp golden mineral pool markers;
     * 4. Falls back to [OutGameMapPreviewRenderer.renderTacticalRgbaBuffer] when tilesets are empty or unreadable.
     */
    fun synthesizeRgbaBuffer(
        map: MapDefinition,
        maxEdgePx: Int,
        theme: UiTheme,
        visuals: PreparedVisualAssets? = null,
        originalDirectory: Path? = OutGameMapCatalog.defaultOriginalDirectory,
        tilesetSampler: (TilesetPaletteKey) -> CachedTilesetColors? = ::sampleTilesetWithPixmap,
        embeddedTilesetSampler: (TilesetPaletteKey, ByteArray) -> CachedTilesetColors? = ::sampleEmbeddedTilesetWithPixmap,
    ): SynthesizedPreviewBuffer {
        val (outW, outH) = computeOutputDimensions(map, maxEdgePx)
        val mapW = map.widthTiles.coerceAtLeast(1)
        val mapH = map.heightTiles.coerceAtLeast(1)

        val tileColors = buildTileAverageColorMap(map, visuals, originalDirectory, tilesetSampler, embeddedTilesetSampler)
        if (tileColors.isEmpty()) {
            val fallback = OutGameMapPreviewRenderer.renderTacticalRgbaBuffer(map, outW, outH, theme)
            return SynthesizedPreviewBuffer(outW, outH, fallback, usedTilesetSampling = false)
        }

        val groundGids = map.groundGids
        val visualLayers = map.visualLayers
        val tileRgba = IntArray(mapW * mapH)
        for (row in 0 until mapH) {
            val rowOff = row * mapW
            for (col in 0 until mapW) {
                val idx = rowOff + col
                val gid = groundGids.getOrNull(idx) ?: 0
                tileRgba[idx] = TerrainTileColorSampler.compositeCellRgb(
                    cellIndex = idx,
                    groundGid = gid,
                    visualLayers = visualLayers,
                    tileColors = tileColors,
                    isResourcePool = false,
                )
            }
        }

        // Aspect-preserving nearest-neighbor upscale/downsample from tile grid to output buffer
        val outBuf = IntArray(outW * outH)
        for (py in 0 until outH) {
            val row = ((py.toLong() * mapH) / outH).toInt().coerceIn(0, mapH - 1)
            val srcRowOff = row * mapW
            val dstRowOff = py * outW
            for (px in 0 until outW) {
                val col = ((px.toLong() * mapW) / outW).toInt().coerceIn(0, mapW - 1)
                outBuf[dstRowOff + px] = tileRgba[srcRowOff + col]
            }
        }

        // Compact golden mineral pool markers (~60% of legacy size: 1px dark outline, min 4x4 px >= 3x3 px, shine only when half >= 2)
        val markerHalf = computeResourcePoolMarkerHalf(outW, outH)
        val sz = markerHalf * 2
        for (row in 0 until mapH) {
            for (col in 0 until mapW) {
                if (!map.isResourcePool(col, row)) continue
                val cx = (((col + 0.5f) / mapW.toFloat()) * outW.toFloat()).roundToInt()
                val cy = (((row + 0.5f) / mapH.toFloat()) * outH.toFloat()).roundToInt()
                fillRect(outBuf, outW, outH, cx - markerHalf - 1, cy - markerHalf - 1, sz + 2, sz + 2, ORE_BORDER_RGBA)
                fillRect(outBuf, outW, outH, cx - markerHalf, cy - markerHalf, sz, sz, ORE_FILL_RGBA)
                if (markerHalf >= 2) {
                    val shine = (markerHalf / 2).coerceAtLeast(1)
                    fillRect(outBuf, outW, outH, cx - markerHalf + 1, cy - markerHalf + 1, shine, shine, ORE_SHINE_RGBA)
                }
            }
        }

        return SynthesizedPreviewBuffer(outW, outH, outBuf, usedTilesetSampling = true)
    }

    /**
     * Computes the inner half-size (in preview pixels) for golden resource pool markers, scaled
     * down to ~60% of the legacy `(minEdge / 52).coerceIn(2, 6)` footprint while guaranteeing
     * `>= 3x3` px readability (including 1px dark border -> `>= 4x4` px) on small map cards.
     */
    internal fun computeResourcePoolMarkerHalf(outW: Int, outH: Int): Int =
        (min(outW, outH) / 86).coerceIn(1, 3)

    /** Synthesizes a LibGDX [Pixmap] with exact map aspect ratio; caller owns disposal. */
    fun renderPreviewPixmap(
        map: MapDefinition,
        maxEdgePx: Int,
        theme: UiTheme,
        visuals: PreparedVisualAssets? = null,
        originalDirectory: Path? = OutGameMapCatalog.defaultOriginalDirectory,
    ): Pixmap {
        val synthesized = synthesizeRgbaBuffer(map, maxEdgePx, theme, visuals, originalDirectory)
        return OutGameMapPreviewRenderer.pixelBuffer(synthesized.width, synthesized.height, synthesized.pixels)
    }

    private fun resolveOriginalTilesetRoot(originalDirectory: Path?): Path? {
        if (originalDirectory == null) return null
        PickerIo.current.lookups++
        val norm = originalDirectory.toAbsolutePath().normalize()
        val direct = norm.resolve("assets/tilesets")
        val flat = norm.resolve("tilesets")
        return when {
            Files.isDirectory(direct) -> direct
            Files.isDirectory(flat) -> flat
            Files.isDirectory(norm.resolve("bitmaps")) -> norm
            else -> null
        }
    }

    private fun buildTileAverageColorMap(
        map: MapDefinition,
        visuals: PreparedVisualAssets?,
        originalDirectory: Path?,
        tilesetSampler: (TilesetPaletteKey) -> CachedTilesetColors?,
        embeddedTilesetSampler: (TilesetPaletteKey, ByteArray) -> CachedTilesetColors?,
    ): Map<Int, TileAverageColor> {
        if (map.tileSets.isEmpty()) return emptyMap()

        val originalTilesetRoot = resolveOriginalTilesetRoot(originalDirectory)
        val resolvedAtlases = map.tileSets.map { rawDef ->
            val atlas = VisualTileAtlas.from(rawDef)
            val resolved = TilesetAtlasResolver.resolveAtlasImage(atlas, visuals, originalTilesetRoot)
            atlas.copy(
                imagePath = resolved.path,
                transparentColor = resolved.transparentColor,
                pixelTileWidth = resolved.pixelTileWidth,
                pixelTileHeight = resolved.pixelTileHeight,
                margin = if (resolved.tier == 1 || resolved.tier == 2) resolved.margin else atlas.margin,
                spacing = if (resolved.tier == 1 || resolved.tier == 2) resolved.spacing else atlas.spacing,
                isPlaceholderFallback = resolved.tier == 4,
                embeddedImageBytes = resolved.embeddedImageBytes,
                embeddedImageSha256 = resolved.embeddedImageSha256,
            )
        }

        val activeGids = LinkedHashSet<Int>(256)
        if (map.visualLayers.isNotEmpty()) {
            activeGids.addAll(TilesetAtlasResolver.collectActiveVisualGids(map.visualLayers))
        }
        val ground = map.groundGids
        for (i in 0 until ground.size) {
            val clean = GroundRules.stripFlipFlags(ground[i])
            if (clean != 0) activeGids.add(clean)
        }
        if (activeGids.isEmpty()) return emptyMap()

        val activeAtlases = TilesetAtlasResolver.activeAtlases(resolvedAtlases, activeGids)
        if (activeAtlases.isEmpty()) return emptyMap()

        val gidColors = HashMap<Int, TileAverageColor>(activeGids.size * 2)
        for (atlas in activeAtlases) {
            val uploadKey = TilesetAtlasResolver.textureUploadKey(atlas)
            val normPath = uploadKey.path
            val embeddedBytes = atlas.embeddedImageBytes
            if (embeddedBytes == null && !Files.isRegularFile(normPath)) continue
            val mtime = if (embeddedBytes != null) 0L else runCatching { Files.getLastModifiedTime(normPath).toMillis() }.getOrDefault(0L)
            val sizeBytes = if (embeddedBytes != null) embeddedBytes.size.toLong() else runCatching { Files.size(normPath) }.getOrDefault(0L)
            val effectiveMargin = if (atlas.isPlaceholderFallback) 0 else atlas.margin
            val effectiveSpacing = if (atlas.isPlaceholderFallback) 0 else atlas.spacing
            val paletteKey = TilesetPaletteKey(
                imagePath = normPath,
                normalizedTransparentColor = uploadKey.normalizedTransparentColor,
                pixelTileWidth = atlas.pixelTileWidth.coerceAtLeast(1),
                pixelTileHeight = atlas.pixelTileHeight.coerceAtLeast(1),
                margin = effectiveMargin,
                spacing = effectiveSpacing,
                isPlaceholderFallback = atlas.isPlaceholderFallback,
                fileLastModifiedMillis = mtime,
                fileSizeBytes = sizeBytes,
                embeddedImageSha256 = uploadKey.embeddedImageSha256,
            )

            val effectiveSampler: (TilesetPaletteKey) -> CachedTilesetColors? = if (embeddedBytes != null) {
                { key -> embeddedTilesetSampler(key, embeddedBytes) }
            } else {
                tilesetSampler
            }
            val cached = getOrLoadTilesetColors(paletteKey, effectiveSampler) ?: continue
            if (cached.capacity <= 0) continue

            val availCols = cached.availCols.coerceAtLeast(1)
            val availRows = cached.availRows.coerceAtLeast(1)
            val texW = if (cached.textureWidth > 0) cached.textureWidth
            else 2 * effectiveMargin + availCols * paletteKey.pixelTileWidth + (availCols - 1).coerceAtLeast(0) * effectiveSpacing
            val texH = if (cached.textureHeight > 0) cached.textureHeight
            else 2 * effectiveMargin + availRows * paletteKey.pixelTileHeight + (availRows - 1).coerceAtLeast(0) * effectiveSpacing
            val layout = TilesetAtlasResolver.computeAtlasGridLayout(
                textureWidth = texW,
                textureHeight = texH,
                pixelTileWidth = paletteKey.pixelTileWidth,
                pixelTileHeight = paletteKey.pixelTileHeight,
                margin = effectiveMargin,
                spacing = effectiveSpacing,
                declaredColumns = atlas.columns,
                tileCount = atlas.tileCount,
                isPlaceholderFallback = atlas.isPlaceholderFallback,
            )
            val isMisc = !atlas.isPlaceholderFallback &&
                (atlas.name.equals("misc", ignoreCase = true) ||
                    atlas.imageSource.replace('\\', '/').substringAfterLast('/').equals("misc.png", ignoreCase = true))

            for (index in 0 until atlas.tileCount) {
                val gid = atlas.firstGid + index
                if (gid !in activeGids) continue
                val isMiscRandomTreeMarker = isMisc && index == 9 && atlas.tileCount > 10 &&
                    (10 / layout.effectiveCols) < layout.availRows
                val rect = TilesetAtlasResolver.sliceTileRect(
                    layout = layout,
                    localIndex = index,
                    overrideIndex = if (isMiscRandomTreeMarker) 10 else null,
                )
                val tableIdx = (rect.row * availCols + rect.col).coerceIn(0, cached.capacity - 1)
                gidColors[gid] = cached.tileColors[tableIdx]
            }
        }
        return gidColors
    }

    private fun getOrLoadTilesetColors(
        key: TilesetPaletteKey,
        tilesetSampler: (TilesetPaletteKey) -> CachedTilesetColors?,
    ): CachedTilesetColors? {
        synchronized(cacheLock) {
            tilesetColorCache[key]?.let {
                cacheHitCountForTest++
                return it
            }
        }
        val sampled = tilesetSampler(key) ?: return null
        synchronized(cacheLock) {
            tilesetColorCache[key]?.let {
                cacheHitCountForTest++
                return it
            }
            tilesetColorCache[key] = sampled
            decodeCountForTest++
            return sampled
        }
    }

    private fun sampleEmbeddedTilesetWithPixmap(key: TilesetPaletteKey, bytes: ByteArray): CachedTilesetColors? {
        val pixmap = try {
            Pixmap(bytes, 0, bytes.size)
        } catch (_: Throwable) {
            return null
        }
        return samplePixmapColors(key, pixmap)
    }

    private fun sampleTilesetWithPixmap(key: TilesetPaletteKey): CachedTilesetColors? {
        val pixmap = try {
            val normalized = key.imagePath.toAbsolutePath().normalize()
            Pixmap(Gdx.files?.absolute(normalized.toString()) ?: FileHandle(normalized.toFile()))
        } catch (_: Throwable) {
            // Gracefully falls back when LibGDX natives are unavailable (e.g. Android host JVM unit tests)
            // or an individual tileset image is corrupt/unreadable.
            return null
        }
        return samplePixmapColors(key, pixmap)
    }

    private fun samplePixmapColors(key: TilesetPaletteKey, pixmap: Pixmap): CachedTilesetColors {
        try {
            val transHex = key.normalizedTransparentColor
            if (transHex != null) {
                val rgb = transHex.toIntOrNull(16)
                if (rgb != null) {
                    pixmap.blending = Pixmap.Blending.None
                    for (y in 0 until pixmap.height) {
                        for (x in 0 until pixmap.width) {
                            if (pixmap.getPixel(x, y) ushr 8 == rgb) {
                                pixmap.drawPixel(x, y, 0)
                            }
                        }
                    }
                }
            }
            val stepX = (key.pixelTileWidth + key.spacing).coerceAtLeast(1)
            val stepY = (key.pixelTileHeight + key.spacing).coerceAtLeast(1)
            val availCols = ((pixmap.width - 2 * key.margin + key.spacing) / stepX).coerceAtLeast(1)
            val availRows = ((pixmap.height - 2 * key.margin + key.spacing) / stepY).coerceAtLeast(1)
            val count = availCols * availRows
            val colors = Array(count) { idx ->
                val c = idx % availCols
                val r = idx / availCols
                val rx = (key.margin + c * stepX).coerceIn(0, (pixmap.width - 1).coerceAtLeast(0))
                val ry = (key.margin + r * stepY).coerceIn(0, (pixmap.height - 1).coerceAtLeast(0))
                val rw = key.pixelTileWidth.coerceAtMost(pixmap.width - rx).coerceAtLeast(1)
                val rh = key.pixelTileHeight.coerceAtMost(pixmap.height - ry).coerceAtLeast(1)
                TerrainTileColorSampler.samplePixmapTile(pixmap, rx, ry, rw, rh)
            }
            return CachedTilesetColors(availCols, availRows, colors, pixmap.width, pixmap.height)
        } finally {
            pixmap.dispose()
        }
    }

    private fun fillRect(buf: IntArray, bufW: Int, bufH: Int, rx: Int, ry: Int, rw: Int, rh: Int, rgba: Int) {
        val x0 = rx.coerceAtLeast(0)
        val y0 = ry.coerceAtLeast(0)
        val x1 = (rx + rw).coerceAtMost(bufW)
        val y1 = (ry + rh).coerceAtMost(bufH)
        for (py in y0 until y1) {
            val rowOff = py * bufW
            for (px in x0 until x1) {
                buf[rowOff + px] = rgba
            }
        }
    }
}
