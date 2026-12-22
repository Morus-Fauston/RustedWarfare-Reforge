package com.rustedwarfare.reforge.client.replay

import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.save.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.core.sim.replay.*
import java.nio.file.Path

private fun portableId(catalog: String?, path: Path?): String = when {
    catalog != null -> "scene:$catalog"
    path != null -> "tmx:${path.fileName}"
    else -> "pack"
}

internal fun SandboxLoad.recordingPlan(loaded: LoadedSandbox): RecordingPlan? {
    val pack = loaded.contentPack ?: return null
    if (configuration.testScenario != null || configuration.replay != null) return null
    val id = portableId(configuration.catalogScenarioId, configuration.skirmishMapPath)
    return RecordingPlan(ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, pack.content.fingerprint, id), playableConfig())
}

internal fun SandboxConfiguration.forReplay(
    tape: ReplayTape,
    pack: ContentPackChoice,
    maps: List<MapPickerEntry>,
    selection: VisualAssetSelection,
): SandboxConfiguration {
    val id = tape.identity
    require(id.engineVersion == ReforgeVersion.DISPLAY_VERSION) { "Replay version mismatch" }
    require(id.contentHash == pack.content.fingerprint) { "Replay content mismatch" }
    val catalog = id.mapId.takeIf { it.startsWith("scene:") }?.removePrefix("scene:")
    if (catalog != null) requireNotNull(ScenarioCatalog.byId(catalog))
    fun candidate(entry: MapPickerEntry) = portableId(entry.catalogSceneId, entry.tmxPath) == id.mapId &&
        runCatching { tape.matches(entry.mapDefinition) }.getOrDefault(false)
    val local = maps.firstOrNull(::candidate)
        ?: OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, null, null).firstOrNull(::candidate)
    val embedded = if (local == null && id.mapId.startsWith("tmx:")) tape.embeddedMap() else null
    // A mounted map pack may hide built-in scenarios from the current picker.
    val builtin = if (local == null && catalog == ScenarioCatalog.crossSea.id) {
        val scene = ScenarioCatalog.crossSea.buildScenario(pack.content.units)
        require(tape.matches(scene.map))
        MapPickerEntry(id.mapId, catalog, ScenarioCatalog.crossSea.displayName, false, null,
            catalogSceneId = catalog, mapDefinition = scene.map, spawnPointsNormalized = emptyList(), explicitMaxPlayers = 6)
    } else null
    val entry = local ?: builtin ?: embedded?.let {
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
        catalogScenarioId = catalog, skirmishLaunchConfig = config, resumedMap = entry, replay = tape, embeddedTerrain = embedded)
}
