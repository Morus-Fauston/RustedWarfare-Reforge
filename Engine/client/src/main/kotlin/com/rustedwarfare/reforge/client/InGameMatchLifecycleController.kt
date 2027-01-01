package com.rustedwarfare.reforge.client
import com.rustedwarfare.reforge.client.replay.*
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.client.outgame.SkirmishAiDifficulty
import com.rustedwarfare.reforge.core.sim.SimulationKernelWarmup
import java.nio.file.Path
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.overlay.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Match activation, font glyph preloading, resume graphics/audio recreation, and ordered resource
 * teardown extracted from [InGameMatchScreen].
 */
internal class InGameMatchLifecycleController(private val screen: InGameMatchScreen) {
    fun prepare(
        loaded: LoadedSandbox,
        request: SandboxLoad,
        generation: Long,
        activeRoot: Path,
        resolvedMatchTheme: UiTheme,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
        viewport: ScreenViewport,
        activeDisplayName: String,
        followScriptedCamera: Boolean,
        visualSettingsDiagnostics: Map<String, Any?>,
        prepareTheme: () -> Unit,
        onInstalled: () -> Unit,
        onActivated: () -> Unit,
    ): PreparedMatch = PreparedMatch.prepare(request) {
        val resume = request.resume
        // Static presets prune unspawned definitions. The six-seat economy must retain production targets.
        val crossSea = resume == null && loaded.catalogEntry === ScenarioCatalog.crossSea
        val scenario = if (crossSea) {
            loaded.scenario.copy(unitDefinitions = requireNotNull(loaded.contentPack).content.units)
        } else resume?.match?.scenario ?: loaded.scenario
        loaded.preparationTiming?.let { timing ->
            screen.evidence.record("load-background-ready") {
                mapOf(
                    "generation" to generation, "startedNanos" to timing.startedNanos,
                    "scenarioPreparedNanos" to timing.scenarioPreparedNanos,
                    "visualsPreparedNanos" to timing.visualsPreparedNanos, "completedNanos" to timing.completedNanos,
                    "observedNanos" to System.nanoTime(),
                )
            }
        }
        val graphicsStartedNanos = System.nanoTime()
        val graphicsInput = if (crossSea) {
            val resources = SandboxRenderResources.from(scenario)
            val bound = loaded.visuals?.let { resources.bindVisuals(it, useScenarioTerrain = false) } ?: resources
            loaded.copy(scenario = scenario, renderResources = bound)
        } else loaded
        val loadedGraphics = own(SandboxGraphics.load(graphicsInput, activeRoot, fullBattlefield = true, uiTheme = resolvedMatchTheme))
        screen.applyProjectionViewportMetrics(loadedGraphics.projection, viewport, battlefieldWidth, battlefieldHeight)
        screen.evidence.record("load-graphics-ready") {
            mapOf(
                "generation" to generation,
                "startedNanos" to graphicsStartedNanos, "completedNanos" to System.nanoTime(),
                "battlefieldFill" to true,
                "worldWidth" to loadedGraphics.projection.worldWidth, "worldHeight" to loadedGraphics.projection.worldHeight,
            )
        }
        val generationEvidence = screen.evidence.withGeneration(generation)
        val cameraCues = request.configuration.testScenario?.cameraCues.orEmpty()
        SimulationKernelWarmup.warmUpOnce(scenario)
        val options = loaded.effectiveOptions(request.configuration.options)
        val effectiveOptions = if (crossSea) options.copy(
            mode = SandboxMode.MEMORY, shareAlliedVision = true, spectatorMode = true, deploymentEnabled = false,
            seatAiDifficulties = scenario.players.associate { it.playerId to SkirmishAiDifficulty.NORMAL },
        ) else options
        val playback = request.configuration.replay?.let { tape ->
            val content = requireNotNull(loaded.contentPack).content
            require(content.fingerprint == tape.identity.contentHash)
            if (scenario.subWorlds.isNotEmpty() || scenario.compiledScript != null || scenario.scriptEntry != null || scenario.scriptSources.isNotEmpty()) {
                val effective = scenario.effectiveSubWorlds()
                ReplayDriver(
                    tape = tape,
                    subWorldMaps = effective.associate { it.worldId to it.map },
                    defaultWorldId = scenario.defaultWorldId,
                    definitions = scenario.unitDefinitions,
                    initiallySelectable = effective.associate { it.worldId to it.initiallySelectable },
                    wakeOnEnterByWorld = effective.associate { it.worldId to it.wakeOnEnter },
                    entryScript = scenario.scriptEntry,
                    scriptSources = scenario.scriptSources,
                    compiledScript = scenario.compiledScript,
                )
            } else {
                ReplayDriver(tape, scenario.map, scenario.unitDefinitions)
            }
        }
        val pendingSession = own(SandboxSession(
            scenario, generationEvidence, effectiveOptions,
            generation = generation, cameraCues = cameraCues,
            singleSelectionButtons = loaded.contentPack?.singleSelectionButtons.orEmpty(),
            catalogAutoDrive = loaded.catalogEntry,
            restored = resume?.match, restoredView = resume?.view,
            recording = if (screen.diagnosticsDirectory != null) request.recordingPlan(loaded) else null,
            playback = playback,
        ))
        resume?.transferToSession()
        if (resume == null) pendingSession.prewarmNavigationTerrains()
        if (screen.touchControls && pendingSession.options.cameraJoystickEnabled) {
            val map = loadedGraphics.projection
            map.restoreCamera(map.camera.copy(zoom = FixedCameraJoystick.startingZoom))
        }
        if (request.configuration.skirmishMapPath != null) {
            val focus = if (pendingSession.isAllAiSpectator) {
                pendingSession.observation.units.firstOrNull { it.alive }
            } else {
                pendingSession.observation.units.firstOrNull { it.alive && it.ownerPlayerId == pendingSession.localPlayerId }
            }
            if (focus != null) {
                loadedGraphics.projection.centerOn(focus.position)
            }
            screen.evidence.record("terrain-atlas-usage") {
                mapOf(
                    "generation" to generation,
                    "loadedTerrainTextureCount" to loadedGraphics.loadedTerrainTextureCount,
                    "declaredTilesetCount" to scenario.map.tileSets.size,
                    "visualLayerCount" to scenario.map.visualLayers.size,
                )
            }
        }
        if (resume != null) {
            pendingSession.restoreMultiWorldView(resume.view.activeWorldId, resume.view.worldCameras)
            if (pendingSession.activeWorldId == resume.view.activeWorldId) {
                loadedGraphics.projection.restoreCamera(resume.view.camera)
            }
            pendingSession.selectionController.restoreGroups(resume.view.groups)
        }
        if (pendingSession.activeWorldId != scenario.defaultWorldId) {
            loadedGraphics.switchActiveWorld(pendingSession.activeWorldId,
                resume?.view?.takeIf { it.activeWorldId == pendingSession.activeWorldId }?.camera)
        }
        loadedGraphics.retireStages(pendingSession.observation.stages.destroyed)
        pendingSession.onStagesDestroyed = { screen.graphics?.retireStages(it) }
        val camera = if (cameraCues.isEmpty() || !followScriptedCamera) null else OfflineCameraController(loadedGraphics.projection, generationEvidence)
        pendingSession.mapSounds = loaded.mapSounds
        val pendingSounds = soundBank(loaded.visuals?.resolvedSounds).let { resources ->
            own(SoundPlayback(
                pendingSession.consumeSounds(loadedGraphics.projection.soundListener()),
                resources,
                screen.soundFactory,
                screen.evidence.withGeneration(generation),
            )).also {
                it.mapSounds = pendingSession.mapSounds
                it.volumeMultiplierProvider = screen.effectiveAudioVolumeProvider
            }
        }
        val anchors = InGameMatchRenderPipeline.computePassableLandAnchors(pendingSession.activeMapDefinition, pendingSession.observation)
        val publishReady = screen.evidence.prepareLoadReady(generation, loaded)
        val previousSession = screen.session
        val previousGraphics = screen.graphics
        val previousSounds = screen.sounds
        val oldGeneration = previousSession?.generation
        themedActivation(
            prepareTheme = prepareTheme,
            preloadFonts = { preloadMatchFonts(loaded, scenario, pendingSession) },
            install = {
                screen.graphics = loadedGraphics
                screen.activeVisuals = loaded.visuals
                screen.session = pendingSession
                pendingSession.onActiveWorldChanged = { prevWorldId, targetWorldId, focusPos ->
                    handleSessionActiveWorldChanged(pendingSession, prevWorldId, targetWorldId, focusPos)
                }
                pendingSession.onReplaySeeked = {
                    screen.hudEvents.clear()
                    val hud = if (screen.actorsInitialized) screen.hudOverlay else null
                    hud?.screenTextOverlay?.reset()
                    rebindReplayMessages(pendingSession, screen.messageStreamState, hud?.tacticalBannerOverlay)
                    screen.graphics?.resetAfterSeek()
                    screen.onHudDirty()
                }
                pendingSession.onSoundBaselineRebind = { baseline ->
                    screen.sounds?.rebindBaseline(baseline)
                }
                screen.scriptedCamera = camera
                screen.sounds = pendingSounds
                screen.suspendedCamera = null
                screen.activeMapId = activeDisplayName
                screen.cachedPassableLandAnchors = anchors
                onInstalled()
            },
            retire = {
                if (oldGeneration != null) {
                    flushHotspotSummaryIfReady(previousSession)
                    screen.saveControls?.release(previousSession)
                    cleanup { screen.closeCommandConsole(oldGeneration) }
                    cleanup { screen.cancelInput(oldGeneration) }
                    cleanup { previousSounds?.close() }
                    cleanup { screen.uiAudio.releaseMatchSounds() }
                    cleanup { previousSession.close() }
                    cleanup { previousGraphics?.close() }
                }
            },
            announce = {
                screen.matchStartupNotices = loaded.startupNotices
                screen.hudEvents.clear()
                screen.messageStreamState.clear()
                if (screen.actorsInitialized) {
                    screen.settlementOverlay.reset()
                    screen.hudOverlay.tacticalBannerOverlay.reset()
                    screen.hudOverlay.screenTextOverlay.reset()
                    screen.settlementOverlay.exportRecording = screen.exportRecording.takeIf { pendingSession.recorder != null }
                    screen.settlementOverlay.onWatchReplay = screen.watchCurrentMatchReplay.takeIf {
                        !pendingSession.isReplaySession && pendingSession.recorder != null
                    }
                }
                screen.renderPipeline.worldTextOverlay.clearCache()
                screen.inMatchSettingsOpen = false
                screen.hudMenuOpen = false
                screen.hudCoordinator.resetDirtyCaches(clearSnapshot = true)
                for (notice in loaded.startupNotices) screen.hudEvents.pushWarning(notice)
                screen.syncMinimapDock(loadedGraphics, viewport)
                screen.uiAudio.bindResolvedSounds(loaded.visuals?.resolvedSounds)
                screen.messageStreamState.ingestSessionObservation(pendingSession, screen.computeVisibleWorldRect(loadedGraphics.projection), null)
                screen.hotspotProfiler.resetMatch(
                    mapId = screen.activeMapId,
                    widthTiles = scenario.map.widthTiles,
                    heightTiles = scenario.map.heightTiles,
                    visualSource = loaded.visuals?.selection?.source?.value,
                    visualProfile = loaded.visuals?.profileId,
                    visualIdentity = loaded.visuals?.identity,
                )
                screen.debugLayerState = screen.debugLayerState.reset()
                screen.shortcutRouter.resetForMatchClose()
                screen.simDriver.resetForNewMatch()
                onActivated()
                publishReady()
                if (loaded.startupNotices.isNotEmpty()) {
                    screen.evidence.record("skirmish-startup-notices") {
                        mapOf("generation" to generation, "notices" to loaded.startupNotices)
                    }
                }
                if (screen.touchControls) screen.recordCameraJoystick("opened", null, generation)
                loaded.visuals?.let { visuals -> screen.evidence.recordVisualAssetsReady(visuals, generation) }
                if (visualSettingsDiagnostics.isNotEmpty()) {
                    screen.evidence.record("resource-acceptance-reuse") {
                        visualSettingsDiagnostics + mapOf("generation" to generation)
                    }
                }
            },
        )
    }

