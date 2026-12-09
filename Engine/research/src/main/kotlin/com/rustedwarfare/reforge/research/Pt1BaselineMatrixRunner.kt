package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.ai.BasicAiControllerFactory
import com.rustedwarfare.reforge.core.ai.BasicAiDifficulty
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.DiagnosticGateLine
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.EnvelopeMode
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import com.rustedwarfare.reforge.core.sim.MaintenanceContract
import com.rustedwarfare.reforge.core.sim.MassNavBeachLandingBenchmark
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimHotspotCollector
import com.rustedwarfare.reforge.core.sim.SimHotspotStage
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.io.BufferedOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.zip.GZIPOutputStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** One named algorithm/threading entry in the horizontal kinematics baseline matrix. */
data class BaselineMatrixPreset(
    val label: String,
    val config: KinematicsExperimentConfig,
    val enforceZeroSafetyViolations: Boolean = false,
)

/** One benchmark workload specification (scenario factory, order issuer, step hook, diagnostic gates). */
data class BaselineMatrixWorkload(
    val workloadId: String,
    val track: String,
    val mapLabel: String,
    val steps: Int,
    val safetySampleInterval: Int,
    val gates: List<DiagnosticGateLine>,
    val scenarioFactory: (seed: Int) -> Scenario,
    val orderIssuer: (SimulationContext) -> Unit,
    val onStep: (SimulationContext, Long) -> Unit = { _, _ -> },
)

/** Single-core vs multi-core bit-exact determinism verification record for one workload. */
data class DeterminismCheckRecord(
    val workloadId: String,
    val seed: Int,
    val singleThreadLabel: String,
    val singleThreadSha256: String,
    val multiThreadLabel: String,
    val multiThreadSha256: String,
    val bitExactMatch: Boolean,
)

/** Headless 7-stage hotspot timing breakdown measured without per-tick UI observation materialization. */
data class HeadlessPacingRecord(
    val workloadId: String,
    val configLabel: String,
    val steps: Int,
    val meanMs: Double,
    val p50Ms: Double,
    val p95Ms: Double,
    val p99Ms: Double,
    val maxMs: Double,
    val est1xHeadroomPct: Double,
    val estMaxMultiplier: Double,
    val stageMeanMs: Map<String, Double>,
)

/** Complete result of running [Pt1BaselineMatrixRunner.runMatrix]. */
data class BaselineMatrixReport(
    val gitSha: String,
    val engineVersion: String,
    val runs: List<KinematicsRunMetrics>,
    val determinismChecks: List<DeterminismCheckRecord>,
    val headlessPacing: List<HeadlessPacingRecord>,
)

/**
 * Pure-headless Track A horizontal baseline matrix runner (`ENG-P027-010` / `ADR-024 §2.4`).
 *
 * Evaluates standard orthogonal kinematics presets (`ORCA+Soft`, `ORCA-Only`, `Soft-Only`,
 * `Strict-Hard`, adaptive open-water toggle, and `1T / 4T / 8T` deterministic sharding) across
 * `Bench-A` (500-unit island circumnavigation), `Bench-B` (500-unit bidirectional crossing),
 * and `Bench-C` (7-seat land/sea/air AI skirmish) on both 100% self-owned public mirror maps and
 * optional local read-only external `.tmx` maps.
 */
object Pt1BaselineMatrixRunner {

    private const val ONE_X_FRAME_BUDGET_MS: Double = 16.6667
    private const val DEFAULT_SEED: Int = 2026003

    private val corePack: Pair<Map<String, UnitDefinition>, MaintenanceContract> by lazy {
        val pack = when (val loaded = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> loaded.value
            is ContentResult.Failure -> error("Failed to load built-in reforge:core pack: ${loaded.error}")
        }
        val requiredIds = MaintenanceContract.requiredBuildingTypeIds(pack.units)
        val prices = requiredIds.associateWith { id ->
            val def = pack.units.getValue(id)
            def.siteConstruction?.price ?: def.construction?.price ?: def.build?.price ?: 1000L
        }
        pack.units to MaintenanceContract(prices)
    }

