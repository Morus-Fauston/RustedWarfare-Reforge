package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.navigation.PaddedPortalFunnel
import com.rustedwarfare.reforge.core.navigation.PlanningTerrain
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Targeted regression suite for `ENG-P025-003` / `SPEC §2.3`:
 * heavy `!canTurnInPlace` capsule units (`heavyTank`, `c_mammothTank`, `c_experimentalTank`)
 * navigating staggered building diagonal gaps, wide passages, sealed gaps, dynamic construction
 * pinches, and non-zero-width waypoint handoffs without cutting corners or wedging.
 */
class EngP025003HeavyCapsuleNarrowGapTest {

    private val coreUnits: Map<String, UnitDefinition> by lazy {
        when (val loaded = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> loaded.value.units
            is ContentResult.Failure -> error("Failed to load built-in reforge:core: ${loaded.error}")
        }
    }

    private fun buildPlainMap(
        w: Int,
        h: Int,
        blockedCells: Set<Pair<Int, Int>> = emptySet(),
    ): MapDefinition {
        val count = w * h
        val landBlocked = BooleanArray(count) { idx -> ((idx % w) to (idx / w)) in blockedCells }
        val waterBlocked = BooleanArray(count) { true }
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

    private fun initScenario(
        id: String,
        map: MapDefinition,
        units: List<UnitSpawn>,
    ): SimulationContext {
        val players = listOf(Player("p1", PlayerControl.LOCAL, "t1"))
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = id,
            map = map,
            unitDefinitions = coreUnits,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.ORIGINAL_COMPATIBILITY, shareAlliedVision = true),
            combatContract = CombatContract(202603, -1, objIds, (units.size + 20).toLong()),
            economyContract = EconomyContract(mapOf("p1" to 20_000L)),
            matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX, 1.0f),
        )
        val init = SimulationContext.initialize(scenario)
        assertTrue(init is InitResult.Accepted, "Init failed for $id: $init")
        return init.context
    }

    @Test
    fun `allowsCorridorCell rejects diagonal staggered building pinches while permitting wide corridors`() {
        // 1x1 diagonal gap: NW building (8..9, 8..9), SE building (11..12, 11..12); gap at (10,10) is sqrt(2)*20 = 28.28px
        val blocked1x1 = buildSet {
            for (r in 8..9) for (c in 8..9) add(c to r)
            for (r in 11..12) for (c in 11..12) add(c to r)
        }
        val map1x1 = buildPlainMap(24, 24, blocked1x1)
        val terrain1x1 = PlanningTerrain.fromNoFog(map1x1, MovementType.LAND)

        // heavyTank (halfWidth = 13.0 -> diagReq = 29.2 > 28.28), c_mammothTank (18.0 -> 39.2), c_experimentalTank (23.0 -> 49.2)
        assertFalse(
            PaddedPortalFunnel.allowsCorridorCell(terrain1x1, 10, 10, halfWidth = 13.0, preferWideCorridor = false),
            "1x1 diagonal pinch (28.28px) must reject heavyTank (padded width 29.2px)",
        )
        assertFalse(
            PaddedPortalFunnel.allowsCorridorCell(terrain1x1, 10, 10, halfWidth = 18.0, preferWideCorridor = false),
            "1x1 diagonal pinch (28.28px) must reject c_mammothTank (width 36px)",
        )
        assertFalse(
            PaddedPortalFunnel.allowsCorridorCell(terrain1x1, 10, 10, halfWidth = 23.0, preferWideCorridor = false),
            "1x1 diagonal pinch (28.28px) must reject c_experimentalTank (width 46px)",
        )
        // Open space well outside the buildings must remain allowed
        assertTrue(
            PaddedPortalFunnel.allowsCorridorCell(terrain1x1, 4, 10, halfWidth = 23.0, preferWideCorridor = false),
            "Open plain must allow c_experimentalTank",
        )

        // 2x1 diagonal gap: NW (8..9, 8..9), SE (12..13, 11..12); corner-to-corner distance = hypot(40, 20) = 44.72px
        val blocked2x1 = buildSet {
            for (r in 8..9) for (c in 8..9) add(c to r)
            for (r in 11..12) for (c in 12..13) add(c to r)
        }
        val map2x1 = buildPlainMap(24, 24, blocked2x1)
        val terrain2x1 = PlanningTerrain.fromNoFog(map2x1, MovementType.LAND)
        assertFalse(
            PaddedPortalFunnel.allowsCorridorCell(terrain2x1, 10, 10, halfWidth = 23.0, preferWideCorridor = false),
            "2x1 diagonal pinch (44.72px) must reject c_experimentalTank (width 46px)",
        )
        assertTrue(
            PaddedPortalFunnel.allowsCorridorCell(terrain2x1, 10, 10, halfWidth = 13.0, preferWideCorridor = false),
            "2x1 diagonal gap (44.72px) remains wide enough for heavyTank (width 26px)",
        )

        // 2-tile-wide (40px) 90° L-bend: horizontal cols 0..11 rows 10..11, vertical cols 10..11 rows 10..20
        // Outer walls: north row 9 and east col 12; inner corner: cols <= 9 && rows >= 12.
        val blockedLBend = buildSet {
            for (r in 0..23) for (c in 0..23) {
                val inHoriz = c in 0..11 && r in 10..11
                val inVert = c in 10..11 && r in 10..20
                if (!inHoriz && !inVert) add(c to r)
            }
        }
        val mapLBend = buildPlainMap(24, 24, blockedLBend)
        val terrainLBend = PlanningTerrain.fromNoFog(mapLBend, MovementType.LAND)
        for ((c, r) in listOf(10 to 10, 10 to 11, 11 to 11)) {
            assertTrue(
                PaddedPortalFunnel.allowsCorridorCell(terrainLBend, c, r, halfWidth = 13.0, preferWideCorridor = false),
                "2-tile 90° L-bend cell ($c,$r) must remain passable for heavyTank (width 26px)",
            )
            assertTrue(
                PaddedPortalFunnel.allowsCorridorCell(terrainLBend, c, r, halfWidth = 18.0, preferWideCorridor = false),
                "2-tile 90° L-bend cell ($c,$r) must remain passable for c_mammothTank (width 36px)",
            )
            assertTrue(
                PaddedPortalFunnel.allowsCorridorCell(terrainLBend, c, r, halfWidth = 10.0, preferWideCorridor = false),
                "2-tile 90° L-bend cell ($c,$r) must remain passable for 20px-wide battleship",
            )
        }

        // 1-tile-wide (20px) straight horizontal canal (row 10 open, rows 9 & 11 blocked) must allow 20px-wide ship
        val blockedCanal = buildSet {
            for (c in 0..23) {
                add(c to 9)
                add(c to 11)
            }
        }
        val mapCanal = buildPlainMap(24, 24, blockedCanal)
        val terrainCanal = PlanningTerrain.fromNoFog(mapCanal, MovementType.LAND)
        assertTrue(
            PaddedPortalFunnel.allowsCorridorCell(terrainCanal, 10, 10, halfWidth = 10.0, preferWideCorridor = false),
            "1-tile 20px straight canal must not be falsely rejected by diagonal pinch check for width=20px ship",
        )
    }

    @Test
    fun `heavyTank mammothTank and experimentalTank detour cleanly around staggered building diagonal gap without wedging`() {
        // Real buildings placed on an open plain creating a staggered diagonal gap right on the direct line
        // between start (120, 220) and goal (540, 320):
        // - Upper-left landFactory around (14, 11) and lower-right turret/fabricator staggered diagonally with 1-tile diagonal gap.
        for (unitType in listOf("heavyTank", "c_mammothTank", "c_experimentalTank")) {
            val map = buildPlainMap(36, 28)
            val units = listOf(
                UnitSpawn("tank", "p1", unitType, Position(120.0, 270.0), 90.0),
                // Exact 1x1 staggered diagonal gap at (15, 13) [x=300..320, y=260..280] (28.28px):
                // - c_turret_t1 (2x2 footprint 0,0,1,1) at (280, 240) occupies cols 13..14, rows 11..12
                // - fabricatorT1 (3x3 footprint -1,-1,1,1) at (350, 310) occupies cols 16..18, rows 14..16
                UnitSpawn("b_nw", "p1", "c_turret_t1", Position(280.0, 240.0), 0.0),
                UnitSpawn("b_se", "p1", "fabricatorT1", Position(350.0, 310.0), 0.0),
            )
            val ctx = initScenario("eng-p025-003-detour-$unitType", map, units)
            try {
                val goal = Position(540.0, 270.0)
                val res = ctx.submit(MoveAction("m-$unitType", "p1", "tank", goal, ctx.world))
                assertTrue(res is ActionResult.Accepted, "$unitType move order must be accepted: $res")

                var reached = false
                var maxStalledTicks = 0L
                var curStallStreak = 0L
                var prevPos = Position(120.0, 270.0)
                for (step in 0L until 3_200L) {
                    ctx.advance(Step(step, 1.0, "sim-tick"))
                    val u = ctx.observe().units.first { it.unitId == "tank" }
                    // Verify planned path never threads straight through the impossible diagonal pinch center (310, 270)
                    if (u.pathPoints.isNotEmpty()) {
                        for (pt in u.pathPoints) {
                            val dPinch = hypot(pt.x - 310.0, pt.y - 270.0)
                            assertTrue(
                                dPinch > 8.0,
                                "$unitType planned waypoint must not thread diagonal pinch center (pt=$pt, path=${u.pathPoints})",
                            )
                        }
                    }
                    val moved = hypot(u.position.x - prevPos.x, u.position.y - prevPos.y)
                    if (u.moveTarget != null && moved < 0.02) {
                        curStallStreak++
                        if (curStallStreak > maxStalledTicks) maxStalledTicks = curStallStreak
                    } else {
                        curStallStreak = 0L
                    }
                    prevPos = u.position
                    if (u.moveTarget == null && hypot(u.position.x - goal.x, u.position.y - goal.y) < 30.0) {
                        reached = true
                        break
                    }
                }
                val finalU = ctx.observe().units.first { it.unitId == "tank" }
                assertTrue(
                    reached,
                    "$unitType must detour around staggered building gap and reach $goal (finalPos=${finalU.position}, moveTarget=${finalU.moveTarget}, maxStall=$maxStalledTicks)",
                )
                assertNull(finalU.moveTarget, "$unitType must finish cleanly with null moveTarget")
                assertTrue(
                    maxStalledTicks < 180L,
                    "$unitType must not wedge on building corners during detour (maxStalledTicks=$maxStalledTicks)",
                )
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun `heavy capsule tanks pass smoothly through wide 3-tile building avenue without corner clipping`() {
        // Two walls of buildings separated by a 4-tile = 80px wide avenue (rows 12..15 open, rows <= 11 & >= 16 blocked at col 15..16)
        val blocked = buildSet {
            for (r in 4..11) for (c in 15..16) add(c to r)
            for (r in 16..23) for (c in 15..16) add(c to r)
        }
        for (unitType in listOf("heavyTank", "c_mammothTank", "c_experimentalTank")) {
            val map = buildPlainMap(36, 28, blocked)
            val units = listOf(UnitSpawn("tank", "p1", unitType, Position(120.0, 280.0), 90.0))
            val ctx = initScenario("eng-p025-003-wide-$unitType", map, units)
            try {
                val goal = Position(540.0, 280.0)
                assertTrue(ctx.submit(MoveAction("mw-$unitType", "p1", "tank", goal, ctx.world)) is ActionResult.Accepted)
                var passedGate = false
                for (step in 0L until 2_800L) {
                    ctx.advance(Step(step, 1.0, "sim-tick"))
                    val u = ctx.observe().units.first { it.unitId == "tank" }
                    if (u.position.x in 300.0..340.0 && u.position.y in 240.0..320.0) {
                        passedGate = true
                    }
                    if (u.moveTarget == null && step > 100L) break
                }
                val finalU = ctx.observe().units.first { it.unitId == "tank" }
                assertTrue(passedGate, "$unitType must pass directly through the wide 80px avenue")
                assertNull(finalU.moveTarget, "$unitType must settle cleanly at $goal")
                assertTrue(
                    hypot(finalU.position.x - goal.x, finalU.position.y - goal.y) < 25.0,
                    "$unitType must arrive at goal (finalPos=${finalU.position})",
                )
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun `sealed staggered diagonal wall forces heavy capsule to stop cleanly outside instead of wedging forever`() {
        // Full vertical barrier across the entire map with ONLY a single 1x1 staggered diagonal gap at (15, 13):
        // - North wall: cols 14..15, rows 0..12
        // - South wall: cols 16..17, rows 14..25
        // - Side extensions sealing rows 13 left/right impossible except through the 28.28px diagonal pinch between (15,12) and (16,14)
        val blocked = buildSet {
            for (r in 0..12) { add(14 to r); add(15 to r) }
            for (r in 14..25) { add(16 to r); add(17 to r) }
            add(14 to 13)
            add(17 to 13)
        }
        for (unitType in listOf("experimentalHoverTank", "c_experimentalTank")) {
            val map = buildPlainMap(32, 26, blocked)
            val units = listOf(UnitSpawn("tank", "p1", unitType, Position(140.0, 270.0), 90.0))
            val ctx = initScenario("eng-p025-003-sealed-$unitType", map, units)
            try {
                val goal = Position(500.0, 270.0)
                val submitRes = ctx.submit(MoveAction("ms-$unitType", "p1", "tank", goal, ctx.world))
                assertTrue(submitRes is ActionResult.Accepted)

                var stoppedCleanly = false
                for (step in 0L until 1_600L) {
                    ctx.advance(Step(step, 1.0, "sim-tick"))
                    val u = ctx.observe().units.first { it.unitId == "tank" }
                    // Must never pierce across the sealed barrier (x >= 335)
                    assertTrue(
                        u.position.x < 335.0,
                        "$unitType must never squeeze through sealed 1x1 staggered gap (pos=${u.position})",
                    )
                    if (u.moveTarget == null && step >= 20L) {
                        stoppedCleanly = true
                        break
                    }
                }
                val finalU = ctx.observe().units.first { it.unitId == "tank" }
                assertTrue(
                    stoppedCleanly,
                    "$unitType must stop cleanly outside sealed gap instead of wedging forever (pos=${finalU.position}, moveTarget=${finalU.moveTarget})",
                )
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun `dynamic mid-march building pinch triggers non-zero-width connection repair and detours`() {
        // Tank starts marching straight east along y=270; at step 25 a builder places a turret diagonally across
        // from b_nw, creating a 1x1 staggered diagonal gap at (15,13) [300..320, 260..280] right ahead of the tank.
        val map = buildPlainMap(36, 28)
        val units = listOf(
            UnitSpawn("tank", "p1", "c_mammothTank", Position(100.0, 270.0), 90.0),
            UnitSpawn("b_nw", "p1", "c_turret_t1", Position(280.0, 240.0), 0.0),
            UnitSpawn("eng", "p1", "builder", Position(380.0, 340.0), 0.0),
        )
        val ctx = initScenario("eng-p025-003-dynamic-pinch", map, units)
        try {
            val goal = Position(540.0, 270.0)
            assertTrue(ctx.submit(MoveAction("m-dyn", "p1", "tank", goal, ctx.world)) is ActionResult.Accepted)
            for (step in 0L until 25L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
            }
            // Place a turret at (340, 300) [cols 16..17, rows 14..15] diagonally across from b_nw [cols 13..14, rows 11..12]
            val bldRes = ctx.submit(BuildAction("b-pinch", "p1", "eng", "c_turret_t1", Position(340.0, 300.0), "11111111111111111111111111111111", ctx.world))
            assertTrue(bldRes is ActionResult.Accepted, "Dynamic pinching turret build must be accepted: $bldRes")

            var arrived = false
            for (step in 25L until 3_200L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                val u = ctx.observe().units.first { it.unitId == "tank" }
                if (u.moveTarget == null && hypot(u.position.x - goal.x, u.position.y - goal.y) < 30.0) {
                    arrived = true
                    break
                }
            }
            val obs = ctx.observe()
            val finalU = obs.units.first { it.unitId == "tank" }
            val engU = obs.units.first { it.unitId == "eng" }
            assertTrue(
                arrived,
                "c_mammothTank must replan around mid-march dynamically constructed diagonal pinch (finalPos=${finalU.position}, moveTarget=${finalU.moveTarget}, path=${finalU.pathPoints}, engPos=${engU.position})",
            )
            assertNull(finalU.moveTarget)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `ordinary circular units pass 1-tile gate cleanly and capsule artillery crosses 2-tile gate without thrash`() {
        // Wall at col 14 with a 1-tile (20px) doorway at row 12 for implicit-circle units (c_tank r=11, combatEngineer r=17)
        val blocked1Tile = buildSet {
            for (r in 0..23) {
                if (r != 12) add(14 to r)
            }
        }
        for (unitType in listOf("c_tank", "combatEngineer")) {
            val map = buildPlainMap(28, 24, blocked1Tile)
            val units = listOf(UnitSpawn("u1", "p1", unitType, Position(140.0, 250.0), 90.0))
            val ctx = initScenario("eng-p025-003-1tile-$unitType", map, units)
            try {
                val goal = Position(420.0, 250.0)
                assertTrue(ctx.submit(MoveAction("m-door-$unitType", "p1", "u1", goal, ctx.world)) is ActionResult.Accepted)
                var arrived = false
                for (step in 0L until 1_600L) {
                    ctx.advance(Step(step, 1.0, "sim-tick"))
                    val u = ctx.observe().units.first { it.unitId == "u1" }
                    if (u.moveTarget == null && hypot(u.position.x - goal.x, u.position.y - goal.y) < 30.0) {
                        arrived = true
                        break
                    }
                }
                val finalU = ctx.observe().units.first { it.unitId == "u1" }
                assertTrue(
                    arrived,
                    "$unitType must cross 1-tile doorway using terrainPassabilityRadius without repairInvalidConnections loop (pos=${finalU.position}, moveTarget=${finalU.moveTarget})",
                )
            } finally {
                ctx.close()
            }
        }

        // Wall at col 14 with a 2-tile (40px) doorway at rows 11..12 for 44x30 non-in-place capsule c_artillery
        val blocked2Tile = buildSet {
            for (r in 0..23) {
                if (r !in 11..12) add(14 to r)
            }
        }
        val mapArt = buildPlainMap(28, 24, blocked2Tile)
        val ctxArt = initScenario("eng-p025-003-2tile-artillery", mapArt, listOf(UnitSpawn("u1", "p1", "c_artillery", Position(140.0, 240.0), 90.0)))
        try {
            val goal = Position(420.0, 240.0)
            assertTrue(ctxArt.submit(MoveAction("m-door-art", "p1", "u1", goal, ctxArt.world)) is ActionResult.Accepted)
            var arrived = false
            for (step in 0L until 1_800L) {
                ctxArt.advance(Step(step, 1.0, "sim-tick"))
                val u = ctxArt.observe().units.first { it.unitId == "u1" }
                if (u.moveTarget == null && hypot(u.position.x - goal.x, u.position.y - goal.y) < 30.0) {
                    arrived = true
                    break
                }
            }
            val finalU = ctxArt.observe().units.first { it.unitId == "u1" }
            assertTrue(
                arrived,
                "44x30 c_artillery must cross 2-tile (40px) doorway cleanly without boundaryRadius thrash (pos=${finalU.position}, moveTarget=${finalU.moveTarget})",
            )
        } finally {
            ctxArt.close()
        }
    }

    @Test
    fun `recoverStalledMoves escalates wedged heavy capsule out of a dead-end pocket to outer wide corridor`() {
        // Place c_mammothTank at valid open mouth facing east directly into a staggered narrow pocket,
        // with an open wide detour around the outside to reach the eastern target.
        val blocked = buildSet {
            for (r in 8..11) for (c in 13..15) add(c to r)
            for (r in 13..16) for (c in 15..17) add(c to r)
        }
        val map = buildPlainMap(32, 26, blocked)
        val units = listOf(
            UnitSpawn("tank", "p1", "c_mammothTank", Position(225.0, 250.0), 90.0),
        )
        val ctx = initScenario("eng-p025-003-stall-escalate", map, units)
        try {
            val goal = Position(480.0, 250.0)
            assertTrue(ctx.submit(MoveAction("m-esc", "p1", "tank", goal, ctx.world)) is ActionResult.Accepted)
            var arrived = false
            for (step in 0L until 3_200L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                val u = ctx.observe().units.first { it.unitId == "tank" }
                if (u.moveTarget == null && hypot(u.position.x - goal.x, u.position.y - goal.y) < 35.0) {
                    arrived = true
                    break
                }
            }
            val finalU = ctx.observe().units.first { it.unitId == "tank" }
            assertTrue(
                arrived,
                "Wedged heavy capsule must escalate to wide outer detour and reach $goal (finalPos=${finalU.position}, moveTarget=${finalU.moveTarget})",
            )
            assertNull(finalU.moveTarget)
        } finally {
            ctx.close()
        }
    }
}
