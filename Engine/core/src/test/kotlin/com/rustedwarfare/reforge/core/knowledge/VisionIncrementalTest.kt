package com.rustedwarfare.reforge.core.knowledge

import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.*

class VisionIncrementalTest {
    @Test fun narrowFootprintsOnWideMapsAndWideFootprintsKeepExactCoordinates() {
        val geometry = VisionGeometry("world", 1024, 64, 1, 1)
        val narrow = assertNotNull(QuantizedVisionSource.fromCoordinates("p", 755.5, 20.5, 12, geometry))
        val wide = assertNotNull(QuantizedVisionSource.fromCoordinates("p", 755.5, 20.5, 200, geometry))
        assertEquals(QuantizedVisionSource.packSpan(743, 767), narrow.packedRowSpans[12])
        assertEquals(QuantizedVisionSource.packSpan(555, 955), wide.packedRowSpans[20])
        val counter = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        check(counter.isThreadAllocatedMemoryEnabled)
        fun probe(): Int {
            var value = 0
            repeat(512) { value += QuantizedVisionSource.fromCoordinates("p", 755.5, 20.5, 12, geometry).hashCode() }
            return value
        }
        repeat(8) { probe() }
        val before = counter.currentThreadAllocatedBytes
        val value = probe()
        val bytes = counter.currentThreadAllocatedBytes - before
        assertEquals(narrow.hashCode() * 512, value)
        assertTrue(bytes < 512 * 160L, "narrow footprint allocated $bytes bytes")
    }

    @Test fun tiledCountsAndNarrowScanlinesPreserveRowMajorAndWideSnapshots() {
        for (width in listOf(1, 7, 8, 9, 33, 255, 256, 257, 1000)) {
            val size = width * 19
            var coverage = VisionCoverage.empty(size, width)
            val before = coverage
            for (count in listOf(1, 3, 15, 16, 255, 256, 0)) {
                val prior = coverage
                val next = prior.edit { e ->
                    for (i in 0 until size step 3) e.add(i, count - prior[i])
                }
                coverage = next.coverage
                val ids = (0 until size step 3).toList().toIntArray()
                assertContentEquals(if (count == 0) intArrayOf() else ids, coverage.collectPositiveIndices())
                assertContentEquals(if (count == 1 || count == 0) ids else intArrayOf(), next.visibilityChanges)
                for (i in 0 until size) assertEquals(if (i % 3 == 0) count else 0, coverage[i])
                assertTrue(before.isEmpty())
            }
            val geo = VisionGeometry("world", width, 19, 1, 1)
            val src = assertNotNull(QuantizedVisionSource.fromCoordinates("p", width - 0.5, 10.0, 6, geo))
            val restored = QuantizedVisionSource("p", src.topRow, src.packedRowSpans)
            assertEquals(restored, src)
            assertEquals(restored.hashCode(), src.hashCode())
            val expected = mutableListOf<Int>()
            for (row in 0..18) for (col in 0 until width) {
                val x = col + 1.0 - width
                val y = row - 9.5
                if (x * x + y * y <= 36.0) expected.add(row * width + col)
            }
            val actual = mutableListOf<Int>()
            src.forEachCell(width) { actual.add(it) }
            assertEquals(expected, actual)
        }
    }

    @Test fun repeatedCoverageAndKnowledgePagesStayImmutableAcrossEviction() {
        val size = 64 * 32
        val coverage = VisionCoverage.empty(size)
        val base = KnowledgeCells.unknown(size)
        val edits = List(32) { i ->
            KnowledgeCellChange(i * 64, KnowledgeCells.UNKNOWN, CellKnowledge(true, false, i), 0, 1)
        }
        fun reveal(n: Int) = coverage.edit { editor -> repeat(32) { editor.add(it * 64, n) } }.coverage
        val saved = reveal(77)
        val next = base.replacing(edits)
        val counter = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        check(counter.isThreadAllocatedMemoryEnabled)
        repeat(300) { reveal(77); base.replacing(edits) }
        val before = counter.currentThreadAllocatedBytes
        repeat(128) { reveal(77); base.replacing(edits) }
        val bytes = counter.currentThreadAllocatedBytes - before
        assertTrue(bytes < 128 * 4096L, "repeated page publication allocated $bytes bytes")
        repeat(4096) { reveal(1 + it % 255) }
        for (i in 0..31) {
            assertEquals(77, saved[i * 64])
            assertEquals(0, coverage[i * 64])
            assertEquals(i, next[i * 64].lastKnownGroundGid)
            assertEquals(1.toByte(), next.layerBlockMaskAt(i * 64))
            assertEquals(KnowledgeCells.UNKNOWN, base[i * 64])
        }
        val delta = KnowledgeCellChange(0, next[0], CellKnowledge(true, true, 7), 1, 3)
        val reverse = KnowledgeCellChange(0, delta.after, delta.before, 3, 1)
        val changed = next.replacing(listOf(delta, edits.last(), reverse))
        assertEquals(next.view, changed.view)
        assertEquals(1.toByte(), changed.layerBlockMaskAt(0))
    }