    /** Standard orthogonal preset list covering horizontal baselines, adaptive neighbors, and multi-core sharding. */
    fun standardPresets(maxThreads: Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)): List<BaselineMatrixPreset> {
        val t4 = minOf(4, maxThreads).coerceAtLeast(2)
        val list = mutableListOf(
            BaselineMatrixPreset(
                label = "ORCA+Soft-AdaptOn-1T",
                config = KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(
                    adaptiveOpenWaterNeighbors = true,
                    avoidanceThreads = 1,
                ),
                enforceZeroSafetyViolations = true,
            ),
            BaselineMatrixPreset(
                label = "ORCA+Soft-AdaptOn-${t4}T",
                config = KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(
                    adaptiveOpenWaterNeighbors = true,
                    avoidanceThreads = t4,
                ),
                enforceZeroSafetyViolations = true,
            ),
        )
        if (maxThreads >= 8) {
            list += BaselineMatrixPreset(
                label = "ORCA+Soft-AdaptOn-8T",
                config = KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(
                    adaptiveOpenWaterNeighbors = true,
                    avoidanceThreads = 8,
                ),
                enforceZeroSafetyViolations = true,
            )
        }
        list += BaselineMatrixPreset(
            label = "ORCA+Soft-AdaptOff-1T",
            config = KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(
                adaptiveOpenWaterNeighbors = false,
                avoidanceThreads = 1,
            ),
            enforceZeroSafetyViolations = true,
        )
        list += BaselineMatrixPreset(
            label = "ORCA-Only-1T",
            config = KinematicsExperimentConfig.ORCA_ONLY.copy(
                adaptiveOpenWaterNeighbors = true,
                avoidanceThreads = 1,
            ),
        )
        list += BaselineMatrixPreset(
            label = "Soft-Only-1T",
            config = KinematicsExperimentConfig.SOFT_ONLY.copy(
                adaptiveOpenWaterNeighbors = true,
                avoidanceThreads = 1,
            ),
        )
        list += BaselineMatrixPreset(
            label = "Strict-Hard-1T",
            config = KinematicsExperimentConfig.STRICT_HARD_HULL.copy(
                adaptiveOpenWaterNeighbors = true,
                avoidanceThreads = 1,
            ),
        )
        return list
    }

    /** Builds north & south island strait crossing gates for Bench-A/B dual-lane flow balance. */
    fun beachStraitGates(map: MapDefinition): List<DiagnosticGateLine> {
        val wPx = map.widthTiles * map.tileWidth.toDouble()
        val hPx = map.heightTiles * map.tileHeight.toDouble()
        val midX = wPx * 0.50
        return listOf(
            DiagnosticGateLine(
                id = "north-strait",
                axisX = true,
                entryThreshold = midX - 80.0,
                exitThreshold = midX + 80.0,
                minOrtho = 0.0,
                maxOrtho = hPx * 0.35,
                positiveDirection = true,
            ),
            DiagnosticGateLine(
                id = "south-strait",
                axisX = true,
                entryThreshold = midX - 80.0,
                exitThreshold = midX + 80.0,
                minOrtho = hPx * 0.65,
                maxOrtho = hPx,
                positiveDirection = true,
            ),
        )
    }

    /** Builds the 100% self-owned public mirror Bench-A / Bench-B / Bench-C workloads. */
    fun buildPublicMirrorWorkloads(
        benchABSteps: Int = 1200,
        benchCSteps: Int = 1200,
        safetySampleInterval: Int = 10,
    ): List<BaselineMatrixWorkload> {
        val (defs, maintenance) = corePack
        val mirrorMap = MassNavBeachLandingBenchmark.mirrorMap()
        val gates = beachStraitGates(mirrorMap)
        val benchCMap = buildBenchCMirrorMap()
        return listOf(
            BaselineMatrixWorkload(
                workloadId = "Bench-A-Mirror",
                track = "public-mirror",
                mapLabel = "beach_landing_mirror (200x160)",
                steps = benchABSteps,
                safetySampleInterval = safetySampleInterval,
                gates = gates,
                scenarioFactory = { seed ->
                    withSeed(MassNavBeachLandingBenchmark.buildBenchAScenario(defs, mirrorMap), seed)
                },
                orderIssuer = { ctx -> MassNavBeachLandingBenchmark.issueBenchAOrders(ctx, mirrorMap) },
                onStep = { ctx, step -> MassNavBeachLandingBenchmark.onBenchAStep(ctx, step, mirrorMap) },
            ),
            BaselineMatrixWorkload(
                workloadId = "Bench-B-Mirror",
                track = "public-mirror",
                mapLabel = "beach_landing_mirror (200x160)",
                steps = benchABSteps,
                safetySampleInterval = safetySampleInterval,
                gates = gates,
                scenarioFactory = { seed ->
                    withSeed(MassNavBeachLandingBenchmark.buildBenchBScenario(defs, mirrorMap), seed)
                },
                orderIssuer = { ctx -> MassNavBeachLandingBenchmark.issueBenchBOrders(ctx, mirrorMap) },
                onStep = { ctx, step -> MassNavBeachLandingBenchmark.onBenchBStep(ctx, step, mirrorMap) },
            ),
            BaselineMatrixWorkload(
                workloadId = "Bench-C-Mirror",
                track = "public-mirror",
                mapLabel = "archipelago_7seat_mirror (160x120)",
                steps = benchCSteps,
                safetySampleInterval = safetySampleInterval,
                gates = emptyList(),
                scenarioFactory = { seed ->
                    buildBenchCScenario("bench-c-7seat-mirror", benchCMap, defs, maintenance, seed)
                },
                orderIssuer = ::registerBenchCAiControllers,
            ),
        )
    }

    /**
     * Optionally builds local read-only external TMX workloads (`[p2]Beach landing` and `[p6]Shore to Shore`)
     * when a local install root is explicitly provided and exists on disk. Never copies external assets.
     */
    fun buildLocalExternalTmxWorkloads(
        externalRoot: Path?,
        benchABSteps: Int = 1200,
        benchCSteps: Int = 1200,
        safetySampleInterval: Int = 10,
    ): List<BaselineMatrixWorkload> {
        if (externalRoot == null || !Files.isDirectory(externalRoot)) return emptyList()
        val (defs, maintenance) = corePack
        val fallbackRoots = listOf(
            externalRoot.resolve("assets/tilesets"),
            externalRoot.resolve("tilesets"),
            externalRoot.resolve("assets/maps/skirmish"),
            externalRoot.resolve("assets/maps"),
            externalRoot.resolve("assets"),
            externalRoot,
        ).filter { Files.isDirectory(it) }
        val workloads = mutableListOf<BaselineMatrixWorkload>()

        val beachTmx = externalRoot.resolve("assets/maps/skirmish/[p2]Beach landing (2p) [by hxyy].tmx")
        if (Files.isRegularFile(beachTmx)) {
            val loaded = ContentLoader.loadMap(beachTmx, fallbackRoots)
            if (loaded is ContentResult.Success) {
                val map = loaded.value
                val gates = beachStraitGates(map)
                workloads += BaselineMatrixWorkload(
                    workloadId = "Bench-A-OriginalTmx",
                    track = "local-original-tmx",
                    mapLabel = "${beachTmx.fileName} (${map.widthTiles}x${map.heightTiles})",
                    steps = benchABSteps,
                    safetySampleInterval = safetySampleInterval,
                    gates = gates,
                    scenarioFactory = { seed ->
                        withSeed(MassNavBeachLandingBenchmark.buildBenchAScenario(defs, map), seed)
                    },
                    orderIssuer = { ctx -> MassNavBeachLandingBenchmark.issueBenchAOrders(ctx, map) },
                    onStep = { ctx, step -> MassNavBeachLandingBenchmark.onBenchAStep(ctx, step, map) },
                )
                workloads += BaselineMatrixWorkload(
                    workloadId = "Bench-B-OriginalTmx",
                    track = "local-original-tmx",
                    mapLabel = "${beachTmx.fileName} (${map.widthTiles}x${map.heightTiles})",
                    steps = benchABSteps,
                    safetySampleInterval = safetySampleInterval,
                    gates = gates,
                    scenarioFactory = { seed ->
                        withSeed(MassNavBeachLandingBenchmark.buildBenchBScenario(defs, map), seed)
                    },
                    orderIssuer = { ctx -> MassNavBeachLandingBenchmark.issueBenchBOrders(ctx, map) },
                    onStep = { ctx, step -> MassNavBeachLandingBenchmark.onBenchBStep(ctx, step, map) },
                )
            }
        }

        val shoreTmx = externalRoot.resolve("assets/maps/skirmish/[p6]Shore to Shore (6p).tmx")
        if (Files.isRegularFile(shoreTmx)) {
            val loaded = ContentLoader.loadMap(shoreTmx, fallbackRoots)
            if (loaded is ContentResult.Success) {
                val map = loaded.value
                workloads += BaselineMatrixWorkload(
                    workloadId = "Bench-C-OriginalTmx",
                    track = "local-original-tmx",
                    mapLabel = "${shoreTmx.fileName} (${map.widthTiles}x${map.heightTiles})",
                    steps = benchCSteps,
                    safetySampleInterval = safetySampleInterval,
                    gates = emptyList(),
                    scenarioFactory = { seed ->
                        buildBenchCScenario("bench-c-7seat-original", map, defs, maintenance, seed)
                    },
                    orderIssuer = ::registerBenchCAiControllers,
                )
            }
        }
        return workloads
    }

    /** Resolves default git SHA preferring explicit [repoRoot], `-Drepo.root`, or current working directory. */
    fun resolveDefaultGitSha(repoRoot: Path? = null): String {
        val target = repoRoot
            ?: System.getProperty("repo.root")?.takeIf { it.isNotBlank() }?.let(Path::of)
            ?: Path.of("").toAbsolutePath().normalize()
        return ExperimentManifest.resolveGitSha(target)
    }

    /** Executes the full horizontal matrix, verifies 1T==NT bit-exactness, measures pacing, and writes artifacts. */
    fun runMatrix(
        workloads: List<BaselineMatrixWorkload>,
        presets: List<BaselineMatrixPreset> = standardPresets(),
        seeds: List<Int> = listOf(DEFAULT_SEED),
        outputDir: Path? = null,
        includeWarmup: Boolean = true,
        includeDeferredPacing: Boolean = true,
        gitSha: String = resolveDefaultGitSha(),
    ): BaselineMatrixReport {
        if (includeWarmup && workloads.isNotEmpty()) {
            runWarmup(workloads.first(), presets.first().config)
        }

        val allRuns = mutableListOf<KinematicsRunMetrics>()
        val detChecks = mutableListOf<DeterminismCheckRecord>()
        val pacingRecords = mutableListOf<HeadlessPacingRecord>()
        val refManifests = linkedMapOf<String, ExperimentManifest>()

        for (workload in workloads) {
            val singleThreadRuns = mutableMapOf<Int, KinematicsRunMetrics>()
            var singleThreadLabel = ""
            for (preset in presets) {
                val spec = KinematicsExperimentSpec(
                    experimentId = "${workload.workloadId}::${preset.label}",
                    configLabel = preset.label,
                    seeds = seeds,
                    steps = workload.steps,
                    config = preset.config,
                    gates = workload.gates,
                    safetySampleInterval = workload.safetySampleInterval,
                    assertSafetyInvariants = preset.enforceZeroSafetyViolations,
                )
                val batch = KinematicsExperimentRunner.runBatch(
                    spec = spec,
                    scenarioFactory = workload.scenarioFactory,
                    orderIssuer = workload.orderIssuer,
                    onStep = workload.onStep,
                    gitSha = gitSha,
                )
                allRuns += batch.runs
                if (workload.workloadId !in refManifests) {
                    refManifests[workload.workloadId] = batch.manifest
                }
                if (preset.config.avoidanceThreads == 1 && preset.label.startsWith("ORCA+Soft-AdaptOn")) {
                    singleThreadLabel = preset.label
                    for (r in batch.runs) singleThreadRuns[r.seed] = r
                } else if (preset.config.avoidanceThreads > 1 && singleThreadRuns.isNotEmpty()) {
                    for (r in batch.runs) {
                        val ref = singleThreadRuns[r.seed] ?: continue
                        val exact = ref.finalStateSha256 == r.finalStateSha256
                        detChecks += DeterminismCheckRecord(
                            workloadId = workload.workloadId,
                            seed = r.seed,
                            singleThreadLabel = singleThreadLabel,
                            singleThreadSha256 = ref.finalStateSha256,
                            multiThreadLabel = preset.label,
                            multiThreadSha256 = r.finalStateSha256,
                            bitExactMatch = exact,
                        )
                        check(exact) {
                            "Bit-exact multi-core determinism violated on ${workload.workloadId} seed=${r.seed}: " +
                                "$singleThreadLabel=${ref.finalStateSha256} vs ${preset.label}=${r.finalStateSha256}"
                        }
                    }
                }
            }

            if (includeDeferredPacing) {
                for (preset in presets.filter { it.label.startsWith("ORCA+Soft-AdaptOn") }) {
                    pacingRecords += measureDeferredHeadlessPacing(
                        workload = workload,
                        preset = preset,
                        seed = seeds.first(),
                    )
                }
            }
        }

        val report = BaselineMatrixReport(
            gitSha = gitSha,
            engineVersion = ResearchStateHash.RESEARCH_ENGINE_VERSION,
            runs = allRuns,
            determinismChecks = detChecks,
            headlessPacing = pacingRecords,
        )
        if (outputDir != null) {
            writeArtifacts(outputDir, report, workloads, presets, refManifests)
        }
        return report
    }

    private fun runWarmup(workload: BaselineMatrixWorkload, config: KinematicsExperimentConfig) {
        val scenario = workload.scenarioFactory(DEFAULT_SEED)
        val init = SimulationContext.initialize(scenario, config)
        if (init !is InitResult.Accepted) return
        val ctx = init.context
        try {
            workload.orderIssuer(ctx)
            val warmupSteps = minOf(120, workload.steps)
            for (s in 0 until warmupSteps) {
                workload.onStep(ctx, s.toLong())
                ctx.advance(Step(s.toLong(), 1.0, "sim-tick"))
            }
        } finally {
            ctx.close()
        }
    }

    private fun measureDeferredHeadlessPacing(
        workload: BaselineMatrixWorkload,
        preset: BaselineMatrixPreset,
        seed: Int,
    ): HeadlessPacingRecord {
        val scenario = workload.scenarioFactory(seed)
        val init = SimulationContext.initialize(scenario, preset.config)
        check(init is InitResult.Accepted) { "Pacing init failed for ${workload.workloadId}: $init" }
        val ctx = init.context
        val collector = SimHotspotCollector()
        ctx.hotspotCollector = collector
        val stepNanos = LongArray(workload.steps)
        val stageTotals = LongArray(SimHotspotStage.entries.size)
        try {
            workload.orderIssuer(ctx)
            for (s in 0 until workload.steps) {
                workload.onStep(ctx, s.toLong())
                collector.reset()
                val t0 = System.nanoTime()
                ctx.advance(Step(s.toLong(), 1.0, "sim-tick"))
                stepNanos[s] = (System.nanoTime() - t0).coerceAtLeast(0L)
                collector.drainTo(stageTotals)
            }
        } finally {
            ctx.close()
        }
        val sortedMs = stepNanos.map { it / 1_000_000.0 }.sorted()
        fun pct(p: Double): Double = sortedMs[((sortedMs.size - 1) * p).toInt().coerceIn(0, sortedMs.lastIndex)]
        val meanMs = sortedMs.average()
        val stageMap = linkedMapOf<String, Double>()
        for (st in SimHotspotStage.entries) {
            stageMap[st.name] = (stageTotals[st.ordinal] / 1_000_000.0) / workload.steps.coerceAtLeast(1)
        }
        return HeadlessPacingRecord(
            workloadId = workload.workloadId,
            configLabel = preset.label,
            steps = workload.steps,
            meanMs = meanMs,
            p50Ms = pct(0.50),
            p95Ms = pct(0.95),
            p99Ms = pct(0.99),
            maxMs = sortedMs.last(),
            est1xHeadroomPct = (ONE_X_FRAME_BUDGET_MS - meanMs) / ONE_X_FRAME_BUDGET_MS * 100.0,
            estMaxMultiplier = if (meanMs > 1e-6) ONE_X_FRAME_BUDGET_MS / meanMs else 999.0,
            stageMeanMs = stageMap,
        )
    }

    private fun writeArtifacts(
        outputDir: Path,
        report: BaselineMatrixReport,
        workloads: List<BaselineMatrixWorkload>,
        presets: List<BaselineMatrixPreset>,
        refManifests: Map<String, ExperimentManifest>,
    ) {
        Files.createDirectories(outputDir)

        val csv = buildString {
            append(KinematicsRunMetrics.csvHeader()).append('\n')
            for (r in report.runs) append(r.toCsvRow()).append('\n')
        }
        Files.writeString(outputDir.resolve("summary.csv"), csv, StandardCharsets.UTF_8)

        val pacingCsv = buildString {
            append("workloadId,configLabel,steps,meanMs,p50Ms,p95Ms,p99Ms,maxMs,est1xHeadroomPct,estMaxMultiplier")
            for (st in SimHotspotStage.entries) append(',').append(st.name).append("_ms")
            append('\n')
            for (p in report.headlessPacing) {
                append(KinematicsRunMetrics.csvEscape(p.workloadId)).append(',')
                append(KinematicsRunMetrics.csvEscape(p.configLabel)).append(',')
                append(p.steps).append(',')
                append(fmt(p.meanMs, 4)).append(',')
                append(fmt(p.p50Ms, 4)).append(',')
                append(fmt(p.p95Ms, 4)).append(',')
                append(fmt(p.p99Ms, 4)).append(',')
                append(fmt(p.maxMs, 4)).append(',')
                append(fmt(p.est1xHeadroomPct, 2)).append(',')
                append(fmt(p.estMaxMultiplier, 2))
                for (st in SimHotspotStage.entries) {
                    append(',').append(fmt(p.stageMeanMs[st.name] ?: 0.0, 4))
                }
                append('\n')
            }
        }
        Files.writeString(outputDir.resolve("headless-pacing.csv"), pacingCsv, StandardCharsets.UTF_8)

        val jsonlBytes = buildString {
            for (r in report.runs) append(r.toJsonLine()).append('\n')
        }.toByteArray(StandardCharsets.UTF_8)
        GZIPOutputStream(BufferedOutputStream(Files.newOutputStream(outputDir.resolve("metrics.jsonl.gz")))).use { gz ->
            gz.write(jsonlBytes)
        }

        val manifestJson = buildManifestJson(report, workloads, presets, refManifests)
        Files.writeString(outputDir.resolve("manifest.json"), manifestJson, StandardCharsets.UTF_8)
    }

    private fun buildManifestJson(
        report: BaselineMatrixReport,
        workloads: List<BaselineMatrixWorkload>,
        presets: List<BaselineMatrixPreset>,
        refManifests: Map<String, ExperimentManifest>,
    ): String = buildString {
        appendLine("{")
        appendLine("  \"schemaVersion\": \"pt1-baseline-matrix.v1\",")
        appendLine("  \"engineVersion\": \"${ResearchStateHash.escapeJson(report.engineVersion)}\",")
        appendLine("  \"gitSha\": \"${ResearchStateHash.escapeJson(report.gitSha)}\",")
        appendLine("  \"environment\": {")
        appendLine("    \"osName\": \"${ResearchStateHash.escapeJson(System.getProperty("os.name") ?: "unknown")}\",")
        appendLine("    \"osArch\": \"${ResearchStateHash.escapeJson(System.getProperty("os.arch") ?: "unknown")}\",")
        appendLine("    \"jvmVersion\": \"${ResearchStateHash.escapeJson(System.getProperty("java.version") ?: "unknown")}\",")
        appendLine("    \"availableProcessors\": ${Runtime.getRuntime().availableProcessors()}")
        appendLine("  },")
        appendLine("  \"workloads\": [")
        workloads.forEachIndexed { idx, w ->
            val m = refManifests[w.workloadId]
            val comma = if (idx == workloads.lastIndex) "" else ","
            appendLine(
                "    {\"workloadId\": \"${ResearchStateHash.escapeJson(w.workloadId)}\", " +
                    "\"track\": \"${ResearchStateHash.escapeJson(w.track)}\", " +
                    "\"mapLabel\": \"${ResearchStateHash.escapeJson(w.mapLabel)}\", " +
                    "\"steps\": ${w.steps}, " +
                    "\"contentSha256\": \"${m?.contentSha256 ?: ""}\", " +
                    "\"scenarioSha256\": \"${m?.scenarioSha256 ?: ""}\"}$comma",
            )
        }
        appendLine("  ],")
        appendLine("  \"presets\": [")
        presets.forEachIndexed { idx, p ->
            val comma = if (idx == presets.lastIndex) "" else ","
            appendLine(
                "    {\"label\": \"${ResearchStateHash.escapeJson(p.label)}\", " +
                    "\"enableOrca\": ${p.config.enableOrca}, " +
                    "\"adaptiveOpenWaterNeighbors\": ${p.config.adaptiveOpenWaterNeighbors}, " +
                    "\"enableSoftSeparation\": ${p.config.enableSoftSeparation}, " +
                    "\"envelopeMode\": \"${p.config.envelopeMode.name}\", " +
                    "\"avoidanceThreads\": ${p.config.avoidanceThreads}}$comma",
            )
        }
        appendLine("  ],")
        appendLine("  \"determinismChecks\": [")
        report.determinismChecks.forEachIndexed { idx, d ->
            val comma = if (idx == report.determinismChecks.lastIndex) "" else ","
            appendLine(
                "    {\"workloadId\": \"${ResearchStateHash.escapeJson(d.workloadId)}\", " +
                    "\"seed\": ${d.seed}, " +
                    "\"singleThreadLabel\": \"${ResearchStateHash.escapeJson(d.singleThreadLabel)}\", " +
                    "\"multiThreadLabel\": \"${ResearchStateHash.escapeJson(d.multiThreadLabel)}\", " +
                    "\"sha256\": \"${d.singleThreadSha256}\", " +
                    "\"bitExactMatch\": ${d.bitExactMatch}}$comma",
            )
        }
        appendLine("  ]")
        appendLine("}")
    }

    private fun withSeed(scenario: Scenario, seed: Int): Scenario {
        val combat = scenario.combatContract ?: return scenario
        return scenario.copy(combatContract = combat.copy(worldSeed = seed))
    }

    /** Builds a 100% self-owned `160x120` 7-island archipelago map for Bench-C public mirror track. */
    fun buildBenchCMirrorMap(): MapDefinition {
        val w = 160
        val h = 120
        val total = w * h
        val landBlocked = BooleanArray(total) { true }
        val waterBlocked = BooleanArray(total) { false }
        val hoverBlocked = BooleanArray(total) { false }
        val waterCells = BooleanArray(total) { true }
        val poolCells = BooleanArray(total) { false }
        val gids = IntArray(total) { 2 }

        // 7 land bases arranged on twin opposing shores + 1 central strategic island
        val islands = listOf(
            Triple(24, 24, 15),
            Triple(24, 60, 15),
            Triple(24, 96, 15),
            Triple(136, 20, 15),
            Triple(136, 48, 15),
            Triple(136, 76, 15),
            Triple(136, 102, 14),
            Triple(80, 60, 14),
        )
        for ((cx, cy, rad) in islands) {
            for (r in (cy - rad)..(cy + rad)) {
                for (c in (cx - rad)..(cx + rad)) {
                    if (c !in 2 until (w - 2) || r !in 2 until (h - 2)) continue
                    val d2 = (c - cx) * (c - cx) + (r - cy) * (r - cy)
                    if (d2 <= rad * rad) {
                        val idx = r * w + c
                        landBlocked[idx] = false
                        waterBlocked[idx] = true
                        waterCells[idx] = false
                        gids[idx] = 1
                    }
                }
            }
            for ((dc, dr) in listOf(-4 to -4, 4 to -4, -4 to 4, 4 to 4)) {
                val pc = (cx + dc).coerceIn(3, w - 4)
                val pr = (cy + dr).coerceIn(3, h - 4)
                poolCells[pr * w + pc] = true
                gids[pr * w + pc] = 4
            }
        }
        val falseGrid = BlockingGrid(w, h, hoverBlocked)
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = gids,
            blocking = BlockingGrid(w, h, landBlocked),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = falseGrid,
            overCliffBlockingOverride = falseGrid,
            overCliffWaterBlockingOverride = falseGrid,
            resourcePoolsOverride = poolCells,
            waterCellsOverride = waterCells,
            nativeLiquidCellsOverride = waterCells,
            triggerInfo = MapTriggerInfo(mapType = "skirmish"),
        )
    }

    private fun buildBenchCScenario(
        scenarioId: String,
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        maintenance: MaintenanceContract,
        seed: Int,
    ): Scenario {
        val seatCount = 7
        val players = (0 until seatCount).map { idx ->
            val team = if (idx % 2 == 0) "team-a" else "team-b"
            Player("p${idx + 1}", PlayerControl.AI, team)
        }
        val anchors = resolveSevenLandAnchors(map)
        val spawns = mutableListOf<UnitSpawn>()
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val placedLandPositions = mutableListOf<Position>()
        val placedWaterPositions = mutableListOf<Position>()
        val placedAirPositions = mutableListOf<Position>()
        for (idx in 0 until seatCount) {
            val pid = "p${idx + 1}"
            val anchor = anchors[idx]
            val heading = if (anchor.x < map.widthTiles * tw * 0.5) 0.0 else 180.0
            spawns += UnitSpawn("$pid-cc", pid, "commandCenter", anchor, heading)
            val landOffsets = listOf(
                105.0 to 0.0, -105.0 to 0.0, 0.0 to 105.0, 0.0 to -105.0,
                135.0 to 50.0, -135.0 to 50.0, 135.0 to -50.0, -135.0 to -50.0,
                150.0 to 0.0, -150.0 to 0.0, 0.0 to 150.0, 0.0 to -150.0,
            )
            val landTypes = listOf("builder")
            var placedLand = 0
            for ((ox, oy) in landOffsets) {
                if (placedLand >= landTypes.size) break
                val px = (anchor.x + ox).coerceIn(40.0, map.widthTiles * tw - 40.0)
                val py = (anchor.y + oy).coerceIn(40.0, map.heightTiles * th - 40.0)
                val clearOfBases = anchors.all { a ->
                    val dx = px - a.x; val dy = py - a.y
                    dx * dx + dy * dy >= 96.0 * 96.0
                }
                val clearOfPeers = placedLandPositions.all { p ->
                    val dx = px - p.x; val dy = py - p.y
                    dx * dx + dy * dy >= 52.0 * 52.0
                }
                val col = (px / tw).toInt().coerceIn(0, map.widthTiles - 1)
                val row = (py / th).toInt().coerceIn(0, map.heightTiles - 1)
                val onPool = map.isResourcePool(col, row)
                if (!onPool && clearOfBases && clearOfPeers && isClearOnGrid(map, px, py, 20.0, waterDomain = false)) {
                    val pos = Position(px, py)
                    placedLandPositions += pos
                    spawns += UnitSpawn("$pid-land-$placedLand", pid, landTypes[placedLand], pos, heading)
                    placedLand++
                }
            }
            val waterSpot = findNearestClearSpot(
                map, anchor.x, anchor.y, 24.0, waterDomain = true, maxTileRadius = 48,
                avoid = anchors + placedLandPositions + placedWaterPositions, minAvoidDist = 96.0,
            )
            if (waterSpot != null) {
                placedWaterPositions += waterSpot
                spawns += UnitSpawn("$pid-sea-0", pid, "gunBoat", waterSpot, heading)
            }
            val airX = (anchor.x + (if (idx % 2 == 0) 95.0 else -95.0)).coerceIn(48.0, map.widthTiles * tw - 48.0)
            val airY = (anchor.y - 95.0 + (idx % 3) * 32.0).coerceIn(48.0, map.heightTiles * th - 48.0)
            val airPos = Position(airX, airY)
            val allSurface = placedLandPositions + placedWaterPositions + placedAirPositions
            if (allSurface.all { (airPos.x - it.x) * (airPos.x - it.x) + (airPos.y - it.y) * (airPos.y - it.y) >= 48.0 * 48.0 }) {
                placedAirPositions += airPos
                spawns += UnitSpawn("$pid-air-0", pid, "gunShip", airPos, heading)
            }
        }
        val objIds = spawns.mapIndexed { idx, u -> u.unitId to (idx + 100L) }.toMap()
        return Scenario(
            scenarioId = scenarioId,
            map = map,
            unitDefinitions = defs,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = KnowledgeRules(
                retention = TerrainRetention.MEMORY,
                pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                shareAlliedVision = true,
            ),
            combatContract = CombatContract(
                worldSeed = seed,
                initialFrameCounter = -1,
                unitObjectIds = objIds,
                nextObjectId = spawns.size + 500L,
            ),
            economyContract = EconomyContract(players.associate { it.playerId to 4_000L }),
            maintenanceContract = maintenance,
            matchRulesContract = MatchRulesContract(winMode = MatchWinMode.STANDARD, incomeMultiplier = 1.0f),
        )
    }

    private fun resolveSevenLandAnchors(map: MapDefinition): List<Position> {
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val result = mutableListOf<Position>()
        val ccSpawns = map.startingUnits.filter {
            it.unitType.equals("commandCenter", ignoreCase = true) ||
                it.unitType.equals("command_center", ignoreCase = true)
        }
        for (su in ccSpawns) {
            val pos = Position(su.worldX, su.worldY)
            if (isClearOnGrid(map, pos.x, pos.y, 32.0, waterDomain = false) &&
                result.none { abs(it.x - pos.x) < 120.0 && abs(it.y - pos.y) < 120.0 }
            ) {
                result += pos
            }
            if (result.size >= 7) return result
        }
        val normalizedTargets = listOf(
            0.15 to 0.20,
            0.15 to 0.50,
            0.15 to 0.80,
            0.85 to 0.17,
            0.85 to 0.40,
            0.85 to 0.63,
            0.85 to 0.85,
            0.50 to 0.50,
            0.50 to 0.25,
            0.50 to 0.75,
        )
        for ((nx, ny) in normalizedTargets) {
            if (result.size >= 7) break
            val found = findNearestClearSpot(
                map = map,
                originX = nx * map.widthTiles * tw,
                originY = ny * map.heightTiles * th,
                radius = 32.0,
                waterDomain = false,
                maxTileRadius = 40,
                avoid = result,
                minAvoidDist = 160.0,
            )
            if (found != null) result += found
        }
        check(result.size >= 7) { "Failed to resolve 7 clear land anchors on ${map.widthTiles}x${map.heightTiles} map" }
        return result.take(7)
    }

    private fun isClearOnGrid(
        map: MapDefinition,
        worldX: Double,
        worldY: Double,
        radius: Double,
        waterDomain: Boolean,
    ): Boolean {
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val worldW = map.widthTiles * tw
        val worldH = map.heightTiles * th
        if (worldX < radius + tw || worldX > worldW - radius - tw) return false
        if (worldY < radius + th || worldY > worldH - radius - th) return false
        val cMin = floor((worldX - radius) / tw).toInt().coerceIn(0, map.widthTiles - 1)
        val cMax = ceil((worldX + radius) / tw).toInt().coerceIn(0, map.widthTiles - 1)
        val rMin = floor((worldY - radius) / th).toInt().coerceIn(0, map.heightTiles - 1)
        val rMax = ceil((worldY + radius) / th).toInt().coerceIn(0, map.heightTiles - 1)
        val grid = if (waterDomain) map.waterBlocking else map.blocking
        for (r in rMin..rMax) {
            for (c in cMin..cMax) {
                if (grid.isBlocked(c, r)) return false
            }
        }
        return true
    }

    private fun findNearestClearSpot(
        map: MapDefinition,
        originX: Double,
        originY: Double,
        radius: Double,
        waterDomain: Boolean,
        maxTileRadius: Int,
        avoid: List<Position> = emptyList(),
        minAvoidDist: Double = 0.0,
    ): Position? {
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val baseC = (originX / tw).toInt().coerceIn(2, map.widthTiles - 3)
        val baseR = (originY / th).toInt().coerceIn(2, map.heightTiles - 3)
        val minAvoidSq = minAvoidDist * minAvoidDist
        for (rad in 0..maxTileRadius) {
            for (dr in -rad..rad) {
                for (dc in -rad..rad) {
                    if (abs(dr) != rad && abs(dc) != rad) continue
                    val c = baseC + dc
                    val r = baseR + dr
                    if (c !in 2 until (map.widthTiles - 2) || r !in 2 until (map.heightTiles - 2)) continue
                    val wx = (c + 0.5) * tw
                    val wy = (r + 0.5) * th
                    if (!isClearOnGrid(map, wx, wy, radius, waterDomain)) continue
                    if (avoid.any { (wx - it.x) * (wx - it.x) + (wy - it.y) * (wy - it.y) < minAvoidSq }) continue
                    return Position(wx, wy)
                }
            }
        }
        return null
    }

    private fun registerBenchCAiControllers(ctx: SimulationContext) {
        val diffs = listOf(
            BasicAiDifficulty.HARD,
            BasicAiDifficulty.HARD,
            BasicAiDifficulty.NORMAL,
            BasicAiDifficulty.NORMAL,
            BasicAiDifficulty.NORMAL,
            BasicAiDifficulty.NORMAL,
            BasicAiDifficulty.EASY,
        )
        for (idx in diffs.indices) {
            ctx.registerAiController(ctx.world, "p${idx + 1}", BasicAiControllerFactory.create(diffs[idx]))
        }
    }

    private fun fmt(v: Double, decimals: Int): String =
        String.format(Locale.US, "%.${decimals}f", if (v.isFinite()) v else 0.0)
}

