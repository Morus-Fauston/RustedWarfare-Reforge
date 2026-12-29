package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.*
import kotlin.test.*

class SparseFlowPageTest {
    @Test
    fun anglesAndExactOctants() {
        val q = sqrt(0.5).toFloat()
        val exact = listOf(0f to 0f, 1f to 0f, q to q, 0f to 1f, -q to q,
            -1f to 0f, -q to -q, 0f to -1f, q to -q)
        for ((i, pair) in exact.withIndex()) {
            val (x, y) = pair
            val code = FlowDirCodec.encode(x, y)
            assertEquals(i.toShort(), code)
            assertEquals(x, FlowDirCodec.x(code))
            assertEquals(y, FlowDirCodec.y(code))
        }
        var worst = 0.0
        for (i in 0 until 360_000) {
            val a = Math.toRadians(i / 1000.0)
            val code = FlowDirCodec.encode(cos(a).toFloat(), sin(a).toFloat())
            val x = FlowDirCodec.x(code).toDouble()
            val y = FlowDirCodec.y(code).toDouble()
            assertTrue(abs(hypot(x, y) - 1.0) < 1e-7)
            worst = max(worst, Math.toDegrees(abs(asin(x * sin(a) - y * cos(a)))))
            assertTrue(x * cos(a) + y * sin(a) > 0.0)
        }
        println("worst angular error = $worst degrees")
        assertTrue(worst <= 0.006)
    }

    @Test
    fun sparseDefaultsBoundedReuseAndIsolation() {
        val pool = FlowPagePool()
        val grid = FlowPages(2048, 2048, pool)
        assertEquals(ChunkedFlowFieldAdapter.INF_COST_F, grid[4194303])
        assertEquals(0, grid.packed(4194303).toInt())
        assertEquals(0, grid.penalty[4194303].toInt())
        assertFalse(grid.reused[4194303])
        assertEquals(0, grid.count)
        for (i in 0..600) grid[(i / 64 * 2048 + i % 64) * 32] = i.toFloat()
        assertEquals(601, grid.count)
        grid.penalty[3] = 31
        grid.reused[63] = true
        grid.reused[64] = true
        grid.putPacked(1024, 7)
        val copy = grid.duplicate(pool)
        grid.release()
        assertEquals(512, pool.size)
        assertEquals(31, copy.penalty[3].toInt())
        assertTrue(copy.reused[63] && copy.reused[64])
        assertEquals(7, copy.packed(1024).toInt())
        copy.release()
        val created = pool.created
        grid[17] = 5f
        assertEquals(0, grid.penalty[3].toInt())
        assertFalse(grid.reused[63])
        assertEquals(ChunkedFlowFieldAdapter.INF_COST_F, grid[0])
        assertEquals(created, pool.created)
    }

    @Test
    fun committedAndRolledBackShadowSwapsShareOnlyIdlePages() {
        val w = 350
        val terrain = PlanningTerrain(w, w, 20, 20, BooleanArray(w * w))
        val adapter = ChunkedFlowFieldAdapter()
        val pool = adapter.pagePool
        val field = adapter.ensureFieldForGroup("p1", MovementType.LAND,
            6.0, 6.0, terrain, Position(210.0, 310.0), 0L)
        adapter.expandLiveWavefront(field, w * w * 2)
        assertEquals(121, field.cost.count)
        field.congestionPenalty[200] = 13
        field.addActiveCongestionCell(200)
        field.anyCongestionActive = true
        repeat(3) { round ->
            val before = pool.created
            adapter.startShadowMonotonicRebuild(field, 0f, false)
            adapter.expandShadowWavefront(field, 512)
            val snap = field.copyForRollback(FlowPagePool())
            val undo = PathSearchRollback()
            val candidate = adapter.fork(undo)
            assertSame(pool, candidate.pagePool)
            candidate.expandFieldWithRollback(field, w * w * 2)
            assertTrue(field.completed && field.shadowCost.isEmpty())
            assertEquals(13, field.congestionPenalty[200].toInt())
            undo.restore()
            assertTrue(field.shadowActive)
            assertEquals(snap.shadowCost.count, field.shadowCost.count)
            for (i in field.shadowCost.pages.indices) {
                val page = snap.shadowCost.pages[i] ?: continue
                val restored = field.shadowCost.pages[i]!!
                assertContentEquals(page.cost, restored.cost)
                assertContentEquals(page.packedDir, restored.packedDir)
            }
            val commit = PathSearchRollback()
            adapter.fork(commit).expandFieldWithRollback(field, w * w * 2)
            commit.commit()
            assertTrue(field.completed && !field.shadowActive)
            if (round > 0) assertEquals(before, pool.created)
        }
        val fork = adapter.fork()
        assertNotSame(pool, fork.pagePool)
        assertNotSame(field.cost.pages[0], fork.fields.getValue(field.key).cost.pages[0])
        val transaction = PathSearchRollback()
        val next = adapter.resetForWorld(transaction)
        assertSame(pool, next.pagePool)
        transaction.restore()
        assertEquals(1, adapter.activeFieldCount())
        repeat(5) { i ->
            val other = adapter.ensureFieldForGroup("p$i-extra", field.key.movementType, 6.0, 6.0, terrain,
                field.goalWorld, 0L)
            adapter.expandLiveWavefront(other, w * w * 2)
        }
        assertTrue(adapter.fields.values.sumOf { it.cost.count } > 512)
        adapter.resetForWorld(null)
        assertEquals(512, pool.size)
        assertEquals(0, adapter.activeFieldCount())
        assertTrue(field.cost.pages.all { it == null })
    }