    private fun cleanup(action: () -> Unit) {
        try {
            action()
        } catch (failure: Exception) {
            screen.evidence.recordFailure("cleanup-error", failure)
            Gdx.app?.error("p001-cleanup", "Cleanup failed", failure)
        }
    }

    private fun preloadMatchFonts(loaded: LoadedSandbox, scenario: Scenario, pendingSession: SandboxSession) {
        screen.fontsProvider()?.let { fs ->
            val extraText = collectPreloadGlyphs(loaded, scenario, pendingSession.seatDisplayNames.values)
            if (extraText.isNotEmpty()) {
                val layout = GlyphLayout()
                layout.setText(fs.body, extraText)
                layout.setText(fs.title, extraText)
                layout.setText(fs.keyBold, extraText)
            }
        }
    }

    companion object {
        /**
         * Collects unique non-control characters across unit definitions, UI strings, seat names,
         * all sub-world `objects.json` text properties, and all `.map` `.rwcmd` script string
         * literals so FreeType dynamic font pages pre-bake once during match `prepare` (`ENG-P040-003`).
         */
        internal fun collectPreloadGlyphs(
            loaded: LoadedSandbox?,
            scenario: Scenario,
            seatDisplayNames: Collection<String> = emptyList(),
        ): String {
            val extras = buildList<String> {
                scenario.unitDefinitions.values.forEach { def ->
                    add(def.id)
                    def.customActions?.actions?.forEach { action ->
                        add(action.name)
                        add(action.actionId)
                    }
                }
                loaded?.unitLocalizedTexts?.values?.forEach { loc ->
                    loc.titleZh?.let(::add)
                    loc.titleEn?.let(::add)
                    loc.descriptionZh?.let(::add)
                    loc.descriptionEn?.let(::add)
                }
                loaded?.contentPack?.pack?.name?.let(::add)
                loaded?.contentPack?.content?.openingPack?.name?.let(::add)
                loaded?.startupNotices?.forEach(::add)
                for (k in listOf(
                    "menu.surrender", "surrender.title", "surrender.desc", "surrender.confirm", "surrender.cancel",
                    "settlement.victory", "settlement.defeat", "settlement.draw", "settlement.eliminated",
                    "settlement.col.player", "settlement.col.team", "settlement.col.status",
                    "settlement.col.produced", "settlement.col.built", "settlement.col.killed",
                    "settlement.col.lost", "settlement.col.income", "settlement.total", "settlement.ffa",
                    "settlement.status.active", "settlement.status.eliminated", "settlement.status.surrendered",
                    "settlement.spectate", "settlement.restart", "settlement.backToLobby", "settlement.reopen",
                    "feed.tag.system", "feed.hint.history", "feed.baseAttacked", "feed.unitAttacked",
                    "feed.nukeDetected", "feed.nukeReady",
                )) {
                    add(UiStrings.get(k, UiLanguage.ZH))
                    add(UiStrings.get(k, UiLanguage.EN))
                }
                seatDisplayNames.forEach(::add)

                // Scan every sub-world's objects.json text props and .rwcmd script string literals.
                val mapsToScan = if (scenario.subWorlds.isNotEmpty()) {
                    scenario.subWorlds.map { it.map }
                } else {
                    listOf(scenario.map)
                }
                val seenMaps = java.util.IdentityHashMap<com.rustedwarfare.reforge.core.content.MapDefinition, Boolean>()
                fun scanMap(m: com.rustedwarfare.reforge.core.content.MapDefinition) {
                    if (seenMaps.put(m, true) != null) return
                    for (obj in m.mapObjects) {
                        obj.name?.let(::add)
                        for (propVal in obj.props.values) {
                            if (propVal is com.rustedwarfare.reforge.core.content.MapObjectPropValue.StringValue) {
                                add(propVal.value)
                            }
                        }
                    }
                    for ((path, src) in m.scriptSources) {
                        if (path.endsWith(".rwcmd", ignoreCase = true)) {
                            addAll(com.rustedwarfare.reforge.core.sim.text.RichTextParser.extractRwcmdStringLiterals(src))
                        }
                    }
                }
                for ((path, src) in scenario.scriptSources) {
                    if (path.endsWith(".rwcmd", ignoreCase = true)) {
                        addAll(com.rustedwarfare.reforge.core.sim.text.RichTextParser.extractRwcmdStringLiterals(src))
                    }
                }
                scanMap(scenario.map)
                for (m in mapsToScan) scanMap(m)
            }
            if (extras.isEmpty()) return ""
            val uniqueChars = LinkedHashSet<Char>()
            for (s in extras) {
                for (c in s) {
                    if (!c.isISOControl()) uniqueChars.add(c)
                }
            }
            return if (uniqueChars.isEmpty()) "" else String(uniqueChars.toCharArray())
        }
    }

