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
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.overlay.*
import com.rustedwarfare.reforge.client.session.*

/**
 * True-OpenGL 5-state visual verification capture for `UI-P008-006` (`v0.8.59`):
 * 1. `01_skirmish_lobby_preview_60pct_pools.png`: Skirmish lobby large map preview with ~60% mineral pools.
 * 2. `02_map_picker_cards_60pct_pools.png`: Map picker card grid with crisp small-card mineral pools (>= 3x3 px floor).
 * 3. `03_preplacement_semantic_range_and_minimap_proj.png`: Pre-placement hover of a long-range strategic building
 *    showing semantic range ring + clipped strategic range projection on the minimap.
 * 4. `04_selected_semantic_ranges_and_minimap_faction.png`: Selected strategic/AA/ground buildings showing semantic
 *    range rings + minimap in default FACTION color mode + bottom-right corner toggle button.
 * 5. `05_minimap_friend_foe_three_color_and_touch_toggle.png`: After clicking the minimap corner toggle button
 *    (verified zero camera jump) -> FRIEND_FOE 3-color minimap (self green / enemy red) + highlighted corner button.
 */
@Tag("gl-visual")
class UiP008006GlRangeMinimapAndPreviewVisualTest {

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
    fun realGlSemanticRangeMinimapThreeColorAndPreviewVisualCapture() {
        assertEquals("v0.9.25", ReforgeVersion.DISPLAY_VERSION)
        val captureDir = (System.getProperty("ui.p008.006.capture.dir") ?: System.getenv("UI_P008_006_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = (System.getProperty("ui.p008.capture.width") ?: System.getenv("UI_P008_CAPTURE_WIDTH"))?.toIntOrNull() ?: 1280
        val winH = (System.getProperty("ui.p008.capture.height") ?: System.getenv("UI_P008_CAPTURE_HEIGHT"))?.toIntOrNull() ?: 720

        ResourceImagePackApplicationFixture().use { fixture ->
            val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
            val steamTmx = steamRoot.resolve("assets/maps/skirmish/[z;p10]Two Sides Remake (10p).tmx")
            val hasSteam = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) && Files.isRegularFile(steamTmx)

            val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
                .map { it.toAbsolutePath().normalize() }
                .first {
                    Files.isRegularFile(
                        it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json"),
                    )
                }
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
                    inputControlMode = InputControlMode.FORCE_DESKTOP,
                    minimapColorMode = MinimapColorMode.FACTION,
                    fogEffectMode = FogEffectMode.DYNAMIC_MIST,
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
                touchControls = false,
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
                setTitle("UI-P008-006 Range Minimap & Preview Real-GL Visual Gate")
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
                    private var startedNanos = 0L
                    private var loadStartedNanos = 0L
                    private var targetStepIndex = -1L
                    private var ccWorld = Position(590.0, 1850.0)
                    private var strategicTypeId = "antiNukeLaucher"
                    private var aaTypeId = "c_antiAirTurret"
                    private var groundTurretTypeId = "c_turret_t1"
                    private var anchorA = Position(470.0, 1850.0)
                    private var anchorB = Position(710.0, 1850.0)
                    private var anchorC = Position(590.0, 1970.0)
                    private var cameraBeforeToggle: Pair<Double, Double> = 0.0 to 0.0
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
                        startedNanos = System.nanoTime()
                        bootstrap.create()
                    }

                    override fun resize(width: Int, height: Int) {
                        bootstrap.resize(width, height)
                    }

                    override fun render() {
                        try {
                            bootstrap.render()
                            if (System.nanoTime() - startedNanos > 90_000_000_000L) {
                                throw AssertionError("UI-P008-006 visual capture timed out at phase $phase (${bootstrap.automationStatus()})")
                            }
                            if (waitFrames > 0) {
                                waitFrames--
                                return
                            }
                            if (targetStepIndex >= 0L) {
                                val curStep = bootstrap.activeMatchSession?.observation?.stepIndex ?: -1L
                                if (curStep < targetStepIndex) return
                                targetStepIndex = -1L
                            }
                            val st = bootstrap.automationStatus()
                            @Suppress("UNCHECKED_CAST")
                            val uiButtons = st["uiButtons"] as Map<String, Map<String, Int>>
                            when (phase) {
                                0 -> {
                                    if ("skirmish-setup" in uiButtons) {
                                        clickUiButton(bootstrap, "skirmish-setup")
                                        phase = 1
                                        waitFrames = 14
                                    }
                                }
                                1 -> {
                                    if ("skirmish-maps" in uiButtons && "start-match" in uiButtons) {
                                        // State 1: Skirmish Lobby large preview with ~60% resource pools
                                        captureIfEnabled(
                                            "01_skirmish_lobby_preview_60pct_pools.png",
                                            "Skirmish lobby large real-biome preview with ~60% golden resource pools | $visualIdentitySummary",
                                        )
                                        clickUiButton(bootstrap, "skirmish-maps")
                                        phase = 2
                                        waitFrames = 18
                                    }
                                }
                                2 -> {
                                    // State 2: Map Picker card grid showing crisp small-card ~60% resource pools
                                    captureIfEnabled(
                                        "02_map_picker_cards_60pct_pools.png",
                                        "Map picker grid cards with crisp ~60% golden resource pools (>=3x3 px floor) | $visualIdentitySummary",
                                    )
                                    Gdx.input.inputProcessor.keyDown(Input.Keys.ESCAPE)
                                    phase = 3
                                    waitFrames = 8
                                }
                                3 -> {
                                    if ("start-match" in uiButtons) {
                                        // Add 2 extra AI factions (p3 blue / p4 yellow) so FACTION vs FRIEND_FOE minimap contrast is vivid!
                                        val addSeatBtn = uiButtons.keys.firstOrNull { it.contains("add", ignoreCase = true) }
                                        if (addSeatBtn != null) {
                                            clickUiButton(bootstrap, addSeatBtn)
                                            phase = 31
                                            waitFrames = 3
                                            return
                                        }
                                        clickUiButton(bootstrap, "start-match")
                                        loadStartedNanos = System.nanoTime()
                                        phase = 4
                                        waitFrames = 4
                                    }
                                }
                                31 -> {
                                    val addSeatBtn = uiButtons.keys.firstOrNull { it.contains("add", ignoreCase = true) }
                                    if (addSeatBtn != null) {
                                        clickUiButton(bootstrap, addSeatBtn)
                                    }
                                    phase = 32
                                    waitFrames = 3
                                }
                                32 -> {
                                    if ("start-match" in uiButtons) {
                                        clickUiButton(bootstrap, "start-match")
                                        loadStartedNanos = System.nanoTime()
                                        phase = 4
                                        waitFrames = 4
                                    }
                                }
                                4 -> {
                                    if (st["hasSession"] == true && st["loading"] == false) {
                                        val session = checkNotNull(bootstrap.activeMatchSession)
                                        val p1Units = session.observation.units.filter { it.alive && it.ownerPlayerId == session.localPlayerId }
                                        val cc = p1Units.firstOrNull { it.typeId == "commandCenter" } ?: p1Units.first()
                                        ccWorld = cc.position

                                        // Discover strategic, AA, and ground turret buildings purely by runtime properties (zero hardcoded assumptions)
                                        val catalog = session.globalConstructionActions
                                        strategicTypeId = catalog.firstOrNull { (it.attackRange ?: 0.0) >= 420.0 }?.typeId
                                            ?: catalog.firstOrNull { it.typeId.contains("antiNuke", ignoreCase = true) || it.typeId.contains("nuke", ignoreCase = true) }?.typeId
                                            ?: catalog.maxByOrNull { it.attackRange ?: 0.0 }?.typeId
                                            ?: "c_turret_t1"
                                        aaTypeId = catalog.firstOrNull { it.typeId.contains("antiAir", ignoreCase = true) || it.typeId.contains("aa", ignoreCase = true) }?.typeId
                                            ?: strategicTypeId
                                        groundTurretTypeId = catalog.firstOrNull { (it.attackRange ?: 0.0) in 120.0..380.0 && it.typeId != aaTypeId }?.typeId
                                            ?: "c_turret_t1"

                                        @Suppress("UNCHECKED_CAST")
                                        val anchors = (st["passableLandAnchors"] as? List<Map<String, Double>>).orEmpty()
                                            .map { Position(it.getValue("x"), it.getValue("y")) }
                                        val near = anchors.filter { kotlin.math.hypot(it.x - ccWorld.x, it.y - ccWorld.y) in 80.0..280.0 }
                                        anchorA = near.getOrElse(1) { Position(ccWorld.x - 110.0, ccWorld.y) }
                                        anchorB = near.getOrElse(0) { Position(ccWorld.x + 110.0, ccWorld.y) }
                                        anchorC = near.getOrElse(2) { Position(ccWorld.x, ccWorld.y + 110.0) }

                                        session.submitSandboxCommand("/credits p1 +50000")
                                        // Spawn own AA turret, ground turret, and distinct-faction enemy factories in visible grass (west of CC, outside ground turret range)
                                        // so FACTION (blue/yellow dots) vs FRIEND_FOE (all enemy bright red) is unmistakably vivid on minimap!
                                        session.submitSandboxCommand("/spawn $aaTypeId ${anchorA.x.toInt()} ${anchorA.y.toInt()} p1")
                                        session.submitSandboxCommand("/spawn $groundTurretTypeId ${anchorB.x.toInt()} ${anchorB.y.toInt()} p1")
                                        session.submitSandboxCommand("/spawn landFactory ${(ccWorld.x - 190.0).toInt()} ${(ccWorld.y - 110.0).toInt()} p3")
                                        session.submitSandboxCommand("/spawn landFactory ${(ccWorld.x - 190.0).toInt()} ${(ccWorld.y - 30.0).toInt()} p3")
                                        session.submitSandboxCommand("/spawn landFactory ${(ccWorld.x - 190.0).toInt()} ${(ccWorld.y + 60.0).toInt()} p4")
                                        session.submitSandboxCommand("/spawn landFactory ${(ccWorld.x - 190.0).toInt()} ${(ccWorld.y + 140.0).toInt()} p4")

                                        bootstrap.setCameraForAutomation(ccWorld.x, ccWorld.y, zoom = 0.85)
                                        targetStepIndex = session.observation.stepIndex + 6L
                                        phase = 5
                                        waitFrames = 8
                                    } else if (System.nanoTime() - loadStartedNanos > 60_000_000_000L) {
                                        error("Timed out waiting for skirmish session to load")
                                    }
                                }
                                5 -> {
                                    // Enter global blueprint placement for the strategic building and hover over anchorC
                                    assertTrue(
                                        bootstrap.beginGlobalBlueprintPlacementForAutomation(strategicTypeId),
                                        "Expected strategic building $strategicTypeId to enter placement preview",
                                    )
                                    val (sx, sy) = worldToScreen(anchorC.x, anchorC.y)
                                    Gdx.input.inputProcessor.mouseMoved(sx, sy)
                                    phase = 6
                                    waitFrames = 6
                                }
                                6 -> {
                                    // State 3: Pre-placement semantic range ring + clipped strategic range projection on minimap
                                    captureIfEnabled(
                                        "03_preplacement_semantic_range_and_minimap_proj.png",
                                        "Pre-placement hover ($strategicTypeId) with semantic range ring + clipped minimap strategic projection | $visualIdentitySummary",
                                    )
                                    // Cancel placement, spawn strategic building + select AA & ground turrets for State 4
                                    Gdx.input.inputProcessor.keyDown(Input.Keys.ESCAPE)
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    session.submitSandboxCommand("/spawn $strategicTypeId ${anchorC.x.toInt()} ${anchorC.y.toInt()} p1")
                                    targetStepIndex = session.observation.stepIndex + 5L
                                    phase = 7
                                    waitFrames = 6
                                }
                                7 -> {
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    val ownTargets = session.observation.units.filter { u ->
                                        u.alive && u.ownerPlayerId == "p1" &&
                                            (u.typeId == aaTypeId || u.typeId == groundTurretTypeId || u.typeId == strategicTypeId)
                                    }
                                    ownTargets.forEachIndexed { idx, u ->
                                        session.select(u.position, if (idx == 0) SelectionMode.REPLACE else SelectionMode.ADD)
                                    }
                                    assertTrue(
                                        "minimap-color-mode-toggle" in uiButtons,
                                        "Minimap color toggle button must be registered: ${uiButtons.keys}",
                                    )
                                    phase = 8
                                    waitFrames = 6
                                }
                                8 -> {
                                    // State 4: Selected semantic rings (ground amber-gold + AA cyan-blue + strategic minimap projection) + FACTION minimap
                                    captureIfEnabled(
                                        "04_selected_semantic_ranges_and_minimap_faction.png",
                                        "Selected ground+AA+strategic semantic range rings + FACTION minimap + corner toggle button | $visualIdentitySummary",
                                    )
                                    @Suppress("UNCHECKED_CAST")
                                    val cam = st["camera"] as Map<String, Double>
                                    cameraBeforeToggle = cam.getValue("centerX") to cam.getValue("centerY")
                                    // Click the minimap corner toggle button -> switch to FRIEND_FOE 3-color mode without panning minimap!
                                    clickUiButton(bootstrap, "minimap-color-mode-toggle")
                                    phase = 9
                                    waitFrames = 8
                                }
                                9 -> {
                                    assertEquals(
                                        MinimapColorMode.FRIEND_FOE,
                                        settingsStore.effective.minimapColorMode,
                                        "Clicking minimap corner toggle must persist FRIEND_FOE color mode",
                                    )
                                    @Suppress("UNCHECKED_CAST")
                                    val camAfter = st["camera"] as Map<String, Double>
                                    assertTrue(
                                        abs(camAfter.getValue("centerX") - cameraBeforeToggle.first) < 1.0 &&
                                            abs(camAfter.getValue("centerY") - cameraBeforeToggle.second) < 1.0,
                                        "Clicking minimap corner toggle must NEVER leak through to pan camera!",
                                    )
                                    // State 5: FRIEND_FOE 3-color minimap (self green / enemy red) + highlighted 3-bar corner button
                                    captureIfEnabled(
                                        "05_minimap_friend_foe_three_color_and_touch_toggle.png",
                                        "Minimap FRIEND_FOE 3-color mode (self bright green, enemy bright red) + highlighted toggle button | $visualIdentitySummary",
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

            failure.get()?.let { throw AssertionError("UI-P008-006 5-state visual gate failed: ${it.message}", it) }
        }
    }
}
