package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.knowledge.VisibleTerrainCell
import com.rustedwarfare.reforge.core.navigation.ClearanceAStarPolicy
import com.rustedwarfare.reforge.core.navigation.ChunkedFlowFieldAdapter
import com.rustedwarfare.reforge.core.navigation.HullRoute
import com.rustedwarfare.reforge.core.navigation.PathClearanceCache
import com.rustedwarfare.reforge.core.navigation.PathSearchCounters
import com.rustedwarfare.reforge.core.navigation.PathWorkBudget
import com.rustedwarfare.reforge.core.navigation.PlanningSegmentClearance
import com.rustedwarfare.reforge.core.navigation.PlanningTerrain
import com.rustedwarfare.reforge.core.navigation.RectangularDeparture
import com.rustedwarfare.reforge.core.navigation.RouteOccupancy
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.navigation.WorldSpatialIndex
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.*

/**
 * External behavior & algorithmic contract tests for ENG-P020-003 (SPEC §4.3 / ADR-018):
 * 1. Zero-allocation `TerrainClearanceField` + `PrimitiveGridFrontier` corridor search, half-width
 *    shrunk portals (`r_pad = width/2 + eps_safe`), and single-pass O(K) Simple Stupid Funnel
 *    Algorithm (SSFA) across both WATER straits/archipelagos and LAND canyons/bridges — eliminating
 *    45°/90° grid staircases, staying near geodesic shortest length, maintaining bank clearance, and
 *    safely collapsing `< 2 * r_pad` bottlenecks to channel midpoints;
 * 2. `R_min` corner-arc filleting (`d_lead = R_min * tan(alpha / 2)`) coupled with remaining-arc
 *    `linearThrottle` so `canTurnInPlace == false` battleships and heavy land rigs round `180°`
 *    U-bays/canyons and continuous S-bends smoothly without dropping speed to `0` or bank-stalling;
 * 3. `PrimitiveGridFrontier` pooled fast-path reuse and latency superiority over legacy discrete
 *    pose search;
 * 4. Guardrail 3 (SPEC §4.3.3): 100%-known-enclosed island fog-over-sea `path-unreachable` guard
 *    (both single tank and 8-tank flow-field squad remain idle with zero coast rush when coast is
 *    100% explored, while marching North toward an unexplored coastline fog gap in the negative control).
 */
class FunnelFilletAndClosedIslandFogContractTest {

