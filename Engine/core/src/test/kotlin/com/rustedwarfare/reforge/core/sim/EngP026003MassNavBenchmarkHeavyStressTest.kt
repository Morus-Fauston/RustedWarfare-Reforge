package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Locale
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

@Tag("heavy-bench")
class EngP026003MassNavBenchmarkHeavyStressTest {

    private fun coreDefinitions() =
        (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

    private data class ProfileResult(
        val sceneId: String,
        val steps: Int,
        val aliveCount: Int,
        val movedCount: Int,
        val movedByOwner: Map<String, Int>,
        val meanMs: Double,
        val p50Ms: Double,
        val p95Ms: Double,
        val p99Ms: Double,
        val maxMs: Double,
        val sampledHeapPeakBytes: Long?,
        val stageMeanMs: Map<SimHotspotStage, Double>,
    ) {
        fun formatReport(): String = buildString {
            appendLine("scene=$sceneId steps=$steps alive=$aliveCount/500 moved=$movedCount/500 sampledHeapPeakBytes=${sampledHeapPeakBytes ?: "unavailable"} heapSampleIntervalSteps=60")
            appendLine(
                String.format(
                    Locale.ROOT,
                    "allStepsWithCollectorMs: mean=%.3f p50=%.3f p95=%.3f p99=%.3f max=%.3f (est1xHeadroom=%.1f%%, estMaxMult=%.2fx)",
                    meanMs, p50Ms, p95Ms, p99Ms, maxMs,
                    ((16.667 - meanMs) / 16.667 * 100.0),
                    if (meanMs > 1e-6) 16.667 / meanMs else 999.0,
                ),
            )
            val totalStage = stageMeanMs.values.sum().coerceAtLeast(1e-6)
            for ((st, ms) in stageMeanMs.entries.sortedByDescending { it.value }) {
                appendLine(String.format(Locale.ROOT, "  %-18s : %7.3f ms/step (%5.1f%%)", st.name, ms, ms / totalStage * 100.0))
            }
        }
    }

    private fun runHeadlessProfile(
        entry: ScenarioCatalogEntry,
        steps: Int,
        outDir: Path?,
    ): ProfileResult {
        val defs = coreDefinitions()
        val scenario = entry.buildScenario(defs)
        assertEquals(500, scenario.units.size, "${entry.id} must spawn exactly 500 units")
        val capsuleHardCoreCount = scenario.units.count { scenario.unitDefinitions.getValue(it.typeId).hardCoreCollision is MovementCollisionShape.Capsule }
        val circleHardCoreCount = scenario.units.count { scenario.unitDefinitions.getValue(it.typeId).hardCoreCollision is MovementCollisionShape.Circle }
        assertEquals(20, capsuleHardCoreCount, "${entry.id} must mix 20 capital shrunk-capsule-core warships")
        assertEquals(480, circleHardCoreCount, "${entry.id} must mix 480 regular inscribed-circle-core craft")

        val init = SimulationContext.initialize(scenario)
        assertTrue(init is InitResult.Accepted, "${entry.id} failed to initialize: $init")
        val ctx = init.context
        val collector = SimHotspotCollector()
        ctx.hotspotCollector = collector
        val stepNanos = LongArray(steps)
        val stageTotals = LongArray(SimHotspotStage.entries.size)
        // Sample JVM heap usage every 60 steps, starting at step zero.
        val heapSamples = LongArray(steps) { -1L }

        val initialPosById: Map<String, Position>
        val finalUnits: List<UnitObservation>
        try {
            initialPosById = ctx.observe().units.associate { it.unitId to it.position }
            entry.issueOrders(ctx)
            for (s in 0 until steps) {
                entry.onStep(ctx, s.toLong())
                collector.reset()
                val t0 = System.nanoTime()
                ctx.advanceInternal(Step(s.toLong(), 1.0, "sim-tick"), materializeObservation = false) {}
                stepNanos[s] = System.nanoTime() - t0
                collector.drainTo(stageTotals)
                if (s % 60 == 0) {
                    val rt = Runtime.getRuntime()
                    heapSamples[s] = rt.totalMemory() - rt.freeMemory()
                }
            }
            finalUnits = ctx.observe().units
        } finally {
            ctx.close()
        }

        assertEquals(SimHotspotStage.COUNT, stageTotals.size)
        assertTrue(stageTotals[SimHotspotStage.SIM_RULES.ordinal] > 0)
        assertTrue(stageTotals.sum() in 1L..stepNanos.sum())
        val sortedMs = stepNanos.map { it / 1_000_000.0 }.sorted()
        fun pct(p: Double): Double = sortedMs[((sortedMs.size - 1) * p).toInt().coerceIn(0, sortedMs.lastIndex)]
        val meanMs = sortedMs.average()
        val p50Ms = pct(0.50)
        val p95Ms = pct(0.95)
        val p99Ms = pct(0.99)
        val maxMs = sortedMs.last()
        val aliveCount = finalUnits.count { it.alive }
        val movedByOwner = finalUnits.groupBy { it.ownerPlayerId }.mapValues { (_, list) ->
            list.count { u ->
                val p0 = initialPosById[u.unitId] ?: return@count false
                hypot(u.position.x - p0.x, u.position.y - p0.y) >= 8.0
            }
        }
        val movedCount = movedByOwner.values.sum()
        val stageMeanMs = SimHotspotStage.entries.associateWith { st ->
            (stageTotals[st.ordinal] / 1_000_000.0) / steps.coerceAtLeast(1)
        }
        val res = ProfileResult(
            sceneId = entry.id,
            steps = steps,
            aliveCount = aliveCount,
            movedCount = movedCount,
            movedByOwner = movedByOwner,
            meanMs = meanMs,
            p50Ms = p50Ms,
            p95Ms = p95Ms,
            p99Ms = p99Ms,
            maxMs = maxMs,
            sampledHeapPeakBytes = heapSamples.maxOrNull()?.takeIf { it >= 0L },
            stageMeanMs = stageMeanMs,
        )
        if (outDir != null) {
            Files.createDirectories(outDir)
            val rows = buildString {
                appendLine("step,advanceWithCollectorNs,sampledUsedHeapBytes")
                for (s in stepNanos.indices) appendLine("$s,${stepNanos[s]},${heapSamples[s].takeIf { it >= 0L } ?: ""}")
            }
            Files.writeString(outDir.resolve("${entry.id}-steps.csv"), rows, StandardCharsets.UTF_8)
            Files.writeString(outDir.resolve("${entry.id}-headless.txt"), res.formatReport(), StandardCharsets.UTF_8)
        }
        return res
    }

    @Test
    fun benchAAndBenchBHeadlessSmokeAndOptionalProfileRunCleanly() {
        val steps = (System.getProperty("eng.p026.headless.steps") ?: System.getenv("ENG_P026_HEADLESS_STEPS"))
            ?.toIntOrNull()?.coerceAtLeast(30) ?: 120
        val outDir = (System.getProperty("eng.p026.headless.out") ?: System.getenv("ENG_P026_HEADLESS_OUT"))
            ?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }

        val benchA = checkNotNull(ScenarioCatalog.byId(MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A))
        val benchB = checkNotNull(ScenarioCatalog.byId(MassNavBeachLandingBenchmark.SCENE_ID_BENCH_B))

        val resA = runHeadlessProfile(benchA, steps, outDir)
        assertEquals(500, resA.aliveCount, "Bench-A must keep all 500 units alive")
        assertTrue(resA.movedCount >= 200, "Bench-A cohort must make real progress (moved=${resA.movedCount}/500)")

        val resB = runHeadlessProfile(benchB, steps, outDir)
        assertEquals(500, resB.aliveCount, "Bench-B allied crossing must keep all 500 units alive")
        val movedP1 = resB.movedByOwner["p1"] ?: 0
        val movedP2 = resB.movedByOwner["p2"] ?: 0
        assertTrue(
            movedP1 >= 40 && movedP2 >= 40,
            "Bench-B both shores must advance simultaneously (p1=$movedP1/250, p2=$movedP2/250, total=${resB.movedCount}/500)",
        )
    }
}