    @Test fun cancellingEditsReuseScratchWithoutPublishingIt() {
        val base = VisionCoverage.empty(4096).edit { it.add(0, 300) }.coverage
        fun cancel(): VisionCoverage = base.edit { editor ->
            for (i in 0 until 64) {
                editor.add(i * 64, 1)
                editor.add(i * 64, -1)
            }
        }.coverage
        repeat(100) { assertSame(base, cancel()) }
        val counter = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        check(counter.isThreadAllocatedMemoryEnabled)
        val start = counter.currentThreadAllocatedBytes
        repeat(200) { assertSame(base, cancel()) }
        val bytes = counter.currentThreadAllocatedBytes - start
        assertTrue(bytes < 200 * 512, "cancelled edits allocated $bytes bytes")
        assertFails { base.edit { it.add(0, -301) } }
        val next = base.edit { outer ->
            outer.add(0, -299)
            assertSame(base, cancel())
            outer.add(4095, 1)
        }
        assertEquals(300, base[0])
        assertEquals(0, base[4095])
        assertEquals(1, next.coverage[0])
        assertContentEquals(intArrayOf(4095), next.visibilityChanges)
    }

    private val players = listOf(Player("p1", PlayerControl.LOCAL, "t"), Player("p2", PlayerControl.LOCAL, "t"),
        Player("p3", PlayerControl.LOCAL))
    private val source = VisionSource("p1", Position(30.0, 30.0), 1)
    private fun project(previous: AutomaticVisionState?, epoch: Long, sources: List<VisionSource>,
        sharing: Boolean = true, ps: List<Player> = players, width: Int = 5, height: Int = 5,
        tileWidth: Int = 20, tileHeight: Int = 20, world: String = "w") =
        AutomaticVision.project(previous, world, epoch, width, height, tileWidth, tileHeight, ps, sources, sharing)

    @Test fun unchanged_sources_reuse_cells_but_advance_the_supplied_epoch() {
        val first = project(null, 0, listOf(source))
        val next = project(first.state, 1, listOf(source))
        for (player in players) {
            val before = first.views.getValue(player.playerId); val after = next.views.getValue(player.playerId)
            assertSame(before.basicCells, after.basicCells)
            assertSame(before.effectiveCells, after.effectiveCells)
            assertEquals(0L, before.epoch); assertEquals(1L, after.epoch)
            assertNotSame(before, after)
        }
    }

    @Test fun movement_radius_owner_and_last_overlapping_source_removal_refresh_visibility() {
        val first = project(null, 0, listOf(source, source))
        val one = project(first.state, 1, listOf(source))
        assertEquals(first.views.getValue("p1").basicCells, one.views.getValue("p1").basicCells)
        val movedSource = source.copy(position = Position(50.0, 30.0))
        val moved = project(one.state, 2, listOf(movedSource))
        assertEquals(listOf(VisionCell(2, 0), VisionCell(1, 1), VisionCell(2, 1), VisionCell(3, 1), VisionCell(2, 2)),
            moved.views.getValue("p1").basicCells)
        val transferred = project(moved.state, 3, listOf(movedSource.copy(owner = "p2")), false)
        assertTrue(transferred.views.getValue("p1").basicCells.isEmpty())
        assertEquals(moved.views.getValue("p1").basicCells, transferred.views.getValue("p2").basicCells)
        val blind = project(transferred.state, 4, listOf(movedSource.copy(owner = "p2", radius = 0)))
        assertTrue(blind.views.values.all { it.basicCells.isEmpty() })
        val gone = project(blind.state, 5, emptyList())
        assertTrue(gone.views.values.all { it.effectiveCells.isEmpty() })
        assertEquals(5, first.views.getValue("p1").basicCells.size)
        assertTrue(first.views.getValue("p1").contains(0, 1))
    }

    @Test fun sharing_and_team_changes_refresh_even_when_sources_are_stationary() {
        val first = project(null, 0, listOf(source))
        val disabled = project(first.state, 1, listOf(source), false)
        assertTrue(disabled.views.getValue("p2").effectiveCells.isEmpty())
        val changedPlayers = players.map { if (it.playerId == "p2") it.copy(teamId = "other") else it }
        val changed = project(disabled.state, 2, listOf(source), ps = changedPlayers)
        assertTrue(changed.views.getValue("p2").effectiveCells.isEmpty())
        val restored = project(changed.state, 3, listOf(source))
        assertEquals(first.views.getValue("p2").effectiveCells, restored.views.getValue("p2").effectiveCells)
        assertTrue(restored.views.getValue("p2").basicCells.isEmpty())
    }

