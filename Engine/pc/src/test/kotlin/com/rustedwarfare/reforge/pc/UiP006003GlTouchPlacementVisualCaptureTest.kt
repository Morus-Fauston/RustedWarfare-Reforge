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
import com.rustedwarfare.reforge.core.sim.Position
import org.junit.jupiter.api.Tag
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.input.*

/**
 * Real-OpenGL visual verification & screenshot capture for `UI-P006-003` (`GOV-09` mandatory visual gate):
 * 1. `01_touch_single_ghost_action_bar.png`: `FORCE_TOUCH` (`MODERN`), single building ghost preview +
 *    bottom-right `56×56` `[连排] [×] [✓] [+]` action bar + top target-mode hint card.
 * 2. `02_touch_line_placement_stats.png`: `FORCE_TOUCH` (`MODERN`), `[连排]` toggled ON + single-finger
 *    drag drawing a dense multi-building turret row + top stats (`已排 N 座（合法 M）· 预计 $总价`).
 * 3. `03_desktop_hidden_control.png`: `FORCE_DESKTOP` control in same construction mode verifying 100%
 *    hiding of all touch-only UI (bottom-right bar, left capsules/slider, top shortcuts, selection card `×`).
 */
@Tag("gl-visual")
class UiP006003GlTouchPlacementVisualCaptureTest {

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
    fun realGlTouchTwoStageLinePlacementAndDesktopHiddenVisualCapture() {
        val captureDir = (System.getProperty("ui.p006.003.capture.dir") ?: System.getenv("UI_P006_003_CAPTURE_DIR"))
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
            val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings.json"))
            settingsStore.update {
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

            val noopSoundFactory = PlaybackSoundFactory {
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long = 1L
                    override fun stop() = Unit
                    override fun close() = Unit
                }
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
                setTitle("UI-P006-003 Real-GL Touch Placement Visual Verification")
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
                    private var anchor = Position(400.0, 400.0)
                    private val manifestLines = ArrayList<String>()

                    private fun captureIfEnabled(fileName: String, note: String) {
                        if (captureDir != null) {
                            val fbW = Gdx.graphics.backBufferWidth
                            val fbH = Gdx.graphics.backBufferHeight
                            val target = captureDir.resolve(fileName)
                            saveCurrentFramebufferPng(target, fbW, fbH)
                            manifestLines += "$fileName | ${fbW}x${fbH} | $note"
                        }
                    }

                    private fun worldToScreen(wx: Double, wy: Double): Pair<Int, Int> {
                        @Suppress("UNCHECKED_CAST")
                        val w2s = bootstrap.automationStatus()["worldToScreen"] as Map<String, Double>
                        val sx = kotlin.math.round(w2s.getValue("offsetX") + wx * w2s.getValue("scaleX")).toInt()
                        val sy = kotlin.math.round(w2s.getValue("offsetY") + wy * w2s.getValue("scaleY")).toInt()
                        return sx to sy
                    }

                    override fun create() {
                        bootstrap.create()
                    }

                    override fun resize(width: Int, height: Int) {
                        bootstrap.resize(width, height)
                    }

                    override fun render() {
                        try {
                            bootstrap.render()
                            if (waitFrames > 0) {
                                waitFrames--
                                return
                            }
                            when (phase) {
                                0 -> {
                                    // Launch skirmish from setup screen
                                    clickUiButton(bootstrap, "start-match")
                                    loadStartedNanos = System.nanoTime()
                                    phase = 1
                                    waitFrames = 3
                                }
                                1 -> {
                                    val st = bootstrap.automationStatus()
                                    if (st["hasSession"] == true) {
                                        @Suppress("UNCHECKED_CAST")
                                        val anchors = st["passableLandAnchors"] as? List<Map<String, Double>>
                                        if (!anchors.isNullOrEmpty()) {
                                            anchor = Position(anchors[0].getValue("x"), anchors[0].getValue("y"))
                                        }
                                        bootstrap.setCameraForAutomation(anchor.x, anchor.y, zoom = 1.65)
                                        phase = 2
                                        waitFrames = 5
                                    } else if (System.nanoTime() - loadStartedNanos > 45_000_000_000L) {
                                        error("Timed out waiting for skirmish session to load")
                                    }
                                }
                                2 -> {
                                    // Enter GlobalBlueprintPlacement for `c_turret_t1` in FORCE_TOUCH -> single ghost + bottom-right bar
                                    assertTrue(bootstrap.beginGlobalBlueprintPlacementForAutomation("c_turret_t1"))
                                    phase = 3
                                    waitFrames = 4
                                }
                                3 -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                    assertTrue("touch-place-cancel" in uiButtons, "Missing touch-place-cancel in FORCE_TOUCH: ${uiButtons.keys}")
                                    assertTrue("touch-place-confirm" in uiButtons, "Missing touch-place-confirm in FORCE_TOUCH: ${uiButtons.keys}")
                                    assertTrue("touch-place-continue" in uiButtons, "Missing touch-place-continue in FORCE_TOUCH: ${uiButtons.keys}")
                                    assertTrue("touch-place-line" in uiButtons, "Missing touch-place-line in FORCE_TOUCH: ${uiButtons.keys}")
                                    captureIfEnabled(
                                        "01_touch_single_ghost_action_bar.png",
                                        "FORCE_TOUCH MODERN single turret blueprint ghost + bottom-right 56x56 [连排][×][✓][+] + top card",
                                    )
                                    // Toggle [连排] ON and drag a 5-turret horizontal line across the battlefield!
                                    clickUiButton(bootstrap, "touch-place-line")
                                    phase = 4
                                    waitFrames = 3
                                }
                                4 -> {
                                    val (sx1, sy1) = worldToScreen(anchor.x - 140.0, anchor.y)
                                    val (sx2, sy2) = worldToScreen(anchor.x + 140.0, anchor.y)
                                    Gdx.input.inputProcessor.touchDown(sx1, sy1, 0, Input.Buttons.LEFT)
                                    Gdx.input.inputProcessor.touchDragged((sx1 + sx2) / 2, sy1, 0)
                                    Gdx.input.inputProcessor.touchDragged(sx2, sy2, 0)
                                    Gdx.input.inputProcessor.touchUp(sx2, sy2, 0, Input.Buttons.LEFT)
                                    phase = 5
                                    waitFrames = 4
                                }
                                5 -> {
                                    captureIfEnabled(
                                        "02_touch_line_placement_stats.png",
                                        "FORCE_TOUCH MODERN line-placement multi-building turret row + top stats + bottom-right bar",
                                    )
                                    // Confirm line with [✓] then switch to FORCE_DESKTOP to verify 100% touch UI hiding!
                                    clickUiButton(bootstrap, "touch-place-confirm")
                                    phase = 6
                                    waitFrames = 3
                                }
                                6 -> {
                                    settingsStore.update { it.copy(inputControlMode = InputControlMode.FORCE_DESKTOP) }
                                    phase = 7
                                    waitFrames = 4
                                }
                                7 -> {
                                    assertTrue(bootstrap.beginGlobalBlueprintPlacementForAutomation("c_turret_t1"))
                                    val (mx, my) = worldToScreen(anchor.x, anchor.y - 80.0)
                                    Gdx.input.inputProcessor.mouseMoved(mx, my)
                                    phase = 8
                                    waitFrames = 4
                                }
                                8 -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                    assertFalse("touch-place-cancel" in uiButtons, "touch-place-cancel leaked in FORCE_DESKTOP!")
                                    assertFalse("touch-place-confirm" in uiButtons, "touch-place-confirm leaked in FORCE_DESKTOP!")
                                    assertFalse("touch-place-continue" in uiButtons, "touch-place-continue leaked in FORCE_DESKTOP!")
                                    assertFalse("touch-place-line" in uiButtons, "touch-place-line leaked in FORCE_DESKTOP!")
                                    assertFalse("touch-capsule-box-select" in uiButtons, "touch-capsule-box-select leaked in FORCE_DESKTOP!")
                                    assertFalse("touch-capsule-queue" in uiButtons, "touch-capsule-queue leaked in FORCE_DESKTOP!")
                                    assertFalse("touch-all-combat" in uiButtons, "touch-all-combat leaked in FORCE_DESKTOP!")
                                    assertFalse("touch-focus-base" in uiButtons, "touch-focus-base leaked in FORCE_DESKTOP!")
                                    captureIfEnabled(
                                        "03_desktop_hidden_control.png",
                                        "FORCE_DESKTOP same blueprint placement mode — 100% touch-only UI hidden",
                                    )
                                    if (captureDir != null) {
                                        Files.createDirectories(captureDir)
                                        val manifest = buildString {
                                            appendLine("UI-P006-003 Real-GL Visual Capture Manifest")
                                            appendLine("Visual Assets: $visualIdentitySummary")
                                            appendLine("Window: ${winW}x${winH}")
                                            manifestLines.forEach(::appendLine)
                                        }
                                        Files.writeString(captureDir.resolve("manifest.txt"), manifest, StandardCharsets.UTF_8)
                                    }
                                    Gdx.app.exit()
                                }
                            }
                        } catch (t: Throwable) {
                            failure.set(t)
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() {
                        bootstrap.dispose()
                        UiStrings.currentLanguage = savedLang
                    }
                },
                config,
            )

            failure.get()?.let { throw it }
        }
    }
}
