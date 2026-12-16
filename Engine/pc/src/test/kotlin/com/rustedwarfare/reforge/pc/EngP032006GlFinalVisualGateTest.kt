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
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.sim.CohortMissionKind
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
import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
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
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Final candidate real-OpenGL visual gate capturing all required cohort, formation, touch,
 * narrow-bridge East-aligned (`90°`), 100-unit patrol rotation, and rally HUD scenes:
 * 1. `01a_pc_formation_preview_capsule_and_card.png`: PC mode `F` multi-row role-layered preview with true capsule outlines & TargetModeCard.
 * 2. `01b_pc_formation_flipped180_loose.png`: PC mode `F` after `R` 180° flip + `Tab` loose spacing (`180°` + `疏散` on card).
 * 3. `01c_pc_formation_settled_f3b.png`: Post-release settled orthogonal formation (`F3+B` ON).
 * 4. `02a_android_modern_shared_bar_and_preview.png`: Android `MODERN` (`FORCE_TOUCH`) showing restored `编队` + `布阵` + `集结`, drag preview & action bar.
 * 5. `02b_android_classic_confirmed_formation_f3b.png`: Android `CLASSIC` (`FORCE_TOUCH`) after clicking real `[✓]` confirm & settling into formation (`F3+B` ON).
 * 6. `03a_bridge_approach_and_throat_fold_f3b.png`: 16 mixed vehicles folding through narrow bridge throat (`F3+B` ON).
 * 7. `03b_bridge_outlet_apron_clear_f3b.png`: Lead units clearing bridge outlet apron & fanning out (`F3+B` ON).
 * 8. `03c_bridge_16_settled_facing_east_f3b.png`: All 16 post-bridge vehicles settled in multi-row formation facing East (`90°` right) with `F3+B` ON.
 * 9. `04a_patrol_100_in_map_leg1_f3b.png` & `04b_patrol_100_in_map_rotated_f3b.png`: 100-unit in-map patrol before/after station rotation (`F3+B` ON + HUD status).
 * 10. `05_rally85_hud_progress_and_release.png`: Cross-bridge 85% rally wait HUD progress & active mission subtitle.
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

    private fun buildMap(w: Int, h: Int, withBridge: Boolean, wallCol: Int = 40, bridgeRowStart: Int = 28, bridgeRows: Int = 3): MapDefinition {
        val biomeTiles = checkNotNull(ScenarioCatalog.byId(PathfindingCorridor.SCENE_ID)).buildMap().tileSets
        val total = w * h
        val gids = IntArray(total) { 1 }
        val blocked = BooleanArray(total)
        val waterBlocked = BlockingGrid(w, h, BooleanArray(total) { true })
        if (withBridge) {
            for (r in 0 until h) {
                if (r !in bridgeRowStart until (bridgeRowStart + bridgeRows)) {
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

    private fun openFormationEntry(): ScenarioCatalogEntry {
        val map = buildMap(100, 70, withBridge = false)
        return ScenarioCatalogEntry(
            id = "cohort_final_open_formation",
            displayName = "Cohort Formation Visual",
            category = ScenarioCategory.SANDBOX_PRESET,
            family = "cohort-visual",
            group = "A",
            seed = 20320081L,
            description = "12 mixed heavy tanks + capsule artillery orthogonal formation",
            defaultSteps = 1200,
            playerCount = 2,
            startingUnitCount = 13,
            buildMap = { map },
            buildScenario = { defs ->
                val heavyId = listOf("heavyTank", "c_tank").first { it in defs }
                val artId = listOf("c_artillery", "artillery").first { it in defs }
                val artDef = defs.getValue(artId).let { d ->
                    if (d.movementCollision is MovementCollisionShape.Rectangle) d
                    else com.rustedwarfare.reforge.core.content.UnitDefinition(
                        id = d.id,
                        className = d.className,
                        radius = d.radius,
                        displayRadius = d.displayRadius,
                        totalFrames = d.totalFrames,
                        imagePath = d.imagePath,
                        imageScale = d.imageScale,
                        movement = d.movement,
                        retainedUnconsumed = d.retainedUnconsumed,
                        fogOfWarSightRange = d.fogOfWarSightRange,
                        combat = d.combat,
                        durability = d.durability,
                        movementCollision = MovementCollisionShape.Capsule(length = 40.0, width = 18.0),
                        explicitMovementCollision = true,
                    )
                }
                val enrichedDefs = defs + (artId to artDef)
                val spawns = buildList {
                    for (i in 0 until 6) {
                        add(UnitSpawn("ht-$i", "p1", heavyId, Position(520.0 + (i % 2) * 44.0, 560.0 + (i / 2) * 58.0), 0.0))
                        add(UnitSpawn("art-$i", "p1", artId, Position(380.0 + (i % 2) * 48.0, 560.0 + (i / 2) * 58.0), 0.0))
                    }
                    add(UnitSpawn("p2-dummy", "p2", heavyId, Position(1840.0, 1260.0), 180.0))
                }
                Scenario(
                    scenarioId = "cohort_final_open_formation",
                    map = map,
                    players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.NONE, "t2")),
                    unitDefinitions = enrichedDefs,
                    units = spawns,
                    coordinateModel = coordModel,
                    timeModel = timeModel,
                    movementContract = MovementContract(12.0, 4.0),
                    matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX, incomeMultiplier = 1f),
                    combatContract = CombatContract(20320081, -1, spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(), 200L),
                )
            },
        )
    }

    private fun bridge16Entry(): ScenarioCatalogEntry {
        val map = buildMap(100, 60, withBridge = true, wallCol = 40, bridgeRowStart = 28, bridgeRows = 3)
        return ScenarioCatalogEntry(
            id = "cohort_final_bridge16",
            displayName = "Narrow Bridge 16-Unit Visual",
            category = ScenarioCategory.SANDBOX_PRESET,
            family = "cohort-visual",
            group = "B",
            seed = 20320082L,
            description = "16 mixed heavy+capsule artillery crossing narrow bridge and aligning East (90 deg)",
            defaultSteps = 2200,
            playerCount = 2,
            startingUnitCount = 17,
            buildMap = { map },
            buildScenario = { defs ->
                val heavyId = listOf("heavyTank", "c_tank").first { it in defs }
                val artId = listOf("c_artillery", "artillery").first { it in defs }
                val artDef = defs.getValue(artId).let { d ->
                    if (d.movementCollision is MovementCollisionShape.Rectangle) d
                    else com.rustedwarfare.reforge.core.content.UnitDefinition(
                        id = d.id,
                        className = d.className,
                        radius = d.radius,
                        displayRadius = d.displayRadius,
                        totalFrames = d.totalFrames,
                        imagePath = d.imagePath,
                        imageScale = d.imageScale,
                        movement = d.movement,
                        retainedUnconsumed = d.retainedUnconsumed,
                        fogOfWarSightRange = d.fogOfWarSightRange,
                        combat = d.combat,
                        durability = d.durability,
                        movementCollision = MovementCollisionShape.Capsule(length = 40.0, width = 18.0),
                        explicitMovementCollision = true,
                    )
                }
                val enrichedDefs = defs + (artId to artDef)
                val spawns = buildList {
                    for (i in 0 until 8) {
                        add(UnitSpawn("ht-$i", "p1", heavyId, Position(640.0 - (i % 4) * 38.0, 520.0 + (i / 4) * 56.0), 0.0))
                        add(UnitSpawn("art-$i", "p1", artId, Position(460.0 - (i % 4) * 44.0, 520.0 + (i / 4) * 56.0), 0.0))
                    }
                    add(UnitSpawn("p2-dummy", "p2", heavyId, Position(1880.0, 1100.0), 180.0))
                }
                Scenario(
                    scenarioId = "cohort_final_bridge16",
                    map = map,
                    players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.NONE, "t2")),
                    unitDefinitions = enrichedDefs,
                    units = spawns,
                    coordinateModel = coordModel,
                    timeModel = timeModel,
                    movementContract = MovementContract(12.0, 4.0),
                    matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX, incomeMultiplier = 1f),
                    combatContract = CombatContract(20320082, -1, spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(), 200L),
                )
            },
        )
    }

    private fun patrol100Entry(): ScenarioCatalogEntry {
        val map = buildMap(120, 90, withBridge = false)
        return ScenarioCatalogEntry(
            id = "cohort_final_patrol100",
            displayName = "100-Unit In-Map Patrol Visual",
            category = ScenarioCategory.SANDBOX_PRESET,
            family = "cohort-visual",
            group = "C",
            seed = 20320083L,
            description = "100-unit multi-point in-map flexible patrol",
            defaultSteps = 1400,
            playerCount = 2,
            startingUnitCount = 101,
            buildMap = { map },
            buildScenario = { defs ->
                val tankId = listOf("tank", "c_tank", "heavyTank").first { it in defs }
                val spawns = buildList {
                    for (i in 0 until 100) {
                        add(UnitSpawn("u-$i", "p1", tankId, Position(520.0 + (i % 10) * 40.0, 620.0 + (i / 10) * 40.0), 0.0))
                    }
                    add(UnitSpawn("p2-dummy", "p2", tankId, Position(2200.0, 1650.0), 180.0))
                }
                Scenario(
                    scenarioId = "cohort_final_patrol100",
                    map = map,
                    players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.NONE, "t2")),
                    unitDefinitions = defs,
                    units = spawns,
                    coordinateModel = coordModel,
                    timeModel = timeModel,
                    movementContract = MovementContract(12.0, 4.0),
                    matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX, incomeMultiplier = 1f),
                    combatContract = CombatContract(20320083, -1, spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(), 200L),
                )
            },
        )
    }

    private fun runSession(
        entry: ScenarioCatalogEntry,
        touchControls: Boolean,
        touchPreset: TouchControlPreset = TouchControlPreset.MODERN,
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
                val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings-${entry.id}-$touchControls-$touchPreset.json"))
                settingsStore.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        inputControlMode = if (touchControls) InputControlMode.FORCE_TOUCH else InputControlMode.FORCE_DESKTOP,
                        touchControlPreset = touchPreset,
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
                    setTitle("Cohort & Formation Final Visual Gate [${entry.id}]")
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
                                        val assetIdentity = if (hasSteam) "ORIGINAL+BASE" else "BASE"
                                        drive(bootstrap, session) { fileName, note ->
                                            bootstrap.render()
                                            bootstrap.render()
                                            if (captureDir != null) {
                                                val fbW = Gdx.graphics.backBufferWidth
                                                val fbH = Gdx.graphics.backBufferHeight
                                                saveCurrentFramebufferPng(captureDir.resolve(fileName), fbW, fbH)
                                                manifestLines += "$fileName | ${fbW}x${fbH} | step=${session.observation.stepIndex} | assets=$assetIdentity | $note"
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

    private fun angleDiffDeg(a: Double, b: Double): Double = abs((((a - b) % 360.0) + 540.0) % 360.0 - 180.0)

    @Test
    fun realGlFinalGateCapture() {
        val captureDir = (System.getProperty("cohort.visual.capture.dir")
            ?: System.getProperty("eng.p032.006.capture.dir")
            ?: System.getenv("ENG_P032_006_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val candidateSha = System.getProperty("cohort.visual.candidate.sha") ?: "working-tree"
        val manifestLines = mutableListOf(
            "version=${ReforgeVersion.DISPLAY_VERSION}",
            "candidate_sha=$candidateSha",
        )

        // 1. PC multi-row role-layered capsule preview + 180 flip/spacing card + post-release settled formation
        runSession(openFormationEntry(), touchControls = false, captureDir = captureDir, manifestLines = manifestLines) { bootstrap, session, snap ->
            session.selectBox(Position(320.0, 500.0), Position(620.0, 740.0))
            assertEquals(12, session.selectedIds.size)
            bootstrap.setCameraForAutomation(700.0, 620.0, zoom = 1.15)
            bootstrap.render()

            val p1 = bootstrap.worldToScreenForAutomation(880.0, 510.0)!!
            val p2 = bootstrap.worldToScreenForAutomation(880.0, 730.0)!!
            Gdx.input.inputProcessor.keyDown(Input.Keys.F)
            Gdx.input.inputProcessor.keyUp(Input.Keys.F)
            // Switch shape LINE -> COLUMN -> RECTANGLE so multi-row role-layered formation is unmistakable.
            repeat(2) {
                Gdx.input.inputProcessor.keyDown(Input.Keys.N)
                Gdx.input.inputProcessor.keyUp(Input.Keys.N)
            }
            Gdx.input.inputProcessor.touchDown(p1.first, p1.second, 0, Input.Buttons.LEFT)
            Gdx.input.inputProcessor.touchDragged(p2.first, p2.second, 0)
            bootstrap.render()
            snap("01a_pc_formation_preview_capsule_and_card.png", "PC F-mode multi-row RECTANGLE role-layered preview with true capsule outlines & TargetModeCard")

            Gdx.input.inputProcessor.keyDown(Input.Keys.R)
            Gdx.input.inputProcessor.keyUp(Input.Keys.R)
            Gdx.input.inputProcessor.keyDown(Input.Keys.TAB)
            Gdx.input.inputProcessor.keyUp(Input.Keys.TAB)
            bootstrap.render()
            snap("01b_pc_formation_flipped180_loose.png", "PC F-mode after R 180° flip + Tab loose spacing (card shows 疏散 · 180°)")

            // Flip back to East-facing, release mouse to commit, and advance until all 12 units truly settle in formation!
            Gdx.input.inputProcessor.keyDown(Input.Keys.R)
            Gdx.input.inputProcessor.keyUp(Input.Keys.R)
            Gdx.input.inputProcessor.touchUp(p2.first, p2.second, 0, Input.Buttons.LEFT)
            for (t in 0 until 1800) {
                session.tick()
                if (t >= 300 && t % 25 == 0) {
                    val own = session.observation.units.filter { it.ownerPlayerId == "p1" && it.alive }
                    val allIdleAndAligned = own.all { it.tasks.isEmpty() && angleDiffDeg(90.0, it.heading) <= 8.0 }
                    if (allIdleAndAligned) break
                }
            }
            val settledOwn = session.observation.units.filter { it.ownerPlayerId == "p1" && it.alive }
            val settledAligned = settledOwn.count { angleDiffDeg(90.0, it.heading) <= 12.0 && it.position.x >= 680.0 }
            assertEquals(12, settledAligned, "All 12 PC formation units must deploy & align East (90°)")
            session.select(Position(-9999.0, -9999.0), SelectionMode.REPLACE)
            enableF3BoxesVerified(bootstrap)
            bootstrap.setCameraForAutomation(840.0, 620.0, zoom = 1.25)
            snap("01c_pc_formation_settled_f3b.png", "PC post-release settled multi-row formation with capsule artillery behind heavy tanks (F3+B ON)")
        }

        // 2a. Android MODERN touch: restored one-shot escort + 布阵 + 集结 + drag preview + action bar
        runSession(openFormationEntry(), touchControls = true, touchPreset = TouchControlPreset.MODERN, captureDir = captureDir, manifestLines = manifestLines) { bootstrap, session, snap ->
            session.selectBox(Position(320.0, 500.0), Position(620.0, 740.0))
            bootstrap.setCameraForAutomation(700.0, 620.0, zoom = 1.15)
            bootstrap.render()
            @Suppress("UNCHECKED_CAST")
            val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
            assertTrue(uiButtons.keys.any { it.contains("choose-formation-move") }, "Touch MODERN bar must expose restored choose-formation-move: ${uiButtons.keys}")
            assertTrue(uiButtons.keys.any { it.contains("choose-rally-wait") }, "Touch MODERN bar must expose choose-rally-wait: ${uiButtons.keys}")
            val deployBtn = assertNotNull(uiButtons.keys.firstOrNull { it.contains("choose-formation-deploy") })
            clickUiButton(bootstrap, deployBtn)
            bootstrap.render()

            val p1 = bootstrap.worldToScreenForAutomation(860.0, 520.0)!!
            val p2 = bootstrap.worldToScreenForAutomation(860.0, 720.0)!!
            Gdx.input.inputProcessor.touchDown(p1.first, p1.second, 0, Input.Buttons.LEFT)
            Gdx.input.inputProcessor.touchDragged(p2.first, p2.second, 0)
            Gdx.input.inputProcessor.touchUp(p2.first, p2.second, 0, Input.Buttons.LEFT)
            bootstrap.render()
            snap("02a_android_modern_shared_bar_and_preview.png", "Android MODERN touch: restored 编队 + 布阵 + 集结 shared bar, capsule drag preview & bottom-right action bar")
        }

        // 2b. Android CLASSIC touch: real [✓] confirm button -> truly settled formation
        runSession(openFormationEntry(), touchControls = true, touchPreset = TouchControlPreset.CLASSIC, captureDir = captureDir, manifestLines = manifestLines) { bootstrap, session, snap ->
            session.selectBox(Position(320.0, 500.0), Position(620.0, 740.0))
            bootstrap.setCameraForAutomation(700.0, 620.0, zoom = 1.15)
            bootstrap.render()
            @Suppress("UNCHECKED_CAST")
            val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
            assertTrue(uiButtons.keys.any { it.contains("choose-formation-move") }, "Touch CLASSIC bar must expose restored choose-formation-move")
            val deployBtn = assertNotNull(uiButtons.keys.firstOrNull { it.contains("choose-formation-deploy") })
            clickUiButton(bootstrap, deployBtn)
            bootstrap.render()

            val p1 = bootstrap.worldToScreenForAutomation(860.0, 520.0)!!
            val p2 = bootstrap.worldToScreenForAutomation(860.0, 720.0)!!
            Gdx.input.inputProcessor.touchDown(p1.first, p1.second, 0, Input.Buttons.LEFT)
            Gdx.input.inputProcessor.touchDragged(p2.first, p2.second, 0)
            Gdx.input.inputProcessor.touchUp(p2.first, p2.second, 0, Input.Buttons.LEFT)
            bootstrap.render()
            clickUiButton(bootstrap, "touch-place-confirm")
            for (t in 0 until 1800) {
                session.tick()
                if (t >= 300 && t % 25 == 0) {
                    val own = session.observation.units.filter { it.ownerPlayerId == "p1" && it.alive }
                    val allIdleAndAligned = own.all { it.tasks.isEmpty() && angleDiffDeg(90.0, it.heading) <= 8.0 }
                    if (allIdleAndAligned) break
                }
            }
            enableF3BoxesVerified(bootstrap)
            bootstrap.setCameraForAutomation(840.0, 620.0, zoom = 1.25)
            snap("02b_android_classic_confirmed_formation_f3b.png", "Android CLASSIC touch: confirmed via real [✓] button & settled in formation (F3+B ON)")
        }

        // 3. Narrow bridge 16-vehicle 3-stage fold -> apron clear -> post-bridge settled facing RIGHT (90° East) + Rally HUD progress
        runSession(bridge16Entry(), touchControls = false, captureDir = captureDir, manifestLines = manifestLines) { bootstrap, session, snap ->
            session.selectBox(Position(260.0, 440.0), Position(700.0, 700.0))
            assertEquals(16, session.selectedIds.size)
            val spec = FormationSpec(
                lineStart = Position(1140.0, 440.0),
                lineEnd = Position(1140.0, 760.0),
                shape = FormationShape.RECTANGLE,
                spacing = FormationSpacingTier.STANDARD,
                assignment = FormationAssignmentStrategy.ROLE_LAYERED,
            )
            val plan = session.previewFormation(spec)
            assertTrue(angleDiffDeg(90.0, plan.facingAngle) < 1.0, "Bridge formation must face 90° East, got ${plan.facingAngle}")
            session.deployFormation(spec, orderKind = UnitTaskKind.MOVE, append = false, cohortEscort = true)
            enableF3BoxesVerified(bootstrap)

            // Wait until lead units enter the narrow bridge throat (x >= 780) for stage 1 capture.
            for (t in 0 until 1400) {
                session.tick()
                if (t % 15 == 0) {
                    val inThroat = session.observation.units.count { it.ownerPlayerId == "p1" && it.alive && it.position.x >= 780.0 }
                    if (inThroat >= 2) break
                }
            }
            bootstrap.setCameraForAutomation(820.0, 580.0, zoom = 1.15)
            snap("03a_bridge_approach_and_throat_fold_f3b.png", "16 mixed vehicles folding through narrow bridge throat (F3+B ON)")

            // Wait until >= 7 units clear east of bridge (x >= 880) while others fan out for stage 2 capture.
            for (t in 0 until 1600) {
                session.tick()
                if (t % 15 == 0) {
                    val eastCleared = session.observation.units.count { it.ownerPlayerId == "p1" && it.alive && it.position.x >= 880.0 }
                    if (eastCleared >= 7) break
                }
            }
            bootstrap.setCameraForAutomation(940.0, 580.0, zoom = 1.15)
            snap("03b_bridge_outlet_apron_clear_f3b.png", "Lead units clearing bridge outlet apron & spreading out (F3+B ON)")

            // Wait until all 16 units cross, settle in slots, and align facing RIGHT (90° East).
            for (t in 0 until 3200) {
                session.tick()
                if (t >= 200 && t % 25 == 0) {
                    val own = session.observation.units.filter { it.ownerPlayerId == "p1" && it.alive }
                    val crossed = own.count { it.position.x >= 880.0 }
                    val aligned = own.count { it.tasks.isEmpty() && angleDiffDeg(90.0, it.heading) <= 8.0 }
                    if (crossed == 16 && aligned >= 15) break
                }
            }
            val endOwn = session.observation.units.filter { it.ownerPlayerId == "p1" && it.alive }
            val facingEastCount = endOwn.count { angleDiffDeg(90.0, it.heading) <= 12.0 }
            assertTrue(facingEastCount >= 14, "Expected >= 14/16 post-bridge units truly aligned to 90° East, got $facingEastCount")
            session.select(Position(-9999.0, -9999.0), SelectionMode.REPLACE)
            bootstrap.setCameraForAutomation(1080.0, 600.0, zoom = 1.25)
            snap("03c_bridge_16_settled_facing_east_f3b.png", "16 post-bridge vehicles settled in multi-row formation truly facing RIGHT 90° East (F3+B ON)")

            // Now select all 16 & issue an 85% rally wait + follow-up move to capture readable Rally HUD progress!
            session.selectBox(Position(860.0, 320.0), Position(1320.0, 880.0))
            assertTrue(session.selectedIds.size >= 14, "Expected >= 14 post-bridge units selected for Rally HUD capture, got ${session.selectedIds.size}")
            session.rallyWait(Position(1420.0, 600.0), tier = RallyThresholdTier.STANDARD_85, append = false, cohortEscort = true)
            session.attackMove(Position(1680.0, 600.0), append = true, cohortEscort = true)
            repeat(120) { session.tick() }
            bootstrap.setCameraForAutomation(1280.0, 600.0, zoom = 1.15)
            snap("05_rally85_hud_progress_and_release.png", "Active 85% rally wait HUD progress & mission status subtitle in sidebar")
        }

        // 4. 100-unit in-map multi-lap patrol before & after collective station rotation
        runSession(patrol100Entry(), touchControls = false, captureDir = captureDir, manifestLines = manifestLines) { bootstrap, session, snap ->
            session.selectBox(Position(460.0, 560.0), Position(980.0, 1080.0))
            assertEquals(100, session.selectedIds.size)
            session.patrol(Position(1240.0, 820.0), append = false, cohortEscort = true)
            session.patrol(Position(720.0, 820.0), append = true, cohortEscort = true)
            enableF3BoxesVerified(bootstrap)

            repeat(280) { session.tick() }
            bootstrap.setCameraForAutomation(1020.0, 820.0, zoom = 0.85)
            snap("04a_patrol_100_in_map_leg1_f3b.png", "100-unit in-map patrol advancing to leg 1 with HUD status (F3+B ON)")

            var rotated = false
            for (s in 0 until 1400) {
                session.tick()
                val m = session.observation.cohortMissions.firstOrNull { it.kind == CohortMissionKind.PATROL }
                if (m != null && (m.currentLegIndex >= 1 || m.lapIndex >= 1)) {
                    rotated = true
                    if (s >= 180) break
                }
            }
            assertTrue(rotated, "100-unit in-map visual patrol must collectively rotate to leg 2")
            repeat(120) { session.tick() }
            bootstrap.setCameraForAutomation(1020.0, 820.0, zoom = 0.85)
            snap("04b_patrol_100_in_map_rotated_f3b.png", "100-unit in-map patrol after collective station rotation heading to leg 2 (F3+B ON)")
        }

        if (captureDir != null) {
            Files.createDirectories(captureDir)
            Files.write(captureDir.resolve("manifest.txt"), manifestLines, StandardCharsets.UTF_8)
        }
    }
}
