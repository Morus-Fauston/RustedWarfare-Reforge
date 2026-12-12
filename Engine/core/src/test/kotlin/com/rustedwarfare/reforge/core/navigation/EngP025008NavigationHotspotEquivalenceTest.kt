package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.sim.Position
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Targeted mathematical equivalence & determinism regression tests for the `v0.8.19` all-AI `8x`
 * navigation/contact hotspot optimizations (`RectangularTerrain.canReach`, `CircularTerrain.canReach`,
 * zero-alloc `RectangularTurn` scratch, `KnownPassages` O(1) clearance field checks,
 * `BlockedCellIndex.anyPrim`, and `ClearanceAStarPolicy` dense frontier + open-water fast path).
 */
class EngP025008NavigationHotspotEquivalenceTest {

    private fun buildMap(
        w: Int,
        h: Int,
        blockedCells: Set<Pair<Int, Int>>,
    ): MapDefinition {
        val count = w * h
        val landBlocked = BooleanArray(count) { idx -> ((idx % w) to (idx / w)) in blockedCells }
        val waterBlocked = BooleanArray(count) { idx -> ((idx % w) to (idx / w)) in blockedCells }
        val hoverBlocked = BooleanArray(count) { idx -> ((idx % w) to (idx / w)) in blockedCells }
        val overCliffBlocked = BooleanArray(count) { false }
        val poolFlags = BooleanArray(count) { false }
        val dummyTileSet = TileSetDefinition(
            firstGid = 1,
            name = "test",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Path.of("dummy.png"),
            blockedTileIds = setOf(2),
            tileCount = 4,
            columns = 4,
            resourcePoolTileIds = emptySet(),
            waterTileIds = emptySet(),
            hoverBlockedTileIds = setOf(2),
            overCliffBlockedTileIds = emptySet(),
            buildingBlockedTileIds = emptySet(),
        )
        val gids = IntArray(count) { idx -> if (((idx % w) to (idx / w)) in blockedCells) 2 else 1 }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(dummyTileSet),
            groundGids = gids,
            blocking = BlockingGrid(w, h, landBlocked),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = BlockingGrid(w, h, hoverBlocked),
            overCliffBlockingOverride = BlockingGrid(w, h, overCliffBlocked),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, overCliffBlocked),
            resourcePoolsOverride = poolFlags,
            buildingBlockedOverride = BooleanArray(count) { false },
            waterCellsOverride = BooleanArray(count) { false },
            nativeLiquidCellsOverride = BooleanArray(count) { false },
            cliffCellsOverride = BooleanArray(count) { false },
            triggerInfo = MapTriggerInfo(mapType = "skirmish", properties = emptyMap()),
        )
    }

    @Test
    fun capsulePoseMatchesCellScanInOpenWaterAtWallsAndBeyondMapEdges() {
        val map = buildMap(28, 22, setOf(12 to 10, 13 to 9, 4 to 3, 0 to 14))
        val indexed = HullTerrainGrid.authoritative(map, MovementType.WATER)
        val planned = HullTerrainGrid.authorized(PlanningTerrain.fromNoFog(map, MovementType.WATER))
        // Same occupied cells, no clearance ring data and no producer exemptions.
        val plain = HullTerrainGrid.leavingProducer(map, map, MovementType.WATER, emptySet())
        val hull = MovementCollisionShape.Rectangle(length = 34.0, width = 16.0)
        assertTrue(UnitContact.poseFits(hull, Position(150.0, 110.0), 45.0, indexed))
        assertTrue(!UnitContact.poseFits(hull, Position(250.0, 210.0), 90.0, indexed))
        assertTrue(!UnitContact.poseFits(hull, Position(8.0, 110.0), 90.0, indexed))
        for (angle in listOf(0.0, 45.0, 90.0, 230.0)) {
            for (x in listOf(8.0, 17.0, 80.0, 223.0, 232.0, 240.0, 300.0, 543.0, 552.0)) {
                for (y in 0..440 step 5) {
                    val at = Position(x, y.toDouble())
                    val expected = UnitContact.poseFits(hull, at, angle, plain)
                    assertEquals(expected, UnitContact.poseFits(hull, at, angle, indexed), "$at $angle")
                    assertEquals(expected, UnitContact.poseFits(hull, at, angle, planned), "$at $angle")
                }
            }
        }
    }

    @Test
    fun rectangularTerrain_canReach_matches_resolve_across_open_wall_and_oblique_headings() {
        val obstacles = buildSet {
            for (r in 6..14) add(12 to r)
            add(18 to 4)
            add(18 to 5)
            add(19 to 10)
            add(7 to 16)
        }
        val map = buildMap(28, 22, obstacles)
        val grid = HullTerrainGrid.authoritative(map, MovementType.WATER)
        val shape = MovementCollisionShape.Rectangle(length = 34.0, width = 16.0)
        val headings = doubleArrayOf(0.0, 22.5, 45.0, 90.0, 135.0, 217.0, 315.0)
        val segments = listOf(
            Position(70.0, 70.0) to Position(190.0, 70.0),       // open interior horizontal
            Position(70.0, 70.0) to Position(190.0, 340.0),      // diagonal open interior
            Position(110.0, 200.0) to Position(390.0, 200.0),    // crosses wall col 12
            Position(110.0, 100.0) to Position(370.0, 100.0),    // passes above wall, hits col 18
            Position(210.0, 200.0) to Position(235.0, 200.0),    // near wall edge
            Position(20.0, 20.0) to Position(4.0, 20.0),         // out of map bounds
            Position(100.0, 100.0) to Position(100.0, 100.0),    // zero-length segment
        )
        for (heading in headings) {
            val rt = RectangularTerrain(shape, heading)
            for ((start, end) in segments) {
                val expected = rt.contains(grid, start) && rt.resolve(grid, start, end) == end
                val actual = rt.canReach(grid, start, end)
                assertEquals(expected, actual, "canReach mismatch for heading=$heading start=$start end=$end")
            }
        }
    }

    @Test
    fun circularTerrain_canReach_and_resolve_agree_on_open_corridor_and_blocked_rays() {
        val obstacles = buildSet {
            for (r in 5..15) add(10 to r)
            add(15 to 3)
            add(15 to 4)
        }
        val map = buildMap(24, 20, obstacles)
        val grid = HullTerrainGrid.authoritative(map, MovementType.LAND)
        val ct = CircularTerrain(radius = 12.0, boundaryRadius = 12.0)
        val segments = listOf(
            Position(50.0, 50.0) to Position(170.0, 50.0),
            Position(50.0, 200.0) to Position(350.0, 200.0),
            Position(50.0, 60.0) to Position(350.0, 60.0),
            Position(80.0, 80.0) to Position(260.0, 340.0),
            Position(300.0, 200.0) to Position(450.0, 200.0),
            Position(10.0, 10.0) to Position(50.0, 50.0),
        )
        for ((start, end) in segments) {
            val expected = ct.contains(grid, start) && ct.resolve(grid, start, end) == end
            val actual = ct.canReach(grid, start, end)
            assertEquals(expected, actual, "CircularTerrain.canReach mismatch for $start -> $end")
            // Also verify repeated resolve returns identical coordinates
            assertEquals(ct.resolve(grid, start, end), ct.resolve(grid, start, end))
        }
    }

    @Test
    fun rectangularTurn_threadLocal_scratch_is_repeatable_and_blocks_wall_penetration() {
        val obstacles = setOf(6 to 5, 6 to 6, 8 to 5, 8 to 6)
        val map = buildMap(14, 12, obstacles)
        val grid = HullTerrainGrid.authoritative(map, MovementType.WATER)
        val shape = MovementCollisionShape.Rectangle(length = 38.0, width = 14.0)

        // Open-water center: full 90-degree rotation must succeed immediately
        val openCenter = Position(60.0, 180.0)
        assertEquals(90.0, RectangularTurn.resolve(grid, shape, openCenter, 0.0, 90.0))
        assertEquals(270.0, RectangularTurn.resolve(grid, shape, openCenter, 0.0, 270.0))

        // Inside 1-tile vertical channel (col 7, x=140..160): length=38 cannot turn sideways to 90 deg
        val channelCenter = Position(150.0, 120.0)
        val firstTurn = RectangularTurn.resolve(grid, shape, channelCenter, 0.0, 90.0)
        assertTrue(firstTurn in 0.0..89.9, "Long hull in 1-tile canal must stop before 90 deg, got $firstTurn")
        // Verify ThreadLocal scratch reuse yields bit-identical result after intervening calls
        assertEquals(180.0, RectangularTurn.resolve(grid, shape, openCenter, 90.0, 180.0))
        val secondTurn = RectangularTurn.resolve(grid, shape, channelCenter, 0.0, 90.0)
        assertEquals(firstTurn, secondTurn, "Repeated RectangularTurn.resolve must be bit-identical")
    }

    @Test
    fun blockedCellIndex_anyPrim_matches_scalar_scan_for_single_and_multi_word_windows() {
        val obstacles = buildSet {
            add(0 to 0)
            add(15 to 0)
            add(3 to 2)
            add(14 to 7)
            add(25 to 11)
            add(31 to 15)
        }
        val map = buildMap(32, 16, obstacles)
        val blocking = map.blockingFor(MovementType.LAND)
        for (r0 in listOf(0, 1, 2, 6, 10, 14)) {
            for (r1 in listOf(r0, (r0 + 2).coerceAtMost(15), (r0 + 5).coerceAtMost(15))) {
                for (c0 in listOf(0, 2, 13, 24, 30)) {
                    for (c1 in listOf(c0, (c0 + 2).coerceAtMost(31), (c0 + 7).coerceAtMost(31))) {
                        var expected = false
                        for (r in r0..r1) {
                            for (c in c0..c1) {
                                if (blocking.isBlocked(c, r)) {
                                    expected = true
                                    break
                                }
                            }
                            if (expected) break
                        }
                        val actual = blocking.anyBlockedPrim(c0, c1, r0, r1) { _, _ -> true }
                        assertEquals(expected, actual, "BlockedCellIndex mismatch on [$c0..$c1]x[$r0..$r1]")
                    }
                }
            }
        }
    }

    @Test
    fun clearanceAStarPolicy_rectangular_pose_search_around_island_is_deterministic_and_clear() {
        val obstacles = buildSet {
            // Central island forcing rectangular ship route around coastline with corner pivots
            for (c in 10..15) {
                for (r in 5..12) {
                    add(c to r)
                }
            }
        }
        val map = buildMap(26, 18, obstacles)
        val planning = PlanningTerrain.fromNoFog(map, MovementType.WATER)
        val shape = MovementCollisionShape.Rectangle(length = 30.0, width = 14.0)
        val start = Position(110.0, 170.0)
        val target = Position(410.0, 170.0)
        val hull = RectangularDeparture(
            shape = shape,
            heading = 90.0,
            reverse = false,
            maneuver = true,
            originStart = start,
            canTurnInPlace = true,
        )

        fun runSearch(): List<Position>? {
            val cache = PathClearanceCache()
            val search = ClearanceAStarPolicy.DEFAULT.beginExact(
                map = planning,
                start = start,
                target = target,
                radius = shape.capRadius,
                hull = hull,
            )
            var guard = 0
            while (!search.finished && guard++ < 500) {
                search.advance(PathWorkBudget(256), cache)
            }
            assertTrue(search.finished, "Search should finish within budgeted steps")
            return search.path
        }

        val pathA = assertNotNull(runSearch(), "Rectangular route around central island should exist")
        val pathB = assertNotNull(runSearch(), "Second run should also find route")
        assertEquals(pathA, pathB, "Dense frontier + open-water fast path must be strictly deterministic")
        assertEquals(target, pathA.last())

        // Verify every waypoint lies strictly outside blocked tiles
        val grid = HullTerrainGrid.authoritative(map, MovementType.WATER)
        var prev = start
        for (wp in pathA) {
            val dx = wp.x - prev.x
            val dy = wp.y - prev.y
            val dist = kotlin.math.hypot(dx, dy)
            if (dist > 1e-6) {
                val heading = com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane.desired(prev, wp)
                assertTrue(
                    RectangularTerrain(shape, heading).canReach(grid, prev, wp),
                    "Path leg $prev -> $wp at heading $heading must clear terrain",
                )
            }
            prev = wp
        }
    }

    @Test
    fun clearanceRings_square_check_matches_bruteforce_for_odd_and_even_widths() {
        val obstacles = setOf(0 to 0, 5 to 4, 8 to 9, 12 to 2, 14 to 13)
        val map = buildMap(18, 16, obstacles)
        val planning = PlanningTerrain.fromNoFog(map, MovementType.WATER)
        for (width in 1..5) {
            val radius = (width - 1) / 2
            val extra = (width - 1) and 1
            for (r in 0 until map.heightTiles) {
                for (c in 0 until map.widthTiles) {
                    val brute = run {
                        if (c - radius < 0 || c + radius + extra >= map.widthTiles ||
                            r - radius < 0 || r + radius + extra >= map.heightTiles
                        ) {
                            false
                        } else {
                            var ok = true
                            for (rr in (r - radius)..(r + radius + extra)) {
                                for (cc in (c - radius)..(c + radius + extra)) {
                                    if (planning.isBlocked(cc, rr)) {
                                        ok = false
                                        break
                                    }
                                }
                                if (!ok) break
                            }
                            ok
                        }
                    }
                    val fast = if (c - radius < 0 || c + radius + extra >= map.widthTiles ||
                        r - radius < 0 || r + radius + extra >= map.heightTiles
                    ) {
                        false
                    } else if (extra == 0) {
                        planning.clearanceRings(c, r) >= radius + 1
                    } else {
                        val req = radius + 1
                        planning.clearanceRings(c, r) >= req &&
                            planning.clearanceRings(c + 1, r) >= req &&
                            planning.clearanceRings(c, r + 1) >= req &&
                            planning.clearanceRings(c + 1, r + 1) >= req
                    }
                    assertEquals(brute, fast, "O(1) square clearance mismatch for width=$width at ($c,$r)")
                }
            }
        }
    }

    @Test
    fun knownPassages_isBay_does_not_misclassify_narrow_obstacle_free_map_as_wide_bay() {
        // 2x10 completely obstacle-free narrow strip: clearanceRings is 32767 (no blocked cells),
        // yet map width (2 tiles = 40px) is narrower than twoHullWidth (60px -> wideRings = 3).
        val map = buildMap(2, 10, emptySet())
        val planning = PlanningTerrain.fromNoFog(map, MovementType.WATER)
        val passages = KnownPassages(twoHullWidth = 60.0)
        // Must not falsely short-circuit as a wide bay via clearanceRings >= wideRings when the
        // entire map is narrower than `twoHullWidth` (fitsSquare returns false for every cell).
        val tile = passages.tileAt(planning, 0, 5)
        assertTrue(!tile.wideBay, "2x10 narrow strip must never be classified as wideBay for twoHullWidth=60")
        assertEquals(null, tile.passage)
    }

    @Test
    fun rectangleChecks_arrivalToTarget_permits_separating_departure_from_initially_overlapping_tile() {
        // Blocked tile at (5, 5) spans x=[100..120], y=[100..120].
        // Capsule starts at (119.5, 110.0) (inside tile (5,5) edge) and moves east (+x) to (220.0, 110.0),
        // separating strictly outward from tile (5,5). The 9-point probe at t=0.0625 lands near (125.8,110)
        // or for shorter/nearer overlap lands inside (5,5); start=(114.0, 110.0) -> target=(170.0, 110.0)
        // has dx=56 > 40 (isLong=true) and t=0.0625 lands at x=117.5 (still inside blocked tile (5,5)!).
        val map = buildMap(14, 10, setOf(5 to 5))
        val planning = PlanningTerrain.fromNoFog(map, MovementType.WATER)
        val grid = HullTerrainGrid.authoritative(map, MovementType.WATER)
        val shape = MovementCollisionShape.Rectangle(length = 24.0, width = 12.0)
        val start = Position(114.0, 110.0)
        val target = Position(170.0, 110.0)
        val hull = RectangularDeparture(shape = shape, heading = 90.0, reverse = false, maneuver = true, originStart = start)
        val directResult = hull.arrival(grid, start, target, 90.0)
        val fastResult = PathClearanceCache.RectangleChecks().arrivalToTarget(planning, grid, hull, start, target, 90.0)
        assertEquals(directResult != null, fastResult >= 0.0, "arrivalToTarget must match hull.arrival on separating overlap departure")
    }

    @Test
    fun clearanceAStarPolicy_preserves_corner_pivots_at_3_tile_obstacle_and_border_distance() {
        // Hull 18x14 on 20x20 tiles: halfDiag = 11.4 > 10 (rectSupportsPivot=true), boundingRadius = 9.
        // Place a narrow 1-tile gate near the left border (col 2) requiring corner pivots to navigate cleanly.
        val obstacles = buildSet {
            for (c in 0 until 12) {
                if (c != 1) add(c to 5)
            }
        }
        val map = buildMap(12, 12, obstacles)
        val planning = PlanningTerrain.fromNoFog(map, MovementType.WATER)
        val shape = MovementCollisionShape.Rectangle(length = 18.0, width = 14.0)
        val start = Position(70.0, 50.0)
        val target = Position(70.0, 190.0)
        val hull = RectangularDeparture(shape = shape, heading = 90.0, reverse = false, maneuver = true, originStart = start)
        val search = ClearanceAStarPolicy.DEFAULT.beginExact(planning, start, target, shape.capRadius, hull)
        var guard = 0
        while (!search.finished && guard++ < 500) search.advance(PathWorkBudget(256), PathClearanceCache())
        assertTrue(search.finished)
        val path = assertNotNull(search.path, "Compact maneuvering rectangle must route through border-adjacent 1-tile gate")
        assertEquals(target, path.last())
    }

    @Test
    fun unitContact_multiRoundPushChain_into_coastalWall_preserves_zero_overlap_and_wall_clearance() {
        // 5-unit staggered push chain where mover starts with a positive gap (`hardFraction > 0`),
        // builds a multi-round BFS push chain across 4 idle units, and presses the rear unit up
        // against a solid coastal tile column (exercising 1-shot PushRayHit cache, `upperBlocked`,
        // `safeProbeShare`, `RayTerrainLimit.BOUNDED`, and zero-alloc `clearRelativePrim`).
        val obstacles = buildSet {
            for (r in 0 until 12) add(12 to r) // solid wall at x >= 240
        }
        val map = buildMap(16, 12, obstacles)
        val base = com.rustedwarfare.reforge.core.sim.BuildingTestContent.scenario()
        val rawTank = base.unitDefinitions.getValue("c_tank")
        val shipShape = MovementCollisionShape.Rectangle(length = 16.0, width = 10.0)
        val shipDef = com.rustedwarfare.reforge.core.content.UnitDefinition(
            id = "test_ship",
            className = rawTank.className,
            radius = 8.0,
            displayRadius = 8.0,
            totalFrames = rawTank.totalFrames,
            imagePath = rawTank.imagePath,
            imageScale = rawTank.imageScale,
            movement = rawTank.movement.copy(
                type = MovementType.WATER,
                moveSpeed = 2.0,
                moveAccelerationSpeed = 0.5,
                moveDecelerationSpeed = 0.5,
                maxTurnSpeed = 8.0,
                canTurnInPlace = true,
            ),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 15,
            combat = rawTank.combat,
            durability = rawTank.durability,
            movementCollision = shipShape,
            mass = 3000.0,
        )
        val scenario = base.copy(
            map = map,
            unitDefinitions = mapOf("test_ship" to shipDef),
            units = listOf(
                com.rustedwarfare.reforge.core.sim.UnitSpawn("u0", "p1", "test_ship", Position(155.0, 110.0), 90.0),
                com.rustedwarfare.reforge.core.sim.UnitSpawn("u1", "p1", "test_ship", Position(172.0, 110.0), 90.0),
                com.rustedwarfare.reforge.core.sim.UnitSpawn("u2", "p1", "test_ship", Position(189.0, 110.2), 90.0),
                com.rustedwarfare.reforge.core.sim.UnitSpawn("u3", "p1", "test_ship", Position(206.0, 109.8), 90.0),
                // Rear unit is 4px away from x=240 coastal wall (halfLength=8 -> wall contact at x=232)
                com.rustedwarfare.reforge.core.sim.UnitSpawn("u4", "p1", "test_ship", Position(228.0, 110.0), 90.0),
            ),
            combatContract = com.rustedwarfare.reforge.core.sim.CombatContract(
                12345, -1,
                mapOf("u0" to 10L, "u1" to 11L, "u2" to 12L, "u3" to 13L, "u4" to 14L),
                100L,
            ),
            economyContract = null,
        )
        val init = com.rustedwarfare.reforge.core.sim.SimulationContext.initialize(scenario)
        assertTrue(init is com.rustedwarfare.reforge.core.sim.InitResult.Accepted, "Scenario must initialize: $init")
        val ctx = init.context
        try {
            ctx.submit(
                com.rustedwarfare.reforge.core.sim.MoveAction("m1", "p1", "u0", Position(230.0, 110.0), ctx.world),
            )
            val grid = HullTerrainGrid.authoritative(map, MovementType.WATER)
            var step = 0L
            repeat(60) {
                ctx.advance(com.rustedwarfare.reforge.core.sim.Step(step++, 1.0, "sim-tick"))
                val units = ctx.units.values.filter { it.alive }
                for (u in units) {
                    assertTrue(
                        UnitContact.poseFits(shipShape, u.position, u.heading, grid),
                        "Unit ${u.unitId} at ${u.position} must stay strictly clear of coastal wall x>=240",
                    )
                }
                for (i in units.indices) {
                    for (j in i + 1 until units.size) {
                        val a = units[i]; val b = units[j]
                        val clr = CapsuleGeometry.clearance(
                            a.definition.hardCoreCollision, a.position, a.heading,
                            b.definition.hardCoreCollision, b.position, b.heading,
                        )
                        assertTrue(clr >= -1e-4, "Zero hard-core overlap violated between ${a.unitId} and ${b.unitId}: clr=$clr")
                    }
                }
            }
            val u0After = ctx.units.getValue("u0").position
            assertTrue(u0After.x > 158.0, "Mover should advance cleanly while compacting chain against coastal wall: $u0After")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun unitContact_precomputeRayTerrain_handles_startOverlap_blocked_inward_push() {
        // Circle radius 6.0 starting at x=195.0 overlaps blocked tile col=10 (x=[200..220]) by 1px.
        // Pushing east (+x, deeper into blocked tile) must never penetrate deeper into the obstacle.
        val map = buildMap(16, 12, setOf(10 to 5))
        val base = com.rustedwarfare.reforge.core.sim.BuildingTestContent.scenario()
        val rawTank = base.unitDefinitions.getValue("c_tank")
        val circleDef = com.rustedwarfare.reforge.core.content.UnitDefinition(
            id = "test_circle",
            className = rawTank.className,
            radius = 6.0,
            displayRadius = 6.0,
            totalFrames = rawTank.totalFrames,
            imagePath = rawTank.imagePath,
            imageScale = rawTank.imageScale,
            movement = rawTank.movement.copy(type = MovementType.LAND, moveSpeed = 1.5),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 15,
            combat = rawTank.combat,
            durability = rawTank.durability,
            movementCollision = MovementCollisionShape.Circle(6.0),
            mass = 3000.0,
        )
        val scenario = base.copy(
            map = map,
            unitDefinitions = mapOf("test_circle" to circleDef),
            units = listOf(
                com.rustedwarfare.reforge.core.sim.UnitSpawn("mover", "p1", "test_circle", Position(183.0, 110.0), 90.0),
                com.rustedwarfare.reforge.core.sim.UnitSpawn("pushed", "p1", "test_circle", Position(195.0, 110.0), 90.0),
            ),
            combatContract = com.rustedwarfare.reforge.core.sim.CombatContract(
                12345, -1,
                mapOf("mover" to 10L, "pushed" to 11L),
                100L,
            ),
            economyContract = null,
        )
        val init = com.rustedwarfare.reforge.core.sim.SimulationContext.initialize(scenario)
        assertTrue(init is com.rustedwarfare.reforge.core.sim.InitResult.Accepted, "Scenario must initialize: $init")
        val ctx = init.context
        try {
            ctx.submit(
                com.rustedwarfare.reforge.core.sim.MoveAction("dir", "p1", "mover", Position(220.0, 110.0), ctx.world),
            )
            var step = 0L
            repeat(15) {
                ctx.advance(com.rustedwarfare.reforge.core.sim.Step(step++, 1.0, "sim-tick"))
            }
            val inwardPos = ctx.units.getValue("pushed").position
            assertTrue(inwardPos.x <= 195.0 + 1e-6, "Inward push on wall-overlapping unit must never penetrate deeper: $inwardPos")
        } finally {
            ctx.close()
        }
    }
}
