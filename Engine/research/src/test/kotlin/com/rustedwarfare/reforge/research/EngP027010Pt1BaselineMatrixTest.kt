package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Automated smoke & full empirical baseline matrix runner test for `ENG-P027-010`:
 * - Default CI mode runs a fast 60-step public-mirror matrix smoke (Bench-A/B/C × `1T` vs `2T` + `ORCA-Only`)
 *   asserting zero safety violations, bit-exact multi-core determinism, and artifact emission (`manifest.json`,
 *   `summary.csv`, `headless-pacing.csv`, `metrics.jsonl.gz`);
 * - When `-Deng.p027.010.matrix.out=<dir>` is provided, runs the complete horizontal baseline × single/multi-core
 *   4-dimension empirical matrix across both public self-owned mirrors and optional local read-only external maps.
 */
class EngP027010Pt1BaselineMatrixTest {

    @Test
    fun warmupRunsOnlyBeforeTheFirstWorkloadAndPreset() {
        val presets = Pt1BaselineMatrixRunner.standardPresets(2).take(2)
        val loads = Pt1BaselineMatrixRunner.buildPublicMirrorWorkloads(2, 2, 2).take(2)
        for (warm in listOf(true, false)) {
            val order = mutableListOf<String>()
            val tracked = loads.map { load ->
                load.copy(orderIssuer = { ctx ->
                    order += "${load.workloadId}/${ctx.kinematicsConfig.avoidanceThreads}"
                    load.orderIssuer(ctx)
                })
            }
            val result = Pt1BaselineMatrixRunner.runMatrix(
                tracked, presets, includeWarmup = warm, includeDeferredPacing = false,
            )
            val expected = loads.flatMap { w -> presets.map { "${w.workloadId}/${it.config.avoidanceThreads}" } }
            assertEquals(if (warm) listOf(expected.first()) + expected else expected, order)
            assertEquals(4, result.runs.size)
            assertEquals(2, result.determinismChecks.size)
            assertTrue(result.determinismChecks.all { it.bitExactMatch })
        }
        val reversed = Pt1BaselineMatrixRunner.runMatrix(
            loads, presets.reversed(), includeWarmup = false, includeDeferredPacing = false,
        )
        assertEquals(2, reversed.determinismChecks.size)
        assertTrue(reversed.determinismChecks.all { it.bitExactMatch })
        assertEquals(presets.reversed().map { it.label }, reversed.runs.take(2).map { it.configLabel })
        val empty = Pt1BaselineMatrixRunner.runMatrix(emptyList(), presets)
        assertTrue(empty.runs.isEmpty() && empty.determinismChecks.isEmpty() && empty.headlessPacing.isEmpty())
    }

