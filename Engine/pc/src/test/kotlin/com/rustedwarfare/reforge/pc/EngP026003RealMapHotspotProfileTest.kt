package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.sim.MassNavBeachLandingBenchmark
import com.rustedwarfare.reforge.core.sim.ScenarioCatalogEntry
import com.rustedwarfare.reforge.core.sim.ScenarioCategory
import org.junit.jupiter.api.Tag
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.outgame.*

/**
 * Local-Steam Real-GL 12-stage hotspot & multi-rate (1x / 4x / 8x) profiler for all three `ENG-P026`
 * benchmark workloads (`ENG-P026-003` / `004` / `005` / `006`):
 *
 * - **Bench-A**: `[p2]Beach landing (2p) [by hxyy].tmx` — 500-unit single cohort island circumnavigation;
 * - **Bench-B**: `[p2]Beach landing (2p) [by hxyy].tmx` — 500-unit (250v250 allied) bidirectional crossing;
 * - **Bench-C**: `[p6]Shore to Shore (6p).tmx` — 7-seat all-AI skirmish melee (Team A 3 AI vs Team B 4 AI).
 *
 * Gracefully falls back to our self-owned mirror / packaged skirmish map when Steam is absent so CI
 * remains 100% green and zero original copyrighted assets ever enter Git.
 *
 * System properties:
 * - `-Deng.p026.profile.dir=<path>`: enables full profiling output (`hotspot-summary.json` + `pacing-windows.txt` per case/rate).
 * - `-Deng.p026.profile.case=bench-a|bench-b|bench-c|all` (default: `all`)
 * - `-Deng.p026.profile.rates=1,4,8` (optional explicit override; when omitted in full mode, Bench-A/B default to `1,4`
 *   matching the sandbox HUD speed controls and Bench-C spectator mode defaults to `1,4,8`; quick smoke defaults to `4`)
 * - `-Deng.p026.steam.dir=<path>` (or `ENG_P026_STEAM_DIR`): optional Steam Rusted Warfare install path override
 * - `-Deng.p026.profile.benchABSteps=1800` / `-Deng.p026.profile.benchCSteps=36000`
 * - `-Deng.p026.profile.maxWallSec=65` (per run cap)
 */
@Tag("gl-visual")
class EngP026003RealMapHotspotProfileTest {

