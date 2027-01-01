package com.rustedwarfare.reforge.client.outgame
import com.rustedwarfare.reforge.core.content.CoreModCatalog
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Locale
import java.util.stream.Collectors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*

/**
 * Filter modes for the shared fullscreen [MapPickerScreen] (UI Supplement §4.3 & §5).
 */
internal enum class MapCategory(val labelKey: String) {
    ALL("maps.all"), STANDARD("maps.standard"), CAMPAIGN("maps.campaign");

    fun accepts(entry: MapPickerEntry): Boolean = when (this) {
        ALL -> true
        STANDARD -> !entry.campaign && entry.catalogSceneId == null
        CAMPAIGN -> entry.campaign
    }
}

internal enum class MapPickerFilter {
    SKIRMISH,
    FREE_SANDBOX,
    ALL,
}

/**
 * Immutable playable `.tmx` map entry consumed by [MapPickerScreen], Skirmish Lobby, Free Sandbox, and Match Loading card.
 */
internal class MapPickerEntry private constructor(
    val id: String,
    val slug: String,
    val titleKeyOrRaw: String,
    val isTranslationKey: Boolean,
    val tmxPath: Path?,
    val catalogSceneId: String?,
    private val eagerMapDefinition: MapDefinition?,
    private val mapDefinitionLoader: (() -> MapDefinition)?,
    private val eagerSpawnPointsNormalized: List<Pair<Float, Float>>?,
    private val spawnPointsLoader: ((MapDefinition) -> List<Pair<Float, Float>>)?,
    val thumbnailPath: Path?,
    val explicitMaxPlayers: Int?,
    val packageId: String? = null,
    private val embeddedPreviewLoader: (() -> ByteArray?)? = null,
) {
    constructor(
        id: String,
        slug: String,
        titleKeyOrRaw: String,
        isTranslationKey: Boolean,
        tmxPath: Path?,
        catalogSceneId: String? = null,
        mapDefinition: MapDefinition,
        spawnPointsNormalized: List<Pair<Float, Float>>,
        thumbnailPath: Path? = null,
        explicitMaxPlayers: Int? = null,
        packageId: String? = null,
        embeddedPreviewLoader: (() -> ByteArray?)? = null,
    ) : this(
        id = id,
        slug = slug,
        titleKeyOrRaw = titleKeyOrRaw,
        isTranslationKey = isTranslationKey,
        tmxPath = tmxPath,
        catalogSceneId = catalogSceneId,
        eagerMapDefinition = mapDefinition,
        mapDefinitionLoader = null,
        eagerSpawnPointsNormalized = spawnPointsNormalized,
        spawnPointsLoader = null,
        thumbnailPath = thumbnailPath,
        explicitMaxPlayers = explicitMaxPlayers,
        packageId = packageId,
        embeddedPreviewLoader = embeddedPreviewLoader,
    )

    private val lazyMap = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        eagerMapDefinition ?: checkNotNull(mapDefinitionLoader).invoke()
    }

    private val lazySpawns: List<Pair<Float, Float>> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        eagerSpawnPointsNormalized ?: checkNotNull(spawnPointsLoader).invoke(lazyMap.value)
    }

    val mapDefinition: MapDefinition
        get() = eagerMapDefinition ?: lazyMap.value

    val sampleBadge: String? get() = when (packageId) {
        "reforge:elevator_extraction", "reforge:colossus_awakening", "reforge:veteran_bastion_defense" -> "maps.storyBadge"
        in OutGameMapCatalog.officialSamplePackageIds -> "maps.demoBadge"
        else -> null
    }
    val campaign get() = sampleBadge != null ||
        (selectable && mapDefinition.lobby.category == "campaign_demo")
    val hazards get() = if (selectable) mapDefinition.scriptHazards else emptyList()

    internal val selectable: Boolean get() = eagerMapDefinition != null || lazyMap.isInitialized()

    val spawnPointsNormalized: List<Pair<Float, Float>>
        get() = eagerSpawnPointsNormalized ?: lazySpawns

    val maxPlayers: Int
        get() = (explicitMaxPlayers ?: spawnPointsNormalized.size).coerceIn(2, 10)

    internal fun loadEmbeddedPreviewBytes(): ByteArray? = embeddedPreviewLoader?.invoke()

    fun localizedTitle(language: UiLanguage = UiStrings.currentLanguage): String =
        if (isTranslationKey) UiStrings.get(titleKeyOrRaw, language) else titleKeyOrRaw

    fun copy(
        id: String = this.id,
        slug: String = this.slug,
        titleKeyOrRaw: String = this.titleKeyOrRaw,
        isTranslationKey: Boolean = this.isTranslationKey,
        tmxPath: Path? = this.tmxPath,
        catalogSceneId: String? = this.catalogSceneId,
        mapDefinition: MapDefinition? = null,
        spawnPointsNormalized: List<Pair<Float, Float>>? = null,
        thumbnailPath: Path? = this.thumbnailPath,
        explicitMaxPlayers: Int? = this.explicitMaxPlayers,
    ): MapPickerEntry = MapPickerEntry(
        id = id,
        slug = slug,
        titleKeyOrRaw = titleKeyOrRaw,
        isTranslationKey = isTranslationKey,
        tmxPath = tmxPath,
        catalogSceneId = catalogSceneId,
        eagerMapDefinition = mapDefinition ?: this.eagerMapDefinition,
        mapDefinitionLoader = if (mapDefinition != null) null else this.mapDefinitionLoader,
        eagerSpawnPointsNormalized = spawnPointsNormalized ?: this.eagerSpawnPointsNormalized,
        spawnPointsLoader = if (spawnPointsNormalized != null) null else this.spawnPointsLoader,
        thumbnailPath = thumbnailPath,
        explicitMaxPlayers = explicitMaxPlayers,
        packageId = packageId,
        embeddedPreviewLoader = embeddedPreviewLoader,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MapPickerEntry) return false
        return id == other.id &&
            slug == other.slug &&
            titleKeyOrRaw == other.titleKeyOrRaw &&
            isTranslationKey == other.isTranslationKey &&
            tmxPath == other.tmxPath &&
            catalogSceneId == other.catalogSceneId &&
            thumbnailPath == other.thumbnailPath &&
            explicitMaxPlayers == other.explicitMaxPlayers
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + slug.hashCode()
        result = 31 * result + titleKeyOrRaw.hashCode()
        result = 31 * result + isTranslationKey.hashCode()
        result = 31 * result + (tmxPath?.hashCode() ?: 0)
        result = 31 * result + (catalogSceneId?.hashCode() ?: 0)
        result = 31 * result + (thumbnailPath?.hashCode() ?: 0)
        result = 31 * result + (explicitMaxPlayers ?: 0)
        return result
    }

    override fun toString(): String =
        "MapPickerEntry(id='$id', title='$titleKeyOrRaw', maxPlayers=$maxPlayers, tmxPath=$tmxPath)"

    companion object {
        internal fun lazyTmx(
            id: String,
            slug: String,
            titleKeyOrRaw: String,
            tmxPath: Path,
            thumbnailPath: Path?,
            explicitMaxPlayers: Int,
            fallbackRoots: List<Path>,
        ): MapPickerEntry = MapPickerEntry(
            id = id,
            slug = slug,
            titleKeyOrRaw = titleKeyOrRaw,
            isTranslationKey = false,
            tmxPath = tmxPath,
            catalogSceneId = null,
            eagerMapDefinition = null,
            mapDefinitionLoader = {
                when (val res = PickerIo.load(tmxPath, fallbackRoots)) {
                    is ContentResult.Success -> res.value
                    is ContentResult.Failure -> error("Failed to load skirmish map $tmxPath: ${res.error.describe()}")
                }
            },
            eagerSpawnPointsNormalized = null,
            spawnPointsLoader = { map -> OutGameMapCatalog.extractNormalizedSpawns(map, explicitMaxPlayers) },
            thumbnailPath = thumbnailPath,
            explicitMaxPlayers = explicitMaxPlayers,
        )
    }
}

