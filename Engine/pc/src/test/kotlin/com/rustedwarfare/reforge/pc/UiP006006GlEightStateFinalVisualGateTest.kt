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
import com.rustedwarfare.reforge.core.sim.SandboxCommand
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
import com.rustedwarfare.reforge.client.session.*

/**
 * Fixed-candidate 8-state real-OpenGL visual final sign-off gate for `UI-P006-006` (`v0.8.45-touch`, `GOV-09`):
 * 1. `01_onboarding_dual_preset_modal.png`: Main menu first-touch dual-card preset onboarding modal
 *    (`现代触控` vs `经典原版`, `FORCE_TOUCH`, `touchPresetChosen = false`).
 * 2. `02_modern_combat_squad_hud.png`: `MODERN` preset with multi-unit combat squad selected (left
 *    auto-reset `队列` + `框选` capsules, right common command row with `编队`, selection card `×`,
 *    top `全军`/`基地`/`闲置工兵`).
 * 3. `03_classic_slider_and_box.png`: `CLASSIC` preset showing left vertical zoom slider and live
 *    two-finger diagonal box-selection wireframe feedback.
 * 4. `04_two_stage_line_placement_bar.png`: Two-stage building & line placement showing dense
 *    multi-turret red/green ghosts, top stats card, and bottom-right `56×56` `[连排][×][✓][+]` bar.
 * 5. `05_preview_card_stepper.png`: CommandCenter production preview card with symmetric `- 2 +`
 *    stepper controls and active production queue.
 * 6. `06_mdt_blueprint_tools_top_card.png`: MDT global build panel 3 pinned top tools + active
 *    `重建残迹` mode with interactive top card (`目标：纯T1` highlighted + `重建视口全部`) and
 *    bottom-right cancel-only `[×]` bar.
 * 7. `07_overlap_stress_joystick_groups_feed_console.png`: Overlap stress state combining virtual
 *    joystick ON + classic left slider + `队列` capsule + 5 filled groups & auto-expanded dashed
 *    empty slot `6` + `F3 [H]` hotspots + expanded touch message history panel (zero overlap).
 * 8. `08_desktop_external_kb_mouse_hidden.png`: `FORCE_DESKTOP` control simulating external keyboard
 *    & mouse connection verifying 100% hiding of all touch-only UI and restoration of compact desktop HUD.
 */
@Tag("gl-visual")
class UiP006006GlEightStateFinalVisualGateTest {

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
    fun realGlEightStateFinalTouchOverhaulVisualGate() {
        assertEquals("v0.9.26", ReforgeVersion.DISPLAY_VERSION)
        val captureDir = (System.getProperty("ui.p006.006.capture.dir") ?: System.getenv("UI_P006_006_CAPTURE_DIR"))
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
                    touchPresetChosen = false,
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
                openSetup = false,
                initialSkirmishMap = chosenTmx,
                userSettingsStore = settingsStore,
            )

