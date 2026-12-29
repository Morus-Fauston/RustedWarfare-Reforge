package com.rustedwarfare.reforge.client.diagnostics
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.InputMultiplexer
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import java.nio.file.Files
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.outgame.*

/**
 * Post-frame evidence recording, automation status snapshots, and presentation teardown
 * extracted from [BootstrapScreen].
 */
internal class BootstrapEvidenceAndAutomation(private val screen: BootstrapScreen) {
    private var firstPresentation = true

    fun createPresentation() {
        screen.packSettings.syncOutGameMapCatalogDirectories()
        screen.outGameShell.invalidate()
        screen.lastReportedPreparationStatus = null
        screen.drawnActionLayout.invalidate()
        val created = mutableListOf<() -> Unit>()
        try {
            val initW = Gdx.graphics?.width?.takeIf { it > 0 } ?: 960
            val initH = Gdx.graphics?.height?.takeIf { it > 0 } ?: 640
            val initPpc = Gdx.graphics?.ppcY?.takeIf { it > 0f } ?: 0f
            val initPpi = Gdx.graphics?.ppiY?.takeIf { it > 0f } ?: 0f
            screen.uiMetrics = UiScale.metricsFromDensity(
                initW,
                initH,
                screen.effectiveTouchControls,
                initPpc,
                initPpi,
                screen.themeController.userScaleMultiplier,
                formFactor = screen.effectiveDeviceFormFactor,
            )
            screen.recomputeDisplaySafeInsets()
            screen.viewport.unitsPerPixel = 1f / screen.uiMetrics.scale
            screen.viewport.update(initW, initH, true)
            screen.battlefieldCamera.setToOrtho(false, screen.viewport.worldWidth, screen.viewport.worldHeight)
            screen.batch = SpriteBatch(8191).also {
                it.setBlendFunctionSeparate(
                    GL20.GL_SRC_ALPHA,
                    GL20.GL_ONE_MINUS_SRC_ALPHA,
                    GL20.GL_ONE,
                    GL20.GL_ONE_MINUS_SRC_ALPHA,
                )
                created += { it.dispose() }
            }
            screen.shapes = ShapeRenderer().also { created += { it.dispose() } }
            screen.skin = screen.themeController.initializePresentationFontsAndSkin(
                scale = screen.uiMetrics.scale,
                preloadStrings = screen.collectFontPreloadStrings(),
                createdCleanups = created,
            )
            screen.stage = Stage(screen.viewport, screen.batch).also { created += { it.dispose() } }

            screen.outGameFactory.buildOutGameScreensAndPanels(created)
            screen.themeController.loadInitialCommandIcons(created)

            screen.inGameScreen.createActors(
                skin = screen.skin,
                stage = screen.stage,
                viewport = screen.viewport,
                battlefieldWidthProvider = { screen.battlefieldWidth },
                battlefieldHeightProvider = { screen.battlefieldHeight },
                isHostPaused = { screen.paused },
                isHostLoading = { screen.launchCoordinator.loading },
                activeGenerationProvider = { screen.launchCoordinator.generation },
            )
            val preStageProcessor = screen.inGameScreen.createPreStageInputProcessor(
                viewport = screen.viewport,
                battlefieldWidthProvider = { screen.battlefieldWidth },
                battlefieldHeightProvider = { screen.battlefieldHeight },
                isHostPaused = { screen.paused },
                isHostLoading = { screen.launchCoordinator.loading },
                activeGenerationProvider = { screen.launchCoordinator.generation },
                onOutGameEscapeOrBack = {
                    if (screen.outGameShell.screensInitialized && screen.settingsScreen.isVisible &&
                        screen.settingsScreen.keyBindingsPanel.isCapturingOrModalOpen &&
                        screen.settingsScreen.handleKeyDown(Input.Keys.ESCAPE)
                    ) {
                        screen.outGameShell.invalidate()
                        if (screen.presentationReady) screen.updateHud()
                        true
                    } else if (screen.isStageInitialized() && UnifiedDropdown.closeAllOpenDropdowns(screen.stage)) {
                        screen.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
                        screen.outGameShell.invalidate()
                        if (screen.presentationReady) screen.updateHud()
                        true
                    } else {
                        val action = screen.appShell.handleBackKey(requireMainMenuExitConfirm = screen.isAndroidPlatform)
                        screen.playOutGameBackKeySound(action)
                        if (screen.presentationReady) {
                            screen.outGameShell.invalidate()
                            screen.updateHud()
                        }
                        action != BackKeyAction.NONE
                    }
                },
                onOutGameKeyDown = { keycode ->
                    if (screen.outGameShell.screensInitialized && screen.settingsScreen.isVisible &&
                        screen.settingsScreen.handleKeyDown(keycode)
                    ) {
                        screen.outGameShell.invalidate()
                        if (screen.presentationReady) screen.updateHud()
                        true
                    } else if (screen.outGameShell.screensInitialized && screen.mainMenuScreen.isVisible && screen.mainMenuScreen.handleKeyDown(keycode)) {
                        screen.outGameShell.invalidate()
                        screen.updateHud()
                        true
                    } else {
                        false
                    }
                },
            )
            Gdx.input.inputProcessor = InputMultiplexer(
                screen.safeRecovery,
                screen.encyclopedia,
                screen.imports.modal,
                screen.benchmark.overlay,
                screen.saveControls,
                screen.replayControls,
                preStageProcessor,
                screen.stage,
                object : InputAdapter() {
                    override fun keyDown(keycode: Int): Boolean {
                        if (!screen.isAndroidPlatform || keycode != Input.Keys.BACK) return false
                        // Never bypass InGameShortcutRouter to leave a match abruptly on BACK.
                        if (screen.inGameScreen.hasSession) {
                            return true
                        }
                        if (screen.isStageInitialized() && UnifiedDropdown.closeAllOpenDropdowns(screen.stage)) {
                            screen.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
                            return true
                        }
                        val action = screen.appShell.handleBackKey(requireMainMenuExitConfirm = true)
                        screen.playOutGameBackKeySound(action)
                        return action != BackKeyAction.NONE
                    }
                },
                screen.inGameScreen.mapInput,
            )
            if (screen.isAndroidPlatform) Gdx.input.setCatchKey(Input.Keys.BACK, true)
            if (screen.userSettingsStore != null && !screen.initialContentFlag && !screen.selectDefaultTestScenarioFlag) {
                if (firstPresentation) {
                    firstPresentation = false
                    val interrupted = screen.packSettings.recoverInterrupted()
                    if (interrupted == null) screen.packSettings.syncPrimaryContentPackFromSettingsStack()
                    else {
                        screen.offline.recovered(interrupted.size)
                        screen.safeRecovery.show(interrupted)
                    }
                }
                screen.packSettings.reconcileSavedResourcePacksOnStartup()
            }
            screen.resize(Gdx.graphics.width, Gdx.graphics.height)
            screen.presentationReady = true
        } catch (failure: Exception) {
            Gdx.input.inputProcessor = null
            created.asReversed().forEach { cleanup ->
                try { cleanup() } catch (error: Exception) { failure.addSuppressed(error) }
            }
            throw failure
        }
    }