/**
 * Real playable `.tmx` skirmish map catalog (UI Supplement §4.3 & `UI-P004-008`):
 * - Scans configured original installation `assets/maps/skirmish/` `.tmx` files (48 official skirmish maps with native `*_map.png` thumbnails),
 *   isolating campaign/challenge/survival script maps;
 * - Scans user-private `maps/` `.tmx` directory when present;
 * - Falls back to packaged self-owned playable `.tmx` maps ONLY when no original skirmish maps are present (public clone / CI);
 * - Sorts ascending by player count (`2P -> 3P -> 4P -> ... -> 10P`), then alphabetically by title.
 */
internal object OutGameMapCatalog {
    private val lock = Any()

    private data class CatalogCacheKey(
        val originalDir: Path?,
        val userMapsDir: Path?,
    )

    @Volatile
    private var cachedKey: CatalogCacheKey? = null

    @Volatile
    private var cachedEntries: List<MapPickerEntry>? = null

    private var cachedOfficialMapsDir: Path? = null
    private var cachedOfficialEntries: List<MapPickerEntry>? = null

    @Volatile
    var defaultOriginalDirectory: Path? = null

    @Volatile
    var defaultUserMapsDirectory: Path? = null

    private val defaultCommands = setOf(CoreModCatalog.LEGACY_COMMAND_BASE_ID.lowercase())
    @Volatile private var commandTypes = defaultCommands
    @Volatile private var modMaps = emptyList<Pair<String, Path>>()