    @Test fun map_geometry_and_world_changes_invalidate_source_coverage() {
        val rectangular = source.copy(position = Position(30.0, 15.0))
        val first = project(null, 0, listOf(rectangular), tileHeight = 10)
        val changed = project(first.state, 1, listOf(rectangular), tileWidth = 10)
        assertEquals(listOf(VisionCell(2, 0), VisionCell(3, 0), VisionCell(2, 1), VisionCell(3, 1)),
            changed.views.getValue("p1").basicCells)
        val cropped = project(changed.state, 2, listOf(rectangular), width = 3, height = 2, tileHeight = 10, world = "new")
        assertEquals(listOf(VisionCell(1, 0), VisionCell(0, 1), VisionCell(1, 1), VisionCell(2, 1)),
            cropped.views.getValue("p1").basicCells)
        assertEquals("new", cropped.views.getValue("p1").worldId)
        assertEquals(5, first.views.getValue("p1").basicCells.size)
    }

    @Test fun deterministic_source_histories_match_an_independent_all_cell_oracle() {
        var prior: AutomaticVisionState? = null
        val retained = mutableListOf<Pair<VisionSnapshot, List<VisionCell>>>()
        for (step in 0..199) {
            val ps = players.map { if (it.playerId == "p2" && step % 5 == 0) it.copy(teamId = null) else it }
            val sharing = step % 3 != 0
            val sources = (0 until (step % 6)).map { index -> VisionSource(ps[index % 3].playerId,
                Position(10.0 + ((step + index * 3) % 6) * 20, 5.0 + ((step * 2 + index) % 7) * 10), (step + index) % 4 - 1) }
            val input = if (step % 4 == 0) sources + sources else sources
            val next = project(prior, step.toLong(), input, sharing, ps, 6, 7, 20, 10)
            for (player in ps) {
                fun expected(effective: Boolean) = (0 until 7).flatMap { row -> (0 until 6).mapNotNull { column ->
                    val visible = input.any { s ->
                        val owner = ps.single { it.playerId == s.owner }
                        val allowed = owner.playerId == player.playerId || (effective && sharing &&
                            player.teamId != null && owner.teamId == player.teamId)
                        val dx = column + .5 - s.position.x / 20
                        val dy = row + .5 - s.position.y / 10
                        allowed && s.radius > 0 && dx * dx + dy * dy <= s.radius.toDouble() * s.radius
                    }
                    if (visible) VisionCell(column, row) else null
                } }
                val view = next.views.getValue(player.playerId)
                assertEquals(expected(false), view.basicCells, "basic $step/${player.playerId}")
                assertEquals(expected(true), view.effectiveCells, "effective $step/${player.playerId}")
                for (row in 0 until 7) for (column in 0 until 6)
                    assertEquals(VisionCell(column, row) in view.effectiveCells, view.contains(column, row))
                retained.add(view to view.effectiveCells.toList())
            }
            prior = next.state
        }
        for ((view, expected) in retained) assertEquals(expected, view.effectiveCells)
    }

    @Test fun formal_context_keeps_versions_and_reuses_stationary_cells() {
        val scene = TestContentFactory.openScenario().copy(automaticVision =
            KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, true))
        val context = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val before = context.observePlayer(context.world, "p1")
            context.advance(Step(0, 1.0, "sim-tick"))
            val after = context.observePlayer(context.world, "p1")
            assertEquals(checkNotNull(before.vision).epoch, checkNotNull(after.vision).epoch)
            assertSame(before.vision, after.vision)
            assertEquals(checkNotNull(before.knowledge).revision, checkNotNull(after.knowledge).revision)
            assertSame(before.vision.basicCells, after.vision.basicCells)
            assertSame(before.vision.effectiveCells, after.vision.effectiveCells)
            assertSame(before.knowledge.cells, after.knowledge.cells)
            val oldWorld = context.world
            context.close()
            assertIs<InitResult.Accepted>(context.reopen(scene))
            assertEquals(0L, context.visionSnapshot(context.world, "p1").epoch)
            assertEquals("stale-world", assertFailsWith<KnowledgeException> { context.visionSnapshot(oldWorld, "p1") }.code)
            assertEquals(before.vision.basicCells, after.vision.basicCells)
        } finally { context.close() }
    }
}