    fun resumeHost() {
        try {
            screen.inGameScreen.activeVisuals?.verify()
        } catch (failure: Exception) {
            screen.paused = true
            screen.launchCoordinator.visualRecoveryFailed = true
            screen.launchCoordinator.loadError = failure.message ?: failure.toString()
            screen.clientEvidence.recordFailure("visual-assets-recovery-failed", failure)
            screen.updateHud()
            return
        }
        if (screen.launchCoordinator.visualRecoveryFailed) {
            screen.launchCoordinator.visualRecoveryFailed = false
            screen.launchCoordinator.loadError = null
            screen.updateHud()
        }
        if (screen.isAndroidPlatform && !screen.presentationReady) {
            try {
                createPresentation()
                screen.inGameScreen.recreateTouchGraphicsAfterResume(
                    originalDirectory = screen.packSettings.currentOriginalDirectory(),
                    activeRoot = screen.launchCoordinator.activeRoot,
                    activeUiTheme = screen.themeController.activeUiTheme,
                    viewport = screen.viewport,
                    battlefieldWidth = screen.battlefieldWidth,
                    battlefieldHeight = screen.battlefieldHeight,
                )
                screen.updateHud()
            } catch (failure: Exception) {
                preserveFailure(failure) { screen.launchCoordinator.leaveMatch() }
                preserveFailure(failure) { releasePresentation() }
                preserveFailure(failure) { screen.launchCoordinator.failLoad(failure) }
                throw failure
            }
        }
        try {
            screen.inGameScreen.ensureSoundsAfterResume(screen.launchCoordinator.generation)
        } catch (failure: Exception) {
            screen.paused = true
            screen.launchCoordinator.loadError = failure.message ?: failure.toString()
            screen.clientEvidence.recordFailure("sound-recovery-failed", failure)
            screen.updateHud()
            return
        }
        screen.paused = false
        screen.bgmController.onHostResume()
        screen.inGameScreen.onResumed(screen.launchCoordinator.generation)
        screen.clientEvidence.record("resume") { emptyMap() }
    }

