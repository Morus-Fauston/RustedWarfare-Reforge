package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.*
import org.junit.jupiter.api.Tag

/** Standalone disk benchmark. Supply an empty temporary directory, then the number of warm-up simulation steps. */
@Tag("heavy-bench")
object MatchSaveBenchmark {
    private fun battle(): Scenario {
        val base = SkirmishPacingTest.scenario()
        val bases = base.units.filter { it.typeId == "commandCenter" }
        assertEquals(6, bases.size)
        val armies = bases.flatMapIndexed { index, hq ->
            val screen = List(24) { n ->
                UnitSpawn("screen-$index-$n", hq.ownerPlayerId, "heavyTank",
                    Position(hq.position.x + (n % 8 - 4) * 48, hq.position.y - 170 - (n / 8) * 48), 0.0)
            }
            // A scout from the next seat starts in sight of the enemy headquarters.
            screen + UnitSpawn("scout-$index", bases[(index + 1) % bases.size].ownerPlayerId, "c_tank",
                Position(hq.position.x - 110, hq.position.y + 70), 0.0)
        }
        val units = base.units + armies
        return base.copy(
            units = units,
            automaticVision = checkNotNull(base.automaticVision).copy(retention = TerrainRetention.MEMORY),
            combatContract = checkNotNull(base.combatContract).copy(unitObjectIds = units.mapIndexed { i, u ->
                u.unitId to i + 1L
            }.toMap()),
        )
    }

    @JvmStatic fun main(args: Array<String>) {
        val dir = Files.createDirectory(Paths.get(args[0]))
        val count = args[1].toInt().also { require(it >= 2400) }
        val input = battle()
        val sim = TacticalBattle.open(input)
        val saves = MatchSaveRepository(dir)
        val header = SaveSlotHeader("slot-1", SaveMatchMode.SKIRMISH, input.scenarioId, "Frontier", count - 1L,
            count / 60.0, "6P", 1, "benchmark", "c".repeat(64), listOf("base"))
        val rules = SaveRequirements(header.engineVersion, header.contentDigestSha256) { it == input.scenarioId }
        fun load(threads: Int): SimulationContext {
            val result = saves.load(header.slotId, rules) {
                readWorld(input.map, input.unitDefinitions, KinematicsExperimentConfig(avoidanceThreads = threads))
            }
            check(!result.recoveredFromBackup)
            return assertNotNull(result.value, result.status.toString()).context
        }
        val samples = CheckpointContinuityTest()
        val expected = mutableListOf<Map<String, String>>()
        try {
            val bots = input.players.map {
                val ai = BasicSkirmishAiController(BasicAiProfile.HARD)
                sim.registerAiController(sim.world, it.playerId, ai)
                ai
            }
            repeat(count) { sim.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            val state = sim.currentStepState
            val ghosts = state.fogBuildingGhosts.byViewer.values.sumOf { it.orderedStored.size }
            val sectors = bots.map { (it.tacticalModule as AiTacticalSquadCoordinator).sectors.size }
            val live = state.units.values.filter { it.alive }
            println("350x350 seed=90901 HARD step=${sim.stepIndex} units=${live.size} buildings=${live.count { it.definition.building != null }}")
            println("ghosts=$ghosts fields=${state.flowFields.fields.size} sectors=$sectors")
            assertTrue(ghosts > 0 && state.flowFields.fields.isNotEmpty() && sectors.all { it > 0 })
            for (slot in MatchSaveRepository.slots) {
                val info = header.copy(slotId = slot)
                if (slot == "autosave") saves.autosave(info) { writeWorld(sim) }
                else saves.save(info) { writeWorld(sim) }
            }
            val scans = mutableListOf<Long>()
            val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
            println("round,save_ns,load_ns,scan_ns,bytes,save_alloc,load_alloc,scan_alloc")
            for (round in -2..21) {
                val before = bean.currentThreadAllocatedBytes
                val start = System.nanoTime()
                saves.save(header) { writeWorld(sim) }
                val saved = System.nanoTime()
                val savedAlloc = bean.currentThreadAllocatedBytes
                val copy = load(1)
                val loaded = System.nanoTime()
                val loadedAlloc = bean.currentThreadAllocatedBytes
                try {
                    val rows = saves.scan(rules)
                    val end = System.nanoTime()
                    val scanAlloc = bean.currentThreadAllocatedBytes
                    assertEquals(9, rows.count { it.status == SaveCompatibilityStatus.COMPATIBLE })
                    assertEquals(sim.stepIndex, copy.stepIndex)
                    if (round > 0) scans += end - loaded
                    println("$round,${saved-start},${loaded-saved},${end-loaded},${Files.size(dir.resolve("slot-1.sav"))}," +
                        "${savedAlloc-before},${loadedAlloc-savedAlloc},${scanAlloc-loadedAlloc}")
                } finally { copy.close() }
            }
            assertTrue(scans.sorted()[scans.size / 2] < 5_000_000)
            sim.enableStepDiagnostics(sim.world)
            repeat(120) { expected += samples.sample(sim, count.toLong() + it) }
        } finally { sim.close() }
        for (threads in listOf(1, 4, 8)) {
            val copy = load(threads)
            try {
                assertEquals(threads, copy.effectiveAvoidanceThreads)
                copy.enableStepDiagnostics(copy.world)
                expected.forEachIndexed { i, row ->
                    val tick = count.toLong() + i
                    assertEquals(row, samples.sample(copy, tick), "threads=$threads tick=$tick")
                }
                println("threads=$threads matched=${expected.size} from=$count domains=${expected.first().keys}")
            } finally { copy.close() }
        }
    }
}
