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
import org.junit.jupiter.api.Tag
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Real-OpenGL visual verification & screenshot capture for `UI-P006-005` (`GOV-09` mandatory visual gate):
 * 1. `01_touch_overlap_stress_joystick_groups_feed_classic.png`: `FORCE_TOUCH` + `CLASSIC` preset +
 *    virtual camera joystick ON + 5 filled control groups (auto-expanding dashed empty slot `6`) +
 *    message feed with `36×36` history button + left classic zoom slider + `队列` capsule +
 *    multi-unit selection with `36 ref` type chips + `40×40` production queue slots.
 * 2. `02_touch_message_history_and_f3h.png`: `FORCE_TOUCH` dev mode showing `F3` debug overlay with
 *    `[H]` hotspots toggled ON (`28 ref` sub-layer hit row) and expanded message history panel +
 *    orange `×` toggle button with zero overlap.
 * 3. `03_touch_dev_console_and_f3h.png`: `FORCE_TOUCH` dev mode showing `36 ref` top system bar
 *    (`调试` + `指令台` active), `F3+H` overlay, and touch sandbox console with `执行` & `×` (live
 *    message feed cleanly suppressed while console is open).
 * 4. `04_touch_10seat_spectator_bar.png`: `FORCE_TOUCH` 10-seat all-AI spectator match showing
 *    horizontally scrollable 10-seat top perspective bar + enlarged touch scoreboard (no clipping).
 * 5. `05_desktop_hidden_control.png`: `FORCE_DESKTOP` control confirming 100% hiding of touch
 *    message history toggle, touch `指令台`/`全军`/`基地`/`×`, and preservation of compact desktop HUD.
 */