    fun cleanupEphemeralSettingsDir() {
        val dir = screen.ephemeralSettingsDir ?: return
        screen.ephemeralSettingsDir = null
        if (!Files.exists(dir)) return
        val normDir = dir.toAbsolutePath().normalize()
        runCatching {
            Files.walk(normDir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { entry ->
                    val normEntry = entry.toAbsolutePath().normalize()
                    if (normEntry.startsWith(normDir)) {
                        Files.deleteIfExists(normEntry)
                    }
                }
            }
        }
    }

    fun recordPostFrameEvidence(drawnNanos: Long) {
        val current = screen.inGameScreen.session
        val isLoading = screen.launchCoordinator.loading
        val activeGen = screen.launchCoordinator.generation
        if (current == null && !isLoading && screen.launch.canEdit &&
            screen.outGameShell.screensInitialized && screen.outGameShell.bridgeControlsInitialized
        ) {
            val lobbyActive = screen.startupPage == BootstrapScreen.StartupPage.SETUP && screen.skirmishLobbyScreen.isVisible
            val sandboxActive = screen.startupPage == BootstrapScreen.StartupPage.DEVELOPMENT && screen.testAndSandboxScreen.isVisible
            val startActor: Actor = when {
                lobbyActive -> screen.skirmishLobbyScreen.startMatchButton
                sandboxActive -> screen.testAndSandboxScreen.primaryLaunchButton
                else -> screen.outGameShell.startButton
            }
            val available = when {
                lobbyActive -> screen.skirmishLobbyScreen.startMatchButton.isVisible && screen.skirmishLobbyScreen.startMatchButton.enabled
                sandboxActive -> screen.testAndSandboxScreen.primaryLaunchButton.isVisible && screen.testAndSandboxScreen.primaryLaunchButton.enabled
                else -> screen.outGameShell.startButton.isVisible && !screen.outGameShell.startButton.isDisabled
            }
            if (!screen.menuDrawn) {
                screen.menuEpoch++
                screen.clientEvidence.record("startup-menu-drawn") {
                    mapOf(
                        "menuEpoch" to screen.menuEpoch, "drawnNanos" to drawnNanos,
                        "canStart" to available, "visualBusy" to screen.visualState?.busy,
                        "boundary" to "Stage draw submitted; native pixels are separate evidence",
                    )
                }
                screen.menuDrawn = true
                screen.lastStartAvailable = null
            }
            if (screen.lastStartAvailable != available) {
                val stageBottomLeft = startActor.localToStageCoordinates(Vector2(0f, 0f))
                screen.clientEvidence.record("start-availability") {
                    mapOf(
                        "menuEpoch" to screen.menuEpoch, "drawnNanos" to drawnNanos,
                        "canStart" to available, "visualBusy" to screen.visualState?.busy,
                        "actionId" to "start-match",
                        "bounds" to mapOf(
                            "x" to stageBottomLeft.x, "y" to stageBottomLeft.y,
                            "width" to startActor.width, "height" to startActor.height,
                        ),
                    )
                }
                screen.lastStartAvailable = available
            }
        } else if (current != null && !isLoading && screen.firstDrawnGeneration != activeGen) {
            screen.clientEvidence.record("load-first-frame-drawn") {
                mapOf(
                    "generation" to activeGen, "drawnNanos" to drawnNanos,
                    "boundary" to "World and Stage draw submitted; native pixels/input receipts are separate evidence",
                )
            }
            screen.firstDrawnGeneration = activeGen
        }
        recordDrawnActions(drawnNanos)
    }

