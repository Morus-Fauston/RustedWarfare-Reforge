package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.overlay.OrderRippleKind
import com.rustedwarfare.reforge.client.session.MatchPlayerColors
import com.rustedwarfare.reforge.client.session.seekReplayTo
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.MatchTimelineMetric
import com.rustedwarfare.reforge.core.sim.Position
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("gl-visual")
class EngP041006PolishAndColorblindVisualCaptureTest {
    private fun repoRoot(): Path = sequenceOf(Paths.get(""), Paths.get(".."), Paths.get("../.."))
        .map { it.toAbsolutePath().normalize() }
        .first {
            Files.isRegularFile(
                it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json"),
            )
        }

    private fun savePng(target: Path, width: Int, height: Int) {
        Files.createDirectories(target.parent)
        val pixmap = Pixmap.createFromFrameBuffer(0, 0, width, height)
        val png = PixmapIO.PNG(width * height * 2)
        try {
            png.setFlipY(true)
            png.setCompression(Deflater.BEST_SPEED)
            png.write(FileHandle(target.toFile()), pixmap)
        } finally {
            png.dispose()
            pixmap.dispose()
        }
    }

    @Test
    fun capturesRipplesLobbyAiSwapFoldedPathsAndColorblindPalette() {
        val root = repoRoot()
        val captureDir = System.getenv("RTS_P041_006_CAPTURE_DIR")?.let { Paths.get(it) }
            ?: Files.createTempDirectory("p041-006-visual-")
        val source = System.getenv("RTS_ORIGINAL_ASSETS")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        val core = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val savedLang = UiStrings.currentLanguage
        val savedCb = MatchPlayerColors.colorblindModeEnabled
        try {
            MatchPlayerColors.colorblindModeEnabled = false
            ResourceImagePackApplicationFixture().use { fixture ->
                val args = if (source == null) emptyArray() else arrayOf("--original-assets", source.toString())
                val settings = PcVisualAssetSettings(fixture.store, fixture.cache, root, WindowsLaunchOptions.parse(args, root))
                val store = UserSettingsStore(fixture.root.resolve("settings.json"))
                store.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        colorblindPalette = false,
                        inputControlMode = InputControlMode.FORCE_DESKTOP,
                        touchPresetChosen = true,
                        enabledResourcePacks = listOfNotNull(
                            source?.let { VisualAssetSource.ORIGINAL.resourcePackId },
                            UserSettings.BASE_RESOURCE_PACK_ID,
                        ),
                    )
                }
                val sounds = PlaybackSoundFactory {
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float) = 0L
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                }
                val screen = BootstrapScreen(
                    initialRoot = core,
                    touchControls = false,
                    visualSettings = settings,
                    soundFactory = sounds,
                    development = true,
                    initialContent = false,
                    openSetup = false,
                    userSettingsStore = store,
                    diagnosticsDirectory = fixture.root.resolve("diagnostics"),
                )

