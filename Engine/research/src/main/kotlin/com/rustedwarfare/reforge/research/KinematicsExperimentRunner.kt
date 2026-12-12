package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.navigation.FlowCostModulator
import com.rustedwarfare.reforge.core.navigation.LocalAvoidancePolicy
import com.rustedwarfare.reforge.core.sim.DiagnosticGateLine
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.drainStepDiagnostics
import com.rustedwarfare.reforge.core.sim.enableStepDiagnostics
import com.rustedwarfare.reforge.core.sim.usesExperimentInputs
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** Specification for a Track A multi-seed kinematics experiment batch. */
data class KinematicsExperimentSpec(
    val experimentId: String,
    val configLabel: String,
    val seeds: List<Int>,
    val steps: Int,
    val config: KinematicsExperimentConfig = KinematicsExperimentConfig.DEFAULT,
    val policyName: String = "builtin-default",
    val localAvoidancePolicy: LocalAvoidancePolicy? = null,
    val flowModulatorName: String = "none",
    val flowCostModulator: FlowCostModulator? = null,
    val gates: List<DiagnosticGateLine> = emptyList(),
    val safetySampleInterval: Int = 1,
    val assertSafetyInvariants: Boolean = true,
    val provenance: RunProvenance = RunProvenance(),
) {
    init {
        require(seeds.isNotEmpty()) { "seeds must not be empty" }
        require(steps > 0) { "steps must be > 0 (was $steps)" }
        require(safetySampleInterval >= 1) { "safetySampleInterval must be >= 1" }
    }
}

/** Aggregated output of [KinematicsExperimentRunner.runBatch]. */
data class KinematicsBatchResult(
    val manifest: ExperimentManifest,
    val runs: List<KinematicsRunMetrics>,
    val meanLatencyUsSummary: ScalarSummary,
    val totalTerrainPenetrations: Long,
    val totalHardCoreViolations: Long,
) {
    fun writeArtifacts(outputDir: Path) {
        Files.createDirectories(outputDir)
        manifest.writeJson(outputDir.resolve("ExperimentManifest.json"))
        val csv = buildString {
            append(KinematicsRunMetrics.csvHeader()).append('\n')
            for (r in runs) append(r.toCsvRow()).append('\n')
        }
        Files.writeString(outputDir.resolve("summary.csv"), csv, StandardCharsets.UTF_8)
        val jsonl = buildString {
            for (r in runs) append(r.toJsonLine()).append('\n')
        }
        Files.writeString(outputDir.resolve("metrics.jsonl"), jsonl, StandardCharsets.UTF_8)
    }
}

/**
 * Multi-seed Track A kinematics batch experiment runner (`ADR-024 §2.4` / `ENG-P027-007`).
 *
 * Drives `:Engine:core` headlessly with pluggable [LocalAvoidancePolicy] / [FlowCostModulator]
 * hooks, enforces hard safety invariants (`terrainPenetrationCount == 0`, `hardCoreViolationCount == 0`),
 * collects all 4 metric dimensions, and writes `ExperimentManifest.json`, `summary.csv`, and `metrics.jsonl`.
 */
object KinematicsExperimentRunner {
    fun runBatch(
        spec: KinematicsExperimentSpec,
        scenarioFactory: (seed: Int) -> Scenario,
        orderIssuer: (SimulationContext) -> Unit,
        onStep: (SimulationContext, Long) -> Unit = { _, _ -> },
        outputDir: Path? = null,
        gitSha: String = ExperimentManifest.resolveGitSha(),
        traceDirectory: Path? = null,
        priorWarmup: String = "none declared",
    ): KinematicsBatchResult {
        val frozen = spec.copy(
            seeds = spec.seeds.toList(),
            gates = spec.gates.toList(),
            provenance = spec.provenance.copy(
                requestedSelection = spec.provenance.requestedSelection?.toList(),
                resolvedLayers = spec.provenance.resolvedLayers?.toList(),
                policyParameters = spec.provenance.policyParameters?.toMap(),
            ),
        )
        return runFrozen(frozen, scenarioFactory, orderIssuer, onStep, outputDir, gitSha, traceDirectory, priorWarmup)
    }