    @Test
    fun diagonal_ocean_and_archipelago_funnel_eliminates_staircases_preserves_clearance_and_collapses_narrow_pinch_safely() =
        WaterTestScene.withMap { shore ->
            for (medium in listOf(MovementType.WATER, MovementType.LAND)) {
                val liquid = medium == MovementType.WATER
                // 44x44 map (880x880) with two staggered 4x4 reef/cliff islands forcing an archipelago S-diagonal
                val map = customGridMap(shore, 44, 44) { c, r ->
                    val island1 = c in 14..17 && r in 12..15
                    val island2 = c in 25..28 && r in 26..29
                    if (island1 || island2) !liquid else liquid
                }
                val terrain = PlanningTerrain.fromNoFog(map, medium)
                val shape = MovementCollisionShape.Rectangle(length = 96.0, width = 20.0)
                val start = Position(100.0, 100.0)
                val target = Position(780.0, 780.0)
                val hull = RectangularDeparture(
                    shape = shape,
                    heading = 135.0,
                    reverse = false,
                    maneuver = false,
                    allowsFluidLever = liquid,
                    originStart = start,
                    canReverse = true,
                    canTurnInPlace = true,
                    minimumTurnRadius = 0.0,
                )
                val route = ClearanceAStarPolicy.DEFAULT.findPath(
                    map = terrain,
                    start = start,
                    target = target,
                    radius = 10.0,
                    hull = hull,
                )
                assertNotNull(route, "$medium archipelago funnel route must exist")
                assertTrue(
                    route.size <= 6,
                    "$medium funnel route must eliminate 45/90-deg grid staircases (got ${route.size} waypoints: $route)",
                )

                val fullPts = listOf(start) + route
                var totalLen = 0.0
                var axisAlignedShortSteps = 0
                for (i in 0 until fullPts.lastIndex) {
                    val a = fullPts[i]
                    val b = fullPts[i + 1]
                    val segLen = hypot(b.x - a.x, b.y - a.y)
                    totalLen += segLen
                    if (segLen in 1.0..22.0 && (abs(b.x - a.x) < 1e-4 || abs(b.y - a.y) < 1e-4)) {
                        axisAlignedShortSteps++
                    }
                    assertTrue(
                        PlanningSegmentClearance.allows(terrain, a, b, 9.85, 9.85),
                        "$medium funnel segment $a -> $b must preserve half-width reef/cliff clearance",
                    )
                }
                assertEquals(0, axisAlignedShortSteps, "$medium funnel route must contain zero 20px grid staircase steps")
                val straightGeodesic = hypot(target.x - start.x, target.y - start.y)
                assertTrue(
                    totalLen <= straightGeodesic * 1.06,
                    "$medium archipelago funnel length ($totalLen) must stay tight against geodesic ($straightGeodesic)",
                )
            }

            // Bottleneck narrower than `2 * r_pad`: 1-tile (`20 px`, y in [200, 220]) strait with `width = 18 px`
            // (`halfWidth = 9.0`, `r_pad = 10.6`, so `2 * r_pad = 21.2 > 20.0`) must safely collapse portal to y = 210.0!
            val pinchMap = customGridMap(shore, 24, 20) { c, r ->
                val wallAtPinch = c in 10..13 && r != 10
                !wallAtPinch
            }
            val pinchTerrain = PlanningTerrain.fromNoFog(pinchMap, MovementType.WATER)
            val slimHull = RectangularDeparture(
                shape = MovementCollisionShape.Rectangle(length = 64.0, width = 18.0),
                heading = 90.0,
                reverse = false,
                maneuver = false,
                allowsFluidLever = true,
                originStart = Position(80.0, 140.0),
                canReverse = true,
                canTurnInPlace = true,
            )
            val pinchRoute = ClearanceAStarPolicy.DEFAULT.findPath(
                map = pinchTerrain,
                start = Position(80.0, 140.0),
                target = Position(400.0, 280.0),
                radius = 9.0,
                hull = slimHull,
            )
            assertNotNull(pinchRoute, "Sub-2*r_pad bottleneck (width=18 in 20px channel) must degrade safely without NaN or inversion")
            assertTrue(pinchRoute.all { it.x.isFinite() && it.y.isFinite() })
            assertTrue(
                pinchRoute.any { abs(it.y - 210.0) <= 0.5 },
                "Collapsed bottleneck portal must pass cleanly through channel midpoint y=210.0 (route=$pinchRoute)",
            )

            // Asymmetric sub-2*r_pad bottleneck (`y in [200, 220]`, span=20, width=18 -> halfWidth=9.0, rPad=10.6):
            // North bank is a continuous straight wall (`r == 9` for `c in 9..14`, `padLow = rPad = 10.6`), while
            // South bank has a single 90-deg convex reef tooth (`c == 11, r == 11`, `padHigh = sqrt(2) * rPad = 14.99`).
            // Collapsed portal MUST clamp to `[209.0, 211.0]` and never dip to `208.28` inside North wall's hard margin!
            val asymPinchMap = customGridMap(shore, 24, 20) { c, r ->
                val northStraightWall = c in 9..14 && r == 9
                val southCornerTooth = c == 11 && r == 11
                !(northStraightWall || southCornerTooth)
            }
            val asymTerrain = PlanningTerrain.fromNoFog(asymPinchMap, MovementType.WATER)
            val asymStart = Position(120.0, 210.0)
            val asymGoal = Position(360.0, 210.0)
            for (asymHull in listOf<HullRoute>(
                slimHull.copy(originStart = asymStart, canTurnInPlace = false, minimumTurnRadius = 38.0),
                HullRoute.Circle(radius = 9.0, boundaryRadius = 9.0, simplify = true, canTurnInPlace = false, minimumTurnRadius = 38.0),
            )) {
                val asymRoute = ClearanceAStarPolicy.DEFAULT.findPath(
                    map = asymTerrain,
                    start = asymStart,
                    target = asymGoal,
                    radius = 9.0,
                    hull = asymHull,
                )
                assertNotNull(asymRoute, "Asymmetric straight-vs-90deg-corner 20px bottleneck must succeed for $asymHull")
                val asymChain = listOf(asymStart) + asymRoute
                for (i in 0 until asymChain.lastIndex) {
                    assertTrue(
                        PlanningSegmentClearance.allows(asymTerrain, asymChain[i], asymChain[i + 1], 8.85, 8.85),
                        "Asymmetric bottleneck segment ${asymChain[i]} -> ${asymChain[i + 1]} must clear North straight wall for $asymHull",
                    )
                }
            }
        }

