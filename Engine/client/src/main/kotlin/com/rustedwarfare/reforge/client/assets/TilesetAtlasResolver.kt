package com.rustedwarfare.reforge.client.assets
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.badlogic.gdx.graphics.Pixmap
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.outgame.*

/**
 * ADR-013 four-tier tileset image resolver & active-GID scanner.
 *
 * Resolution order:
 * 1. Enabled resource pack override (reforge:tileset/<normalized> or legacy reforge:terrain/<layout>)
 * 2. Direct map/TSX relative imagePath (verified readable file)
 * 3. Configured local original assets tilesets/ directory fallback (private local only)
 * 4. Packaged self-owned public placeholder biome tileset fallback
 */
internal object TilesetAtlasResolver {
    private val extractedPlaceholdersLock = Any()
    @Volatile
    private var cachedPackagedRoot: Path? = null
    @Volatile
    internal var extractionCountForTest: Int = 0
        private set

    private val demoSheets = listOf("base_terrain", "units_markers")

    private val placeholderFiles = listOf(
        "base_terrain.png",
        "base_terrain.tsx",
        "units_markers.png",
        "units_markers.tsx",
        "grass.png",
        "dirt.png",
        "sand.png",
        "shallow_water.png",
        "deep_water.png",
        "mountain.png",
        "snow.png",
        "lava.png",
        "ridge.png",
        "bridge.png",
        "misc.png",
    )

    private val builtInDemoMaps = listOf(
        "river_crossing.tmx" to "River Crossing (2p · Built-in)",
        "volcanic_archipelago.tmx" to "Volcanic Archipelago (2p · Built-in)",
    )

    private val allPackagedSkirmishMapFiles = listOf(
        "river_crossing.tmx",
        "volcanic_archipelago.tmx",
        "ring_atoll.tmx",
        "dual_front_transfer.map",
        "corridor_breakthrough.map",
        "elevator_extraction.map",
        "colossus_awakening.map",
        "veteran_bastion_defense.map",
        "reforge_feature_gallery.map",
    )

    internal val scenarioPackages = allPackagedSkirmishMapFiles.filter { it.endsWith(".map") }

    data class BuiltInDemoMap(val id: String, val displayName: String, val path: Path)

    private fun isExtractedRootValid(root: Path?): Boolean {
        if (root == null || !Files.isDirectory(root)) return false
        return Files.isRegularFile(root.resolve("visuals/placeholder/tilesets/grass.png")) &&
            demoSheets.all { Files.isRegularFile(root.resolve("demo-tiles/terrain/$it.tsx")) &&
                Files.isRegularFile(root.resolve("demo-tiles/bitmaps/$it.png")) } &&
            allPackagedSkirmishMapFiles.all { Files.isRegularFile(root.resolve("maps/skirmish/$it")) }
    }

    private fun ensurePackagedRoot(): Path {
        val current = cachedPackagedRoot
        if (isExtractedRootValid(current)) return checkNotNull(current)
        synchronized(extractedPlaceholdersLock) {
            val recheck = cachedPackagedRoot
            if (isExtractedRootValid(recheck)) return checkNotNull(recheck)
            val extracted = extractPackagedRoot()
            cachedPackagedRoot = extracted
            extractionCountForTest++
            return extracted
        }
    }

    fun builtInSkirmishMaps(): List<BuiltInDemoMap> {
        val mapsDir = packagedMapsDir()
        return builtInDemoMaps.map { (file, label) ->
            BuiltInDemoMap(file.removeSuffix(".tmx"), label, mapsDir.resolve(file))
        }
    }

    fun isPackagedMap(path: Path): Boolean =
        cachedPackagedRoot?.resolve("maps/skirmish") == path.parent && path.fileName.toString() in allPackagedSkirmishMapFiles

    fun packagedMapsDir(): Path = ensurePackagedRoot().resolve("maps/skirmish")

    /** TSX descriptors for exported single-file demos, with only their two image dependencies. */
    fun demoDeclarations(): Path = ensurePackagedRoot().resolve("demo-tiles")

    private fun packagedTilesets(): Path? = cachedPackagedRoot?.resolve("visuals/placeholder/tilesets")

    fun placeholderTilesetDir(): Path = ensurePackagedRoot().resolve("visuals/placeholder/tilesets")