    fun recreateTouchGraphicsAfterResume(
        originalDirectory: Path?,
        activeRoot: Path,
        activeUiTheme: UiTheme,
        viewport: ScreenViewport,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
    ) {
        screen.graphics = screen.session?.let { current ->
            val origRoot = TmxSkirmishScenarioBuilder.tilesetFallbackRoots(originalDirectory).firstOrNull()
            val bound = screen.activeVisuals?.let { v -> current.renderResources.bindVisuals(v, originalTilesetRoot = origRoot) }
                ?: current.renderResources.resolveTileAtlases(null, origRoot)
            val subGrounds = if (current.scenario.isMultiWorld) {
                current.scenario.subWorlds.associate { it.worldId to it.map.groundGids }
            } else emptyMap()
            SandboxGraphics.load(bound, activeRoot, fullBattlefield = true, uiTheme = activeUiTheme, subWorldGroundGids = subGrounds)
        }
        screen.graphics?.let { g ->
            val current = screen.session
            if (current != null && current.activeWorldId != current.scenario.defaultWorldId) {
                g.switchActiveWorld(current.activeWorldId, screen.suspendedCamera ?: current.savedCameraForWorld(current.activeWorldId))
            }
            screen.syncMinimapDock(g, viewport)
            val map = g.projection
            screen.applyProjectionViewportMetrics(map, viewport, battlefieldWidth, battlefieldHeight)
            screen.suspendedCamera?.let(map::restoreCamera)
            screen.scriptedCamera?.rebind(map)
        }
        screen.suspendedCamera = null
    }

