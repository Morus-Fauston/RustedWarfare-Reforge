package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.LiveHotspotProfiler
import com.rustedwarfare.reforge.client.hud.SettlementOverlayPhase
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.replay.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.replay.*
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("gl-visual")
class EngP041001ReplayManagerAndBarVisualCaptureTest {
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

    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        @Suppress("UNCHECKED_CAST")
        val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
        val coords = assertNotNull(uiButtons[actionId], "Missing '$actionId' in uiButtons: ${uiButtons.keys}")
        Gdx.input.inputProcessor.touchDown(coords.getValue("x"), coords.getValue("y"), 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(coords.getValue("x"), coords.getValue("y"), 0, Input.Buttons.LEFT)
    }

    private fun buildMultiWorldReplayTape(pack: ContentPackChoice): ReplayTape {
        val base = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.content.units))
            .copy(unitDefinitions = pack.content.units)
        val subWorlds = listOf(
            ScenarioSubWorld("surface", base.map, wakeOnEnter = false, displayName = "地表主区"),
            ScenarioSubWorld("bunker", base.map, wakeOnEnter = false, displayName = "地下掩体"),
        )
        val remappedUnits = base.units.mapIndexed { idx, u ->
            u.copy(worldId = if (idx == base.units.lastIndex) "bunker" else "surface")
        }
        val scene = base.copy(
            scenarioId = "mw-replay-visual",
            units = remappedUnits,
            subWorlds = subWorlds,
            defaultWorldId = "surface",
        )
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, pack.content.fingerprint, "map:surface_bunker.map")
        return OfflineSandboxHost(scene).use { host ->
            val rec = ReplayRecorder(host, id, interval = 14_400, seed = 2041L)
            for (s in 0L..120L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot().withEmbeddedScenario(scene)
        }
    }

    @Test
    fun capturesMainMenuLobbyReplayManagerSettlementWatchAndMultiWorldReplayBar() {
        val root = repoRoot()
        val captureDir = System.getenv("RTS_P041_001_CAPTURE_DIR")?.let { Paths.get(it) }
            ?: Files.createTempDirectory("p041-001-visual-")
        val source = System.getenv("RTS_ORIGINAL_ASSETS")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        val core = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val savedLang = UiStrings.currentLanguage
        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val args = if (source == null) emptyArray() else arrayOf("--original-assets", source.toString())
                val settings = PcVisualAssetSettings(fixture.store, fixture.cache, root, WindowsLaunchOptions.parse(args, root))
                val store = UserSettingsStore(fixture.root.resolve("settings.json"))
                store.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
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
                val diagDir = fixture.root.resolve("diagnostics")
                val screen = BootstrapScreen(
                    initialRoot = core,
                    touchControls = false,
                    visualSettings = settings,
                    soundFactory = sounds,
                    development = true,
                    initialContent = false,
                    openSetup = false,
                    userSettingsStore = store,
                    diagnosticsDirectory = diagDir,
                )
                val failure = AtomicReference<Throwable?>(null)
                val cfg = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("ENG-P041-001 Visual Gate")
                    setWindowedMode(1280, 720)
                    setResizable(false)
                    setInitialVisible(false)
                    useVsync(false)
                    disableAudio(true)
                }
                val app = object : ApplicationAdapter() {
                    var phase = 0
                    var frames = 0
                    var done = false
                    lateinit var mwTape: ReplayTape

                    override fun create() {
                        screen.create()
                        UiStrings.currentLanguage = UiLanguage.ZH
                    }

                    override fun resize(width: Int, height: Int) = screen.resize(width, height)

                    private fun shot(name: String) {
                        repeat(3) { screen.render() }
                        savePng(captureDir.resolve("$name.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                    }

                    override fun render() {
                        try {
                            screen.render()
                            check(++frames < 2400) { "Timeout in phase=$phase err=${screen.launchCoordinator.loadError}" }
                            if (screen.launchCoordinator.loading) {
                                Thread.sleep(8)
                                return
                            }
                            when (phase) {
                                0 -> {
                                    if (frames < 5) return
                                    // The archive remains in the lobby, not in the primary menu.
                                    val menuActions = screen.mainMenuScreen.drawnActions().map { it.actionId }
                                    assertEquals(listOf("skirmish-setup", "main-menu-encyclopedia",
                                        "main-menu-sandbox", "main-menu-settings", "main-menu-quit"), menuActions)
                                    shot("01-main-menu-5-lines-1280x720")

                                    // 2) Skirmish Lobby with Replays & Load Match side-by-side
                                    screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                                    screen.render()
                                    shot("02-skirmish-lobby-topbar-1280x720")

                                    // Seed archive with compatible, locked+cam, version-mismatch, and corrupt entries
                                    val pack = com.rustedwarfare.reforge.client.save.builtInSavePack()
                                    mwTape = buildMultiWorldReplayTape(pack)
                                    val archive = screen.replayControls.archive()
                                    val okPath = archive.storeDirect(mwTape)
                                    val keptPath = archive.rename(okPath, "双子图演示录像")
                                    archive.setLocked(keptPath, true)
                                    Files.write(ReplayArchive.sidecarCamPath(keptPath), """{"formatVersion":1,"keyframes":[]}""".toByteArray())
                                    val p = LiveHotspotProfiler().apply { resetMatch("auto", 10, 10, null, null, null) }
                                    archive.store(p, mwTape)
                                    val badVer = OfflineSandboxHost(ScenarioCatalog.crossSea.buildScenario(pack.content.units)).use { h ->
                                        val r = ReplayRecorder(h, ReplayIdentity("v0.9.0", pack.content.fingerprint, "scene:cross-sea-3v3"))
                                        h.advance(Step(0, 1.0, "sim-tick"), false)
                                        r.committed()
                                        r.snapshot()
                                    }
                                    Files.write(archive.root.resolve("legacy-old-version.rwrereplay"), badVer.encode())
                                    Files.write(archive.root.resolve("truncated-file.rwrereplay"), byteArrayOf(1, 2, 3, 4))

                                    // 3) Open Lobby Replay Manager panel
                                    clickUiButton(screen, "lobby-replays")
                                    check(screen.replayControls.open)
                                    shot("03-replay-manager-panel-1280x720")
                                    screen.replayControls.close()

                                    // Launch live skirmish match to verify Settlement "Watch Replay" button
                                    val lobby = screen.skirmishLobbyScreen
                                    val entry = OutGameMapCatalog.entries().first { it.maxPlayers >= 2 }
                                    screen.launchCoordinator.lobbyExplicitMapChosen = true
                                    lobby.applySelectedMap(entry)
                                    screen.launchCoordinator.launchFromSkirmishLobby(lobby.lobbyState.buildLaunchConfig().copy(randomSeed = 99L))
                                }
                                1 -> {
                                    val live = checkNotNull(screen.activeMatchSession)
                                    repeat(15) { live.tick() }
                                    check(live.surrender() is ActionResult.Accepted)
                                    repeat(5) { if (!live.isMatchFinished) live.tick() }
                                    screen.inGameScreen.settlementOverlay.stepAndObserve(live, 0f)
                                    screen.inGameScreen.settlementOverlay.forcePhaseForAutomation(SettlementOverlayPhase.EXPANDED)
                                    screen.render()
                                    val actions = screen.inGameScreen.settlementOverlay.drawnActions().map { it.actionId }
                                    assertTrue("settlement-watch-replay" in actions, "Missing watch replay button: $actions")
                                    // 4) Settlement overlay with "回放本局" button
                                    shot("04-settlement-watch-replay-1280x720")

                                    // Click "回放本局" -> transitions straight into replay playback!
                                    clickUiButton(screen, "settlement-watch-replay")
                                }
                                2 -> {
                                    val replaySession = checkNotNull(screen.activeMatchSession)
                                    check(replaySession.isReplaySession)
                                    screen.inGameScreen.selectReplaySpeed(ReplaySpeed.HALF)
                                    screen.render()
                                    shot("05-direct-replay-bar-half-speed-1280x720")

                                    // Now launch multi-world replay to verify zero overlap between Replay Bar & SubWorld Switch Bar
                                    screen.launchCoordinator.replayCurrentMatch(mwTape)
                                }
                                3 -> {
                                    val mwSession = checkNotNull(screen.activeMatchSession)
                                    check(mwSession.isReplaySession && mwSession.isMultiWorld)
                                    mwSession.seekReplayTo(60L)
                                    screen.inGameScreen.selectReplaySpeed(ReplaySpeed.DOUBLE)
                                    screen.render()
                                    // 5) Multi-world replay bar + SubWorld switch bar + perspective switcher
                                    shot("06-multiworld-replay-bar-1280x720")
                                    done = true
                                    Gdx.app.exit()
                                }
                            }
                            phase++
                            frames = 0
                        } catch (e: Throwable) {
                            failure.set(e)
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() = screen.dispose()
                }
                Lwjgl3Application(app, cfg)
                failure.get()?.let { throw it }
                assertTrue(app.done)
            }
        } finally {
            UiStrings.currentLanguage = savedLang
        }
    }
}