@Tag("gl-visual")
class UiP006005GlOverlapSpectatorConsoleVisualCaptureTest {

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

    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        @Suppress("UNCHECKED_CAST")
        val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
        val coords = assertNotNull(uiButtons[actionId], "Missing '$actionId' in uiButtons: ${uiButtons.keys}")
        val sx = coords.getValue("x")
        val sy = coords.getValue("y")
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }

    @Test
    fun realGlOverlapStressDevConsoleF3HSpectatorAndDesktopHiddenVisualCapture() {
        val captureDir = (System.getProperty("ui.p006.005.capture.dir") ?: System.getenv("UI_P006_005_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = 1280
        val winH = 720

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
            val noopSoundFactory = PlaybackSoundFactory {
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long = 1L
                    override fun stop() = Unit
                    override fun close() = Unit
                }
            }
            val manifestLines = ArrayList<String>()

            // --- Part A: Human match (Overlap stress + Dev Console & F3[H] & Message History + Desktop Control) ---
            run {
                val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings-a.json"))
                settingsStore.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        inputControlMode = InputControlMode.FORCE_TOUCH,
                        touchControlPreset = TouchControlPreset.CLASSIC,
                        touchPresetChosen = true,
                        touchCameraJoystick = true,
                        touchZoomSliderEnabled = true,
                        enabledResourcePacks = if (hasSteam) {
                            listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                        } else {
                            listOf(UserSettings.BASE_RESOURCE_PACK_ID)
                        },
                    )
                }
                val bootstrap = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = true,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    initialSkirmishMap = chosenTmx,
                    userSettingsStore = settingsStore,
                )
                val failure = AtomicReference<Throwable?>(null)
                val savedLang = UiStrings.currentLanguage
                val config = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("UI-P006-005 Real-GL Part A")
                    setWindowedMode(winW, winH)
                    setInitialVisible(false)
                    setResizable(false)
                    disableAudio(true)
                    useVsync(false)
                }

                Lwjgl3Application(
                    object : ApplicationAdapter() {
                        private var phase = 0
                        private var waitFrames = 0
                        private var loadStartedNanos = 0L

                        private fun captureIfEnabled(fileName: String, note: String) {
                            if (captureDir != null) {
                                val fbW = Gdx.graphics.backBufferWidth
                                val fbH = Gdx.graphics.backBufferHeight
                                saveCurrentFramebufferPng(captureDir.resolve(fileName), fbW, fbH)
                                manifestLines += "$fileName | ${fbW}x${fbH} | $note"
                            }
                        }

                        override fun create() { bootstrap.create() }
                        override fun resize(width: Int, height: Int) { bootstrap.resize(width, height) }

                        override fun render() {
                            try {
                                bootstrap.render()
                                val st = bootstrap.automationStatus()
                                when (phase) {
                                    0 -> {
                                        if (++waitFrames >= 4 && st["canStart"] == true) {
                                            clickUiButton(bootstrap, "start-match")
                                            loadStartedNanos = System.nanoTime()
                                            phase = 1
                                            waitFrames = 0
                                        }
                                    }
                                    1 -> {
                                        if (st["hasSession"] == true && st["loading"] == false) {
                                            if (++waitFrames >= 12) {
                                                val session = checkNotNull(bootstrap.activeMatchSession)
                                                val p1Units = session.observation.units.filter { it.alive && it.ownerPlayerId == session.localPlayerId }
                                                val cc = p1Units.firstOrNull { it.typeId == "commandCenter" } ?: p1Units.first()
                                                bootstrap.setCameraForAutomation(cc.position.x, cc.position.y, 1.0)
                                                // Fill groups 1..5 so dynamic dashed slot 6 appears
                                                session.select(cc.position)
                                                for (g in 1..5) {
                                                    session.saveGroup(g)
                                                }
                                                // Queue 3 builders so 40×40 queue slots appear on sidebar
                                                repeat(3) { session.produce("builder") }
                                                // Push 6 messages so live feed + 36×36 history toggle button appear cleanly
                                                for (i in 1..6) {
                                                    bootstrap.pushMessageFeedForAutomation("测试战术消息 #$i 生产队列已更新", cc.position)
                                                }
                                                // Add other own units so multi-type chips (36h) + queue + left slider/capsule all display together
                                                p1Units.forEachIndexed { idx, u ->
                                                    session.select(u.position, if (idx == 0) SelectionMode.REPLACE else SelectionMode.ADD)
                                                }
                                                phase = 2
                                                waitFrames = 0
                                            }
                                        } else if (System.nanoTime() - loadStartedNanos > 60_000_000_000L) {
                                            throw AssertionError("Timed out loading Part A match")
                                        }
                                    }
                                    2 -> {
                                        if (++waitFrames >= 10) {
                                            @Suppress("UNCHECKED_CAST")
                                            val uiButtons = st["uiButtons"] as Map<String, Map<String, Int>>
                                            assertTrue("group:6" in uiButtons, "Auto-expanded empty slot 6 must be visible in uiButtons: ${uiButtons.keys}")
                                            assertTrue("message-feed-history-toggle" in uiButtons, "36×36 message history toggle must be visible")
                                            assertTrue("sandbox-console-toggle" in uiButtons, "Dev mode touch console toggle must be visible")
                                            assertTrue("touch-zoom-slider" in uiButtons, "Classic zoom slider must be visible")
                                            captureIfEnabled(
                                                "01_touch_overlap_stress_joystick_groups_feed_classic.png",
                                                "FORCE_TOUCH CLASSIC + joystick ON + groups 1..6 + message feed/btn + slider/capsule + 36h chips/40x40 queue | $visualIdentitySummary",
                                            )
                                            // Transition to Phase 3: turn off joystick/slider, open F3 first
                                            settingsStore.update { it.copy(touchCameraJoystick = false, touchZoomSliderEnabled = false) }
                                            clickUiButton(bootstrap, "debug-layer-toggle")
                                            phase = 3
                                            waitFrames = 0
                                        }
                                    }
                                    3 -> {
                                        if (++waitFrames >= 8) {
                                            // Toggle [H] hotspots first, then open message history (so tapping [H] does not auto-close history)
                                            clickUiButton(bootstrap, "debug-sublayer-hotspots")
                                            clickUiButton(bootstrap, "message-feed-history-toggle")
                                            phase = 4
                                            waitFrames = 0
                                        }
                                    }
                                    4 -> {
                                        if (++waitFrames >= 10) {
                                            @Suppress("UNCHECKED_CAST")
                                            val uiButtons = st["uiButtons"] as Map<String, Map<String, Int>>
                                            assertTrue("debug-sublayer-hotspots" in uiButtons, "F3 [H] touch toggle must be visible")
                                            captureIfEnabled(
                                                "02_touch_message_history_and_f3h.png",
                                                "FORCE_TOUCH dev mode: 36h system bar + F3 [H] hotspots + expanded touch message history panel | $visualIdentitySummary",
                                            )
                                            // Close history via BACK key, then open touch dev console
                                            Gdx.input.inputProcessor.keyDown(Input.Keys.BACK)
                                            assertTrue(bootstrap.automationStatus()["hasSession"] == true, "BACK closing history must never leave match")
                                            clickUiButton(bootstrap, "sandbox-console-toggle")
                                            phase = 5
                                            waitFrames = 0
                                        }
                                    }
                                    5 -> {
                                        if (++waitFrames >= 10) {
                                            @Suppress("UNCHECKED_CAST")
                                            val uiButtons = st["uiButtons"] as Map<String, Map<String, Int>>
                                            assertTrue(st["commandConsoleOpen"] == true, "Touch dev console must be open")
                                            assertTrue("sandbox-command-run" in uiButtons, "Touch console Run button must be visible")
                                            captureIfEnabled(
                                                "03_touch_dev_console_and_f3h.png",
                                                "FORCE_TOUCH dev mode: touch sandbox console (with Run & X) + F3 [H] hotspots, feed cleanly suppressed | $visualIdentitySummary",
                                            )
                                            // Close console via BACK key (verify zero penetration -> stays in match!)
                                            Gdx.input.inputProcessor.keyDown(Input.Keys.BACK)
                                            val afterBack = bootstrap.automationStatus()
                                            assertTrue(afterBack["hasSession"] == true, "BACK must never kick out of match")
                                            assertTrue(afterBack["commandConsoleOpen"] == false, "BACK must close dev console cleanly")
                                            // Turn off debug layer & switch to FORCE_DESKTOP control
                                            clickUiButton(bootstrap, "debug-layer-toggle")
                                            settingsStore.update { it.copy(inputControlMode = InputControlMode.FORCE_DESKTOP) }
                                            phase = 6
                                            waitFrames = 0
                                        }
                                    }
                                    6 -> {
                                        if (++waitFrames >= 10) {
                                            @Suppress("UNCHECKED_CAST")
                                            val uiButtons = st["uiButtons"] as Map<String, Map<String, Int>>
                                            assertFalse("message-feed-history-toggle" in uiButtons, "Desktop must hide touch message history toggle")
                                            assertFalse("sandbox-console-toggle" in uiButtons, "Desktop must hide touch console toggle")
                                            assertFalse("touch-all-combat" in uiButtons, "Desktop must hide touch shortcuts")
                                            assertFalse("touch-clear-selection" in uiButtons, "Desktop must hide touch clear X")
                                            captureIfEnabled(
                                                "05_desktop_hidden_control.png",
                                                "FORCE_DESKTOP control: 100% touch controls hidden & compact desktop HUD preserved | $visualIdentitySummary",
                                            )
                                            Gdx.app.exit()
                                        }
                                    }
                                }
                            } catch (t: Throwable) {
                                failure.set(t)
                                Gdx.app.exit()
                            }
                        }

                        override fun dispose() { bootstrap.dispose() }
                    },
                    config,
                )
                UiStrings.currentLanguage = savedLang
                failure.get()?.let { throw it }
            }

            // --- Part B: 10-seat All-AI Spectator Touch Bar (narrow overflow horizontal scroll) ---
            run {
                val settingsStoreB = UserSettingsStore(fixture.root.resolve("user-settings-b.json"))
                settingsStoreB.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        inputControlMode = InputControlMode.FORCE_TOUCH,
                        touchControlPreset = TouchControlPreset.MODERN,
                        touchPresetChosen = true,
                        touchCameraJoystick = false,
                        enabledResourcePacks = if (hasSteam) {
                            listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                        } else {
                            listOf(UserSettings.BASE_RESOURCE_PACK_ID)
                        },
                    )
                }
                val bootstrapB = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = true,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    initialSkirmishMap = chosenTmx,
                    userSettingsStore = settingsStoreB,
                )
                val failureB = AtomicReference<Throwable?>(null)
                val savedLang = UiStrings.currentLanguage
                val configB = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("UI-P006-005 Real-GL Part B Spectator")
                    setWindowedMode(winW, winH)
                    setInitialVisible(false)
                    setResizable(false)
                    disableAudio(true)
                    useVsync(false)
                }
                Lwjgl3Application(
                    object : ApplicationAdapter() {
                        private var phase = 0
                        private var waitFrames = 0
                        private var loadStartedNanos = 0L

                        override fun create() { bootstrapB.create() }
                        override fun resize(width: Int, height: Int) { bootstrapB.resize(width, height) }

                        override fun render() {
                            try {
                                bootstrapB.render()
                                val st = bootstrapB.automationStatus()
                                when (phase) {
                                    0 -> {
                                        if (++waitFrames >= 4 && st["canStart"] == true) {
                                            clickUiButton(bootstrapB, "lobby-spectator-toggle")
                                            if (hasSteam) {
                                                repeat(8) { clickUiButton(bootstrapB, "lobby-add-seat") }
                                            }
                                            clickUiButton(bootstrapB, "start-match")
                                            loadStartedNanos = System.nanoTime()
                                            phase = 1
                                            waitFrames = 0
                                        }
                                    }
                                    1 -> {
                                        if (st["hasSession"] == true && st["loading"] == false) {
                                            if (++waitFrames >= 14) {
                                                if (captureDir != null) {
                                                    val fbW = Gdx.graphics.backBufferWidth
                                                    val fbH = Gdx.graphics.backBufferHeight
                                                    saveCurrentFramebufferPng(captureDir.resolve("04_touch_10seat_spectator_bar.png"), fbW, fbH)
                                                    manifestLines += "04_touch_10seat_spectator_bar.png | ${fbW}x${fbH} | FORCE_TOUCH 10-seat AI spectator horizontal scroll bar & enlarged touch scoreboard | $visualIdentitySummary"
                                                }
                                                Gdx.app.exit()
                                            }
                                        } else if (System.nanoTime() - loadStartedNanos > 60_000_000_000L) {
                                            throw AssertionError("Timed out loading Part B 10-seat spectator match")
                                        }
                                    }
                                }
                            } catch (t: Throwable) {
                                failureB.set(t)
                                Gdx.app.exit()
                            }
                        }

                        override fun dispose() { bootstrapB.dispose() }
                    },
                    configB,
                )
                UiStrings.currentLanguage = savedLang
                failureB.get()?.let { throw it }
            }

            if (captureDir != null && manifestLines.isNotEmpty()) {
                Files.createDirectories(captureDir)
                Files.writeString(
                    captureDir.resolve("manifest.txt"),
                    manifestLines.joinToString("\n") + "\n",
                    StandardCharsets.UTF_8,
                )
            }
        }
    }
}
