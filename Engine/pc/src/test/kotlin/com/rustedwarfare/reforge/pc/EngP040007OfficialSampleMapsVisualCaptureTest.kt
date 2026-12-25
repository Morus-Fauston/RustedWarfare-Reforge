package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.PlaybackSound
import com.rustedwarfare.reforge.client.audio.PlaybackSoundFactory
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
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

/**
 * Real-OpenGL visual final-review capture for `ENG-P040-007` (`v0.11.14` Wave B closure):
 * 1. `01-map-picker-official-cards.png`: Out-game Map Picker showing both official `.map` sample cards
 *    (`dual_front_transfer` and `corridor_breakthrough`) with embedded constructivist previews.
 * 2. `02-dual-front-surface-portal.png`: `dual_front_transfer.map` surface theater + multi-world tab bar +
 *    world signs + top_center HUD + top_left objective + opening banner.
 * 3. `03-dual-front-bunker-arrive.png`: `dual_front_transfer.map` after unit enters `@surface:portal_alpha`,
 *    triggers `.rwcmd` `tp` into `@bunker:tunnel_west`, wakes `bunker` sub-world, updates HUD count & green arrival sign.
 * 4. `04-corridor-locked-before-unlock.png`: `corridor_breakthrough.map` before unlock showing concave `N`-shape
 *    steel-hatched locked zone mask, restricted minimap bounds, canal before bridge, signs & HUD.
 * 5. `05-corridor-unlocked-bridge-built.png`: `corridor_breakthrough.map` after `area_hold 30t -> zone unlock + tile set`
 *    bridge built, expanded minimap, neutral alert feed, updated scoreboard, objectives, banner & world signs (zero overlap).
 */
@Tag("gl-visual")
class EngP040007OfficialSampleMapsVisualCaptureTest {

    private fun saveFramebufferPng(target: Path, width: Int, height: Int) {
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
    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>
        val coords = assertNotNull(uiButtons[actionId], "Missing '$actionId' in uiButtons: ${uiButtons.keys}")
        val sx = (coords.getValue("x") as Number).toInt()
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }

    private fun resolveRepoRoot(): Path = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
        .map { it.toAbsolutePath().normalize() }
        .first {
            Files.isRegularFile(
                it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json"),
            )
        }

    private fun noopSoundFactory(): PlaybackSoundFactory = PlaybackSoundFactory {
        object : PlaybackSound {
            override fun play(volume: Float, pitch: Float): Long = 1L
            override fun stop() = Unit
            override fun close() = Unit
        }
    }