    fun ensureSoundsAfterResume(generation: Long) {
        val current = screen.session ?: return
        screen.uiAudio.bindResolvedSounds(screen.activeVisuals?.resolvedSounds)
        if (screen.sounds == null) {
            screen.sounds = soundBank(screen.activeVisuals?.resolvedSounds).let { resources ->
                SoundPlayback(
                    current.consumeSounds(checkNotNull(screen.graphics).projection.soundListener()),
                    resources,
                    screen.soundFactory,
                    screen.evidence.withGeneration(generation),
                ).also {
                    it.mapSounds = current.mapSounds
                    it.volumeMultiplierProvider = screen.effectiveAudioVolumeProvider
                }
            }
        }
    }

    internal var lastStoredReplayPath: java.nio.file.Path? = null

    fun flushHotspotSummaryIfReady(owner: SandboxSession? = screen.session) {
        if (screen.hotspotProfiler.totalMatchFrames <= 0L) return
        screen.diagnosticsDirectory?.let { root ->
            runCatching {
                val rawTape = owner?.takeIf { it.nextStep > 0 }?.recorder?.snapshot()
                val tape = if (rawTape != null && (rawTape.identity.mapId.startsWith("map:") || rawTape.identity.mapId.startsWith("tmx:"))) {
                    runCatching { rawTape.withEmbeddedScenario(owner.scenario) }.getOrDefault(rawTape)
                } else {
                    rawTape
                }
                if (tape != null || owner?.recorder == null) {
                    val stored = ReplayArchive(root, screen.environment).store(screen.hotspotProfiler, tape)
                    if (stored != null) lastStoredReplayPath = stored
                }
            }.onFailure { error ->
                Gdx.app?.error("hotspot-profiler", "Failed to publish rolling summary", error)
            }
        }
        val out = screen.hotspotSummaryPath ?: return
        runCatching { screen.hotspotProfiler.writeSummaryJson(out) }.onFailure { err ->
            Gdx.app?.error("hotspot-profiler", "Failed to write hotspot-summary.json to $out", err)
        }
    }