    @Suppress("UNCHECKED_CAST")
    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        val buttons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>
        val coords = assertNotNull(buttons[actionId], "Missing '$actionId' in uiButtons: ${buttons.keys}")
        val sx = (coords.getValue("x") as Number).toInt()
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }

    private fun repoRoot(): Path = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
        .map { it.toAbsolutePath().normalize() }
        .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }

    private data class RunSummary(
        val caseId: String,
        val mapName: String,
        val rate: Int,
        val finalStep: Long,
        val wallSeconds: Double,
        val meanMult: Double,
        val minMult: Double,
        val meanFps: Double,
        val p50FrameMs: Double,
        val p95FrameMs: Double,
        val p99FrameMs: Double,
        val maxFrameMs: Double,
        val peakLiveUnits: Int,
        val summaryJsonPath: Path,
        val pacingLogPath: Path,
    )

    private fun runRealGlCase(
        caseId: String,
        rate: Int,
        maxSteps: Long,
        maxWallSec: Double,
        outDir: Path,
        steamRoot: Path,
        hasSteam: Boolean,
        catalogOverride: ScenarioCatalogEntry? = null,
        skirmishMap: Path? = null,
        configureSevenSeatAi: Boolean = false,
        mapDisplayName: String,
    ): RunSummary {
        val runDir = outDir.resolve("${caseId}-${rate}x")
        Files.createDirectories(runDir)
        val summaryPath = runDir.resolve("hotspot-summary.json")
        val pacingPath = runDir.resolve("pacing-windows.txt")
        val root = repoRoot()
        val reforgeCoreRoot = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val savedLang = UiStrings.currentLanguage

        val pacingLines = mutableListOf<String>()
        val windowMultipliers = mutableListOf<Double>()
        val frameMsSamples = mutableListOf<Double>()
        var minMult = Double.POSITIVE_INFINITY
        var finalStep = 0L
        var peakLiveUnits = 0
        var movedUnitsCount = 0
        var initialPosByUnitId: Map<String, com.rustedwarfare.reforge.core.sim.Position>? = null
        var maxFrameMs = 0.0
        var totalWallSec = 0.0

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
                val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings-$caseId-$rate.json"))
                settingsStore.update {
                    it.copy(language = UiLanguage.ZH, themeId = BuiltInUiThemeId.DARK, enabledResourcePacks = resPacks)
                }
                val bootstrap = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = PcPlaybackSoundFactory(),
                    development = catalogOverride != null,
                    initialContent = catalogOverride != null,
                    openSetup = true,
                    initialSkirmishMap = skirmishMap,
                    userSettingsStore = settingsStore,
                    hotspotSummaryPath = summaryPath,
                    initialCatalogEntryOverride = catalogOverride,
                )

                val failure = AtomicReference<Throwable?>(null)
                var phase = 0
                var countdown = 0
                var loadStartNanos = 0L
                var matchStartNanos = 0L
                var lastSampledWallSec = -1.0
                var lastObservedMult: Double? = null
                var windowMaxFrameMs = 0.0
                var windowMaxPending = 0.0
                var renderedMatchFrames = 0L

                val cfg = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("ENG-P026-003 Real-GL Profile [$caseId @ ${rate}x]")
                    setWindowedMode(1920, 1080)
                    setResizable(false)
                    setInitialVisible(false)
                    useVsync(true)
                    setForegroundFPS(60)
                    disableAudio(false)
                }

                Lwjgl3Application(
                    object : ApplicationAdapter() {
                        var frames = 0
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
                                val frameStart = System.nanoTime()
                                bootstrap.render()
                                val frameEnd = System.nanoTime()
                                val frameMs = (frameEnd - frameStart) / 1_000_000.0
                                frames++

                                when (phase) {
                                    0 -> {
                                        val st = bootstrap.automationStatus()
                                        if (st["visualBusy"] == true) return
                                        if (frames >= 4 && st["canStart"] == true) {
                                            if (configureSevenSeatAi) {
                                                clickUiButton(bootstrap, "lobby-spectator-toggle")
                                                // Default lobby has 2 seats -> add 5 more seats = 7 AI seats!
                                                repeat(5) { clickUiButton(bootstrap, "lobby-add-seat") }
                                                val lobby = bootstrap.skirmishLobbyState
                                                lobby.fogMode = SkirmishFogMode.MEMORY
                                                lobby.startingCredits = SkirmishStartingCredits.CREDITS_4000
                                                val diffs = listOf(
                                                    SkirmishAiDifficulty.HARD,
                                                    SkirmishAiDifficulty.HARD,
                                                    SkirmishAiDifficulty.NORMAL,
                                                    SkirmishAiDifficulty.NORMAL,
                                                    SkirmishAiDifficulty.NORMAL,
                                                    SkirmishAiDifficulty.NORMAL,
                                                    SkirmishAiDifficulty.EASY,
                                                )
                                                for (seatIdx in 0 until 7) {
                                                    lobby.assignSeatColor(seatIdx, seatIdx)
                                                    lobby.assignSeatAiDifficulty(seatIdx, diffs[seatIdx])
                                                    lobby.assignSeatTeam(seatIdx, seatIdx % 2)
                                                    lobby.assignSeatSpawnPoint(seatIdx, seatIdx + 1)
                                                }
                                            } else {
                                                // Bench-A / Bench-B sandbox presets run with full map visibility
                                                // so all 500 naval units immediately engage the benchmark course.
                                                bootstrap.skirmishLobbyState.fogMode = SkirmishFogMode.NONE
                                            }
                                            phase = 1; countdown = 3
                                        }
                                    }
                                    1 -> if (--countdown <= 0) {
                                        clickUiButton(bootstrap, "start-match")
                                        loadStartNanos = System.nanoTime()
                                        phase = 2; countdown = 0
                                    }
                                    2 -> {
                                        countdown++
                                        val st = bootstrap.automationStatus()
                                        val loadErr = st["loadError"]?.toString()?.takeIf { it.isNotBlank() }
                                        if (loadErr != null) {
                                            error("Match load failed for $caseId: $loadErr")
                                        }
                                        val sess = bootstrap.activeMatchSession
                                        if (sess != null && sess.isOpen) {
                                            initialPosByUnitId = sess.observation.units.associate { it.unitId to it.position }
                                            if (rate != 1) {
                                                clickUiButton(bootstrap, "set-speed:$rate")
                                            }
                                            matchStartNanos = System.nanoTime()
                                            windowMaxFrameMs = 0.0
                                            windowMaxPending = 0.0
                                            lastObservedMult = null
                                            phase = 3
                                        } else if (System.nanoTime() - loadStartNanos > 45_000_000_000L) {
                                            error("Timed out opening match for $caseId (status=$st)")
                                        }
                                    }
                                    else -> {
                                        renderedMatchFrames++
                                        frameMsSamples += frameMs
                                        val sess = bootstrap.activeMatchSession
                                        val st = bootstrap.automationStatus()
                                        val stepIdx = (st["stepIndex"] as? Number)?.toLong() ?: 0L
                                        val pending = (st["pendingSteps"] as? Number)?.toDouble() ?: 0.0
                                        val actualMult = (st["actualMultiplier"] as? Number)?.toDouble()
                                        finalStep = stepIdx
                                        if (frameMs > windowMaxFrameMs) windowMaxFrameMs = frameMs
                                        if (frameMs > maxFrameMs) maxFrameMs = frameMs
                                        if (pending > windowMaxPending) windowMaxPending = pending

                                        val wallSec = (System.nanoTime() - matchStartNanos) / 1_000_000_000.0
                                        totalWallSec = wallSec
                                        if (actualMult != null && actualMult > 0.0 &&
                                            (lastObservedMult == null || actualMult != lastObservedMult || wallSec - lastSampledWallSec >= 0.55)
                                        ) {
                                            lastObservedMult = actualMult
                                            lastSampledWallSec = wallSec
                                            val live = sess?.observation?.units?.count { it.alive } ?: 0
                                            if (live > peakLiveUnits) peakLiveUnits = live
                                            windowMultipliers += actualMult
                                            if (actualMult < minMult) minMult = actualMult
                                            pacingLines += String.format(
                                                Locale.ROOT,
                                                "t=%6.2fs | step=%6d | mult=%5.2fx | live=%4d | winMaxFrame=%6.2fms | winMaxPending=%5.2f",
                                                wallSec, stepIdx, actualMult, live, windowMaxFrameMs, windowMaxPending,
                                            )
                                            windowMaxFrameMs = 0.0
                                            windowMaxPending = 0.0
                                        }

                                        val finished = sess == null || sess.isMatchFinished
                                        if (finished || stepIdx >= maxSteps || wallSec >= maxWallSec) {
                                            val startPositions = initialPosByUnitId
                                            if (sess != null && startPositions != null) {
                                                movedUnitsCount = sess.observation.units.count { u ->
                                                    val p0 = startPositions[u.unitId] ?: return@count false
                                                    val dx = u.position.x - p0.x
                                                    val dy = u.position.y - p0.y
                                                    dx * dx + dy * dy >= 64.0
                                                }
                                            }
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
            OutGameMapCatalog.configureDirectories(null, null)
            OutGameMapCatalog.invalidateCache()
            RealBiomeMapPreviewSynthesizer.clearCache()
        }

        val sortedFrames = frameMsSamples.sorted().ifEmpty { listOf(0.0) }
        fun pct(p: Double): Double = sortedFrames[((sortedFrames.size - 1) * p).toInt().coerceIn(0, sortedFrames.lastIndex)]
        val meanMult = if (windowMultipliers.isNotEmpty()) windowMultipliers.average() else 0.0
        val meanFps = if (totalWallSec > 0.1) frameMsSamples.size / totalWallSec else 0.0
        val res = RunSummary(
            caseId = caseId,
            mapName = mapDisplayName,
            rate = rate,
            finalStep = finalStep,
            wallSeconds = totalWallSec,
            meanMult = meanMult,
            minMult = if (minMult.isFinite()) minMult else 0.0,
            meanFps = meanFps,
            p50FrameMs = pct(0.50),
            p95FrameMs = pct(0.95),
            p99FrameMs = pct(0.99),
            maxFrameMs = maxFrameMs,
            peakLiveUnits = peakLiveUnits,
            summaryJsonPath = summaryPath,
            pacingLogPath = pacingPath,
        )
        val report = buildString {
            appendLine("=== ENG-P026-003 Real-GL Profile: $caseId @ ${rate}x ===")
            appendLine("map=$mapDisplayName | finalStep=$finalStep | wallSec=${"%.2f".format(Locale.ROOT, totalWallSec)}s")
            appendLine(
                String.format(
                    Locale.ROOT,
                    "meanMult=%.3fx | minMult=%.3fx | meanFps=%.1f | frameMs(p50=%.2f p95=%.2f p99=%.2f max=%.2f) | peakLive=%d | moved=%d",
                    res.meanMult, res.minMult, res.meanFps, res.p50FrameMs, res.p95FrameMs, res.p99FrameMs, res.maxFrameMs, res.peakLiveUnits, movedUnitsCount,
                ),
            )
            appendLine()
            pacingLines.forEach(::appendLine)
        }
        Files.writeString(pacingPath, report, StandardCharsets.UTF_8)
        if (!configureSevenSeatAi && finalStep >= 200L) {
            assertTrue(
                movedUnitsCount >= 400,
                "$caseId@${rate}x expected >= 400/500 units to actively move by step $finalStep, got moved=$movedUnitsCount",
            )
        }
        return res
    }

    @Test
    fun realGlThreeWorkloadHotspotProfileSuite() {
        val profileDirRaw = System.getProperty("eng.p026.profile.dir") ?: System.getenv("ENG_P026_PROFILE_DIR")
        val fullRun = !profileDirRaw.isNullOrBlank()
        val profileDir = if (fullRun) Path.of(profileDirRaw) else Files.createTempDirectory("p026-profile-smoke-")
        Files.createDirectories(profileDir)

        val requestedCases = (System.getProperty("eng.p026.profile.case") ?: "all")
            .lowercase(Locale.ROOT).split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val explicitRatesRaw = System.getProperty("eng.p026.profile.rates")?.takeIf { it.isNotBlank() }
        val explicitRates = explicitRatesRaw
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.filter { it in setOf(1, 2, 4, 8) }
            ?.distinct()
        val runBenchA = "all" in requestedCases || "bench-a" in requestedCases
        val runBenchB = "all" in requestedCases || "bench-b" in requestedCases
        val runBenchC = "all" in requestedCases || "bench-c" in requestedCases
        val benchABRates = if (explicitRates != null) {
            val supported = explicitRates.filter { it <= 4 }
            if ((runBenchA || runBenchB) && !runBenchC && supported.isEmpty()) {
                throw IllegalArgumentException(
                    "Bench-A/B sandbox HUD supports rates 1, 2, 4 only (8x is spectator-only on Bench-C); got explicit rates=$explicitRates",
                )
            }
            supported
        } else if (fullRun) {
            listOf(1, 4)
        } else {
            listOf(4)
        }
        val benchCRates = explicitRates?.ifEmpty { listOf(4) } ?: if (fullRun) listOf(1, 4, 8) else listOf(4)
        val benchABSteps = System.getProperty("eng.p026.profile.benchABSteps")?.toLongOrNull() ?: if (fullRun) 2000L else 240L
        val benchCSteps = System.getProperty("eng.p026.profile.benchCSteps")?.toLongOrNull() ?: if (fullRun) 36_000L else 600L
        val maxWallSec = System.getProperty("eng.p026.profile.maxWallSec")?.toDoubleOrNull() ?: if (fullRun) 75.0 else 12.0

        val steamRoot = Path.of(
            System.getProperty("eng.p026.steam.dir")?.takeIf { it.isNotBlank() }
                ?: System.getenv("ENG_P026_STEAM_DIR")?.takeIf { it.isNotBlank() }
                ?: "E:/SteamLibrary/steamapps/common/Rusted Warfare",
        )
        val beachTmx = steamRoot.resolve("assets/maps/skirmish/[p2]Beach landing (2p) [by hxyy].tmx")
        val shoreTmx = steamRoot.resolve("assets/maps/skirmish/[p6]Shore to Shore (6p).tmx")
        val hasSteamBeach = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) && Files.isRegularFile(beachTmx)
        val hasSteamShore = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) && Files.isRegularFile(shoreTmx)

        val beachMapDef = if (hasSteamBeach) {
            val fallbackRoots = TmxSkirmishScenarioBuilder.tilesetFallbackRoots(steamRoot)
            val res = ContentLoader.loadMap(beachTmx, fallbackRoots)
            assertTrue(res is ContentResult.Success, "Failed to load local Steam Beach landing map: $res")
            res.value
        } else {
            MassNavBeachLandingBenchmark.buildMirrorMap()
        }
        val beachMapLabel = if (hasSteamBeach) beachTmx.fileName.toString() else "beach_landing_mirror.tmx (fallback)"
        val shoreChosenTmx = if (hasSteamShore) shoreTmx else TilesetAtlasResolver.builtInSkirmishMaps().first().path

        val summaries = mutableListOf<RunSummary>()
        try {
            if (runBenchA) {
                val entryA = ScenarioCatalogEntry(
                    id = MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A,
                    displayName = "Bench-A 500-Unit Island Circumnav ($beachMapLabel)",
                    category = ScenarioCategory.SANDBOX_PRESET,
                    family = "mass-nav-p026",
                    group = "B",
                    seed = 2026003L,
                    description = "Real-GL Bench-A",
                    defaultSteps = benchABSteps.toInt(),
                    playerCount = 2,
                    startingUnitCount = 500,
                    buildMap = { beachMapDef },
                    buildScenario = { defs -> MassNavBeachLandingBenchmark.buildBenchAScenario(defs, beachMapDef) },
                    issueOrders = { ctx -> MassNavBeachLandingBenchmark.issueBenchAOrders(ctx, beachMapDef) },
                    onStep = { ctx, step -> MassNavBeachLandingBenchmark.onBenchAStep(ctx, step, beachMapDef) },
                    autoIssueOrdersInLiveSandbox = true,
                )
                for (r in benchABRates) {
                    summaries += runRealGlCase(
                        caseId = "bench-a",
                        rate = r,
                        maxSteps = benchABSteps,
                        maxWallSec = maxWallSec,
                        outDir = profileDir,
                        steamRoot = steamRoot,
                        hasSteam = hasSteamBeach,
                        catalogOverride = entryA,
                        mapDisplayName = beachMapLabel,
                    )
                }
            }
            if (runBenchB) {
                val entryB = ScenarioCatalogEntry(
                    id = MassNavBeachLandingBenchmark.SCENE_ID_BENCH_B,
                    displayName = "Bench-B 500-Unit Bidirectional Crossing ($beachMapLabel)",
                    category = ScenarioCategory.SANDBOX_PRESET,
                    family = "mass-nav-p026",
                    group = "B",
                    seed = 2026003L,
                    description = "Real-GL Bench-B",
                    defaultSteps = benchABSteps.toInt(),
                    playerCount = 2,
                    startingUnitCount = 500,
                    buildMap = { beachMapDef },
                    buildScenario = { defs -> MassNavBeachLandingBenchmark.buildBenchBScenario(defs, beachMapDef) },
                    issueOrders = { ctx -> MassNavBeachLandingBenchmark.issueBenchBOrders(ctx, beachMapDef) },
                    onStep = { ctx, step -> MassNavBeachLandingBenchmark.onBenchBStep(ctx, step, beachMapDef) },
                    autoIssueOrdersInLiveSandbox = true,
                )
                for (r in benchABRates) {
                    summaries += runRealGlCase(
                        caseId = "bench-b",
                        rate = r,
                        maxSteps = benchABSteps,
                        maxWallSec = maxWallSec,
                        outDir = profileDir,
                        steamRoot = steamRoot,
                        hasSteam = hasSteamBeach,
                        catalogOverride = entryB,
                        mapDisplayName = beachMapLabel,
                    )
                }
            }
            if (runBenchC) {
                for (r in benchCRates) {
                    summaries += runRealGlCase(
                        caseId = "bench-c",
                        rate = r,
                        maxSteps = benchCSteps,
                        maxWallSec = maxWallSec,
                        outDir = profileDir,
                        steamRoot = steamRoot,
                        hasSteam = hasSteamShore,
                        skirmishMap = shoreChosenTmx,
                        configureSevenSeatAi = true,
                        mapDisplayName = shoreChosenTmx.fileName.toString(),
                    )
                }
            }
            val overviewPath = profileDir.resolve("profile-overview.txt")
            val mergedRows = linkedMapOf<String, String>()
            if (Files.isRegularFile(overviewPath)) {
                for (line in Files.readAllLines(overviewPath, StandardCharsets.UTF_8)) {
                    val key = line.substringBefore('|').trim()
                    if (key.startsWith("bench-")) mergedRows[key] = line
                }
            }
            for (s in summaries) {
                val formatted = String.format(
                    Locale.ROOT,
                    "%-8s @ %dx | map=%-36s | step=%6d | wall=%5.1fs | mult=%5.2fx (min=%5.2fx) | fps=%5.1f | frame(p50=%5.2f p95=%5.2f p99=%6.2f max=%6.2f)ms | peakLive=%4d",
                    s.caseId, s.rate, s.mapName, s.finalStep, s.wallSeconds,
                    s.meanMult, s.minMult, s.meanFps, s.p50FrameMs, s.p95FrameMs, s.p99FrameMs, s.maxFrameMs, s.peakLiveUnits,
                )
                mergedRows[formatted.substringBefore('|').trim()] = formatted
            }
            val overview = buildString {
                appendLine("=== ENG-P026 Real-GL Three-Workload Profile Overview ===")
                for (key in mergedRows.keys.sorted()) {
                    appendLine(mergedRows.getValue(key))
                }
            }
            Files.writeString(overviewPath, overview, StandardCharsets.UTF_8)
            assertTrue(summaries.isNotEmpty(), "Expected at least one profiled case")
            for (s in summaries) {
                assertTrue(s.finalStep >= 60L, "${s.caseId}@${s.rate}x made insufficient progress: step=${s.finalStep}")
                assertTrue(Files.isRegularFile(s.summaryJsonPath), "Missing 12-stage hotspot JSON: ${s.summaryJsonPath}")
            }
        } finally {
            if (!fullRun) {
                profileDir.toFile().deleteRecursively()
            }
        }
    }
}
