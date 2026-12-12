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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.input.*

/**
 * Real-OpenGL visual verification & screenshot capture for `UI-P006-004` (`GOV-09` mandatory visual gate):
 * 1. `01_touch_preview_card_stepper.png`: `FORCE_TOUCH`, production key preview card with symmetric
 *    `[ − ]  xx  [ + ]` control row (`xx = 2` queued, both buttons crisp & aligned, zero overlap).
 * 2. `02_touch_global_build_3tools_and_copy.png`: `FORCE_TOUCH`, global build panel open showing 3 pinned
 *    MDT tools (`复制区域`/`快速重建`/`撤蓝图`), active `复制区域` mode with clickable `目标：高阶` top card
 *    and cancel-only `[×]` bottom-right bar.
 * 3. `03_touch_rebuild_interactive_top_card.png`: `FORCE_TOUCH`, active `快速重建` mode after toggling
 *    top card chip to `目标：纯T1` (amber highlight) alongside `重建视口全部` button.
 * 4. `04_desktop_hidden_control.png`: `FORCE_DESKTOP` control in blueprint rebuild mode verifying 100%
 *    hiding of all touch preview controls, interactive top-card chips, and bottom-right touch bar.
 */
@Tag("gl-visual")
class UiP006004GlPreviewCardAndMdtVisualCaptureTest {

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
    fun realGlPreviewCardStepperMdtToolsAndDesktopHiddenVisualCapture() {
        val captureDir = (System.getProperty("ui.p006.004.capture.dir") ?: System.getenv("UI_P006_004_CAPTURE_DIR"))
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
                setTitle("UI-P006-004 Real-GL Preview Card & MDT Blueprint Visual Verification")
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
                    private var ccWorld = Position(400.0, 400.0)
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
                                    clickUiButton(bootstrap, "start-match")
                                    loadStartedNanos = System.nanoTime()
                                    phase = 1
                                    waitFrames = 3
                                }
                                1 -> {
                                    val st = bootstrap.automationStatus()
                                    if (st["hasSession"] == true) {
                                        val session = checkNotNull(bootstrap.activeMatchSession)
                                        val cc = session.observation.units.firstOrNull {
                                            it.ownerPlayerId == session.localPlayerId && it.typeId == "commandCenter"
                                        } ?: session.observation.units.first { it.ownerPlayerId == session.localPlayerId }
                                        ccWorld = cc.position
                                        bootstrap.setCameraForAutomation(ccWorld.x, ccWorld.y, zoom = 1.5)
                                        session.select(cc.position)
                                        phase = 2
                                        waitFrames = 5
                                    } else if (System.nanoTime() - loadStartedNanos > 45_000_000_000L) {
                                        error("Timed out waiting for skirmish session to load")
                                    }
                                }
                                2 -> {
                                    // Tap `produce:builder` once to open `- xx +` touch preview card
                                    clickUiButton(bootstrap, "produce:builder")
                                    phase = 3
                                    waitFrames = 4
                                }
                                3 -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                    assertFalse("touch-preview-minus" in uiButtons, "At queue=0, touch-preview-minus must be disabled")
                                    assertTrue("touch-preview-plus" in uiButtons, "Missing touch-preview-plus: ${uiButtons.keys}")
                                    // Tap `+` twice so count reads 2 and `-` lights up!
                                    clickUiButton(bootstrap, "touch-preview-plus")
                                    clickUiButton(bootstrap, "touch-preview-plus")
                                    phase = 4
                                    waitFrames = 4
                                }
                                4 -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                    assertTrue("touch-preview-minus" in uiButtons, "After queuing 2, touch-preview-minus must be enabled: ${uiButtons.keys}")
                                    captureIfEnabled(
                                        "01_touch_preview_card_stepper.png",
                                        "FORCE_TOUCH commandCenter preview card with [- 2 +] symmetric stepper + live production queue",
                                    )
                                    // Clear selection and open global build panel (3 top MDT tools)
                                    clickUiButton(bootstrap, "touch-clear-selection")
                                    phase = 5
                                    waitFrames = 4
                                }
                                5 -> {
                                    clickUiButton(bootstrap, "toggle-global-build")
                                    phase = 6
                                    waitFrames = 4
                                }
                                6 -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                    assertTrue("blueprint-copy-area" in uiButtons, "Missing blueprint-copy-area: ${uiButtons.keys}")
                                    assertTrue("blueprint-rebuild" in uiButtons, "Missing blueprint-rebuild: ${uiButtons.keys}")
                                    assertTrue("blueprint-cancel-area" in uiButtons, "Missing blueprint-cancel-area: ${uiButtons.keys}")
                                    // Enter Copy Area mode -> interactive top card (`目标：高阶`) + cancel-only `[×]` bottom-right bar
                                    clickUiButton(bootstrap, "blueprint-copy-area")
                                    phase = 7
                                    waitFrames = 4
                                }
                                7 -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                    assertTrue("touch-card-toggle-tier" in uiButtons, "Missing touch-card-toggle-tier: ${uiButtons.keys}")
                                    assertTrue("touch-place-cancel" in uiButtons, "Missing touch-place-cancel in copy-area: ${uiButtons.keys}")
                                    assertFalse("touch-place-confirm" in uiButtons, "Copy-area must hide confirm button")
                                    captureIfEnabled(
                                        "02_touch_global_build_3tools_and_copy.png",
                                        "FORCE_TOUCH global build panel 3 top MDT tools + active Copy Area top interactive card + cancel-only [×]",
                                    )
                                    // Switch to Rebuild mode & click top-card tier chip to toggle to `目标：纯T1`
                                    clickUiButton(bootstrap, "blueprint-rebuild")
                                    phase = 8
                                    waitFrames = 4
                                }
                                8 -> {
                                    clickUiButton(bootstrap, "touch-card-toggle-tier")
                                    phase = 9
                                    waitFrames = 4
                                }
                                9 -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                    assertTrue("touch-card-toggle-tier" in uiButtons, "Missing touch-card-toggle-tier in rebuild: ${uiButtons.keys}")
                                    captureIfEnabled(
                                        "03_touch_rebuild_interactive_top_card.png",
                                        "FORCE_TOUCH Quick Rebuild mode with amber [目标：纯T1] chip + [重建视口全部] side-by-side + bottom-right [×]",
                                    )
                                    // Switch to FORCE_DESKTOP to verify 100% hiding of all touch controls!
                                    settingsStore.update { it.copy(inputControlMode = InputControlMode.FORCE_DESKTOP) }
                                    phase = 10
                                    waitFrames = 5
                                }
                                10 -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                    assertFalse("touch-card-toggle-tier" in uiButtons, "touch-card-toggle-tier leaked in FORCE_DESKTOP!")
                                    assertFalse("touch-card-rebuild-viewport" in uiButtons, "touch-card-rebuild-viewport leaked in FORCE_DESKTOP!")
                                    assertFalse("touch-preview-minus" in uiButtons, "touch-preview-minus leaked in FORCE_DESKTOP!")
                                    assertFalse("touch-preview-plus" in uiButtons, "touch-preview-plus leaked in FORCE_DESKTOP!")
                                    assertFalse("touch-place-cancel" in uiButtons, "touch-place-cancel leaked in FORCE_DESKTOP!")
                                    captureIfEnabled(
                                        "04_desktop_hidden_control.png",
                                        "FORCE_DESKTOP same rebuild mode — 100% touch controls & interactive top-card chips hidden",
                                    )
                                    if (captureDir != null) {
                                        Files.createDirectories(captureDir)
                                        val manifest = buildString {
                                            appendLine("UI-P006-004 Real-GL Visual Capture Manifest")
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
