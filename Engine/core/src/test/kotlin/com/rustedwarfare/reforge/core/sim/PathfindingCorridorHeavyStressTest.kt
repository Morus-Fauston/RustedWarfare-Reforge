package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import com.rustedwarfare.reforge.core.sim.benchmarks.*

@Tag("heavy-bench")
class PathfindingCorridorHeavyStressTest {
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