    fun mountContent(content: com.rustedwarfare.reforge.core.content.LoadedContentSet?) {
        val next = content?.packages.orEmpty().flatMap { pack ->
            pack.modInfo?.maps.orEmpty().map { path ->
                "modmap:${pack.id}:${pack.root.relativize(path).joinToString("/")}" to path
            }
        }
        val commands = if (content == null) defaultCommands else buildSet {
            for (id in content.units.keys + content.unitAliases.keys) {
                if (content.resolveUnit(id)?.isCommandBase == true) add(id.lowercase())
            }
        }
        if (modMaps != next || commands != commandTypes) {
            commandTypes = commands
            modMaps = next
            invalidateCache()
        }
    }

    private fun mountedEntries(original: Path?, cancelled: () -> Boolean): List<MapPickerEntry> {
        val snapshot = modMaps
        if (snapshot.isEmpty()) return emptyList()
        val roots = TmxSkirmishScenarioBuilder.tilesetFallbackRoots(original)
        return snapshot.mapNotNull { (id, path) ->
            checkScan(cancelled)
            val map = when (val result = PickerIo.load(path, roots)) {
                is ContentResult.Success -> result.value
                is ContentResult.Failure -> {
                    if (MissionMapNotice.waveError(result.error)) MissionMapNotice.rejectedEntry = path.fileName.toString()
                    return@mapNotNull null
                }
            }
            entryFromCustomTmx(path, path.fileName.toString().dropLast(4), map).copy(id = id)
        }
    }

    private val bracketPlayerRegex = Regex("""\[(?:[a-zA-Z0-9_]+;)*p(\d+)]""", RegexOption.IGNORE_CASE)
    private val parenPlayerRegex = Regex("""\((\d+)p\)""", RegexOption.IGNORE_CASE)
    private val trailingAuthorRegex = Regex("""\[by[_\s][^\]]+]""", RegexOption.IGNORE_CASE)
    private val leadingBracketTagRegex = Regex("""^\[[^\]]+]\s*""")

    private val officialSampleMapFiles get() = TilesetAtlasResolver.scenarioPackages

    private val packagedFallbackFiles: List<Pair<String, List<Pair<Float, Float>>>> = listOf(
        "river_crossing.tmx" to listOf(0.19f to 0.24f, 0.81f to 0.76f, 0.81f to 0.24f, 0.19f to 0.76f),
        "volcanic_archipelago.tmx" to listOf(0.18f to 0.26f, 0.82f to 0.74f, 0.82f to 0.26f, 0.18f to 0.74f),
        "ring_atoll.tmx" to listOf(
            0.16f to 0.18f, 0.12f to 0.40f, 0.12f to 0.62f, 0.18f to 0.84f, 0.38f to 0.86f,
            0.84f to 0.18f, 0.88f to 0.40f, 0.88f to 0.62f, 0.82f to 0.84f, 0.62f to 0.14f,
        ),
    )

    fun configureDirectories(originalDirectory: Path?, userMapsDirectory: Path?) {
        val normOrig = originalDirectory?.toAbsolutePath()?.normalize()
        val normUser = userMapsDirectory?.toAbsolutePath()?.normalize()
        if (defaultOriginalDirectory != normOrig || defaultUserMapsDirectory != normUser) {
            defaultOriginalDirectory = normOrig
            defaultUserMapsDirectory = normUser
            invalidateCache()
        }
    }

    @Volatile var revision = 0L
        private set

    fun invalidateCache() {
        synchronized(lock) {
            revision++
            cachedKey = null
            cachedEntries = null
            cachedOfficialMapsDir = null
            cachedOfficialEntries = null
            fingerprints = emptyMap()
        }
    }

    private val massSandboxEntriesCache: List<MapPickerEntry> by lazy {
        com.rustedwarfare.reforge.core.sim.ScenarioCatalog.massBenchmarkEntries().map { entry ->
            val mapDef = entry.buildMap()
            MapPickerEntry(
                id = "sandbox:${entry.id}",
                slug = entry.id,
                titleKeyOrRaw = entry.displayName,
                isTranslationKey = false,
                tmxPath = null,
                catalogSceneId = entry.id,
                mapDefinition = mapDef,
                spawnPointsNormalized = listOf(0.14f to 0.50f, 0.86f to 0.50f),
                explicitMaxPlayers = entry.playerCount.coerceIn(2, 10),
            )
        }
    }

    fun entries(
        filter: MapPickerFilter = MapPickerFilter.SKIRMISH,
        originalDirectory: Path? = defaultOriginalDirectory,
        userMapsDirectory: Path? = defaultUserMapsDirectory,
        cancelled: () -> Boolean = { false },
    ): List<MapPickerEntry> {
        val base = ensureEntries(originalDirectory, userMapsDirectory, cancelled)
        val all = if (modMaps.isEmpty()) base else ordered(base + mountedEntries(originalDirectory, cancelled))
        return when (filter) {
            MapPickerFilter.SKIRMISH -> all
            MapPickerFilter.FREE_SANDBOX, MapPickerFilter.ALL -> {
                val existingPkgIds = all.mapNotNullTo(HashSet()) { it.packageId }
                val needOfficial = officialSamplePackageIds.any { it !in existingPkgIds }
                val extraOfficial = if (needOfficial) {
                    loadOfficialSampleMapEntriesLocked(cancelled)
                        .filter { it.packageId == null || it.packageId !in existingPkgIds }
                } else emptyList()
                massSandboxEntriesCache + ordered(all + extraOfficial)
            }
        }
    }

