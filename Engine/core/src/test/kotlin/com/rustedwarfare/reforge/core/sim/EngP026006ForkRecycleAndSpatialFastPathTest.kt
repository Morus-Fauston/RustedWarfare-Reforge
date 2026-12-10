package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.navigation.FrozenSpatialUnit
import com.rustedwarfare.reforge.core.navigation.MotionContract
import com.rustedwarfare.reforge.core.navigation.SpatialLayer
import com.rustedwarfare.reforge.core.navigation.WorldSpatialIndex
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Core regression suite for `ENG-P026-006` residual hotspot optimizations:
 * 1. `WorldSpatialIndex.fork(recycleFrom)` double-buffered container recycling, rollback isolation,
 *    and `flatBuckets` / `occBits` parity with `queryBounds`;
 * 2. `WorldSpatialIndex.refreshFrozenUnits` incremental fast-start refresh parity with full `beginStep`;
 * 3. `WorldSpatialIndex.queryFrozenTopKInto` edge/cell lower-bound & `worstDist` pruning exactness;
 * 4. `AuthorizedTerrainSpace` 2-slot inline cache hit/update/fork rollback isolation;
 * 5. Cross-step `UnitContact.Translations` recycling cleanliness across normal & failed candidate steps.
 */
class EngP026006ForkRecycleAndSpatialFastPathTest {