/**
 * Uncapped CLI entry point for full host-CPU horizontal baseline & multi-core scaling runs.
 * Usage: `java -cp <classpath> com.rustedwarfare.reforge.research.Pt1BaselineMatrixRunnerKt --out <dir> [--external-root <path>] [--repo-root <path>] [--git-sha <sha>] [--steps-ab 1200] [--steps-c 1200] [--max-threads 8]`
 */
fun main(args: Array<String>) {
    var outDir: Path? = null
    var externalRoot: Path? = null
    var repoRoot: Path? = null
    var explicitGitSha: String? = null
    var stepsAB = 1200
    var stepsC = 1200
    var safetyInterval = 10
    var maxThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--out" -> { outDir = Path.of(args[++i]) }
            "--external-root" -> { externalRoot = Path.of(args[++i]) }
            "--repo-root" -> { repoRoot = Path.of(args[++i]) }
            "--git-sha" -> { explicitGitSha = args[++i].takeIf { it.isNotBlank() } }
            "--steps-ab" -> { stepsAB = args[++i].toInt() }
            "--steps-c" -> { stepsC = args[++i].toInt() }
            "--safety-interval" -> { safetyInterval = args[++i].toInt() }
            "--max-threads" -> { maxThreads = args[++i].toInt().coerceIn(2, 16) }
            else -> error("Unknown argument: ${args[i]}")
        }
        i++
    }
    val targetOut = requireNotNull(outDir) { "--out <dir> is required" }
    val resolvedGitSha = explicitGitSha ?: Pt1BaselineMatrixRunner.resolveDefaultGitSha(repoRoot)
    val workloads = buildList {
        addAll(Pt1BaselineMatrixRunner.buildPublicMirrorWorkloads(stepsAB, stepsC, safetyInterval))
        addAll(Pt1BaselineMatrixRunner.buildLocalExternalTmxWorkloads(externalRoot, stepsAB, stepsC, safetyInterval))
    }
    val presets = Pt1BaselineMatrixRunner.standardPresets(maxThreads = maxThreads)
    val report = Pt1BaselineMatrixRunner.runMatrix(
        workloads = workloads,
        presets = presets,
        seeds = listOf(2026003),
        outputDir = targetOut,
        includeWarmup = true,
        includeDeferredPacing = true,
        gitSha = resolvedGitSha,
    )
    println(
        "PT1_BASELINE_MATRIX_DONE runs=${report.runs.size} detChecks=${report.determinismChecks.size} " +
            "allBitExact=${report.determinismChecks.all { it.bitExactMatch }} gitSha=$resolvedGitSha out=$targetOut",
    )
}