    internal val officialSamplePackageIds = officialSampleMapFiles.mapTo(HashSet()) { "reforge:" + it.removeSuffix(".map") }

    internal fun loadOfficialSampleMapEntriesLocked(cancelled: () -> Boolean = { false }): List<MapPickerEntry> {
        synchronized(lock) {
            val mapsDir = TilesetAtlasResolver.packagedMapsDir()
            val cached = cachedOfficialEntries
            if (cached != null && cachedOfficialMapsDir == mapsDir && cached.all { it.tmxPath?.let(Files::isRegularFile) == true }) {
                return cached
            }
            val out = ArrayList<MapPickerEntry>(officialSampleMapFiles.size)
            for (fileName in officialSampleMapFiles) {
                checkScan(cancelled)
                val targetMap = mapsDir.resolve(fileName)
                if (!Files.isRegularFile(targetMap)) continue
                val pkg = when (val res = com.rustedwarfare.reforge.core.content.ContentLoader.loadMapPackage(targetMap)) {
                    is ContentResult.Success -> res.value
                    is ContentResult.Failure -> continue
                }
                val stem = fileName.removeSuffix(".map")
                out += entryFromMapPackage(targetMap, pkg).copy(id = "official:$stem", slug = stem)
            }
            cachedOfficialMapsDir = mapsDir
            cachedOfficialEntries = out
            return out
        }
    }

    fun ordered(entries: List<MapPickerEntry>): List<MapPickerEntry> = entries.sortedWith(
        compareBy<MapPickerEntry> { it.sampleBadge != null }
            .thenBy { it.campaign }
            .thenBy { it.maxPlayers }
            .thenBy { it.localizedTitle(UiLanguage.EN).lowercase(Locale.ROOT) }
            .thenBy { it.id },
    )

    fun defaultEntry(
        originalDirectory: Path? = defaultOriginalDirectory,
        userMapsDirectory: Path? = defaultUserMapsDirectory,
    ): MapPickerEntry {
        val list = entries(MapPickerFilter.SKIRMISH, originalDirectory, userMapsDirectory)
        return list.firstOrNull(MapCategory.STANDARD::accepts) ?: list.first()
    }

    fun findByIdOrPath(
        idOrPath: String?,
        originalDirectory: Path? = defaultOriginalDirectory,
        userMapsDirectory: Path? = defaultUserMapsDirectory,
    ): MapPickerEntry? {
        if (idOrPath.isNullOrBlank()) return null
        val norm = idOrPath.trim()
        val list = entries(MapPickerFilter.SKIRMISH, originalDirectory, userMapsDirectory)
        list.firstOrNull { it.id.equals(norm, ignoreCase = true) || it.slug.equals(norm, ignoreCase = true) }
            ?.let { return it }
        val asPath = runCatching { Paths.get(norm).toAbsolutePath().normalize() }.getOrNull()
        if (asPath != null) {
            list.firstOrNull { it.tmxPath?.toAbsolutePath()?.normalize() == asPath }?.let { return it }
        }
        return null
    }

    private fun stripMapExtension(fileName: String): String = when {
        fileName.endsWith(".map", ignoreCase = true) || fileName.endsWith(".tmx", ignoreCase = true) -> fileName.dropLast(4)
        else -> fileName
    }

    fun entryFromMapPackage(
        path: Path,
        pkg: com.rustedwarfare.reforge.core.content.LoadedMapPackage,
    ): MapPickerEntry {
        val normPath = path.toAbsolutePath().normalize()
        val stem = stripMapExtension(normPath.fileName.toString())
        val parsedMeta = parseMapStemMetadata(stem)
        val map = pkg.defaultSubWorld.map
        val derivedSpawns = extractNormalizedSpawns(map, parsedMeta.playerCountHint)
        val previewBytes = pkg.previewImage?.bytes()
        val title = pkg.title.ifBlank { parsedMeta.cleanTitle }
        return MapPickerEntry(
            id = "map:${parsedMeta.slug}:$normPath",
            slug = parsedMeta.slug,
            titleKeyOrRaw = title,
            isTranslationKey = false,
            tmxPath = normPath,
            mapDefinition = map,
            spawnPointsNormalized = derivedSpawns,
            thumbnailPath = null,
            explicitMaxPlayers = (parsedMeta.playerCountHint ?: derivedSpawns.size).coerceIn(2, 10),
            packageId = pkg.id,
            embeddedPreviewLoader = if (previewBytes != null) ({ previewBytes.copyOf() }) else null,
        )
    }