    fun closeMatchResources(generation: Long) {
        flushHotspotSummaryIfReady()
        screen.cachedPassableLandAnchors = emptyList()
        screen.debugLayerState = screen.debugLayerState.reset()
        screen.shortcutRouter.resetForMatchClose()
        screen.inMatchSettingsOpen = false
        screen.hudMenuOpen = false
        screen.replayChartOpen = false
        screen.directorController.reset()
        screen.hudEvents.clear()
        screen.messageStreamState.clear()
        if (screen.actorsInitialized) screen.settlementOverlay.reset()
        screen.hudCoordinator.resetDirtyCaches(clearSnapshot = true)
        screen.closeCommandConsole(generation)
        screen.cancelInput(generation)
        screen.simDriver.resetForNewMatch()
        val closingSession = screen.session; screen.session = null
        val closingGraphics = screen.graphics; screen.graphics = null
        val closingSounds = screen.sounds; screen.sounds = null
        screen.scriptedCamera = null
        screen.suspendedCamera = null
        screen.activeVisuals = null
        screen.matchStartupNotices = emptyList()
        listOf<() -> Unit>(
            { closingSounds?.close() },
            { screen.uiAudio.releaseMatchSounds() },
            { closingSession?.close() },
            { closingGraphics?.close() },
        ).forEach(::cleanup)
    }