    private fun recordDrawnActions(drawnNanos: Long) {
        if (screen.clientEvidence === ClientEvidence.NONE) return
        val current = screen.inGameScreen.session
        val entries = mutableListOf<DrawnAction>()
        screen.outGameShell.collectDrawnActions(
            entries = entries,
            currentSession = current,
            loading = screen.launchCoordinator.loading,
            development = screen.developmentFlag,
        )
        entries += screen.inGameScreen.drawnActions(screen.paused)

        val selected = current?.selectedIds.orEmpty()
        val projection = screen.inGameScreen.graphics?.projection?.let { map ->
            val stagePerWorldX = screen.viewport.worldWidth.toDouble() / screen.battlefieldWidth
            mapOf(
                "worldWidth" to map.worldWidth, "worldHeight" to map.worldHeight,
                "left" to map.left * stagePerWorldX, "bottom" to map.bottom,
                "scale" to map.scale, "scaleX" to map.scale * stagePerWorldX,
                "areaLeft" to map.mapArea.left * stagePerWorldX, "areaBottom" to map.mapArea.bottom,
                "areaWidth" to map.mapArea.width * stagePerWorldX, "areaHeight" to map.mapArea.height,
            )
        }
        val selectedTypes = if (current != null && selected.isNotEmpty()) {
            buildMap(selected.size) {
                for (id in selected) {
                    current.unitById(id)?.typeId?.let { put(id, it) }
                }
            }
        } else {
            emptyMap()
        }
        val frame = ActionLayoutFrame(
            screen.inputGeneration, current?.selectionRevision ?: 0, selected.toList(),
            selectedTypes,
            screen.menuEpoch,
            mapOf(
                "width" to Gdx.graphics.width, "height" to Gdx.graphics.height,
                "screenX" to screen.viewport.screenX, "screenY" to screen.viewport.screenY,
                "screenWidth" to screen.viewport.screenWidth, "screenHeight" to screen.viewport.screenHeight,
            ),
            projection, screen.viewport.worldWidth, screen.viewport.worldHeight,
        )
        screen.drawnActionLayout.afterDraw(screen.stage.root, frame, entries, drawnNanos)?.let { layoutFields ->
            screen.clientEvidence.record("action-layout") { layoutFields }
        }
    }

