package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.ChunkedFlowFieldAdapter
import com.rustedwarfare.reforge.core.navigation.DriverPassageSurvey
import com.rustedwarfare.reforge.core.navigation.FrozenSpatialUnit
import com.rustedwarfare.reforge.core.navigation.PathSearchRollback
import com.rustedwarfare.reforge.core.navigation.PathWorkBudget
import com.rustedwarfare.reforge.core.navigation.PlanningTerrain
import com.rustedwarfare.reforge.core.navigation.SpatialLayer
import com.rustedwarfare.reforge.core.navigation.UnitContact
import com.rustedwarfare.reforge.core.navigation.WorldSpatialIndex
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Focused behavioral & equivalence regressions for `ENG-P026-004` (`ADR-022` / Spec §4):
 * 1. Elastic flow-field cache pool breaks the legacy 12-field cap, evicts inactive fields first,
 *    and expands elastically up to `HARD_MAX_CACHED_FIELDS` (64) when all cached fields are actively subscribed;
 * 2. `ATTACK_MOVE` large cohorts preserve shared flow-field guidance when spotting a mid/long-range
 *    enemy along their march corridor, and engage normally once closing into weapon range;
 * 3. `WorldSpatialIndex` 64x64 occupancy bitset + compact flat-array `FrozenCellTable` match exact
 *    reference queries (including coordinates beyond 4096 px bitmap bounds) and maintain strict `fork()` isolation;
 * 4. `UnitContact.Translations.resolve` merged hard/soft scan and `DriverPassageSurvey` coroutine-free
 *    state machine preserve exact contact semantics and 1-tile-per-budget determinism.
 */
class EngP026004MassNavPerfOptimizationTest {

    private fun testUnit(
        id: String,
        owner: String,
        x: Double,
        y: Double,
        radius: Double = 10.0,
        movementType: MovementType = MovementType.LAND,
    ): MutableUnit {
        val base = TestContentFactory.openScenario().unitDefinitions.getValue("tank")
        val def = UnitDefinition(
            base.id, base.className, radius, base.displayRadius, base.totalFrames,
            base.imagePath, base.imageScale, base.movement.copy(type = movementType),
            base.retainedUnconsumed,
            movementCollision = MovementCollisionShape.Circle(radius),
        )
        return MutableUnit(
            unitId = id,
            ownerPlayerId = owner,
            typeId = def.id,
            definition = def,
            position = Position(x, y),
            heading = 0.0,
            height = 0.0,
            updateKey = id,
            health = def.maximumHealth,
        )
    }

    private fun assignMoveTarget(unit: MutableUnit, target: Position?) {
        if (target != null) {
            unit.updateNavigation { it.withMoveTarget(target) }
        } else {
            unit.cancelRoute()
        }
    }

    @Test
    fun elastic_flow_field_pool_exceeds_legacy_12_cap_evicts_inactive_first_and_scales_to_hard_cap() {
        val w = 32
        val h = 32
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            x == 0 || x == w - 1 || y == 0 || y == h - 1
        }
        val terrain = PlanningTerrain(w, h, 20, 20, blocked)
        val adapter = ChunkedFlowFieldAdapter()
        val spatial = WorldSpatialIndex()

        // Create 20 distinct active fields (> legacy 12 cap) with 1 subscribed unit each
        val activeUnits = mutableListOf<MutableUnit>()
        for (i in 0 until 20) {
            val col = 3 + (i % 5) * 5
            val row = 3 + (i / 5) * 6
            val goal = Position((col + 0.5) * 20.0, (row + 0.5) * 20.0)
            val owner = "p$i"
            adapter.ensureFieldForGroup(owner, MovementType.LAND, 8.0, 8.0, terrain, goal, stepIndex = i.toLong())
            val u = testUnit("u-$i", owner, 40.0 + i * 2.0, 40.0)
            assignMoveTarget(u, goal)
            activeUnits += u
        }
        spatial.syncAll(activeUnits)
        adapter.advanceP1Budget(activeUnits, spatial, { _, _ -> terrain }, stepIndex = 20L, maxExpansions = 100_000)
        assertEquals(20, adapter.activeFieldCount(), "Elastic pool must hold all 20 active fields without legacy 12-cap eviction")
        assertEquals(20, adapter.activeSubscriberFieldCount(), "All 20 fields must report activeSubscribers > 0")

