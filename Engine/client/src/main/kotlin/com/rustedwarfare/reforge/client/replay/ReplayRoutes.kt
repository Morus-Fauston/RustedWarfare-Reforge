package com.rustedwarfare.reforge.client.replay

import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.save.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.core.sim.replay.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

private fun isMapPackagePath(path: Path): Boolean {
    val name = path.fileName?.toString().orEmpty()
    return name.endsWith(".map", ignoreCase = true) ||
        name.equals("map.json", ignoreCase = true) ||
        Files.isDirectory(path)
}

private fun portableId(catalog: String?, path: Path?): String = when {
    catalog != null -> "scene:$catalog"
    path != null -> if (isMapPackagePath(path)) "map:${path.fileName}" else "tmx:${path.fileName}"
    else -> "pack"
}

private data class CachedMapFileKey(
    val normalizedPath: Path,
    val sizeBytes: Long,
    val modifiedMillis: Long,
)

private object ReplayMapDigestCache {
    private const val MAX_ENTRIES = 256
    private val lock = Any()
    private val packageTerrainHashes = object : LinkedHashMap<CachedMapFileKey, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CachedMapFileKey, String>?): Boolean =
            size > MAX_ENTRIES
    }
    private val tmxTerrainHashes = object : LinkedHashMap<CachedMapFileKey, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CachedMapFileKey, String>?): Boolean =
            size > MAX_ENTRIES
    }
    private var cachedBuiltInCrossSeaHash: String? = null

    private fun stampForRegularFile(path: Path): CachedMapFileKey? = runCatching {
        val norm = path.toAbsolutePath().normalize()
        if (!Files.isRegularFile(norm, NOFOLLOW_LINKS)) return null
        val attrs = Files.readAttributes(norm, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        CachedMapFileKey(norm, attrs.size(), attrs.lastModifiedTime().toMillis())
    }.getOrNull()

    fun matchesMapPackage(path: Path, header: ReplayHeader): Boolean {
        val norm = runCatching { path.toAbsolutePath().normalize() }.getOrNull() ?: return false
        if (Files.isDirectory(norm, NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(norm.resolve("map.json"), NOFOLLOW_LINKS)) return false
            val pkg = runCatching { (ContentLoader.loadMapPackage(norm) as? ContentResult.Success)?.value }.getOrNull()
                ?: return false
            return ReplayHeader.terrainHashOf(pkg) == header.terrainHash
        }
        val key = stampForRegularFile(norm) ?: return false
        val cached = synchronized(lock) { packageTerrainHashes[key] }
        if (cached != null) return cached == header.terrainHash
        val pkg = runCatching { (ContentLoader.loadMapPackage(norm) as? ContentResult.Success)?.value }.getOrNull()
            ?: return false
        val hash = ReplayHeader.terrainHashOf(pkg)
        synchronized(lock) { packageTerrainHashes[key] = hash }
        return hash == header.terrainHash
    }

    fun matchesEntry(entry: MapPickerEntry, header: ReplayHeader): Boolean {
        if (portableId(entry.catalogSceneId, entry.tmxPath) != header.identity.mapId) return false
        val path = entry.tmxPath
        if (entry.catalogSceneId != null && path == null) {
            return runCatching { header.matches(entry.mapDefinition) }.getOrDefault(false)
        }
        if (path == null) return false
        if (isMapPackagePath(path)) {
            return matchesMapPackage(path, header)
        }
        // Always verify on-disk existence and (path, size, mtime) stamp so a stale in-memory
        // lobby MapDefinition cannot mask a deleted or modified same-name .tmx on disk.
        val key = stampForRegularFile(path) ?: return false
        val cached = synchronized(lock) { tmxTerrainHashes[key] }
        if (cached != null) return cached == header.terrainHash
        val fallbackRoots = TmxSkirmishScenarioBuilder.tilesetFallbackRoots(OutGameMapCatalog.defaultOriginalDirectory)
        val loadedFromDisk = runCatching {
            (ContentLoader.loadMap(key.normalizedPath, fallbackRoots) as? ContentResult.Success)?.value
        }.getOrNull() ?: return false
        val digest = runCatching {
            if (loadedFromDisk.scriptSources.isEmpty()) ReplayHeader.terrainHashOf(loadedFromDisk)
            else {
                val source = ContentLoader.loadMapPackage(key.normalizedPath, fallbackRoots) as? ContentResult.Success ?: return false
                ReplayHeader.terrainHashOf(source.value)
            }
        }.getOrNull() ?: return false
        synchronized(lock) { tmxTerrainHashes[key] = digest }
        return digest == header.terrainHash
    }

    fun builtInCrossSeaMatches(header: ReplayHeader, packUnits: Map<String, UnitDefinition>?): Boolean {
        if (packUnits != null) {
            val defs = ScenarioCatalog.deriveBenchmarkDefinitions(packUnits)
            val scene = ScenarioCatalog.crossSea.buildScenario(defs)
            return header.matches(scene.map)
        }
        val hash = synchronized(lock) { cachedBuiltInCrossSeaHash } ?: run {
            val core = (ContentLoader.loadBuiltInCorePack() as? ContentResult.Success<LoadedContentPack>)?.value
                ?: return false
            val computed = ReplayHeader.terrainHashOf(
                ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(core.units)).map,
            )
            synchronized(lock) { cachedBuiltInCrossSeaHash = computed }
            computed
        }
        return hash == header.terrainHash
    }
}

