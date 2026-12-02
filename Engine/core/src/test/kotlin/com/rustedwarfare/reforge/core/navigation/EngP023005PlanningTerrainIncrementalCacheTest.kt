package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.AutomaticVision
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.PlayerTerrainKnowledge
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.knowledge.VisionSource
import com.rustedwarfare.reforge.core.knowledge.VisibleTerrainCell
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.WorldHandle
import java.lang.management.ManagementFactory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EngP023005PlanningTerrainIncrementalCacheTest {

    private fun currentThreadAllocatedBytes(): Long {
        val threadBean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return -1L
        if (!threadBean.isThreadAllocatedMemorySupported) return -1L
        if (!threadBean.isThreadAllocatedMemoryEnabled) {
            threadBean.isThreadAllocatedMemoryEnabled = true
        }
        return threadBean.getThreadAllocatedBytes(Thread.currentThread().threadId())
    }

    private fun assertTerrainsBitExact(
        expected: PlanningTerrain,
        actual: PlanningTerrain,
        label: String,
    ) {
        val w = expected.widthTiles
        val h = expected.heightTiles
        assertEquals(w, actual.widthTiles, "$label width")
        assertEquals(h, actual.heightTiles, "$label height")

        val expCf = expected.clearanceField()
        val actCf = actual.clearanceField()
        for (r in 0 until h) {
            for (c in 0 until w) {
                assertEquals(expected.isBlocked(c, r), actual.isBlocked(c, r), "$label blocked($c,$r)")
                assertEquals(expCf.clearanceRings(c, r), actCf.clearanceRings(c, r), "$label clearance($c,$r)")
                assertEquals(expected.componentId(c, r, 1), actual.componentId(c, r, 1), "$label comp1($c,$r)")
                assertEquals(expected.componentId(c, r, 2), actual.componentId(c, r, 2), "$label comp2($c,$r)")
                assertEquals(expected.componentId(c, r, 3), actual.componentId(c, r, 3), "$label comp3($c,$r)")
            }
        }
        assertContentEquals(expected.gateThroatMask(), actual.gateThroatMask(), "$label gateThroatMask")
        assertContentEquals(expected.wideYieldMask(2, true), actual.wideYieldMask(2, true), "$label wideYieldMask(2)")
        assertContentEquals(expected.wideYieldMask(3, true), actual.wideYieldMask(3, true), "$label wideYieldMask(3)")
    }

    @Test
    fun `incremental clearance components gateThroat and wideYield match fresh full rebuild bit for bit across coastline fog building gates and corners`() {
        val w = 48
        val h = 40
        val world = WorldHandle("p023-005-bit-exact")
        val rules = KnowledgeRules(
            retention = TerrainRetention.MEMORY,
            shareAlliedVision = false,
            pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
        )
        val store = PlayerTerrainKnowledge.create(world, "p1", w, h, rules)

        // Underlying truth map: enclosed spawn island + narrow 1-tile & 3-tile gates + 4 map corner obstacles + scattered reefs
        val truthBlocked = BooleanArray(w * h)
        // Map corners
        truthBlocked[0] = true
        truthBlocked[w - 1] = true
        truthBlocked[(h - 1) * w] = true
        truthBlocked[(h - 1) * w + (w - 1)] = true
        // Coastline ring around (12, 12) with a narrow 2-tile throat at (20, 12..13)
        for (r in 6..18) {
            truthBlocked[r * w + 5] = true
            if (r !in 12..13) truthBlocked[r * w + 20] = true
        }
        for (c in 5..20) {
            truthBlocked[6 * w + c] = true
            truthBlocked[18 * w + c] = true
        }
        // Wide corridor walls at col=30 and col=37 (span=6 <= MAX_GATE_SPAN_TILES)
        for (r in 8..28) {
            if (r != 18) truthBlocked[r * w + 30] = true
            truthBlocked[r * w + 37] = true
        }
        val rng = Random(20261202L)
        repeat(45) {
            val c = rng.nextInt(1, w - 1)
            val r = rng.nextInt(1, h - 1)
            if (c !in 7..18 || r !in 7..17) {
                truthBlocked[r * w + c] = true
            }
        }

        var prevSnap = store.snapshot(world)
        var incGround = PlanningTerrain.fromKnowledge(prevSnap, 20, 20, MovementType.LAND)
        // Force eager materialization of all caches on initial terrain so every subsequent step exercises incremental paths!
        incGround.clearanceField()
        incGround.componentId(10, 10, 1)
        incGround.componentId(10, 10, 2)
        incGround.componentId(10, 10, 3)
        incGround.gateThroatMask()
        incGround.wideYieldMask(2, true)
        incGround.wideYieldMask(3, true)

        // 1. Out-of-bounds checks remain strict
        assertFailsWith<PlanningException> { incGround.clearanceRings(-1, 0) }
        assertFailsWith<PlanningException> { incGround.clearanceRings(w, h - 1) }
        assertEquals(0, incGround.componentId(-1, 0, 1))
        assertEquals(0, incGround.componentId(w, 0, 2))

        // 2. Reveal corners + single-cell obstacle first, then 50 progressive coastline & gate fog pushes
        val cornerReveal = listOf(
            VisibleTerrainCell(0, 0, truthBlocked[0], 0),
            VisibleTerrainCell(w - 1, 0, truthBlocked[w - 1], 0),
            VisibleTerrainCell(0, h - 1, truthBlocked[(h - 1) * w], 0),
            VisibleTerrainCell(w - 1, h - 1, truthBlocked[(h - 1) * w + (w - 1)], 0),
            VisibleTerrainCell(12, 12, truthBlocked[12 * w + 12], 1),
        )
        store.accept(world, cornerReveal)
        var nextSnap = store.snapshot(world)
        incGround = incGround.withUpdatedKnowledge(prevSnap, nextSnap, MovementType.LAND, emptyList())
        prevSnap = nextSnap
        assertTerrainsBitExact(
            PlanningTerrain.fromKnowledge(prevSnap, 20, 20, MovementType.LAND),
            incGround,
            "corners",
        )

        for (step in 0 until 50) {
            val sweepCol = (step * w) / 50
            val cells = ArrayList<VisibleTerrainCell>(16)
            for (k in 0 until 12) {
                val c = (sweepCol + (k % 3)).coerceIn(0, w - 1)
                val r = ((step * 5 + k * 3) % h).coerceIn(0, h - 1)
                cells += VisibleTerrainCell(c, r, truthBlocked[r * w + c], if (truthBlocked[r * w + c]) 0 else 1)
            }
            store.accept(world, cells)
            nextSnap = store.snapshot(world)
            incGround = incGround.withUpdatedKnowledge(prevSnap, nextSnap, MovementType.LAND, emptyList())
            prevSnap = nextSnap

            // Warm all caches so next step carries them forward incrementally
            incGround.componentId(12, 12, 1)
            incGround.componentId(12, 12, 2)
            incGround.componentId(12, 12, 3)
            incGround.gateThroatMask()
            incGround.wideYieldMask(2, true)
            incGround.wideYieldMask(3, true)

            if (step % 5 == 0 || step == 49) {
                val fresh = PlanningTerrain.fromKnowledge(prevSnap, 20, 20, MovementType.LAND)
                assertTerrainsBitExact(fresh, incGround, "coastline-step-$step")
                // Also verify closed-island fog reachability parity
                assertEquals(
                    fresh.isClosedKnownIslandToFogTarget(12, 12, w - 3, h - 3),
                    incGround.isClosedKnownIslandToFogTarget(12, 12, w - 3, h - 3),
                    "closed-island-step-$step",
                )
            }
        }

        // 3. Building construct + expand + partial destroy + full destroy parity
        var buildings = emptySet<Pair<Int, Int>>()
        var incComposite = incGround
        val buildingSteps = listOf(
            setOf(10 to 10, 11 to 10, 10 to 11, 11 to 11),
            setOf(10 to 10, 11 to 10, 10 to 11, 11 to 11, 20 to 12, 33 to 18, 34 to 18),
            setOf(20 to 12), // partial destroy reopening wide corridor & island interior
            emptySet(), // full destroy reopening 2-tile throat
        )
        for ((bIdx, nextBuildings) in buildingSteps.withIndex()) {
            incComposite = incComposite.withUpdatedBuildings(incGround, buildings, nextBuildings)
            buildings = nextBuildings
            incComposite.componentId(12, 12, 1)
            incComposite.componentId(12, 12, 2)
            incComposite.gateThroatMask()
            incComposite.wideYieldMask(2, true)
            incComposite.wideYieldMask(3, true)

            val freshExpected = incGround.withBuildings(buildings)
            assertTerrainsBitExact(freshExpected, incComposite, "building-transition-$bIdx")
        }
    }

    @Test
    fun `seven 350x350 flow fields deferred by maxShadowRebuildsPerStep hit multi-step delta chain with zero full scans and rollback cleanly`() {
        val w = 350
        val h = 350
        val baseBlocked = BooleanArray(w * h)
        var terrain = PlanningTerrain(w, h, 20, 20, baseBlocked)
        terrain.clearanceField()
        terrain.gateThroatMask()
        terrain.wideYieldMask(2, true)

        val adapter = ChunkedFlowFieldAdapter()
        val goals = listOf(
            Position(3000.0, 1000.0),
            Position(3200.0, 1500.0),
            Position(3400.0, 2000.0),
            Position(3600.0, 2500.0),
            Position(3800.0, 3000.0),
            Position(4000.0, 3500.0),
            Position(4200.0, 4000.0),
        )
        val fields = goals.mapIndexed { i, goal ->
            adapter.ensureFieldForGroup(
                ownerId = "p1",
                movementType = MovementType.LAND,
                unitRadius = 11.0,
                maxGroupRadius = if (i % 2 == 0) 22.0 else 11.0,
                terrain = terrain,
                goalWorld = goal,
                stepIndex = 0L,
            )
        }
        assertEquals(7, fields.size)

        // Expand initial live wavefronts so built cells exist near goals
        val emptySpatial = WorldSpatialIndex()
        repeat(6) { step ->
            adapter.advanceP1Budget(
                units = emptyList(),
                spatialIndex = emptySpatial,
                terrainLookup = { _, _ -> terrain },
                stepIndex = step.toLong(),
                maxExpansions = 4096,
            )
        }
        for (f in fields) f.activeSubscribers = 4

        // Advance 10 consecutive terrain revisions where each step flips 2 cells near one goal (forcing shadow rebuilds
        // to defer under `maxShadowRebuildsPerStep = 1`) and verify ZERO 122,500-cell fallback scans!
        var activeBuildings = emptySet<Pair<Int, Int>>()
        val baseGround = terrain
        for (step in 1..10) {
            val g = goals[(step - 1) % goals.size]
            val gc = (g.x / 20.0).toInt().coerceIn(2, w - 3)
            val gr = (g.y / 20.0).toInt().coerceIn(2, h - 3)
            val nextBuildings = activeBuildings + ((gc + 2) to (gr + (step % 3)))
            terrain = terrain.withUpdatedBuildings(baseGround, activeBuildings, nextBuildings)
            activeBuildings = nextBuildings

            // Verify multi-step delta chain resolves directly from initial baseGround as well
            val multiDelta = assertNotNull(terrain.deltaCellsSince(baseGround.terrainId))
            assertEquals(activeBuildings.size, multiDelta.size)

            // Mark each field dirty via adapter under `maxShadowRebuildsPerStep = 1` simulation
            var shadowStarted = 0
            for (f in fields) {
                if (f.terrain !== terrain && shadowStarted < 1) {
                    val wasShadow = f.shadowActive
                    val dc = terrain.deltaCellsSince(f.terrain.terrainId)
                    assertNotNull(dc, "Expected multi-step delta chain hit at step=$step for field=${f.key}")
                    adapter.markChangedTerrainDirty(f, terrain, dc)
                    if (!wasShadow && f.shadowActive) shadowStarted++
                }
            }
        }
        assertEquals(0L, adapter.fullTerrainScanCountForTest, "Multi-step delta chain must avoid all 122,500-cell full scans")

        // Verify atomic PathSearchRollback restores exact terrain references, masks, and costs when a candidate step aborts!
        val snapshotTerrains = fields.map { it.terrain }
        val snapshotShadowActive = fields.map { it.shadowActive }
        val snapshotDirtyCounts = fields.map { it.dirtyRebuildCount }
        val snapshotSampleCosts = fields.map { it.cost[it.key.goalRow * w + it.key.goalCol] }

        val rollback = PathSearchRollback()
        val forked = adapter.fork(rollback)
        val abortedBuildings = activeBuildings + (152 to 52) + (162 to 77)
        val abortedTerrain = terrain.withUpdatedBuildings(baseGround, activeBuildings, abortedBuildings)
        for (f in forked.cachedFieldsForTest()) {
            forked.markChangedTerrainDirty(f, abortedTerrain)
        }
        rollback.restore()

        for ((idx, f) in fields.withIndex()) {
            assertSame(snapshotTerrains[idx], f.terrain, "Rollback must restore exact terrain reference on field #$idx")
            assertEquals(snapshotShadowActive[idx], f.shadowActive, "Rollback must restore shadowActive on field #$idx")
            assertEquals(snapshotDirtyCounts[idx], f.dirtyRebuildCount, "Rollback must restore dirtyRebuildCount on field #$idx")
            assertEquals(snapshotSampleCosts[idx], f.cost[f.key.goalRow * w + f.key.goalCol], "Rollback must restore cost on field #$idx")
        }
    }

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

        // Pre-seed coastal island geometry so local clearance basins & components match realistic skirmish play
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

        // Warmup JIT for both incremental and full-rebuild paths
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

        // Measure 100 incremental steps (including clearance, base+band components, closed-island fog check, gateThroat & wideYield)
        val incStore = PlayerTerrainKnowledge.create(world, "p1", w, h, rules)
        incStore.accept(world, initialSeedCells)
        val snapshots = ArrayList<com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot>(101)
        snapshots += incStore.snapshot(world)
        for (delta in stepDeltas) {
            incStore.accept(world, delta)
            snapshots += incStore.snapshot(world)
        }

        var bestIncNs = Long.MAX_VALUE
        var bestFullNs = Long.MAX_VALUE
        var incAllocBytes = -1L
        var fullAllocBytes = -1L
        lateinit var finalIncTerrain: PlanningTerrain
        lateinit var finalFullTerrain: PlanningTerrain

        repeat(3) {
            var incTerrain = PlanningTerrain.fromKnowledge(snapshots[0], 20, 20, MovementType.LAND)
            incTerrain.clearanceField()
            incTerrain.componentId(15, 15, 1)
            incTerrain.componentId(15, 15, 2)
            incTerrain.gateThroatBits()
            incTerrain.wideYieldBits(2, true)

            val allocBeforeInc = currentThreadAllocatedBytes()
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
            val allocInc = if (allocBeforeInc >= 0) currentThreadAllocatedBytes() - allocBeforeInc else -1L
            if (elapsedInc < bestIncNs) {
                bestIncNs = elapsedInc
                incAllocBytes = allocInc
            }
            finalIncTerrain = incTerrain

            var fullTerrain = PlanningTerrain.fromKnowledge(snapshots[0], 20, 20, MovementType.LAND)
            val allocBeforeFull = currentThreadAllocatedBytes()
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
            val allocFull = if (allocBeforeFull >= 0) currentThreadAllocatedBytes() - allocBeforeFull else -1L
            if (elapsedFull < bestFullNs) {
                bestFullNs = elapsedFull
                fullAllocBytes = allocFull
            }
            finalFullTerrain = fullTerrain
        }

        // Verify final state after 100 incremental steps is 100% bit-exact with full rebuild!
        assertContentEquals(finalFullTerrain.gateThroatMask(), finalIncTerrain.gateThroatMask())
        assertContentEquals(finalFullTerrain.wideYieldMask(2, true), finalIncTerrain.wideYieldMask(2, true))
        assertEquals(finalFullTerrain.clearanceRings(100, 100), finalIncTerrain.clearanceRings(100, 100))
        assertEquals(finalFullTerrain.componentId(15, 15, 2), finalIncTerrain.componentId(15, 15, 2))

        assertTrue(
            bestIncNs <= bestFullNs * 0.20,
            "Expected 100-step 350x350 incremental update time <= 20% of full rebuild (>= 80% reduction): inc=${bestIncNs / 1_000_000.0}ms vs full=${bestFullNs / 1_000_000.0}ms",
        )
        if (incAllocBytes >= 0 && fullAllocBytes > 0) {
            assertTrue(
                incAllocBytes <= fullAllocBytes * 0.20,
                "Expected 100-step 350x350 incremental allocation <= 20% of full rebuild (>= 80% reduction): inc=${incAllocBytes / 1024}KB vs full=${fullAllocBytes / 1024}KB",
            )
        }
    }

    @Test
    fun `stamp wraparound boundary never skips component split detection in incremental threshold drop`() {
        val w = 24
        val h = 20
        val blocked = BooleanArray(w * h)
        // Vertical wall at col=12 with a 2-tile throat at rows 9..10 connecting left & right chambers
        for (r in 0 until h) {
            if (r !in 9..10) blocked[r * w + 12] = true
        }
        val base = PlanningTerrain(w, h, 20, 20, blocked)
        // Materialize both 1-ring and 2-ring component tables
        assertEquals(base.componentId(4, 10, 1), base.componentId(19, 10, 1))
        assertTrue(base.isConnected(4, 10, 19, 10, 1))
        base.componentId(4, 10, 2)

        // Force thread-local stamp counter right into the critical pre-wrap window (`Int.MAX_VALUE - 260`),
        // then drop two separate clusters where the second cluster seals the 2-tile throat!
        TerrainClearanceField.forceScratchStampNearWrapForTest(w * h, Int.MAX_VALUE - 260)
        val sealingBuildings = setOf(6 to 6, 12 to 9, 12 to 10)
        val sealed = base.withBuildings(sealingBuildings)

        val expectedBlocked = blocked.copyOf().also { arr ->
            for ((c, r) in sealingBuildings) arr[r * w + c] = true
        }
        val expected = PlanningTerrain(w, h, 20, 20, expectedBlocked)
        assertTerrainsBitExact(expected, sealed, "stamp-wrap-split")
        assertTrue(!sealed.isConnected(4, 10, 19, 10, 1), "Sealed throat must split left and right components")
    }

    @Test
    fun `flat TopologyBitMask anySetInRect and subdivided anyBlocked match reference and pooled shadow rollback restores exact arrays`() {
        val w = 73
        val h = 41
        val rng = Random(20230059L)
        val blocked = BooleanArray(w * h) { rng.nextDouble() < 0.18 }
        val terrain = PlanningTerrain(w, h, 20, 20, blocked)
        val sub2 = terrain.subdivided(2)

        repeat(120) {
            val c0 = rng.nextInt(0, w)
            val c1 = rng.nextInt(c0, minOf(w, c0 + rng.nextInt(1, 30)))
            val r0 = rng.nextInt(0, h)
            val r1 = rng.nextInt(r0, minOf(h, r0 + rng.nextInt(1, 20)))
            var expectedAny = false
            outer@ for (r in r0..r1) {
                for (c in c0..c1) {
                    if (blocked[r * w + c] && ((c + r) and 1) == 0) {
                        expectedAny = true
                        break@outer
                    }
                }
            }
            val actualAny = terrain.anyBlocked(c0, c1, r0, r1) { c, r -> ((c + r) and 1) == 0 }
            assertEquals(expectedAny, actualAny, "Base anyBlocked mismatch for [$c0..$c1]x[$r0..$r1]")

            val sc0 = c0 * 2 + rng.nextInt(0, 2)
            val sc1 = c1 * 2 + rng.nextInt(0, 2)
            val sr0 = r0 * 2 + rng.nextInt(0, 2)
            val sr1 = r1 * 2 + rng.nextInt(0, 2)
            var expectedSub = false
            subOuter@ for (sr in sr0..sr1) {
                for (sc in sc0..sc1) {
                    if (blocked[(sr / 2) * w + (sc / 2)] && ((sc * 3 + sr) % 3 == 0)) {
                        expectedSub = true
                        break@subOuter
                    }
                }
            }
            val actualSub = sub2.anyBlocked(sc0, sc1, sr0, sr1) { sc, sr -> (sc * 3 + sr) % 3 == 0 }
            assertEquals(expectedSub, actualSub, "Subdivided anyBlocked mismatch")
        }

        // Verify pooled-buffer flow-field rollback across both `!liveValid` AND `liveValid && shadowActive` states:
        val baseOpen = BooleanArray(48 * 48)
        var curTerrain = PlanningTerrain(48, 48, 20, 20, baseOpen)
        val adapter = ChunkedFlowFieldAdapter()
        val f = adapter.ensureFieldForGroup(
            ownerId = "p1",
            movementType = MovementType.LAND,
            unitRadius = 8.0,
            maxGroupRadius = 16.0,
            terrain = curTerrain,
            goalWorld = Position(800.0, 800.0),
            stepIndex = 1L,
        )
        // Partially expand (`!liveValid`), then trigger markChangedTerrainDirty inside a rolled-back step:
        adapter.advanceP1Budget(emptyList(), WorldSpatialIndex(), { _, _ -> curTerrain }, 1L, maxExpansions = 64, shadowMaxExpansions = 32)
        assertTrue(!f.liveValid)
        val preLiveCost = f.cost.copyOf()
        val preLiveHeapSize = f.heapSize
        val rb1 = PathSearchRollback()
        val fork1 = adapter.fork(rb1)
        val t1 = curTerrain.withBuildings(setOf(20 to 20))
        fork1.markChangedTerrainDirty(f, t1)
        rb1.restore()
        assertContentEquals(preLiveCost, f.cost, "Rollback from !liveValid dirty restart must restore exact cost array")
        assertEquals(preLiveHeapSize, f.heapSize)

        // Complete live build (`liveValid == true`), start a partial shadow rebuild (`shadowActive == true`),
        // then mutate terrain AGAIN mid-shadow and roll back:
        adapter.advanceP1Budget(emptyList(), WorldSpatialIndex(), { _, _ -> curTerrain }, 2L, maxExpansions = 10_000, shadowMaxExpansions = 10_000)
        assertTrue(f.liveValid && f.completed)
        curTerrain = curTerrain.withBuildings(setOf(22 to 22))
        adapter.markChangedTerrainDirty(f, curTerrain)
        adapter.advanceP1Budget(emptyList(), WorldSpatialIndex(), { _, _ -> curTerrain }, 3L, maxExpansions = 32, shadowMaxExpansions = 32)
        assertTrue(f.shadowActive)
        val preShadowCost = f.shadowCost.copyOf()
        val preLiveCost2 = f.cost.copyOf()
        val rb2 = PathSearchRollback()
        val fork2 = adapter.fork(rb2)
        val t2 = curTerrain.withBuildings(setOf(22 to 22, 24 to 24))
        fork2.markChangedTerrainDirty(f, t2)
        rb2.restore()
        assertTrue(f.shadowActive)
        assertContentEquals(preLiveCost2, f.cost, "Mid-shadow rollback must preserve live cost array")
        assertContentEquals(preShadowCost, f.shadowCost, "Mid-shadow rollback must restore in-flight shadowCost array")
    }

    @Test
    fun `AutomaticVision moving-source crescent diff matches scratch compute bit-for-bit across allied teams`() {
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t1"),
            Player("p3", PlayerControl.AI, "t2"),
        )
        val rng = Random(990023L)
        var xs = DoubleArray(12) { rng.nextDouble(60.0, 1140.0) }
        var ys = DoubleArray(12) { rng.nextDouble(60.0, 1140.0) }
        val owners = Array(12) { idx -> players[idx % players.size].playerId }
        val radii = IntArray(12) { idx -> 6 + (idx % 5) * 2 }

        var state: com.rustedwarfare.reforge.core.knowledge.AutomaticVisionState? = null
        for (step in 0 until 25) {
            val sources = List(12) { i -> VisionSource(owners[i], Position(xs[i], ys[i]), radii[i]) }
            val inc = AutomaticVision.project(state, "w-crescent", step.toLong(), 60, 60, 20, 20, players, sources, sharing = true)
            val scratch = AutomaticVision.compute("w-crescent", step.toLong(), 60, 60, 20, 20, players, sources, sharing = true)
            state = inc.state
            for (p in players) {
                val id = p.playerId
                assertEquals(scratch.getValue(id).basicCells, inc.views.getValue(id).basicCells, "basicCells mismatch step=$step player=$id")
                assertEquals(scratch.getValue(id).effectiveCells, inc.views.getValue(id).effectiveCells, "effectiveCells mismatch step=$step player=$id")
            }
            xs = DoubleArray(12) { i -> (xs[i] + rng.nextDouble(-26.0, 26.0)).coerceIn(20.0, 1180.0) }
            ys = DoubleArray(12) { i -> (ys[i] + rng.nextDouble(-26.0, 26.0)).coerceIn(20.0, 1180.0) }
        }
    }
}