    fun drawnActions(paused: Boolean): List<DrawnAction> {
        if (!screen.actorsInitialized) return emptyList()
        val current = screen.session
        val entries = mutableListOf<DrawnAction>()
        if (current != null) entries += screen.hudOverlay.drawnActions()
        if (screen.effectiveDeveloperMode && screen.debugLayerState.enabled) entries += screen.hudDebugOverlay.drawnActions()
        entries += DrawnAction("camera-joystick-area", screen.cameraJoystickArea, "Camera joystick", enabled = screen.cameraJoystickActive(paused))
        if (screen.effectiveDeveloperMode && screen.commandConsoleOpen && current?.canDeploy == true) entries += screen.hudConsole.drawnActions()
        entries += DrawnAction("minimap", screen.minimapActor, "Minimap", enabled = current != null)
        entries += DrawnAction(
            "minimap-color-mode-toggle",
            screen.minimapColorToggleActor,
            screen.userSettingsProvider().minimapColorMode.localizedLabel(),
            enabled = current != null && screen.minimapColorToggleActor.isVisible,
        )
        if (current != null) {
            entries += screen.hudActionPanel.drawnActions()
            entries += screen.hudGroupBar.drawnActions()
            entries += screen.hudSubWorldBar.drawnActions()
            entries += screen.hudReplayBar.drawnActions()
            entries += screen.hudReplayChartOverlay.drawnActions()
            entries += screen.hudReplayDirectorDrawer.drawnActions()
            entries += screen.messageFeedOverlay.drawnActions()
            entries += screen.touchLeftControls.drawnActions()
            entries += screen.touchPlacementBar.drawnActions()
            entries += screen.settlementOverlay.drawnActions()
        }
        return entries
    }