    fun entryFromCustomTmx(
        path: Path,
        displayName: String,
        map: MapDefinition,
        thumbnailPath: Path? = resolveSiblingMapThumbnail(path),
    ): MapPickerEntry {
        val normPath = path.toAbsolutePath().normalize()
        val fileName = normPath.fileName.toString()
        val stem = if (fileName.endsWith(".map", ignoreCase = true)) fileName.dropLast(4)
        else fileName.removeSuffix(".tmx")
        val parsedMeta = parseMapStemMetadata(stem)
        val cleanTitle = if (displayName == stem) parsedMeta.cleanTitle else displayName
        val derivedSpawns = extractNormalizedSpawns(map, parsedMeta.playerCountHint)
        return MapPickerEntry(
            id = "custom:${parsedMeta.slug}:$normPath",
            slug = parsedMeta.slug,
            titleKeyOrRaw = cleanTitle,
            isTranslationKey = false,
            tmxPath = normPath,
            mapDefinition = map,
            spawnPointsNormalized = derivedSpawns,
            thumbnailPath = thumbnailPath,
            explicitMaxPlayers = parsedMeta.playerCountHint,
        )
    }

    data class ParsedMapStem(
        val cleanTitle: String,
        val slug: String,
        val playerCountHint: Int?,
    )

    /**
     * Parses Rusted Warfare skirmish `.tmx` stem conventions such as:
     * - `[p2]Beach landing (2p) [by hxyy]` -> `cleanTitle = "Beach landing"`, `playerCountHint = 2`
     * - `[z;p10]Valley Arena (10p) [by_uber]` -> `cleanTitle = "Valley Arena"`, `playerCountHint = 10`
     */
    fun parseMapStemMetadata(rawStem: String): ParsedMapStem {
        val trimmed = rawStem.trim()
        val pBracket = bracketPlayerRegex.find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val pParen = parenPlayerRegex.find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val playerHint = (pBracket ?: pParen)?.coerceIn(2, 10)

        var cleaned = trimmed
            .replace(leadingBracketTagRegex, "")
            .replace(trailingAuthorRegex, "")
            .replace('_', ' ')
            .trim()
        cleaned = cleaned.replace(parenPlayerRegex, "").trim()
        cleaned = cleaned.replace(Regex("""\s{2,}"""), " ").trim(' ', '-', '_')
        if (cleaned.isEmpty()) cleaned = trimmed

        val slug = cleaned.lowercase(Locale.ROOT)
            .replace(Regex("""[^a-z0-9]+"""), "_")
            .trim('_')
            .ifEmpty { "skirmish_map" }

        return ParsedMapStem(
            cleanTitle = cleaned,
            slug = slug,
            playerCountHint = playerHint,
        )
    }

    fun resolveSiblingMapThumbnail(tmxPath: Path): Path? {
        PickerIo.current.lookups++
        val abs = tmxPath.toAbsolutePath().normalize()
        val fileName = abs.fileName?.toString() ?: return null
        if (fileName.endsWith(".map", ignoreCase = true) || Files.isDirectory(abs)) return null
        val stem = fileName.removeSuffix(".tmx")
        val sibling = abs.resolveSibling("${stem}_map.png")
        return sibling.takeIf { Files.isRegularFile(it) }
    }

    fun extractNormalizedSpawns(map: MapDefinition, expectedPlayerCount: Int? = null): List<Pair<Float, Float>> {
        val worldW = (map.widthTiles * map.tileWidth).coerceAtLeast(1).toFloat()
        val worldH = (map.heightTiles * map.tileHeight).coerceAtLeast(1).toFloat()
        val byTeam = LinkedHashMap<Int, MutableList<Pair<Float, Float>>>()
        for (u in map.startingUnits) {
            val teamIdx = u.team?.trim()?.toIntOrNull() ?: continue
            if (teamIdx < 0) continue
            val nx = (u.worldX.toFloat() / worldW).coerceIn(0.06f, 0.94f)
            val ny = (u.worldY.toFloat() / worldH).coerceIn(0.06f, 0.94f)
            // Prefer headquarters when a team has more than one declared unit.
            val list = byTeam.getOrPut(teamIdx) { ArrayList() }
            if (u.unitType.trim().lowercase() in commandTypes) {
                list.add(0, nx to ny)
            } else {
                list.add(nx to ny)
            }
        }
        if (byTeam.size >= 2) {
            val extracted = byTeam.entries.sortedBy { it.key }.map { it.value.first() }.take(10).toMutableList()
            val target = (expectedPlayerCount ?: extracted.size).coerceIn(extracted.size, 10)
            while (extracted.size < target) {
                val idx = extracted.size
                val angle = -PI * 0.5 + (2.0 * PI * idx.toDouble() / target.toDouble())
                extracted += (0.50f + 0.36f * cos(angle).toFloat()).coerceIn(0.10f, 0.90f) to
                    (0.50f + 0.36f * sin(angle).toFloat()).coerceIn(0.10f, 0.90f)
            }
            return extracted
        }
        val count = (expectedPlayerCount ?: 4).coerceIn(2, 10)
        return if (count == 2) {
            listOf(0.20f to 0.24f, 0.80f to 0.76f)
        } else if (count == 4) {
            listOf(0.20f to 0.24f, 0.80f to 0.76f, 0.80f to 0.24f, 0.20f to 0.76f)
        } else {
            List(count) { idx ->
                val angle = -PI * 0.5 + (2.0 * PI * idx.toDouble() / count.toDouble())
                (0.50f + 0.36f * cos(angle).toFloat()).coerceIn(0.10f, 0.90f) to
                    (0.50f + 0.36f * sin(angle).toFloat()).coerceIn(0.10f, 0.90f)
            }
        }
    }