    @Test
    fun battleship_and_heavy_land_rig_round_180_deg_u_bend_and_s_curve_without_stopping_or_bank_stall() =
        WaterTestScene.withMap { shore ->
            for (medium in listOf(MovementType.WATER, MovementType.LAND)) {
                val liquid = medium == MovementType.WATER
                // 40x36 map (800x720) with a central peninsula (`c in 17..22, r in 0..22`) creating a 180-deg U-bend
                val uMap = customGridMap(shore, 40, 36) { c, r ->
                    val peninsula = c in 17..22 && r in 0..22
                    if (peninsula) !liquid else liquid
                }
                val def = slenderVehicleDef("slender-u-${medium.name.lowercase()}", medium)
                val start = Position(200.0, 160.0)
                val target = Position(600.0, 160.0)
                val base = WaterTestScene.scenario(uMap, medium, start)
                val scenario = base.copy(
                    unitDefinitions = mapOf(def.id to def),
                    units = listOf(UnitSpawn("u1", "p1", def.id, start, heading = 180.0)),
                )
                val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
                try {
                    assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("u-turn-180", "p1", "u1", target, ctx.world)))
                    var arrived = false
                    var cruised = false
                    var minCruisingSpeedMidBend = Double.POSITIVE_INFINITY
                    for (tick in 0L..1200L) {
                        val obs = ctx.advance(Step(tick, 1.0, "sim-tick"))
                        val u = obs.units.single()
                        if (u.speed >= def.movement.moveSpeed * 0.7) cruised = true
                        val distToTarget = hypot(u.position.x - target.x, u.position.y - target.y)
                        if (cruised && distToTarget > 180.0) {
                            minCruisingSpeedMidBend = minOf(minCruisingSpeedMidBend, u.speed)
                        }
                        if (Event("movement-arrived", "u1") in obs.events) {
                            arrived = true
                            break
                        }
                    }
                    assertTrue(arrived, "$medium slender unit must smoothly complete 180-deg U-bay/canyon voyage")
                    assertTrue(
                        minCruisingSpeedMidBend >= def.movement.moveSpeed * 0.35,
                        "$medium slender unit must NOT drop speed to 0 while rounding 180-deg U-bend (minMidBendSpeed=$minCruisingSpeedMidBend)",
                    )
                } finally {
                    ctx.close()
                }

