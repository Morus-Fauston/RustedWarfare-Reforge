package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PathfindingCorridorContractTest {
    private fun loadPack(packName: String): Map<String, UnitDefinition> {
        val candidates = listOf(
            Path.of("..", "..", "SimulationTest", "public", "inputs", packName, "json", "package"),
            Path.of("SimulationTest", "public", "inputs", packName, "json", "package"),
        )
        val packDir = candidates.map { it.toAbsolutePath().normalize() }.first { Files.isRegularFile(it.resolve("pack.json")) }
        val loaded = ContentLoader.loadContentPack(packDir)
        check(loaded is ContentResult.Success) { "Failed to load $packName: $loaded" }
        return loaded.value.units
    }

    private fun toClientEquivalentScenario(raw: Scenario): Scenario {
        val usedTypes = raw.units.mapTo(linkedSetOf()) { it.typeId }
        // Mirror SandboxLoader.requestCatalogScenario usedTypes filtering + PLAYER_KNOWLEDGE fog-of-war
        return raw.copy(
            unitDefinitions = raw.unitDefinitions.filterKeys { id ->
                id in usedTypes || raw.units.any { u -> raw.unitDefinitions[u.typeId]?.production?.unitTypeIds?.contains(id) == true }
            },
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
        )
    }

    @Test
    fun interactive_default_mode_keeps_all_7_stations_100_percent_idle_non_firing_and_fully_illuminated() {
        val rawPack = loadPack("phase-seven-sandbox")
        val derived = ScenarioCatalog.deriveBenchmarkDefinitions(rawPack)
        val entry = checkNotNull(ScenarioCatalog.byId(PathfindingCorridor.SCENE_ID))
        val built = entry.buildScenario(derived)

        // Exact SandboxLoader usedTypes check (strictly units present on map at tick 0!)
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
    fun automated_tour_activates_all_7_stations_and_passes_all_assertions_with_zero_stalls() {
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
                val frames = ArrayList<Observation>(entry.defaultSteps + 1)
                entry.issueOrders(ctx)
                frames += ctx.observe()
                for (step in 0L until entry.defaultSteps.toLong()) {
                    entry.onStep(ctx, step)
                    frames += ctx.advance(Step(step, 1.0, "sim-tick"))
                }
                val seq = DiagnosticSceneProjector.projectSequence(frames, clientScene.unitDefinitions, gates = entry.gates)
                val errors = entry.assertOutcome(seq)
                assertTrue(errors.isEmpty(), "PathfindingCorridor ($packName) failed tour assertions:\n${errors.joinToString("\n")}")
            } finally {
                ctx.close()
            }
        }
    }
}
