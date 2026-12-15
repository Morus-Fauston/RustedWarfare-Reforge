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
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.core.sim.ScenarioCatalogEntry
import com.rustedwarfare.reforge.core.sim.ScenarioCategory
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.benchmarks.PathfindingCorridor
import org.junit.jupiter.api.Tag
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Real-OpenGL visual verification & screenshot capture for `ENG-P032-004` (`GOV-09` mandatory visual gate):
 * 1. `01_pc_drag_formation_preview.png`: PC mode `F` drag formation line + facing arrow + role-layered slot circles.
 * 2. `02_pc_drag_formation_flipped180.png`: Same PC formation after `R` 180° flip.
 * 3. `03_android_touch_hud_formation_bar.png`: Android `FORCE_TOUCH` (`MODERN`) shared bar (`布阵/集结`) +
 *    single-finger drag preview + bottom-right `[↔间距] [⇅翻转] [×] [✓]` action bar.
 * 4. `04_mixed_squad_arrived_f3b.png`: Mixed squad arrived in orthogonal formation with `F3+B` envelopes & headings.
 */
@Tag("gl-visual")
class EngP032004GlFormationCaptureTest {

    private val coordModel = CoordinateModel(
        "p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
    )
    private val timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta")

    private fun repoRoot(): Path = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
        .map { it.toAbsolutePath().normalize() }
        .first {
            Files.isRegularFile(
                it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json"),
            )
        }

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

    private fun enableF3BoxesVerified(bootstrap: BootstrapScreen) {
        bootstrap.inGameScreen.debugLayerState = bootstrap.inGameScreen.debugLayerState.copy(
            enabled = true,
            showBoxes = true,
        )
        bootstrap.render()
        @Suppress("UNCHECKED_CAST")
        val dbg = bootstrap.automationStatus()["debugLayer"] as? Map<String, Any?>
        assertTrue(dbg?.get("enabled") == true && dbg["showBoxes"] == true, "F3+B collision overlay failed: $dbg")
    }