                // Continuous S-bend channel test
                val sMap = customGridMap(shore, 44, 36) { c, r ->
                    val barrier1 = c in 13..15 && r in 0..21
                    val barrier2 = c in 27..29 && r in 14..35
                    if (barrier1 || barrier2) !liquid else liquid
                }
                val sStart = Position(120.0, 200.0)
                val sTarget = Position(740.0, 520.0)
                val sBase = WaterTestScene.scenario(sMap, medium, sStart)
                val sScenario = sBase.copy(
                    unitDefinitions = mapOf(def.id to def),
                    units = listOf(UnitSpawn("u1", "p1", def.id, sStart, heading = 140.0)),
                )
                val sCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(sScenario)).context
                try {
                    assertIs<ActionResult.Accepted>(sCtx.submit(MoveAction("s-bend", "p1", "u1", sTarget, sCtx.world)))
                    var arrived = false
                    var cruised = false
                    var minSCruiseSpeed = Double.POSITIVE_INFINITY
                    for (tick in 0L..1500L) {
                        val obs = sCtx.advance(Step(tick, 1.0, "sim-tick"))
                        val u = obs.units.single()
                        if (u.speed >= def.movement.moveSpeed * 0.7) cruised = true
                        val distToTarget = hypot(u.position.x - sTarget.x, u.position.y - sTarget.y)
                        if (cruised && distToTarget > 180.0) {
                            minSCruiseSpeed = minOf(minSCruiseSpeed, u.speed)
                        }
                        if (Event("movement-arrived", "u1") in obs.events) {
                            arrived = true
                            break
                        }
                    }
                    assertTrue(arrived, "$medium slender unit must smoothly complete continuous S-bend channel")
                    assertTrue(
                        minSCruiseSpeed >= def.movement.moveSpeed * 0.30,
                        "$medium slender unit must maintain continuous forward speed through S-bend (minSCruiseSpeed=$minSCruiseSpeed)",
                    )
                } finally {
                    sCtx.close()
                }
            }
        }

    @Test
    fun primitive_grid_frontier_corridor_search_reuses_pooled_buffers_and_outperforms_discrete_pose_search() =
        WaterTestScene.withMap { shore ->
            val map = customGridMap(shore, 56, 56) { c, r ->
                val reef1 = c in 16..20 && r in 10..34
                val reef2 = c in 34..38 && r in 22..46
                !(reef1 || reef2)
            }
            val terrain = PlanningTerrain.fromNoFog(map, MovementType.WATER)
            val start = Position(120.0, 240.0)
            val target = Position(980.0, 840.0)
            val hull = RectangularDeparture(
                shape = MovementCollisionShape.Rectangle(length = 102.0, width = 20.0),
                heading = 90.0,
                reverse = false,
                maneuver = false,
                allowsFluidLever = true,
                originStart = start,
                canReverse = true,
                canTurnInPlace = false,
                minimumTurnRadius = UnitLocomotion.minimumTurnRadius(1.4, 1.25),
            )
            val cache = PathClearanceCache(reuseApproach = false)
            assertEquals(0, cache.pooledFrontierCount)

            // Warmup & verify PrimitiveGridFrontier pool reuse across repeated corridor queries
            repeat(6) {
                val search = ClearanceAStarPolicy.DEFAULT.beginExact(terrain, start, target, 10.0, hull)
                while (!search.finished) search.advance(PathWorkBudget(Int.MAX_VALUE), cache)
                assertNotNull(search.path)
            }
            assertEquals(1, cache.pooledFrontierCount, "Completed corridor search must return PrimitiveGridFrontier to pool with zero new frontier allocation")

            val iterations = 25
            val funnelCounters = PathSearchCounters()
            val t0 = System.nanoTime()
            repeat(iterations) {
                val search = ClearanceAStarPolicy.DEFAULT.beginExact(
                    terrain, start, target, 10.0, hull, counters = if (it == 0) funnelCounters else null,
                )
                while (!search.finished) search.advance(PathWorkBudget(Int.MAX_VALUE), cache)
                assertNotNull(search.path)
            }
            val funnelAvgMicros = (System.nanoTime() - t0) / 1000.0 / iterations

            // Compare against discrete pose `Frontier` (`occupancy != null` forces discrete `Frontier` pose search)
            val dummyOccupancy = RouteOccupancy { _, _, _, _ -> true }
            val discreteCache = PathClearanceCache(reuseApproach = false)
            repeat(3) {
                val s = ClearanceAStarPolicy.DEFAULT.beginExact(terrain, start, target, 10.0, hull.copy(canTurnInPlace = true), dummyOccupancy)
                while (!s.finished) s.advance(PathWorkBudget(Int.MAX_VALUE), discreteCache)
            }
            val discreteCounters = PathSearchCounters()
            val d0 = System.nanoTime()
            repeat(iterations) {
                val s = ClearanceAStarPolicy.DEFAULT.beginExact(
                    terrain, start, target, 10.0, hull.copy(canTurnInPlace = true), dummyOccupancy,
                    counters = if (it == 0) discreteCounters else null,
                )
                while (!s.finished) s.advance(PathWorkBudget(Int.MAX_VALUE), discreteCache)
                assertNotNull(s.path)
            }
            val discreteAvgMicros = (System.nanoTime() - d0) / 1000.0 / iterations
            assertTrue(
                funnelCounters.enqueued < discreteCounters.enqueued,
                "4-connected corridor search enqueued (${funnelCounters.enqueued}) must beat 8-neighbor pose Frontier (${discreteCounters.enqueued})",
            )
            assertTrue(
                funnelAvgMicros < discreteAvgMicros,
                "PrimitiveGridFrontier + PaddedPortalFunnel (${funnelAvgMicros}us) must be faster than discrete pose Frontier (${discreteAvgMicros}us)",
            )
        }

    @Test
    fun closed_known_island_rejects_cross_sea_black_fog_orders_while_unexplored_north_gap_explores_normally() =
        WaterTestScene.withMap { shore ->
            // 32x32 map (640x640):
            // Western land island at `c in 3..11, r in 8..24`, surrounded by ocean everywhere else,
            // plus an eastern land island in unexplored black fog at `c in 24..29, r in 10..22`.
            val closedIslandMap = customGridMap(shore, 32, 32) { c, r ->
                val westIsland = c in 3..11 && r in 8..24
                val eastIsland = c in 24..29 && r in 10..22
                !(westIsland || eastIsland)
            }

            val tankDef = landScoutTankDef("island-tank", sightTiles = 5)
            val fogTarget = Position(540.0, 320.0) // Deep in unexplored eastern black fog (`col = 27, row = 16`)
            val fogRules = KnowledgeRules(
                retention = TerrainRetention.MEMORY,
                pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                shareAlliedVision = false,
            )

            // Case 1 (Positive — 100% explored coastline): reveal the entire western island (`c in 3..11, r in 8..24`)
            // plus its enclosing coastal water ring (`c in 1..13, r in 6..26`), while `col >= 14` remains black fog.
            val closedSpawns = buildList {
                add(UnitSpawn("t1", "p1", tankDef.id, Position(140.0, 320.0), heading = 0.0))
                val groupCoords = listOf(
                    Position(90.0, 220.0), Position(140.0, 220.0), Position(190.0, 220.0),
                    Position(90.0, 320.0), Position(190.0, 320.0),
                    Position(90.0, 420.0), Position(140.0, 420.0), Position(190.0, 420.0),
                )
                groupCoords.forEachIndexed { idx, pos ->
                    add(UnitSpawn("s${idx + 1}", "p1", tankDef.id, pos, heading = 0.0))
                }
            }
            val baseClosed = WaterTestScene.scenario(closedIslandMap, MovementType.LAND, Position(140.0, 320.0))
            val closedScenario = baseClosed.copy(
                unitDefinitions = mapOf(tankDef.id to tankDef),
                units = closedSpawns,
            )
            val closedVisible = buildList {
                for (r in 6..26) {
                    for (c in 1..13) {
                        val idx = r * closedIslandMap.widthTiles + c
                        add(
                            VisibleTerrainCell(
                                column = c,
                                row = r,
                                blocked = closedIslandMap.blocking.isBlocked(c, r),
                                groundGid = closedIslandMap.groundGids[idx],
                            ),
                        )
                    }
                }
            }
            val closedCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(closedScenario)).context
            try {
                closedCtx.enableKnowledge(closedCtx.world, fogRules)
                closedCtx.acceptVisibleTerrain(closedCtx.world, "p1", closedVisible)

                val authTerrain = closedCtx.planningTerrainFor(closedCtx.units.getValue("t1"), closedIslandMap)
                assertTrue(authTerrain.isUnknownCell(27, 16), "Eastern target must remain in unexplored black fog")
                assertTrue(
                    authTerrain.isClosedKnownIslandToFogTarget(7, 16, 27, 16),
                    "100% explored island must report closed-known-island-to-fog-target = true",
                )

                // 1a. Single-tank order across sea into black fog -> immediate `path-unreachable`, zero movement
                val t1Start = closedCtx.observe().units.first { it.unitId == "t1" }.position
                assertIs<ActionResult.Accepted>(closedCtx.submit(MoveAction("solo-fog", "p1", "t1", fogTarget, closedCtx.world)))
                var sawSoloUnreachable = false
                for (tick in 0L..8L) {
                    val obs = closedCtx.advance(Step(tick, 1.0, "sim-tick"))
                    if (Event("path-unreachable", "t1") in obs.events) sawSoloUnreachable = true
                    val t1Now = obs.units.first { it.unitId == "t1" }
                    assertEquals(t1Start.x, t1Now.position.x, 1e-9, "Solo tank must never blind-rush toward explored coast")
                    assertEquals(t1Start.y, t1Now.position.y, 1e-9, "Solo tank must remain stationary on closed island")
                }
                assertTrue(sawSoloUnreachable, "Solo tank must emit path-unreachable when clicking black fog from closed island")

                // 1b. 8-tank group order (flow-field eligible) across sea into black fog -> `path-unreachable`, zero coast rush
                val groupIds = (1..8).map { "s$it" }
                val groupStarts = closedCtx.observe().units.filter { it.unitId in groupIds }.associate { it.unitId to it.position }
                val groupPlan = assertNotNull(closedCtx.requestGroupMove("p1", groupIds, fogTarget))
                for (id in groupIds) {
                    assertIs<ActionResult.Accepted>(
                        closedCtx.submitGroupMove(MoveAction("grp-$id", "p1", id, fogTarget, closedCtx.world), groupPlan),
                    )
                }
                val unreachableMembers = HashSet<String>()
                for (tick in 9L..21L) {
                    val obs = closedCtx.advance(Step(tick, 1.0, "sim-tick"))
                    for (id in groupIds) {
                        if (Event("path-unreachable", id) in obs.events) {
                            unreachableMembers += id
                        }
                        val cur = obs.units.first { it.unitId == id }
                        val orig = groupStarts.getValue(id)
                        assertEquals(orig.x, cur.position.x, 1e-9, "Group tank $id must not rush coast on closed island")
                        assertEquals(orig.y, cur.position.y, 1e-9, "Group tank $id must not rush coast on closed island")
                    }
                }
                assertEquals(groupIds.toSet(), unreachableMembers, "All 8 group tanks must reject closed-island fog click as path-unreachable")
            } finally {
                closedCtx.close()
            }

            // Case 2 (Negative — Northern coastline has an unexplored 2-tile black-fog gap at `c in 6..7, r <= 9`!):
            val openNorthSpawns = listOf(
                UnitSpawn("explorer", "p1", tankDef.id, Position(140.0, 380.0), heading = 0.0),
            )
            val openNorthScenario = baseClosed.copy(
                unitDefinitions = mapOf(tankDef.id to tankDef),
                units = openNorthSpawns,
            )
            val openNorthVisible = closedVisible.filterNot { cell -> cell.column in 6..7 && cell.row <= 9 }
            val openCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(openNorthScenario)).context
            try {
                openCtx.enableKnowledge(openCtx.world, fogRules)
                openCtx.acceptVisibleTerrain(openCtx.world, "p1", openNorthVisible)

                val openTerrain = openCtx.planningTerrainFor(openCtx.units.getValue("explorer"), closedIslandMap)
                assertFalse(
                    openTerrain.isClosedKnownIslandToFogTarget(7, 19, 27, 16),
                    "Island with unexplored northern coastline fog gap must NOT be treated as closed",
                )
                assertIs<ActionResult.Accepted>(
                    openCtx.submit(MoveAction("explore-north-gap", "p1", "explorer", fogTarget, openCtx.world)),
                )
                var sawUnreachableEarly = false
                for (tick in 0L..90L) {
                    val obs = openCtx.advance(Step(tick, 1.0, "sim-tick"))
                    if (Event("path-unreachable", "explorer") in obs.events && tick < 30L) {
                        sawUnreachableEarly = true
                    }
                }
                assertFalse(sawUnreachableEarly, "Explorer must not reject fog target while northern fog gap remains unexplored")
                val explorerAfter = openCtx.observe().units.first { it.unitId == "explorer" }
                assertTrue(
                    explorerAfter.position.y < 320.0,
                    "Explorer must march North along land toward the unexplored northern fog gap (got ${explorerAfter.position})",
                )
            } finally {
                openCtx.close()
            }

            // Case 3 (Dynamic flat-land fog reveal & shadow flow-field closure — R01 Blocking-1 & Blocking-3):
            // 3a. Revealing passable land tiles (`unknown -> known`, `blocked == false` unchanged) MUST preserve
            //     `PlanningTerrain` reference identity (`===`) while updating `isUnknownCell` / `isClosedKnownIslandToFogTarget`.
            val dynCtx = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(
                    baseClosed.copy(
                        unitDefinitions = mapOf(tankDef.id to tankDef),
                        units = (1..8).map { idx ->
                            UnitSpawn("d$idx", "p1", tankDef.id, Position(80.0 + (idx % 4) * 28.0, 340.0 + (idx / 4) * 28.0), heading = 0.0)
                        },
                    ),
                ),
            ).context
            try {
                dynCtx.enableKnowledge(dynCtx.world, fogRules)
                // Leave 1 interior land cell `(7, 12)` (`blocked = false`) AND 2 northern coastal water cells `(6..7, 7)` unrevealed
                val partialVisible = closedVisible.filterNot { c ->
                    (c.column == 7 && c.row == 12) || (c.column in 6..7 && c.row <= 7)
                }
                dynCtx.acceptVisibleTerrain(dynCtx.world, "p1", partialVisible)
                val terrainBeforeFlatReveal = dynCtx.planningTerrainFor(dynCtx.units.getValue("d1"), closedIslandMap)
                assertTrue(terrainBeforeFlatReveal.isUnknownCell(7, 12))
                assertFalse(terrainBeforeFlatReveal.isClosedKnownIslandToFogTarget(7, 16, 27, 16))

                // Reveal ONLY passable land cell `(7, 12)` (`blocked == false`): `PlanningTerrain` instance MUST stay `===`!
                val afterFlatVisible = partialVisible + VisibleTerrainCell(
                    column = 7,
                    row = 12,
                    blocked = false,
                    groundGid = closedIslandMap.groundGids[12 * closedIslandMap.widthTiles + 7],
                )
                dynCtx.acceptVisibleTerrain(dynCtx.world, "p1", afterFlatVisible)
                val terrainAfterFlatReveal = dynCtx.planningTerrainFor(dynCtx.units.getValue("d1"), closedIslandMap)
                assertSame(
                    terrainBeforeFlatReveal,
                    terrainAfterFlatReveal,
                    "Passable-land fog reveal must keep PlanningTerrain reference identity (===) so cross-step searches never livelock",
                )
                assertFalse(terrainAfterFlatReveal.isUnknownCell(7, 12))

                // 3b. Direct `Blocking-3` shadow rebuild check (`srcComp != 0`, `intoShadow = true` -> `resolveSeedCell == null`):
                //     Keep the enclosing outer water ring `r == 6..7` known-blocked (`unitComp != goalComp -> srcComp != 0`),
                //     while leaving coastal cove `(6, 8)` unexplored fog (`unknown = true`). Build the fallback flow field,
                //     then reveal `(6, 8)` as blocked water so `srcComp` becomes 100% closed!
                val coveUnexploredVisible = closedVisible.filterNot { c -> c.column == 6 && c.row == 8 }
                val coveStore = com.rustedwarfare.reforge.core.knowledge.PlayerTerrainKnowledge.create(
                    dynCtx.world, "p1-cove", closedIslandMap.widthTiles, closedIslandMap.heightTiles, fogRules,
                )
                try {
                    coveStore.accept(dynCtx.world, coveUnexploredVisible)
                    val snapOpenCove = coveStore.snapshot(dynCtx.world)
                    val coveOpenTerrain = PlanningTerrain.fromKnowledge(
                        snapOpenCove, closedIslandMap.tileWidth, closedIslandMap.tileHeight, MovementType.LAND, closedIslandMap.tileSets,
                    )
                    val adapter = ChunkedFlowFieldAdapter()
                    val srcComp = adapter.resolveSourceComponent(coveOpenTerrain, 9.0, 27, 16, 7, 17)
                    assertTrue(srcComp != 0, "Island separated by known outer water ring must resolve non-zero srcComp")
                    val dynField = adapter.ensureFieldForGroup("p1", MovementType.LAND, 9.0, 9.0, coveOpenTerrain, fogTarget, 0L, srcComp)
                    adapter.advanceP1Budget(emptyList(), WorldSpatialIndex(), { _, _ -> coveOpenTerrain }, 1L, 10_000)
                    assertTrue(dynField.liveValid && dynField.completed)
                    assertTrue(dynField.cost[17 * closedIslandMap.widthTiles + 7] < ChunkedFlowFieldAdapter.INF_COST_F)

                    // Reveal `(6, 8)` as blocked water -> `srcComp` has zero unknown cells left!
                    coveStore.accept(
                        dynCtx.world,
                        coveUnexploredVisible + VisibleTerrainCell(6, 8, blocked = true, groundGid = closedIslandMap.groundGids[0]),
                    )
                    val coveClosedTerrain = coveOpenTerrain.withUpdatedKnowledge(
                        snapOpenCove, coveStore.snapshot(dynCtx.world), MovementType.LAND, closedIslandMap.tileSets,
                    )
                    adapter.markChangedTerrainDirty(dynField, coveClosedTerrain)
                    assertFalse(dynField.shadowActive, "Unseedable shadow rebuild must commitShadowSwap immediately without zombie shadowActive")
                    assertTrue(dynField.completed && dynField.liveValid)
                    assertEquals(
                        ChunkedFlowFieldAdapter.INF_COST_F,
                        dynField.cost[17 * closedIslandMap.widthTiles + 7],
                        "Swapped closed-island field must clear stale finite costs to INF_COST_F",
                    )
                } finally {
                    coveStore.close()
                }

                // 3c. Live 8-tank group order while northern gap `(6..7, r <= 7)` is open, followed by revealing
                //     the northern water barrier -> active 8-tank group halts and emits `path-unreachable`!
                val dynIds = (1..8).map { "d$it" }
                val dynPlan = assertNotNull(dynCtx.requestGroupMove("p1", dynIds, fogTarget))
                for (id in dynIds) {
                    assertIs<ActionResult.Accepted>(
                        dynCtx.submitGroupMove(MoveAction("dyn-$id", "p1", id, fogTarget, dynCtx.world), dynPlan),
                    )
                }
                dynCtx.advance(Step(0L, 1.0, "sim-tick"))
                dynCtx.advance(Step(1L, 1.0, "sim-tick"))

                dynCtx.acceptVisibleTerrain(dynCtx.world, "p1", closedVisible)
                val closedNowTerrain = dynCtx.planningTerrainFor(dynCtx.units.getValue("d1"), closedIslandMap)
                assertTrue(closedNowTerrain.isClosedKnownIslandToFogTarget(7, 17, 27, 16))

                val haltedUnreachable = HashSet<String>()
                for (tick in 2L..12L) {
                    val obs = dynCtx.advance(Step(tick, 1.0, "sim-tick"))
                    for (id in dynIds) {
                        if (Event("path-unreachable", id) in obs.events) haltedUnreachable += id
                    }
                }
                assertEquals(dynIds.toSet(), haltedUnreachable, "Active 8-tank group must halt with path-unreachable once last coast gap closes")
                for (u in dynCtx.observe().units) {
                    assertEquals(0.0, u.speed, 1e-9, "Unit ${u.unitId} must stop after dynamic island closure")
                }
            } finally {
                dynCtx.close()
            }
        }

    private fun customGridMap(
        shore: MapDefinition,
        width: Int,
        height: Int,
        isLiquidAt: (col: Int, row: Int) -> Boolean,
    ): MapDefinition {
        val liquidGid = shore.groundGids[shore.widthTiles - 1]
        val landGid = shore.groundGids.first()
        val gids = IntArray(width * height) { idx ->
            if (isLiquidAt(idx % width, idx / width)) liquidGid else landGid
        }
        val landBlocked = BlockingGrid(
            width,
            height,
            BooleanArray(width * height) { idx -> isLiquidAt(idx % width, idx / width) },
        )
        return MapDefinition(width, height, 20, 20, shore.tileSets, gids, landBlocked)
    }

    private fun slenderVehicleDef(id: String, medium: MovementType): UnitDefinition {
        val base = WaterTestScene.unit(medium)
        return UnitDefinition(
            id = id,
            className = base.className,
            radius = 24.0,
            displayRadius = 24.0,
            totalFrames = 1,
            imagePath = base.imagePath,
            imageScale = 1.0,
            movement = MovementProfile(
                type = medium,
                moveSpeed = 1.6,
                moveAccelerationSpeed = 0.04,
                moveDecelerationSpeed = 0.04,
                maxTurnSpeed = 1.6,
                turnAcceleration = 0.12,
                slidingMode = false,
                ignoringBody = false,
                reverseSpeedPercentage = 0.55,
                canTurnInPlace = false,
                linearThrottle = true,
            ),
            retainedUnconsumed = emptySet(),
            durability = DurabilityProfile(1200.0, null),
            movementCollision = MovementCollisionShape.Capsule(92.0, 20.0),
            mass = 6000.0,
        )
    }

    private fun landScoutTankDef(id: String, sightTiles: Int): UnitDefinition {
        val base = WaterTestScene.unit(MovementType.LAND)
        return UnitDefinition(
            id = id,
            className = base.className,
            radius = 9.0,
            displayRadius = 9.0,
            totalFrames = 1,
            imagePath = base.imagePath,
            imageScale = 1.0,
            movement = MovementProfile(
                type = MovementType.LAND,
                moveSpeed = 1.5,
                moveAccelerationSpeed = 0.08,
                moveDecelerationSpeed = 0.10,
                maxTurnSpeed = 4.5,
                turnAcceleration = 0.5,
                slidingMode = false,
                ignoringBody = false,
                reverseSpeedPercentage = 0.0,
            ),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = sightTiles,
            durability = DurabilityProfile(300.0, null),
            movementCollision = MovementCollisionShape.Circle(9.0),
            mass = 900.0,
        )
    }
}