    @Test
    fun baselineMatrixRunnerExecutesCleanlyAndProducesReproducibleArtifacts() {
        val outRaw = System.getProperty("eng.p027.010.matrix.out")?.takeIf { it.isNotBlank() }
        val fullMode = outRaw != null
        val outDir = if (fullMode) Path.of(outRaw) else Files.createTempDirectory("eng-p027-010-matrix-smoke-")
        val stepsAB = System.getProperty("eng.p027.010.steps.ab")?.toIntOrNull() ?: if (fullMode) 1200 else 60
        val stepsC = System.getProperty("eng.p027.010.steps.c")?.toIntOrNull() ?: if (fullMode) 1200 else 60
        val safetyInterval = System.getProperty("eng.p027.010.safety.interval")?.toIntOrNull() ?: if (fullMode) 10 else 15
        val externalRoot = System.getProperty("eng.p027.010.external.root")
            ?.takeIf { it.isNotBlank() }
            ?.let(Path::of)

        try {
            val workloads = buildList {
                addAll(Pt1BaselineMatrixRunner.buildPublicMirrorWorkloads(stepsAB, stepsC, safetyInterval))
                if (fullMode && externalRoot != null) {
                    addAll(Pt1BaselineMatrixRunner.buildLocalExternalTmxWorkloads(externalRoot, stepsAB, stepsC, safetyInterval))
                }
            }
            val presets = if (fullMode) {
                Pt1BaselineMatrixRunner.standardPresets()
            } else {
                listOf(
                    BaselineMatrixPreset(
                        label = "ORCA+Soft-AdaptOn-1T",
                        config = KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(avoidanceThreads = 1),
                        enforceZeroSafetyViolations = true,
                    ),
                    BaselineMatrixPreset(
                        label = "ORCA+Soft-AdaptOn-2T",
                        config = KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(avoidanceThreads = 2),
                        enforceZeroSafetyViolations = true,
                    ),
                    BaselineMatrixPreset(
                        label = "ORCA-Only-1T",
                        config = KinematicsExperimentConfig.ORCA_ONLY.copy(avoidanceThreads = 1),
                    ),
                )
            }

            val report = Pt1BaselineMatrixRunner.runMatrix(
                workloads = workloads,
                presets = presets,
                seeds = listOf(2026003),
                outputDir = outDir,
                includeWarmup = fullMode,
                includeDeferredPacing = true,
            )

            assertEquals(workloads.size * presets.size, report.runs.size, "Expected one run record per workload x preset")
            assertTrue(report.determinismChecks.isNotEmpty(), "Expected single-core vs multi-core determinism checks")
            assertTrue(report.determinismChecks.all { it.bitExactMatch }, "Every multi-core run must match 1T SHA-256 bit-for-bit")
            assertTrue(report.headlessPacing.isNotEmpty(), "Expected deferred headless pacing records")

            val defaultRuns = report.runs.filter { it.configLabel.startsWith("ORCA+Soft-AdaptOn") }
            for (r in defaultRuns) {
                assertEquals(0L, r.safety.terrainPenetrationCount, "Zero terrain penetrations required for ${r.experimentId}")
                assertEquals(0L, r.safety.hardCoreViolationCount, "Zero hard-core violations required for ${r.experimentId}")
            }

            val manifestPath = outDir.resolve("manifest.json")
            assertTrue(Files.isRegularFile(manifestPath), "Missing manifest.json")
            assertTrue(Files.isRegularFile(outDir.resolve("summary.csv")), "Missing summary.csv")
            assertTrue(Files.isRegularFile(outDir.resolve("headless-pacing.csv")), "Missing headless-pacing.csv")
            assertTrue(Files.isRegularFile(outDir.resolve("metrics.jsonl.gz")), "Missing gzipped metrics.jsonl.gz")

            val manifestJson = Files.readString(manifestPath)
            val experiments = org.hjson.JsonValue.readJSON(manifestJson).asObject()["experiments"].asArray()
            assertEquals(workloads.size * presets.size, experiments.size())
            for (experiment in experiments) {
                val inputs = experiment.asObject()["matchInputs"].asArray()
                assertEquals(1, inputs.size())
                val warmup = inputs[0].asObject()["effective"].asObject()["priorWarmup"].asString()
                assertEquals(fullMode, warmup.startsWith("once before matrix"))
            }
            val expectedGitSha = Pt1BaselineMatrixRunner.resolveDefaultGitSha()
            assertTrue(
                manifestJson.contains("\"engineVersion\": \"${ResearchStateHash.RESEARCH_ENGINE_VERSION}\""),
                "manifest.json must record current engineVersion=${ResearchStateHash.RESEARCH_ENGINE_VERSION}",
            )
            assertTrue(
                manifestJson.contains("\"gitSha\": \"$expectedGitSha\""),
                "manifest.json gitSha must match current repository HEAD ($expectedGitSha)",
            )
            if (Files.exists(Path.of("").toAbsolutePath().normalize().parent?.resolve(".git") ?: Path.of(".git"))) {
                assertTrue(expectedGitSha != "unknown" && expectedGitSha.length >= 7, "Resolved gitSha should not be unknown")
            }
        } finally {
            if (!fullMode) {
                outDir.toFile().deleteRecursively()
            }
        }
    }
}