    private fun resolveOriginalSkirmishDir(originalDirectory: Path?): Path? {
        if (originalDirectory == null) return null
        PickerIo.current.lookups++
        val norm = originalDirectory.toAbsolutePath().normalize()
        val candidates = listOf(
            norm.resolve("assets/maps/skirmish"),
            norm.resolve("maps/skirmish"),
        )
        return candidates.firstOrNull { Files.isDirectory(it) }
    }

    private fun scanTmxDirectory(
        dir: Path,
        fallbackRoots: List<Path>,
        idPrefix: String,
        cancelled: () -> Boolean,
    ): List<MapPickerEntry> {
        PickerIo.current.lookups++
        if (!Files.isDirectory(dir)) return emptyList()
        val mapCandidates = Files.list(dir).use { stream ->
            stream.filter { candidate ->
                val name = candidate.fileName.toString()
                (Files.isRegularFile(candidate) && (name.endsWith(".tmx", ignoreCase = true) || name.endsWith(".map", ignoreCase = true))) ||
                    (Files.isDirectory(candidate) && name.endsWith(".map", ignoreCase = true) && Files.isRegularFile(candidate.resolve("map.json")))
            }
                .sorted(Comparator.comparing { it.fileName.toString().lowercase(Locale.ROOT) })
                .collect(Collectors.toList())
        }
        val out = ArrayList<MapPickerEntry>(mapCandidates.size)
        val usedIds = HashSet<String>()
        for (candidate in mapCandidates) {
            checkScan(cancelled)
            val normPath = candidate.toAbsolutePath().normalize()
            val fileName = normPath.fileName.toString()
            val isMapPkg = fileName.endsWith(".map", ignoreCase = true)
            val stem = if (isMapPkg) fileName.dropLast(4) else fileName.removeSuffix(".tmx")
            val meta = parseMapStemMetadata(stem)
            var candidateId = "$idPrefix:${meta.slug}"
            var suffix = 2
            while (!usedIds.add(candidateId)) {
                candidateId = "$idPrefix:${meta.slug}_${suffix++}"
            }
            if (isMapPkg) {
                val pkg = when (val res = PickerIo.loadMapPackage(normPath)) {
                    is ContentResult.Success -> res.value
                    is ContentResult.Failure -> continue
                }
                val entry = entryFromMapPackage(normPath, pkg)
                out += entry.copy(id = candidateId)
                continue
            }
            // Fast lazy catalog path for official original skirmish maps with explicit player-count hint in stem:
            // avoids parsing 48 full TMX tilemaps synchronously on the UI thread at startup (saves ~6-10s on Android).
            if (idPrefix == "orig" && meta.playerCountHint != null) {
                out += MapPickerEntry.lazyTmx(
                    id = candidateId,
                    slug = meta.slug,
                    titleKeyOrRaw = meta.cleanTitle,
                    tmxPath = normPath,
                    thumbnailPath = resolveSiblingMapThumbnail(normPath),
                    explicitMaxPlayers = meta.playerCountHint.coerceIn(2, 10),
                    fallbackRoots = fallbackRoots,
                )
                continue
            }
            val loaded = when (val res = PickerIo.load(normPath, fallbackRoots)) {
                is ContentResult.Success -> res.value
                is ContentResult.Failure -> {
                    if (MissionMapNotice.waveError(res.error)) MissionMapNotice.rejectedEntry = normPath.fileName.toString()
                    continue
                }
            }
            val spawns = extractNormalizedSpawns(loaded, meta.playerCountHint)
            val maxP = (meta.playerCountHint ?: spawns.size).coerceIn(2, 10)
            out += MapPickerEntry(
                id = candidateId,
                slug = meta.slug,
                titleKeyOrRaw = meta.cleanTitle,
                isTranslationKey = false,
                tmxPath = normPath,
                mapDefinition = loaded,
                spawnPointsNormalized = spawns,
                thumbnailPath = resolveSiblingMapThumbnail(normPath),
                explicitMaxPlayers = maxP,
            )
        }
        return out
    }

    // A cached entry owns its lazy map and normalized spawn metadata. Rebind the catalog
    // on replacement, including when a sibling PNG appears between page visits.
    private data class Fingerprint(val bytes: Long, val modified: java.nio.file.attribute.FileTime, val key: Any?, val compositeHash: String? = null)
    private var fingerprints = emptyMap<Path, Fingerprint?>()

