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
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.sim.MassNavBeachLandingBenchmark
import com.rustedwarfare.reforge.core.sim.benchmarks.PathfindingCorridor
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.core.sim.ScenarioCatalogEntry
import com.rustedwarfare.reforge.core.sim.ScenarioCategory
import org.junit.jupiter.api.Tag
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Real-OpenGL visual verification suite for `ENG-P026-004` (`GOV-09 §2.3` mandatory visual veto gate).
 *
 * Uses verified local original RW visual assets when available (fallback to built-in base pack otherwise),
 * with full map visibility (`SkirmishFogMode.OFF`), zero pause-modal obstruction, and verified `F3+B`
 * collision contour activation (`debugLayer["boxes"] == true`) to capture 6 1920x1080 real-GL frames:
 * 1. `01-corridor-mid-flow.png`: Pathfinding Corridor (7-station live navigation, normal view);
 * 2. `02-corridor-f3b.png`: Pathfinding Corridor (`F3+B` collision contours ON, focused on active gates & cul-de-sac);
 * 3. `03-bench-a-island-round.png`: Bench-A 500-unit island circumnavigation mid-turn (normal view, full fleet moving);
 * 4. `04-bench-a-island-f3b.png`: Bench-A 500-unit close-up around cape (`F3+B` ON, circular vs capsule hulls);
 * 5. `05-bench-b-crossing-peak.png`: Bench-B 500-unit (250v250 green vs red) bidirectional crossing peak (normal view);
 * 6. `06-bench-b-crossing-f3b.png`: Bench-B crossing core close-up (`F3+B` ON, dense bidirectional interleaving).
 */
@Tag("gl-visual")
class EngP026004MassNavVisualCaptureTest {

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
            // Enable F3 debug master layer first (non-paused live gameplay)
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
            // Hide route lines so F3+B close-ups display crisp collision outlines unobstructed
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