    private fun runCaptureApp(
        title: String,
        bootstrap: BootstrapScreen,
        onRenderFrame: (BootstrapScreen, () -> Unit) -> Unit,
    ) {
        val failure = AtomicReference<Throwable?>(null)
        val config = Lwjgl3ApplicationConfiguration().apply {
            setTitle(title)
            setWindowedMode(1280, 720)
            setInitialVisible(false)
            setResizable(false)
            disableAudio(true)
            useVsync(false)
            setForegroundFPS(60)
        }
        val savedLang = UiStrings.currentLanguage
        try {
            Lwjgl3Application(
                object : ApplicationAdapter() {
                    private val deadline = System.nanoTime() + 60_000_000_000L

                    override fun create() {
                        try {
                            bootstrap.create()
                            bootstrap.setLanguage(UiLanguage.ZH, persist = false)
                            bootstrap.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                            bootstrap.resize(Gdx.graphics.width, Gdx.graphics.height)
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                            Gdx.app.exit()
                        }
                    }

                    override fun render() {
                        try {
                            bootstrap.render()
                            check(System.nanoTime() < deadline) { "Visual capture timed out: $title" }
                            onRenderFrame(bootstrap) { Gdx.app.exit() }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() {
                        bootstrap.dispose()
                    }
                },
                config,
            )
        } finally {
            UiStrings.currentLanguage = savedLang
        }
        failure.get()?.let { throw AssertionError("$title failed", it) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun advanceLobbyEnableDevAndStart(
        bootstrap: BootstrapScreen,
        st: Map<String, Any?>,
        launchStepRef: IntArray,
        waitRef: IntArray,
    ): Boolean {
        if (launchStepRef[0] >= 4) return true
        if (st["visualBusy"] == true) return false
        if (++waitRef[0] < 3) return false
        waitRef[0] = 0
        val btns = st["uiButtons"] as? Map<String, Map<String, Any?>> ?: return false
        when (launchStepRef[0]) {
            0 -> if (st["canStart"] == true && "lobby-more-settings" in btns) {
                clickUiButton(bootstrap, "lobby-more-settings")
                launchStepRef[0] = 1
            }
            1 -> if ("more-settings-dev-mode" in btns) {
                val ctrl = btns.getValue("more-settings-dev-mode")
                val cx = (ctrl.getValue("x") as Number).toDouble()
                val cw = (ctrl["width"] as? Number)?.toDouble() ?: 160.0
                val sy = (ctrl.getValue("y") as Number).toInt()
                val rightX = (cx + cw * 0.25).toInt()
                Gdx.input.inputProcessor.touchDown(rightX, sy, 0, Input.Buttons.LEFT)
                Gdx.input.inputProcessor.touchUp(rightX, sy, 0, Input.Buttons.LEFT)
                launchStepRef[0] = 2
            }
            2 -> if ("more-settings-confirm" in btns) {
                clickUiButton(bootstrap, "more-settings-confirm")
                launchStepRef[0] = 3
            }
            3 -> if ("more-settings-confirm" !in btns && st["canStart"] == true && "start-match" in btns) {
                clickUiButton(bootstrap, "start-match")
                launchStepRef[0] = 4
                waitRef[0] = 0
            }
        }
        return false
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun realGlOfficialSampleMapsClosureVisualCapture() {
        val captureDir = (System.getProperty("eng.p040.007.capture.dir") ?: System.getenv("ENG_P040_007_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val repoRoot = resolveRepoRoot()
        val reforgeCoreRoot = repoRoot.resolve(
            "Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}",
        )
        val originalEnv = System.getenv("RWRE_IMPORT_ORIGINAL")?.takeIf { it.isNotBlank() }
        val hasOriginal = originalEnv != null && (
            Files.isRegularFile(Path.of(originalEnv).resolve("game-lib.jar")) ||
                Files.isDirectory(Path.of(originalEnv).resolve("assets"))
            )
        val manifestLines = mutableListOf<String>()

        ResourceImagePackApplicationFixture().use { fixture ->
            val options = WindowsLaunchOptions.parse(
                if (hasOriginal) arrayOf("--original-assets", originalEnv) else emptyArray(),
                repoRoot,
            )
            val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
            val visualSummary = if (hasOriginal) {
                val prep = backend.prepare(backend.initialSelection)
                "ORIGINAL(${prep.profileId}, identity=${prep.identity})"
            } else {
                "PUBLIC_BUILTIN"
            }

            fun makeSettings(name: String): UserSettingsStore =
                UserSettingsStore(fixture.root.resolve(name)).also { store ->
                    store.update {
                        it.copy(
                            language = UiLanguage.ZH,
                            themeId = BuiltInUiThemeId.DARK,
                            enabledResourcePacks = if (hasOriginal) {
                                listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                            } else {
                                listOf(UserSettings.BASE_RESOURCE_PACK_ID)
                            },
                        )
                    }
                }

            val officialInputsDir = repoRoot.resolve("SimulationTest/public/inputs/p040-official-maps")
            val dualMapPath = officialInputsDir.resolve("dual_front_transfer.map")
            val corridorMapPath = officialInputsDir.resolve("corridor_breakthrough.map")
            assertTrue(Files.isRegularFile(dualMapPath), "Official dual_front_transfer.map must exist")
            assertTrue(Files.isRegularFile(corridorMapPath), "Official corridor_breakthrough.map must exist")

            // ---- Capture 1: Out-game Map Picker showing both official `.map` sample cards ----
            run {
                var step = 0
                var wait = 0
                val boot = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory(),
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    userSettingsStore = makeSettings("settings-picker.json"),
                )
                runCaptureApp("ENG-P040-007 Map Picker Capture", boot) { b, exit ->
                    val st = b.automationStatus()
                    if (st["visualBusy"] == true) return@runCaptureApp
                    val btns = st["uiButtons"] as? Map<String, Map<String, Any?>> ?: return@runCaptureApp
                    when (step) {
                        0 -> if ("skirmish-maps" in btns && ++wait >= 4) {
                            clickUiButton(b, "skirmish-maps")
                            step = 1
                            wait = 0
                        }
                        1 -> {
                            val hasDual = "map-picker-card:official:dual_front_transfer" in btns
                            val hasCorr = "map-picker-card:official:corridor_breakthrough" in btns
                            if (hasDual && hasCorr && ++wait >= 60) {
                                captureDir?.let { dir ->
                                    saveFramebufferPng(
                                        dir.resolve("01-map-picker-official-cards.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "01-map-picker-official-cards.png | Out-game Map Picker displaying both official `.map` cards (dual_front_transfer & corridor_breakthrough) with constructivist previews | visual=$visualSummary | gl=${Gdx.gl.glGetString(GL20.GL_RENDERER)}"
                                }
                                step = 99
                                exit()
                            }
                        }
                    }
                }
            }

            // ---- Captures 2 & 3: `dual_front_transfer.map` Surface + Cross-world Bunker Arrival ----
            run {
                val launchStep = intArrayOf(0)
                val wait = intArrayOf(0)
                var phase = 0
                val boot = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory(),
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    initialSkirmishMap = dualMapPath,
                    userSettingsStore = makeSettings("settings-dual.json"),
                )
                runCaptureApp("ENG-P040-007 Dual Front Transfer Capture", boot) { b, exit ->
                    val st = b.automationStatus()
                    if (!advanceLobbyEnableDevAndStart(b, st, launchStep, wait)) return@runCaptureApp
                    if (++wait[0] < 8) return@runCaptureApp
                    wait[0] = 0
                    val session = b.activeMatchSession ?: return@runCaptureApp
                    if (!session.isOpen || st["loading"] == true) return@runCaptureApp

                    b.inGameScreen.fontsProvider()?.let { fs ->
                        assertFalse(fs.body.data.markupEnabled, "body font markupEnabled must remain false")
                        assertFalse(fs.keyBold.data.markupEnabled, "keyBold font markupEnabled must remain false")
                    }

                    when (phase) {
                        0 -> {
                            session.submitSandboxCommand("/camera locate surface 480 320 zoom=1.12")
                            session.tick()
                            session.tick()
                            phase = 1
                        }
                        1 -> {
                            assertTrue(
                                session.observation.screenTexts.any { it.id == "hud_front" },
                                "dual_front_transfer on start must populate hud_front",
                            )
                            captureDir?.let { dir ->
                                saveFramebufferPng(
                                    dir.resolve("02-dual-front-surface-portal.png"),
                                    Gdx.graphics.backBufferWidth,
                                    Gdx.graphics.backBufferHeight,
                                )
                                manifestLines += "02-dual-front-surface-portal.png | dual_front_transfer.map surface theater with multi-world bar, portal world signs, top_center HUD, top_left objective & banner | visual=$visualSummary"
                            }
                            // Spawn a vanguard tank inside @surface:portal_alpha -> triggers ops.relay_west_to_bunker -> wakes bunker!
                            session.submitSandboxCommand("/spawn c_tank 240 300 p1 tag=vis_vanguard")
                            repeat(3) { session.tick() }
                            session.submitSandboxCommand("/camera locate bunker 310 230 zoom=0.95")
                            repeat(3) { session.tick() }
                            phase = 2
                        }
                        2 -> {
                            assertTrue(
                                session.observation.screenTexts.any { it.id == "hud_front" && it.text.contains("1") },
                                "Bunker transfer_arrive must increment transfers_total to 1",
                            )
                            captureDir?.let { dir ->
                                saveFramebufferPng(
                                    dir.resolve("03-dual-front-bunker-arrive.png"),
                                    Gdx.graphics.backBufferWidth,
                                    Gdx.graphics.backBufferHeight,
                                )
                                manifestLines += "03-dual-front-bunker-arrive.png | dual_front_transfer.map woken bunker sub-world after strip tp transfer with green arrival world sign, HUD count=1 & feed toast | visual=$visualSummary"
                            }
                            phase = 99
                            exit()
                        }
                    }
                }
            }

            // ---- Captures 4 & 5: `corridor_breakthrough.map` Locked N-Mask vs Unlocked + Bridge Built ----
            run {
                val launchStep = intArrayOf(0)
                val wait = intArrayOf(0)
                var phase = 0
                val boot = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory(),
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    initialSkirmishMap = corridorMapPath,
                    userSettingsStore = makeSettings("settings-corridor.json"),
                )
                runCaptureApp("ENG-P040-007 Corridor Breakthrough Capture", boot) { b, exit ->
                    val st = b.automationStatus()
                    if (!advanceLobbyEnableDevAndStart(b, st, launchStep, wait)) return@runCaptureApp
                    if (++wait[0] < 8) return@runCaptureApp
                    wait[0] = 0
                    val session = b.activeMatchSession ?: return@runCaptureApp
                    if (!session.isOpen || st["loading"] == true) return@runCaptureApp

                    when (phase) {
                        0 -> {
                            session.submitSandboxCommand("/camera locate main 440 390 zoom=1.02")
                            session.tick()
                            session.tick()
                            phase = 1
                        }
                        1 -> {
                            assertTrue(
                                session.observation.screenTexts.any { it.id == "hud_score" && it.text.contains("1/2") },
                                "corridor_breakthrough must start in phase 1/2",
                            )
                            captureDir?.let { dir ->
                                saveFramebufferPng(
                                    dir.resolve("04-corridor-locked-before-unlock.png"),
                                    Gdx.graphics.backBufferWidth,
                                    Gdx.graphics.backBufferHeight,
                                )
                                manifestLines += "04-corridor-locked-before-unlock.png | corridor_breakthrough.map before unlock: N-shape steel-hatched locked zone mask, restricted minimap, unbridged canal, world signs & HUD phase 1/2 | visual=$visualSummary"
                            }
                            // Trigger passive neutral sentry group provocation (-3 -> -2) & hold @main:beacon_hold for 30t -> unlock + bridge!
                            session.submitSandboxCommand("/damage @e[tag=sentry, limit=1] 15 source=p1")
                            session.submitSandboxCommand("/tp @e[tag=vip_spearhead] 450 360")
                            repeat(36) { session.tick() }
                            session.submitSandboxCommand("/camera locate main 550 385 zoom=1.02")
                            repeat(4) { session.tick() }
                            phase = 2
                        }
                        2 -> {
                            // Wait ~20 render frames so green phase-2 banner fades to full crisp opacity
                            phase = 3
                        }
                        3 -> {
                            assertTrue(
                                session.observation.screenTexts.any { it.id == "hud_score" && it.text.contains("2/2") },
                                "corridor_breakthrough must advance to phase 2/2 after 30t area_hold",
                            )
                            val rects = b.inGameScreen.hudOverlay.screenTextOverlay.lastPlacedRectsForTest
                            val rectList = rects.entries.toList()
                            for (i in rectList.indices) {
                                for (j in i + 1 until rectList.size) {
                                    assertFalse(
                                        rectList[i].value.overlaps(rectList[j].value),
                                        "HUD overlap between ${rectList[i].key} and ${rectList[j].key}",
                                    )
                                }
                            }
                            captureDir?.let { dir ->
                                saveFramebufferPng(
                                    dir.resolve("05-corridor-unlocked-bridge-built.png"),
                                    Gdx.graphics.backBufferWidth,
                                    Gdx.graphics.backBufferHeight,
                                )
                                manifestLines += "05-corridor-unlocked-bridge-built.png | corridor_breakthrough.map after zone unlock & tile set bridge: steel hatch gone on east wing, expanded minimap, new bridge tiles, phase 2/2 HUD + objectives + green banner + world signs (0 overlap) | visual=$visualSummary"
                                Files.writeString(
                                    dir.resolve("capture-manifest.txt"),
                                    manifestLines.joinToString("\n") + "\n",
                                    StandardCharsets.UTF_8,
                                )
                            }
                            phase = 99
                            exit()
                        }
                    }
                }
            }
        }
    }
}