        // Add 20 more active fields (total 40 > MAX_CACHED_FIELDS=32, <= HARD_MAX_CACHED_FIELDS=64)
        for (i in 20 until 40) {
            val col = 4 + (i % 5) * 5
            val row = 4 + ((i - 20) / 5) * 6
            val goal = Position((col + 0.5) * 20.0, (row + 0.5) * 20.0)
            val owner = "p$i"
            adapter.ensureFieldForGroup(owner, MovementType.LAND, 8.0, 8.0, terrain, goal, stepIndex = i.toLong())
            val u = testUnit("u-$i", owner, 60.0 + (i - 20) * 2.0, 60.0)
            assignMoveTarget(u, goal)
            activeUnits += u
            // Refresh subscriber counts once exceeding MAX_CACHED_FIELDS=32 (as occurs each sim step)
            if (i >= 31) {
                adapter.advanceP1Budget(activeUnits, spatial, { _, _ -> terrain }, stepIndex = i.toLong(), maxExpansions = 100_000)
            }
        }
        adapter.advanceP1Budget(activeUnits, spatial, { _, _ -> terrain }, stepIndex = 41L, maxExpansions = 100_000)
        assertTrue(
            adapter.activeFieldCount() > ChunkedFlowFieldAdapter.MAX_CACHED_FIELDS,
            "All-active workload should elastically grow beyond MAX_CACHED_FIELDS=32, got ${adapter.activeFieldCount()}",
        )
        assertTrue(
            adapter.activeFieldCount() <= ChunkedFlowFieldAdapter.HARD_MAX_CACHED_FIELDS,
            "Elastic pool must never exceed HARD_MAX_CACHED_FIELDS=64, got ${adapter.activeFieldCount()}",
        )

        // Drop subscribers on the first 20 units and add 1 new field -> inactive fields must be evicted first down to 32
        for (i in 0 until 20) assignMoveTarget(activeUnits[i], null)
        adapter.advanceP1Budget(activeUnits, spatial, { _, _ -> terrain }, stepIndex = 42L, maxExpansions = 1000)
        assertEquals(20, adapter.activeSubscriberFieldCount(), "Only the second 20 fields should remain actively subscribed")

