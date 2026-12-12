package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.navigation.ClearanceAStarPolicy
import com.rustedwarfare.reforge.core.navigation.HullRoute
import com.rustedwarfare.reforge.core.navigation.PathSearchCounters
import com.rustedwarfare.reforge.core.navigation.PathWorkBudget
import com.rustedwarfare.reforge.core.navigation.PlanningTerrain
import com.rustedwarfare.reforge.core.navigation.RectangularDeparture
import com.rustedwarfare.reforge.core.navigation.UnitContact
import com.rustedwarfare.reforge.core.navigation.analyticDiskTravelFraction
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Targeted regression suite for tactical connectivity short-circuiting (`G1`~`G4`),
 * closed-form analytic contact clipping, and `detekt` static quality guard.
 */
class EngP027002TacticalConnectivityAndDetektTest {

    private val coreUnits: Map<String, UnitDefinition> by lazy {
        when (val loaded = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> loaded.value.units
            is ContentResult.Failure -> error("Failed to load built-in reforge:core: ${loaded.error}")
        }
    }

    private fun resolveEngineRoot(): Path {
        val direct = Path.of("config/detekt/detekt.yml").toAbsolutePath()
        if (Files.isRegularFile(direct)) return direct.parent.parent.parent
        val repoRoot = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .firstOrNull { Files.isRegularFile(it.resolve("Engine/config/detekt/detekt.yml")) }
            ?: error("Could not locate Engine root from ${Path.of("").toAbsolutePath()}")
        return repoRoot.resolve("Engine")
    }

