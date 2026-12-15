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
import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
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
 * Final candidate (`v0.9.59`) real-OpenGL visual gate for `ENG-P032-006`:
 * 1. `01_hundred_unit_patrol_no_headon.png`: 100-unit multi-point patrol collective rotation (`F3+B` ON).
 * 2. `02_bridge_formation_rally_attack_chain.png`: Bridge -> Formation -> 85% Rally -> AttackMove keyframe (`F3+B` ON).
 * 3. `03a_pc_formation_final.png`: PC mode `F` drag formation preview.
 * 4. `03b_android_touch_formation_final.png`: Android `FORCE_TOUCH` (`MODERN`) shared bar + drag preview + action bar.
 */
@Tag("gl-visual")
class EngP032006GlFinalVisualGateTest {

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
        Gdx.input.inputProcessor.touchDown(coords.getValue("x"), coords.getValue("y"), 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(coords.getValue("x"), coords.getValue("y"), 0, Input.Buttons.LEFT)
    }

    private fun enableF3BoxesVerified(bootstrap: BootstrapScreen) {
        bootstrap.inGameScreen.debugLayerState = bootstrap.inGameScreen.debugLayerState.copy(enabled = true, showBoxes = true)
        bootstrap.render()
        @Suppress("UNCHECKED_CAST")
        val dbg = bootstrap.automationStatus()["debugLayer"] as? Map<String, Any?>
        assertTrue(dbg?.get("enabled") == true && dbg["showBoxes"] == true, "F3+B failed: $dbg")
    }

