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
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.replay.*
import com.rustedwarfare.reforge.client.session.seekReplayTo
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
import kotlin.test.assertTrue

@Tag("gl-visual")
class EngP041003DirectorAndCinemaVisualCaptureTest {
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
    fun capturesDirectorDrawerCinemaWithMapTextAndCleanEmptyFrameWithRestoreCorner() {
        val root = repoRoot()
        val captureDir = System.getenv("RTS_P041_003_CAPTURE_DIR")?.let { Paths.get(it) }
            ?: Files.createTempDirectory("p041-003-visual-")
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
                    development = false,
                    initialContent = false,
                    openSetup = false,
                    userSettingsStore = store,
                    diagnosticsDirectory = diagDir,
                )
                val failure = AtomicReference<Throwable?>(null)
                val cfg = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("ENG-P041-003 Visual Gate")
                    setWindowedMode(1280, 720)
                    setResizable(false)
                    setInitialVisible(false)
                    useVsync(false)
                    disableAudio(true)
                }
                val app = object : ApplicationAdapter() {
                    var phase = 0
                    var frames = 0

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
                                    if (frames < 4) return
                                    // Launch official sample map dual_front_transfer.map (which spawns WorldText + ScreenText + Objectives on step 0!)
                                    screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                                    val lobby = screen.skirmishLobbyScreen
                                    val entry = OutGameMapCatalog.entries(MapPickerFilter.ALL).first {
                                        it.id.contains("dual_front_transfer", ignoreCase = true) ||
                                            it.slug.contains("dual_front_transfer", ignoreCase = true)
                                    }
                                    screen.launchCoordinator.lobbyExplicitMapChosen = true
                                    lobby.applySelectedMap(entry)
                                    screen.launchCoordinator.launchFromSkirmishLobby(lobby.lobbyState.buildLaunchConfig().copy(randomSeed = 31L))
                                    phase = 1
                                }
                                1 -> {
                                    val live = screen.activeMatchSession ?: return
                                    // Advance 40 steps so step-0 scripted WorldText + ScreenText + Objective banners are live, then enter replay!
                                    repeat(40) { live.tick() }
                                    val rawTape = checkNotNull(live.recorder?.snapshot())
                                    val tape = rawTape.withEmbeddedScenario(live.scenario)
                                    val replayFile = screen.replayControls.archive().storeDirect(tape)
                                    val wid = live.activeWorldId
                                    val camTrack = ReplayDirectorTrack(
                                        replayFingerprint = tape.identity.contentHash,
                                        keyframes = listOf(
                                            DirectorKeyframe(0L, wid, 340.0, 260.0, 0.95, DirectorTransitionMode.SPLINE),
                                            DirectorKeyframe(20L, wid, 480.0, 260.0, 0.95, DirectorTransitionMode.CUT),
                                            DirectorKeyframe(35L, wid, 640.0, 320.0, 1.15, DirectorTransitionMode.HOLD),
                                        ),
                                    )
                                    ReplayDirectorTrack.saveSidecar(replayFile, camTrack)
                                    screen.launchCoordinator.leaveMatch()
                                    screen.launchCoordinator.replay(replayFile)
                                    phase = 2
                                }
                                2 -> {
                                    val rep = screen.activeMatchSession ?: return
                                    if (!rep.isReplaySession) return
                                    rep.seekReplayTo(20L)
                                    screen.inGameScreen.stepClock.setPaused(true)
                                    screen.inGameScreen.directorController.toggleDrawer()
                                    screen.inGameScreen.onHudDirty()
                                    // 1) Replay bar + expanded .cam.json director keyframe drawer
                                    shot("01-director-drawer-keyframes-1280x720")

                                    // 2) Cinema Mode ON with F3 debug enabled -> 100% hides ALL system HUD including debug overlay!
                                    screen.inGameScreen.toggleDebugLayer(screen.inputGeneration)
                                    screen.inGameScreen.toggleCinemaModeInternal()
                                    shot("02-cinema-mode-map-text-kept-1280x720")
                                    check(!screen.inGameScreen.hudOverlay.isVisible) { "hudOverlay must be hidden in Cinema Mode" }
                                    check(!screen.inGameScreen.minimapActor.isVisible) { "minimapActor must be hidden in Cinema Mode" }
                                    check(!screen.inGameScreen.hudReplayBar.isVisible) { "hudReplayBar must be hidden in Cinema Mode" }
                                    check(!screen.inGameScreen.hudReplayDirectorDrawer.isVisible) { "directorDrawer must be hidden in Cinema Mode" }
                                    check(!screen.inGameScreen.hudDebugOverlay.isVisible) { "hudDebugOverlay must be hidden in Cinema Mode even when F3 enabled" }

                                    // 3) Cinema Mode + Hide Map Text checked + top-right hover restore micro-pill revealed
                                    screen.inGameScreen.toggleCinemaHideMapTextInternal()
                                    screen.inGameScreen.hudCinemaRestoreCorner.setForceRevealedForTest(true)
                                    shot("03-cinema-mode-empty-frame-and-corner-pill-1280x720")

                                    // 4) Pressing ESC in Cinema Mode exits Cinema Mode cleanly without opening an invisible pause menu
                                    val handled = screen.stage.root.stage?.let { true } ?: false
                                    check(handled)
                                    check(screen.inGameScreen.cinemaModeEnabled)
                                    screen.inGameScreen.shortcutRouter.host.let { h ->
                                        check(h.cinemaModeEnabled)
                                    }
                                    Gdx.input.inputProcessor?.keyDown(com.badlogic.gdx.Input.Keys.ESCAPE)
                                    repeat(2) { screen.render() }
                                    check(!screen.inGameScreen.cinemaModeEnabled) { "ESC must exit Cinema Mode" }
                                    check(!screen.inGameScreen.hudMenuOpen) { "ESC exiting Cinema Mode must NOT open invisible pause menu" }
                                    check(screen.inGameScreen.hudOverlay.isVisible) { "HUD must restore after ESC exits Cinema Mode" }
                                    Gdx.app.exit()
                                }
                            }
                        } catch (t: Throwable) {
                            failure.set(t)
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() = screen.dispose()
                }
                Lwjgl3Application(app, cfg)
                failure.get()?.let { throw it }
            }
            for (name in listOf(
                "01-director-drawer-keyframes-1280x720.png",
                "02-cinema-mode-map-text-kept-1280x720.png",
                "03-cinema-mode-empty-frame-and-corner-pill-1280x720.png",
            )) {
                assertTrue(Files.size(captureDir.resolve(name)) > 4_096L, "Missing or tiny capture $name")
            }
            assertEquals(3, Files.list(captureDir).use { it.count() })
        } finally {
            UiStrings.currentLanguage = savedLang
        }
    }
}