    private fun buildWaterBarrierMap(
        w: Int,
        h: Int,
        barrierCol: Int,
        gapRows: Set<Int>,
    ): MapDefinition {
        val count = w * h
        val barrierCells = HashSet<Pair<Int, Int>>()
        for (r in 0 until h) {
            if (r !in gapRows) barrierCells += barrierCol to r
        }
        val waterBlocked = BooleanArray(count) { idx -> ((idx % w) to (idx / w)) in barrierCells }
        val landBlocked = BooleanArray(count) { idx -> ((idx % w) to (idx / w)) !in barrierCells }
        val hoverBlocked = BooleanArray(count) { false }
        val dummyTileSet = TileSetDefinition(
            firstGid = 1,
            name = "test-sea",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Path.of("dummy.png"),
            blockedTileIds = setOf(2),
            tileCount = 4,
            columns = 4,
            resourcePoolTileIds = emptySet(),
            waterTileIds = setOf(1),
            hoverBlockedTileIds = emptySet(),
            overCliffBlockedTileIds = emptySet(),
            buildingBlockedTileIds = emptySet(),
        )
        val gids = IntArray(count) { idx -> if (waterBlocked[idx]) 2 else 1 }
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
            overCliffBlockingOverride = BlockingGrid(w, h, BooleanArray(count)),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(count)),
            resourcePoolsOverride = BooleanArray(count),
            buildingBlockedOverride = BooleanArray(count),
            waterCellsOverride = BooleanArray(count) { !waterBlocked[it] },
            nativeLiquidCellsOverride = BooleanArray(count) { !waterBlocked[it] },
            cliffCellsOverride = BooleanArray(count),
            triggerInfo = MapTriggerInfo(mapType = "skirmish", properties = emptyMap()),
        )
    }

    private fun buildRiverMap(w: Int, h: Int, riverCol: Int): MapDefinition {
        val count = w * h
        val landBlocked = BooleanArray(count) { idx -> (idx % w) == riverCol }
        val waterBlocked = BooleanArray(count) { idx -> (idx % w) != riverCol }
        val dummyTileSet = TileSetDefinition(
            firstGid = 1,
            name = "test-river",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Path.of("dummy.png"),
            blockedTileIds = setOf(2),
            tileCount = 4,
            columns = 4,
            resourcePoolTileIds = emptySet(),
            waterTileIds = setOf(2),
            hoverBlockedTileIds = emptySet(),
            overCliffBlockedTileIds = emptySet(),
            buildingBlockedTileIds = emptySet(),
        )
        val gids = IntArray(count) { idx -> if (landBlocked[idx]) 2 else 1 }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(dummyTileSet),
            groundGids = gids,
            blocking = BlockingGrid(w, h, landBlocked),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(count)),
            overCliffBlockingOverride = BlockingGrid(w, h, BooleanArray(count)),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(count)),
            resourcePoolsOverride = BooleanArray(count),
            buildingBlockedOverride = BooleanArray(count),
            waterCellsOverride = landBlocked.copyOf(),
            nativeLiquidCellsOverride = landBlocked.copyOf(),
            cliffCellsOverride = BooleanArray(count),
            triggerInfo = MapTriggerInfo(mapType = "skirmish", properties = emptyMap()),
        )
    }

    private fun initTwoPlayerScenario(
        id: String,
        map: MapDefinition,
        units: List<UnitSpawn>,
        knowledge: KnowledgeRules? = KnowledgeRules(
            TerrainRetention.MEMORY,
            PathInformationSource.ORIGINAL_COMPATIBILITY,
            shareAlliedVision = true,
        ),
    ): SimulationContext {
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.LOCAL, "t2"),
        )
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
            automaticVision = knowledge,
            combatContract = CombatContract(202604, -1, objIds, (units.size + 20).toLong()),
            economyContract = EconomyContract(mapOf("p1" to 20_000L, "p2" to 20_000L)),
            matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX, 1.0f),
        )
        val init = SimulationContext.initialize(scenario)
        assertTrue(init is InitResult.Accepted, "Init failed for $id: $init")
        return init.context
    }

    @Test
    fun wide_units_short_circuit_across_one_tile_shallow_gap_with_zero_expansions_and_still_cross_two_tile_strait() {
        val oneTileGapMap = buildWaterBarrierMap(w = 60, h = 24, barrierCol = 30, gapRows = setOf(12))
        val terrainOneGap = PlanningTerrain.fromNoFog(oneTileGapMap, MovementType.WATER)
        val start = Position(10 * 20.0 + 10.0, 12 * 20.0 + 10.0)
        val goal = Position(50 * 20.0 + 10.0, 12 * 20.0 + 10.0)

        // G1: Wide circular unit (radius = 14px -> minRings = 2) short-circuits in O(1) with 0 expansions.
        val wideCircleCounters = PathSearchCounters()
        val wideCircleSearch = ClearanceAStarPolicy.DEFAULT.beginExact(
            map = terrainOneGap,
            start = start,
            target = goal,
            radius = 14.0,
            hull = HullRoute.Circle(radius = 14.0, boundaryRadius = 14.0, canTurnInPlace = true),
            counters = wideCircleCounters,
        )
        wideCircleSearch.advance(PathWorkBudget(512))
        assertTrue(wideCircleSearch.finished, "Wide circle must finish on step 1 via O(1) minRings short-circuit")
        assertNull(wideCircleSearch.path, "Wide circle must not pass 1-tile shallow gap")
        assertEquals(0L, wideCircleCounters.expanded, "Wide circle must expand 0 A* nodes across 1-tile gap")

        // G1: Wide battleship capsule (halfWidth > 10px) short-circuits across 1-tile gap with 0 expansions.
        val shipShape = MovementCollisionShape.Rectangle(length = 48.0, width = 26.0)
        val shipCounters = PathSearchCounters()
        val shipSearch = ClearanceAStarPolicy.DEFAULT.beginExact(
            map = terrainOneGap,
            start = start,
            target = goal,
            radius = shipShape.boundingRadius,
            hull = RectangularDeparture(shipShape, heading = 90.0, reverse = false, maneuver = true, canTurnInPlace = false),
            counters = shipCounters,
        )
        shipSearch.advance(PathWorkBudget(512))
        assertTrue(shipSearch.finished, "Wide battleship must finish on step 1 via O(1) 2x2 corridor short-circuit")
        assertNull(shipSearch.path, "Wide battleship must not pass 1-tile shallow gap")
        assertEquals(0L, shipCounters.expanded, "Wide battleship must expand 0 A* nodes across 1-tile gap")

        // Positive control 1: Narrow 1-tile craft CAN pass the 1-tile gap.
        val narrowPath = ClearanceAStarPolicy.DEFAULT.findPath(
            map = terrainOneGap,
            start = start,
            target = goal,
            radius = 6.0,
            hull = HullRoute.Circle(radius = 6.0, boundaryRadius = 6.0, canTurnInPlace = true),
        )
        assertNotNull(narrowPath, "Narrow 1-tile craft must still pass through the 1-tile gap")

        // Positive control 2: Wide battleship CAN pass a 2-tile (40px) strait (no false negative).
        val twoTileStraitMap = buildWaterBarrierMap(w = 40, h = 20, barrierCol = 20, gapRows = setOf(9, 10))
        val terrainTwoGap = PlanningTerrain.fromNoFog(twoTileStraitMap, MovementType.WATER)
        val straitPath = ClearanceAStarPolicy.DEFAULT.findPath(
            map = terrainTwoGap,
            start = Position(6 * 20.0 + 10.0, 10 * 20.0),
            target = Position(34 * 20.0 + 10.0, 10 * 20.0),
            radius = shipShape.boundingRadius,
            hull = RectangularDeparture(shipShape, heading = 90.0, reverse = false, maneuver = true, canTurnInPlace = false),
        )
        assertNotNull(straitPath, "Wide battleship must still cross a passable 2-tile strait")

        // Positive control 3 (B2): preferWideCorridor=true must still fall back to pose A* across a 2-tile strait.
        val widePrefSearch = ClearanceAStarPolicy.DEFAULT.beginExact(
            map = terrainTwoGap,
            start = Position(6 * 20.0 + 10.0, 10 * 20.0),
            target = Position(34 * 20.0 + 10.0, 10 * 20.0),
            radius = shipShape.boundingRadius,
            hull = RectangularDeparture(shipShape, heading = 90.0, reverse = false, maneuver = true, canTurnInPlace = false),
            preferWideCorridor = true,
        )
        while (!widePrefSearch.finished) widePrefSearch.advance(PathWorkBudget(4096))
        assertNotNull(widePrefSearch.path, "preferWideCorridor=true must fall back to pose A* across a passable 2-tile strait")
    }

    @Test
    fun diagonal_corridor_preserves_mammoth_reachability_and_experimental_ring2_short_circuits() {
        // Positive control (B3): 45-degree diagonal corridor bounded by (3+k, k) and (k, 2+k) has clearanceRings == 1
        // everywhere, yet minimum Euclidean clearance is sqrt(20^2 + 10^2) = 22.36px > 22px (c_mammothTank).
        val w = 24
        val h = 24
        val blocked = BooleanArray(w * h) { false }
        for (r in 0 until h) {
            for (c in 0 until w) {
                if (c in 3..16 && r in 2..15) {
                    val diff = c - r
                    if (diff >= 3 || diff <= -2) {
                        blocked[r * w + c] = true
                    }
                }
            }
        }
        val diagTerrain = PlanningTerrain(w, h, 20, 20, blocked)
        val diagPath = ClearanceAStarPolicy.DEFAULT.findPath(
            map = diagTerrain,
            start = Position(40.0, 30.0),
            target = Position(340.0, 330.0),
            radius = 22.0,
            hull = HullRoute.Circle(radius = 22.0, boundaryRadius = 22.0, canTurnInPlace = true),
        )
        assertNotNull(diagPath, "c_mammothTank (r=22px) must not be false-negative rejected on a passable 45-deg corridor")

        // Strict k=2 short-circuit (B3): r=30px > tileDiag (28.284px) cannot pass a 2-tile (40px) strait -> 0 expansions.
        val twoTileStraitMap = buildWaterBarrierMap(w = 60, h = 24, barrierCol = 30, gapRows = setOf(11, 12))
        val straitTerrain = PlanningTerrain.fromNoFog(twoTileStraitMap, MovementType.WATER)
        val giantCounters = PathSearchCounters()
        val giantSearch = ClearanceAStarPolicy.DEFAULT.beginExact(
            map = straitTerrain,
            start = Position(10 * 20.0 + 10.0, 12 * 20.0),
            target = Position(50 * 20.0 + 10.0, 12 * 20.0),
            radius = 30.0,
            hull = HullRoute.Circle(radius = 30.0, boundaryRadius = 30.0, canTurnInPlace = true),
            counters = giantCounters,
        )
        giantSearch.advance(PathWorkBudget(512))
        assertTrue(giantSearch.finished, "Experimental r=30px must short-circuit in O(1) via safeStrictRings=2 across a 2-tile strait")
        assertNull(giantSearch.path, "Experimental r=30px (diameter 60px) cannot cross a 2-tile (40px) strait")
        assertEquals(0L, giantCounters.expanded, "Experimental r=30px must expand 0 A* nodes across a 2-tile strait")
    }

    @Test
    fun range_search_uses_component_bounds_o1_short_circuit_with_zero_expansions() {
        val map = buildWaterBarrierMap(w = 120, h = 40, barrierCol = 55, gapRows = setOf(20))
        val terrain = PlanningTerrain.fromNoFog(map, MovementType.WATER)
        val start = Position(15 * 20.0 + 10.0, 20 * 20.0 + 10.0)
        val farTarget = Position(105 * 20.0 + 10.0, 20 * 20.0 + 10.0)

        val counters = PathSearchCounters()
        val search = ClearanceAStarPolicy.DEFAULT.beginRange(
            map = terrain,
            start = start,
            target = farTarget,
            radius = 15.0,
            targetRange = 340.0,
            hull = HullRoute.Circle(radius = 15.0, boundaryRadius = 15.0, canTurnInPlace = true),
            counters = counters,
        )
        search.advance(PathWorkBudget(512))
        assertTrue(search.finished, "RangePathSearch must finish in O(1) via ComponentTable.bounds")
        assertNull(search.path, "Far target across 1-tile shallow gap must be unreachable")
        assertEquals(0L, counters.expanded, "O(1) bounds short-circuit must expand 0 A* nodes")
        assertEquals(0L, counters.candidatesChecked, "O(1) bounds short-circuit must scan 0 range-disk cells")
    }

    @Test
    fun single_attack_unreachable_triggers_50_step_backoff_and_cross_river_ranged_approaches_bank() {
        // G2 + G1: Wide battleship issued single ATTACK against far enemy across 1-tile shallow gap -> 50-step backoff.
        val seaMap = buildWaterBarrierMap(w = 90, h = 30, barrierCol = 45, gapRows = setOf(15))
        val seaCtx = initTwoPlayerScenario(
            id = "g2-single-attack-backoff",
            map = seaMap,
            units = listOf(
                UnitSpawn("bs1", "p1", "heavyMissileShip", Position(10 * 20.0 + 10.0, 15 * 20.0 + 10.0), 90.0),
                UnitSpawn("target1", "p2", "heavyMissileShip", Position(80 * 20.0 + 10.0, 15 * 20.0 + 10.0), 270.0),
            ),
            knowledge = null,
        )
        try {
            val res = seaCtx.submit(
                AttackAction("atk1", "p1", "bs1", "target1", seaCtx.world, atStep = 1L),
            )
            assertTrue(res is ActionResult.Accepted, "Expected accepted attack action: $res")
            var unreachableEvents = 0
            val seenEvents = mutableListOf<String>()
            for (step in 1..45) {
                val out = seaCtx.advance(Step(step.toLong(), 1.0, "sim-tick"))
                for (ev in out.events) seenEvents += "${step}:${ev.kind}:${ev.unitId}"
                unreachableEvents += out.events.count { it.kind == "path-unreachable" && it.unitId == "bs1" }
            }
            val bs = seaCtx.units["bs1"]
            assertEquals(
                1,
                unreachableEvents,
                "Single ATTACK unreachable must back off for 50 steps; seenEvents=$seenEvents pos=${bs?.position} moveTarget=${bs?.moveTarget} lastAttempt=${bs?.lastAttackPathAttemptStep} atk=${bs?.attackCommand} tasks=${bs?.tasks}",
            )
        } finally {
            seaCtx.close()
        }

        // G4: Ranged tank on west bank ordered to ATTACK moving enemy tank on east bank across 1-tile river.
        val riverMap = buildRiverMap(w = 30, h = 16, riverCol = 15)
        val riverCtx = initTwoPlayerScenario(
            id = "g4-cross-river-range-approach",
            map = riverMap,
            units = listOf(
                UnitSpawn("shooter", "p1", "c_tank", Position(6 * 20.0 + 10.0, 8 * 20.0 + 10.0), 90.0),
                UnitSpawn("enemy", "p2", "c_tank", Position(16 * 20.0 + 10.0, 8 * 20.0 + 10.0), 270.0),
            ),
            knowledge = null,
        )
        try {
            val res = riverCtx.submit(
                AttackAction("atk-river", "p1", "shooter", "enemy", riverCtx.world, atStep = 1L),
            )
            assertTrue(res is ActionResult.Accepted, "Expected accepted river attack action: $res")
            var approachedBank = false
            for (step in 1..180) {
                val out = riverCtx.advance(Step(step.toLong(), 1.0, "sim-tick"))
                val shooter = out.units.first { it.unitId == "shooter" }
                if (shooter.position.x >= 10 * 20.0) {
                    approachedBank = true
                    break
                }
            }
            assertTrue(approachedBank, "G4: Ranged unit across 1-tile river must approach the near bank to fire at cross-bank moving enemy")
        } finally {
            riverCtx.close()
        }

        // G4 (B1): ATTACK_MOVE on west bank spots moving enemy tank across 1-tile river and approaches bank to fire.
        val attackMoveRiverCtx = initTwoPlayerScenario(
            id = "g4-attack-move-cross-river",
            map = riverMap,
            units = listOf(
                UnitSpawn("am-shooter", "p1", "c_tank", Position(6 * 20.0 + 10.0, 8 * 20.0 + 10.0), 90.0),
                UnitSpawn("am-enemy", "p2", "c_tank", Position(16 * 20.0 + 10.0, 8 * 20.0 + 10.0), 270.0),
            ),
            knowledge = null,
        )
        try {
            val res = attackMoveRiverCtx.submit(
                AttackMoveAction("am-river", "p1", "am-shooter", Position(6 * 20.0 + 10.0, 13 * 20.0 + 10.0), attackMoveRiverCtx.world, atStep = 1L),
            )
            assertTrue(res is ActionResult.Accepted, "Expected accepted river attack-move action: $res")
            var approachedAndFired = false
            for (step in 1..240) {
                val out = attackMoveRiverCtx.advance(Step(step.toLong(), 1.0, "sim-tick"))
                val shooter = out.units.first { it.unitId == "am-shooter" }
                if (shooter.position.x >= 10 * 20.0 && out.projectileEvents.any { it.kind == "born" && it.projectile.sourceUnitId == "am-shooter" }) {
                    approachedAndFired = true
                    break
                }
            }
            assertTrue(approachedAndFired, "G4 (ATTACK_MOVE): Ranged unit must approach the near bank and fire at cross-river moving enemy")
        } finally {
            attackMoveRiverCtx.close()
        }
    }

    @Test
    fun detekt_config_locks_core_navigation_zero_large_class_and_contact_bisections_removed() {
        val engineRoot = resolveEngineRoot()
        val detektYml = engineRoot.resolve("config/detekt/detekt.yml")
        assertTrue(Files.isRegularFile(detektYml), "Expected Engine/config/detekt/detekt.yml")
        val ymlText = Files.readString(detektYml)
        assertTrue("LargeClass:" in ymlText && "active: true" in ymlText, "detekt.yml must enable LargeClass")

        val coreBaseline = engineRoot.resolve("config/detekt/baseline-core.xml")
        if (Files.isRegularFile(coreBaseline)) {
            val xml = Files.readString(coreBaseline)
            val navLargeClass = Regex("<ID>LargeClass:[^<]*(?:UnitContact|NavigationGuidance|ChunkedFlowField|Locomotion|UnitMovement|Pathfinding|ClearPathSearch|RangePathSearch|WorldSpatial|SharedLanding|PaddedPortal|MovePlanning|TerrainClearance|CapsuleGeometry|PlanningTerrain|WideCorridorTopology)[^<]*</ID>")
            assertFalse(
                navLargeClass.containsMatchIn(xml),
                "baseline-core.xml must have ZERO LargeClass exemptions for core/navigation classes",
            )
        }
        assertFalse(
            Files.exists(engineRoot.resolve("config/detekt/baseline-research.xml")),
            ":research must never carry a detekt baseline exemption file",
        )

        val navDir = engineRoot.resolve("core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation")
        val transSrc = Files.readString(navDir.resolve("UnitContactTranslations.kt"))
        val slideSrc = Files.readString(navDir.resolve("UnitContactSliding.kt"))
        assertFalse("UnitContact.lastLegalPoint(" in transSrc, "UnitContactTranslations must use O(1) analyticDiskTravelFraction")
        assertFalse("UnitContact.lastLegalPoint(" in slideSrc, "UnitContactSliding must not invoke inner lastLegalPoint repeat(48)")
        assertFalse("UnitContact.lastLegalFraction(" in slideSrc, "UnitContactSliding must not invoke outer lastLegalFraction repeat(48)")

        // Spot-check analyticDiskTravelFraction exactness against circle boundary
        val frac = UnitContact.analyticDiskTravelFraction(0.0, 0.0, 6.0, 0.0, 10.0, 0.0, 10.0)
        assertTrue(kotlin.math.abs(frac - 0.4) < 1e-6, "Expected analytic fraction ~0.4, got $frac")
        val pt = Position(6.0 + 10.0 * frac, 0.0)
        assertTrue(hypot(pt.x, pt.y) <= 10.0 + 1e-9)
    }
}