    /**
     * Deterministically removes the extracted packaged map/tileset cache directory without relying
     * on JVM shutdown file deletion hooks (which do not run on Android process termination and leak entries).
     * Subsequent calls to [placeholderTilesetDir] or [builtInSkirmishMaps] lazily re-extract once.
     */
    fun clearExtractedCache() {
        val rootToDelete: Path?
        synchronized(extractedPlaceholdersLock) {
            rootToDelete = cachedPackagedRoot
            cachedPackagedRoot = null
        }
        if (rootToDelete != null && Files.exists(rootToDelete)) {
            val normalizedRoot = rootToDelete.toAbsolutePath().normalize()
            Files.walk(normalizedRoot).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { entry ->
                    val normalizedEntry = entry.toAbsolutePath().normalize()
                    if (normalizedEntry.startsWith(normalizedRoot)) {
                        Files.deleteIfExists(normalizedEntry)
                    }
                }
            }
        }
        OutGameMapCatalog.invalidateCache()
    }

    internal fun resetExtractionCountForTest() {
        synchronized(extractedPlaceholdersLock) {
            extractionCountForTest = 0
        }
    }

    private fun extractPackagedRoot(): Path {
        val root = Files.createTempDirectory("reforge-maps-tilesets-").toAbsolutePath().normalize()
        val tilesetsDir = Files.createDirectories(root.resolve("visuals/placeholder/tilesets"))
        for (name in placeholderFiles) {
            val stream = TilesetAtlasResolver::class.java.getResourceAsStream("/visuals/placeholder/tilesets/$name")
                ?: error("Missing packaged placeholder tileset resource: /visuals/placeholder/tilesets/$name")
            val target = tilesetsDir.resolve(name)
            stream.use { Files.write(target, it.readBytes()) }
        }
        // Deliberately separate descriptors from images. The TMX reader first looks
        // beside the TSX, then searches configured bitmap roots in priority order.
        val declarations = Files.createDirectories(root.resolve("demo-tiles/terrain"))
        val dependencies = Files.createDirectories(root.resolve("demo-tiles/bitmaps"))
        for (name in demoSheets) {
            Files.copy(tilesetsDir.resolve("$name.tsx"), declarations.resolve("$name.tsx"))
            Files.copy(tilesetsDir.resolve("$name.png"), dependencies.resolve("$name.png"))
        }
        val mapsDir = Files.createDirectories(root.resolve("maps/skirmish"))
        for (file in allPackagedSkirmishMapFiles) {
            val stream = TilesetAtlasResolver::class.java.getResourceAsStream("/maps/skirmish/$file") ?: continue
            val target = mapsDir.resolve(file)
            stream.use { Files.write(target, it.readBytes()) }
        }
        return root
    }

    /** Collects the set of clean non-zero GIDs referenced across all visual layers of a map. */
    fun collectActiveVisualGids(visualLayers: List<MapVisualLayer>): Set<Int> {
        val active = LinkedHashSet<Int>(256)
        for (layer in visualLayers) {
            val raw = layer.rawGids
            for (value in raw) {
                val clean = GroundRules.stripFlipFlags(value)
                if (clean != 0) active.add(clean)
            }
        }
        return active
    }

    /** Resolves which VisualTileAtlas owns a clean GID using Tiled latest-firstgid semantics. */
    fun plan(tileSets: List<VisualTileAtlas>): TilesetSlicePlanner =
        tileSets as? TilesetSlicePlanner ?: TilesetSlicePlanner(tileSets)

    fun ownerOf(tileSets: List<VisualTileAtlas>, cleanGid: Int): VisualTileAtlas? =
        plan(tileSets).owner(cleanGid)

    data class TextureUploadKey(
        val path: Path,
        val normalizedTransparentColor: String?,
        val embeddedImageSha256: String? = null,
    )

    fun textureUploadKey(atlas: VisualTileAtlas): TextureUploadKey = TextureUploadKey(
        path = if (atlas.embeddedImageSha256 != null) atlas.imagePath else atlas.imagePath.toAbsolutePath().normalize(),
        normalizedTransparentColor = atlas.transparentColor?.trim()?.removePrefix("#")?.lowercase()?.takeIf { it.isNotEmpty() },
        embeddedImageSha256 = atlas.embeddedImageSha256,
    )

    /** Dynamic, size-lock-free grid layout derived purely from actual texture pixels and tileset metadata. */
    /** Consumes the decoded sheet. RGB-only PNGs need an alpha channel before applying a color key. */
    fun applyColorKey(source: Pixmap, normalized: String?): Pixmap {
        if (normalized == null) return source
        var pixels = source
        try {
            val rgb = normalized.toInt(16)
            if (source.format != Pixmap.Format.RGBA8888) {
                pixels = Pixmap(source.width, source.height, Pixmap.Format.RGBA8888)
                pixels.blending = Pixmap.Blending.None
                pixels.drawPixmap(source, 0, 0)
            }
            pixels.blending = Pixmap.Blending.None
            for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                if (pixels.getPixel(x, y) ushr 8 == rgb) pixels.drawPixel(x, y, 0)
            }
            return pixels
        } catch (failure: Throwable) {
            pixels.dispose()
            throw failure
        } finally {
            if (pixels !== source) source.dispose()
        }
    }

    data class AtlasGridLayout(
        val textureWidth: Int,
        val textureHeight: Int,
        val pixelTileWidth: Int,
        val pixelTileHeight: Int,
        val effectiveMargin: Int,
        val effectiveSpacing: Int,
        val stepX: Int,
        val stepY: Int,
        val availCols: Int,
        val availRows: Int,
        val effectiveCols: Int,
        val maxCapacity: Int,
        val fitsDirect: Boolean,
    )

    /** Clamped source pixel rectangle for one tile inside a loaded atlas texture. */
    data class TileSliceRect(val x: Int, val y: Int, val width: Int, val height: Int, val col: Int, val row: Int)

    fun computeAtlasGridLayout(
        textureWidth: Int,
        textureHeight: Int,
        pixelTileWidth: Int,
        pixelTileHeight: Int,
        margin: Int,
        spacing: Int,
        declaredColumns: Int,
        tileCount: Int,
        isPlaceholderFallback: Boolean,
    ): AtlasGridLayout {
        val safeTexW = textureWidth.coerceAtLeast(1)
        val safeTexH = textureHeight.coerceAtLeast(1)
        val safeTileW = pixelTileWidth.coerceAtLeast(1)
        val safeTileH = pixelTileHeight.coerceAtLeast(1)
        val effectiveMargin = if (isPlaceholderFallback) 0 else margin.coerceAtLeast(0)
        val effectiveSpacing = if (isPlaceholderFallback) 0 else spacing.coerceAtLeast(0)
        val stepX = (safeTileW + effectiveSpacing).coerceAtLeast(1)
        val stepY = (safeTileH + effectiveSpacing).coerceAtLeast(1)
        val availCols = ((safeTexW - 2 * effectiveMargin + effectiveSpacing) / stepX).coerceAtLeast(1)
        val availRows = ((safeTexH - 2 * effectiveMargin + effectiveSpacing) / stepY).coerceAtLeast(1)
        val maxCapacity = (availCols * availRows).coerceAtLeast(1)
        val safeTileCount = tileCount.coerceAtLeast(1)
        val fitsDirect = !isPlaceholderFallback &&
            declaredColumns in 1..availCols &&
            ((safeTileCount - 1) / declaredColumns) < availRows
        val effectiveCols = if (fitsDirect) declaredColumns else availCols
        return AtlasGridLayout(
            textureWidth = safeTexW,
            textureHeight = safeTexH,
            pixelTileWidth = safeTileW,
            pixelTileHeight = safeTileH,
            effectiveMargin = effectiveMargin,
            effectiveSpacing = effectiveSpacing,
            stepX = stepX,
            stepY = stepY,
            availCols = availCols,
            availRows = availRows,
            effectiveCols = effectiveCols,
            maxCapacity = maxCapacity,
            fitsDirect = fitsDirect,
        )
    }

    fun sliceTileRect(layout: AtlasGridLayout, localIndex: Int, overrideIndex: Int? = null): TileSliceRect {
        val rawIndex = overrideIndex ?: localIndex
        val sampleIdx = if (layout.fitsDirect && rawIndex >= 0) {
            val row = rawIndex / layout.effectiveCols
            if (row < layout.availRows) rawIndex else rawIndex % layout.maxCapacity
        } else {
            ((rawIndex % layout.maxCapacity) + layout.maxCapacity) % layout.maxCapacity
        }
        val col = sampleIdx % layout.effectiveCols
        val row = sampleIdx / layout.effectiveCols
        val rx = (layout.effectiveMargin + col * layout.stepX).coerceIn(0, (layout.textureWidth - 1).coerceAtLeast(0))
        val ry = (layout.effectiveMargin + row * layout.stepY).coerceIn(0, (layout.textureHeight - 1).coerceAtLeast(0))
        val rw = layout.pixelTileWidth.coerceAtMost(layout.textureWidth - rx).coerceAtLeast(1)
        val rh = layout.pixelTileHeight.coerceAtMost(layout.textureHeight - ry).coerceAtLeast(1)
        return TileSliceRect(rx, ry, rw, rh, col, row)
    }

    /** Deduplicates active atlases into unique (path, normalizedTransparentColor) GPU upload slots. */
    fun uniqueTextureUploadKeys(atlases: List<VisualTileAtlas>): List<TextureUploadKey> =
        atlases.mapTo(LinkedHashSet()) { textureUploadKey(it) }.toList()

    /** Returns only those atlases that own at least one active non-zero GID across visual layers. */
    fun activeAtlases(tileSets: List<VisualTileAtlas>, activeGids: Set<Int>): List<VisualTileAtlas> =
        plan(tileSets).active(activeGids).keys.toList()

    fun resolve(atlas: VisualTileAtlas, visuals: PreparedVisualAssets?, originalTilesetRoot: Path?): VisualTileAtlas {
        val image = resolveAtlasImage(atlas, visuals, originalTilesetRoot)
        return atlas.copy(
            imagePath = image.path,
            transparentColor = image.transparentColor,
            pixelTileWidth = image.pixelTileWidth,
            pixelTileHeight = image.pixelTileHeight,
            margin = image.margin,
            spacing = image.spacing,
            isPlaceholderFallback = image.tier == 4,
            embeddedImageBytes = image.embeddedImageBytes,
            embeddedImageSha256 = image.embeddedImageSha256,
        )
    }

    /**
     * Resolves the image path for a tileset atlas according to ADR-013 four-tier priority:
     * 1. Resource pack override (exact tileset key or legacy layout key)
     * 2. Map/TSX direct image path
     * 3. Configured local original assets tilesets/ fallback
     * 4. Packaged public placeholder biome fallback
     */
    fun resolveAtlasImage(
        atlas: VisualTileAtlas,
        visuals: PreparedVisualAssets?,
        originalTilesetRoot: Path? = null,
    ): ResolvedAtlasImage {
        val normalizedKey = atlas.normalizedResourceKey()
        val legacyLayout = atlas.legacyLayoutOrNull()

        // Tier 1: Enabled resource pack override
        if (visuals != null) {
            val packTilesetId = runCatching { ResourceId.parse(normalizedKey) }.getOrNull()
            val packOverride = packTilesetId?.let { visuals.resolvedImages?.images?.get(it) }
            if (packOverride != null && Files.isRegularFile(packOverride.path)) {
                val declW = packOverride.declaration.frameWidth
                val declH = packOverride.declaration.frameHeight
                val totalFrames = packOverride.declaration.totalFrames
                if (totalFrames > 1 && packOverride.pixelWidth % totalFrames == 0) {
                    val pw = (packOverride.pixelWidth / totalFrames).coerceAtLeast(1)
                    val ph = packOverride.pixelHeight.coerceAtLeast(1)
                    return ResolvedAtlasImage(
                        path = packOverride.path,
                        transparentColor = atlas.transparentColor,
                        pixelTileWidth = pw,
                        pixelTileHeight = ph,
                        tier = 1,
                        margin = 0,
                        spacing = 0,
                    )
                }
                val scaleX = if (declW > 0 && packOverride.pixelWidth % declW == 0) packOverride.pixelWidth / declW else 1
                val scaleY = if (declH > 0 && packOverride.pixelHeight % declH == 0) packOverride.pixelHeight / declH else 1
                val cols = atlas.columns.coerceAtLeast(1)
                val rows = ((atlas.tileCount + cols - 1) / cols).coerceAtLeast(1)
                val expectedOrigW = 2 * atlas.margin + cols * atlas.pixelTileWidth + (cols - 1).coerceAtLeast(0) * atlas.spacing
                val expectedOrigH = 2 * atlas.margin + rows * atlas.pixelTileHeight + (rows - 1).coerceAtLeast(0) * atlas.spacing
                val (pw, ph, effMargin, effSpacing) = if (scaleX > 1 || scaleY > 1) {
                    val keepMargin = scaleX == scaleY && declW >= expectedOrigW && declH >= expectedOrigH
                    listOf(
                        (atlas.pixelTileWidth * scaleX).coerceAtLeast(1),
                        (atlas.pixelTileHeight * scaleY).coerceAtLeast(1),
                        if (keepMargin) atlas.margin * scaleX else 0,
                        if (keepMargin) atlas.spacing * scaleX else 0,
                    )
                } else {
                    val containsOriginalGrid = packOverride.pixelWidth >= expectedOrigW && packOverride.pixelHeight >= expectedOrigH &&
                        (atlas.margin != 0 || atlas.spacing != 0)
                    val candW = if (!containsOriginalGrid && packOverride.pixelWidth % cols == 0) packOverride.pixelWidth / cols else 0
                    val candH = if (!containsOriginalGrid && packOverride.pixelHeight % rows == 0) packOverride.pixelHeight / rows else 0
                    if (candW > 0 && candH > 0 && candW.toLong() * atlas.tileHeight == candH.toLong() * atlas.tileWidth) {
                        listOf(candW, candH, 0, 0)
                    } else {
                        listOf(atlas.pixelTileWidth, atlas.pixelTileHeight, atlas.margin, atlas.spacing)
                    }
                }
                return ResolvedAtlasImage(
                    path = packOverride.path,
                    transparentColor = atlas.transparentColor,
                    pixelTileWidth = pw,
                    pixelTileHeight = ph,
                    tier = 1,
                    margin = effMargin,
                    spacing = effSpacing,
                )
            }
            if (legacyLayout != null) {
                val resolved = visuals.resolvedImages?.images?.get(ResourceId.parse("reforge:terrain/$legacyLayout"))
                val cols = atlas.columns.coerceAtLeast(1)
                val rows = ((atlas.tileCount + cols - 1) / cols).coerceAtLeast(1)
                if (resolved != null) {
                    require(
                        atlas.columns > 0 && resolved.pixelWidth % atlas.columns == 0 && resolved.pixelHeight % rows == 0 &&
                            resolved.declaration.totalFrames == 1 && resolved.declaration.frameWidth == atlas.columns * atlas.tileWidth &&
                            resolved.declaration.frameHeight == rows * atlas.tileHeight
                    ) { "RESOURCE_PACK_BINDING_INVALID: reforge:terrain/$legacyLayout: Invalid atlas sampling layout" }
                }
                val legacyPath = visuals.terrain[legacyLayout]
                if (legacyPath != null) {
                    return ResolvedAtlasImage(
                        path = legacyPath,
                        transparentColor = atlas.transparentColor,
                        pixelTileWidth = resolved?.let { it.pixelWidth / cols } ?: atlas.tileWidth,
                        pixelTileHeight = resolved?.let { it.pixelHeight / rows } ?: atlas.tileHeight,
                        tier = 1,
                    )
                }
            }
        }

        // Tier 2: Embedded .map private PNG asset or Map/TSX direct relative path
        if (atlas.embeddedImageBytes != null) {
            return ResolvedAtlasImage(
                path = atlas.imagePath,
                transparentColor = atlas.transparentColor,
                pixelTileWidth = atlas.pixelTileWidth,
                pixelTileHeight = atlas.pixelTileHeight,
                tier = 2,
                margin = atlas.margin,
                spacing = atlas.spacing,
                embeddedImageBytes = atlas.embeddedImageBytes,
                embeddedImageSha256 = atlas.embeddedImageSha256,
            )
        }
        val packaged = packagedTilesets()
        val effectiveOriginalRoot = originalTilesetRoot?.takeUnless { it == packaged }
            ?: visuals?.selection?.originalDirectory?.let { dir ->
                val direct = dir.resolve("assets/tilesets")
                val flat = dir.resolve("tilesets")
                when {
                    Files.isDirectory(direct) -> direct
                    Files.isDirectory(flat) -> flat
                    Files.isDirectory(dir.resolve("bitmaps")) -> dir
                    else -> null
                }
            }
        // Resolving a copied TMX with bundled TSX metadata must not promote
        // fallback pixels to direct map assets or shadow a later original pack.
        val placeholder = atlas.isPlaceholderFallback || (packaged != null &&
            (atlas.imagePath.parent == packaged || atlas.imagePath.parent == cachedPackagedRoot?.resolve("demo-tiles/bitmaps")))
        if (!placeholder && Files.isRegularFile(atlas.imagePath) && Files.isReadable(atlas.imagePath)) {
            // The TMX reader can already have found this image through a configured fallback root.
            val fromOriginal = effectiveOriginalRoot != null &&
                atlas.imagePath.toAbsolutePath().normalize().startsWith(effectiveOriginalRoot.toAbsolutePath().normalize())
            return ResolvedAtlasImage(
                path = atlas.imagePath,
                transparentColor = atlas.transparentColor,
                pixelTileWidth = atlas.pixelTileWidth,
                pixelTileHeight = atlas.pixelTileHeight,
                tier = if (fromOriginal) 3 else 2,
                margin = atlas.margin,
                spacing = atlas.spacing,
            )
        }

        // Tier 3: Configured local original assets tilesets/ fallback (safe path containment)
        if (effectiveOriginalRoot != null && Files.isDirectory(effectiveOriginalRoot)) {
            val baseNorm = effectiveOriginalRoot.toAbsolutePath().normalize()
            val normalizedRel = atlas.imageSource.replace('\\', '/').trim()
            val fileName = normalizedRel.substringAfterLast('/')
            val safeRel = normalizedRel.takeIf { it.isNotEmpty() && !it.startsWith("/") && !it.contains(":") }
            val safeFile = fileName.takeIf { it.isNotEmpty() && it != "." && it != ".." && !it.contains(":") }
            val candidates = buildList {
                if (safeRel != null) runCatching { baseNorm.resolve(safeRel) }.getOrNull()?.let(::add)
                if (safeFile != null) {
                    runCatching { baseNorm.resolve("bitmaps").resolve(safeFile) }.getOrNull()?.let(::add)
                    runCatching { baseNorm.resolve(safeFile) }.getOrNull()?.let(::add)
                }
            }
            for (candidate in candidates) {
                val norm = candidate.toAbsolutePath().normalize()
                if (norm.startsWith(baseNorm) && !norm.isAbsolute.not() && Files.isRegularFile(norm) && Files.isReadable(norm)) {
                    return ResolvedAtlasImage(norm, atlas.transparentColor, atlas.pixelTileWidth, atlas.pixelTileHeight,
                        tier = 3, margin = atlas.margin, spacing = atlas.spacing)
                }
            }
        }

        // Tier 4: Packaged public placeholder biome fallback
        val biomeFile = choosePlaceholderBiomeFile(atlas)
        val fallbackPath = placeholderTilesetDir().resolve(biomeFile)
        return ResolvedAtlasImage(fallbackPath, transparentColor = null, pixelTileWidth = 20, pixelTileHeight = 20, tier = 4)
    }

    fun choosePlaceholderBiomeFile(atlas: VisualTileAtlas): String {
        val hint = (atlas.name + " " + atlas.imageSource).lowercase()
        return when {
            "base_terrain" in hint -> "base_terrain.png"
            "units_markers" in hint -> "units_markers.png"
            "deep_water" in hint || "deepwater" in hint || "deep water" in hint -> "deep_water.png"
            "water" in hint -> "shallow_water.png"
            "lava" in hint -> "lava.png"
            "snow" in hint || "ice" in hint -> "snow.png"
            "sand" in hint || "dust" in hint -> "sand.png"
            "bridge" in hint -> "bridge.png"
            "mountain" in hint || "stone" in hint || "rock" in hint -> "mountain.png"
            "ridge" in hint || "cliff" in hint -> "ridge.png"
            "dirt" in hint -> "dirt.png"
            "misc" in hint || "decoration" in hint -> "misc.png"
            else -> "grass.png"
        }
    }

    data class ResolvedAtlasImage(
        val path: Path,
        val transparentColor: String?,
        val pixelTileWidth: Int,
        val pixelTileHeight: Int,
        val tier: Int,
        val margin: Int = 0,
        val spacing: Int = 0,
        val embeddedImageBytes: ByteArray? = null,
        val embeddedImageSha256: String? = null,
    )
}