        adapter.ensureFieldForGroup("p9", MovementType.LAND, 8.0, 8.0, terrain, Position(550.0, 550.0), stepIndex = 43L)
        assertEquals(
            ChunkedFlowFieldAdapter.MAX_CACHED_FIELDS,
            adapter.activeFieldCount(),
            "Creating a new field when inactive entries exist must reclaim inactive LRU fields back to MAX_CACHED_FIELDS=32",
        )
        val remainingActive = adapter.cachedFieldsForTest().count { it.activeSubscribers > 0 }
        assertEquals(20, remainingActive, "All 20 actively subscribed fields must be preserved during inactive LRU eviction")
    }

    @Test
    fun attack_move_cohort_preserves_flow_field_at_long_range_and_engages_enemy_within_range() {
        val coreDefs = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units
        val w = 90
        val h = 40
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            x == 0 || x == w - 1 || y == 0 || y == h - 1
        }
        val map = MapDefinition(w, h, 20, 20, emptyList(), IntArray(w * h), BlockingGrid(w, h, blocked))
        val units = mutableListOf<UnitSpawn>()
        for (i in 0 until 12) {
            units += UnitSpawn(
                unitId = "ally-$i",
                ownerPlayerId = "p1",
                typeId = "c_tank",
                position = Position(140.0 + (i % 4) * 28.0, 340.0 + (i / 4) * 28.0),
                heading = 90.0,
            )
        }
        // Enemy sits ahead along the march corridor at ~420 px (> max(1.45*range, 160)) within sight/scan cone
        units += UnitSpawn(
            unitId = "enemy-0",
            ownerPlayerId = "p2",
            typeId = "c_tank",
            position = Position(680.0, 370.0),
            heading = 270.0,
        )
        val scenario = TestContentFactory.openScenario().copy(
            map = map,
            unitDefinitions = coreDefs,
            units = units,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "teamA"),
                Player("p2", PlayerControl.AI, "teamB"),
            ),
            economyContract = EconomyContract(
                initialBalances = mapOf("p1" to 0L, "p2" to 0L),
            ),
            combatContract = CombatContract(
                worldSeed = 2026004,
                initialFrameCounter = -1,
                unitObjectIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap(),
                nextObjectId = units.size + 10L,
            ),
        )
        val init = SimulationContext.initialize(scenario)
        assertTrue(init is InitResult.Accepted, "Init failed: $init")
        val ctx = init.context
        try {
            val allyIds = (0 until 12).map { "ally-$it" }
            val goal = Position(1500.0, 370.0)
            val group = assertNotNull(ctx.requestGroupMove("p1", allyIds, goal, cohortEscort = false))
            for (id in allyIds) {
                val res = ctx.submitGroupAttackMove(
                    AttackMoveAction(
                        actionId = "am-cohort-$id",
                        actorPlayerId = "p1",
                        unitId = id,
                        target = goal,
                        world = ctx.world,
                        atStep = 0L,
                    ),
                    group,
                )
                assertTrue(res is ActionResult.Accepted, "AttackMove rejected for $id: $res")
            }

            // Step forward slightly so flow field builds and cohort spots the enemy ahead at > 1.45 * range
            for (s in 0 until 15) {
                ctx.advance(Step(s.toLong(), 1.0, "sim-tick"))
            }
            val flowRetained = allyIds.count { id ->
                val u = ctx.units[id]
                u != null && u.alive && u.landingMember != null
            }
            assertTrue(
                flowRetained >= 8,
                "Expected ATTACK_MOVE cohort to preserve shared flow-field membership while closing from long range, retained=$flowRetained/12",
            )

            // Continue stepping so the cohort closes into weapon range, destroys the enemy, and keeps advancing
            for (s in 15 until 650) {
                ctx.advance(Step(s.toLong(), 1.0, "sim-tick"))
            }
            val enemyAlive = ctx.units["enemy-0"]?.alive == true
            assertTrue(!enemyAlive, "ATTACK_MOVE cohort must still engage and destroy the enemy once closing into weapon range")
            val avgX = allyIds.mapNotNull { ctx.units[it]?.takeIf { u -> u.alive }?.position?.x }.average()
            assertTrue(avgX > 700.0, "Cohort should continue marching past the destroyed enemy toward goal, avgX=$avgX")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun spatial_index_occupancy_bitset_and_flat_frozen_table_match_reference_and_isolate_fork() {
        val units = mutableListOf<MutableUnit>()
        // Dense cluster within 64x64 bitmap (0..4096 px) + sparse out-of-bitmap outliers (> 4096 px)
        for (i in 0 until 60) {
            units += testUnit("dense-$i", "p1", 120.0 + (i % 10) * 45.0, 140.0 + (i / 10) * 45.0, radius = 12.0)
        }
        units += testUnit("far-x", "p1", 6200.0, 300.0, radius = 14.0)
        units += testUnit("far-y", "p1", 400.0, 5800.0, radius = 14.0)
        units += testUnit("far-xy", "p1", 7100.0, 6900.0, radius = 14.0)

        val index = WorldSpatialIndex()
        index.syncAll(units)
        index.beginStep()

        // 1. Live forEachInBoundsUnordered exactness across in-bitmap, negative, degenerate, and out-of-bitmap boxes
        val negUnit = testUnit("neg-1", "p1", -120.0, -80.0, radius = 10.0)
        val sameBucketA = testUnit("same-a", "p1", 1000.0, 1000.0, radius = 10.0)
        val sameBucketB = testUnit("same-b", "p1", 1005.0, 1005.0, radius = 10.0)
        units += listOf(negUnit, sameBucketA, sameBucketB)
        index.syncAll(units)
        index.beginStep()

        // Degenerate inverted box must return empty without bitshift wraparound
        var degCount = 0
        index.forEachInBoundsUnordered(SpatialLayer.SURFACE, 500.0, 200.0, 100.0, 100.0) { degCount++; false }
        assertEquals(0, degCount, "Degenerate inverted box must visit 0 units")

        // Removing one of two units in the same bucket must NOT clear the bucket's occupancy bit
        index.remove(sameBucketA.unitId)
        val sameBucketFound = mutableSetOf<String>()
        index.forEachInBoundsUnordered(SpatialLayer.SURFACE, 980.0, 1030.0, 980.0, 1030.0) { u ->
            sameBucketFound += u.unitId
            false
        }
        assertEquals(setOf("same-b"), sameBucketFound, "Removing one unit from a shared bucket must keep remaining sibling visible")
        units.remove(sameBucketA)

        val queries = listOf(
            doubleArrayOf(100.0, 400.0, 100.0, 350.0),
            doubleArrayOf(-150.0, 200.0, -100.0, 200.0),
            doubleArrayOf(3950.0, 4150.0, 0.0, 4200.0),
            doubleArrayOf(6150.0, 6250.0, 250.0, 350.0),
            doubleArrayOf(350.0, 450.0, 5750.0, 5850.0),
            doubleArrayOf(7000.0, 7200.0, 6800.0, 7000.0),
            doubleArrayOf(-200.0, 8000.0, -200.0, 8000.0),
        )
        for (q in queries) {
            val found = mutableSetOf<String>()
            index.forEachInBoundsUnordered(SpatialLayer.SURFACE, q[0], q[1], q[2], q[3]) { u ->
                found += u.unitId
                false
            }
            val expected = units.filter { u ->
                val r = u.definition.movementCollision.boundingRadius
                u.position.x + r >= q[0] && u.position.x - r <= q[1] &&
                    u.position.y + r >= q[2] && u.position.y - r <= q[3]
            }.map { it.unitId }.toSet()
            assertEquals(expected, found, "Occupancy bitset query mismatch for box ${q.contentToString()}")
        }

        // 2. Frozen flat-array Top-K query matches brute-force distance ordering
        val observer = units[15]
        val obsSnap = assertNotNull(index.frozenUnit(observer.unitId))
        val outUnits = arrayOfNulls<FrozenSpatialUnit>(10)
        val outDistSq = DoubleArray(10)
        val count = index.queryFrozenTopKInto(
            observer = observer,
            layer = SpatialLayer.SURFACE,
            radius = 180.0,
            limit = 10,
            outUnits = outUnits,
            outDistSq = outDistSq,
            observerSnap = obsSnap,
        ) { true }
        val actualIds = (0 until count).map { outUnits[it]!!.unitId }
        val expectedTopK = units.filter { it.unitId != observer.unitId }
            .map { u -> u.unitId to hypot(u.position.x - observer.position.x, u.position.y - observer.position.y) }
            .filter { it.second <= 180.0 + 1e-6 }
            .sortedWith(compareBy<Pair<String, Double>> { it.second }.thenBy { it.first })
            .take(10)
            .map { it.first }
        assertEquals(expectedTopK, actualIds, "Frozen flat-table Top-K must match exact reference order")

        // 3. Fork isolation: mutating child must not corrupt parent's bitset or frozen flat table
        val forkedUnits = units.associate { it.unitId to it.forkCopy() }
        val child = index.fork(forkedUnits)
        val relocated = forkedUnits.getValue("dense-0")
        relocated.position = Position(2500.0, 2500.0)
        child.relocate(relocated)
        child.beginStep()

        val parentIds = mutableSetOf<String>()
        index.forEachInBoundsUnordered(SpatialLayer.SURFACE, 100.0, 150.0, 120.0, 170.0) { u ->
            parentIds += u.unitId
            false
        }
        assertTrue("dense-0" in parentIds, "Parent spatial index must stay isolated after child relocate")
        assertEquals(120.0, index.frozenUnit("dense-0")?.position?.x, "Parent frozen flat table must stay isolated")
        assertEquals(2500.0, child.frozenUnit("dense-0")?.position?.x, "Child frozen table must see updated position")
    }

    @Test
    fun unit_contact_merged_resolution_and_passage_survey_state_machine_preserve_exact_semantics() {
        val w = 24
        val h = 16
        val openBlocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            x == 0 || x == w - 1 || y == 0 || y == h - 1
        }
        val map = MapDefinition(w, h, 20, 20, emptyList(), IntArray(w * h), BlockingGrid(w, h, openBlocked))

        // Case A: Both hard blocker and soft buffer neighbor present with non-null canPush (enters translationHardAndSoftContacts)
        val coreDefs = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units
        val tankDef = coreDefs.getValue("c_tank")
        fun realTank(id: String, x: Double, y: Double) = MutableUnit(
            unitId = id,
            ownerPlayerId = "p1",
            typeId = tankDef.id,
            definition = tankDef,
            position = Position(x, y),
            heading = 90.0,
            height = 0.0,
            updateKey = id,
            health = tankDef.maximumHealth,
        )
        val hardR = tankDef.movementCollision.boundingRadius
        val bufR = tankDef.contactBufferCollision.boundingRadius
        assertTrue(bufR > hardR, "Expected contactBufferCollision to expand beyond hard radius ($hardR -> $bufR)")
        val mover = realTank("mover", 100.0, 100.0)
        val hardBlocker = realTank("hard-1", 100.0 + hardR * 2.0 + 4.0, 100.0)
        val softBlocker = realTank("soft-1", 100.0, 100.0 + bufR * 2.0 + 0.5)
        val allUnitsA = listOf(mover, hardBlocker, softBlocker)
        val unitsByIdA = allUnitsA.associateBy { it.unitId }
        val spatialA = WorldSpatialIndex().also { it.syncAll(allUnitsA) }
        val resolvedHard = UnitContact.Translations(delta = 1.0, spatialIndex = spatialA, movePending = { false }).resolve(
            unit = mover,
            requested = Position(100.0 + hardR * 2.0 + 10.0, 100.0),
            map = map,
            unitsById = unitsByIdA,
            canPush = { _, _ -> false },
            ground = map,
            canBuffer = { it.unitId == "soft-1" },
        )
        assertTrue(resolvedHard.position.x <= 104.01, "Expected hard contact stop before x=104, got ${resolvedHard.position}")
        assertTrue(
            !UnitContact.posesOverlap(
                mover.definition.movementCollision, resolvedHard.position, mover.heading,
                hardBlocker.definition.movementCollision, hardBlocker.position, hardBlocker.heading,
            ),
            "Resolved position must not overlap hard blocker",
        )

        // Case B: Soft-only contact (no hard collision along travel) exercises merged soft path + canBuffer predicate vs null
        val moverSoft = realTank("mover-s", 100.0, 100.0)
        val softPeerX = 100.0 + bufR * 2.0 + 0.5
        val softPeer = realTank("soft-peer", softPeerX, 100.0)
        val reqSoftX = 100.0 + (bufR - hardR) * 1.5
        val unitsB = listOf(moverSoft, softPeer)
        val byIdB = unitsB.associateBy { it.unitId }
        val spatialB = WorldSpatialIndex().also { it.syncAll(unitsB) }

        val withNullCanBuffer = UnitContact.Translations(delta = 1.0, spatialIndex = spatialB, movePending = { false }).resolve(
            unit = moverSoft,
            requested = Position(reqSoftX, 100.0),
            map = map,
            unitsById = byIdB,
            canPush = { _, _ -> true },
            ground = map,
            canBuffer = null,
        )
        val withAcceptingCanBuffer = UnitContact.Translations(delta = 1.0, spatialIndex = spatialB, movePending = { false }).resolve(
            unit = moverSoft,
            requested = Position(reqSoftX, 100.0),
            map = map,
            unitsById = byIdB,
            canPush = { _, _ -> true },
            ground = map,
            canBuffer = { it.unitId == "soft-peer" },
        )
        val withRejectingCanBuffer = UnitContact.Translations(delta = 1.0, spatialIndex = spatialB, movePending = { false }).resolve(
            unit = moverSoft,
            requested = Position(reqSoftX, 100.0),
            map = map,
            unitsById = byIdB,
            canPush = { _, _ -> true },
            ground = map,
            canBuffer = { false },
        )
        assertEquals(
            withNullCanBuffer.position,
            withAcceptingCanBuffer.position,
            "Merged soft contact with accepting canBuffer must match canBuffer=null",
        )
        assertEquals(
            withNullCanBuffer.displaced.map { it.unit.unitId to it.position },
            withAcceptingCanBuffer.displaced.map { it.unit.unitId to it.position },
            "Merged soft displacement must match between canBuffer=null and accepting predicate",
        )
        assertTrue(
            withAcceptingCanBuffer.displaced.isNotEmpty() || withAcceptingCanBuffer.position.x < reqSoftX,
            "Soft contact must engage peer buffer (displace or clip)",
        )
        assertEquals(
            Position(reqSoftX, 100.0),
            withRejectingCanBuffer.position,
            "Rejecting canBuffer predicate must skip invisible soft buffer contact",
        )
        assertTrue(withRejectingCanBuffer.displaced.isEmpty(), "Rejecting canBuffer must not displace filtered peer")

        // Coroutine-free DriverPassageSurvey respects exact 1-tile-per-budget stepping & rollback
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            x == 0 || x == w - 1 || y == 0 || y == h - 1 || (x in 10..12 && y != 8)
        }
        val terrain = PlanningTerrain(w, h, 20, 20, blocked)
        val survey = DriverPassageSurvey()
        val rollback = PathSearchRollback()
        val forked = survey.fork(rollback)
        val resPartial = forked.at(terrain, 11, 8, width = 28.0, budget = PathWorkBudget(2))
        val resFull = forked.at(terrain, 11, 8, width = 28.0, budget = PathWorkBudget(128))
        assertNotNull(resFull, "Expected narrow passage survey to resolve once budget suffices")
        assertTrue(resPartial == null || resPartial == resFull, "Partial budget must either defer or match final passage")
        rollback.restore()
        val resAfterRollback = survey.at(terrain, 11, 8, width = 28.0, budget = PathWorkBudget(128))
        assertEquals(resFull, resAfterRollback, "Rolled-back DriverPassageSurvey must yield identical deterministic passage")
    }

    @Test
    fun mid_build_fog_reveal_preserves_upstream_wavefront_instead_of_starving_rear_units() {
        val w = 80
        val h = 80
        val open1 = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            x == 0 || x == w - 1 || y == 0 || y == h - 1
        }
        val terrain1 = PlanningTerrain(w, h, 20, 20, open1)
        val adapter = ChunkedFlowFieldAdapter()
        val spatial = WorldSpatialIndex()
        val goal = Position(10.5 * 20.0, 10.5 * 20.0)
        val field = adapter.ensureFieldForGroup("p1", MovementType.LAND, 8.0, 8.0, terrain1, goal, stepIndex = 0L)

        // Expand partially (~1,200 cells around goal) so field is NOT yet liveValid
        adapter.advanceP1Budget(emptyList(), spatial, { _, _ -> terrain1 }, stepIndex = 1L, maxExpansions = 1200)
        assertTrue(!field.liveValid && !field.completed, "Field should still be mid-build after 1,200 expansions")
        val nearCostBefore = field.cost[15 * w + 15]
        assertTrue(nearCostBefore < ChunkedFlowFieldAdapter.INF_COST_F, "Upstream cell (15,15) must already be expanded")

        // Flip a distant unexpanded tile (simulating vanguard fog reveal far from the goal)
        val open2 = open1.copyOf()
        open2[60 * w + 60] = true
        val terrain2 = PlanningTerrain(w, h, 20, 20, open2)
        adapter.markChangedTerrainDirty(field, terrain2, precomputedDeltaCells = intArrayOf(60 * w + 60))
        assertEquals(
            nearCostBefore,
            field.cost[15 * w + 15],
            "Distant fog reveal outside current wavefront must NOT reset upstream cells to INF",
        )

        // Flip a tile on the outer frontier of the partial wavefront (col=25, row=25) -> upstream must stay intact!
        val open3 = open2.copyOf()
        open3[25 * w + 25] = true
        val terrain3 = PlanningTerrain(w, h, 20, 20, open3)
        adapter.markChangedTerrainDirty(field, terrain3, precomputedDeltaCells = intArrayOf(25 * w + 25))
        assertEquals(
            nearCostBefore,
            field.cost[15 * w + 15],
            "Frontier fog reveal during mid-build must preserve strictly-upstream cells via cut-cost invariance",
        )
        assertTrue(field.heapSize > 0, "Wavefront heap must remain non-empty so rear units are never starved")
    }
}