    fun automationStatus(): Map<String, Any?> {
        val current = screen.inGameScreen.session?.takeIf { it.isOpen }
        val w = Gdx.graphics?.width ?: 1
        val h = Gdx.graphics?.height ?: 1
        val uiButtons = linkedMapOf<String, Map<String, Int>>()
        if (screen.presentationReady && screen.isStageInitialized()) {
            fun registerActor(id: String, actor: Actor, enabled: Boolean) {
                if (!enabled || actor.stage == null || actor.width <= 0f || actor.height <= 0f) return
                var parent: Actor? = actor
                while (parent != null) {
                    if (!parent.isVisible) return
                    parent = parent.parent
                }
                val stageCenter = actor.localToStageCoordinates(Vector2(actor.width * 0.5f, actor.height * 0.5f))
                val screenPt = screen.stage.stageToScreenCoordinates(stageCenter)
                val sx = kotlin.math.round(screenPt.x).toInt().coerceIn(0, (w - 1).coerceAtLeast(0))
                val sy = kotlin.math.round(screenPt.y).toInt().coerceIn(0, (h - 1).coerceAtLeast(0))
                uiButtons[id] = mapOf("x" to sx, "y" to sy)
            }
            if (current == null && screen.outGameShell.screensInitialized && screen.outGameShell.bridgeControlsInitialized) {
                val mainMenuActive = screen.appShell.currentRoute == OutGameRoute.MAIN_MENU && screen.mainMenuScreen.isVisible
                val lobbyActive = screen.startupPage == BootstrapScreen.StartupPage.SETUP && screen.skirmishLobbyScreen.isVisible
                val sandboxActive = screen.startupPage == BootstrapScreen.StartupPage.DEVELOPMENT && screen.testAndSandboxScreen.isVisible
                when {
                    screen.mapPickerScreen.isVisible -> {
                        for (da in screen.mapPickerScreen.drawnActions()) registerActor(da.actionId, da.actor, da.enabled)
                    }
                    mainMenuActive -> {
                        for (da in screen.mainMenuScreen.drawnActions()) {
                            if (da.button != "left") continue
                            registerActor(da.actionId, da.actor, da.enabled)
                        }
                    }
                    lobbyActive -> {
                        for (da in screen.skirmishLobbyScreen.drawnActions()) {
                            if (da.actionId == "start-match" || da.button != "left") continue
                            registerActor(da.actionId, da.actor, da.enabled)
                        }
                        registerActor(
                            "start-match",
                            screen.skirmishLobbyScreen.startMatchButton,
                            screen.skirmishLobbyScreen.startMatchButton.enabled && screen.launchCoordinator.canStartFromSkirmishLobby(),
                        )
                    }
                    sandboxActive -> {
                        for (da in screen.testAndSandboxScreen.drawnActions()) {
                            if (da.actionId == "start-match" || da.button != "left") continue
                            registerActor(da.actionId, da.actor, da.enabled)
                        }
                        registerActor(
                            "start-match",
                            screen.testAndSandboxScreen.primaryLaunchButton,
                            screen.testAndSandboxScreen.primaryLaunchButton.enabled,
                        )
                    }
                    screen.appShell.currentRoute == OutGameRoute.SETTINGS && screen.settingsScreen.isVisible -> {
                        for (da in screen.settingsScreen.drawnActions()) {
                            if (da.button != "left") continue
                            registerActor(da.actionId, da.actor, da.enabled)
                        }
                    }
                    else -> registerActor(
                        "start-match",
                        screen.outGameShell.startButton,
                        !screen.outGameShell.startButton.isDisabled && screen.launchCoordinator.canStartMatch(),
                    )
                }
            }
            screen.inGameScreen.registerAutomationButtons(::registerActor)
        }
        val inGameSnap = screen.inGameScreen.buildAutomationSnapshot(
            screen.presentationReady, screen.viewport, screen.battlefieldWidth, screen.battlefieldHeight,
        )
        val lobbyCanStart = screen.startupPage == BootstrapScreen.StartupPage.SETUP && screen.outGameShell.screensInitialized &&
            screen.skirmishLobbyScreen.isVisible &&
            screen.skirmishLobbyScreen.startMatchButton.enabled && screen.launchCoordinator.canStartFromSkirmishLobby()
        val legacyCanStart = screen.outGameShell.bridgeControlsInitialized && screen.outGameShell.startButton.isVisible &&
            !screen.outGameShell.startButton.isDisabled && screen.launchCoordinator.canStartMatch()
        return mapOf(
            "canStart" to (current == null && !screen.launchCoordinator.loading && (lobbyCanStart || legacyCanStart)),
            "sandboxMap" to screen.freeSandboxLobbyState.selectedMap.tmxPath?.fileName?.toString(),
            "importStatus" to screen.imports.status,
            "visualBusy" to (screen.visualState?.busy == true),
            "loading" to screen.launchCoordinator.loading,
            "hasSession" to inGameSnap["hasSession"],
            "loadError" to screen.launchCoordinator.loadError,
            "startupNotice" to (if (screen.outGameShell.bridgeControlsInitialized) screen.outGameShell.startupStatus.text.toString().takeIf { it.isNotEmpty() } else null),
            "stepIndex" to inGameSnap["stepIndex"],
            "rate" to inGameSnap["rate"],
            "actualMultiplier" to inGameSnap["actualMultiplier"],
            "pendingSteps" to inGameSnap["pendingSteps"],
            "selectedCount" to inGameSnap["selectedCount"],
            "p1AliveCount" to inGameSnap["p1AliveCount"],
            "keyF3" to Input.Keys.F3,
            "keyF5" to Input.Keys.F5,
            "keyF9" to Input.Keys.F9,
            "keyH" to Input.Keys.H,
            "debugLayer" to inGameSnap["debugLayer"],
            "visualAssets" to inGameSnap["visualAssets"],
            "camera" to inGameSnap["camera"],
            "settlementPhase" to inGameSnap["settlementPhase"],
            "surrenderConfirmOpen" to inGameSnap["surrenderConfirmOpen"],
            "commandConsoleOpen" to inGameSnap["commandConsoleOpen"],
            "effectiveDeveloperMode" to inGameSnap["effectiveDeveloperMode"],
            "messageFeedCount" to inGameSnap["messageFeedCount"],
            "worldToScreen" to inGameSnap["worldToScreen"],
            "uiButtons" to uiButtons,
            "p1Entities" to inGameSnap["p1Entities"],
            "passableLandAnchors" to inGameSnap["passableLandAnchors"],
        )
    }