    private fun repoRoot(): Path = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
        .map { it.toAbsolutePath().normalize() }
        .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }

    private fun captureScenarioFrames(
        caseTitle: String,
        entry: ScenarioCatalogEntry,
        steamRoot: Path,
        hasSteam: Boolean,
        winW: Int,
        winH: Int,
        advanceToCaptureInstant: (SandboxSession) -> String,
        normalOut: Path,
        f3bOut: Path,
        normalCamera: (BootstrapScreen, SandboxSession) -> Unit,
        f3bCamera: (BootstrapScreen, SandboxSession) -> Unit,
    ): String {
        val root = repoRoot()
        val coreRoot = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val savedLang = UiStrings.currentLanguage
        var telemetryLine = ""
        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val launchArgs = if (hasSteam) arrayOf("--original-assets", steamRoot.toString()) else emptyArray()
                val options = WindowsLaunchOptions.parse(launchArgs, root)
                val backend = PcVisualAssetSettings(fixture.store, fixture.cache, root, options)
                if (hasSteam) backend.prepare(backend.initialSelection)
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
                    setTitle("ENG-P026-004 Visual Capture [$caseTitle]")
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
                                failure.compareAndSet(null, t); Gdx.app.exit()
                            }
                        }

                        override fun resize(width: Int, height: Int) {
                            try { bootstrap.resize(width, height) } catch (t: Throwable) { failure.compareAndSet(null, t); Gdx.app.exit() }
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
                                            // Full map visibility: zero fog-of-war occlusion for visual inspection
                                            bootstrap.skirmishLobbyState.fogMode = SkirmishFogMode.NONE
                                            clickUiButton(bootstrap, "start-match")
                                            loadNanos = System.nanoTime()
                                            phase = 1
                                        }
                                    }
                                    1 -> {
                                        val session = bootstrap.activeMatchSession
                                        if (session != null && session.isOpen) {
                                            val extra = advanceToCaptureInstant(session)
                                            // Do NOT press SPACE (avoids centered pause modal & dark overlay, keeps F3+B active)
                                            normalCamera(bootstrap, session)
                                            val liveUnits = session.observation.units.count { it.alive }
                                            telemetryLine = String.format(
                                                Locale.ROOT,
                                                "%s: capturedStep=%d, liveUnits=%d, originalAssets=%s, %s",
                                                caseTitle, session.observation.stepIndex, liveUnits, hasSteam, extra,
                                            )
                                            waitFrames = 2
                                            phase = 2
                                        } else if (System.nanoTime() - loadNanos > 45_000_000_000L) {
                                            error("Timed out loading $caseTitle")
                                        }
                                    }
                                    2 -> {
                                        val session = assertNotNull(bootstrap.activeMatchSession)
                                        normalCamera(bootstrap, session)
                                        if (--waitFrames <= 0) {
                                            saveCurrentFramebufferPng(normalOut, winW, winH)
                                            enableF3BoxesVerified(bootstrap)
                                            f3bCamera(bootstrap, session)
                                            waitFrames = 3
                                            phase = 3
                                        }
                                    }
                                    3 -> {
                                        val session = assertNotNull(bootstrap.activeMatchSession)
                                        f3bCamera(bootstrap, session)
                                        if (--waitFrames <= 0) {
                                            saveCurrentFramebufferPng(f3bOut, winW, winH)
                                            Gdx.app.exit()
                                        }
                                    }
                                }
                            } catch (t: Throwable) {
                                failure.compareAndSet(null, t); Gdx.app.exit()
                            }
                        }

                        override fun dispose() {
                            try { bootstrap.dispose() } catch (t: Throwable) { failure.compareAndSet(null, t) }
                        }
                    },
                    cfg,
                )
                failure.get()?.let { throw it }
            }
        } finally {
            UiStrings.currentLanguage = savedLang
        }
        assertTrue(Files.isRegularFile(normalOut) && Files.size(normalOut) > 1024L, "Expected PNG: $normalOut")
        assertTrue(Files.isRegularFile(f3bOut) && Files.size(f3bOut) > 1024L, "Expected PNG: $f3bOut")
        return telemetryLine
    }

    @Test
    fun realGlCorridorAndBenchABVisualCaptureGate() {
        val visualDirRaw = System.getProperty("eng.p026.visual.dir") ?: System.getenv("ENG_P026_VISUAL_DIR")
        val fullRun = !visualDirRaw.isNullOrBlank()
        val outDir = if (fullRun) Path.of(visualDirRaw) else Files.createTempDirectory("p026-004-visual-smoke-")
        Files.createDirectories(outDir)

        val winW = if (fullRun) 1920 else 1280
        val winH = if (fullRun) 1080 else 720
        val steamRoot = Path.of(
            System.getProperty("eng.p026.steam.dir")?.takeIf { it.isNotBlank() }
                ?: System.getenv("ENG_P026_STEAM_DIR")?.takeIf { it.isNotBlank() }
                ?: "E:/SteamLibrary/steamapps/common/Rusted Warfare",
        )
        val beachTmx = steamRoot.resolve("assets/maps/skirmish/[p2]Beach landing (2p) [by hxyy].tmx")
        val hasSteamAssets = Files.isRegularFile(steamRoot.resolve("game-lib.jar"))
        val hasSteamBeach = hasSteamAssets && Files.isRegularFile(beachTmx)
        val beachMapDef = if (hasSteamBeach) {
            val res = ContentLoader.loadMap(beachTmx, TmxSkirmishScenarioBuilder.tilesetFallbackRoots(steamRoot))
            assertTrue(res is ContentResult.Success, "Failed to load Steam Beach map: $res")
            res.value
        } else {
            MassNavBeachLandingBenchmark.mirrorMap()
        }

        val logs = mutableListOf<String>()
        try {
            // 1. Pathfinding Corridor (auto-issued 7-station flow, zero pause modal, verified F3+B)
            val corridorBase = assertNotNull(ScenarioCatalog.byId(PathfindingCorridor.SCENE_ID))
            val corridorEntry = corridorBase.copy(autoIssueOrdersInLiveSandbox = true)
            val corridorSteps = if (fullRun) 340 else 60
            logs += captureScenarioFrames(
                caseTitle = "corridor",
                entry = corridorEntry,
                steamRoot = steamRoot,
                hasSteam = hasSteamAssets,
                winW = winW,
                winH = winH,
                advanceToCaptureInstant = { session ->
                    val startPos = session.observation.units.associate { it.unitId to it.position }
                    repeat(corridorSteps - 1) { session.tick(publishRenderFrame = false) }
                    session.tick(publishRenderFrame = true)
                    val moved = session.observation.units.count { u ->
                        val p0 = startPos[u.unitId] ?: return@count false
                        hypot(u.position.x - p0.x, u.position.y - p0.y) >= 8.0
                    }
                    "moved=$moved"
                },
                normalOut = outDir.resolve("01-corridor-mid-flow.png"),
                f3bOut = outDir.resolve("02-corridor-f3b.png"),
                normalCamera = { bs, session ->
                    val wPx = session.observation.mapWidthTiles * session.observation.tileWidth.toDouble()
                    val hPx = session.observation.mapHeightTiles * session.observation.tileHeight.toDouble()
                    bs.setCameraForAutomation(wPx * 0.48, hPx * 0.48, zoom = 0.65)
                },
                f3bCamera = { bs, _ ->
                    // Tight zoom on Station 1 (3-gate split) and Station 4 (100-unit cul-de-sac pocket)
                    // so F3+B circular outlines prove zero interpenetration even in dense pocket saturation.
                    bs.setCameraForAutomation(1700.0, 740.0, zoom = 1.35)
                },
            )

            // 2. Bench-A: 500-unit single-cohort clockwise island circumnavigation mid-turn
            val entryA = ScenarioCatalogEntry(
                id = MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A,
                displayName = "Bench-A 500-Unit Island Circumnav",
                category = ScenarioCategory.SANDBOX_PRESET,
                family = "mass-nav-p026",
                group = "B",
                seed = 2026004L,
                description = "Visual Bench-A",
                defaultSteps = 2000,
                playerCount = 2,
                startingUnitCount = 500,
                buildMap = { beachMapDef },
                buildScenario = { defs -> MassNavBeachLandingBenchmark.buildBenchAScenario(defs, beachMapDef) },
                issueOrders = { ctx -> MassNavBeachLandingBenchmark.issueBenchAOrders(ctx, beachMapDef) },
                onStep = { ctx, step -> MassNavBeachLandingBenchmark.onBenchAStep(ctx, step, beachMapDef) },
                autoIssueOrdersInLiveSandbox = true,
            )
            val benchASteps = if (fullRun) 1100 else 80
            logs += captureScenarioFrames(
                caseTitle = "bench-a",
                entry = entryA,
                steamRoot = steamRoot,
                hasSteam = hasSteamAssets,
                winW = winW,
                winH = winH,
                advanceToCaptureInstant = { session ->
                    val startPos = session.observation.units.associate { it.unitId to it.position }
                    repeat(benchASteps - 1) { session.tick(publishRenderFrame = false) }
                    session.tick(publishRenderFrame = true)
                    val moved = session.observation.units.count { u ->
                        val p0 = startPos[u.unitId] ?: return@count false
                        hypot(u.position.x - p0.x, u.position.y - p0.y) >= 40.0
                    }
                    if (fullRun) {
                        assertTrue(moved >= 450, "Bench-A visual capture expected >= 450/500 ships actively navigating, got moved=$moved")
                    }
                    "moved=$moved/500"
                },
                normalOut = outDir.resolve("03-bench-a-island-round.png"),
                f3bOut = outDir.resolve("04-bench-a-island-f3b.png"),
                normalCamera = { bs, session ->
                    val units = session.observation.units.filter { it.alive && it.attachment == null }
                    val cx = units.map { it.position.x }.average()
                    val cy = units.map { it.position.y }.average()
                    bs.setCameraForAutomation(cx, cy, zoom = 0.56)
                },
                f3bCamera = { bs, session ->
                    // Focus on the rounding cape / lead-mid fleet mix containing both circular craft & capital capsules
                    val capsules = session.observation.units.filter { it.alive && (it.typeId == "battleShip" || it.typeId == "heavyBattleship") }
                    val cx = if (capsules.isNotEmpty()) capsules.map { it.position.x }.average() else 1800.0
                    val cy = if (capsules.isNotEmpty()) capsules.map { it.position.y }.average() else 500.0
                    bs.setCameraForAutomation(cx, cy, zoom = 1.45)
                },
            )

            // 3. Bench-B: 500-unit (250 green vs 250 red) bidirectional crossing peak
            val entryB = ScenarioCatalogEntry(
                id = MassNavBeachLandingBenchmark.SCENE_ID_BENCH_B,
                displayName = "Bench-B 500-Unit Bidirectional Crossing",
                category = ScenarioCategory.SANDBOX_PRESET,
                family = "mass-nav-p026",
                group = "B",
                seed = 2026004L,
                description = "Visual Bench-B",
                defaultSteps = 2000,
                playerCount = 2,
                startingUnitCount = 500,
                buildMap = { beachMapDef },
                buildScenario = { defs -> MassNavBeachLandingBenchmark.buildBenchBScenario(defs, beachMapDef) },
                issueOrders = { ctx -> MassNavBeachLandingBenchmark.issueBenchBOrders(ctx, beachMapDef) },
                onStep = { ctx, step -> MassNavBeachLandingBenchmark.onBenchBStep(ctx, step, beachMapDef) },
                autoIssueOrdersInLiveSandbox = true,
            )
            var crossingFocusX = beachMapDef.widthTiles * beachMapDef.tileWidth * 0.5
            var crossingFocusY = beachMapDef.heightTiles * beachMapDef.tileHeight * 0.25
            logs += captureScenarioFrames(
                caseTitle = "bench-b",
                entry = entryB,
                steamRoot = steamRoot,
                hasSteam = hasSteamAssets,
                winW = winW,
                winH = winH,
                advanceToCaptureInstant = { session ->
                    val startPos = session.observation.units.associate { it.unitId to it.position }
                    val maxScanSteps = if (fullRun) 1350 else 80
                    val minScanStep = if (fullRun) 650 else 60
                    var s = 0
                    var interleavePairs = 0
                    while (s < maxScanSteps) {
                        val publish = (s >= minScanStep && s % 25 == 0) || s == maxScanSteps - 1
                        session.tick(publishRenderFrame = publish)
                        s++
                        if (publish && s >= minScanStep) {
                            val p1 = session.observation.units.filter { it.alive && it.ownerPlayerId == "p1" }
                            val p2 = session.observation.units.filter { it.alive && it.ownerPlayerId == "p2" }
                            // Count close opposing-fleet interleaving pairs (within 140px)
                            var closePairs = 0
                            var sumX = 0.0
                            var sumY = 0.0
                            for (a in p1) {
                                for (b in p2) {
                                    val dx = a.position.x - b.position.x
                                    val dy = a.position.y - b.position.y
                                    if (dx * dx + dy * dy <= 140.0 * 140.0) {
                                        closePairs++
                                        sumX += (a.position.x + b.position.x) * 0.5
                                        sumY += (a.position.y + b.position.y) * 0.5
                                    }
                                }
                            }
                            if (closePairs >= 180 || (s >= 950 && closePairs >= 60)) {
                                interleavePairs = closePairs
                                crossingFocusX = sumX / closePairs
                                crossingFocusY = sumY / closePairs
                                break
                            } else if (closePairs > interleavePairs) {
                                interleavePairs = closePairs
                                crossingFocusX = sumX / closePairs
                                crossingFocusY = sumY / closePairs
                            }
                        }
                    }
                    session.tick(publishRenderFrame = true)
                    val moved = session.observation.units.count { u ->
                        val p0 = startPos[u.unitId] ?: return@count false
                        hypot(u.position.x - p0.x, u.position.y - p0.y) >= 40.0
                    }
                    val p1MeanX = session.observation.units.filter { it.alive && it.ownerPlayerId == "p1" }.map { it.position.x }.average()
                    val p2MeanX = session.observation.units.filter { it.alive && it.ownerPlayerId == "p2" }.map { it.position.x }.average()
                    if (fullRun) {
                        assertTrue(moved >= 450, "Bench-B visual capture expected >= 450/500 ships actively moving, got moved=$moved")
                        assertTrue(
                            interleavePairs > 0,
                            "Bench-B visual capture expected active green-vs-red bidirectional interleaving, got interleavePairs=$interleavePairs (p1MeanX=$p1MeanX, p2MeanX=$p2MeanX)",
                        )
                    }
                    String.format(
                        Locale.ROOT,
                        "moved=%d/500, interleavePairs=%d, focus=(%.0f,%.0f), meanXGap=%.0f",
                        moved, interleavePairs, crossingFocusX, crossingFocusY, abs(p1MeanX - p2MeanX),
                    )
                },
                normalOut = outDir.resolve("05-bench-b-crossing-peak.png"),
                f3bOut = outDir.resolve("06-bench-b-crossing-f3b.png"),
                normalCamera = { bs, _ ->
                    bs.setCameraForAutomation(crossingFocusX, crossingFocusY, zoom = 0.62)
                },
                f3bCamera = { bs, _ ->
                    bs.setCameraForAutomation(crossingFocusX, crossingFocusY, zoom = 1.45)
                },
            )

            Files.writeString(
                outDir.resolve("capture-manifest.txt"),
                logs.joinToString("\n", postfix = "\n"),
                StandardCharsets.UTF_8,
            )
        } finally {
            if (!fullRun) {
                outDir.toFile().deleteRecursively()
            }
        }
    }
}