    private fun openGrassVisualMap(w: Int = 100, h: Int = 100): MapDefinition {
        val biomeTiles = checkNotNull(ScenarioCatalog.byId(PathfindingCorridor.SCENE_ID)).buildMap().tileSets
        val total = w * h
        val gids = IntArray(total) { 1 }
        val clear = BlockingGrid(w, h, BooleanArray(total))
        val waterBlocked = BlockingGrid(w, h, BooleanArray(total) { true })
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = biomeTiles,
            groundGids = gids,
            blocking = clear,
            visualLayers = listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, gids)),
            waterBlockingOverride = waterBlocked,
            hoverBlockingOverride = clear,
            overCliffBlockingOverride = clear,
            overCliffWaterBlockingOverride = clear,
        )
    }

    private fun formationEntry(): ScenarioCatalogEntry {
        val map = openGrassVisualMap()
        return ScenarioCatalogEntry(
            id = "eng_p032_004_formation_visual",
            displayName = "ENG-P032-004 Formation Visual",
            category = ScenarioCategory.SANDBOX_PRESET,
            family = "cohort-p032",
            group = "A",
            seed = 2032004L,
            description = "Mixed heavy + artillery orthogonal formation",
            defaultSteps = 1200,
            playerCount = 2,
            startingUnitCount = 9,
            buildMap = { map },
            buildScenario = { defs ->
                val heavyId = listOf("heavyTank", "c_tank").first { it in defs }
                val artId = listOf("c_artillery", "artillery").first { it in defs }
                val spawns = buildList {
                    for (i in 0 until 4) {
                        add(UnitSpawn("ht-$i", "p1", heavyId, Position(520.0, 860.0 + i * 70.0), 0.0))
                        add(UnitSpawn("art-$i", "p1", artId, Position(420.0, 860.0 + i * 70.0), 0.0))
                    }
                    add(UnitSpawn("p2-dummy", "p2", heavyId, Position(1850.0, 1850.0), 180.0))
                }
                Scenario(
                    scenarioId = "eng_p032_004_formation_visual",
                    map = map,
                    players = listOf(
                        Player("p1", PlayerControl.LOCAL, "team-1"),
                        Player("p2", PlayerControl.NONE, "team-2"),
                    ),
                    unitDefinitions = defs,
                    units = spawns,
                    coordinateModel = coordModel,
                    timeModel = timeModel,
                    movementContract = MovementContract(12.0, 4.0),
                    matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX, incomeMultiplier = 1f),
                    combatContract = CombatContract(
                        2032004,
                        -1,
                        spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
                        200L,
                    ),
                )
            },
        )
    }

    private fun runGlCaptureSession(
        touchControls: Boolean,
        captureDir: Path?,
        manifestLines: MutableList<String>,
        drive: (BootstrapScreen, SandboxSession, (String, String) -> Unit) -> Unit,
    ) {
        val winW = 1280
        val winH = 720
        val root = repoRoot()
        val coreRoot = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
        val hasSteam = Files.isRegularFile(steamRoot.resolve("game-lib.jar"))
        val savedLang = UiStrings.currentLanguage

        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val launchArgs = if (hasSteam) arrayOf("--original-assets", steamRoot.toString()) else emptyArray()
                val options = WindowsLaunchOptions.parse(launchArgs, root)
                val backend = PcVisualAssetSettings(fixture.store, fixture.cache, root, options)
                if (hasSteam) backend.prepare(backend.initialSelection)
                val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings-$touchControls.json"))
                settingsStore.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        inputControlMode = if (touchControls) InputControlMode.FORCE_TOUCH else InputControlMode.FORCE_DESKTOP,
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
                val noopSoundFactory = PlaybackSoundFactory { _ ->
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float): Long = 0L
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                }
                val bootstrap = BootstrapScreen(
                    initialRoot = coreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = touchControls,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    userSettingsStore = settingsStore,
                    initialCatalogEntryOverride = formationEntry(),
                )
                val failure = AtomicReference<Throwable?>(null)
                var phase = 0
                var frameCount = 0
                var loadNanos = 0L
                val cfg = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("ENG-P032-004 GL Visual Gate (touch=$touchControls)")
                    setWindowedMode(winW, winH)
                    setResizable(false)
                    setInitialVisible(false)
                    useVsync(false)
                    disableAudio(true)
                }
                Lwjgl3Application(
                    object : ApplicationAdapter() {
                        override fun create() {
                            bootstrap.create()
                            UiStrings.currentLanguage = UiLanguage.ZH
                        }

                        override fun resize(width: Int, height: Int) {
                            bootstrap.resize(width, height)
                        }

                        override fun render() {
                            try {
                                bootstrap.render()
                                frameCount++
                                if (phase == 0) {
                                    val st = bootstrap.automationStatus()
                                    if (st["visualBusy"] != true && frameCount >= 4 && st["canStart"] == true) {
                                        bootstrap.skirmishLobbyState.fogMode = SkirmishFogMode.NONE
                                        clickUiButton(bootstrap, "start-match")
                                        loadNanos = System.nanoTime()
                                        phase = 1
                                    }
                                } else if (phase == 1) {
                                    val session = bootstrap.activeMatchSession
                                    if (session != null && session.isOpen) {
                                        phase = 2
                                        drive(bootstrap, session) { fileName, note ->
                                            bootstrap.render()
                                            if (captureDir != null) {
                                                val fbW = Gdx.graphics.backBufferWidth
                                                val fbH = Gdx.graphics.backBufferHeight
                                                saveCurrentFramebufferPng(captureDir.resolve(fileName), fbW, fbH)
                                                manifestLines += "$fileName | ${fbW}x${fbH} | $note"
                                            }
                                        }
                                        Gdx.app.exit()
                                    } else if (System.nanoTime() - loadNanos > 45_000_000_000L) {
                                        error("Timed out waiting for match session")
                                    }
                                }
                            } catch (t: Throwable) {
                                failure.compareAndSet(null, t)
                                Gdx.app.exit()
                            }
                        }

                        override fun dispose() {
                            bootstrap.dispose()
                        }
                    },
                    cfg,
                )
                failure.get()?.let { throw it }
            }
        } finally {
            UiStrings.currentLanguage = savedLang
        }
    }

    @Test
    fun realGlFormationPreviewFlipTouchAndArrivalCapture() {
        val captureDir = (System.getProperty("eng.p032.004.capture.dir") ?: System.getenv("ENG_P032_004_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val manifestLines = mutableListOf<String>()

        // 1. Desktop PC capture: drag preview, 180° flip, and arrived F3+B squad.
        runGlCaptureSession(touchControls = false, captureDir = captureDir, manifestLines = manifestLines) { bootstrap, session, capture ->
            session.selectBox(Position(350.0, 800.0), Position(600.0, 1150.0))
            bootstrap.setCameraForAutomation(760.0, 960.0, zoom = 1.15)
            bootstrap.render()

            val p1 = bootstrap.worldToScreenForAutomation(920.0, 860.0)!!
            val p2 = bootstrap.worldToScreenForAutomation(920.0, 1080.0)!!

            Gdx.input.inputProcessor.keyDown(Input.Keys.F)
            Gdx.input.inputProcessor.keyUp(Input.Keys.F)
            Gdx.input.inputProcessor.touchDown(p1.first, p1.second, 0, Input.Buttons.LEFT)
            Gdx.input.inputProcessor.touchDragged(p2.first, p2.second, 0)
            bootstrap.render()
            capture("01_pc_drag_formation_preview.png", "PC F drag formation front line + facing arrow + role-layered slots")

            Gdx.input.inputProcessor.keyDown(Input.Keys.R)
            Gdx.input.inputProcessor.keyUp(Input.Keys.R)
            bootstrap.render()
            capture("02_pc_drag_formation_flipped180.png", "PC R 180-deg flip with inverted facing arrow")

            Gdx.input.inputProcessor.keyDown(Input.Keys.R)
            Gdx.input.inputProcessor.keyUp(Input.Keys.R)
            Gdx.input.inputProcessor.touchUp(p2.first, p2.second, 0, Input.Buttons.LEFT)

            var arrived = false
            var prevPositions = session.observation.units.filter { it.ownerPlayerId == "p1" }.associate { it.unitId to it.position }
            var settledTicks = 0
            for (step in 0 until 900) {
                session.tick()
                val own = session.observation.units.filter { it.ownerPlayerId == "p1" }
                if (step >= 120 && own.isNotEmpty() && own.all { it.position.x >= 800.0 }) {
                    val still = own.all { u ->
                        val p = prevPositions[u.unitId] ?: u.position
                        kotlin.math.hypot(u.position.x - p.x, u.position.y - p.y) < 0.05
                    }
                    settledTicks = if (still) settledTicks + 1 else 0
                    if (settledTicks >= 10) {
                        arrived = true
                        break
                    }
                }
                prevPositions = own.associate { it.unitId to it.position }
            }
            assertTrue(arrived, "Mixed squad should arrive and settle at formation slots within 900 ticks")
            session.select(Position(-9999.0, -9999.0), SelectionMode.REPLACE)
            enableF3BoxesVerified(bootstrap)
            bootstrap.setCameraForAutomation(920.0, 970.0, zoom = 1.35)
            bootstrap.render()
            bootstrap.render()
            capture("04_mixed_squad_arrived_f3b.png", "Mixed heavy+artillery squad arrived in orthogonal formation (F3+B ON)")
        }

        // 2. Android FORCE_TOUCH MODERN capture: shared bar + single-finger drag + bottom-right action bar.
        runGlCaptureSession(touchControls = true, captureDir = captureDir, manifestLines = manifestLines) { bootstrap, session, capture ->
            session.selectBox(Position(350.0, 800.0), Position(600.0, 1150.0))
            bootstrap.setCameraForAutomation(760.0, 960.0, zoom = 1.15)
            bootstrap.render()

            @Suppress("UNCHECKED_CAST")
            val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
            val formationBtnId = uiButtons.keys.firstOrNull { it.contains("formation-deploy") }
            if (formationBtnId != null) {
                clickUiButton(bootstrap, formationBtnId)
            } else {
                bootstrap.inGameScreen.mapInput.formationInput.beginFormationDeploy()
            }
            bootstrap.render()

            val p1 = bootstrap.worldToScreenForAutomation(900.0, 860.0)!!
            val p2 = bootstrap.worldToScreenForAutomation(900.0, 1080.0)!!
            Gdx.input.inputProcessor.touchDown(p1.first, p1.second, 0, Input.Buttons.LEFT)
            Gdx.input.inputProcessor.touchDragged(p2.first, p2.second, 0)
            Gdx.input.inputProcessor.touchUp(p2.first, p2.second, 0, Input.Buttons.LEFT)
            bootstrap.render()
            capture("03_android_touch_hud_formation_bar.png", "FORCE_TOUCH MODERN shared bar + single-finger drag preview + bottom-right [间距][⇅][×][✓]")
        }

        if (captureDir != null) {
            Files.createDirectories(captureDir)
            Files.write(captureDir.resolve("manifest.txt"), manifestLines, StandardCharsets.UTF_8)
        }
    }
}