                val width = 1280
                val height = 720
                val cfg = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("ENG-P041-006 Visual Capture")
                    setWindowedMode(width, height)
                    setResizable(false)
                    useVsync(false)
                    setInitialVisible(false)
                }
                val failureRef = AtomicReference<Throwable?>(null)
                Lwjgl3Application(
                    object : ApplicationAdapter() {
                        private var step = 0
                        private var settleFrames = 0

                        override fun create() {
                            try {
                                screen.create()
                            } catch (t: Throwable) {
                                failureRef.set(t)
                                Gdx.app.exit()
                            }
                        }

                        override fun render() {
                            try {
                                screen.render()
                                settleFrames++
                                if (settleFrames > 2000) {
                                    failureRef.set(AssertionError("Visual capture timed out at step=$step err=${screen.launchCoordinator.loadError}"))
                                    Gdx.app.exit()
                                    return
                                }
                                if (screen.launchCoordinator.loading || screen.visualState?.busy == true) {
                                    Thread.sleep(8)
                                    return
                                }
                                when (step) {
                                    0 -> {
                                        if (settleFrames >= 4 && screen.presentationReady) {
                                            // Step 1: Skirmish Lobby with 4 seats & AI Seat 2 explicitly selected
                                            screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                                            val lobby = screen.skirmishLobbyScreen
                                            val map4p = OutGameMapCatalog.entries().firstOrNull { it.maxPlayers >= 4 }
                                            if (map4p != null) {
                                                lobby.applySelectedMap(map4p)
                                            }
                                            while (lobby.lobbyState.seats.size < 4) {
                                                lobby.lobbyState.addAiSeat()
                                            }
                                            lobby.slotTableView.syncRows(forceRebuild = true)
                                            lobby.slotTableView.selectSeatRowForTest(1)
                                            screen.outGameShell.invalidate()
                                            screen.updateHud()
                                            step = 1
                                            settleFrames = 0
                                        }
                                    }
                                    1 -> {
                                        if (settleFrames >= 3) {
                                            savePng(captureDir.resolve("02-lobby-ai-seat-selected-before.png"), width, height)
                                            // Click spawn pin 1 -> swaps AI seat 2 (spawn 2) with local host (spawn 1)
                                            val lobby = screen.skirmishLobbyScreen
                                            assertTrue(lobby.lobbyState.clickSpawnPointOnPreview(1))
                                            assertEquals(1, lobby.lobbyState.seats[1].spawnPoint)
                                            assertEquals(2, lobby.lobbyState.seats[0].spawnPoint)
                                            lobby.slotTableView.syncRows(forceRebuild = false)
                                            screen.outGameShell.invalidate()
                                            screen.updateHud()
                                            step = 2
                                            settleFrames = 0
                                        }
                                    }
                                    2 -> {
                                        if (settleFrames >= 3) {
                                            savePng(captureDir.resolve("03-lobby-ai-seat-swapped-after.png"), width, height)
                                            // Open Test & Sandbox (bare path inputs folded by default)
                                            screen.appShell.push(OutGameRoute.TEST_AND_SANDBOX)
                                            screen.testAndSandboxScreen.selectMode(TestSandboxMode.FREE_SANDBOX)
                                            screen.outGameShell.invalidate()
                                            screen.updateHud()
                                            step = 3
                                            settleFrames = 0
                                        }
                                    }
                                    3 -> {
                                        if (settleFrames >= 3) {
                                            savePng(captureDir.resolve("04-sandbox-paths-folded.png"), width, height)
                                            // Expand Test & Sandbox advanced path import drawer to verify unfolded state
                                            screen.testAndSandboxScreen.advancedPathImportExpanded = true
                                            screen.outGameShell.invalidate()
                                            screen.updateHud()
                                            step = 31
                                            settleFrames = 0
                                        }
                                    }
                                    31 -> {
                                        if (settleFrames >= 3) {
                                            savePng(captureDir.resolve("04b-sandbox-paths-expanded.png"), width, height)
                                            // Open Settings -> Resource Packs in default folded state first
                                            screen.appShell.push(OutGameRoute.SETTINGS)
                                            screen.settingsScreen.selectCategory(SettingsCategory.RESOURCE_PACKS)
                                            screen.settingsScreen.resourcePackManager.showPathImportBar = false
                                            screen.settingsScreen.refreshPackLists()
                                            screen.outGameShell.invalidate()
                                            screen.updateHud()
                                            step = 32
                                            settleFrames = 0
                                        }
                                    }
                                    32 -> {
                                        if (settleFrames >= 3) {
                                            savePng(captureDir.resolve("05a-settings-packs-paths-folded.png"), width, height)
                                            // Expand Settings -> Resource Packs advanced path import bar
                                            screen.settingsScreen.resourcePackManager.showPathImportBar = true
                                            screen.settingsScreen.refreshPackLists()
                                            screen.outGameShell.invalidate()
                                            screen.updateHud()
                                            step = 4
                                            settleFrames = 0
                                        }
                                    }
                                    4 -> {
                                        if (settleFrames >= 3) {
                                            savePng(captureDir.resolve("05b-settings-packs-paths-expanded.png"), width, height)
                                            // Switch to Settings -> Video, toggle Colorblind High-Contrast Palette ON
                                            screen.settingsScreen.selectCategory(SettingsCategory.VIDEO)
                                            MatchPlayerColors.colorblindModeEnabled = true
                                            store.update { it.copy(colorblindPalette = true) }
                                            screen.settingsScreen.syncControlsFromStore()
                                            screen.outGameShell.invalidate()
                                            screen.updateHud()
                                            step = 5
                                            settleFrames = 0
                                        }
                                    }
                                    5 -> {
                                        if (settleFrames >= 3) {
                                            savePng(captureDir.resolve("06-settings-video-colorblind-on.png"), width, height)
                                            // Launch 4-seat skirmish (keep colorblind OFF first for standard 4-color ripples, then ON for chart+battlefield)
                                            MatchPlayerColors.colorblindModeEnabled = false
                                            store.update { it.copy(colorblindPalette = false) }
                                            screen.appShell.handleBackKey(requireMainMenuExitConfirm = false)
                                            screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                                            val cfgLaunch = screen.skirmishLobbyScreen.lobbyState.buildLaunchConfig().copy(
                                                fogMode = SkirmishFogMode.NONE,
                                                randomSeed = 41006L,
                                            )
                                            screen.launchCoordinator.launchFromSkirmishLobby(cfgLaunch)
                                            step = 6
                                            settleFrames = 0
                                        }
                                    }
                                    6 -> {
                                        val active = screen.inGameScreen.session
                                        if (active != null && active.isOpen && !screen.launchCoordinator.loading && settleFrames >= 4) {
                                            // Advance match a bit so timeline samples exist for all 4 factions & produce a mobile unit
                                            val cc = active.observation.units.firstOrNull { it.alive && it.ownerPlayerId == active.localPlayerId }
                                            if (cc != null) {
                                                active.selectBox(
                                                    Position(cc.position.x - 24.0, cc.position.y - 24.0),
                                                    Position(cc.position.x + 24.0, cc.position.y + 24.0),
                                                )
                                                val prodId = active.actionMenu.production.firstOrNull()?.typeId
                                                if (prodId != null) {
                                                    active.produce(prodId)
                                                }
                                            }
                                            repeat(920) { active.tick() }
                                            val focus = active.observation.units.firstOrNull { it.alive && it.ownerPlayerId == active.localPlayerId }
                                            if (focus != null) {
                                                screen.inGameScreen.graphics?.projection?.centerBattlefieldOn(focus.position)
                                                // Push 4 distinct batched order ripples cleanly spaced around focus so all 4 colors appear simultaneously!
                                                val fx = focus.position.x
                                                val fy = focus.position.y
                                                active.emitOrderRipple(Position(fx - 120.0, fy - 45.0), OrderRippleKind.MOVE)
                                                active.emitOrderRipple(Position(fx + 120.0, fy - 45.0), OrderRippleKind.ATTACK_MOVE)
                                                active.emitOrderRipple(Position(fx - 120.0, fy + 70.0), OrderRippleKind.PATROL)
                                                active.emitOrderRipple(Position(fx + 120.0, fy + 70.0), OrderRippleKind.RALLY)
                                            }
                                            screen.inGameScreen.onHudDirty()
                                            screen.updateHud()
                                            step = 7
                                            settleFrames = 0
                                        }
                                    }
                                    7 -> {
                                        if (settleFrames >= 2) {
                                            savePng(captureDir.resolve("01-batched-four-color-ripples.png"), width, height)
                                            // Now toggle colorblind high-contrast palette ON live & switch to replay with 4D chart open!
                                            MatchPlayerColors.colorblindModeEnabled = true
                                            store.update { it.copy(colorblindPalette = true) }
                                            screen.inGameScreen.session?.let { s ->
                                                check(s.surrender() is ActionResult.Accepted)
                                                repeat(5) { if (!s.isMatchFinished) s.tick() }
                                                screen.watchCurrentMatchReplay()
                                            }
                                            step = 8
                                            settleFrames = 0
                                        }
                                    }
                                    8 -> {
                                        val replaySession = screen.inGameScreen.session
                                        if (replaySession != null && replaySession.isReplaySession && !screen.launchCoordinator.loading && settleFrames >= 5) {
                                            replaySession.seekReplayTo(900L)
                                            // Frame local player's island cleanly in the upper half of viewport above the chart
                                            val p1Unit = replaySession.observation.units.firstOrNull { it.alive && it.ownerPlayerId == "p1" }
                                                ?: replaySession.observation.units.firstOrNull { it.alive }
                                            if (p1Unit != null) {
                                                screen.inGameScreen.graphics?.projection?.centerBattlefieldOn(
                                                    Position(p1Unit.position.x, p1Unit.position.y + 150.0),
                                                )
                                            }
                                            screen.inGameScreen.stepClock.setPaused(true)
                                            screen.inGameScreen.replayChartOpen = true
                                            screen.inGameScreen.hudReplayChartOverlay.selectMetric(MatchTimelineMetric.ARMY_VALUE)
                                            screen.inGameScreen.hudReplayChartOverlay.setHoverSampleForTest(3)
                                            screen.inGameScreen.onHudDirty()
                                            screen.updateHud()
                                            step = 9
                                            settleFrames = 0
                                        }
                                    }
                                    9 -> {
                                        if (settleFrames >= 3) {
                                            savePng(captureDir.resolve("07-colorblind-battlefield-minimap-and-chart.png"), width, height)
                                            Gdx.app.exit()
                                        }
                                    }
                                }
                            } catch (t: Throwable) {
                                failureRef.set(t)
                                Gdx.app.exit()
                            }
                        }

                        override fun dispose() {
                            runCatching { screen.dispose() }
                        }
                    },
                    cfg,
                )
                failureRef.get()?.let { throw it }
                for (name in listOf(
                    "01-batched-four-color-ripples.png",
                    "02-lobby-ai-seat-selected-before.png",
                    "03-lobby-ai-seat-swapped-after.png",
                    "04-sandbox-paths-folded.png",
                    "04b-sandbox-paths-expanded.png",
                    "05a-settings-packs-paths-folded.png",
                    "05b-settings-packs-paths-expanded.png",
                    "06-settings-video-colorblind-on.png",
                    "07-colorblind-battlefield-minimap-and-chart.png",
                )) {
                    val file = captureDir.resolve(name)
                    assertTrue(Files.isRegularFile(file) && Files.size(file) > 10_000L, "Missing visual capture: $file")
                }
            }
        } finally {
            MatchPlayerColors.colorblindModeEnabled = savedCb
            UiStrings.currentLanguage = savedLang
        }
    }
}
