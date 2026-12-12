package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.core.sim.Scenario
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
    fun activateLoadedMatch(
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
        onRememberVisualsAndTheme: (LoadedSandbox) -> Unit,
        onCompleteLaunchGeneration: () -> Unit,
    ) {
        val scenario = loaded.scenario
        var pendingGraphics: SandboxGraphics? = null
        var pendingSession: SandboxSession? = null
        var pendingSounds: SoundPlayback? = null
        try {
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
            val loadedGraphics = SandboxGraphics.load(loaded, activeRoot, fullBattlefield = true, uiTheme = resolvedMatchTheme)
            pendingGraphics = loadedGraphics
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
            val effectiveOptions = request.configuration.options.let { baseOpts ->
                baseOpts.copy(
                    localPlayerId = loaded.resolvedLocalPlayerId ?: baseOpts.localPlayerId,
                    playerColorOverrides = if (loaded.playerColorOverrides.isNotEmpty()) loaded.playerColorOverrides else baseOpts.playerColorOverrides,
                    seatDisplayNames = if (loaded.seatDisplayNames.isNotEmpty()) loaded.seatDisplayNames else baseOpts.seatDisplayNames,
                    seatAiDifficulties = if (loaded.seatAiDifficulties.isNotEmpty()) loaded.seatAiDifficulties else baseOpts.seatAiDifficulties,
                    matchRulesContract = scenario.matchRulesContract ?: baseOpts.matchRulesContract,
                    unitLocalizedTexts = if (loaded.unitLocalizedTexts.isNotEmpty()) loaded.unitLocalizedTexts else baseOpts.unitLocalizedTexts,
                )
            }
            pendingSession = SandboxSession(
                scenario, generationEvidence, effectiveOptions,
                generation = generation, cameraCues = cameraCues,
                singleSelectionButtons = loaded.contentPack?.singleSelectionButtons.orEmpty(),
                catalogAutoDrive = loaded.catalogEntry,
            )
            pendingSession.prewarmNavigationTerrains()
            if (screen.touchControls && pendingSession.options.cameraJoystickEnabled) {
                val map = pendingGraphics.projection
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
            val camera = if (cameraCues.isEmpty() || !followScriptedCamera) null else OfflineCameraController(loadedGraphics.projection, generationEvidence)
            pendingSounds = loaded.visuals?.resolvedSounds?.let { resources ->
                SoundPlayback(
                    pendingSession.consumeSounds(loadedGraphics.projection.soundListener()),
                    resources,
                    screen.soundFactory,
                    screen.evidence.withGeneration(generation),
                ).also {
                    it.volumeMultiplierProvider = screen.effectiveAudioVolumeProvider
                }
            }
            screen.matchStartupNotices = loaded.startupNotices
            screen.hudEvents.clear()
            screen.messageStreamState.clear()
            if (screen.actorsInitialized) screen.settlementOverlay.reset()
            screen.inMatchSettingsOpen = false
            screen.hudMenuOpen = false
            screen.hudCoordinator.resetDirtyCaches(clearSnapshot = false)
            if (loaded.startupNotices.isNotEmpty()) {
                screen.evidence.record("skirmish-startup-notices") {
                    mapOf("generation" to generation, "notices" to loaded.startupNotices)
                }
                for (notice in loaded.startupNotices) {
                    screen.hudEvents.pushWarning(notice)
                }
            }
            screen.evidence.recordLoadReady(generation, loaded)
            onCompleteLaunchGeneration()
            screen.syncMinimapDock(loadedGraphics, viewport)
            screen.graphics = loadedGraphics
            screen.activeVisuals = loaded.visuals
            onRememberVisualsAndTheme(loaded)
            screen.session = pendingSession
            screen.scriptedCamera = camera
            if (screen.touchControls) screen.recordCameraJoystick("opened", null, generation)
            screen.sounds = pendingSounds
            screen.uiAudio.bindResolvedSounds(loaded.visuals?.resolvedSounds)
            screen.messageStreamState.ingestSessionObservation(pendingSession, screen.computeVisibleWorldRect(loadedGraphics.projection), null)
            loaded.visuals?.let { visuals -> screen.evidence.recordVisualAssetsReady(visuals, generation) }
            preloadMatchFonts(loaded, scenario, pendingSession)
            if (visualSettingsDiagnostics.isNotEmpty()) {
                screen.evidence.record("resource-acceptance-reuse") {
                    visualSettingsDiagnostics + mapOf("generation" to generation)
                }
            }
            screen.activeMapId = activeDisplayName
            screen.hotspotProfiler.resetMatch(
                mapId = screen.activeMapId,
                widthTiles = scenario.map.widthTiles,
                heightTiles = scenario.map.heightTiles,
                visualSource = loaded.visuals?.selection?.source?.value,
                visualProfile = loaded.visuals?.profileId,
                visualIdentity = loaded.visuals?.identity,
            )
            screen.cachedPassableLandAnchors = InGameMatchRenderPipeline.computePassableLandAnchors(scenario.map, pendingSession.observation)
            screen.debugLayerState = screen.debugLayerState.reset()
            screen.shortcutRouter.resetKeyState()
            screen.shortcutRouter.resetPointerState()
            screen.simDriver.resetForNewMatch()
        } catch (failure: Exception) {
            try { pendingSounds?.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            try { pendingSession?.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            try { pendingGraphics?.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun preloadMatchFonts(loaded: LoadedSandbox, scenario: Scenario, pendingSession: SandboxSession) {
        screen.fontsProvider()?.let { fs ->
            val extras = buildList<String> {
                scenario.unitDefinitions.values.forEach { def ->
                    add(def.id)
                    def.customActions?.actions?.forEach { action ->
                        add(action.name)
                        add(action.actionId)
                    }
                }
                loaded.unitLocalizedTexts.values.forEach { loc ->
                    loc.titleZh?.let(::add)
                    loc.titleEn?.let(::add)
                    loc.descriptionZh?.let(::add)
                    loc.descriptionEn?.let(::add)
                }
                loaded.contentPack?.pack?.name?.let(::add)
                loaded.contentPack?.content?.openingPack?.name?.let(::add)
                loaded.startupNotices.forEach(::add)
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
                pendingSession.seatDisplayNames.values.forEach(::add)
            }
            if (extras.isNotEmpty()) {
                val uniqueChars = LinkedHashSet<Char>()
                for (s in extras) for (c in s) if (!c.isISOControl()) uniqueChars.add(c)
                if (uniqueChars.isNotEmpty()) {
                    val extraText = String(uniqueChars.toCharArray())
                    val layout = GlyphLayout()
                    layout.setText(fs.body, extraText)
                    layout.setText(fs.title, extraText)
                    layout.setText(fs.keyBold, extraText)
                }
            }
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
            SandboxGraphics.load(bound, activeRoot, fullBattlefield = true, uiTheme = activeUiTheme)
        }
        screen.graphics?.let { g ->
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
            screen.sounds = screen.activeVisuals?.resolvedSounds?.let { resources ->
                SoundPlayback(
                    current.consumeSounds(checkNotNull(screen.graphics).projection.soundListener()),
                    resources,
                    screen.soundFactory,
                    screen.evidence.withGeneration(generation),
                ).also {
                    it.volumeMultiplierProvider = screen.effectiveAudioVolumeProvider
                }
            }
        }
    }

    fun flushHotspotSummaryIfReady() {
        val out = screen.hotspotSummaryPath ?: return
        if (screen.hotspotProfiler.totalMatchFrames <= 0L) return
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
        ).forEach { cleanup ->
            try {
                cleanup()
            } catch (failure: Exception) {
                screen.evidence.recordFailure("cleanup-error", failure)
                Gdx.app?.error("p001-cleanup", "Cleanup failed", failure)
            }
        }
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
        val sideW = UiTokens.SIDEBAR_WIDTH.coerceAtMost(
            (viewport.worldWidth - safeInsets.left.coerceAtLeast(0f) - safeInsets.right.coerceAtLeast(0f) - UiTokens.SCREEN_MARGIN * 2f).coerceAtLeast(160f),
        ).toDouble() + safeInsets.right.coerceAtLeast(0f).toDouble()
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
        if (!screen.actorsInitialized) return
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
        if (screen.touchLeftControls.containsPoint(point.x, point.y)) return false
        if (screen.touchPlacementBar.containsPoint(point.x, point.y)) return false
        if (screen.hudConsole.containsPoint(point.x, point.y)) return false
        if (screen.messageFeedOverlay.hit(point.x, point.y, true) != null) return false
        if (screen.settlementOverlay.hit(point.x, point.y, true) != null) return false
        val hit = screen.stage.hit(point.x, point.y, true)
        return hit == null || hit === screen.stage.root || screen.hudOverlay.isPauseOnlyScrimActor(hit)
    }
}
