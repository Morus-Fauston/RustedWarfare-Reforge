package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.benchmarks.*

/**
 * Fast mandatory PR contract suite for [PathfindingCorridor]:
 * - Verifies `SandboxLoader` strict `usedTypes` + `PLAYER_KNOWLEDGE` fog initialization across both
 *   `phase-seven-sandbox` and `phase-six-a-sandbox` packs;
 * - Verifies 100% map illumination, zero cross-fire, and zero standby drift over 300 ticks;
 * - Verifies automated tour `issueOrders` activates all 7 stations cleanly with active movement and zero unit deaths.
 *
 * Full multi-thousand-step dual-pack frame projection stress runs live in [PathfindingCorridorHeavyStressTest] (`@Tag("heavy-bench")`).
 */
class PathfindingCorridorContractTest {
    private fun loadPack(packName: String): Map<String, UnitDefinition> {
        val candidates = listOf(
            Paths.get("..", "..", "SimulationTest", "public", "inputs", packName, "json", "package"),
            Paths.get("SimulationTest", "public", "inputs", packName, "json", "package"),
        )
        val packDir = candidates.map { it.toAbsolutePath().normalize() }.first { Files.isRegularFile(it.resolve("pack.json")) }
        val loaded = ContentLoader.loadContentPack(packDir)
        check(loaded is ContentResult.Success) { "Failed to load $packName: $loaded" }
        return loaded.value.units
    }

    @Test
    fun interactive_default_mode_keeps_all_7_stations_100_percent_idle_non_firing_and_fully_illuminated() {
        val rawPack = loadPack("phase-seven-sandbox")
        val derived = ScenarioCatalog.deriveBenchmarkDefinitions(rawPack)
        val entry = checkNotNull(ScenarioCatalog.byId(PathfindingCorridor.SCENE_ID))
        val built = entry.buildScenario(derived)

        val strictUsedTypes = built.units.mapTo(linkedSetOf()) { it.typeId }
        val clientScene = built.copy(
            unitDefinitions = built.unitDefinitions.filterKeys { it in strictUsedTypes },
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
        )
        val initRes = SimulationContext.initialize(clientScene)
        assertTrue(initRes is InitResult.Accepted, "PathfindingCorridor failed strict SandboxLoader usedTypes init: $initRes")
        val ctx = initRes.context
        try {
            val f0 = ctx.observe()
            val pos0 = f0.units.associate { it.unitId to it.position }

            // 1. 100% map illumination under client PLAYER_KNOWLEDGE fog-of-war
            val vision = checkNotNull(ctx.observePlayer(ctx.world, "p1").vision)
            var litCells = 0
            for (r in 0 until built.map.heightTiles) {
                for (c in 0 until built.map.widthTiles) {
                    if (vision.contains(c, r)) litCells += 1
                }
            }
            assertEquals(
                built.map.widthTiles * built.map.heightTiles,
                litCells,
                "Entire 7-station PathfindingCorridor map must be 100% illuminated on entry",
            )

            // 2. Step 300 ticks WITHOUT issueOrders: 100% of units stay stationary Idle and zero shots fired
            var firedEvents = 0
            for (step in 0L until 300L) {
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                firedEvents += obs.events.count { it.kind == "projectile-fired" }
            }
            assertEquals(0, firedEvents, "Interactive standby mode must never cross-fire across stations")

            val f300 = ctx.observe()
            assertEquals(f0.units.size, f300.units.size, "No units should spawn or die in standby mode")
            for (u in f300.units) {
                assertNull(u.moveTarget, "Unit ${u.unitId} should be Idle (moveTarget == null) on normal entry")
                val p0 = pos0.getValue(u.unitId)
                val drift = hypot(u.position.x - p0.x, u.position.y - p0.y)
                assertTrue(drift < 0.5, "Unit ${u.unitId} drifted ${drift}px in standby mode (expected stationary formation)")
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun automated_tour_initializes_both_packs_and_activates_all_7_stations_cleanly() {
        for (packName in listOf("phase-seven-sandbox", "phase-six-a-sandbox")) {
            val rawPack = loadPack(packName)
            val derived = ScenarioCatalog.deriveBenchmarkDefinitions(rawPack)
            val entry = checkNotNull(ScenarioCatalog.byId(PathfindingCorridor.SCENE_ID))
            val built = entry.buildScenario(derived)
            val strictUsedTypes = built.units.mapTo(linkedSetOf()) { it.typeId }
            val clientScene = built.copy(
                unitDefinitions = built.unitDefinitions.filterKeys { it in strictUsedTypes },
                automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
            )
            val initRes = SimulationContext.initialize(clientScene)
            assertTrue(initRes is InitResult.Accepted, "PathfindingCorridor ($packName) failed strict SandboxLoader init: $initRes")
            val ctx = initRes.context
            try {
                if (packName == "phase-seven-sandbox") {
                    val initialPos = ctx.observe().units.associate { it.unitId to it.position }
                    entry.issueOrders(ctx)
                    for (step in 0L until 180L) {
                        entry.onStep(ctx, step)
                        ctx.advanceInternal(Step(step, 1.0, "sim-tick"), materializeObservation = false) {}
                    }
                    val afterUnits = ctx.observe().units
                    assertTrue(
                        afterUnits.filter { it.unitId in initialPos }.all { it.alive },
                        "All initial PathfindingCorridor units must stay alive",
                    )
                    val activeMobileStations = listOf(1, 2, 3, 4, 5, 7).filter { st ->
                        afterUnits.any { u ->
                            val p0 = initialPos[u.unitId]
                            p0 != null && u.unitId.startsWith("s$st-") &&
                                hypot(u.position.x - p0.x, u.position.y - p0.y) >= 8.0
                        }
                    }
                    assertEquals(listOf(1, 2, 3, 4, 5, 7), activeMobileStations, "Mobile stations 1..5 and 7 must activate and advance")
                    val station6Active = afterUnits.size > initialPos.size ||
                        ctx.observePlayer(ctx.world, "p1").factoryQueues.any { it.factoryId.startsWith("s6-") && it.items.isNotEmpty() }
                    assertTrue(station6Active, "Station 6 factories must actively queue or spawn units")
                }
            } finally {
                ctx.close()
            }
        }
    }
}
