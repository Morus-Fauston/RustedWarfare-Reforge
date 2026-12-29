package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.Position
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FlowCorridorTimingTest {
    @Test
    fun largeCorridorWavefront() {
        val side = 350
        val terrain = PlanningTerrain(side, side, 20, 20, BooleanArray(side * side) {
            val x = it % side
            val y = it / side
            x in 40..41 && y !in 40..43 && y !in 80..83 && y < 140 || x in 170..190 && y in 170..190
        })
        val samples = LongArray(10)
        var expanded = 0
        for (i in samples.indices) {
            val adapter = ChunkedFlowFieldAdapter()
            val field = adapter.ensureFieldForGroup("p1", MovementType.LAND, 6.0, 6.0, terrain, Position(6210.0, 2810.0), 0L)
            val start = System.nanoTime()
            val work = adapter.expandLiveWavefront(field, side * side * 2)
            samples[i] = System.nanoTime() - start
            if (i == 0) expanded = work
            assertEquals(expanded, work)
            assertTrue(field.completed && work > 110_000 && field.cost[40 * side + 15] < ChunkedFlowFieldAdapter.INF_COST_F)
        }
        println("corridor expansions=$expanded ns=${samples.toList()} median=${samples.takeLast(5).sorted()[2]}")
    }
}
