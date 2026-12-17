package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EngP025002NavalAiAndIslandExtractorTest {

    private val corePack: Pair<Map<String, com.rustedwarfare.reforge.core.content.UnitDefinition>, MaintenanceContract> by lazy {
        val loaded = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        val requiredIds = MaintenanceContract.requiredBuildingTypeIds(loaded.units)
        val prices = requiredIds.associateWith { id ->
            val def = loaded.units.getValue(id)
            def.siteConstruction?.price ?: def.construction?.price ?: def.build?.price ?: 1000L
        }
        loaded.units to MaintenanceContract(prices)
    }

    private fun buildMap(
        w: Int,
        h: Int,
        waterCells: Set<Pair<Int, Int>>,
        pools: List<Pair<Int, Int>> = emptyList(),
    ): MapDefinition {
        val poolSet = pools.toSet()
        val cellCount = w * h
        val landBlocked = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in waterCells }
        val waterBlocked = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) !in waterCells }
        val hoverBlocked = BooleanArray(cellCount) { false }
        val overCliffBlocked = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in waterCells }
        val overCliffWaterBlocked = BooleanArray(cellCount) { false }
        val poolFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in poolSet }
        val bldBlocked = BooleanArray(cellCount) { false }
        val waterFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in waterCells }
        val cliffFlags = BooleanArray(cellCount) { false }
        val dummyTileSet = TileSetDefinition(
            firstGid = 1,
            name = "test",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Path.of("dummy.png"),
            blockedTileIds = setOf(2),
            tileCount = 8,
            columns = 8,
            resourcePoolTileIds = setOf(3),
            waterTileIds = setOf(1),
            hoverBlockedTileIds = setOf(2),
            overCliffBlockedTileIds = emptySet(),
            buildingBlockedTileIds = emptySet(),
        )
        val gids = IntArray(cellCount) { idx ->
            val cell = (idx % w) to (idx / w)
            when {
                cell in waterCells -> 2
                cell in poolSet -> 4
                else -> 1
            }
        }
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
            overCliffWaterBlockingOverride = BlockingGrid(w, h, overCliffWaterBlocked),
            resourcePoolsOverride = poolFlags,
            buildingBlockedOverride = bldBlocked,
            waterCellsOverride = waterFlags,
            nativeLiquidCellsOverride = waterFlags,
            cliffCellsOverride = cliffFlags,
            triggerInfo = MapTriggerInfo(mapType = "skirmish", properties = emptyMap()),
        )
    }

    /**
     * Shore-to-Shore style 140x70 maritime map:
     * - West shore: cols 0..44 (p1 spawns at col 6, row 35 -> 39 tiles inland from coast at col 45!)
     * - Wide central sea: cols 45..94
     * - Mid-sea resource island: cols 64..70, rows 32..38 (pool at (67, 35), reachable by WATER builderShip & HOVER/AIR)
     * - East shore: cols 95..139 (p2 spawns at col 133, row 35 -> 38 tiles inland from east coast)
     */
    private fun buildShoreToShoreStyleMap(): MapDefinition {
        val w = 140
        val h = 70
        val water = HashSet<Pair<Int, Int>>()
        for (r in 0 until h) {
            for (c in 45..94) {
                val onMidIsland = c in 65..69 && r in 33..37
                if (!onMidIsland) water += c to r
            }
        }
        val pools = listOf(
            // West home shore pools (p1)
            10 to 31,
            10 to 39,
            16 to 35,
            // Mid-sea island resource pool
            67 to 35,
            // East home shore pools (p2)
            129 to 31,
            129 to 39,
            123 to 35,
        )
        return buildMap(w, h, water, pools)
    }

    private fun buildScenario(
        id: String,
        map: MapDefinition,
        players: List<Player>,
        units: List<UnitSpawn>,
        retention: TerrainRetention = TerrainRetention.MEMORY,
        startingCredits: Long = 6_000L,
        seed: Int = 20260252,
    ): Scenario {
        val (defs, maint) = corePack
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        return Scenario(
            scenarioId = id,
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = KnowledgeRules(retention, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
            combatContract = CombatContract(seed, -1, objIds, (units.size + 40).toLong()),
            economyContract = EconomyContract(players.associate { it.playerId to startingCredits }),
            maintenanceContract = maint,
            nukesEnabled = true,
            matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        )
    }

    private fun initOrFail(scenario: Scenario): SimulationContext =
        when (val res = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> res.context
            is InitResult.Rejected -> error("Init rejected for ${scenario.scenarioId}: ${res.error}")
        }

    @Test
    fun `BasicAiProfile extractor caps match SPEC 2_2 EASY 4 NORMAL 8 HARD 28`() {
        assertEquals(4, BasicAiProfile.EASY.maxExtractors)
        assertEquals(8, BasicAiProfile.NORMAL.maxExtractors)
        assertEquals(28, BasicAiProfile.HARD.maxExtractors)
    }

    @Test
    fun `dynamic coastal probe detects sea 39 tiles away, blocks fog false land-link, and places seaFactory on coast`() {
        val map = buildShoreToShoreStyleMap()
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
        )
        // Place p1 scout near coast (col 43, row 35) so west shore + open ocean cols 45..58 are explored while p2 at col 133 stays in black fog!
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(6 * 20.0 + 10.0, 35 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-bld", "p1", "builder", Position(11 * 20.0 + 10.0, 35 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-scout-c", "p1", "scout", Position(43 * 20.0 + 10.0, 35 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-scout-n", "p1", "scout", Position(43 * 20.0 + 10.0, 22 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-scout-s", "p1", "scout", Position(43 * 20.0 + 10.0, 48 * 20.0 + 10.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(133 * 20.0 + 10.0, 35 * 20.0 + 10.0), 180.0),
        )
        val ctx = initOrFail(buildScenario("p025-002-coast", map, players, spawns))
        try {
            var aiCtx: AiMatchContext? = null
            ctx.registerAiController(ctx.world, "p1", object : AiController {
                override val id: String = "probe-p1"
                override fun onMatchStart(context: AiMatchContext) { aiCtx = context }
                override fun shouldRun(stepIndex: Long): Boolean = false
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
                override fun onMatchEnd() = Unit
            })
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val matchCtx = assertNotNull(aiCtx)
            val obs = ctx.observePlayer(ctx.world, "p1")
            // Confirm p2 spawn is still in black fog (true fog test!)
            assertFalse(obs.isCellKnown(133, 35), "p2 spawn must remain in unexplored fog")

            val dom = AiDomainProfile.analyze(matchCtx, listOf(Position(6 * 20.0 + 10.0, 35 * 20.0 + 10.0)))
            assertTrue(dom.hasNavigableWaterNearBase, "Dynamic coastal scan must discover ocean 39 tiles east of spawn")
            assertTrue(dom.allowSeaFactory, "allowSeaFactory must activate once coast 39 tiles away is known")
            assertFalse(
                dom.hasLandRouteToAnyEnemySpawn,
                "Wide known ocean separating p1 from fog-hidden p2 must not be misclassified as land-connected",
            )
            assertFalse(dom.allowOffensiveLandProduction, "Sea-separated theatre must suppress pure-land offensive spam")
            assertTrue(dom.weightFor(AiCombatDomain.NAVAL) >= 0.30)
            assertTrue(dom.weightFor(AiCombatDomain.AIR) >= 0.30)

            val roster = AiRosterIndex.build(matchCtx)
            val seaFacEntry = assertNotNull(roster.rootFactoriesForCategory(AiFactoryCategory.SEA).firstOrNull())
            val placement = AiPlacementAdvisor().selectBuildingPlacement(
                context = matchCtx,
                roster = roster,
                observation = obs,
                buildingTypeId = seaFacEntry.unitId,
                role = AiPlacementRole.FACTORY,
                baseAnchor = Position(6 * 20.0 + 10.0, 35 * 20.0 + 10.0),
                constructorUnitIds = setOf("p1-bld"),
            )
            assertNotNull(placement, "AiPlacementAdvisor must find coastal seaFactory placement 39+ tiles from baseAnchor")
            assertTrue(
                placement.position.x >= 45 * 20.0,
                "seaFactory must sit in coastal water col >= 45 (actual x=${placement.position.x})",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `narrow river with known opposite land bank does not falsely trigger sea-barrier land disconnect`() {
        // 80x50 map with a 5-tile river (cols 22..26, >= minWaterCells=4) and a land bridge at rows 40..44;
        // p1 scout sees across the 5-tile river onto known land on the far bank (cols 27..35), so sea-barrier must NOT fire!
        val w = 80
        val h = 50
        val water = HashSet<Pair<Int, Int>>()
        for (r in 0 until h) {
            if (r in 40..44) continue // bridge
            for (c in 22..26) water += c to r
        }
        val map = buildMap(w, h, water)
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
        )
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(12 * 20.0 + 10.0, 20 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-scout", "p1", "scout", Position(20 * 20.0 + 10.0, 20 * 20.0 + 10.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(68 * 20.0 + 10.0, 20 * 20.0 + 10.0), 180.0),
        )
        val ctx = initOrFail(buildScenario("p025-002-river", map, players, spawns))
        try {
            var aiCtx: AiMatchContext? = null
            ctx.registerAiController(ctx.world, "p1", object : AiController {
                override val id: String = "probe-river"
                override fun onMatchStart(context: AiMatchContext) { aiCtx = context }
                override fun shouldRun(stepIndex: Long): Boolean = false
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
                override fun onMatchEnd() = Unit
            })
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val obs = ctx.observePlayer(ctx.world, "p1")
            assertTrue(obs.isCellKnown(28, 20), "Scout must see across the 5-tile river onto the far land bank")
            val dom = AiDomainProfile.analyze(assertNotNull(aiCtx))
            assertTrue(
                dom.hasLandRouteToAnyEnemySpawn,
                "5-tile river with known opposite land bank must keep hasLandRouteToAnyEnemySpawn == true",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `capturing mid-sea island and pushing fleet vision past map midline still preserves sea-barrier disconnect under fog`() {
        val map = buildShoreToShoreStyleMap()
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
        )
        // p1 holds west shore AND has built an extractor on mid-sea island (67, 35) + warship vision past midline (cols 45..82),
        // while p2's east shore at col 133 remains completely in black fog!
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(6 * 20.0 + 10.0, 35 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-scout-c", "p1", "scout", Position(43 * 20.0 + 10.0, 35 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-scout-n", "p1", "scout", Position(43 * 20.0 + 10.0, 20 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-scout-s", "p1", "scout", Position(43 * 20.0 + 10.0, 50 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-island-ext", "p1", "extractorT1", Position(67 * 20.0 + 10.0, 35 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-ship-n", "p1", "battleShip", Position(75 * 20.0 + 10.0, 21 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-ship-s", "p1", "battleShip", Position(75 * 20.0 + 10.0, 49 * 20.0 + 10.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(133 * 20.0 + 10.0, 35 * 20.0 + 10.0), 180.0),
        )
        val ctx = initOrFail(buildScenario("p025-002-midsea-lit", map, players, spawns))
        try {
            var aiCtx: AiMatchContext? = null
            ctx.registerAiController(ctx.world, "p1", object : AiController {
                override val id: String = "probe-midsea"
                override fun onMatchStart(context: AiMatchContext) { aiCtx = context }
                override fun shouldRun(stepIndex: Long): Boolean = false
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
                override fun onMatchEnd() = Unit
            })
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val obs = ctx.observePlayer(ctx.world, "p1")
            assertTrue(obs.isCellKnown(67, 35), "Mid-sea island must be lit")
            assertTrue(obs.isCellKnown(78, 35), "East sea beyond mid-sea island must be lit")
            assertFalse(obs.isCellKnown(133, 35), "Enemy east shore must stay in unexplored black fog")

            val dom = AiDomainProfile.analyze(assertNotNull(aiCtx), listOf(Position(6 * 20.0 + 10.0, 35 * 20.0 + 10.0)))
            assertTrue(dom.hasNavigableWaterNearBase)
            assertFalse(
                dom.hasLandRouteToAnyEnemySpawn,
                "Lighting a mid-sea island and pushing fleet vision past map midline must NOT flip hasLandRouteToAnyEnemySpawn to true while east sea still meets fog",
            )
            assertFalse(dom.allowOffensiveLandProduction, "Pure-land offensive production must remain suppressed after mid-sea island capture")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `tryBuildExtractorOnPool skips unreachable island pool for land builder and dispatches water builder to island pool`() {
        val w = 70
        val h = 50
        val water = HashSet<Pair<Int, Int>>()
        for (r in 0 until h) {
            for (c in 18..48) {
                val onIsland = c in 28..32 && r in 23..27
                if (!onIsland) water += c to r
            }
        }
        // Island pool (30, 25) is CLOSER to homeAnchor (14, 25) [dist=16 tiles] than home-shore pool (4, 25) [dist=10? wait: put home at (15,25), island at (29,25)=14 tiles, home pool at (2,25)=13? No, put home pool at (2, 10) dist=19.8 tiles > island dist=14 tiles!]
        val islandPool = 30 to 25
        val homePool = 2 to 10
        val map = buildMap(w, h, water, pools = listOf(islandPool, homePool))
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
        )
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(14 * 20.0 + 10.0, 25 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-land-bld", "p1", "builder", Position(9 * 20.0 + 10.0, 25 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-water-bld", "p1", "builderShip", Position(25 * 20.0 + 10.0, 25 * 20.0 + 10.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(60 * 20.0 + 10.0, 25 * 20.0 + 10.0), 180.0),
        )
        val ctx = initOrFail(buildScenario("p025-002-pool-match", map, players, spawns, retention = TerrainRetention.MEMORY))
        try {
            var aiCtx: AiMatchContext? = null
            ctx.registerAiController(ctx.world, "p1", object : AiController {
                override val id: String = "probe-pool"
                override fun onMatchStart(context: AiMatchContext) { aiCtx = context }
                override fun shouldRun(stepIndex: Long): Boolean = false
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
                override fun onMatchEnd() = Unit
            })
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val matchCtx = assertNotNull(aiCtx)
            val obs = ctx.observePlayer(ctx.world, "p1")
            val roster = AiRosterIndex.build(matchCtx)
            val budget = AiEconomyBudget.evaluate(matchCtx, roster, BasicAiProfile.HARD, obs)
            val dispatcher = AiConstructionDispatcher()
            val homeAnchor = Position(15 * 20.0 + 10.0, 25 * 20.0 + 10.0)

            // Phase 1: ONLY land builder is idle -> island pool (30,25) is closer to homeAnchor (15,25) than homePool (2,10),
            // yet tryBuildExtractorOnPool MUST skip the unreachable island pool and dispatch land builder to homePool (2,10)!
            val landOnly = obs.units.filter { it.unitId == "p1-land-bld" }.toMutableList()
            val submitted = ArrayList<BuildAction>()
            var seq = 0
            val sink = object : IsolatedCommandSink() {
                override val world: WorldHandle = ctx.world
                override val playerId: String = "p1"
                override fun nextActionId(prefix: String): String = "$prefix-${++seq}"
                override fun submit(action: Action): ActionResult {
                    if (action is BuildAction) submitted += action
                    return ActionResult.Accepted(action.actionId)
                }
                override fun submitGroupMove(unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean): List<ActionResult> = emptyList()
                override fun submitGroupAttackMove(unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean): List<ActionResult> = emptyList()
            }
            val excluded = HashSet<Long>()
            val landPlaced = dispatcher.tryBuildExtractorOnPool(
                context = matchCtx,
                roster = roster,
                observation = obs,
                budget = budget,
                homeAnchor = homeAnchor,
                idleBuilders = landOnly,
                excludedCells = excluded,
                sink = sink,
            )
            assertTrue(landPlaced, "Land builder must skip unreachable closer island pool and claim reachable home-shore pool")
            assertEquals("p1-land-bld", submitted.last().unitId)
            assertEquals(homePool.first, AiDomainProfile.worldToCol(submitted.last().target.x, 20, w))
            assertEquals(homePool.second, AiDomainProfile.worldToRow(submitted.last().target.y, 20, h))

            // Phase 2: Now water builderShip is idle -> it MUST claim the mid-sea island pool (30,25)!
            val waterOnly = obs.units.filter { it.unitId == "p1-water-bld" }.toMutableList()
            val waterPlaced = dispatcher.tryBuildExtractorOnPool(
                context = matchCtx,
                roster = roster,
                observation = obs,
                budget = budget,
                homeAnchor = homeAnchor,
                idleBuilders = waterOnly,
                excludedCells = excluded,
                sink = sink,
            )
            assertTrue(waterPlaced, "Cross-water builderShip must claim mid-sea island pool within coastal build range")
            assertEquals("p1-water-bld", submitted.last().unitId)
            assertEquals(islandPool.first, AiDomainProfile.worldToCol(submitted.last().target.x, 20, w))
            assertEquals(islandPool.second, AiDomainProfile.worldToRow(submitted.last().target.y, 20, h))
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `shore to shore style fog match builds seaFactory 39 tiles away, trains warships and cross-water builder, and extracts mid-sea island`() {
        val map = buildShoreToShoreStyleMap()
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
        )
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(6 * 20.0 + 10.0, 35 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-bld", "p1", "builder", Position(11 * 20.0 + 10.0, 35 * 20.0 + 10.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(133 * 20.0 + 10.0, 35 * 20.0 + 10.0), 180.0),
            UnitSpawn("p2-bld", "p2", "builder", Position(128 * 20.0 + 10.0, 35 * 20.0 + 10.0), 180.0),
        )
        val ctx = initOrFail(buildScenario("p025-002-e2e-shore", map, players, spawns, startingCredits = 6_000L))
        try {
            ctx.registerAiController(ctx.world, "p1", BasicAiControllerFactory.create(BasicAiDifficulty.HARD))
            ctx.registerAiController(ctx.world, "p2", BasicAiControllerFactory.create(BasicAiDifficulty.HARD))

            var builtSeaFactory = false
            var builtWarship = false
            var builtCrossWaterBuilder = false
            var builtMidSeaIslandExtractor = false
            val (defs, _) = corePack

            for (s in 0L until 18_000L) {
                ctx.advanceInternal(Step(s, 1.0, "sim-tick"), materializeObservation = false) {}
                if (s % 60L == 0L) {
                    for (u in ctx.units.values) {
                        if (!u.alive) continue
                        val def = defs[u.typeId] ?: continue
                        if (def.building != null && def.production != null && def.foundationMovementType == MovementType.WATER && u.constructionProgress >= 1f) {
                            builtSeaFactory = true
                        }
                        if (def.building == null && def.builder == null && def.movement.type == MovementType.WATER) {
                            builtWarship = true
                        }
                        if (def.building == null && def.builder != null && AiCombatDomain.forUnit(def).canCrossWater) {
                            builtCrossWaterBuilder = true
                        }
                        if (def.building?.requiresResourcePool == true && u.constructionProgress >= 1f) {
                            val col = AiDomainProfile.worldToCol(u.position.x, 20, map.widthTiles)
                            val row = AiDomainProfile.worldToRow(u.position.y, 20, map.heightTiles)
                            if (col in 64..70 && row in 32..38) {
                                builtMidSeaIslandExtractor = true
                            }
                        }
                    }
                    if (builtSeaFactory && builtWarship && builtCrossWaterBuilder && builtMidSeaIslandExtractor) {
                        break
                    }
                }
            }

            val pureLandCombatCount = ctx.units.values.count { u ->
                if (!u.alive) return@count false
                val d = defs[u.typeId] ?: return@count false
                d.building == null && d.builder == null && AiCombatDomain.forUnit(d) == AiCombatDomain.LAND
            }
            val maritimeCombatCount = ctx.units.values.count { u ->
                if (!u.alive) return@count false
                val d = defs[u.typeId] ?: return@count false
                d.building == null && d.builder == null && AiCombatDomain.forUnit(d).canCrossWater
            }
            val summary = ctx.units.values.filter { it.alive }
                .groupingBy { "${it.ownerPlayerId}:${it.typeId}" }.eachCount()
            val diag = "seaFac=$builtSeaFactory warship=$builtWarship cwBld=$builtCrossWaterBuilder islandExt=$builtMidSeaIslandExtractor landCombat=$pureLandCombatCount maritimeCombat=$maritimeCombatCount counts=$summary"
            assertTrue(builtSeaFactory, "AI must build a completed seaFactory on coastline ~39 tiles from spawn under fog ($diag)")
            assertTrue(builtWarship, "AI must produce naval combat ships from its seaFactory ($diag)")
            assertTrue(builtCrossWaterBuilder, "AI must introspectively produce a cross-water builder (WATER/HOVER/AIR) ($diag)")
            assertTrue(builtMidSeaIslandExtractor, "AI must claim and finish an extractor on the mid-sea resource island ($diag)")
            assertTrue(maritimeCombatCount > 0, "AI must maintain active cross-water naval/air/hover combat forces ($diag)")
            assertTrue(
                pureLandCombatCount <= 16,
                "Once sea barrier is discovered, AI must not degenerate into massive pure-land beach-pileup spam ($diag)",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `normal difficulty fogged maritime match unlocks seaFactory after pre-discovery land factories fill base cap`() {
        val map = buildShoreToShoreStyleMap()
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
        )
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(6 * 20.0 + 10.0, 35 * 20.0 + 10.0), 0.0),
            UnitSpawn("p1-bld", "p1", "builder", Position(11 * 20.0 + 10.0, 35 * 20.0 + 10.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(133 * 20.0 + 10.0, 35 * 20.0 + 10.0), 180.0),
            UnitSpawn("p2-bld", "p2", "builder", Position(128 * 20.0 + 10.0, 35 * 20.0 + 10.0), 180.0),
        )
        val ctx = initOrFail(buildScenario("p025-007-normal-maritime-unlock", map, players, spawns, startingCredits = 4_000L))
        try {
            ctx.registerAiController(ctx.world, "p1", BasicAiControllerFactory.create(BasicAiDifficulty.NORMAL))
            ctx.registerAiController(ctx.world, "p2", BasicAiControllerFactory.create(BasicAiDifficulty.NORMAL))
            val (defs, _) = corePack
            var builtSeaFactory = false
            var builtWarship = false
            for (s in 0L until 24_000L) {
                ctx.advanceInternal(Step(s, 1.0, "sim-tick"), materializeObservation = false) {}
                if (s % 60L == 0L) {
                    for (u in ctx.units.values) {
                        if (!u.alive) continue
                        val def = defs[u.typeId] ?: continue
                        if (def.building != null && def.production != null && def.foundationMovementType == MovementType.WATER && u.constructionProgress >= 1f) {
                            builtSeaFactory = true
                        }
                        if (def.building == null && def.builder == null && def.movement.type == MovementType.WATER) {
                            builtWarship = true
                        }
                    }
                    if (builtSeaFactory && builtWarship) break
                }
            }
            assertTrue(builtSeaFactory, "NORMAL AI must unlock and complete a seaFactory after discovering coast under fog")
            assertTrue(builtWarship, "NORMAL AI must train naval ships from its unlocked seaFactory")
        } finally {
            ctx.close()
        }
    }
}