    fun registerAutomationButtons(registerActor: (String, Actor, Boolean) -> Unit) {
        if (!screen.actorsInitialized || screen.session?.isOpen != true) return
        for (da in screen.hudOverlay.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        if (screen.effectiveDeveloperMode && screen.debugLayerState.enabled) {
            for (da in screen.hudDebugOverlay.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        }
        if (screen.effectiveDeveloperMode && screen.commandConsoleOpen && screen.session?.canDeploy == true) {
            for (da in screen.hudConsole.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        }
        for (da in screen.hudActionPanel.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        for (da in screen.hudGroupBar.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        for (da in screen.hudSubWorldBar.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        for (da in screen.hudReplayBar.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        for (da in screen.hudReplayChartOverlay.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        for (da in screen.hudReplayDirectorDrawer.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        for (da in screen.messageFeedOverlay.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        for (da in screen.touchLeftControls.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        for (da in screen.touchPlacementBar.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        for (da in screen.settlementOverlay.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        registerActor("minimap-color-mode-toggle", screen.minimapColorToggleActor, screen.minimapColorToggleActor.isVisible)
    }

    fun applyProjectionViewportMetrics(
        projection: MapProjection,
        viewport: ScreenViewport,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
    ) {
        val safeInsets = screen.currentSafeInsets()
        val sideW = if (screen.cinemaModeEnabled) {
            0.0
        } else {
            UiTokens.SIDEBAR_WIDTH.coerceAtMost(
                (viewport.worldWidth - safeInsets.left.coerceAtLeast(0f) - safeInsets.right.coerceAtLeast(0f) - UiTokens.SCREEN_MARGIN * 2f).coerceAtLeast(160f),
            ).toDouble() + safeInsets.right.coerceAtLeast(0f).toDouble()
        }
        val pxPerUi = if (battlefieldWidth > 0f && viewport.screenWidth > 0) {
            viewport.screenWidth.toDouble() / battlefieldWidth.toDouble()
        } else 1.0
        projection.updateViewportMetrics(
            width = battlefieldWidth.toDouble(),
            height = battlefieldHeight.toDouble(),
            rightInset = sideW,
            pixelsPerUiUnit = pxPerUi,
        )
    }

    fun computeVisibleWorldRect(projection: MapProjection?): Rectangle? {
        val map = projection ?: return null
        val bfRight = map.mapArea.left + (map.mapArea.width - map.sidebarRightInset.coerceAtLeast(0.0)).coerceAtLeast(1.0)
        val tl = map.clippedWorld(map.mapArea.left, map.mapArea.bottom + map.mapArea.height) ?: return null
        val br = map.clippedWorld(bfRight, map.mapArea.bottom) ?: return null
        val minX = minOf(tl.x, br.x).toFloat()
        val maxX = maxOf(tl.x, br.x).toFloat()
        val minY = minOf(tl.y, br.y).toFloat()
        val maxY = maxOf(tl.y, br.y).toFloat()
        return Rectangle(minX, minY, (maxX - minX).coerceAtLeast(1f), (maxY - minY).coerceAtLeast(1f))
    }

    fun openCommandConsole(generation: Long, swallowKeyTyped: Boolean = false) {
        if (!screen.actorsInitialized || screen.session?.canDeploy != true) return
        screen.mapInput.cancel()
        screen.commandConsoleOpen = true
        screen.shortcutRouter.swallowNextSlashTyped = swallowKeyTyped
        screen.commandPickError = null
        screen.commandField.text = ""
        screen.stage.keyboardFocus = screen.commandField
        if (screen.touchControls) {
            Gdx.input?.setOnscreenKeyboardVisible(true)
        }
        screen.onHudDirty()
        screen.evidence.record("sandbox-console") { mapOf("generation" to generation, "open" to true) }
    }

    fun closeCommandConsole(generation: Long) {
        screen.shortcutRouter.swallowNextSlashTyped = false
        if (!screen.commandConsoleOpen) return
        screen.commandConsoleOpen = false
        if (screen.actorsInitialized && screen.stage.keyboardFocus === screen.commandField) {
            screen.stage.keyboardFocus = null
        }
        if (screen.touchControls) {
            Gdx.input?.setOnscreenKeyboardVisible(false)
        }
        screen.onHudDirty()
        screen.evidence.record("sandbox-console") { mapOf("generation" to generation, "open" to false) }
    }

    fun beginPickedCommand(mode: SandboxPick?, error: String, generation: Long) {
        if (mode == null) {
            screen.commandPickError = error
        } else {
            screen.commandPickError = null
            closeCommandConsole(generation)
            screen.mapInput.beginSandboxPick(mode)
        }
        screen.onHudDirty()
    }

    fun toggleDebugLayer(generation: Long) {
        val current = screen.session?.takeIf { it.isOpen } ?: return
        if (!screen.effectiveDeveloperMode) return
        screen.debugLayerState = screen.debugLayerState.toggleEnabled()
        screen.evidence.record("collision-box-view") {
            mapOf(
                "enabled" to screen.debugLayerState.enabled,
                "boxes" to screen.debugLayerState.showBoxes,
                "routes" to screen.debugLayerState.showRoutes,
                "details" to screen.debugLayerState.showDetails,
                "grid" to screen.debugLayerState.showGrid,
                "generation" to generation,
                "stepIndex" to current.observation.stepIndex,
            )
        }
        screen.onHudDirty()
    }

    fun toggleDebugSubLayer(layer: String, generation: Long) {
        val current = screen.session?.takeIf { it.isOpen } ?: return
        if (!screen.effectiveDeveloperMode || !screen.debugLayerState.enabled) return
        screen.debugLayerState = when (layer) {
            "boxes" -> screen.debugLayerState.toggleBoxes()
            "routes" -> screen.debugLayerState.toggleRoutes()
            "details" -> screen.debugLayerState.toggleDetails()
            "grid" -> screen.debugLayerState.toggleGrid()
            "hotspots" -> screen.debugLayerState.toggleHotspots()
            else -> screen.debugLayerState
        }
        screen.evidence.record("collision-box-view") {
            mapOf(
                "enabled" to screen.debugLayerState.enabled,
                "layer" to layer,
                "boxes" to screen.debugLayerState.showBoxes,
                "routes" to screen.debugLayerState.showRoutes,
                "details" to screen.debugLayerState.showDetails,
                "grid" to screen.debugLayerState.showGrid,
                "hotspots" to screen.debugLayerState.showHotspots,
                "generation" to generation,
                "stepIndex" to current.observation.stepIndex,
            )
        }
        screen.onHudDirty()
    }

    fun battlefieldAt(screenX: Int, screenY: Int): Boolean {
        if (!screen.actorsInitialized) return true
        if (screen.settlementOverlay.blocksBattlefieldInput) return false
        val point = screen.stage.screenToStageCoordinates(Vector2(screenX.toFloat(), screenY.toFloat()))
        if (screen.hudOverlay.containsHudPoint(point.x, point.y)) return false
        if (screen.hudActionPanel.containsPoint(point.x, point.y) ||
            screen.hudActionPanel.isPointInTouchPreviewCard(point.x, point.y) ||
            screen.hudActionPanel.isPointInTargetModeCard(point.x, point.y)
        ) return false
        if (screen.hudGroupBar.containsPoint(point.x, point.y)) return false
        if (screen.hudSubWorldBar.containsPoint(point.x, point.y)) return false
        if (screen.hudReplayBar.containsPoint(point.x, point.y)) return false
        if (screen.hudReplayChartOverlay.containsPoint(point.x, point.y)) return false
        if (screen.hudReplayDirectorDrawer.containsPoint(point.x, point.y)) return false
        if (screen.touchLeftControls.containsPoint(point.x, point.y)) return false
        if (screen.touchPlacementBar.containsPoint(point.x, point.y)) return false
        if (screen.hudConsole.containsPoint(point.x, point.y)) return false
        if (screen.messageFeedOverlay.hit(point.x, point.y, true) != null) return false
        if (screen.settlementOverlay.hit(point.x, point.y, true) != null) return false
        val hit = screen.stage.hit(point.x, point.y, true)
        return hit == null || hit === screen.stage.root || screen.hudOverlay.isPauseOnlyScrimActor(hit)
    }

    private var directorSwitchingWorld: Boolean = false

    internal fun switchActiveWorld(targetWorldId: String, fromDirector: Boolean = false): Boolean {
        val current = screen.session?.takeIf { it.isOpen && it.isMultiWorld } ?: return false
        if (current.activeWorldId == targetWorldId) return false
        if (screen.actorsInitialized) screen.mapInput.cancel()
        val prevFlag = directorSwitchingWorld
        directorSwitchingWorld = fromDirector
        val switched = try {
            current.switchActiveWorld(targetWorldId)
        } finally {
            directorSwitchingWorld = prevFlag
        }
        if (switched && !fromDirector) {
            screen.uiAudio.play(ClientUiSoundCue.UI_TAB_SWITCH)
        }
        return switched
    }

    internal fun cycleActiveWorld(delta: Int): Boolean {
        val current = screen.session?.takeIf { it.isOpen && it.isMultiWorld } ?: return false
        val next = current.multiWorldState.nextWorldId(delta) ?: return false
        return switchActiveWorld(next)
    }

    private fun handleSessionActiveWorldChanged(
        current: SandboxSession,
        previousWorldId: String,
        targetWorldId: String,
        focusPosition: com.rustedwarfare.reforge.core.sim.Position?,
    ) {
        val g = screen.graphics
        if (g != null) {
            current.multiWorldState.saveCamera(previousWorldId, g.projection.camera)
            if (!directorSwitchingWorld) screen.takeOverCamera("sub-world-switch")
            val saved = current.savedCameraForWorld(targetWorldId)
            val initialCam = when {
                focusPosition != null -> MapCamera(focusPosition, saved?.zoom ?: g.projection.camera.zoom)
                saved != null -> saved
                else -> MapCamera(current.initialFocusForActiveWorld(), 1.0)
            }
            g.switchActiveWorld(targetWorldId, initialCam)
            if (focusPosition != null) {
                g.projection.centerBattlefieldOn(focusPosition, cancelZoom = true)
            } else if (saved == null) {
                g.projection.centerBattlefieldOn(initialCam.center, cancelZoom = true)
            }
            screen.syncMinimapDock(g)
        }
        screen.evidence.record("sub-world-switch") {
            mapOf(
                "fromWorldId" to previousWorldId,
                "toWorldId" to targetWorldId,
                "focus" to focusPosition?.fields(),
                "center" to g?.projection?.camera?.center?.fields(),
                "zoom" to g?.projection?.camera?.zoom,
            )
        }
        screen.onHudDirty()
    }
}

// Theme rebuilding may throw. Run it only after the generation check and ownership transfer.
internal fun themedActivation(
    prepareTheme: () -> Unit,
    preloadFonts: () -> Unit,
    install: () -> Unit,
    retire: () -> Unit,
    announce: () -> Unit,
) = Activation(install, retire) {
    prepareTheme()
    preloadFonts()
    announce()
}

// Advance the same publication cursor even when all presentation assets are absent.
internal fun soundBank(resources: ResolvedResourceSounds?): ResolvedResourceSounds =
    resources ?: ResolvedResourceSounds(emptyList(), emptyMap(), emptyMap(), emptyMap(), emptyMap())

/** The target observation is a baseline, never a batch of newly delivered kill notifications. */
internal fun rebindReplayMessages(session: SandboxSession, feed: MatchMessageStreamState, banners: HudTacticalBannerOverlay?) {
    feed.clear()
    feed.ingestSessionObservation(session, null, null)
    banners?.rebindAfterSeek(System.identityHashCode(session), session.observation.authoritativeMessages)
}
