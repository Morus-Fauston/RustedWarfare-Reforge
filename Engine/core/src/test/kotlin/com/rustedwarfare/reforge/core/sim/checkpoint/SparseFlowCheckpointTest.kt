package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.primitives.*
import java.io.*
import kotlin.test.*

class SparseFlowCheckpointTest {
    @Test
    fun blockedSeaKeepsUnreachablePagesAbsentAcrossLoad() {
        for (side in listOf(1024, 2048)) {
            // Reach the opposite shore through a 64-cell strip, with no route to the remote sea.
            val terrain = PlanningTerrain(side, side, 20, 20, BooleanArray(side * side) {
                val row = it / side
                row == 64 || row == 65
            })
            val adapter = ChunkedFlowFieldAdapter()
            val field = adapter.ensureFieldForGroup("one", MovementType.LAND, 6.0, 6.0, terrain, Position(210.0, 310.0), 0)
            assertEquals(1, field.cost.count)
            adapter.expandLiveWavefront(field, side * 100)
            assertTrue(field.completed)
            assertTrue(field.cost[side * 55 - 1] < ChunkedFlowFieldAdapter.INF_COST_F)
            val grid = field.cost
            val expected = side / 32 * 2
            assertEquals(expected, grid.count)
            assertTrue(grid.pages.drop(expected).all { it == null })
            assertTrue(field.shadowCost.isEmpty())
            val raw = ByteArrayOutputStream()
            CheckpointWriter(DataOutputStream(raw)).flowGrid(grid)
            val pool = FlowPagePool()
            val stream = DataInputStream(raw.toByteArray().inputStream())
            val copy = CheckpointReader(stream).flowGrid(side, side, pool)
            assertEquals(-1, stream.read())
            assertEquals(expected.toLong(), pool.created)
            for (i in grid.pages.indices) {
                val original = grid.pages[i]
                val loaded = copy.pages[i]
                assertEquals(original == null, loaded == null)
                if (original == null) continue
                assertContentEquals(original.cost, loaded!!.cost)
                assertContentEquals(original.packedDir, loaded.packedDir)
            }
            val active = grid.count * (8192 + 128) + 2 * grid.pages.size * (8 + 4)
            val flatBytes = side * side * 14
            // Even an old save with no vector corrections needed four bytes per cell.
            val flatSave = side * side * 4 + 4
            println("side=$side active=$active flat=$flatBytes save=${raw.size()} oldMinimum=$flatSave pages=$expected")
            assertTrue(active <= 5_000_000 && active * 10 <= flatBytes && raw.size() * 10 <= flatSave)
            adapter.startShadowMonotonicRebuild(field, 0f, false)
            adapter.expandShadowWavefront(field, side * 100)
            assertTrue(field.completed)
            assertEquals(expected, field.cost.count)
            val next = adapter.ensureFieldForGroup("one", MovementType.LAND, 6.0, 6.0, terrain, Position(230.0, 310.0), 1)
            assertTrue(next.hasReusedMask)
            assertTrue(next.cost.pages.drop(expected).all { it == null }, "after re-click: ${next.cost.count} pages")
            raw.reset()
            CheckpointWriter(DataOutputStream(raw)).flowGrid(next.cost, reused = true)
            assertTrue(raw.size() * 10 <= flatSave)
            println("side=$side re-click with mask bytes=${raw.size()} pages=${next.cost.count}")
            adapter.expandLiveWavefront(next, side * 100)
            assertTrue(next.completed && !next.hasReusedMask)
            assertEquals(expected, next.cost.count)
            assertTrue(next.cost.pages.drop(expected).all { it == null })
        }
    }

    @Test
    fun sleepAndDestroyRetireOnlyTheirOwnPages() {
        val base = TestContentFactory.openScenario()
        val scenario = base.copy(
            defaultWorldId = "a",
            subWorlds = listOf("a", "b", "c").map { ScenarioSubWorld(it, base.map) },
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            val slots = checkNotNull(ctx.currentStepState.subWorlds)
            val pool = ctx.currentStepState.flowFields.pagePool
            val terrain = PlanningTerrain(64, 64, 20, 20, BooleanArray(4096))
            val fields = slots.mapValues { (_, slot) ->
                val adapter = slot.state.flowFields
                assertSame(pool, adapter.pagePool)
                adapter.ensureFieldForGroup("p1", MovementType.LAND, 6.0, 6.0, terrain, Position(210.0, 310.0), 0L)
                    .also { adapter.expandLiveWavefront(it, 8192) }
            }
            for ((index, command) in listOf("world sleep b", "world destroy c").withIndex()) {
                val parsed = assertIs<WorldPrimitiveParseResult.Parsed>(WorldPrimitiveParser.parse(command, false))
                assertEquals(SandboxCommandStatus.APPLIED, ctx.worldPrimitives.execute(parsed.command, 0).status)
                val id = command.takeLast(1)
                assertSame(pool, slots.getValue(id).state.flowFields.pagePool)
                assertEquals(0, fields.getValue(id).cost.count)
                assertEquals(4 * (index + 1), pool.size)
                assertEquals(4, fields.getValue("a").cost.count)
            }
        } finally {
            ctx.close()
        }
    }
}
