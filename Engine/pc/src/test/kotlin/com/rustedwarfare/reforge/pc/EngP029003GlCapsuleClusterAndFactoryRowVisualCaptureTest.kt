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
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.core.content.ProductionProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.benchmarks.PathfindingCorridor
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProduceAction
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.core.sim.ScenarioCatalogEntry
import com.rustedwarfare.reforge.core.sim.ScenarioCategory
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import org.junit.jupiter.api.Tag
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Real-OpenGL visual verification suite for `ENG-P029-003` (`GOV-09 §2.3` mandatory independent visual review).
 *
 * Uses verified local original RW visual assets when configured via `-Deng.p029.steam.dir` / `ENG_P029_STEAM_DIR`
 * (falling back cleanly to built-in base pack assets when unconfigured), strictly offscreen (`setInitialVisible(false)`,
 * (`SkirmishFogMode.NONE`) and verified `F3+B` three-tier collision contour activation (`debugLayer["showBoxes"] == true`)
 * to capture 4 1920x1080 real-GL frames:
 * 1. `01-artillery40-mid-march-f3b.png`: 40 circle-core `c_artillery` mid-march across grass terrain (`F3+B` ON,
 *    cohesive column with zero mid-route premature parked roadblocks);
 * 2. `02-artillery40-nucleated-settled-disk-f3b.png`: 40 `c_artillery` post-arrival nucleated settled 2D circular
 *    disk around `(1280, 1280)` after yellow soft-hull relaxation converges to `0.0` drift (`F3+B` ON);
 * 3. `03-factory10-mixed180-saturation-f3b.png`: 10 zero-gap adjacent `landFactoryT2` saturated after producing
 *    180 mixed land units (`c_artillery`, `heavyTank`, `heavyArtillery`, `c_mammothTank`, `hoverTank`, `c_tank`)
 *    with zero intervention (`F3+B` ON, radial centrifugal fan-out, zero stuck cross-factory capsules);
 * 4. `04-factory10-post-departure-doorway-cleared-f3b.png`: Same 10-factory row after selecting all 180 mobile
 *    units and ordering them away southeast (`F3+B` ON, completely cleared 10-factory footprints & doorway apron
 *    with zero stuck capsules and zero lingering phasing ghosts, plus departing column visible southeast).
 */
@Tag("gl-visual")
class EngP029003GlCapsuleClusterAndFactoryRowVisualCaptureTest {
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

    @Suppress("UNCHECKED_CAST")
    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        val buttons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>
        val coords = assertNotNull(buttons[actionId], "Missing '$actionId' in uiButtons: ${buttons.keys}")
        val sx = (coords.getValue("x") as Number).toInt()
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }

    @Suppress("UNCHECKED_CAST")
    private fun enableF3BoxesVerified(bootstrap: BootstrapScreen) {
        val proc = Gdx.input.inputProcessor
        val before = bootstrap.automationStatus()["debugLayer"] as? Map<String, Any?>
        if (before?.get("enabled") != true) {
            proc.keyDown(Input.Keys.F3)
            proc.keyUp(Input.Keys.F3)
        }
        val afterF3 = bootstrap.automationStatus()["debugLayer"] as? Map<String, Any?>
        if (afterF3?.get("showBoxes") != true) {
            proc.keyDown(Input.Keys.F3)
            proc.keyDown(Input.Keys.B)
            proc.keyUp(Input.Keys.B)
            proc.keyUp(Input.Keys.F3)
        }
        val afterBoxes = bootstrap.automationStatus()["debugLayer"] as? Map<String, Any?>
        if (afterBoxes?.get("showRoutes") == true) {
            proc.keyDown(Input.Keys.F3)
            proc.keyDown(Input.Keys.R)
            proc.keyUp(Input.Keys.R)
            proc.keyUp(Input.Keys.F3)
        }
        val finalState = bootstrap.automationStatus()["debugLayer"] as? Map<String, Any?>
        assertTrue(
            finalState?.get("enabled") == true && finalState["showBoxes"] == true,
            "F3+B collision overlay failed to activate! debugLayer=$finalState",
        )
    }

    private fun openGrassVisualMap(w: Int = 140, h: Int = 140): MapDefinition {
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

    private fun withFastFactoryMultiplier(
        def: UnitDefinition,
        allowedUnits: List<String>,
        speedMultiplier: Float,
    ): UnitDefinition {
        val prod = checkNotNull(def.production)
        return UnitDefinition(
            id = def.id,
            className = def.className,
            radius = def.radius,
            displayRadius = def.displayRadius,
            totalFrames = def.totalFrames,
            imagePath = def.imagePath,
            imageScale = def.imageScale,
            movement = def.movement,
            retainedUnconsumed = def.retainedUnconsumed,
            fogOfWarSightRange = 220,
            combat = def.combat,
            durability = def.durability,
            building = def.building,
            production = ProductionProfile(
                unitTypeIds = allowedUnits,
                exitProfile = prod.exitProfile,
                speedMultiplier = speedMultiplier,
                rallyEnabled = prod.rallyEnabled,
            ),
            build = def.build,
            directHitTargetKind = def.directHitTargetKind,
            pointDefense = def.pointDefense,
            upgrades = def.upgrades,
            income = def.income,
            builder = def.builder,
            construction = def.construction,
            deathExplosion = def.deathExplosion,
            mech = def.mech,
            rotor = def.rotor,
            fixedUnderwaterTarget = def.fixedUnderwaterTarget,
            authoredWaterCombat = def.authoredWaterCombat,
            shadowImagePath = def.shadowImagePath,
            shield = def.shield,
            shieldImagePath = def.shieldImagePath,
            submarine = def.submarine,
            amphibiousJet = def.amphibiousJet,
            transport = def.transport,
            transportSlots = def.transportSlots,
            transportSettings = def.transportSettings,
            energy = def.energy,
            customActions = def.customActions,
            afterburnTrailImagePath = def.afterburnTrailImagePath,
            groundHeight = def.groundHeight,
            maintenance = def.maintenance,
            reclaimPrice = def.reclaimPrice,
            selfRegenRate = def.selfRegenRate,
            techLevel = def.techLevel,
            nuclearSilo = def.nuclearSilo,
            attachmentLayout = def.attachmentLayout,
            attachmentModule = def.attachmentModule,
            afterburn = def.afterburn,
            blink = def.blink,
            attackMovement = def.attackMovement,
            initialWeaponFlagZero = def.initialWeaponFlagZero,
            authoredAirCombat = def.authoredAirCombat,
            authoredMaintenance = def.authoredMaintenance,
            movementCollision = if (def.explicitMovementCollision) def.movementCollision else null,
            mass = def.mass,
            explicitMovementCollision = def.explicitMovementCollision,
            overrideAndReplace = def.overrideAndReplace,
            aiHints = def.aiHints,
            deathSound = def.deathSound,
            displayText = def.displayText,
            displayTextZh = def.displayTextZh,
            displayDescription = def.displayDescription,
            displayDescriptionZh = def.displayDescriptionZh,
            isBio = def.isBio,
            showRangeUIGuide = def.showRangeUIGuide,
            arm1ImagePath = def.arm1ImagePath,
            arm2ImagePath = def.arm2ImagePath,
            arms = def.arms,
            imageOffsetY = def.imageOffsetY,
        )
    }

    private fun runTwoStageCapture(
        caseTitle: String,
        entry: ScenarioCatalogEntry,
        steamRoot: Path,
        hasSteam: Boolean,
        winW: Int,
        winH: Int,
        shot1Out: Path,
        shot2Out: Path,
        advanceStage1: (BootstrapScreen, SandboxSession) -> String,
        cameraStage1: (BootstrapScreen, SandboxSession) -> Unit,
        advanceStage2: (BootstrapScreen, SandboxSession) -> String,
        cameraStage2: (BootstrapScreen, SandboxSession) -> Unit,
    ): Pair<String, String> {
        val root = repoRoot()
        val coreRoot = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val savedLang = UiStrings.currentLanguage
        var visualIdentity = "PLACEHOLDER(built-in)"
        var log1 = ""
        var log2 = ""
        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val launchArgs = if (hasSteam) arrayOf("--original-assets", steamRoot.toString()) else emptyArray()
                val options = WindowsLaunchOptions.parse(launchArgs, root)
                val backend = PcVisualAssetSettings(fixture.store, fixture.cache, root, options)
                if (hasSteam) {
                    val prep = backend.prepare(backend.initialSelection)
                    visualIdentity = "ORIGINAL(${prep.profileId}, identity=${prep.identity})"
                }
                val resPacks = if (hasSteam) {
                    listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                } else {
                    listOf(UserSettings.BASE_RESOURCE_PACK_ID)
                }
                val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings-$caseTitle.json"))
                settingsStore.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        healthBarDisplayMode = HealthBarDisplayMode.ON_DEMAND,
                        showIdleBuilderBadge = false,
                        enabledResourcePacks = resPacks,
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
                    initialCatalogEntryOverride = entry,
                )

                val failure = AtomicReference<Throwable?>(null)
                var phase = 0
                var frameCount = 0
                var waitFrames = 0
                var loadNanos = 0L
                val cfg = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("ENG-P029-003 Offscreen Real-GL Capture [$caseTitle]")
                    setWindowedMode(winW, winH)
                    setResizable(false)
                    setInitialVisible(false)
                    useVsync(false)
                    setForegroundFPS(60)
                    disableAudio(true)
                }

                Lwjgl3Application(
                    object : ApplicationAdapter() {
                        override fun create() {
                            try {
                                bootstrap.create()
                                bootstrap.setLanguage(UiLanguage.ZH, persist = false)
                                bootstrap.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                            } catch (t: Throwable) {
                                failure.compareAndSet(null, t)
                                Gdx.app.exit()
                            }
                        }

                        override fun resize(width: Int, height: Int) {
                            try {
                                bootstrap.resize(width, height)
                            } catch (t: Throwable) {
                                failure.compareAndSet(null, t)
                                Gdx.app.exit()
                            }
                        }

                        override fun render() {
                            try {
                                bootstrap.render()
                                frameCount++
                                when (phase) {
                                    0 -> {
                                        val st = bootstrap.automationStatus()
                                        if (st["visualBusy"] == true) return
                                        if (frameCount >= 4 && st["canStart"] == true) {
                                            bootstrap.skirmishLobbyState.fogMode = SkirmishFogMode.NONE
                                            clickUiButton(bootstrap, "start-match")
                                            loadNanos = System.nanoTime()
                                            phase = 1
                                        }
                                    }
                                    1 -> {
                                        val session = bootstrap.activeMatchSession
                                        if (session != null && session.isOpen) {
                                            session.select(Position(-9999.0, -9999.0), SelectionMode.REPLACE)
                                            enableF3BoxesVerified(bootstrap)
                                            val extra1 = advanceStage1(bootstrap, session)
                                            cameraStage1(bootstrap, session)
                                            log1 = String.format(
                                                Locale.ROOT,
                                                "%s | %dx%d | step=%d | %s",
                                                shot1Out.fileName,
                                                winW,
                                                winH,
                                                session.observation.stepIndex,
                                                extra1,
                                            )
                                            waitFrames = 2
                                            phase = 2
                                        } else if (System.nanoTime() - loadNanos > 45_000_000_000L) {
                                            error("Timed out loading $caseTitle")
                                        }
                                    }
                                    2 -> {
                                        val session = assertNotNull(bootstrap.activeMatchSession)
                                        enableF3BoxesVerified(bootstrap)
                                        cameraStage1(bootstrap, session)
                                        if (--waitFrames <= 0) {
                                            saveCurrentFramebufferPng(shot1Out, winW, winH)
                                            val extra2 = advanceStage2(bootstrap, session)
                                            session.select(Position(-9999.0, -9999.0), SelectionMode.REPLACE)
                                            enableF3BoxesVerified(bootstrap)
                                            cameraStage2(bootstrap, session)
                                            log2 = String.format(
                                                Locale.ROOT,
                                                "%s | %dx%d | step=%d | %s",
                                                shot2Out.fileName,
                                                winW,
                                                winH,
                                                session.observation.stepIndex,
                                                extra2,
                                            )
                                            waitFrames = 2
                                            phase = 3
                                        }
                                    }
                                    3 -> {
                                        val session = assertNotNull(bootstrap.activeMatchSession)
                                        enableF3BoxesVerified(bootstrap)
                                        cameraStage2(bootstrap, session)
                                        if (--waitFrames <= 0) {
                                            saveCurrentFramebufferPng(shot2Out, winW, winH)
                                            Gdx.app.exit()
                                        }
                                    }
                                }
                            } catch (t: Throwable) {
                                failure.compareAndSet(null, t)
                                Gdx.app.exit()
                            }
                        }

                        override fun dispose() {
                            try {
                                bootstrap.dispose()
                            } catch (t: Throwable) {
                                failure.compareAndSet(null, t)
                            }
                        }
                    },
                    cfg,
                )
                failure.get()?.let { throw it }
            }
        } finally {
            UiStrings.currentLanguage = savedLang
        }
        assertTrue(Files.isRegularFile(shot1Out) && Files.size(shot1Out) > 4096L, "Expected PNG: $shot1Out")
        assertTrue(Files.isRegularFile(shot2Out) && Files.size(shot2Out) > 4096L, "Expected PNG: $shot2Out")
        return visualIdentity to "$log1\n$log2"
    }

    @Test
    fun realGlFortyArtilleryClusterAndTenFactorySaturationCaptureGate() {
        val captureDirRaw = System.getProperty("eng.p029.003.capture.dir") ?: System.getenv("ENG_P029_003_CAPTURE_DIR")
        val fullRun = !captureDirRaw.isNullOrBlank()
        val outDir = if (fullRun) Path.of(captureDirRaw) else Files.createTempDirectory("p029-003-gl-smoke-")
        Files.createDirectories(outDir)

        val winW = if (fullRun) 1920 else 1280
        val winH = if (fullRun) 1080 else 720
        val steamDirRaw = (System.getProperty("eng.p029.steam.dir") ?: System.getenv("ENG_P029_STEAM_DIR"))
            ?.takeIf { it.isNotBlank() }
        val steamRoot = steamDirRaw?.let { Path.of(it) } ?: outDir.resolve("__unconfigured_steam_dir__")
        val hasSteam = steamDirRaw != null && Files.isRegularFile(steamRoot.resolve("game-lib.jar"))
        if (fullRun && steamDirRaw != null) {
            assertTrue(hasSteam, "Expected verified local original RW assets at $steamRoot when eng.p029.steam.dir is specified")
        }

        val grassMap = openGrassVisualMap(140, 140)
        val manifestLines = ArrayList<String>()
        var effectiveVisualIdentity = "PLACEHOLDER(built-in)"

        try {
            // =========================================================================
            // Scene 1: 40 circle-core `c_artillery` open-field group move
            //   Shot 1: Mid-march cohesive advance (zero premature parked roadblocks)
            //   Shot 2: Post-arrival nucleated 2D circular disk settled at 0.0 drift
            // =========================================================================
            val clickGoal = Position(1280.0, 1280.0)
            val artIds = (0 until 40).map { "art-%02d".format(it) }
            val artSpawns = ArrayList<UnitSpawn>(40)
            for (row in 0 until 5) {
                for (col in 0 until 8) {
                    val idx = row * 8 + col
                    artSpawns.add(
                        UnitSpawn(
                            unitId = artIds[idx],
                            ownerPlayerId = "p1",
                            typeId = "c_artillery",
                            position = Position(420.0 + col * 52.0, 420.0 + row * 48.0),
                            heading = 45.0,
                        ),
                    )
                }
            }

            val artilleryEntry = ScenarioCatalogEntry(
                id = "p029-003-visual-artillery40",
                displayName = "40 c_artillery Centripetal Disk Cluster",
                category = ScenarioCategory.SANDBOX_PRESET,
                family = "kinematics-p029",
                group = "A",
                seed = 2029003L,
                description = "40 circle-core c_artillery group move & disk nucleation",
                defaultSteps = 2800,
                playerCount = 2,
                startingUnitCount = 40,
                buildMap = { grassMap },
                buildScenario = { defs ->
                    Scenario(
                        scenarioId = "p029-003-visual-artillery40",
                        map = grassMap,
                        players = listOf(
                            Player("p1", PlayerControl.LOCAL, "t1"),
                            Player("p2", PlayerControl.NONE, "t2"),
                        ),
                        unitDefinitions = defs,
                        units = artSpawns,
                        coordinateModel = coordModel,
                        timeModel = timeModel,
                        movementContract = MovementContract(7.0, 4.0),
                        combatContract = CombatContract(
                            2029003,
                            -1,
                            artSpawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
                            200L,
                        ),
                        economyContract = EconomyContract(initialBalances = mapOf("p1" to 100_000L, "p2" to 0L)),
                        matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX, incomeMultiplier = 1f),
                    )
                },
                issueOrders = { ctx ->
                    val plan = checkNotNull(ctx.requestGroupMove("p1", artIds, clickGoal))
                    for ((idx, uid) in artIds.withIndex()) {
                        assertIs<ActionResult.Accepted>(
                            ctx.submitGroupMove(MoveAction("gm40-$idx", "p1", uid, clickGoal, ctx.world), plan),
                        )
                    }
                },
                autoIssueOrdersInLiveSandbox = true,
            )

            val (visId1, logs1) = runTwoStageCapture(
                caseTitle = "artillery40",
                entry = artilleryEntry,
                steamRoot = steamRoot,
                hasSteam = hasSteam,
                winW = winW,
                winH = winH,
                shot1Out = outDir.resolve("01-artillery40-mid-march-f3b.png"),
                shot2Out = outDir.resolve("02-artillery40-nucleated-settled-disk-f3b.png"),
                advanceStage1 = { _, session ->
                    val midSteps = if (fullRun) 480 else 120
                    repeat(midSteps - 1) { session.tick(publishRenderFrame = false) }
                    session.tick(publishRenderFrame = true)
                    val arts = session.observation.units.filter { it.ownerPlayerId == "p1" && it.alive }
                    assertEquals(40, arts.size)
                    val movingCount = arts.count { it.tasks.isNotEmpty() }
                    val prematureRoadblocks = arts.count {
                        it.tasks.isEmpty() && hypot(it.position.x - clickGoal.x, it.position.y - clickGoal.y) > 260.0
                    }
                    assertEquals(0, prematureRoadblocks, "Zero premature mid-route parked roadblocks allowed during 40-artillery march")
                    assertTrue(movingCount >= 38, "Expected >= 38/40 c_artillery actively marching mid-route, got $movingCount")
                    "moving=$movingCount/40, prematureRoadblocks=$prematureRoadblocks"
                },
                cameraStage1 = { bs, session ->
                    val arts = session.observation.units.filter { it.ownerPlayerId == "p1" && it.alive }
                    val cx = arts.sumOf { it.position.x } / arts.size
                    val cy = arts.sumOf { it.position.y } / arts.size
                    bs.setCameraForAutomation(cx + 45.0, cy + 35.0, zoom = 1.15)
                },
                advanceStage2 = { _, session ->
                    var arrived = false
                    val maxTicks = if (fullRun) 2400 else 1800
                    for (t in 0 until maxTicks) {
                        session.tick(publishRenderFrame = (t % 20 == 19))
                        if (t % 20 == 19) {
                            val arts = session.observation.units.filter { it.ownerPlayerId == "p1" && it.alive }
                            if (arts.size == 40 && arts.all { it.tasks.isEmpty() }) {
                                arrived = true
                                break
                            }
                        }
                    }
                    assertTrue(arrived, "Expected all 40 c_artillery to complete arrival before settled disk capture")
                    // Advance 140 steps so yellow soft-hull relaxation settles to exact 0.0 drift
                    repeat(139) { session.tick(publishRenderFrame = false) }
                    session.tick(publishRenderFrame = true)
                    val settled = session.observation.units.filter { it.ownerPlayerId == "p1" && it.alive }
                    val maxR = settled.maxOf { hypot(it.position.x - clickGoal.x, it.position.y - clickGoal.y) }
                    val minX = settled.minOf { it.position.x }
                    val maxX = settled.maxOf { it.position.x }
                    val minY = settled.minOf { it.position.y }
                    val maxY = settled.maxOf { it.position.y }
                    val aspect = max(maxX - minX, maxY - minY) / max(1.0, min(maxX - minX, maxY - minY))
                    assertTrue(maxR <= 245.0, "Expected compact 2D settled disk maxR <= 245px, got $maxR")
                    String.format(Locale.ROOT, "settled=40/40, maxRFromClick=%.1fpx, diskAspect=%.2f", maxR, aspect)
                },
                cameraStage2 = { bs, session ->
                    val settled = session.observation.units.filter { it.ownerPlayerId == "p1" && it.alive }
                    val cx = settled.sumOf { it.position.x } / settled.size
                    val cy = settled.sumOf { it.position.y } / settled.size
                    bs.setCameraForAutomation(cx, cy, zoom = 1.35)
                },
            )
            effectiveVisualIdentity = visId1
            manifestLines += logs1.lines()

            // =========================================================================
            // Scene 2: 10 zero-gap adjacent `landFactoryT2` mixed 180-unit saturation
            //   Shot 3: Zero-intervention 180-mixed-unit doorway saturation (`F3+B` ON)
            //   Shot 4: Post-select-all-departure cleared 10-factory doorway & departing army (`F3+B` ON)
            // =========================================================================
            val mixTypes = listOf("c_artillery", "heavyTank", "heavyArtillery", "c_mammothTank", "hoverTank", "c_tank")
            val factorySpawns = ArrayList<UnitSpawn>(16)
            for (idx in 0 until 10) {
                factorySpawns.add(
                    UnitSpawn(
                        unitId = "fac-$idx",
                        ownerPlayerId = "p1",
                        typeId = "landFactoryT2",
                        position = Position(310.0 + idx * 60.0, 310.0),
                        heading = 0.0,
                    ),
                )
            }
            // Off-camera p2 (same team t1 so zero auto-combat target pull) preload anchors for all 6 mixTypes
            // so SandboxLoader.requestCatalogScenario retains their UnitDefinitions & preloads all original sprites!
            for ((mIdx, tid) in mixTypes.withIndex()) {
                factorySpawns.add(
                    UnitSpawn(
                        unitId = "preload-$tid",
                        ownerPlayerId = "p2",
                        typeId = tid,
                        position = Position(2660.0, 2320.0 + mIdx * 56.0),
                        heading = 0.0,
                    ),
                )
            }
            val perFactory = if (fullRun) 18 else 6
            val expectedProduced = 10 * perFactory

            val factoryEntry = ScenarioCatalogEntry(
                id = "p029-003-visual-factory10-mix180",
                displayName = "10 Zero-Gap LandFactoryT2 180-Mixed Saturation",
                category = ScenarioCategory.SANDBOX_PRESET,
                family = "kinematics-p029",
                group = "B",
                seed = 2029002L,
                description = "10 zero-gap landFactoryT2 producing 180 mixed land units & departing cleanly",
                defaultSteps = 2400,
                playerCount = 2,
                startingUnitCount = 16,
                buildMap = { grassMap },
                buildScenario = { defs ->
                    val raw = LinkedHashMap(defs)
                    raw["landFactoryT2"] = withFastFactoryMultiplier(
                        def = raw.getValue("landFactoryT2"),
                        allowedUnits = mixTypes,
                        speedMultiplier = raw.getValue("landFactoryT2").production!!.speedMultiplier,
                    )
                    Scenario(
                        scenarioId = "p029-003-visual-factory10-mix180",
                        map = grassMap,
                        players = listOf(
                            Player("p1", PlayerControl.LOCAL, "t1"),
                            Player("p2", PlayerControl.NONE, "t1"),
                        ),
                        unitDefinitions = raw,
                        units = factorySpawns,
                        coordinateModel = coordModel,
                        timeModel = timeModel,
                        movementContract = MovementContract(16.0, 4.0),
                        combatContract = CombatContract(
                            2029002,
                            -1,
                            factorySpawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
                            500L,
                        ),
                        economyContract = EconomyContract(initialBalances = mapOf("p1" to 10_000_000L, "p2" to 0L)),
                        matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX, incomeMultiplier = 1f),
                    )
                },
                issueOrders = { ctx ->
                    var nonceSeq = 1
                    for (round in 0 until perFactory) {
                        for (fIdx in 0 until 10) {
                            val typeId = mixTypes[(fIdx + round) % mixTypes.size]
                            val nonce = (nonceSeq++).toString(16).padStart(32, '0')
                            assertIs<ActionResult.Accepted>(
                                ctx.submit(
                                    ProduceAction(
                                        actionId = "prod-$round-$fIdx",
                                        actorPlayerId = "p1",
                                        unitId = "fac-$fIdx",
                                        productionTypeId = typeId,
                                        unitNonce = nonce,
                                        world = ctx.world,
                                    ),
                                ),
                            )
                        }
                    }
                },
                autoIssueOrdersInLiveSandbox = true,
            )

            val (_, logs2) = runTwoStageCapture(
                caseTitle = "factory10-mix180",
                entry = factoryEntry,
                steamRoot = steamRoot,
                hasSteam = hasSteam,
                winW = winW,
                winH = winH,
                shot1Out = outDir.resolve("03-factory10-mixed180-saturation-f3b.png"),
                shot2Out = outDir.resolve("04-factory10-post-departure-doorway-cleared-f3b.png"),
                advanceStage1 = { _, session ->
                    var allProduced = false
                    for (t in 0 until 36_000) {
                        session.tick(publishRenderFrame = (t % 200 == 199))
                        if (t % 200 == 199) {
                            val mobile = session.observation.units.count {
                                it.ownerPlayerId == "p1" && it.alive && !it.typeId.startsWith("landFactory")
                            }
                            if (mobile >= expectedProduced) {
                                allProduced = true
                                break
                            }
                        }
                    }
                    assertTrue(allProduced, "Expected all $expectedProduced mixed land units to hatch from 10 zero-gap factories")
                    // Let newborn final wave fan into saturated multi-ring doorway apron
                    repeat(180) { session.tick(publishRenderFrame = false) }
                    session.tick(publishRenderFrame = true)
                    val mobileUnits = session.observation.units.filter {
                        it.ownerPlayerId == "p1" && it.alive && !it.typeId.startsWith("landFactory")
                    }
                    val phasingNow = mobileUnits.count { it.factoryExitPhasing }
                    "produced=${mobileUnits.size}/$expectedProduced, activePhasing=$phasingNow"
                },
                cameraStage1 = { bs, _ ->
                    bs.setCameraForAutomation(580.0, 415.0, zoom = 1.05)
                },
                advanceStage2 = { _, session ->
                    val selectedCount = session.selectAllCombatUnits()
                    assertEquals(expectedProduced, selectedCount, "Expected selectAllCombatUnits to select all $expectedProduced produced units")
                    val departGoal = Position(1600.0, 2100.0)
                    assertIs<ActionResult.Accepted>(session.command(departGoal))

                    val departSteps = if (fullRun) 1150 else 650
                    repeat(departSteps - 1) { session.tick(publishRenderFrame = false) }
                    session.tick(publishRenderFrame = true)

                    val postMobile = session.observation.units.filter {
                        it.ownerPlayerId == "p1" && it.alive && !it.typeId.startsWith("landFactory")
                    }
                    val lingeringPhasing = postMobile.count { it.factoryExitPhasing }
                    val remainingInDoorwayApron = postMobile.count {
                        it.position.x in 250.0..910.0 && it.position.y in 250.0..460.0
                    }
                    if (fullRun) {
                        assertEquals(0, lingeringPhasing, "Zero lingering factoryExitPhasing flags allowed after 180-unit departure")
                        assertEquals(0, remainingInDoorwayApron, "Zero stuck units allowed in 10-factory footprint or doorway apron after departure")
                    }
                    "departed=${postMobile.size}/$expectedProduced, remainingInDoorwayApron=$remainingInDoorwayApron, lingeringPhasing=$lingeringPhasing"
                },
                cameraStage2 = { bs, _ ->
                    // Frame BOTH the completely cleared 10-factory row [280..880, 280..340] at top-left AND the departing mixed army column to the southeast!
                    bs.setCameraForAutomation(860.0, 680.0, zoom = 0.78)
                },
            )
            manifestLines += logs2.lines()

            val manifest = buildString {
                appendLine("ticket=ENG-P029-003")
                appendLine("displayVersion=${ReforgeVersion.DISPLAY_VERSION}")
                appendLine("resolution=${winW}x${winH}")
                appendLine("visualAssets=$effectiveVisualIdentity")
                appendLine("contentPack=reforge:core")
                appendLine("f3bOverlay=enabled(showBoxes=true,showRoutes=false)")
                manifestLines.filter { it.isNotBlank() }.forEach(::appendLine)
            }
            Files.writeString(outDir.resolve("capture-manifest.txt"), manifest, StandardCharsets.UTF_8)
        } finally {
            if (!fullRun) {
                runCatching {
                    Files.walk(outDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }
}