    private fun coreDefinitions() =
        (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

    @Test
    fun worldSpatialIndexForkRecyclePreservesRollbackIsolationAndFlatBucketsConsistency() {
        val defs = coreDefinitions()
        val entry = checkNotNull(ScenarioCatalog.byId(MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A))
        val scenario = entry.buildScenario(defs)
        val prevStrict = StepState.strictSpatialIndexValidation
        StepState.strictSpatialIndexValidation = true
        try {
            val init = SimulationContext.initialize(scenario)
            assertTrue(init is InitResult.Accepted)
            val ctx = init.context
            try {
                entry.issueOrders(ctx)
                // Advance several unmaterialized steps so recycled StepState + WorldSpatialIndex cycles actively
                for (s in 0 until 25) {
                    ctx.advanceInternal(Step(s.toLong(), 1.0, "sim-tick"), materializeObservation = false) {}
                }
                val beforeRollback = ctx.observe()
                // Inject a candidate step failure to verify rollback leaves committed spatialIndex intact
                var threw = false
                try {
                    ctx.advanceInternal(Step(25L, 1.0, "sim-tick"), materializeObservation = false, injectFailureAfterUpdate = true) {}
                } catch (_: IllegalStateException) {
                    threw = true
                }
                assertTrue(threw, "Injected failure must abort candidate step")
                val afterRollback = ctx.observe()
                assertEquals(beforeRollback.stepIndex, afterRollback.stepIndex)
                assertEquals(beforeRollback.units.map { it.unitId to it.position }, afterRollback.units.map { it.unitId to it.position })

                // Verify flatBuckets fast path matches ordered queryBounds across multiple boxes
                val si = ctx.spatialIndex
                val boxes = listOf(
                    doubleArrayOf(200.0, 900.0, 200.0, 900.0),
                    doubleArrayOf(800.0, 1600.0, 600.0, 1400.0),
                    doubleArrayOf(0.0, 2000.0, 0.0, 1600.0),
                )
                for (b in boxes) {
                    val expectedIds = si.queryBounds(SpatialLayer.SURFACE, b[0], b[1], b[2], b[3], useBufferRadius = true)
                        .map { it.unitId }.toSet()
                    val unorderedIds = HashSet<String>()
                    si.forEachInBoundsUnordered(SpatialLayer.SURFACE, b[0], b[1], b[2], b[3], useBufferRadius = true) { u ->
                        unorderedIds.add(u.unitId)
                        false
                    }
                    assertEquals(expectedIds, unorderedIds, "flatBuckets unordered scan must match queryBounds exactly")
                }

                // Continue advancing cleanly after rollback
                for (s in 25 until 40) {
                    ctx.advanceInternal(Step(s.toLong(), 1.0, "sim-tick"), materializeObservation = false) {}
                }
                assertEquals(500, ctx.observe().units.count { it.alive })
            } finally {
                ctx.close()
            }
        } finally {
            StepState.strictSpatialIndexValidation = prevStrict
        }
    }

    @Test
    fun refreshFrozenUnitsMatchesFullBeginStepForFastStartedCohort() {
        val defs = coreDefinitions()
        val gunBoatDef = checkNotNull(defs["gunBoat"])
        val battleDef = checkNotNull(defs["battleShip"])
        val units = LinkedHashMap<String, MutableUnit>()
        for (i in 0 until 80) {
            val def = if (i % 10 == 0) battleDef else gunBoatDef
            val id = "u-%03d".format(i)
            val u = MutableUnit(
                unitId = id,
                ownerPlayerId = "p1",
                typeId = def.id,
                definition = def,
                position = Position(300.0 + (i % 10) * 42.0, 300.0 + (i / 10) * 42.0),
                heading = (i * 17.0) % 360.0,
                speed = if (i < 20) 0.0 else 1.2,
                angularVelocity = 0.0,
                movementState = if (i < 20) MovementState.IDLE else MovementState.MOVING,
                updateKey = id,
            )
            if (i >= 20) {
                u.adoptRoute(listOf(Position(1400.0, 900.0)), Position(1400.0, 900.0), 0L, 0L)
                u.updateNavigation { it.bindCommandTarget(Position(1400.0, 900.0), "m1", 0L, MotionContract.sharedCluster(Position(1400.0, 900.0))) }
            }
            units[id] = u
        }

        val siInc = WorldSpatialIndex()
        val siFull = WorldSpatialIndex()
        siInc.syncAll(units.values)
        siFull.syncAll(units.values)
        siInc.beginStep(captureFrozen = true)
        siFull.beginStep(captureFrozen = true)

        // Mutate 12 previously idle units as if fast-started by pendingFlowStart
        val changed = ArrayList<MutableUnit>()
        for (i in 0 until 12) {
            val u = units.getValue("u-%03d".format(i))
            u.adoptRoute(listOf(Position(1400.0, 900.0)), Position(1400.0, 900.0), 0L, 0L)
            u.updateNavigation { it.bindCommandTarget(Position(1400.0, 900.0), "m2", 1L, MotionContract.sharedCluster(Position(1400.0, 900.0))) }
            u.speed = 0.8
            changed.add(u)
        }

        siInc.refreshFrozenUnits(changed)
        siFull.beginStep(captureFrozen = true)

        for (u in units.values) {
            val a = checkNotNull(siInc.frozenUnit(u.unitId))
            val b = checkNotNull(siFull.frozenUnit(u.unitId))
            assertEquals(b, a, "Frozen snapshot mismatch for ${u.unitId}")
            assertEquals(b.posX, a.posX)
            assertEquals(b.posY, a.posY)
            assertEquals(b.velX, a.velX)
            assertEquals(b.velY, a.velY)
            assertEquals(b.velSpeed, a.velSpeed)
        }
        for (deg in 0 until 360 step 15) {
            val rad = Math.toRadians(deg.toDouble())
            val dx = kotlin.math.sin(rad)
            val dy = -kotlin.math.cos(rad)
            assertEquals(
                siFull.mightHaveOpposingMover(SpatialLayer.SURFACE, dx, dy, -0.25),
                siInc.mightHaveOpposingMover(SpatialLayer.SURFACE, dx, dy, -0.25),
                "Opposing cone mismatch at deg=$deg",
            )
        }
    }

    @Test
    fun queryFrozenTopKWithCellAndEdgePruningMatchesBruteForceExactly() {
        val defs = coreDefinitions()
        val gunBoatDef = checkNotNull(defs["gunBoat"])
        val battleDef = checkNotNull(defs["battleShip"])
        val units = ArrayList<MutableUnit>(220)
        for (i in 0 until 220) {
            val def = if (i % 11 == 0) battleDef else gunBoatDef
            val id = "nb-%03d".format(i)
            val col = i % 16
            val row = i / 16
            units.add(
                MutableUnit(
                    unitId = id,
                    ownerPlayerId = if (i % 2 == 0) "p1" else "p2",
                    typeId = def.id,
                    definition = def,
                    position = Position(120.0 + col * 24.0 + ((i * 7) % 11), 120.0 + row * 24.0 + ((i * 5) % 9)),
                    heading = (i * 23.0) % 360.0,
                    speed = 0.5,
                    angularVelocity = 0.0,
                    movementState = MovementState.MOVING,
                    updateKey = id,
                ),
            )
        }
        val si = WorldSpatialIndex()
        si.syncAll(units)
        si.beginStep(captureFrozen = true)

        val outUnits = arrayOfNulls<FrozenSpatialUnit>(24)
        val outDistSq = DoubleArray(24)
        for (probeIdx in listOf(0, 17, 55, 110, 173, 219)) {
            val obs = units[probeIdx]
            val obsSnap = checkNotNull(si.frozenUnit(obs.unitId))
            for (includeBuf in listOf(false, true)) {
                val radius = if (includeBuf) 180.0 else 220.0
                val count = si.queryFrozenTopKInto(
                    observer = obs,
                    layer = SpatialLayer.SURFACE,
                    radius = radius,
                    limit = 24,
                    includeBufferPadding = includeBuf,
                    outUnits = outUnits,
                    outDistSq = outDistSq,
                    observerSnap = obsSnap,
                ) { cand -> cand.ownerPlayerId == "p1" || cand.hardRadius > 12.0 }
                val actual = (0 until count).map { checkNotNull(outUnits[it]).unitId to outDistSq[it] }

                val expected = units.asSequence()
                    .filter { it.unitId != obs.unitId }
                    .mapNotNull { u -> si.frozenUnit(u.unitId) }
                    .filter { cand -> cand.ownerPlayerId == "p1" || cand.hardRadius > 12.0 }
                    .mapNotNull { cand ->
                        val dx = cand.position.x - obsSnap.position.x
                        val dy = cand.position.y - obsSnap.position.y
                        val dSq = dx * dx + dy * dy
                        val maxD = if (includeBuf) radius + obsSnap.bufferRadius + cand.bufferRadius else radius
                        if (dSq <= maxD * maxD) Triple(cand.unitId, dSq, cand.updateKey) else null
                    }
                    .sortedWith(compareBy<Triple<String, Double, String>> { it.second }.thenBy { it.third })
                    .take(24)
                    .map { it.first to it.second }
                    .toList()

                assertEquals(expected, actual, "Top-K mismatch for probe=$probeIdx includeBuf=$includeBuf")
            }
        }
    }

    @Test
    fun authorizedTerrainSpaceInlineCacheIsolatesForkAndUpdatesCleanly() {
        val map = MassNavBeachLandingBenchmark.mirrorMap()
        val world = WorldHandle("w-cache-test")
        val space = AuthorizedTerrainSpace()
        var hits = 0
        var misses = 0
        val bld1 = setOf(10 to 10)
        val bld2 = setOf(10 to 10, 11 to 10)

        val t1 = space.resolve(world, "p1", map, MovementType.WATER, false, emptySet(), bld1, null, null, { hits++ }, { misses++ })
        assertEquals(1, misses)
        val t1Again = space.resolve(world, "p1", map, MovementType.WATER, false, emptySet(), bld1, null, null, { hits++ }, { misses++ })
        assertTrue(t1 === t1Again)
        assertEquals(1, hits)

        val forked = space.fork()
        val t2 = forked.resolve(world, "p1", map, MovementType.WATER, false, emptySet(), bld2, null, null, { hits++ }, { misses++ })
        assertFalse(t2 === t1, "Forked terrain must reflect updated buildings")
        // Original space inline cache must remain completely isolated from child mutation
        val t1ParentAfter = space.resolve(world, "p1", map, MovementType.WATER, false, emptySet(), bld1, null, null, { hits++ }, { misses++ })
        assertTrue(t1 === t1ParentAfter)
        assertTrue(t1ParentAfter.isBlocked(10, 10) && !t1ParentAfter.isBlocked(11, 10))
        assertTrue(t2.isBlocked(11, 10))
    }

    @Test
    fun translationsRecycleDeterminismAcrossTwoIdenticalBenchBRuns() {
        val defs = coreDefinitions()
        val entry = checkNotNull(ScenarioCatalog.byId(MassNavBeachLandingBenchmark.SCENE_ID_BENCH_B))
        fun runShort(): List<Pair<String, Position>> {
            val ctx = (SimulationContext.initialize(entry.buildScenario(defs)) as InitResult.Accepted).context
            try {
                entry.issueOrders(ctx)
                for (s in 0 until 60) {
                    entry.onStep(ctx, s.toLong())
                    ctx.advanceInternal(Step(s.toLong(), 1.0, "sim-tick"), materializeObservation = false) {}
                }
                return ctx.observe().units.map { it.unitId to it.position }
            } finally {
                ctx.close()
            }
        }
        val first = runShort()
        val second = runShort()
        assertEquals(first, second, "Recycled Translations and WorldSpatialIndex must remain bit-deterministic")
        assertTrue(first.any { (_, p) -> hypot(p.x, p.y) > 0.0 })
    }
}