    @Test
    fun samePageAndGeneralStencilsAgreeAcrossPageSeamsAndObstacleHalos() {
        val w = 129
        val h = 93
        val terrain = PlanningTerrain(w, h, 20, 20, BooleanArray(w * h) { i ->
            i % w in 31..32 && i / w !in 46..48 || i % w == 75 && i / w > 20
        })
        val fast = ChunkedFlowFieldAdapter()
        val field = fast.ensureFieldForGroup("p1", MovementType.LAND, 6.0, 6.0, terrain, Position(210.0, 310.0), 0L)
        val reference = fast.fork().also { it.flowCostModulator = FlowCostModulator.NONE }
        val other = reference.fields.getValue(field.key)
        fun checkPages(a: FlowPages, b: FlowPages) {
            assertEquals(a.count, b.count)
            for (i in a.pages.indices) {
                val page = a.pages[i] ?: continue
                val expected = assertNotNull(b.pages[i])
                assertContentEquals(expected.cost, page.cost)
                assertContentEquals(expected.packedDir, page.packedDir)
            }
        }
        for (shadow in listOf(false, true)) {
            if (shadow) {
                fast.startShadowMonotonicRebuild(field, 290f, false)
                reference.startShadowMonotonicRebuild(other, 290f, false)
            }
            var step = 0
            while (!field.completed) {
                val tx = PathSearchRollback()
                val actual = fast.fork(tx).expandFieldWithRollback(field, 733)
                val wanted = if (shadow) reference.expandShadowWavefront(other, 733)
                    else reference.expandLiveWavefront(other, 733)
                assertEquals(wanted, actual)
                tx.commit()
                checkPages(field.cost, other.cost)
                checkPages(field.shadowCost, other.shadowCost)
                assertTrue(++step < 50)
            }
            assertTrue(other.completed)
        }
    }

    @Test
    fun restoringCancelledAndBackedUpFieldsPreservesReuseOrder() {
        val terrain = PlanningTerrain(64, 64, 20, 20, BooleanArray(4096))
        val adapter = ChunkedFlowFieldAdapter()
        fun add(owner: String, x: Double, target: ChunkedFlowFieldAdapter = adapter) =
            target.ensureFieldForGroup(owner, MovementType.LAND, 6.0, 6.0, terrain, Position(x, 310.0), 0L)
        val first = add("one", 210.0)
        val middle = add("two", 210.0)
        add("three", 210.0)
        val keys = adapter.fields.keys.toList()
        val live = first.cost.copyOf()
        val tx = PathSearchRollback()
        val candidate = adapter.fork(tx)
        candidate.recordFieldMutation(first.key)
        first.cost[0] = 5f
        add("two", 230.0, candidate)
        assertFalse(candidate.fields.containsKey(middle.key))
        add("one", 230.0, candidate)
        add("one", 210.0, candidate)
        tx.restore()
        assertEquals(keys, adapter.fields.keys.toList())
        assertContentEquals(live, adapter.fields.getValue(first.key).cost)
        assertSame(middle, adapter.fields[middle.key])
    }

    @Test
    fun restoringFullBackupAfterTerrainUndoReunitesShadowPagesAndFrontier() {
        val terrain = PlanningTerrain(64, 64, 20, 20, BooleanArray(4096))
        val adapter = ChunkedFlowFieldAdapter()
        val field = adapter.ensureFieldForGroup("p1", MovementType.LAND, 6.0, 6.0, terrain, Position(210.0, 310.0), 0)
        adapter.expandLiveWavefront(field, 8192)
        adapter.startShadowMonotonicRebuild(field, 0f, false)
        adapter.expandShadowWavefront(field, 512)
        val reference = adapter.fork()
        val original = field.shadowCost
        val tx = PathSearchRollback()
        val candidate = adapter.fork(tx)
        candidate.markChangedTerrainDirtyImpl(field, PlanningTerrain(64, 64, 20, 20, BooleanArray(4096) { it == 15 * 64 + 11 }))
        assertNotSame(original, field.shadowCost)
        candidate.recordFieldMutation(field.key)
        tx.restore()
        val restored = adapter.fields.getValue(field.key)
        assertSame(original, restored.shadowCost)
        val expected = reference.fields.getValue(field.key)
        assertContentEquals(expected.shadowCost, restored.shadowCost)
        assertEquals(reference.expandShadowWavefront(expected, 8192), adapter.expandShadowWavefront(restored, 8192))
        assertTrue(restored.completed)
        assertContentEquals(expected.cost, restored.cost)
        for (i in 0 until 4096) assertEquals(expected.cost.packed(i), restored.cost.packed(i))
    }
}