    private fun runFrozen(
        spec: KinematicsExperimentSpec,
        scenarioFactory: (Int) -> Scenario,
        orderIssuer: (SimulationContext) -> Unit,
        onStep: (SimulationContext, Long) -> Unit,
        outputDir: Path?,
        gitSha: String,
        traceDirectory: Path?,
        priorWarmup: String,
    ): KinematicsBatchResult {
        val runs = ArrayList<KinematicsRunMetrics>(spec.seeds.size)
        val inputs = mutableListOf<RunInputs>()
        val host = HostFingerprint.capture()

        for ((match, seed) in spec.seeds.withIndex()) {
            val scenario = scenarioFactory(seed)
            val mobileIds = scenario.units.filter { u ->
                val def = scenario.unitDefinitions[u.typeId]
                def != null && def.building == null && def.movement.type != MovementType.NONE
            }.map { it.unitId }
            val init = SimulationContext.initialize(scenario, spec.config)
            check(init is InitResult.Accepted) { "Scenario '${scenario.scenarioId}' (seed=$seed) failed init: $init" }
            val ctx = init.context
            var trace: RunTraceWriter? = null
            try {
                ctx.setLocalAvoidancePolicy(spec.localAvoidancePolicy)
                ctx.setFlowCostModulator(spec.flowCostModulator)
                val world = ctx.world
                val identity = RunInputs(spec, scenario, ctx, gitSha, match, seed, priorWarmup)
                inputs.add(identity)
                identity.receipt.add("trace", traceDirectory != null)
                identity.receipt.add("initialMobileIds", InputCodec.value(mobileIds))
                if (traceDirectory != null) {
                    ctx.enableStepDiagnostics(world)
                    ctx.enablePlanningWorkDiagnostics(world)
                    ctx.enablePathDiagnostics(world)
                    ctx.enableMotionDiagnostics(world)
                    trace = RunTraceWriter(traceDirectory, match)
                    trace.begin(identity.receipt, host)
                }
                orderIssuer(ctx)

                val collector = KinematicsMetricsCollector(
                    totalMobileUnits = mobileIds.size,
                    gates = spec.gates,
                )
                for (stepIdx in 0L until spec.steps.toLong()) {
                    onStep(ctx, stepIdx)
                    check(
                        ctx.usesExperimentInputs(
                            world, scenario.automaticVision, spec.config, spec.localAvoidancePolicy, spec.flowCostModulator,
                        ),
                    ) { "World or rules changed after manifest capture at step $stepIdx" }
                    val t0 = System.nanoTime()
                    val obs = ctx.advance(Step(stepIdx, 1.0, "sim-tick"))
                    val elapsedNanos = (System.nanoTime() - t0).coerceAtLeast(0L)
                    val sampleSafety = ((stepIdx.toInt() + 1) % spec.safetySampleInterval == 0) ||
                        stepIdx == spec.steps.toLong() - 1L
                    val safety = if (sampleSafety) ctx.sampleKinematicsSafetyMetrics() else null
                    if (spec.assertSafetyInvariants && safety != null) {
                        check(safety.terrainPenetrationCount == 0) {
                            "Safety invariant I-1 violated in ${scenario.scenarioId} seed=$seed step=${obs.stepIndex}: " +
                                "terrainPenetrationCount=${safety.terrainPenetrationCount}"
                        }
                        check(safety.hardCoreViolationCount == 0) {
                            "Safety invariant I-2 violated in ${scenario.scenarioId} seed=$seed step=${obs.stepIndex}: " +
                                "hardCoreViolationCount=${safety.hardCoreViolationCount}"
                        }
                    }
                    collector.recordStep(elapsedNanos, obs, safety)
                    trace?.record(ctx.drainStepDiagnostics(world), obs, ctx, collector.passageEvents)
                }
                val finalSha = ResearchStateHash.simulationStateSha256(ctx)
                runs += collector.finish(
                    experimentId = spec.experimentId,
                    scenarioId = scenario.scenarioId,
                    configLabel = spec.configLabel,
                    seed = seed,
                    steps = spec.steps,
                    finalStateSha256 = finalSha,
                )
                trace?.finish(spec.steps, finalSha)
            } finally {
                try {
                    trace?.close()
                } finally {
                    ctx.close()
                }
            }
        }

        val ref = inputs.first()
        val manifest = ExperimentManifest(
            experimentId = spec.experimentId,
            gitSha = gitSha,
            contentSha256 = ref.contentHash,
            scenarioId = ref.scenarioId,
            scenarioSha256 = ref.sceneHash,
            host = host,
            matchInputs = inputs.map { it.receipt },
            config = spec.config,
            policyName = spec.policyName,
            flowModulatorName = spec.flowModulatorName,
            seeds = spec.seeds,
            stepsPerSeed = spec.steps,
        )
        val meanLatencies = DoubleArray(runs.size) { runs[it].latency.meanUs }
        val result = KinematicsBatchResult(
            manifest = manifest,
            runs = runs,
            meanLatencyUsSummary = ScalarSummary.of(meanLatencies),
            totalTerrainPenetrations = runs.sumOf { it.safety.terrainPenetrationCount },
            totalHardCoreViolations = runs.sumOf { it.safety.hardCoreViolationCount },
        )
        if (outputDir != null) {
            result.writeArtifacts(outputDir)
        }
        return result
    }
}