            val failure = AtomicReference<Throwable?>(null)
            val savedLang = UiStrings.currentLanguage
            val config = Lwjgl3ApplicationConfiguration().apply {
                setTitle("UI-P006-006 8-State Final Real-GL Visual Gate")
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
                            val st = bootstrap.automationStatus()
                            @Suppress("UNCHECKED_CAST")
                            val uiButtons = st["uiButtons"] as Map<String, Map<String, Int>>
                            when (phase) {
                                0 -> {
                                    // State 1: First-touch onboarding modal on Main Menu
                                    if ("touch-onboarding-modern" in uiButtons && "touch-onboarding-classic" in uiButtons) {
                                        captureIfEnabled(
                                            "01_onboarding_dual_preset_modal.png",
                                            "Main menu first-touch dual-card preset onboarding modal (MODERN vs CLASSIC) | $visualIdentitySummary",
                                        )
                                        clickUiButton(bootstrap, "touch-onboarding-modern")
                                        phase = 1
                                        waitFrames = 5
                                    }
                                }
                                1 -> {
                                    assertTrue(settingsStore.effective.touchPresetChosen, "Onboarding click must persist touchPresetChosen")
                                    assertEquals(TouchControlPreset.MODERN, settingsStore.effective.touchControlPreset)
                                    clickUiButton(bootstrap, "skirmish-setup")
                                    phase = 2
                                    waitFrames = 6
                                }
                                2 -> {
                                    if ("start-match" in uiButtons) {
                                        clickUiButton(bootstrap, "start-match")
                                        loadStartedNanos = System.nanoTime()
                                        phase = 3
                                        waitFrames = 3
                                    }
                                }
                                3 -> {
                                    if (st["hasSession"] == true && st["loading"] == false) {
                                        val session = checkNotNull(bootstrap.activeMatchSession)
                                        val p1Units = session.observation.units.filter { it.alive && it.ownerPlayerId == session.localPlayerId }
                                        val cc = p1Units.firstOrNull { it.typeId == "commandCenter" } ?: p1Units.first()
                                        ccWorld = cc.position
                                        @Suppress("UNCHECKED_CAST")
                                        val anchors = st["passableLandAnchors"] as? List<Map<String, Double>>
                                        anchor = if (!anchors.isNullOrEmpty()) {
                                            Position(anchors[0].getValue("x"), anchors[0].getValue("y"))
                                        } else {
                                            Position(ccWorld.x + 80.0, ccWorld.y)
                                        }
                                        // Spawn 3 combat tanks near commandCenter so multi-combat-squad HUD shows `编队` + `全军`
                                        val batch = SandboxCommand.SpawnBatch(
                                            listOf(
                                                SandboxCommand.Deployment("tk1", SandboxCommand.Spawn("c_tank", Position(ccWorld.x - 56.0, ccWorld.y - 64.0), session.localPlayerId)),
                                                SandboxCommand.Deployment("tk2", SandboxCommand.Spawn("c_tank", Position(ccWorld.x, ccWorld.y - 68.0), session.localPlayerId)),
                                                SandboxCommand.Deployment("tk3", SandboxCommand.Spawn("c_tank", Position(ccWorld.x + 56.0, ccWorld.y - 64.0), session.localPlayerId)),
                                            ),
                                        )
                                        session.submitSandboxBatch(batch)
                                        session.submitSandboxCommand("/spawn c_turret_t1 ${anchor.x.toInt()} ${anchor.y.toInt()} ${session.localPlayerId}")
                                        bootstrap.setCameraForAutomation(ccWorld.x, ccWorld.y, zoom = 1.45)
                                        phase = 4
                                        waitFrames = 12
                                    } else if (System.nanoTime() - loadStartedNanos > 60_000_000_000L) {
                                        error("Timed out waiting for skirmish session to load")
                                    }
                                }
                                4 -> {
                                    // Select all combat tanks -> State 2 (MODERN combat squad HUD)
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    val tanks = session.observation.units.filter {
                                        it.alive && it.ownerPlayerId == session.localPlayerId && it.typeId == "c_tank"
                                    }
                                    assertTrue(tanks.size >= 2, "Expected >=2 spawned combat tanks, found ${tanks.size}")
                                    tanks.forEachIndexed { idx, u ->
                                        session.select(u.position, if (idx == 0) SelectionMode.REPLACE else SelectionMode.ADD)
                                    }
                                    phase = 5
                                    waitFrames = 6
                                }
                                5 -> {
                                    assertTrue("touch-capsule-queue" in uiButtons, "Missing touch-capsule-queue: ${uiButtons.keys}")
                                    assertTrue("touch-capsule-box-select" in uiButtons, "Missing touch-capsule-box-select: ${uiButtons.keys}")
                                    assertTrue("choose-formation-move" in uiButtons, "Missing choose-formation-move for combat squad: ${uiButtons.keys}")
                                    assertTrue("touch-clear-selection" in uiButtons, "Missing touch-clear-selection: ${uiButtons.keys}")
                                    assertTrue("touch-all-combat" in uiButtons, "Missing touch-all-combat: ${uiButtons.keys}")
                                    assertTrue("touch-focus-base" in uiButtons, "Missing touch-focus-base: ${uiButtons.keys}")
                                    captureIfEnabled(
                                        "02_modern_combat_squad_hud.png",
                                        "MODERN combat squad HUD: left 队列+框选 capsules, common 编队, card ×, top 全军/基地/闲置工兵 | $visualIdentitySummary",
                                    )
                                    // Transition to State 3: CLASSIC preset + left zoom slider + active 2-finger diagonal box
                                    settingsStore.update {
                                        it.copy(
                                            touchControlPreset = TouchControlPreset.CLASSIC,
                                            touchZoomSliderEnabled = true,
                                        )
                                    }
                                    phase = 6
                                    waitFrames = 5
                                }
                                6 -> {
                                    assertTrue("touch-zoom-slider" in uiButtons, "Missing classic touch-zoom-slider: ${uiButtons.keys}")
                                    Gdx.input.inputProcessor.touchDown(320, 220, 0, Input.Buttons.LEFT)
                                    Gdx.input.inputProcessor.touchDown(640, 440, 1, Input.Buttons.LEFT)
                                    Gdx.input.inputProcessor.touchDragged(660, 455, 1)
                                    phase = 7
                                    waitFrames = 3
                                }
                                7 -> {
                                    captureIfEnabled(
                                        "03_classic_slider_and_box.png",
                                        "CLASSIC preset: left vertical zoom slider + active 2-finger diagonal selection box feedback | $visualIdentitySummary",
                                    )
                                    Gdx.input.inputProcessor.touchUp(660, 455, 1, Input.Buttons.LEFT)
                                    Gdx.input.inputProcessor.touchUp(320, 220, 0, Input.Buttons.LEFT)
                                    // Transition to State 4: MODERN two-stage line placement + bottom-right bar
                                    settingsStore.update {
                                        it.copy(
                                            touchControlPreset = TouchControlPreset.MODERN,
                                            touchZoomSliderEnabled = false,
                                        )
                                    }
                                    bootstrap.setCameraForAutomation(anchor.x, anchor.y, zoom = 1.65)
                                    phase = 8
                                    waitFrames = 6
                                }
                                8 -> {
                                    assertTrue(bootstrap.beginGlobalBlueprintPlacementForAutomation("c_turret_t1"))
                                    phase = 9
                                    waitFrames = 4
                                }
                                9 -> {
                                    assertTrue("touch-place-line" in uiButtons, "Missing touch-place-line: ${uiButtons.keys}")
                                    clickUiButton(bootstrap, "touch-place-line")
                                    phase = 10
                                    waitFrames = 3
                                }
                                10 -> {
                                    val (sx1, sy1) = worldToScreen(anchor.x - 140.0, anchor.y)
                                    val (sx2, sy2) = worldToScreen(anchor.x + 140.0, anchor.y)
                                    Gdx.input.inputProcessor.touchDown(sx1, sy1, 0, Input.Buttons.LEFT)
                                    Gdx.input.inputProcessor.touchDragged((sx1 + sx2) / 2, sy1, 0)
                                    Gdx.input.inputProcessor.touchDragged(sx2, sy2, 0)
                                    Gdx.input.inputProcessor.touchUp(sx2, sy2, 0, Input.Buttons.LEFT)
                                    phase = 11
                                    waitFrames = 4
                                }
                                11 -> {
                                    assertTrue("touch-place-confirm" in uiButtons, "Missing touch-place-confirm")
                                    assertTrue("touch-place-continue" in uiButtons, "Missing touch-place-continue")
                                    assertTrue("touch-place-cancel" in uiButtons, "Missing touch-place-cancel")
                                    captureIfEnabled(
                                        "04_two_stage_line_placement_bar.png",
                                        "MODERN two-stage dense line placement ghosts + top stats card + bottom-right [连排][×][✓][+] bar | $visualIdentitySummary",
                                    )
                                    clickUiButton(bootstrap, "touch-place-cancel")
                                    // Transition to State 5: `- xx +` preview card on CommandCenter
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    bootstrap.setCameraForAutomation(ccWorld.x, ccWorld.y, zoom = 1.45)
                                    session.select(ccWorld)
                                    phase = 12
                                    waitFrames = 5
                                }
                                12 -> {
                                    clickUiButton(bootstrap, "produce:builder")
                                    phase = 13
                                    waitFrames = 4
                                }
                                13 -> {
                                    assertTrue("touch-preview-plus" in uiButtons, "Missing touch-preview-plus: ${uiButtons.keys}")
                                    clickUiButton(bootstrap, "touch-preview-plus")
                                    clickUiButton(bootstrap, "touch-preview-plus")
                                    phase = 14
                                    waitFrames = 4
                                }
                                14 -> {
                                    assertTrue("touch-preview-minus" in uiButtons, "After queuing 2 builders, minus must be active")
                                    captureIfEnabled(
                                        "05_preview_card_stepper.png",
                                        "Touch action preview card with symmetric [- 2 +] stepper controls + 40x40 live queue | $visualIdentitySummary",
                                    )
                                    // Transition to State 6: MDT blueprint tools + interactive top card (`目标：纯T1` + `重建视口全部`)
                                    clickUiButton(bootstrap, "touch-clear-selection")
                                    phase = 15
                                    waitFrames = 4
                                }
                                15 -> {
                                    // Center on anchor and destroy spawned turret so a real ruin exists in viewport and `重建视口全部` lights up!
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    bootstrap.setCameraForAutomation(anchor.x, anchor.y, zoom = 1.45)
                                    session.observation.units.firstOrNull {
                                        it.alive && it.ownerPlayerId == session.localPlayerId && it.typeId == "c_turret_t1"
                                    }?.let { turret ->
                                        session.submitSandboxCommand("/destroy ${turret.unitId}")
                                    }
                                    clickUiButton(bootstrap, "toggle-global-build")
                                    phase = 16
                                    waitFrames = 10
                                }
                                16 -> {
                                    assertTrue("blueprint-copy-area" in uiButtons, "Missing blueprint-copy-area")
                                    assertTrue("blueprint-rebuild" in uiButtons, "Missing blueprint-rebuild")
                                    assertTrue("blueprint-cancel-area" in uiButtons, "Missing blueprint-cancel-area")
                                    clickUiButton(bootstrap, "blueprint-rebuild")
                                    phase = 17
                                    waitFrames = 4
                                }
                                17 -> {
                                    assertTrue("touch-card-toggle-tier" in uiButtons, "Missing touch-card-toggle-tier")
                                    clickUiButton(bootstrap, "touch-card-toggle-tier")
                                    phase = 18
                                    waitFrames = 4
                                }
                                18 -> {
                                    assertTrue("touch-place-cancel" in uiButtons, "Missing cancel-only [×] bar in rebuild mode")
                                    assertFalse("touch-place-confirm" in uiButtons, "Rebuild mode must hide confirm button")
                                    captureIfEnabled(
                                        "06_mdt_blueprint_tools_top_card.png",
                                        "MDT global build 3 pinned tools + rebuild mode top card (amber 目标：纯T1 + 重建视口全部) + cancel-only [×] | $visualIdentitySummary",
                                    )
                                    clickUiButton(bootstrap, "touch-place-cancel")
                                    clickUiButton(bootstrap, "toggle-global-build")
                                    // Transition to State 7: Overlap stress (joystick ON + classic slider + groups 1..6 + F3 [H] + expanded message history)
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    val ownUnits = session.observation.units.filter { it.alive && it.ownerPlayerId == session.localPlayerId }
                                    session.select(ccWorld)
                                    for (g in 1..5) session.saveGroup(g)
                                    ownUnits.forEachIndexed { idx, u ->
                                        session.select(u.position, if (idx == 0) SelectionMode.REPLACE else SelectionMode.ADD)
                                    }
                                    for (i in 1..6) {
                                        bootstrap.pushMessageFeedForAutomation("期末防重叠压测消息 #$i 编队与指令流校验", ccWorld)
                                    }
                                    settingsStore.update {
                                        it.copy(
                                            touchControlPreset = TouchControlPreset.CLASSIC,
                                            touchZoomSliderEnabled = true,
                                            touchCameraJoystick = true,
                                        )
                                    }
                                    clickUiButton(bootstrap, "debug-layer-toggle")
                                    phase = 19
                                    waitFrames = 6
                                }
                                19 -> {
                                    clickUiButton(bootstrap, "debug-sublayer-hotspots")
                                    clickUiButton(bootstrap, "message-feed-history-toggle")
                                    phase = 20
                                    waitFrames = 6
                                }
                                20 -> {
                                    assertTrue("group:6" in uiButtons, "Auto-expanded dashed slot 6 must be visible")
                                    assertTrue("debug-sublayer-hotspots" in uiButtons, "F3 [H] touch toggle must be visible")
                                    assertTrue("sandbox-console-toggle" in uiButtons, "Dev mode touch console toggle must be visible")
                                    captureIfEnabled(
                                        "07_overlap_stress_joystick_groups_feed_console.png",
                                        "Overlap stress: joystick ON + classic slider + 队列 + groups 1..6 + F3 [H] + expanded message history (0 overlap) | $visualIdentitySummary",
                                    )
                                    // Transition to State 8: FORCE_DESKTOP (external keyboard & mouse connected -> 100% hide all touch UI)
                                    Gdx.input.inputProcessor.keyDown(Input.Keys.BACK)
                                    assertTrue(bootstrap.automationStatus()["hasSession"] == true, "BACK closing history must never exit match")
                                    clickUiButton(bootstrap, "debug-layer-toggle")
                                    settingsStore.update {
                                        it.copy(
                                            inputControlMode = InputControlMode.FORCE_DESKTOP,
                                            touchCameraJoystick = false,
                                        )
                                    }
                                    phase = 21
                                    waitFrames = 6
                                }
                                21 -> {
                                    val forbiddenTouchIds = listOf(
                                        "touch-capsule-queue",
                                        "touch-capsule-box-select",
                                        "touch-zoom-slider",
                                        "touch-place-cancel",
                                        "touch-place-confirm",
                                        "touch-place-continue",
                                        "touch-place-line",
                                        "touch-clear-selection",
                                        "touch-all-combat",
                                        "touch-focus-base",
                                        "sandbox-console-toggle",
                                        "message-feed-history-toggle",
                                        "touch-card-toggle-tier",
                                        "touch-card-rebuild-viewport",
                                        "touch-preview-plus",
                                        "touch-preview-minus",
                                        "choose-formation-move",
                                    )
                                    for (id in forbiddenTouchIds) {
                                        assertFalse(id in uiButtons, "FORCE_DESKTOP must 100% hide touch-only action '$id', found in ${uiButtons.keys}")
                                    }
                                    captureIfEnabled(
                                        "08_desktop_external_kb_mouse_hidden.png",
                                        "FORCE_DESKTOP (external keyboard/mouse): 100% touch-only UI hidden, full desktop HUD & hotkeys restored | $visualIdentitySummary",
                                    )
                                    if (captureDir != null) {
                                        Files.createDirectories(captureDir)
                                        Files.writeString(
                                            captureDir.resolve("manifest.txt"),
                                            manifestLines.joinToString("\n") + "\n",
                                            StandardCharsets.UTF_8,
                                        )
                                    }
                                    Gdx.app.exit()
                                }
                            }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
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

            failure.get()?.let { throw AssertionError("UI-P006-006 8-state visual gate failed: ${it.message}", it) }
        }
    }
}
