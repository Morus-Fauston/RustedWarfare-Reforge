package com.rustedwarfare.reforge.client.save

import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.assets.ContentPackChoice
import com.rustedwarfare.reforge.client.assets.TmxSkirmishScenarioBuilder
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.core.sim.OfflineSandboxHost
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import java.nio.file.Files
import java.nio.file.Path

internal fun builtInSavePack(): ContentPackChoice {
    val pack = when (val result = ContentLoader.loadBuiltInCorePack()) {
        is ContentResult.Success -> result.value
        is ContentResult.Failure -> error(result.error.describe())
    }
    return ContentPackChoice(pack, pack.units.keys.first())
}

internal fun shouldAutosave(step: Long, ended: Boolean, leaving: Boolean) =
    !ended && step > 0 && (leaving || step % 18_000L == 0L)

internal class LocalMatchState(private val host: OfflineSandboxHost, private var actionNumber: Long) {
    var periodicSave: (() -> Unit)? = null

    fun nextActionId() = "click-${++actionNumber}"

    fun saveDue(step: Long) = periodicSave != null && shouldAutosave(step, ended = false, leaving = false)

    fun write(output: CheckpointWriter, camera: MapCamera, live: SandboxSession) {
        val cameras = LinkedHashMap(live.snapshotWorldCameras())
        cameras[live.activeWorldId] = camera
        val view = SavedView(
            camera = camera,
            groups = live.selectionController.snapshotGroups(),
            actionNumber = actionNumber,
            localPlayerId = live.localPlayerId.takeUnless { live.isAllAiSpectator },
            spectatorViewPlayerId = live.spectatorViewPlayerId,
            unloads = live.orderDispatcher.queuedUnloads(),
            activeWorldId = live.activeWorldId,
            worldCameras = cameras,
        )
        output.writeWorld(host.context, view.attachment(), host)
    }
}

internal val SkirmishLaunchConfig.saveMode get() =
    if (isFreeSandbox) SaveMatchMode.FREE_SANDBOX else SaveMatchMode.SKIRMISH

internal data class SavedGame(
    val launch: SkirmishLaunchConfig,
    val pack: ContentPackChoice,
    val entry: MapPickerEntry,
    val match: RestoredMatch,
    val view: SavedView,
) : AutoCloseable {
    private var owned = true

    fun transferToSession() {
        check(owned)
        owned = false
    }

    override fun close() {
        if (!owned) return
        owned = false
        match.host?.close() ?: match.context.close()
    }
}

