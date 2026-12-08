package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Public-track headless large-scale navigation benchmark & profiling harness (`ENG-P026-003` / Spec §3):
 *
 * - Verifies Bench-A (`mass-nav-island-circumnav-500`) and Bench-B (`mass-nav-bidirectional-crossing-500`)
 *   register cleanly in [ScenarioCatalog.massBenchmarkEntries] without altering the 15-scene `dev-ab` list;
 * - Verifies exact 500-unit naval composition (480 circular fast craft + 20 retained capital capsules),
 *   zero spawn rejections, real forward motion, and zero friendly-fire attrition;
 * - Runs a fast smoke (`120` steps) by default in CI; when `-Deng.p026.headless.steps=<N>` and optional
 *   `-Deng.p026.headless.out=<dir>` are supplied, runs full multi-thousand-step profiling and emits
 *   P50/P95/P99 step latency + 7-stage [SimHotspotCollector] breakdown + peak heap telemetry.
 */
class EngP026003MassNavBenchmarkTest {

    private fun coreDefinitions() =
        (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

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
        var peakUsedMb = 0.0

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
                    val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
                    if (usedMb > peakUsedMb) peakUsedMb = usedMb
                }
            }
            finalUnits = ctx.observe().units
        } finally {
            ctx.close()
        }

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
            peakHeapMb = peakUsedMb,
            stageMeanMs = stageMeanMs,
        )
        if (outDir != null) {
            Files.createDirectories(outDir)
            Files.writeString(outDir.resolve("${entry.id}-headless.txt"), res.formatReport(), StandardCharsets.UTF_8)
        }
        return res
    }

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
        val peakHeapMb: Double,
        val stageMeanMs: Map<SimHotspotStage, Double>,
    ) {
        fun formatReport(): String = buildString {
            appendLine("scene=$sceneId steps=$steps alive=$aliveCount/500 moved=$movedCount/500 peakHeapMb=${"%.1f".format(Locale.ROOT, peakHeapMb)}")
            appendLine(
                String.format(
                    Locale.ROOT,
                    "stepMs: mean=%.3f p50=%.3f p95=%.3f p99=%.3f max=%.3f (est1xHeadroom=%.1f%%, estMaxMult=%.2fx)",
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

    @Test
    fun catalogRegistersBenchAAndBenchBWithoutPerturbingDevAbList() {
        val devEntries = ScenarioCatalog.devBenchmarkEntries()
        assertEquals(15, devEntries.size, "dev-ab catalog must remain exactly 15 scenes")
        assertTrue(devEntries.none { it.id == MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A })
        assertTrue(devEntries.none { it.id == MassNavBeachLandingBenchmark.SCENE_ID_BENCH_B })

        val massEntries = ScenarioCatalog.massBenchmarkEntries()
        assertEquals(
            listOf(MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A, MassNavBeachLandingBenchmark.SCENE_ID_BENCH_B),
            massEntries.map { it.id },
        )
        for (e in massEntries) {
            assertNotNull(ScenarioCatalog.byId(e.id), "ScenarioCatalog.byId must resolve ${e.id}")
            assertTrue(e.autoIssueOrdersInLiveSandbox, "${e.id} must auto-drive orders when opened in Test & Sandbox")
        }
    }

    @Test
    fun benchAAndBenchBHeadlessSmokeAndOptionalProfileRunCleanly() {
        val steps = (System.getProperty("eng.p026.headless.steps") ?: System.getenv("ENG_P026_HEADLESS_STEPS"))
            ?.toIntOrNull()?.coerceAtLeast(30) ?: 120
        val outDir = (System.getProperty("eng.p026.headless.out") ?: System.getenv("ENG_P026_HEADLESS_OUT"))
            ?.takeIf { it.isNotBlank() }?.let(Path::of)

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

    @Test
    fun autoReissueHandlesSandboxBuildingsAndCachesMirrorMap() {
        // Blocking-1 regression: cached mirrorMap returns identical instance without per-step rebuild
        val m1 = MassNavBeachLandingBenchmark.mirrorMap()
        val m2 = MassNavBeachLandingBenchmark.mirrorMap()
        assertTrue(m1 === m2, "mirrorMap() must return cached singleton instance")

        // Blocking-2 regression: adding immobile player buildings on the island must not crash auto-reissue at lap/round boundaries
        val defs = coreDefinitions()
        val factoryDef = assertNotNull(defs["landFactory"], "Missing landFactory definition in built-in core pack")

        val baseA = MassNavBeachLandingBenchmark.buildBenchAScenario(defs)
        val islandSpot = Position(66.0 * MassNavBeachLandingBenchmark.TILE_SIZE, 75.0 * MassNavBeachLandingBenchmark.TILE_SIZE)
        val baseACombat = checkNotNull(baseA.combatContract)
        val scenarioA = baseA.copy(
            units = baseA.units + UnitSpawn(
                unitId = "sandbox-bld-p1",
                ownerPlayerId = "p1",
                typeId = "landFactory",
                position = islandSpot,
                heading = 0.0,
            ),
            combatContract = baseACombat.copy(
                unitObjectIds = baseACombat.unitObjectIds + ("sandbox-bld-p1" to baseACombat.nextObjectId),
                nextObjectId = baseACombat.nextObjectId + 10L,
            ),
        )
        val initA = SimulationContext.initialize(scenarioA)
        assertTrue(initA is InitResult.Accepted, "Bench-A with sandbox building failed to init: $initA")
        val ctxA = initA.context
        MassNavBeachLandingBenchmark.issueBenchAOrders(ctxA)
        MassNavBeachLandingBenchmark.onBenchAStep(ctxA, 1L)
        MassNavBeachLandingBenchmark.onBenchAStep(ctxA, 2400L)
        val bldA = assertNotNull(ctxA.observe().units.firstOrNull { it.unitId == "sandbox-bld-p1" })
        assertTrue(bldA.tasks.isEmpty(), "Sandbox building must not receive fleet move orders in Bench-A")

        val baseB = MassNavBeachLandingBenchmark.buildBenchBScenario(defs)
        val islandSpot2 = Position(66.0 * MassNavBeachLandingBenchmark.TILE_SIZE, 85.0 * MassNavBeachLandingBenchmark.TILE_SIZE)
        val baseBCombat = checkNotNull(baseB.combatContract)
        val scenarioB = baseB.copy(
            units = baseB.units + listOf(
                UnitSpawn(
                    unitId = "sandbox-bld-p1",
                    ownerPlayerId = "p1",
                    typeId = "landFactory",
                    position = islandSpot,
                    heading = 0.0,
                ),
                UnitSpawn(
                    unitId = "sandbox-bld-p2",
                    ownerPlayerId = "p2",
                    typeId = "landFactory",
                    position = islandSpot2,
                    heading = 0.0,
                ),
            ),
            combatContract = baseBCombat.copy(
                unitObjectIds = baseBCombat.unitObjectIds + mapOf(
                    "sandbox-bld-p1" to baseBCombat.nextObjectId,
                    "sandbox-bld-p2" to (baseBCombat.nextObjectId + 1L),
                ),
                nextObjectId = baseBCombat.nextObjectId + 10L,
            ),
        )
        val initB = SimulationContext.initialize(scenarioB)
        assertTrue(initB is InitResult.Accepted, "Bench-B with sandbox buildings failed to init: $initB")
        val ctxB = initB.context
        MassNavBeachLandingBenchmark.issueBenchBOrders(ctxB)
        MassNavBeachLandingBenchmark.onBenchBStep(ctxB, 1L)
        MassNavBeachLandingBenchmark.onBenchBStep(ctxB, MassNavBeachLandingBenchmark.BENCH_B_ROUND_INTERVAL_STEPS)
        val bldB1 = assertNotNull(ctxB.observe().units.firstOrNull { it.unitId == "sandbox-bld-p1" })
        val bldB2 = assertNotNull(ctxB.observe().units.firstOrNull { it.unitId == "sandbox-bld-p2" })
        assertTrue(bldB1.tasks.isEmpty() && bldB2.tasks.isEmpty(), "Sandbox buildings must not receive fleet move orders in Bench-B")
    }
}