    private fun buildMap(w: Int, h: Int, withBridge: Boolean): MapDefinition {
        val biomeTiles = checkNotNull(ScenarioCatalog.byId(PathfindingCorridor.SCENE_ID)).buildMap().tileSets
        val total = w * h
        val gids = IntArray(total) { 1 }
        val blocked = BooleanArray(total)
        val waterBlocked = BlockingGrid(w, h, BooleanArray(total) { true })
        if (withBridge) {
            val wallCol = 40
            for (r in 0 until h) {
                if (r !in 28 until 32) {
                    blocked[r * w + wallCol] = true
                    blocked[r * w + wallCol + 1] = true
                    gids[r * w + wallCol] = 3
                    gids[r * w + wallCol + 1] = 3
                }
            }
        }
        val clear = BlockingGrid(w, h, BooleanArray(total))
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = biomeTiles,
            groundGids = gids,
            blocking = BlockingGrid(w, h, blocked),
            visualLayers = listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, gids)),
            waterBlockingOverride = waterBlocked,
            hoverBlockingOverride = clear,
            overCliffBlockingOverride = clear,
            overCliffWaterBlockingOverride = clear,
        )
    }

    private fun patrol100Entry(): ScenarioCatalogEntry {
        val map = buildMap(120, 90, withBridge = false)
        return ScenarioCatalogEntry(
            id = "eng_p032_006_patrol100",
            displayName = "ENG-P032-006 100-Unit Patrol",
            category = ScenarioCategory.SANDBOX_PRESET,
            family = "cohort-p032",
            group = "A",
            seed = 20320061L,
            description = "100-unit multi-point flexible patrol",
            defaultSteps = 1200,
            playerCount = 2,
            startingUnitCount = 101,
            buildMap = { map },
            buildScenario = { defs ->
                val tankId = listOf("heavyTank", "c_tank").first { it in defs }
                val spawns = buildList {
                    for (i in 0 until 100) {
                        add(UnitSpawn("u-$i", "p1", tankId, Position(460.0 + (i % 10) * 44.0, 460.0 + (i / 10) * 44.0), 0.0))
                    }
                    add(UnitSpawn("p2-dummy", "p2", tankId, Position(2200.0, 1650.0), 180.0))
                }
                Scenario(
                    scenarioId = "eng_p032_006_patrol100",
                    map = map,
                    players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.NONE, "t2")),
                    unitDefinitions = defs,
                    units = spawns,
                    coordinateModel = coordModel,
                    timeModel = timeModel,
                    movementContract = MovementContract(12.0, 4.0),
                    matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX, incomeMultiplier = 1f),
                    combatContract = CombatContract(20320061, -1, spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(), 200L),
                )
            },
        )
    }

    private fun bridgeChainEntry(): ScenarioCatalogEntry {
        val map = buildMap(100, 60, withBridge = true)
        return ScenarioCatalogEntry(
            id = "eng_p032_006_chain",
            displayName = "ENG-P032-006 Bridge Chain",
            category = ScenarioCategory.SANDBOX_PRESET,
            family = "cohort-p032",
            group = "B",
            seed = 20320062L,
            description = "Bridge -> Formation -> 85% Rally -> AttackMove",
            defaultSteps = 1200,
            playerCount = 2,
            startingUnitCount = 14,
            buildMap = { map },
            buildScenario = { defs ->
                val heavyId = listOf("heavyTank", "c_tank").first { it in defs }
                val artId = listOf("c_artillery", "artillery").first { it in defs }
                val spawns = buildList {
                    for (i in 0 until 6) {
                        add(UnitSpawn("ht-$i", "p1", heavyId, Position(640.0 - i * 28.0, 560.0 + (i % 2) * 56.0), 0.0))
                        add(UnitSpawn("art-$i", "p1", artId, Position(440.0 - i * 28.0, 560.0 + (i % 2) * 56.0), 0.0))
                    }
                    add(UnitSpawn("e-1", "p2", heavyId, Position(1450.0, 600.0), 180.0))
                    add(UnitSpawn("e-2", "p2", heavyId, Position(1500.0, 650.0), 180.0))
                }
                Scenario(
                    scenarioId = "eng_p032_006_chain",
                    map = map,
                    players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2")),
                    unitDefinitions = defs,
                    units = spawns,
                    coordinateModel = coordModel,
                    timeModel = timeModel,
                    movementContract = MovementContract(12.0, 4.0),
                    matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX, incomeMultiplier = 1f),
                    combatContract = CombatContract(20320062, -1, spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(), 200L),
                )
            },
        )
    }

    private fun runSession(
        entry: ScenarioCatalogEntry,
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
                val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings-${entry.id}-$touchControls.json"))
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
                val noopSound = PlaybackSoundFactory { _ ->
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
                    soundFactory = noopSound,
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    userSettingsStore = settingsStore,
                    initialCatalogEntryOverride = entry,
                )
                val failure = AtomicReference<Throwable?>(null)
                var phase = 0
                var frames = 0
                var loadNanos = 0L
                val cfg = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("ENG-P032-006 Visual Gate [${entry.id}]")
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
                                frames++
                                if (phase == 0) {
                                    val st = bootstrap.automationStatus()
                                    if (st["visualBusy"] != true && frames >= 4 && st["canStart"] == true) {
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
                                            bootstrap.render()
                                            if (captureDir != null) {
                                                val fbW = Gdx.graphics.backBufferWidth
                                                val fbH = Gdx.graphics.backBufferHeight
                                                saveCurrentFramebufferPng(captureDir.resolve(fileName), fbW, fbH)
                                                manifestLines += "$fileName | ${fbW}x${fbH} | step=${session.observation.stepIndex} | $note"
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
    fun realGlFinalGateCapture() {
        val captureDir = (System.getProperty("eng.p032.006.capture.dir") ?: System.getenv("ENG_P032_006_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val manifestLines = mutableListOf<String>()

        // 1. 100-unit multi-point patrol
        runSession(patrol100Entry(), touchControls = false, captureDir = captureDir, manifestLines = manifestLines) { bootstrap, session, snap ->
            session.selectBox(Position(400.0, 400.0), Position(960.0, 960.0))
            session.patrol(Position(1400.0, 680.0), append = false, cohortEscort = true)
            session.patrol(Position(700.0, 1100.0), append = true, cohortEscort = true)
            session.select(Position(-9999.0, -9999.0), SelectionMode.REPLACE)
            enableF3BoxesVerified(bootstrap)
            repeat(280) { session.tick() }
            bootstrap.setCameraForAutomation(1050.0, 740.0, zoom = 0.85)
            snap("01_hundred_unit_patrol_no_headon.png", "100-unit multi-point flexible patrol collective rotation (F3+B ON)")
        }

        // 2. Bridge -> Formation -> 85% Rally -> AttackMove + PC formation preview
        runSession(bridgeChainEntry(), touchControls = false, captureDir = captureDir, manifestLines = manifestLines) { bootstrap, session, snap ->
            session.selectBox(Position(200.0, 480.0), Position(760.0, 720.0))
            bootstrap.setCameraForAutomation(840.0, 590.0, zoom = 1.15)
            bootstrap.render()

            val p1 = bootstrap.worldToScreenForAutomation(1080.0, 500.0)!!
            val p2 = bootstrap.worldToScreenForAutomation(1080.0, 680.0)!!
            Gdx.input.inputProcessor.keyDown(Input.Keys.F)
            Gdx.input.inputProcessor.keyUp(Input.Keys.F)
            Gdx.input.inputProcessor.touchDown(p1.first, p1.second, 0, Input.Buttons.LEFT)
            Gdx.input.inputProcessor.touchDragged(p2.first, p2.second, 0)
            bootstrap.render()
            snap("03a_pc_formation_final.png", "PC mode F drag formation preview")
            Gdx.input.inputProcessor.touchUp(p2.first, p2.second, 0, Input.Buttons.LEFT)

            session.rallyWait(Position(1200.0, 600.0), tier = RallyThresholdTier.STANDARD_85, append = true, cohortEscort = true)
            session.attackMove(Position(1460.0, 610.0), append = true, cohortEscort = true)
            enableF3BoxesVerified(bootstrap)
            repeat(520) { session.tick() }
            bootstrap.setCameraForAutomation(1120.0, 600.0, zoom = 1.15)
            snap("02_bridge_formation_rally_attack_chain.png", "Bridge -> Formation -> 85% Rally -> AttackMove chain (F3+B ON)")
        }

        // 3. Android touch formation final
        runSession(bridgeChainEntry(), touchControls = true, captureDir = captureDir, manifestLines = manifestLines) { bootstrap, session, snap ->
            session.selectBox(Position(200.0, 480.0), Position(760.0, 720.0))
            bootstrap.setCameraForAutomation(840.0, 590.0, zoom = 1.15)
            bootstrap.render()
            bootstrap.inGameScreen.mapInput.formationInput.beginFormationDeploy()
            bootstrap.render()
            val p1 = bootstrap.worldToScreenForAutomation(1060.0, 500.0)!!
            val p2 = bootstrap.worldToScreenForAutomation(1060.0, 680.0)!!
            Gdx.input.inputProcessor.touchDown(p1.first, p1.second, 0, Input.Buttons.LEFT)
            Gdx.input.inputProcessor.touchDragged(p2.first, p2.second, 0)
            Gdx.input.inputProcessor.touchUp(p2.first, p2.second, 0, Input.Buttons.LEFT)
            bootstrap.render()
            snap("03b_android_touch_formation_final.png", "Android FORCE_TOUCH MODERN shared bar + single-finger drag + action bar")
        }

        if (captureDir != null) {
            Files.createDirectories(captureDir)
            Files.write(captureDir.resolve("manifest.txt"), manifestLines, StandardCharsets.UTF_8)
        }
    }
}