    private fun stamp(path: Path): Fingerprint? = try {
        PickerIo.current.lookups++
        if (Files.isDirectory(path)) {
            val manifest = path.resolve("map.json")
            val info = Files.readAttributes(manifest, java.nio.file.attribute.BasicFileAttributes::class.java)
            if (!info.isRegularFile) return null
            val md = java.security.MessageDigest.getInstance("SHA-256")
            fun recordFile(rel: String, f: Path) {
                if (Files.isRegularFile(f)) {
                    val a = Files.readAttributes(f, java.nio.file.attribute.BasicFileAttributes::class.java)
                    md.update("$rel|${a.size()}|${a.lastModifiedTime().toMillis()}\n".toByteArray(Charsets.UTF_8))
                }
            }
            recordFile("map.json", manifest)
            recordFile("preview.png", path.resolve("preview.png"))
            val worldsDir = path.resolve("worlds")
            if (Files.isDirectory(worldsDir)) {
                Files.walk(worldsDir, 3).use { s ->
                    s.filter { Files.isRegularFile(it) }
                        .sorted(Comparator.comparing { worldsDir.relativize(it).toString() })
                        .forEach { f -> recordFile("worlds/${worldsDir.relativize(f)}", f) }
                }
            }
            val hex = md.digest().joinToString("") { "%02x".format(it) }
            Fingerprint(info.size(), info.lastModifiedTime(), info.fileKey(), hex)
        } else {
            val info = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
            if (info.isRegularFile) Fingerprint(info.size(), info.lastModifiedTime(), info.fileKey()) else null
        }
    } catch (_: java.io.IOException) {
        null
    }

    private fun areCachedEntriesLive(entries: List<MapPickerEntry>): Boolean = entries.all { entry ->
        val path = entry.tmxPath ?: return@all true
        val stamp = stamp(path)
        stamp != null && stamp == fingerprints[path] && entry.thumbnailPath == resolveSiblingMapThumbnail(path)
    }

    private fun checkScan(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
    }

    private fun ensureEntries(originalDirectory: Path?, userMapsDirectory: Path?, cancelled: () -> Boolean): List<MapPickerEntry> {
        PickerIo.current.lookups++
        val key = CatalogCacheKey(
            originalDir = originalDirectory?.toAbsolutePath()?.normalize(),
            userMapsDir = userMapsDirectory?.toAbsolutePath()?.normalize(),
        )
        synchronized(lock) {
            checkScan(cancelled)
            if (cachedKey == key) {
                cachedEntries?.takeIf(::areCachedEntriesLive)?.let { return it }
            }
            val fallbackRoots = TmxSkirmishScenarioBuilder.tilesetFallbackRoots(key.originalDir)
            MissionMapNotice.rejectedEntry = null
            val discovered = ArrayList<MapPickerEntry>()

            resolveOriginalSkirmishDir(key.originalDir)?.let { skDir ->
                discovered += scanTmxDirectory(skDir, fallbackRoots, "orig", cancelled)
            }
            key.userMapsDir?.let { uDir ->
                discovered += scanTmxDirectory(uDir, fallbackRoots, "user", cancelled)
            }

            checkScan(cancelled)
            if (discovered.none(MapCategory.STANDARD::accepts)) {
                val tilesetDir = TilesetAtlasResolver.placeholderTilesetDir()
                val mapsDir = TilesetAtlasResolver.packagedMapsDir()
                for ((fileName, fallbackSpawns) in packagedFallbackFiles) {
                    checkScan(cancelled)
                    val targetTmx = mapsDir.resolve(fileName)
                    if (!Files.isRegularFile(targetTmx)) continue
                    val loaded = when (val res = PickerIo.load(targetTmx, listOf(tilesetDir))) {
                        is ContentResult.Success -> res.value
                        is ContentResult.Failure -> error("Failed to load packaged skirmish map $fileName: ${res.error.describe()}")
                    }
                    val id = fileName.removeSuffix(".tmx")
                    val spawns = extractNormalizedSpawns(loaded, fallbackSpawns.size).ifEmpty { fallbackSpawns }
                    discovered += MapPickerEntry(
                        id = id,
                        slug = id,
                        titleKeyOrRaw = "map.$id",
                        isTranslationKey = true,
                        tmxPath = targetTmx.toAbsolutePath().normalize(),
                        mapDefinition = loaded,
                        spawnPointsNormalized = if (spawns.size >= fallbackSpawns.size) spawns else fallbackSpawns,
                        explicitMaxPlayers = max(spawns.size, fallbackSpawns.size),
                    )
                }
            }
            val existingPkgIds = discovered.mapNotNullTo(HashSet()) { it.packageId }
            for (entry in loadOfficialSampleMapEntriesLocked(cancelled)) {
                if (entry.packageId == null || entry.packageId !in existingPkgIds) {
                    discovered += entry
                }
            }

            val sorted = ordered(discovered)
            val current = sorted.mapNotNull { it.tmxPath }.associateWith(::stamp)
            checkScan(cancelled)
            fingerprints = current
            cachedKey = key
            cachedEntries = sorted
            return sorted
        }
    }
}

