package com.rustedwarfare.reforge.pc

import org.junit.jupiter.api.Tag

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.core.sim.Position
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.overlay.*

/**
 * Real-OpenGL verification & `1920×1080` visual capture for `ENG-P024-009` (`v0.8.8`):
 * 1. Clean Skirmish Lobby with one-click all-AI Spectator mode (4 AI FFA, no `.tmx` clutter, no `踢出`).
 * 2. All-AI Spectator match in real-time full-map no-fog (`8×` rate, perspective bar, collapsible economy/forces
 *    scoreboard, read-only unit inspection card, dark-trough always-on health bars & 0-frame order ripple).
 * 3. Hot-switched Seat 1 authorized fog perspective (visible fog mask + highlighted seat `1` pill).
 * 4. Android touch mode (virtual joystick + 3 pinned empty touch group slots + no desktop hotkey badges).
 * 5. Android external KB/Mouse hot-swap (zero touch controls, hidden joystick/empty slots, restored desktop hotkeys).
 */
@Tag("gl-visual")
class EngP024009GlSpectatorAndFeelCaptureTest {

    private fun saveCurrentFramebufferPng(target: Path, width: Int, height: Int) {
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

    @Suppress("UNCHECKED_CAST")
    private fun uiButtons(bootstrap: BootstrapScreen): Map<String, Map<String, Any?>> =
        bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>

    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        val buttons = uiButtons(bootstrap)
        val coords = assertNotNull(buttons[actionId], "Missing '$actionId' in uiButtons: ${buttons.keys}")
        val sx = (coords.getValue("x") as Number).toInt()
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }

    private fun runGlHost(
        winW: Int,
        winH: Int,
        bootstrap: BootstrapScreen,
        onCreateExtra: (BootstrapScreen) -> Unit = {},
        onFrame: (frameNo: Int, bootstrap: BootstrapScreen) -> Boolean,
    ) {
        val failure = AtomicReference<Throwable?>(null)
        val config = Lwjgl3ApplicationConfiguration().apply {
            setTitle("ENG-P024-009 Real-GL Capture")
            setWindowedMode(winW, winH)
            setResizable(false)
            setInitialVisible(false)
            useVsync(false)
            setForegroundFPS(60)
            disableAudio(true)
        }
        Lwjgl3Application(
            object : ApplicationAdapter() {
                private var frameCount = 0
                override fun create() {
                    try {
                        bootstrap.create()
                        onCreateExtra(bootstrap)
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                        Gdx.app.exit()
                    }
                }

                override fun resize(width: Int, height: Int) {
                    try {
                        bootstrap.resize(width, height)
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                        Gdx.app.exit()
                    }
                }

                override fun render() {
                    try {
                        bootstrap.render()
                        frameCount++
                        if (onFrame(frameCount, bootstrap)) {
                            Gdx.app.exit()
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                        Gdx.app.exit()
                    }
                }

                override fun dispose() {
                    try {
                        bootstrap.dispose()
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    }
                }
            },
            config,
        )
        failure.get()?.let { throw it }
    }

    @Test
    fun realGlSpectatorLobbyPerspectiveFogFeelAndAndroidKbMouseCapture() {
        val captureDir = (System.getProperty("eng.p024.009.capture.dir") ?: System.getenv("ENG_P024_009_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = if (captureDir != null) 1920 else 1280
        val winH = if (captureDir != null) 1080 else 720
        val savedLang = UiStrings.currentLanguage

        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
                val steamTmx = steamRoot.resolve("assets/maps/skirmish/[z;p10]Two Sides Remake (10p).tmx")
                val hasSteam = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) && Files.isRegularFile(steamTmx)

                val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
                    .map { it.toAbsolutePath().normalize() }
                    .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }
                val reforgeCoreRoot = repoRoot.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")

                val launchArgs = if (hasSteam) arrayOf("--original-assets", steamRoot.toString()) else emptyArray()
                val options = WindowsLaunchOptions.parse(launchArgs, repoRoot)
                val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
                val visualIdentitySummary = if (hasSteam) {
                    val prep = backend.prepare(backend.initialSelection)
                    "ORIGINAL(${prep.profileId}, identity=${prep.identity})"
                } else {
                    "PLACEHOLDER(built-in)"
                }
                val chosenTmx = if (hasSteam) steamTmx else TilesetAtlasResolver.builtInSkirmishMaps().first().path
                val manifestLines = mutableListOf(
                    "resolution=${winW}x${winH}",
                    "visualPack=$visualIdentitySummary",
                    "tmx=${chosenTmx.fileName}",
                )
                val noopSoundFactory = PlaybackSoundFactory {
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float): Long = 1L
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                }
                val resPacks = if (hasSteam) {
                    listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                } else {
                    listOf(UserSettings.BASE_RESOURCE_PACK_ID)
                }

                // Phase 1: Lobby Spectator + All-AI Match Full-Map vs Seat 1 Fog
                val settingsStore1 = UserSettingsStore(fixture.root.resolve("user-settings-spec.json"))
                settingsStore1.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        healthBarDisplayMode = HealthBarDisplayMode.ALWAYS,
                        inputControlMode = InputControlMode.AUTO,
                        enabledResourcePacks = resPacks,
                    )
                }
                val spectatorBootstrap = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = true,
                    initialContent = false,
                    openSetup = true,
                    initialSkirmishMap = chosenTmx,
                    userSettingsStore = settingsStore1,
                )

                var phase1Step = 0
                var steadyCountdown = 0
                var waitMatchReadyFrames = 0
                runGlHost(
                    winW = winW,
                    winH = winH,
                    bootstrap = spectatorBootstrap,
                    onCreateExtra = { bs ->
                        bs.setLanguage(UiLanguage.ZH, persist = false)
                        bs.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                    },
                ) { frameCount, bs ->
                    when (phase1Step) {
                        0 -> {
                            val status = bs.automationStatus()
                            if (status["visualBusy"] == true) return@runGlHost false
                            if (frameCount >= 4 && status["canStart"] == true) {
                                clickUiButton(bs, "lobby-spectator-toggle")
                                clickUiButton(bs, "lobby-add-seat")
                                clickUiButton(bs, "lobby-add-seat")
                                clickUiButton(bs, "lobby-ffa")
                                phase1Step = 1
                                steadyCountdown = 3
                            }
                            false
                        }
                        1 -> {
                            steadyCountdown--
                            if (steadyCountdown <= 0) {
                                val buttons = uiButtons(bs)
                                assertTrue("lobby-spectator-toggle" in buttons)
                                assertFalse("lobby-tmx-input" in buttons, "External .tmx input must not clutter lobby")
                                assertEquals(4, bs.skirmishLobbyState.seats.size)
                                assertTrue(bs.skirmishLobbyState.spectatorMode)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("01-lobby-spectator-clean-setup.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "01-lobby-spectator-clean-setup.png | 4-seat all-AI FFA lobby, no tmx clutter, no kick jargon"
                                }
                                clickUiButton(bs, "start-match")
                                phase1Step = 2
                            }
                            false
                        }
                        2 -> {
                            waitMatchReadyFrames++
                            val sess = bs.activeMatchSession
                            if (sess != null && sess.isOpen) {
                                assertTrue(sess.isAllAiSpectator, "Launched match must enter pure all-AI spectator mode")
                                repeat(180) { sess.tick(publishRenderFrame = false) }
                                sess.flushPendingRenderFrame()
                                val p1Unit = sess.observation.units.firstOrNull { it.alive && it.ownerPlayerId == "p1" }
                                    ?: sess.observation.units.first { it.alive }
                                sess.select(p1Unit.position)
                                bs.setCameraForAutomation(p1Unit.position.x, p1Unit.position.y, 1.35)
                                steadyCountdown = 3
                                phase1Step = 3
                            } else if (waitMatchReadyFrames > 600) {
                                error("Timed out waiting for all-AI spectator match to load")
                            }
                            false
                        }
                        3 -> {
                            steadyCountdown--
                            if (steadyCountdown <= 0) {
                                val sess = requireNotNull(bs.activeMatchSession)
                                clickUiButton(bs, "set-speed:8")
                                assertNull(sess.spectatorViewPlayerId)
                                assertEquals(4, sess.spectatorScoreboard.size)
                                val p1Unit = sess.observation.units.firstOrNull { it.alive && it.ownerPlayerId == "p1" }
                                    ?: sess.observation.units.first { it.alive }
                                sess.emitOrderRipple(Position(p1Unit.position.x + 68.0, p1Unit.position.y + 26.0), OrderRippleKind.MOVE)
                                sess.emitOrderRipple(Position(p1Unit.position.x - 56.0, p1Unit.position.y + 40.0), OrderRippleKind.ATTACK_MOVE)
                                bs.render()
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("02-spectator-full-map-scoreboard-healthbars-ripple.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "02-spectator-full-map-scoreboard-healthbars-ripple.png | full-map no-fog, 8x, perspective bar, scoreboard, healthbars, 0-frame ripples"
                                }
                                // Hot-switch to seat 1 fog perspective via hotkey `1`
                                assertTrue(Gdx.input.inputProcessor.keyDown(Input.Keys.NUM_1))
                                assertEquals("p1", sess.spectatorViewPlayerId)
                                steadyCountdown = 4
                                phase1Step = 4
                            }
                            false
                        }
                        4 -> {
                            steadyCountdown--
                            if (steadyCountdown <= 0) {
                                val sess = requireNotNull(bs.activeMatchSession)
                                assertEquals("p1", sess.spectatorViewPlayerId)
                                assertNotNull(sess.observation.vision, "Seat 1 perspective must enforce fog-of-war vision")
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("03-spectator-seat1-fog-perspective.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "03-spectator-seat1-fog-perspective.png | seat 1 fog perspective active via key 1"
                                }
                                true
                            } else {
                                false
                            }
                        }
                        else -> true
                    }
                }

                // Phase 2: Android Touch Mode vs External Keyboard/Mouse Hot-Swap (zero touch controls)
                val settingsStore2 = UserSettingsStore(fixture.root.resolve("user-settings-android.json"))
                settingsStore2.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        touchCameraJoystick = true,
                        inputControlMode = InputControlMode.AUTO,
                        healthBarDisplayMode = HealthBarDisplayMode.ON_DEMAND,
                        enabledResourcePacks = resPacks,
                    )
                }
                val androidSimBootstrap = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = true,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = true,
                    initialContent = false,
                    openSetup = true,
                    initialSkirmishMap = chosenTmx,
                    userSettingsStore = settingsStore2,
                    isAndroidPlatform = true,
                )

                var phase2Step = 0
                var waitFrames2 = 0
                var settle2 = 0
                runGlHost(
                    winW = winW,
                    winH = winH,
                    bootstrap = androidSimBootstrap,
                    onCreateExtra = { bs ->
                        bs.setLanguage(UiLanguage.ZH, persist = false)
                        bs.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                    },
                ) { frameCount, bs ->
                    when (phase2Step) {
                        0 -> {
                            val status = bs.automationStatus()
                            if (status["visualBusy"] == true) return@runGlHost false
                            if (frameCount >= 4 && status["canStart"] == true) {
                                assertTrue(bs.isAndroidPlatform)
                                assertTrue(bs.effectiveTouchControls)
                                clickUiButton(bs, "start-match")
                                phase2Step = 1
                            }
                            false
                        }
                        1 -> {
                            waitFrames2++
                            val sess = bs.activeMatchSession
                            if (sess != null && sess.isOpen) {
                                val ownCc = sess.observation.units.firstOrNull { it.alive && it.ownerPlayerId == sess.localPlayerId }
                                if (ownCc != null) {
                                    sess.select(ownCc.position)
                                    bs.setCameraForAutomation(ownCc.position.x, ownCc.position.y, 1.35)
                                }
                                settle2 = 5
                                phase2Step = 2
                            } else if (waitFrames2 > 600) {
                                error("Timed out waiting for Android-sim match to load")
                            }
                            false
                        }
                        2 -> {
                            settle2--
                            if (settle2 <= 0) {
                                assertTrue(bs.effectiveTouchControls)
                                val touchButtons = uiButtons(bs)
                                assertTrue("group:1" in touchButtons, "Touch mode must show pinned empty group slot 1: ${touchButtons.keys}")
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("04-android-touch-mode-controls.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "04-android-touch-mode-controls.png | Android touch mode with joystick + 3 pinned empty group slots"
                                }
                                // Hot-attach external mouse/keyboard -> 100% hide touch controls & restore desktop UX
                                bs.setExternalPointerOrKeyboardConnected(true)
                                assertFalse(bs.effectiveTouchControls)
                                settle2 = 5
                                phase2Step = 3
                            }
                            false
                        }
                        3 -> {
                            settle2--
                            if (settle2 <= 0) {
                                assertFalse(bs.effectiveTouchControls)
                                val desktopButtons = uiButtons(bs)
                                assertFalse("group:1" in desktopButtons, "KB/Mouse mode must hide pinned empty touch group slots: ${desktopButtons.keys}")
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("05-android-external-kbmouse-zero-touch-ui.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "05-android-external-kbmouse-zero-touch-ui.png | Android external KB/Mouse hot-swap: zero touch controls, desktop hotkeys restored"
                                }
                                // Verify steady-state HUD zero-rebuild gate
                                bs.resetHudPerfCounters()
                                repeat(12) { bs.render() }
                                val perf = bs.hudPerfCounters()
                                assertEquals(
                                    0L,
                                    perf["hudLayoutRecomputes"] ?: 0L,
                                    "Steady-state HUD must perform zero layout recomputes across idle render frames: $perf",
                                )
                                true
                            } else {
                                false
                            }
                        }
                        else -> true
                    }
                }

                if (captureDir != null) {
                    Files.createDirectories(captureDir)
                    Files.writeString(
                        captureDir.resolve("capture-manifest.txt"),
                        manifestLines.joinToString("\n") + "\n",
                        StandardCharsets.UTF_8,
                    )
                }
            }
        } finally {
            UiStrings.currentLanguage = savedLang
        }
    }
}