    fun releasePresentation() {
        if (!screen.presentationReady) return
        screen.cancelInput()
        screen.encyclopedia.close()
        screen.presentationReady = false
        Gdx.input.inputProcessor = null
        val closingGraphics = screen.inGameScreen.releaseGraphicsAndSoundsForPresentationDispose()
        closingGraphics?.let { screen.inGameScreen.session?.renderResources?.rememberOwnership(it) }
        val closingThemeRes = screen.themeController.detachPresentationResources()
        val closingControlIcons = screen.outGameControlIcons
        screen.outGameControlIcons = null
        val closingVisualPanel = screen.outGameShell.visualPanel
        val closingPackPanel = screen.outGameShell.packPanel
        val closingTestScenePanel = screen.outGameShell.testScenePanel
        val closingSkirmishMapPanel = screen.outGameShell.skirmishMapPanel
        screen.outGameShell.resetForPresentationDispose()
        listOf<() -> Unit>(
            { closingGraphics?.close() },
            { closingThemeRes.commandIcons?.close() },
            { closingControlIcons?.close() },
            { if (screen.outGameShell.screensInitialized) screen.outGameShell.dynamicMapBackdrop.close() },
            { if (screen.outGameShell.screensInitialized) screen.mainMenuScreen.close() },
            { if (screen.outGameShell.screensInitialized) screen.mapPickerScreen.close() },
            { if (screen.outGameShell.screensInitialized) screen.skirmishLobbyScreen.close() },
            { if (screen.outGameShell.screensInitialized) screen.testAndSandboxScreen.close() },
            { if (screen.outGameShell.screensInitialized) screen.matchLoadingScreen.close() },
            { if (screen.outGameShell.screensInitialized) screen.settingsScreen.close() },
            { closingVisualPanel?.close() },
            { closingPackPanel?.close() },
            { closingTestScenePanel?.close() },
            { closingSkirmishMapPanel?.close() },
            { screen.stage.dispose() },
            {
                if (screen.isSkinInitialized() && screen.skin.has("default-font", BitmapFont::class.java)) {
                    screen.skin.remove("default-font", BitmapFont::class.java)
                }
                screen.skin.dispose()
            },
            { closingThemeRes.fontSet?.close() },
            { closingThemeRes.fallbackFont?.dispose() },
            { screen.shapes.dispose() },
            { screen.batch.dispose() },
        ).forEach { cleanup ->
            try {
                cleanup()
            } catch (failure: Exception) {
                screen.clientEvidence.recordFailure("cleanup-error", failure)
                Gdx.app.error("p001-presentation", "Cleanup failed", failure)
            }
        }
        screen.clientEvidence.record("presentation-released") { emptyMap() }
    }
}
