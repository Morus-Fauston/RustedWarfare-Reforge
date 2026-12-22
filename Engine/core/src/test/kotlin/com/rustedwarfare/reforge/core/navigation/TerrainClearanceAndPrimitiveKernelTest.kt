package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PlayerTerrainKnowledge
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.knowledge.VisibleTerrainCell
import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TerrainClearanceAndPrimitiveKernelTest {
    @Test fun componentPagesShareStableValuesWithoutChangingExistingConnectivity() {
        val n = 64 * 64
        val original = TerrainClearanceField.build(64, 64, TopologyBitMask.fromBooleanArray(BooleanArray(n)))
        val a = original.componentTableFor(1)
        val wall = BooleanArray(n) { it % 64 == 20 }
        val separated = original.withChangedCells(wall, IntArray(64) { it * 64 + 20 })
        assertFalse(separated.isConnected(10, 32, 32, 32))
        assertTrue(original.isConnected(10, 32, 32, 32))
        val b = separated.componentTableFor(1)
        assertTrue(a.chunks[0] !== b.chunks[0])
        kotlin.test.assertSame(a.chunks.first(), a.chunks.last())
        kotlin.test.assertSame(b.chunks.first(), b.chunks.last())
        val single = original.withChangedCells(BooleanArray(n) { it == 80 }, intArrayOf(80))
        assertEquals(0, single.componentId(16, 1))
        assertEquals(1, a.get(80))
        assertEquals(1, b.get(80))
    }

    @Test fun primitiveArrivalKeepsHeadingsAndBlockedResultsForAllDirections() {
        val map = ScenarioCatalog.proceduralMap(24, 24, BooleanArray(576) { it % 24 == 15 })
        val grid = HullTerrainGrid.authorized(PlanningTerrain.fromNoFog(map))
        val start = Position(9.5 * grid.tileWidth, 9.5 * grid.tileHeight)
        val shape = MovementCollisionShape.Capsule(12.0, 6.0)
        val hull = RectangularDeparture(shape, 0.0, false)
        for (i in 0..7) {
            val heading = i * 45.0
            val delta = com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane.displacement(heading, grid.tileWidth * 3.0)
            val point = Position(start.x + delta.x, start.y + delta.y)
            kotlin.test.assertSame(grid.rectangle(shape, heading), grid.rectangle(shape, heading))
            assertEquals(hull.headingTowards(start, point, heading).toRawBits(),
                hull.arrivalHeading(grid, start, point, heading).toRawBits())
            assertTrue(hull.arrivalHeading(grid, start, Position(20.0 * grid.tileWidth, start.y), heading).isNaN())
        }
        val other = MovementCollisionShape.Capsule(6.0, 12.0)
        assertTrue(grid.rectangle(shape, 0.0) !== grid.rectangle(other, 0.0))
        assertTrue(grid.rectangle(shape, -0.0) !== grid.rectangle(shape, 0.0))
    }

    @Test fun cachedGeometryAndUndoBatchesPreserveRawKeysAndRollbackOrder() {
        val policy = ClearanceAStarPolicy()
        val point = policy.point(0.0, -0.0)
        kotlin.test.assertSame(point, policy.point(0.0, -0.0))
        assertEquals(0.0.toRawBits(), policy.point(0.0, 0.0).y.toRawBits())
        val key = policy.neighborKey(3, 4, -0.0, 3)
        kotlin.test.assertSame(key, policy.neighborKey(3, 4, -0.0, 3))
        assertEquals(0.0.toRawBits(), policy.neighborKey(3, 4, 0.0, 3).heading.toRawBits())
        assertEquals(4, policy.neighborKey(3, 4, -0.0, 4).cornerMode)
        val frontier = ClearanceAStarPolicy.Frontier(64, 64)
        val node = ClearanceAStarPolicy.Node(key, 7, 8)
        val rollback = PathSearchRollback()
        frontier.open += node
        rollback.pose(frontier)?.added(node)
        rollback.record { assertEquals(node, frontier.open.single()) }
        rollback.pose(frontier)?.popped(frontier.open.remove())
        frontier.states[key] = ClearanceAStarPolicy.FrontierEntry(2, null)
        rollback.pose(frontier)?.inserted(key)
        repeat(256) {
            rollback.pose(frontier)?.dense(it, Int.MAX_VALUE, null)
            frontier.setDense(it, 1, key)
        }
        rollback.restore()
        assertTrue(frontier.open.isEmpty())
        assertTrue(frontier.states.isEmpty())
        repeat(256) { assertEquals(Int.MAX_VALUE, frontier.denseCostOf(it)) }
        val accepted = PathSearchRollback()
        frontier.open += node
        accepted.pose(frontier)?.added(node)
        accepted.commit()
        accepted.restore()
        assertEquals(node, frontier.open.single())
        kotlin.test.assertNull(accepted.pose(frontier))
    }

    @Test fun nestedTurnsAndExceptionsCannotLeakThePreviousUnitOrMap() {
        val map = ScenarioCatalog.proceduralMap(16, 16, BooleanArray(256))
        val terrain = PlanningTerrain.fromNoFog(map)
        lateinit var saved: TurnIntegration
        kotlin.test.assertFailsWith<IllegalStateException> {
            withTurnIntegration { turn ->
                saved = turn
                turn.map = map
                turn.hullTerrain = HullTerrainGrid.authorized(terrain)
                turn.center = Position(1.0, 2.0)
                withTurnIntegration { nested ->
                    assertTrue(turn !== nested)
                    kotlin.test.assertNull(nested.hullTerrain)
                }
                kotlin.test.assertSame(map, turn.collisionMap)
                error("interrupted")
            }
        }
        withTurnIntegration { turn ->
            kotlin.test.assertSame(saved, turn)
            kotlin.test.assertNull(turn.map)
            kotlin.test.assertNull(turn.hullTerrain)
            kotlin.test.assertNull(turn.center)
        }
    }

    @Test fun repeatedClearanceWavesShareOnlyFinalImmutablePages() {
        val size = 64 * 64
        val empty = BooleanArray(size)
        val initial = TerrainClearanceField.build(64, 64, TopologyBitMask.fromBooleanArray(empty))
        val edits = intArrayOf(32 * 64 + 32)
        val delta = TopologyBitMask.fromBooleanArray(BooleanArray(size) { it == edits[0] })
        val retained = initial.withChangedCells(delta, edits)
        val counter = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        check(counter.isThreadAllocatedMemoryEnabled)
        repeat(48) { initial.withChangedCells(delta, edits) }
        val before = counter.currentThreadAllocatedBytes
        repeat(16) { initial.withChangedCells(delta, edits) }
        val bytes = counter.currentThreadAllocatedBytes - before
        assertTrue(bytes < 16 * 4096L, "repeated clearance wave allocated $bytes bytes")
        val removed = retained.withChangedCells(empty, edits)
        for (i in empty.indices) {
            assertEquals(initial.clearanceRingsAt(i), removed.clearanceRingsAt(i))
            assertEquals(minOf(initial.clearanceRingsAt(i), maxOf(kotlin.math.abs(i % 64 - 32),
                kotlin.math.abs(i / 64 - 32))), retained.clearanceRingsAt(i))
        }
    }

    @Test fun fixedKnowledgeUsesExactCellsAndReusesTheSameAuthorizedGrid() {
        val cells = List(512) { com.rustedwarfare.reforge.core.knowledge.CellKnowledge(false, null) }
        val snapshot = com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot("world", "player", 256, 2, 1L, cells)
        val fixed = setOf(0 to 1, 200 to 0, 255 to 1, -1 to 2, 256 to 0)
        val known = FogKnowledgeState(snapshot, com.rustedwarfare.reforge.core.content.MovementType.LAND, fixed)
        for (row in -1..2) for (col in -1..256) {
            val inMap = row in 0..1 && col in 0..255
            assertEquals(inMap && (col to row) !in fixed, known.isUnknownBaseCell(col, row))
        }
        val extra = known.withFixedKnown(setOf(199 to 0))
        assertFalse(extra.isUnknownBaseCell(199, 0))
        assertTrue(known.isUnknownBaseCell(199, 0))
        val counter = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        check(counter.isThreadAllocatedMemoryEnabled)
        fun run(): Int {
            var count = 0
            repeat(8192) { if (known.isUnknownBaseCell(128 + (it and 127), it and 1)) count++ }
            return count
        }
        repeat(4) { run() }
        val before = counter.currentThreadAllocatedBytes
        val count = run()
        val bytes = counter.currentThreadAllocatedBytes - before
        assertEquals(8064, count)
        assertTrue(bytes < 8192, "fixed terrain probes allocated $bytes bytes")
        val a = PlanningTerrain.fromNoFog(ScenarioCatalog.proceduralMap(16, 16, BooleanArray(256)))
        val b = PlanningTerrain.fromNoFog(ScenarioCatalog.proceduralMap(16, 16, BooleanArray(256) { it == 0 }))
        kotlin.test.assertSame(HullTerrainGrid.authorized(a), HullTerrainGrid.authorized(a))
        assertFalse(HullTerrainGrid.authorized(a).isCellBlocked(0, 0))
        assertTrue(HullTerrainGrid.authorized(b).isCellBlocked(0, 0))
    }

    @Test fun boundaryProbesReuseCoordinatesAndKeepTheUlpMargin() {
        val circle = MovementCollisionShape.Circle(5.0)
        val route = RouteObstacles(circle, doubleArrayOf(0.0), doubleArrayOf(0.0), doubleArrayOf(5.0),
            arrayOf(circle), doubleArrayOf(0.0))
        val out = DoubleArray(2)
        val target = Position(1.0, 0.0)
        assertFalse(route.nearestBoundary(0, Position(0.0, 0.0), out))
        var expected = 10.0
        repeat(8) { expected = Math.nextUp(expected) }
        assertTrue(route.nearestBoundary(0, target, out))
        assertEquals(expected.toRawBits(), out[0].toRawBits())
        assertEquals(0.0, out[1])
        assertTrue(route.nearestBoundary(0, Position(0.0, -1.0), out))
        assertEquals(0.0, out[0])
        assertEquals((-expected).toRawBits(), out[1].toRawBits())
    }

    @Test fun nearestSearchDiscardsLosingCircleBoundariesWithoutAllocating() {
        val map = ScenarioCatalog.proceduralMap(16, 16, BooleanArray(256))
        val terrain = PlanningTerrain.fromNoFog(map)
        val circle = MovementCollisionShape.Circle(5.0)
        val start = Position(30.0, 30.0)
        val target = Position(110.0, 30.0)
        val obstacles = RouteObstacles(circle, doubleArrayOf(111.0), doubleArrayOf(30.0),
            doubleArrayOf(5.0), arrayOf(circle), doubleArrayOf(0.0))
        val policy = ClearanceAStarPolicy.DEFAULT
        val search = policy.beginNearest(terrain, start, target, 5.0, occupancy = obstacles) as ClearPathSearch
        while (!search.finished) search.advance(PathWorkBudget(Int.MAX_VALUE))
        val end = assertNotNull(search.path).last()
        assertEquals(101.0, end.x, 1e-10)
        assertEquals(30.0, end.y, 1e-10)
        fun probe() {
            repeat(8192) {
                search.boundaryIndex = 0
                search.considerOccupiedBoundary()
            }
        }
        val counter = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        check(counter.isThreadAllocatedMemoryEnabled)
        repeat(4) { probe() }
        val before = counter.currentThreadAllocatedBytes
        probe()
        val bytes = counter.currentThreadAllocatedBytes - before
        assertTrue(bytes < 8192, "rejected boundary probes allocated $bytes bytes")
        assertEquals(end, search.endpoint)
    }

    @Test fun vectorScratchDoesNotAliasFrozenVelocitiesOrOtherSolvers() {
        val a = LocomotionModule.Scratch()
        val b = LocomotionModule.Scratch()
        val axis = a.direction.set(0.0, 1.0)
        val velocity = axis * 4.0
        val other = b.direction.set(3.0, 1.0)
        assertTrue(axis === a.direction.set(1.0, 0.0))
        assertEquals(LocomotionModule.Vec2(0.0, 4.0), velocity)
        assertEquals(LocomotionModule.Vec2(3.0, 1.0), other)
        assertEquals(LocomotionModule.Vec2(0.0, 0.0), LocomotionModule.Vec2.ZERO)
    }

    @Test fun sweptRouteProbesDoNotAllocatePerObstacle() {
        val shape = MovementCollisionShape.Circle(5.0)
        val route = RouteObstacles(shape, doubleArrayOf(17.0), doubleArrayOf(0.0), doubleArrayOf(5.0),
            arrayOf(shape), doubleArrayOf(0.0))
        val start = Position(0.0, 0.0)
        assertTrue(route.allows(start, Position(7.0, 0.0), 0.0, 0.0))
        assertFalse(route.allows(start, Position(8.0, 0.0), 0.0, 0.0))
        val counter = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        check(counter.isThreadAllocatedMemoryEnabled)
        fun probes(): Int {
            var accepted = 0
            repeat(8192) { if (route.allowsAt(start, 7.0 + (it and 1), 0.0, 0.0, 0.0)) accepted++ }
            return accepted
        }
        repeat(5) { assertEquals(4096, probes()) }
        val before = counter.currentThreadAllocatedBytes
        val count = probes()
        val bytes = counter.currentThreadAllocatedBytes - before
        assertEquals(4096, count)
        assertTrue(bytes < 8192, "route probes allocated $bytes bytes")
    }

    @Test fun primitiveSweepMatchesOpenStripsAndCornerTangencies() {
        val random = kotlin.random.Random(901)
        repeat(4096) { i ->
            val x = random.nextInt(-20, 21).toDouble()
            val y = random.nextInt(-20, 21).toDouble()
            val dx = random.nextInt(-30, 31).toDouble()
            val dy = random.nextInt(-30, 31).toDouble()
            val radius = (i % 6).toDouble()
            val hx = if (i and 8 == 0) 0.0 else 6.0
            val hy = if (i and 16 == 0) 0.0 else 3.0
            val expected = roundRectangleEntry(Position(x, y), Position(dx, dy), radius, -hx, hx, -hy, hy, 1.0)
            assertEquals(expected.toRawBits(), roundedBoxEntry(x, y, dx, dy, radius, hx, hy, 1.0).toRawBits())
        }
    }

    @Test fun redundantDirtyCellsRetainTheImmutableField() {
        val mask = BooleanArray(129 * 32)
        mask[128] = true
        val field = TerrainClearanceField.build(129, 32, mask)
        val dirty = intArrayOf(127, 128, 129, 2048)
        val topology = TopologyBitMask.fromBooleanArray(mask)
        assertTrue(field === field.withChangedCells(topology, dirty))
        mask[129] = true
        val changed = field.withChangedCells(mask, dirty)
        val expected = TerrainClearanceField.build(129, 32, mask)
        for (i in mask.indices) assertEquals(expected.clearanceRingsAt(i), changed.clearanceRingsAt(i))
        assertTrue(field.clearanceRingsAt(129) > 0)
    }

    @Test
    fun onlyLongitudinalMotionCanUseTheOneStepBrakeAtATurn() {
        val drive = TestContentFactory.openScenario().unitDefinitions.getValue("tank").movement.copy(
            moveSpeed = 2.0, moveAccelerationSpeed = 0.25, moveDecelerationSpeed = 0.1,
        )
        val slide = drive.copy(type = MovementType.HOVER, slidingMode = true)
        assertEquals(0.2, brakingSpeedNearWaypoint(drive, 2.0, 1.0, false, 1.0))
        assertEquals(-0.5, brakingSpeedNearWaypoint(drive, 2.0, 1.0, false, -1.0))
        assertEquals(0.05, brakingSpeedNearWaypoint(drive, 2.0, 1.0, false, 0.05))
        assertEquals(0.0, brakingSpeedNearWaypoint(drive, 2.0, 1.0, true, 1.0))
        assertEquals(0.0, brakingSpeedNearWaypoint(slide, 2.0, 1.0, false, 1.0))
    }

    @Test
    fun circleSlideDoesNotPublishRoundedContactInsideTheWall() {
        val cells = BooleanArray(12 * 12)
        cells[5 * 12 + 6] = true
        val grid = HullTerrainGrid.authoritative(ScenarioCatalog.proceduralMap(12, 12, cells), MovementType.LAND)
        val shape = MovementCollisionShape.Circle(9.0)
        val body = CircularTerrain(shape.radius)
        val start = Position(110.0, 110.0)
        val tangent = Position(111.0, 110.0)
        val inside = Position(Math.nextUp(tangent.x), tangent.y)
        fun fits(at: Position) = UnitContact.poseFits(shape, at, 0.0, grid)
        assertTrue(fits(tangent))
        assertFalse(fits(inside))
        assertEquals(tangent, body.resolveWithSlide(grid, start, tangent))
        val clipped = body.resolveWithSlide(grid, start, inside)
        assertTrue(fits(clipped), "Rounded contact must not enter a blocked cell at $clipped")
        assertTrue(clipped.x > start.x)
        val slide = body.resolveWithSlide(grid, start, Position(114.0, 115.0))
        assertTrue(fits(slide))
        assertTrue(slide.y > start.y)

        // An existing overlap must still be able to separate over multiple ticks.
        val escape = body.resolveWithSlide(grid, Position(114.0, 110.0), Position(113.0, 110.0))
        assertEquals(113.0, escape.x)
    }

    @Test
    fun lateralTurnCannotPublishAStraightLegAcrossABank() {
        val shape = MovementCollisionShape.Capsule(30.0, 16.0)
        val start = Position(99.0, 180.0)
        val end = Position(109.0, 36.0)
        val hull = RectangularDeparture(
            shape, heading = 0.0, reverse = false, maneuver = true, allowsFluidLever = true, originStart = start,
        )
        val cells = BooleanArray(9 * 9)
        cells[4 * 9 + 3] = true
        val terrain = PlanningTerrain(9, 9, 24, 24, cells)
        fun clear(a: Position, b: Position) =
            PlanningSegmentClearance.allows(terrain, a, b, shape.capRadius, shape.capRadius)
        assertFalse(clear(start, end))
        assertTrue(clear(Position(108.0, 180.0), end))
        val policy = ClearanceAStarPolicy()
        val route = assertNotNull(policy.findPath(terrain, start, end, shape.capRadius, hull = hull))
        assertEquals(end, route.last())
        assertTrue(route.size > 1, "A turn offset is not a published waypoint")
        (listOf(start) + route).zipWithNext().forEach { (a, b) -> assertTrue(clear(a, b)) }
    }

    @Test
    fun chebyshev_clearance_field_matches_exact_distance_and_incremental_updates() {
        val w = 24
        val h = 18
        val blocked = BooleanArray(w * h)
        for (y in 4..12) blocked[y * w + 10] = true
        blocked[6 * w + 18] = true

        val base = PlanningTerrain(w, h, 20, 20, blocked)
        val baseField = base.clearanceField()

        fun bruteChebyshev(grid: BooleanArray, cx: Int, cy: Int): Int {
            if (grid[cy * w + cx]) return 0
            var best = TerrainClearanceField.MAX_CLEARANCE
            for (y in 0 until h) for (x in 0 until w) {
                if (grid[y * w + x]) {
                    val d = maxOf(kotlin.math.abs(x - cx), kotlin.math.abs(y - cy))
                    if (d < best) best = d
                }
            }
            return best
        }

        for (y in 0 until h) for (x in 0 until w) {
            assertEquals(bruteChebyshev(blocked, x, y), baseField.clearanceRings(x, y), "base ($x,$y)")
        }

        // Incremental building addition (lowering clearance locally)
        val addedBuildings = setOf(14 to 8, 15 to 8, 14 to 9, 15 to 9)
        val withBldg = base.withBuildings(addedBuildings)
        val afterAdd = blocked.copyOf().also { arr ->
            for ((x, y) in addedBuildings) arr[y * w + x] = true
        }
        val bldgField = withBldg.clearanceField()
        for (y in 0 until h) for (x in 0 until w) {
            assertEquals(bruteChebyshev(afterAdd, x, y), bldgField.clearanceRings(x, y), "afterAdd ($x,$y)")
        }

        // Incremental mixed raise + lower update WITH duplicate indices to verify deduplication safety
        val afterRemove = afterAdd.copyOf()
        val changed = mutableListOf<Int>()
        for (y in 6..10) {
            val idx = y * w + 10
            afterRemove[idx] = false
            changed += idx
            changed += idx // intentional duplicate
        }
        afterRemove[2 * w + 4] = true
        changed += (2 * w + 4)
        changed += (2 * w + 4) // intentional duplicate

        val mixedField = bldgField.withChangedCells(afterRemove, changed.toIntArray())
        for (y in 0 until h) for (x in 0 until w) {
            assertEquals(bruteChebyshev(afterRemove, x, y), mixedField.clearanceRings(x, y), "mixed ($x,$y)")
        }

        // Removing the very last obstacle on a map restores MAX_CLEARANCE everywhere
        val singleBlocked = BooleanArray(w * h).also { it[5 * w + 5] = true }
        val singleField = TerrainClearanceField.build(w, h, singleBlocked)
        assertEquals(0, singleField.clearanceRings(5, 5))
        assertEquals(1, singleField.clearanceRings(6, 5))
        val clearedField = singleField.withChangedCells(BooleanArray(w * h), intArrayOf(5 * w + 5, 5 * w + 5))
        for (y in 0 until h) for (x in 0 until w) {
            assertEquals(TerrainClearanceField.MAX_CLEARANCE, clearedField.clearanceRings(x, y), "open ($x,$y)")
        }
    }

    @Test
    fun with_updated_knowledge_incrementally_updates_clearance_and_components() {
        val w = 12
        val h = 10
        val world = WorldHandle("know-clearance")
        val store = PlayerTerrainKnowledge.create(
            world,
            "p1",
            w,
            h,
            KnowledgeRules(
                retention = TerrainRetention.MEMORY,
                shareAlliedVision = false,
                pathSource = com.rustedwarfare.reforge.core.knowledge.PathInformationSource.PLAYER_KNOWLEDGE,
            ),
        )
        val snap0 = store.snapshot(world)
        val t0 = PlanningTerrain.fromKnowledge(snap0, 20, 20, MovementType.LAND)
        assertEquals(TerrainClearanceField.MAX_CLEARANCE, t0.clearanceRings(5, 5))

        // Reveal a vertical wall at col=6 splitting left & right halves
        val wallCells = (0 until h).map { row -> VisibleTerrainCell(6, row, blocked = true, groundGid = 0) }
        store.accept(world, wallCells)
        val snap1 = store.snapshot(world)
        val t1 = t0.withUpdatedKnowledge(snap0, snap1, MovementType.LAND, emptyList())
        assertEquals(0, t1.clearanceRings(6, 5))
        assertEquals(1, t1.clearanceRings(5, 5))
        assertEquals(2, t1.clearanceRings(4, 5))
        assertFalse(t1.isCellConnected(2, 5, 9, 5))
        // Original immutable terrain snapshot must remain unaffected
        assertTrue(t0.isCellConnected(2, 5, 9, 5))
        assertEquals(TerrainClearanceField.MAX_CLEARANCE, t0.clearanceRings(5, 5))
    }

    @Test
    fun large_radius_edge_start_and_subdivided_hull_circle_edge_goal_are_not_falsely_rejected() {
        // Case 1: radius = 15.0 > tileWidth/2 (10.0), start legally placed at x=15.0 inside col=0
        val w = 12
        val h = 10
        val blocked = BooleanArray(w * h)
        // Small pillar forcing A* (no direct line of sight)
        blocked[5 * w + 4] = true
        val terrain = PlanningTerrain(w, h, 20, 20, blocked)
        val policy = ClearanceAStarPolicy.DEFAULT

        val edgeStartPath = assertNotNull(
            policy.findPath(
                terrain,
                start = Position(15.0, 5.5 * 20.0),
                target = Position(9.5 * 20.0, 5.5 * 20.0),
                radius = 15.0,
            ),
            "Legal off-center edge start with radius > tileWidth/2 must still find a path",
        )
        assertEquals(Position(9.5 * 20.0, 5.5 * 20.0), edgeStartPath.last())

        // Case 2: subdivided(4) terrain (tileWidth=5) + HullRoute.Circle(radius=6.0) with goal near edge
        val sub = terrain.subdivided(4)
        val subPath = assertNotNull(
            policy.findPath(
                sub,
                start = Position(8.0, 5.5 * 20.0),
                target = Position(232.0, 5.5 * 20.0),
                radius = 6.0,
                hull = HullRoute.Circle(6.0, simplify = true),
            ),
            "Subdivided terrain with HullRoute.Circle and near-edge start/target must remain reachable",
        )
        assertEquals(Position(232.0, 5.5 * 20.0), subPath.last())
    }

    @Test
    fun connected_components_reject_enclosed_island_in_zero_node_expansions() {
        val w = 60
        val h = 60
        val blocked = BooleanArray(w * h)
        for (x in 44..53) {
            blocked[44 * w + x] = true
            blocked[53 * w + x] = true
        }
        for (y in 44..53) {
            blocked[y * w + 44] = true
            blocked[y * w + 53] = true
        }
        val terrain = PlanningTerrain(w, h, 20, 20, blocked)
        assertTrue(terrain.isCellConnected(5, 5, 30, 30))
        assertFalse(terrain.isCellConnected(5, 5, 48, 48))
        assertTrue(terrain.isCellConnected(46, 46, 51, 51))

        val counters = PathSearchCounters()
        val policy = ClearanceAStarPolicy.DEFAULT
        val exact = policy.findPath(
            terrain,
            start = Position(5.5 * 20.0, 5.5 * 20.0),
            target = Position(48.5 * 20.0, 48.5 * 20.0),
            radius = 6.0,
            counters = counters,
        )
        assertNull(exact, "Enclosed pocket must be unreachable by exact search")
        assertEquals(0L, counters.expanded, "Connected-component check must reject with 0 node expansions")
        assertEquals(0L, counters.popped, "Connected-component check must reject with 0 heap pops")
        assertEquals(0L, counters.candidatesChecked, "No full-map clearance scan should occur on O(1) rejection")

        val nearest = policy.beginNearest(
            terrain,
            start = Position(5.5 * 20.0, 5.5 * 20.0),
            target = Position(48.5 * 20.0, 48.5 * 20.0),
            radius = 6.0,
        )
        while (!nearest.finished) nearest.advance(PathWorkBudget(Int.MAX_VALUE))
        val route = assertNotNull(nearest.path, "Nearest search must produce a route to outer wall edge")
        assertTrue(route.last().x < 44.0 * 20.0 || route.last().y < 44.0 * 20.0, "Route must stop outside enclosed box: ${route.last()}")
    }

    @Test
    fun primitive_frontier_rollback_and_cache_pooling_are_exact_and_leak_free() {
        val w = 36
        val h = 24
        val blocked = BooleanArray(w * h)
        for (y in 0..18) blocked[y * w + 10] = true
        for (y in 5 until h) blocked[y * w + 20] = true
        for (y in 0..18) blocked[y * w + 28] = true

        val terrain = PlanningTerrain(w, h, 20, 20, blocked)
        val start = Position(2.5 * 20.0, 3.5 * 20.0)
        val target = Position(33.5 * 20.0, 4.5 * 20.0)
        val policy = ClearanceAStarPolicy.DEFAULT

        val directCounters = PathSearchCounters()
        val directPath = assertNotNull(policy.findPath(terrain, start, target, 6.0, counters = directCounters))
        assertTrue(directCounters.expanded > 10L)
        assertTrue(directCounters.candidatesChecked <= directCounters.neighborsChecked + 1L)

        // Large 120x120 map short detour checks << 14,400 cells
        val bigW = 120
        val bigH = 120
        val bigBlocked = BooleanArray(bigW * bigH)
        bigBlocked[10 * bigW + 12] = true
        val bigTerrain = PlanningTerrain(bigW, bigH, 20, 20, bigBlocked)
        val bigCounters = PathSearchCounters()
        assertNotNull(policy.findPath(bigTerrain, Position(10.5 * 20, 10.5 * 20), Position(14.5 * 20, 10.5 * 20), 6.0, counters = bigCounters))
        assertTrue(bigCounters.candidatesChecked < 200L, "Short detour on 120x120 map must not scan 14,400 cells: ${bigCounters.candidatesChecked}")

        // Sliced run with PathClearanceCache + PathSearchRollback: every slice tests aborted fork then committed fork
        val cache = PathClearanceCache(reuseApproach = false)
        var work = policy.beginExact(terrain, start, target, 6.0, counters = PathSearchCounters())
        var slices = 0
        while (!work.finished) {
            val beforePopped = checkNotNull(work.counters).popped
            val beforeEnqueued = work.counters!!.enqueued
            val discarded = PathSearchRollback()
            work.fork(discarded).advance(PathWorkBudget(32), cache.fork())
            discarded.restore()
            assertEquals(beforePopped, work.counters!!.popped)
            assertEquals(beforeEnqueued, work.counters!!.enqueued)

            val committed = PathSearchRollback()
            work = work.fork(committed)
            work.advance(PathWorkBudget(32), cache)
            committed.commit()
            slices++
            assertTrue(slices < 2000)
        }
        assertEquals(directPath, work.path, "Sliced + rolled-back search must be bit-identical to direct search")
        assertEquals(directCounters.expanded, work.counters!!.expanded)
        assertEquals(directCounters.popped, work.counters!!.popped)
        // After commit of completed search, primitive frontier must be pooled for reuse
        assertEquals(1, cache.pooledFrontierCount, "Completed committed search must return PrimitiveGridFrontier to cache pool")

        // Second search using same cache must acquire the pooled frontier (pool drops to 0 during search, returns to 1 on commit)
        var second = policy.beginExact(terrain, start, target, 6.0)
        val rb1 = PathSearchRollback()
        second = second.fork(rb1)
        second.advance(PathWorkBudget(24), cache)
        assertEquals(0, cache.pooledFrontierCount, "In-flight search should check out the pooled frontier")
        // Aborting this slice must return the checked-out frontier back to the pool
        rb1.restore()
        assertEquals(1, cache.pooledFrontierCount, "Aborted slice must restore checked-out frontier to pool")

        // Run second search to completion and commit -> pool back to 1 and path matches directPath
        var secondRun = policy.beginExact(terrain, start, target, 6.0)
        while (!secondRun.finished) {
            val rb = PathSearchRollback()
            secondRun = secondRun.fork(rb)
            secondRun.advance(PathWorkBudget(64), cache)
            rb.commit()
        }
        assertEquals(directPath, secondRun.path)
        assertEquals(1, cache.pooledFrontierCount, "Second committed search must return reused frontier to pool")
    }

    @Test
    fun primitive_frontier_generation_reset_and_find_path_to_range_work_correctly() {
        val w = 20
        val h = 15
        val blocked = BooleanArray(w * h)
        for (y in 2..12) blocked[y * w + 10] = true
        val terrain = PlanningTerrain(w, h, 20, 20, blocked)
        val policy = ClearanceAStarPolicy.DEFAULT

        val route = assertNotNull(
            policy.findPath(
                terrain,
                start = Position(3.5 * 20.0, 7.5 * 20.0),
                target = Position(15.5 * 20.0, 7.5 * 20.0),
                radius = 6.0,
                targetRange = 50.0,
            ),
        )
        assertTrue(route.isNotEmpty())
        val dist = kotlin.math.hypot(route.last().x - 15.5 * 20.0, route.last().y - 7.5 * 20.0)
        assertTrue(dist < 50.0, "Final stance must be inside targetRange: $dist")

        val pf = PrimitiveGridFrontier(8, 8)
        pf.setRootWithStart(0, 5, 0, 0, null)
        assertTrue(pf.hasCost(0))
        assertEquals(0, pf.costOf(0))
        pf.resetForNextSearch()
        assertFalse(pf.hasCost(0))
        assertEquals(Int.MAX_VALUE, pf.costOf(0))
        assertTrue(pf.isEmpty())
    }
}