/** Snapshot of local map and content choices. The archive never supplies paths to open. */
internal class MatchSaves(
    private val files: MatchSaveRepository,
    private val pack: ContentPackChoice,
    entries: List<MapPickerEntry>,
    private val originalDirectory: Path? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val maps = entries.associateBy { it.id }
    private val rules = SaveRequirements(ReforgeVersion.DISPLAY_VERSION, pack.content) { id ->
        val entry = maps[id]
        entry != null && (entry.tmxPath?.let { Files.isRegularFile(it) || Files.isDirectory(it) } ?: (entry.catalogSceneId != null))
    }

    fun scan() = files.scan(rules)
    fun delete(slot: String) = files.delete(slot)

    fun write(slot: String, live: SandboxSession, camera: MapCamera, config: SkirmishLaunchConfig) {
        require(slot != MatchSaveRepository.AUTO)
        store(slot, live, camera, config)
    }

    fun auto(live: SandboxSession, camera: MapCamera, config: SkirmishLaunchConfig, leaving: Boolean): Boolean {
        if (!shouldAutosave(live.nextStep - 1, live.isMatchFinished || live.isPostMatchFullMapReplay, leaving)) return false
        store(MatchSaveRepository.AUTO, live, camera, config)
        return true
    }

    private fun store(slot: String, live: SandboxSession, camera: MapCamera, config: SkirmishLaunchConfig) {
        require(live.nextStep > 0 && live.isOpen)
        val seats = config.immutableSeats
        val bots = seats.count { it.kind == MatchSeatKind.AI }
        val header = SaveSlotHeader(
            slot, config.saveMode, config.mapId, config.mapDisplayName, live.nextStep - 1, live.observation.simulationTime / 60.0,
            "${seats.size}P · ${bots}AI", now(), rules.engineVersion, rules.contentDigestSha256,
            pack.content.packages.map { it.id },
        )
        val encode: CheckpointWriter.() -> Unit = {
            writeLaunch(config)
            live.localState.write(this, camera, live)
        }
        if (slot == MatchSaveRepository.AUTO) files.autosave(header, encode) else files.save(header, encode)
    }

    fun read(slot: String): SaveLoadResult<SavedGame> {
        if (pack.content.verifyStable() is ContentResult.Failure) {
            return SaveLoadResult(SaveCompatibilityStatus.CONTENT_PACK_MISMATCH)
        }
        var pending: RestoredMatch? = null
        try {
            val result = files.load(slot, rules) {
                pending?.context?.close()
                val config = readLaunch(maps)
                val defs = pack.content.units
                var loadedPkg: com.rustedwarfare.reforge.core.content.LoadedMapPackage? = null
                val template = if (config.catalogSceneId != null) {
                    val entry = requireNotNull(ScenarioCatalog.byId(config.catalogSceneId))
                    catalogLaunch(entry, defs, config).scenario
                } else {
                    val mapPath = requireNotNull(config.tmxPath)
                    val built = TmxSkirmishScenarioBuilder.build(mapPath, defs,
                        originalDirectory, config.mapDisplayName, config).scenario
                    val name = mapPath.fileName?.toString().orEmpty()
                    if (built.scriptEntry != null || name.endsWith(".map", ignoreCase = true) || name.equals("map.json", ignoreCase = true) || Files.isDirectory(mapPath)) {
                        val pkgRes = ContentLoader.loadMapPackage(mapPath, TmxSkirmishScenarioBuilder.tilesetFallbackRoots(originalDirectory))
                        if (pkgRes is ContentResult.Success) {
                            val pkg = pkgRes.value
                            loadedPkg = pkg
                            val withWorlds = if (
                                pkg.worlds.size > 1 ||
                                pkg.defaultWorldId != com.rustedwarfare.reforge.core.sim.Scenario.DEFAULT_SUB_WORLD_ID ||
                                pkg.worlds.any { it.wakeOnEnter }
                            ) {
                                val subWorlds = pkg.worlds.map { sw ->
                                    com.rustedwarfare.reforge.core.sim.ScenarioSubWorld(
                                        worldId = sw.id,
                                        map = if (sw.id == pkg.defaultWorldId) built.map else sw.map,
                                        wakeOnEnter = sw.wakeOnEnter,
                                        initiallySelectable = sw.initiallySelectable,
                                        displayName = sw.rulesOverride["title"],
                                    )
                                }
                                val remappedUnits = if (pkg.defaultWorldId != built.defaultWorldId) {
                                    built.units.map { u ->
                                        if (u.worldId == null || u.worldId == built.defaultWorldId) u.copy(worldId = pkg.defaultWorldId) else u
                                    }
                                } else built.units
                                built.copy(subWorlds = subWorlds, defaultWorldId = pkg.defaultWorldId, units = remappedUnits)
                            } else built
                            withWorlds.copy(
                                compiledScript = pkg.compiledScript,
                                scriptEntry = pkg.entryScript,
                                scriptSources = pkg.scripts,
                            )
                        } else built
                    } else built
                }
                val restored = if (loadedPkg != null) {
                    readWorld(loadedPkg, template.unitDefinitions)
                } else if (template.subWorlds.isNotEmpty()) {
                    readWorld(template.subWorlds.associate { it.worldId to it.map }, template.defaultWorldId, template.unitDefinitions)
                } else {
                    readWorld(template.map, template.unitDefinitions)
                }
                pending = restored
                require(restored.host != null && restored.scenario.scenarioId == template.scenarioId)
                val view = SavedView.read(requireNotNull(restored.attachment))
                view.validate(restored)
                SavedGame(config, pack, maps.getValue(config.mapId), restored, view)
            }
            val game = result.value ?: return result
            val header = requireNotNull(result.header)
            if (header.mapId != game.launch.mapId || header.mapTitle != game.launch.mapDisplayName ||
                header.matchMode != game.launch.saveMode ||
                header.stepIndex != game.match.nextStep - 1) return SaveLoadResult(SaveCompatibilityStatus.CORRUPTED)
            pending = null
            return result
        } finally {
            pending?.context?.close()
        }
    }

    fun latest(): SaveLoadResult<SavedGame>? {
        val candidates = scan().filter { it.status == SaveCompatibilityStatus.COMPATIBLE }
            .sortedByDescending { it.header?.savedEpochMillis }
        var best: SaveLoadResult<SavedGame>? = null
        var failure: SaveLoadResult<SavedGame>? = null
        for (candidate in candidates) {
            val time = best?.header?.savedEpochMillis ?: -1L
            if (time >= checkNotNull(candidate.header).savedEpochMillis) break
            val result = read(candidate.slotId)
            val match = result.value
            if (match == null) {
                if (failure == null) failure = result
                continue
            }
            if (checkNotNull(result.header).savedEpochMillis > time) {
                best?.value?.close()
                best = result
            } else match.close()
        }
        return best ?: failure
    }
}
