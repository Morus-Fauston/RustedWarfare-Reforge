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
import com.rustedwarfare.reforge.core.sim.FormationAssignmentStrategy
import com.rustedwarfare.reforge.core.sim.FormationShape
import com.rustedwarfare.reforge.core.sim.FormationSpacingTier
import com.rustedwarfare.reforge.core.sim.FormationSpec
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
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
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
 * Real-OpenGL 3-stage visual capture for narrow-bridge formation folding & post-bridge alignment:
 * 1. `01_bridge_approach_and_throat_folding.png`: Mixed squad approaching & filing through narrow bridge throat (`F3+B` ON).
 * 2. `02_outlet_apron_clearing_and_spreading.png`: Lead units clearing outlet apron and fanning out (`F3+B` ON).
 * 3. `03_post_bridge_formation_aligned_f3b.png`: All units across bridge settled in orthogonal formation with aligned headings (`F3+B` ON).
 */
@Tag("gl-visual")
class EngP032005GlNarrowBridgeFormationCaptureTest {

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
        bootstrap.inGameScreen.debugLayerState = bootstrap.inGameScreen.debugLayerState.copy(
            enabled = true,
            showBoxes = true,
        )
        bootstrap.render()
        @Suppress("UNCHECKED_CAST")
        val dbg = bootstrap.automationStatus()["debugLayer"] as? Map<String, Any?>
        assertTrue(dbg?.get("enabled") == true && dbg["showBoxes"] == true, "F3+B collision overlay failed: $dbg")
    }

    private fun narrowBridgeMap(w: Int = 90, h: Int = 60, bridgeRowStart: Int = 28, bridgeTiles: Int = 4): MapDefinition {
        val biomeTiles = checkNotNull(ScenarioCatalog.byId(PathfindingCorridor.SCENE_ID)).buildMap().tileSets
        val total = w * h
        val gids = IntArray(total) { 1 }
        val wallCol = 42
        val blocked = BooleanArray(total)
        val waterBlocked = BlockingGrid(w, h, BooleanArray(total) { true })
        for (r in 0 until h) {
            if (r !in bridgeRowStart until (bridgeRowStart + bridgeTiles)) {
                blocked[r * w + wallCol] = true
                blocked[r * w + wallCol + 1] = true
                gids[r * w + wallCol] = 3
                gids[r * w + wallCol + 1] = 3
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

    private fun bridgeEntry(): ScenarioCatalogEntry {
        val map = narrowBridgeMap()
        return ScenarioCatalogEntry(
            id = "cohort_narrow_bridge_visual",
            displayName = "Narrow Bridge Formation Visual",
            category = ScenarioCategory.SANDBOX_PRESET,
            family = "cohort-visual",
            group = "A",
            seed = 2032005L,
            description = "16 mixed heavy+artillery crossing 2-tile bridge and deploying orthogonal formation",
            defaultSteps = 2000,
            playerCount = 2,
            startingUnitCount = 17,
            buildMap = { map },
            buildScenario = { defs ->
                val heavyId = listOf("heavyTank", "c_tank").first { it in defs }
                val artId = listOf("c_artillery", "artillery").first { it in defs }
                val spawns = buildList {
                    for (i in 0 until 8) {
                        add(UnitSpawn("ht-$i", "p1", heavyId, Position(680.0 - i * 28.0, 560.0 + (i % 2) * 56.0), 0.0))
                        add(UnitSpawn("art-$i", "p1", artId, Position(440.0 - i * 28.0, 560.0 + (i % 2) * 56.0), 0.0))
                    }
                    add(UnitSpawn("p2-dummy", "p2", heavyId, Position(1720.0, 1120.0), 180.0))
                }
                Scenario(
                    scenarioId = "narrow_bridge_formation_visual",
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
                        2032005,
                        -1,
                        spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
                        200L,
                    ),
                )
            },
        )
    }

    @Test
    fun realGlNarrowBridgeThreeStageVisualCapture() {
        val captureDir = (System.getProperty("eng.p032.005.capture.dir") ?: System.getenv("ENG_P032_005_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val manifestLines = mutableListOf<String>()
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
                val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings-bridge-formation.json"))
                settingsStore.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        inputControlMode = InputControlMode.FORCE_DESKTOP,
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
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    userSettingsStore = settingsStore,
                    initialCatalogEntryOverride = bridgeEntry(),
                )
                val failure = AtomicReference<Throwable?>(null)
                var phase = 0
                var frameCount = 0
                var loadNanos = 0L
                val cfg = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("Narrow Bridge 3-Stage GL Visual Gate")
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
                                        session.selectBox(Position(180.0, 480.0), Position(760.0, 720.0))
                                        val spec = FormationSpec(
                                            lineStart = Position(1120.0, 420.0),
                                            lineEnd = Position(1120.0, 780.0),
                                            shape = FormationShape.RECTANGLE,
                                            spacing = FormationSpacingTier.STANDARD,
                                            assignment = FormationAssignmentStrategy.ROLE_LAYERED,
                                        )
                                        session.deployFormation(spec, orderKind = UnitTaskKind.MOVE, cohortEscort = true)
                                        session.select(Position(-9999.0, -9999.0), SelectionMode.REPLACE)
                                        enableF3BoxesVerified(bootstrap)

                                        fun snap(fileName: String, note: String, camX: Double, camY: Double, zoom: Double) {
                                            bootstrap.setCameraForAutomation(camX, camY, zoom = zoom)
                                            bootstrap.render()
                                            bootstrap.render()
                                            if (captureDir != null) {
                                                val fbW = Gdx.graphics.backBufferWidth
                                                val fbH = Gdx.graphics.backBufferHeight
                                                saveCurrentFramebufferPng(captureDir.resolve(fileName), fbW, fbH)
                                                manifestLines += "$fileName | ${fbW}x${fbH} | step=${session.observation.stepIndex} | $note"
                                            }
                                        }

                                        // Stage 1: approaching and filing through narrow bridge throat
                                        repeat(210) { session.tick() }
                                        snap("01_bridge_approach_and_throat_folding.png", "Stage 1: approaching & filing through narrow bridge throat (F3+B ON)", 820.0, 590.0, 1.25)

                                        // Stage 2: lead units clearing outlet apron & fanning out
                                        repeat(240) { session.tick() }
                                        snap("02_outlet_apron_clearing_and_spreading.png", "Stage 2: lead units clearing outlet apron & spreading to slots (F3+B ON)", 980.0, 590.0, 1.25)

                                        // Stage 3: settled in orthogonal formation & heading aligned
                                        var prevPos = session.observation.units.filter { it.ownerPlayerId == "p1" }.associate { it.unitId to it.position }
                                        var settled = 0
                                        for (step in 0 until 8500) {
                                            session.tick()
                                            val own = session.observation.units.filter { it.ownerPlayerId == "p1" }
                                            if (step >= 120 && own.all { it.position.x >= 960.0 }) {
                                                val still = own.all { u ->
                                                    val p = prevPos[u.unitId] ?: u.position
                                                    kotlin.math.hypot(u.position.x - p.x, u.position.y - p.y) < 0.05
                                                }
                                                settled = if (still) settled + 1 else 0
                                                if (settled >= 12) break
                                            }
                                            prevPos = own.associate { it.unitId to it.position }
                                        }
                                        val finalOwn = session.observation.units.filter { it.ownerPlayerId == "p1" }
                                        val crossed = finalOwn.count { it.position.x >= 960.0 }
                                        val westDetails = finalOwn.filter { it.position.x < 960.0 }
                                            .joinToString { "${it.unitId}@(${it.position.x.toInt()},${it.position.y.toInt()})[t=${it.tasks.size}]" }
                                        assertTrue(crossed == 16, "Expected all 16/16 units across bridge in Stage 3, got $crossed; west=$westDetails")
                                        snap("03_post_bridge_formation_aligned_f3b.png", "Stage 3: 16/16 p1 units across bridge settled & aligned in formation (F3+B ON; +1 distant p2 dummy)", 1100.0, 590.0, 1.25)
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

        if (captureDir != null) {
            Files.createDirectories(captureDir)
            Files.write(captureDir.resolve("manifest.txt"), manifestLines, StandardCharsets.UTF_8)
        }
    }
}