/**
 * Shared out-game slowly panning constructivist blueprint backdrop (`八期界面演示稿.html` `mapSVG` & UI Supplement §2.2):
 * - Renders 1:1 unstretched `20px` crisp blueprint grid + meandering river + `2x2` quad ore markers via `TextureFilter.Linear`;
 * - Applies `theme.outGame.mapScrim` on `MAIN_MENU` / `LOADING` and `theme.outGame.mapScrimDeep` on secondary pages;
 * - Slowly pans over a 200-second alternate cycle with **zero simulation running**.
 */
internal class DynamicMapBackdrop(
    private val skin: Skin,
    private val themeProvider: UiThemeProvider,
    @Suppress("UNUSED_PARAMETER") private val activeMapProvider: () -> Pair<String, MapDefinition>? = { null },
    private val deepScrimProvider: () -> Boolean,
) : Actor(), AutoCloseable {

    private data class TextureCacheKey(
        val themeId: String,
        val cols: Int,
        val rows: Int,
        val waterBits: Int,
        val lowBits: Int,
        val midBits: Int,
        val highBits: Int,
        val oreBits: Int,
        val gridBits: Int,
    )

    private var cachedKey: TextureCacheKey? = null
    private var backdropTexture: Texture? = null
    private var backdropRegion: TextureRegion? = null
    private var elapsedSeconds = 0.0

    val panProgress: Float
        get() {
            val cycle = (elapsedSeconds / PAN_HALF_PERIOD_SECONDS) % 2f
            return min(cycle, 2.0 - cycle).toFloat()
        }

    // Keep elapsed progress linear for callers. Ease at both turns without quantizing the grid.
    private val phase: Float get() = ((1.0 - cos(PI * elapsedSeconds / PAN_HALF_PERIOD_SECONDS)) * 0.5).toFloat()
    internal val panX: Float get() = -160f * phase
    internal val panY: Float get() = -110f * phase

    init {
        touchable = Touchable.disabled
    }

    override fun act(delta: Float) {
        if (!isVisible) return
        super.act(delta)
        if (delta > 0f && delta.isFinite()) {
            elapsedSeconds = (elapsedSeconds + delta) % (PAN_HALF_PERIOD_SECONDS * 2f)
        }
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        val stageW = stage?.viewport?.worldWidth ?: width
        val stageH = stage?.viewport?.worldHeight ?: height
        if (stageW <= 0f || stageH <= 0f) return

        val theme = themeProvider.currentTheme()
        val og = theme.outGame
        val cellPx = 20
        val panSpanX = 160f
        val panSpanY = 110f
        val neededCols = ceil((stageW + panSpanX + 40f) / cellPx.toFloat()).toInt().coerceIn(80, 160)
        val neededRows = ceil((stageH + panSpanY + 40f) / cellPx.toFloat()).toInt().coerceIn(45, 96)

        val key = TextureCacheKey(
            themeId = theme.id,
            cols = neededCols,
            rows = neededRows,
            waterBits = Color.rgba8888(og.backdropWater),
            lowBits = Color.rgba8888(og.backdropLow),
            midBits = Color.rgba8888(og.backdropMid),
            highBits = Color.rgba8888(og.backdropHigh),
            oreBits = Color.rgba8888(og.backdropOre),
            gridBits = Color.rgba8888(og.backdropGrid),
        )
        if (cachedKey != key || backdropTexture == null) {
            backdropTexture?.dispose()
            val pm = OutGameMapPreviewRenderer.renderBackdropBlueprintPixmap(
                theme = theme,
                cols = neededCols,
                rows = neededRows,
                cellPx = cellPx,
            )
            val tex = try {
                Texture(pm).also { it.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear) }
            } finally {
                pm.dispose()
            }
            backdropTexture = tex
            backdropRegion = TextureRegion(tex)
            cachedKey = key
        }

        val savedColor = batch.packedColor
        val white = skin.getRegion("white")
        OutGameDraw.fillRect(batch, white, 0f, 0f, stageW, stageH, og.backdropWater, parentAlpha)

        backdropRegion?.let { region ->
            val texW = region.regionWidth.toFloat()
            val texH = region.regionHeight.toFloat()
            batch.setColor(1f, 1f, 1f, parentAlpha)
            batch.draw(region, panX, panY, texW, texH)
        }

        val scrim = if (deepScrimProvider()) og.mapScrimDeep else og.mapScrim
        OutGameDraw.fillRect(batch, white, 0f, 0f, stageW, stageH, scrim, parentAlpha)
        batch.packedColor = savedColor
    }

    override fun close() {
        backdropTexture?.dispose()
        backdropTexture = null
        backdropRegion = null
        cachedKey = null
    }

    companion object {
        const val PAN_HALF_PERIOD_SECONDS: Float = 200f
    }
}
