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
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import com.rustedwarfare.reforge.core.sim.benchmarks.*

@Tag("heavy-bench")
class ExhibitionAndBayHeavyStressTest {
    private fun loadPhaseSevenPack(): Map<String, UnitDefinition> {
        val candidates = listOf(
            Paths.get("..", "..", "SimulationTest", "public", "inputs", "phase-seven-sandbox", "json", "package"),
            Paths.get("SimulationTest", "public", "inputs", "phase-seven-sandbox", "json", "package"),
        )
        val packDir = candidates.map { it.toAbsolutePath().normalize() }.first { Files.isRegularFile(it.resolve("pack.json")) }
        val loaded = ContentLoader.loadContentPack(packDir)
        check(loaded is ContentResult.Success) { "Failed to load phase-seven-sandbox: $loaded" }
        return loaded.value.units
    }

    @Test
    fun unit_exhibition_gallery_full_1200_tick_live_fire_endurance_runs_cleanly() {
        val rawPack = loadPhaseSevenPack()
        val derived = ScenarioCatalog.deriveBenchmarkDefinitions(rawPack)
        val built = UnitExhibitionGallery.build(derived)
        val usedTypes = built.scenario.units.mapTo(linkedSetOf()) { it.typeId }
        val clientFiltered = built.scenario.copy(
            unitDefinitions = built.scenario.unitDefinitions.filterKeys { it in usedTypes },
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
        )
        val initRes = SimulationContext.initialize(clientFiltered)
        assertTrue(initRes is InitResult.Accepted, "Gallery failed client-equivalent initialization: $initRes")
        val ctx = initRes.context
        try {
            val initialObs = ctx.observe()
            val initialPosByColB = initialObs.units
                .filter { it.unitId in built.columnBUnitIds }
                .associate { it.unitId to it.position }
            val maxPatrolDispById = built.columnBUnitIds.associateWith { 0.0 }.toMutableMap()
            var totalFiredEvents = 0
            var totalDamagedTargetEvents = 0
            val targetIdSet = built.columnCTargetIds.toHashSet()

            for (step in 0L until 1200L) {
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                for (ev in obs.events) {
                    if (ev.kind == "projectile-fired") totalFiredEvents += 1
                    if (ev.kind == "unit-damaged" && ev.unitId in targetIdSet) totalDamagedTargetEvents += 1
                }
                if (step % 30L == 0L || step == 1199L) {
                    for (u in obs.units) {
                        val p0 = initialPosByColB[u.unitId] ?: continue
                        val d = hypot(u.position.x - p0.x, u.position.y - p0.y)
                        if (d > (maxPatrolDispById[u.unitId] ?: 0.0)) {
                            maxPatrolDispById[u.unitId] = d
                        }
                    }
                }
            }
            val finalObs = ctx.observe()
            val finalById = finalObs.units.associateBy { it.unitId }
            assertTrue(built.columnCTargetIds.none { finalById[it]?.alive != true })
            assertTrue(built.columnAUnitIds.none { finalById[it]?.alive != true })
            assertTrue(maxPatrolDispById.filterValues { it < 40.0 }.isEmpty())
            assertTrue(totalFiredEvents >= 80 && totalDamagedTargetEvents >= 40)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun slender_bay_canyon_stress_passes_all_6_stations_with_zero_stalls_and_zero_hard_penetration() {
        val rawPack = loadPhaseSevenPack()
        val derived = ScenarioCatalog.deriveBenchmarkDefinitions(rawPack)
        val entry = checkNotNull(ScenarioCatalog.byId(SlenderBayCanyonStress.SCENE_ID))
        val scenario = entry.buildScenario(derived)
        val usedTypes = scenario.units.mapTo(linkedSetOf()) { it.typeId }
        val clientFiltered = scenario.copy(
            unitDefinitions = scenario.unitDefinitions.filterKeys { it in usedTypes },
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
        )
        val initRes = SimulationContext.initialize(clientFiltered)
        assertTrue(initRes is InitResult.Accepted, "SlenderBayCanyonStress failed client-equivalent init: $initRes")
        val ctx = initRes.context
        try {
            val frames = ArrayList<Observation>(entry.defaultSteps + 1)
            entry.issueOrders(ctx)
            frames += ctx.observe()
            var kTurnReversedTicks = 0
            for (step in 0L until entry.defaultSteps.toLong()) {
                entry.onStep(ctx, step)
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                frames += obs
                val kRig = obs.units.firstOrNull { it.unitId == "s6-rig-kturn" }
                if (kRig != null && kRig.speed < -0.05) kTurnReversedTicks += 1
            }
            val seq = DiagnosticSceneProjector.projectSequence(frames, clientFiltered.unitDefinitions, gates = entry.gates)
            val errors = entry.assertOutcome(seq)
            assertTrue(errors.isEmpty(), "SlenderBayCanyonStress contract failed:\n${errors.joinToString("\n")}")
            assertTrue(kTurnReversedTicks > 0, "Expected dead-end pocket rig s6-rig-kturn to execute bounded reverse K-Turn")
        } finally {
            ctx.close()
        }
    }
}
