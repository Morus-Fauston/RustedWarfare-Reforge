package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.sim.DiagnosticGateLine
import com.rustedwarfare.reforge.core.sim.EnvelopeMode
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import com.rustedwarfare.reforge.core.sim.MaintenanceContract
import com.rustedwarfare.reforge.core.sim.MassNavBeachLandingBenchmark
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimHotspotCollector
import com.rustedwarfare.reforge.core.sim.SimHotspotStage
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import java.nio.file.Files
import java.nio.file.Path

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

/** Headless advance timing includes observation materialization and hotspot collection on each step. */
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
                orderIssuer = Pt1BaselineMatrixReporting::registerBenchCAiControllers,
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
                    orderIssuer = Pt1BaselineMatrixReporting::registerBenchCAiControllers,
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
        val warmup = if (includeWarmup && workloads.isNotEmpty()) {
            val first = workloads.first()
            val preset = presets.first()
            val completed = runWarmup(first, preset.config)
            "once before matrix: ${first.workloadId}, ${preset.label}, seed=$DEFAULT_SEED, steps=$completed"
        } else "none"

        val allRuns = mutableListOf<KinematicsRunMetrics>()
        val detChecks = mutableListOf<DeterminismCheckRecord>()
        val pacingRecords = mutableListOf<HeadlessPacingRecord>()
        val manifests = mutableListOf<ExperimentManifest>()

        for (workload in workloads) {
            val singleThreadRuns = mutableMapOf<Int, KinematicsRunMetrics>()
            var singleThreadLabel = ""
            val pending = mutableListOf<KinematicsRunMetrics>()

            fun compareWithReference(runs: List<KinematicsRunMetrics>) {
                for (r in runs) {
                    val ref = singleThreadRuns[r.seed] ?: continue
                    val exact = ref.finalStateSha256 == r.finalStateSha256
                    detChecks += DeterminismCheckRecord(
                        workloadId = workload.workloadId,
                        seed = r.seed,
                        singleThreadLabel = singleThreadLabel,
                        singleThreadSha256 = ref.finalStateSha256,
                        multiThreadLabel = r.configLabel,
                        multiThreadSha256 = r.finalStateSha256,
                        bitExactMatch = exact,
                    )
                    check(exact) {
                        "Bit-exact multi-core determinism violated on ${workload.workloadId} seed=${r.seed}: " +
                            "$singleThreadLabel=${ref.finalStateSha256} vs ${r.configLabel}=${r.finalStateSha256}"
                    }
                }
            }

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
                    priorWarmup = warmup,
                    gitSha = gitSha,
                )
                allRuns += batch.runs
                manifests.add(batch.manifest)
                if (preset.config.avoidanceThreads == 1 && preset.label.startsWith("ORCA+Soft-AdaptOn")) {
                    singleThreadLabel = preset.label
                    for (r in batch.runs) singleThreadRuns[r.seed] = r
                    // Diagnostic matrices can visit a threaded preset before the reference.
                    if (pending.isNotEmpty()) {
                        compareWithReference(pending)
                        pending.clear()
                    }
                } else if (preset.config.avoidanceThreads > 1) {
                    if (singleThreadRuns.isEmpty()) pending.addAll(batch.runs)
                    else compareWithReference(batch.runs)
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
            Pt1BaselineMatrixReporting.writeArtifacts(outputDir, report, workloads, presets, manifests)
        }
        return report
    }

    private fun runWarmup(workload: BaselineMatrixWorkload, config: KinematicsExperimentConfig): Int {
        val scenario = workload.scenarioFactory(DEFAULT_SEED)
        val init = SimulationContext.initialize(scenario, config)
        if (init !is InitResult.Accepted) return 0
        val ctx = init.context
        try {
            workload.orderIssuer(ctx)
            val warmupSteps = minOf(120, workload.steps)
            for (s in 0 until warmupSteps) {
                workload.onStep(ctx, s.toLong())
                ctx.advance(Step(s.toLong(), 1.0, "sim-tick"))
            }
            return warmupSteps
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

    private fun withSeed(scenario: Scenario, seed: Int): Scenario {
        val combat = scenario.combatContract ?: return scenario
        return scenario.copy(combatContract = combat.copy(worldSeed = seed))
    }

    /** Builds a 100% self-owned `160x120` 7-island archipelago map for Bench-C public mirror track. */
    fun buildBenchCMirrorMap(): MapDefinition = Pt1BaselineMatrixReporting.buildBenchCMirrorMap()

    private fun buildBenchCScenario(
        scenarioId: String,
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        maintenance: MaintenanceContract,
        seed: Int,
    ): Scenario = Pt1BaselineMatrixReporting.buildBenchCScenario(scenarioId, map, defs, maintenance, seed)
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
