package com.rustedwarfare.reforge.client.assets
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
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
    )

    data class BuiltInDemoMap(val id: String, val displayName: String, val path: Path)

    private fun isExtractedRootValid(root: Path?): Boolean {
        if (root == null || !Files.isDirectory(root)) return false
        return Files.isRegularFile(root.resolve("visuals/placeholder/tilesets/grass.png")) &&
            Files.isRegularFile(root.resolve("maps/skirmish/river_crossing.tmx"))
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

    fun packagedMapsDir(): Path = ensurePackagedRoot().resolve("maps/skirmish")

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
        val active = HashSet<Int>(256)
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
    fun ownerOf(tileSets: List<VisualTileAtlas>, cleanGid: Int): VisualTileAtlas? {
        if (cleanGid == 0) return null
        var candidate: VisualTileAtlas? = null
        for (atlas in tileSets) {
            if (cleanGid.toLong() >= atlas.firstGid.toLong()) {
                if (candidate == null || atlas.firstGid >= candidate.firstGid) {
                    candidate = atlas
                }
            }
        }
        val chosen = candidate ?: return null
        return if (cleanGid.toLong() < chosen.firstGid.toLong() + chosen.tileCount.toLong()) chosen else null
    }

    /** Normalized GPU texture upload key for deduplicating shared PNGs across multiple tilesets. */
    data class TextureUploadKey(val path: Path, val normalizedTransparentColor: String?)

    fun textureUploadKey(atlas: VisualTileAtlas): TextureUploadKey = TextureUploadKey(
        path = atlas.imagePath.toAbsolutePath().normalize(),
        normalizedTransparentColor = atlas.transparentColor?.trim()?.removePrefix("#")?.lowercase()?.takeIf { it.isNotEmpty() },
    )

    /** Deduplicates active atlases into unique (path, normalizedTransparentColor) GPU upload slots. */
    fun uniqueTextureUploadKeys(atlases: List<VisualTileAtlas>): List<TextureUploadKey> =
        atlases.mapTo(LinkedHashSet()) { textureUploadKey(it) }.toList()

    /** Returns only those atlases that own at least one active non-zero GID across visual layers. */
    fun activeAtlases(tileSets: List<VisualTileAtlas>, activeGids: Set<Int>): List<VisualTileAtlas> {
        if (activeGids.isEmpty()) return emptyList()
        val used = LinkedHashSet<VisualTileAtlas>()
        for (gid in activeGids) {
            ownerOf(tileSets, gid)?.let { used.add(it) }
        }
        return used.toList()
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
                val pw = if (declW > 0 && packOverride.pixelWidth % declW == 0) {
                    (atlas.tileWidth * (packOverride.pixelWidth / declW)).coerceAtLeast(1)
                } else {
                    atlas.tileWidth
                }
                val ph = if (declH > 0 && packOverride.pixelHeight % declH == 0) {
                    (atlas.tileHeight * (packOverride.pixelHeight / declH)).coerceAtLeast(1)
                } else {
                    atlas.tileHeight
                }
                return ResolvedAtlasImage(packOverride.path, transparentColor = null, pixelTileWidth = pw, pixelTileHeight = ph, tier = 1)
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
                        transparentColor = null,
                        pixelTileWidth = resolved?.let { it.pixelWidth / cols } ?: atlas.tileWidth,
                        pixelTileHeight = resolved?.let { it.pixelHeight / rows } ?: atlas.tileHeight,
                        tier = 1,
                    )
                }
            }
        }

        // Tier 2: Map/TSX direct relative path
        if (Files.isRegularFile(atlas.imagePath) && Files.isReadable(atlas.imagePath)) {
            return ResolvedAtlasImage(atlas.imagePath, atlas.transparentColor, atlas.pixelTileWidth, atlas.pixelTileHeight, tier = 2)
        }

        // Tier 3: Configured local original assets tilesets/ fallback (safe path containment)
        val effectiveOriginalRoot = originalTilesetRoot ?: visuals?.selection?.originalDirectory?.let { dir ->
            val direct = dir.resolve("assets/tilesets")
            val flat = dir.resolve("tilesets")
            when {
                Files.isDirectory(direct) -> direct
                Files.isDirectory(flat) -> flat
                Files.isDirectory(dir.resolve("bitmaps")) -> dir
                else -> null
            }
        }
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
                    return ResolvedAtlasImage(norm, atlas.transparentColor, atlas.tileWidth, atlas.tileHeight, tier = 3)
                }
            }
        }

        // Tier 4: Packaged public placeholder biome fallback
        val biomeFile = choosePlaceholderBiomeFile(atlas)
        val fallbackPath = placeholderTilesetDir().resolve(biomeFile)
        return ResolvedAtlasImage(fallbackPath, transparentColor = null, pixelTileWidth = atlas.tileWidth, pixelTileHeight = atlas.tileHeight, tier = 4)
    }

    fun choosePlaceholderBiomeFile(atlas: VisualTileAtlas): String {
        val hint = (atlas.name + " " + atlas.imageSource).lowercase()
        return when {
            "deepwater" in hint || "deep water" in hint -> "deep_water.png"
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
    )
}
