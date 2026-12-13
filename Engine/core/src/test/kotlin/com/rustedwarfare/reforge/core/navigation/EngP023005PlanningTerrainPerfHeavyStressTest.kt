package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.PlayerTerrainKnowledge
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.knowledge.VisibleTerrainCell
import com.rustedwarfare.reforge.core.sim.WorldHandle
import com.rustedwarfare.reforge.core.sim.BenchmarkCounter
import com.rustedwarfare.reforge.core.sim.benchmarkDelta
import com.rustedwarfare.reforge.core.sim.checkAllocationRatio
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

@Tag("heavy-bench")
class EngP023005PlanningTerrainPerfHeavyStressTest {

    @Test
    fun `350x350 continuous 100-step fog obstacle reveal cuts elapsed time and heap allocation by at least 80 percent vs full rebuild`() {
        val w = 350
        val h = 350
        val world = WorldHandle("p023-005-bench")
        val rules = KnowledgeRules(
            retention = TerrainRetention.MEMORY,
            shareAlliedVision = false,
            pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
        )

        val initialSeedCells = ArrayList<VisibleTerrainCell>(1024)
        for (r in 20 until 330 step 28) {
            for (c in 20 until 330 step 28) {
                initialSeedCells += VisibleTerrainCell(c, r, blocked = true, groundGid = 0)
            }
        }
        val stepDeltas: List<List<VisibleTerrainCell>> = (0 until 100).map { step ->
            val baseCol = 30 + (step * 2) % 280
            val baseRow = 30 + ((step * 7) % 280)
            (0 until 6).map { k ->
                VisibleTerrainCell(
                    column = (baseCol + k).coerceIn(1, w - 2),
                    row = (baseRow + (k and 1)).coerceIn(1, h - 2),
                    blocked = true,
                    groundGid = 0,
                )
            }
        }

        run {
            val warmStore = PlayerTerrainKnowledge.create(world, "p1", w, h, rules)
            warmStore.accept(world, initialSeedCells)
            var snap = warmStore.snapshot(world)
            var t = PlanningTerrain.fromKnowledge(snap, 20, 20, MovementType.HOVER)
            t.clearanceField(); t.componentId(15, 15, 1); t.componentId(15, 15, 2)
            t.gateThroatBits(); t.wideYieldBits(2, true)
            for (i in 0 until 10) {
                warmStore.accept(world, stepDeltas[i])
                val next = warmStore.snapshot(world)
                t = t.withUpdatedKnowledge(snap, next, MovementType.HOVER, emptyList())
                t.clearanceField(); t.componentId(15, 15, 1); t.componentId(15, 15, 2)
                t.isClosedKnownIslandToFogTarget(15, 15, 340, 340)
                t.gateThroatBits(); t.wideYieldBits(2, true)
                val full = PlanningTerrain.fromKnowledge(next, 20, 20, MovementType.HOVER)
                full.clearanceField(); full.componentId(15, 15, 1); full.componentId(15, 15, 2)
                full.isClosedKnownIslandToFogTarget(15, 15, 340, 340)
                full.gateThroatBits(); full.wideYieldBits(2, true)
                snap = next
            }
        }

        val incStore = PlayerTerrainKnowledge.create(world, "p1", w, h, rules)
        incStore.accept(world, initialSeedCells)
        val snapshots = ArrayList<com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot>(101)
        snapshots += incStore.snapshot(world)
        for (delta in stepDeltas) {
            incStore.accept(world, delta)
            snapshots += incStore.snapshot(world)
        }

        val counter = BenchmarkCounter()
        var bestIncNs = Long.MAX_VALUE
        var bestFullNs = Long.MAX_VALUE
        val invalidRounds = mutableListOf<Int>()
        var incAllocBytes = -1L
        var fullAllocBytes = -1L
        lateinit var finalIncTerrain: PlanningTerrain
        lateinit var finalFullTerrain: PlanningTerrain

        repeat(3) { round ->
            var incTerrain = PlanningTerrain.fromKnowledge(snapshots[0], 20, 20, MovementType.LAND)
            incTerrain.clearanceField()
            incTerrain.componentId(15, 15, 1)
            incTerrain.componentId(15, 15, 2)
            incTerrain.gateThroatBits()
            incTerrain.wideYieldBits(2, true)

            val allocBeforeInc = counter.read()
            val t0Inc = System.nanoTime()
            for (i in 1..100) {
                incTerrain = incTerrain.withUpdatedKnowledge(snapshots[i - 1], snapshots[i], MovementType.LAND, emptyList())
                incTerrain.clearanceField()
                incTerrain.componentId(15, 15, 1)
                incTerrain.componentId(15, 15, 2)
                incTerrain.isClosedKnownIslandToFogTarget(15, 15, 340, 340)
                incTerrain.gateThroatBits()
                incTerrain.wideYieldBits(2, true)
            }
            val elapsedInc = System.nanoTime() - t0Inc
            val allocAfterInc = counter.read()
            val allocInc = benchmarkDelta(allocBeforeInc, allocAfterInc)
            if (elapsedInc < bestIncNs) {
                bestIncNs = elapsedInc
                incAllocBytes = allocInc
            }
            finalIncTerrain = incTerrain

            var fullTerrain = PlanningTerrain.fromKnowledge(snapshots[0], 20, 20, MovementType.LAND)
            val allocBeforeFull = counter.read()
            val t0Full = System.nanoTime()
            for (i in 1..100) {
                fullTerrain = PlanningTerrain.fromKnowledge(snapshots[i], 20, 20, MovementType.LAND)
                fullTerrain.clearanceField()
                fullTerrain.componentId(15, 15, 1)
                fullTerrain.componentId(15, 15, 2)
                fullTerrain.isClosedKnownIslandToFogTarget(15, 15, 340, 340)
                fullTerrain.gateThroatBits()
                fullTerrain.wideYieldBits(2, true)
            }
            val elapsedFull = System.nanoTime() - t0Full
            val allocAfterFull = counter.read()
            val allocFull = benchmarkDelta(allocBeforeFull, allocAfterFull)
            if (elapsedFull < bestFullNs) {
                bestFullNs = elapsedFull
                fullAllocBytes = allocFull
            }
            finalFullTerrain = fullTerrain
            println(
                "terrain round=$round incNs=$elapsedInc fullNs=$elapsedFull " +
                    "inc=[$allocBeforeInc,$allocAfterInc] full=[$allocBeforeFull,$allocAfterFull]",
            )
            if (allocInc < 0 || allocFull <= 0) invalidRounds.add(round)
        }

        assertContentEquals(finalFullTerrain.gateThroatMask(), finalIncTerrain.gateThroatMask())
        assertContentEquals(finalFullTerrain.wideYieldMask(2, true), finalIncTerrain.wideYieldMask(2, true))
        assertEquals(finalFullTerrain.clearanceRings(100, 100), finalIncTerrain.clearanceRings(100, 100))
        assertEquals(finalFullTerrain.componentId(15, 15, 2), finalIncTerrain.componentId(15, 15, 2))

        assertTrue(
            bestIncNs <= bestFullNs * 0.20,
            "Expected 100-step 350x350 incremental update time <= 20% of full rebuild (>= 80% reduction): inc=${bestIncNs / 1_000_000.0}ms vs full=${bestFullNs / 1_000_000.0}ms",
        )
        println(
            "terrain bestIncNs=$bestIncNs bestFullNs=$bestFullNs " +
                "incBytesAtBestTime=$incAllocBytes fullBytesAtBestTime=$fullAllocBytes",
        )
        check(invalidRounds.isEmpty()) { "Allocation unverified in rounds $invalidRounds" }
        checkAllocationRatio(incAllocBytes, fullAllocBytes)
    }
}
