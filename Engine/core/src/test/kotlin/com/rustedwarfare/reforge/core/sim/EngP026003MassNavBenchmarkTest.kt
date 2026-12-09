package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Fast mandatory PR contract suite for `ENG-P026-003` (`Bench-A` & `Bench-B` catalog registration,
 * 500-unit `20 capsule + 480 circle` hard-core composition, `mirrorMap()` singleton caching, and
 * immobile building auto-reissue immunity).
 *
 * Multi-step 7-stage `SimHotspotCollector` latency profiling runs live in
 * [EngP026003MassNavBenchmarkHeavyStressTest] (`@Tag("heavy-bench")`), while 500-ship multi-thread
 * bit-exact trajectory stepping runs in [EngP027006MultiCoreSoaAndConfigTest].
 */
class EngP026003MassNavBenchmarkTest {

    private fun coreDefinitions() =
        (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

    @Test
    fun catalogRegistersBenchAAndBenchBWithExact500ShipCompositionWithoutPerturbingDevAbList() {
        val devEntries = ScenarioCatalog.devBenchmarkEntries()
        assertEquals(15, devEntries.size, "dev-ab catalog must remain exactly 15 scenes")
        assertTrue(devEntries.none { it.id == MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A })
        assertTrue(devEntries.none { it.id == MassNavBeachLandingBenchmark.SCENE_ID_BENCH_B })

        val massEntries = ScenarioCatalog.massBenchmarkEntries()
        assertEquals(
            listOf(MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A, MassNavBeachLandingBenchmark.SCENE_ID_BENCH_B),
            massEntries.map { it.id },
        )
        val defs = coreDefinitions()
        for (e in massEntries) {
            assertNotNull(ScenarioCatalog.byId(e.id), "ScenarioCatalog.byId must resolve ${e.id}")
            assertTrue(e.autoIssueOrdersInLiveSandbox, "${e.id} must auto-drive orders when opened in Test & Sandbox")
            val scenario = e.buildScenario(defs)
            assertEquals(500, scenario.units.size, "${e.id} must spawn exactly 500 units")
            val capsuleHardCoreCount = scenario.units.count {
                scenario.unitDefinitions.getValue(it.typeId).hardCoreCollision is MovementCollisionShape.Capsule
            }
            val circleHardCoreCount = scenario.units.count {
                scenario.unitDefinitions.getValue(it.typeId).hardCoreCollision is MovementCollisionShape.Circle
            }
            assertEquals(20, capsuleHardCoreCount, "${e.id} must mix 20 capital shrunk-capsule-core warships")
            assertEquals(480, circleHardCoreCount, "${e.id} must mix 480 regular inscribed-circle-core craft")
        }
    }

    @Test
    fun autoReissueHandlesSandboxBuildingsAndCachesMirrorMap() {
        val m1 = MassNavBeachLandingBenchmark.mirrorMap()
        val m2 = MassNavBeachLandingBenchmark.mirrorMap()
        assertTrue(m1 === m2, "mirrorMap() must return cached singleton instance")

        val defs = coreDefinitions()
        assertNotNull(defs["landFactory"], "Missing landFactory definition in built-in core pack")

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
        try {
            MassNavBeachLandingBenchmark.issueBenchAOrders(ctxA)
            MassNavBeachLandingBenchmark.onBenchAStep(ctxA, 1L)
            MassNavBeachLandingBenchmark.onBenchAStep(ctxA, 2400L)
            val bldA = assertNotNull(ctxA.observe().units.firstOrNull { it.unitId == "sandbox-bld-p1" })
            assertTrue(bldA.tasks.isEmpty(), "Sandbox building must not receive fleet move orders in Bench-A")
        } finally {
            ctxA.close()
        }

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
        try {
            MassNavBeachLandingBenchmark.issueBenchBOrders(ctxB)
            MassNavBeachLandingBenchmark.onBenchBStep(ctxB, 1L)
            MassNavBeachLandingBenchmark.onBenchBStep(ctxB, MassNavBeachLandingBenchmark.BENCH_B_ROUND_INTERVAL_STEPS)
            val bldB1 = assertNotNull(ctxB.observe().units.firstOrNull { it.unitId == "sandbox-bld-p1" })
            val bldB2 = assertNotNull(ctxB.observe().units.firstOrNull { it.unitId == "sandbox-bld-p2" })
            assertTrue(bldB1.tasks.isEmpty() && bldB2.tasks.isEmpty(), "Sandbox buildings must not receive fleet move orders in Bench-B")
        } finally {
            ctxB.close()
        }
    }
}