internal fun SandboxLoad.recordingPlan(loaded: LoadedSandbox): RecordingPlan? {
    val pack = loaded.contentPack ?: return null
    if (configuration.testScenario != null || configuration.replay != null) return null
    val id = portableId(configuration.catalogScenarioId, configuration.skirmishMapPath)
    return RecordingPlan(ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, pack.content.fingerprint, id), playableConfig())
}

internal fun isReplayMapAvailableLocally(
    header: ReplayHeader,
    maps: List<MapPickerEntry>,
    packUnits: Map<String, UnitDefinition>? = null,
    includeDefaultCatalog: Boolean = true,
): Boolean {
    val mapId = header.identity.mapId
    if (mapId == "pack") return true
    if (mapId.startsWith("scene:")) {
        val sceneId = mapId.removePrefix("scene:")
        if (maps.any { ReplayMapDigestCache.matchesEntry(it, header) }) return true
        if (includeDefaultCatalog && OutGameMapCatalog.entries(MapPickerFilter.ALL, null, null)
                .any { ReplayMapDigestCache.matchesEntry(it, header) }
        ) {
            return true
        }
        val catalogEntry = ScenarioCatalog.byId(sceneId) ?: return false
        if (catalogEntry === ScenarioCatalog.crossSea) {
            return ReplayMapDigestCache.builtInCrossSeaMatches(header, packUnits)
        }
        return runCatching { header.matches(catalogEntry.buildMap()) }.getOrDefault(false)
    }
    if (maps.any { ReplayMapDigestCache.matchesEntry(it, header) }) return true
    if (!includeDefaultCatalog) return false
    return OutGameMapCatalog.entries(MapPickerFilter.ALL, null, null)
        .any { ReplayMapDigestCache.matchesEntry(it, header) }
}

internal fun SandboxConfiguration.forReplay(
    tape: ReplayTape,
    pack: ContentPackChoice,
    maps: List<MapPickerEntry>,
    selection: VisualAssetSelection,
    sourcePath: Path? = null,
): SandboxConfiguration {
    val id = tape.identity
    require(id.engineVersion == ReforgeVersion.DISPLAY_VERSION) { "Replay version mismatch" }
    require(id.contentHash == pack.content.fingerprint) { "Replay content mismatch" }
    val catalog = id.mapId.takeIf { it.startsWith("scene:") }?.removePrefix("scene:")
    if (catalog != null) requireNotNull(ScenarioCatalog.byId(catalog))
    val header = tape.header
    fun candidate(entry: MapPickerEntry): Boolean = ReplayMapDigestCache.matchesEntry(entry, header)
    val local = maps.firstOrNull(::candidate)
        ?: OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, null, null).firstOrNull(::candidate)
        ?: OutGameMapCatalog.entries(MapPickerFilter.ALL, null, null).firstOrNull(::candidate)
    val embeddedPkg = if (local == null && (id.mapId.startsWith("map:") || id.mapId.startsWith("tmx:"))) tape.embeddedMapPackage() else null
    val embedded = if (local == null && embeddedPkg == null && (id.mapId.startsWith("tmx:") || id.mapId.startsWith("map:"))) {
        tape.embeddedMap()
    } else null
    // A mounted map pack may hide built-in scenarios from the current picker.
    val builtin = if (local == null && catalog == ScenarioCatalog.crossSea.id) {
        val scene = ScenarioCatalog.crossSea.buildScenario(pack.content.units)
        require(tape.matches(scene.map))
        MapPickerEntry(id.mapId, catalog, ScenarioCatalog.crossSea.displayName, false, null,
            catalogSceneId = catalog, mapDefinition = scene.map, spawnPointsNormalized = emptyList(), explicitMaxPlayers = 6)
    } else null
    val entry = local ?: builtin ?: embeddedPkg?.let {
        MapPickerEntry(id.mapId, "embedded", it.title.ifBlank { "Replay" }, false, java.nio.file.Paths.get("embedded.map"),
            mapDefinition = it.defaultSubWorld.map, spawnPointsNormalized = emptyList())
    } ?: embedded?.let {
        MapPickerEntry(id.mapId, "embedded", "Replay", false, java.nio.file.Paths.get("embedded.tmx"),
            mapDefinition = it, spawnPointsNormalized = emptyList())
    }
    require(catalog != null || id.mapId == "pack" || entry?.tmxPath != null) { "Replay requires the matching local map" }
    val config = tape.readLaunch { readLaunch(mapOf(id.mapId to requireNotNull(entry))) }
    require(config == null || config.randomSeed == tape.seed)
    val base = options.copy(deploymentEnabled = false, spectatorMode = true)
    return copy(root = pack.pack.root, contentPack = pack, visuals = selection, testScenario = null,
        options = config?.applyToSandboxOptions(base)?.copy(deploymentEnabled = false, spectatorMode = true) ?: base,
        skirmishMapPath = entry?.tmxPath, skirmishMapName = config?.mapDisplayName ?: entry?.localizedTitle(),
        catalogScenarioId = catalog, skirmishLaunchConfig = config, resumedMap = entry, replay = tape,
        replaySourcePath = sourcePath,
        embeddedTerrain = embedded, embeddedMapPackage = embeddedPkg)
}
