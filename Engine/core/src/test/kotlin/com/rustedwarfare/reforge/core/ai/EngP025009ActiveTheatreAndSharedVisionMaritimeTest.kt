package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.TileSetDefinition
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

class EngP025009ActiveTheatreAndSharedVisionMaritimeTest {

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
     * Shore-to-Shore style 150x76 maritime map matching the 7-seat mixed-team layout:
     * - West mainland: cols 0..37 (3 west spawns at col 6, rows 10/38/64 -> 32 tiles inland from coast at col 38)
     * - Wide central sea: cols 38..111 (74 tiles wide)
     * - Top-left island: cols 54..62, rows 8..16 (spawn 7 at (58, 12))
     * - Mid-sea resource island: cols 72..78, rows 35..41
     * - East mainland: cols 112..149 (3 east spawns at col 142, rows 10/38/64)
     */
    private fun buildShoreToShore7pStyleMap(): MapDefinition {
        val w = 150
        val h = 76
        val water = HashSet<Pair<Int, Int>>()
        for (r in 0 until h) {
            for (c in 38..111) {
                val onTopLeftIsland = c in 54..62 && r in 8..16
                val onMidIsland = c in 72..78 && r in 35..41
                if (!onTopLeftIsland && !onMidIsland) water += c to r
            }
        }
        val pools = listOf(
            // West pools
            12 to 8, 16 to 12,
            12 to 36, 16 to 40,
            12 to 62, 16 to 66,
            // Islands
            58 to 14, 75 to 38,
            // East pools
            136 to 8, 132 to 12,
            136 to 36, 132 to 40,
            136 to 62, 132 to 66,
        )
        return buildMap(w, h, water, pools)
    }

    private fun buildScenario(
        id: String,
        map: MapDefinition,
        players: List<Player>,
        units: List<UnitSpawn>,
        shareAlliedVision: Boolean = true,
        retention: TerrainRetention = TerrainRetention.MEMORY,
        startingCredits: Long = 4_000L,
        seed: Int = 20260259,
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
            automaticVision = KnowledgeRules(retention, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = shareAlliedVision),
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

    private fun tileCenter(c: Int, r: Int): Position = Position(c * 20.0 + 10.0, r * 20.0 + 10.0)

    private fun seatUnits(playerId: String, col: Int, row: Int): List<UnitSpawn> = listOf(
        UnitSpawn("${playerId}_cc", playerId, "commandCenter", tileCenter(col, row), 0.0),
        UnitSpawn("${playerId}_b1", playerId, "builder", tileCenter(col + if (col < 75) 3 else -3, row), 0.0),
    )

    @Test
    fun shared_vision_lit_enemy_shore_with_coastal_corner_fog_still_classifies_all_cross_sea() {
        val map = buildShoreToShore7pStyleMap()
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
            Player("p6", PlayerControl.AI, "team-B"),
        )
        // Team B has p2 on west shore (col=6) + ally p6 on east shore (col=142, next to hostile p1 at col=142, row=64).
        // With sharedVision = true, p6 reveals p1's east-shore spawn to p2, while mid-sea and north/south west-coast
        // corners remain in black fog!
        val units = listOf(
            UnitSpawn("p1_cc", "p1", "commandCenter", tileCenter(142, 64), 180.0),
            UnitSpawn("p2_cc", "p2", "commandCenter", tileCenter(6, 38), 0.0),
            UnitSpawn("p2_shore", "p2", "scout", tileCenter(37, 38), 0.0),
            UnitSpawn("p2_shore_n", "p2", "scout", tileCenter(37, 24), 0.0),
            UnitSpawn("p2_shore_s", "p2", "scout", tileCenter(37, 52), 0.0),
            UnitSpawn("p6_cc", "p6", "commandCenter", tileCenter(142, 58), 180.0),
        )
        val ctx = initOrFail(buildScenario("p025009-shared-vision-lit-enemy", map, players, units, shareAlliedVision = true))
        try {
            var aiCtx: AiMatchContext? = null
            ctx.registerAiController(ctx.world, "p2", object : AiController {
                override val id: String = "probe-p2"
                override fun onMatchStart(context: AiMatchContext) { aiCtx = context }
                override fun shouldRun(stepIndex: Long): Boolean = false
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
                override fun onMatchEnd() = Unit
            })
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val obs = ctx.observePlayer(ctx.world, "p2")
            // Confirm east-shore hostile spawn IS lit via shared vision from p6 (exact bug trigger!)
            assertTrue(obs.isCellKnown(142, 64), "p1 east-shore spawn must be known via ally p6 shared vision")
            // Confirm north/south west-coast corner remains in black fog
            assertFalse(obs.isCellKnown(38, 0), "North-west sea corner should remain in unexplored fog")

            val profile = AiDomainProfile.analyze(
                context = assertNotNull(aiCtx),
                anchorOverrides = listOf(tileCenter(6, 38)),
                observation = obs,
            )
            assertTrue(profile.hasNavigableWaterNearBase, "p2 should detect navigable west sea")
            assertTrue(profile.allowSeaFactory, "p2 should allow sea factory")
            assertEquals(
                AiTheatreConnectivity.ALL_CROSS_SEA,
                profile.theatreConnectivity,
                "Shared-vision lit east-shore enemy with mid-sea fog & corner fog must classify as ALL_CROSS_SEA, got $profile",
            )
            assertFalse(profile.hasLandRouteToAnyEnemySpawn, "p2 must NOT think east-shore enemy is land-connected")
            assertFalse(profile.allowOffensiveLandProduction, "p2 must disable pure-land offensive spam in ALL_CROSS_SEA")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun narrow_river_and_land_bridge_with_shared_vision_stay_all_land_connected() {
        val w = 120
        val h = 60
        val water = HashSet<Pair<Int, Int>>()
        for (r in 6 until h) {
            for (c in 58..62) {
                water += c to r
            }
        }
        val map = buildMap(w, h, water)
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
            Player("p3", PlayerControl.AI, "team-B"),
        )
        val units = listOf(
            UnitSpawn("p1_cc", "p1", "commandCenter", tileCenter(95, 30), 180.0),
            UnitSpawn("p2_cc", "p2", "commandCenter", tileCenter(30, 30), 0.0),
            UnitSpawn("p2_river", "p2", "scout", tileCenter(56, 30), 0.0),
            UnitSpawn("p3_cc", "p3", "commandCenter", tileCenter(92, 26), 180.0),
        )
        val ctx = initOrFail(buildScenario("p025009-narrow-river-shared-vision", map, players, units, shareAlliedVision = true))
        try {
            var aiCtx: AiMatchContext? = null
            ctx.registerAiController(ctx.world, "p2", object : AiController {
                override val id: String = "probe-river"
                override fun onMatchStart(context: AiMatchContext) { aiCtx = context }
                override fun shouldRun(stepIndex: Long): Boolean = false
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
                override fun onMatchEnd() = Unit
            })
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val obs = ctx.observePlayer(ctx.world, "p2")
            val profile = AiDomainProfile.analyze(
                context = assertNotNull(aiCtx),
                anchorOverrides = listOf(tileCenter(30, 30)),
                observation = obs,
            )
            assertEquals(
                AiTheatreConnectivity.ALL_LAND_CONNECTED,
                profile.theatreConnectivity,
                "5-tile narrow river with visible far bank must NOT be misclassified as cross-sea: $profile",
            )
            assertTrue(profile.hasLandRouteToAnyEnemySpawn)
            assertTrue(profile.allowOffensiveLandProduction)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun eliminating_same_shore_enemy_transitions_mixed_theatre_to_all_cross_sea_and_drops_dead_anchors() {
        val map = buildShoreToShore7pStyleMap()
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
            Player("p6", PlayerControl.AI, "team-B"),
        )
        val units = listOf(
            UnitSpawn("p1_cc", "p1", "commandCenter", tileCenter(142, 64), 180.0),
            UnitSpawn("p1_coast", "p1", "scout", tileCenter(114, 38), 180.0),
            UnitSpawn("p1_coast_n", "p1", "scout", tileCenter(114, 22), 180.0),
            UnitSpawn("p1_coast_s", "p1", "scout", tileCenter(114, 54), 180.0),
            UnitSpawn("p1_mid", "p1", "scout", tileCenter(138, 48), 180.0),
            UnitSpawn("p2_cc", "p2", "commandCenter", tileCenter(6, 38), 0.0),
            UnitSpawn("p6_cc", "p6", "commandCenter", tileCenter(142, 38), 180.0),
        )
        val ctx = initOrFail(buildScenario("p025009-mixed-to-cross-sea", map, players, units, shareAlliedVision = true))
        try {
            var aiCtx: AiMatchContext? = null
            ctx.registerAiController(ctx.world, "p1", object : AiController {
                override val id: String = "probe-mixed"
                override fun onMatchStart(context: AiMatchContext) { aiCtx = context }
                override fun shouldRun(stepIndex: Long): Boolean = false
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
                override fun onMatchEnd() = Unit
            })
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            ctx.advance(Step(1L, 1.0, "sim-tick"))

            val matchCtx = assertNotNull(aiCtx)
            val obsBefore = ctx.observePlayer(ctx.world, "p1")
            val before = AiDomainProfile.analyze(
                context = matchCtx,
                anchorOverrides = listOf(tileCenter(142, 64)),
                observation = obsBefore,
            )
            assertEquals(
                AiTheatreConnectivity.MIXED_LAND_AND_SEA,
                before.theatreConnectivity,
                "With same-shore p6 alive AND cross-sea p2 alive, p1 must be MIXED_LAND_AND_SEA, got $before",
            )
            assertTrue(before.hasLandRouteToAnyEnemySpawn)
            assertTrue(before.hasCrossSeaActiveEnemy)

            assertIs<ActionResult.Accepted>(ctx.submit(SurrenderAction("surr-p6", "p6", ctx.world)))
            ctx.advance(Step(2L, 1.0, "sim-tick"))
            ctx.advance(Step(3L, 1.0, "sim-tick"))

            val obsAfter = ctx.observePlayer(ctx.world, "p1")
            assertEquals(MatchPlayerStatus.ELIMINATED, obsAfter.matchOutcome?.statusOf("p6"))
            val after = AiDomainProfile.analyze(
                context = matchCtx,
                anchorOverrides = listOf(tileCenter(142, 64)),
                observation = obsAfter,
            )
            assertEquals(
                AiTheatreConnectivity.ALL_CROSS_SEA,
                after.theatreConnectivity,
                "After same-shore p6 is eliminated, p1 must flip immediately to ALL_CROSS_SEA, got $after",
            )
            assertFalse(after.hasLandRouteToAnyEnemySpawn)
            assertFalse(after.allowOffensiveLandProduction)
            val anchorsAfter = AiActiveHostileAnchors.activeHostileAnchors(matchCtx, obsAfter)
            assertTrue(
                anchorsAfter.none { it.x > 110 * 20.0 },
                "Eliminated east-shore p6 spawn must be removed from active hostile anchors: $anchorsAfter",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun remembered_hostile_building_on_same_shore_keeps_mixed_connectivity() {
        val map = buildShoreToShore7pStyleMap()
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
        )
        val units = listOf(
            UnitSpawn("p1_cc", "p1", "commandCenter", tileCenter(142, 64), 180.0),
            UnitSpawn("p1_coast", "p1", "scout", tileCenter(114, 38), 180.0),
            UnitSpawn("p1_coast_n", "p1", "scout", tileCenter(114, 22), 180.0),
            UnitSpawn("p1_coast_s", "p1", "scout", tileCenter(114, 54), 180.0),
            UnitSpawn("p2_cc", "p2", "commandCenter", tileCenter(6, 38), 0.0),
        )
        val ctx = initOrFail(buildScenario("p025009-forward-hostile-building", map, players, units, shareAlliedVision = false))
        try {
            var aiCtx: AiMatchContext? = null
            ctx.registerAiController(ctx.world, "p1", object : AiController {
                override val id: String = "probe-forward"
                override fun onMatchStart(context: AiMatchContext) { aiCtx = context }
                override fun shouldRun(stepIndex: Long): Boolean = false
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
                override fun onMatchEnd() = Unit
            })
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val matchCtx = assertNotNull(aiCtx)
            val obs = ctx.observePlayer(ctx.world, "p1")

            val withoutForward = AiDomainProfile.analyze(
                context = matchCtx,
                anchorOverrides = listOf(tileCenter(142, 64)),
                observation = obs,
            )
            val withForward = AiDomainProfile.analyze(
                context = matchCtx,
                anchorOverrides = listOf(tileCenter(142, 64)),
                observation = obs,
                extraActiveHostileAnchors = listOf(tileCenter(138, 60)),
            )
            assertEquals(AiTheatreConnectivity.ALL_CROSS_SEA, withoutForward.theatreConnectivity)
            assertEquals(AiTheatreConnectivity.MIXED_LAND_AND_SEA, withForward.theatreConnectivity)
            assertTrue(withForward.hasLandRouteToAnyEnemySpawn)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun easy_ai_in_all_cross_sea_unlocks_sea_and_air_after_pre_discovery_land_factory_and_keeps_pure_land_cap() {
        val (defs, _) = corePack

        // Part A: Pure land map — EASY must stay strictly at targetBaseFactories = 1 (zero strength creep!)
        val landMap = buildMap(
            w = 70,
            h = 70,
            waterCells = emptySet(),
            pools = listOf(10 to 30, 10 to 40, 16 to 35, 60 to 30, 60 to 40),
        )
        val landPlayers = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
        )
        val landUnits = listOf(
            UnitSpawn("p1_cc", "p1", "commandCenter", tileCenter(8, 35), 0.0),
            UnitSpawn("p1_b1", "p1", "builder", tileCenter(11, 35), 0.0),
            UnitSpawn("p2_cc", "p2", "commandCenter", tileCenter(62, 35), 180.0),
        )
        val landCtx = initOrFail(buildScenario("p025009-easy-pure-land", landMap, landPlayers, landUnits, startingCredits = 4_000L))
        try {
            landCtx.registerAiController(landCtx.world, "p1", BasicSkirmishAiController(BasicAiDifficulty.EASY))
            for (step in 0L until 4_800L) {
                landCtx.advance(Step(step, 1.0, "sim-tick"))
            }
            val landObs = landCtx.observePlayer(landCtx.world, "p1")
            val landFacCount = landObs.units.count { u ->
                u.alive && u.ownerPlayerId == "p1" &&
                    u.typeId != "commandCenter" &&
                    defs[u.typeId]?.let { it.building != null && it.production != null } == true
            }
            assertTrue(
                landFacCount <= 1,
                "EASY on pure land map must remain capped at 1 combat factory, got $landFacCount",
            )
        } finally {
            landCtx.close()
        }

        // Part B: Fogged Shore-to-Shore map where EASY starts with a pre-discovery landFactory already built
        val seaMap = buildShoreToShore7pStyleMap()
        val seaPlayers = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
            Player("p6", PlayerControl.AI, "team-B"),
        )
        val seaUnits = listOf(
            UnitSpawn("p1_cc", "p1", "commandCenter", tileCenter(142, 64), 180.0),
            // Guard p1_cc so p2's first 3 hoverTanks don't end the match before p2's single EASY builder walks to the coast!
            UnitSpawn("p1_t1", "p1", "c_turret_t2_gun", tileCenter(138, 65), 180.0),
            UnitSpawn("p1_t2", "p1", "c_turret_t2_gun", tileCenter(141, 68), 180.0),
            UnitSpawn("p2_cc", "p2", "commandCenter", tileCenter(6, 38), 0.0),
            UnitSpawn("p2_b1", "p2", "builder", tileCenter(9, 38), 0.0),
            UnitSpawn("p2_lf", "p2", "landFactory", tileCenter(12, 38), 0.0),
            UnitSpawn("p2_s1", "p2", "scout", tileCenter(37, 38), 0.0),
            UnitSpawn("p2_s2", "p2", "scout", tileCenter(37, 24), 0.0),
            UnitSpawn("p2_s3", "p2", "scout", tileCenter(37, 52), 0.0),
            UnitSpawn("p6_cc", "p6", "commandCenter", tileCenter(142, 58), 180.0),
        )
        val seaCtx = initOrFail(
            buildScenario("p025009-easy-cross-sea-unlock", seaMap, seaPlayers, seaUnits, shareAlliedVision = true, startingCredits = 4_000L),
        )
        try {
            seaCtx.registerAiController(seaCtx.world, "p2", BasicSkirmishAiController(BasicAiDifficulty.EASY))

            var everBuiltSeaFactory = false
            var everBuiltAirFactory = false
            var everBuiltShip = false
            var everBuiltAir = false
            var everBuiltHover = false
            var pureLandCombatBuilt = 0
            val seenIds = HashSet<String>()

            for (step in 0L until 12_000L) {
                seaCtx.advance(Step(step, 1.0, "sim-tick"))
                if (step % 120L == 0L) {
                    val obs = seaCtx.observePlayer(seaCtx.world, "p2")
                    for (u in obs.units) {
                        if (!u.alive || u.ownerPlayerId != "p2") continue
                        if (u.typeId.startsWith("seaFactory")) everBuiltSeaFactory = true
                        if (u.typeId.startsWith("airFactory")) everBuiltAirFactory = true
                        if (seenIds.add(u.unitId)) {
                            val def = defs[u.typeId]
                            if (def != null && def.building == null && def.builder == null && u.typeId != "scout") {
                                when (AiCombatDomain.forUnit(def)) {
                                    AiCombatDomain.NAVAL -> everBuiltShip = true
                                    AiCombatDomain.AIR -> everBuiltAir = true
                                    AiCombatDomain.AMPHIBIOUS -> everBuiltHover = true
                                    AiCombatDomain.LAND -> pureLandCombatBuilt++
                                }
                            }
                        }
                    }
                }
            }
            val finalObs = seaCtx.observePlayer(seaCtx.world, "p2")
            val finalTypes = finalObs.units.filter { it.alive && it.ownerPlayerId == "p2" }.groupingBy { it.typeId }.eachCount()
            assertTrue(
                everBuiltSeaFactory,
                "EASY in ALL_CROSS_SEA must unlock seaFactory even with pre-discovery landFactory (credits=${finalObs.balance}, units=$finalTypes, blueprints=${finalObs.constructionBlueprints.map { it.desiredTypeId }})",
            )
            assertTrue(everBuiltAirFactory, "EASY in ALL_CROSS_SEA must also unlock airFactory for inland strike")
            assertTrue(everBuiltShip, "EASY in ALL_CROSS_SEA must produce naval units")
            assertTrue(everBuiltAir || everBuiltHover, "EASY in ALL_CROSS_SEA must produce air or amphibious units")
            assertEquals(0, pureLandCombatBuilt, "EASY in ALL_CROSS_SEA must stop building pure-land combat units, got $pureLandCombatBuilt")
        } finally {
            seaCtx.close()
        }
    }

    @Test
    fun shore_to_shore_7p_mixed_teams_shared_vision_end_to_end_both_shores_build_sea_and_air() {
        val map = buildShoreToShore7pStyleMap()
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
            Player("p3", PlayerControl.AI, "team-B"),
            Player("p4", PlayerControl.AI, "team-B"),
            Player("p5", PlayerControl.AI, "team-A"),
            Player("p6", PlayerControl.AI, "team-B"),
            Player("p7", PlayerControl.AI, "team-A"),
        )
        val units = buildList {
            addAll(seatUnits("p1", 142, 64))
            addAll(seatUnits("p5", 142, 10))
            addAll(seatUnits("p7", 58, 12))
            addAll(seatUnits("p2", 6, 38))
            addAll(seatUnits("p3", 6, 10))
            addAll(seatUnits("p4", 6, 64))
            addAll(seatUnits("p6", 142, 38))
        }
        val ctx = initOrFail(
            buildScenario("p025009-shore-to-shore-7p", map, players, units, shareAlliedVision = true, startingCredits = 4_000L),
        )
        try {
            ctx.registerAiController(ctx.world, "p1", BasicSkirmishAiController(BasicAiDifficulty.HARD))
            ctx.registerAiController(ctx.world, "p2", BasicSkirmishAiController(BasicAiDifficulty.EASY))
            ctx.registerAiController(ctx.world, "p3", BasicSkirmishAiController(BasicAiDifficulty.EASY))
            ctx.registerAiController(ctx.world, "p4", BasicSkirmishAiController(BasicAiDifficulty.EASY))
            ctx.registerAiController(ctx.world, "p5", BasicSkirmishAiController(BasicAiDifficulty.NORMAL))
            ctx.registerAiController(ctx.world, "p6", BasicSkirmishAiController(BasicAiDifficulty.NORMAL))
            ctx.registerAiController(ctx.world, "p7", BasicSkirmishAiController(BasicAiDifficulty.NORMAL))

            val (defs, _) = corePack
            var westEverBuiltSea = false
            var westEverBuiltAir = false
            var westEverBuiltCrossWaterUnit = false
            var eastP5EverBuiltSeaOrAir = false
            var p6Surrendered = false

            val westIds = setOf("p2", "p3", "p4")
            for (step in 0L until 18_000L) {
                if (step == 2_400L && !p6Surrendered) {
                    val outcome = ctx.observePlayer(ctx.world, "p1").matchOutcome
                    if (outcome?.statusOf("p6") != MatchPlayerStatus.ELIMINATED) {
                        ctx.submit(SurrenderAction("p6-early-elim", "p6", ctx.world))
                    }
                    p6Surrendered = true
                }
                ctx.advance(Step(step, 1.0, "sim-tick"))
                if (step % 180L == 0L) {
                    val obsA = ctx.observePlayer(ctx.world, "p1")
                    for (u in obsA.units) {
                        if (!u.alive) continue
                        if (u.ownerPlayerId == "p5" && (u.typeId.startsWith("seaFactory") || u.typeId.startsWith("airFactory"))) {
                            eastP5EverBuiltSeaOrAir = true
                        }
                    }
                    val obsB = ctx.observePlayer(ctx.world, "p2")
                    for (u in obsB.units) {
                        if (!u.alive || u.ownerPlayerId !in westIds) continue
                        if (u.typeId.startsWith("seaFactory")) westEverBuiltSea = true
                        if (u.typeId.startsWith("airFactory")) westEverBuiltAir = true
                        val def = defs[u.typeId]
                        if (def != null && def.building == null && def.builder == null && AiCombatDomain.forUnit(def).canCrossWater) {
                            westEverBuiltCrossWaterUnit = true
                        }
                    }
                }
            }

            val finalObsB = ctx.observePlayer(ctx.world, "p2")
            val westPureLandFinal = finalObsB.units.count { u ->
                if (!u.alive || u.ownerPlayerId !in westIds) return@count false
                val def = defs[u.typeId] ?: return@count false
                def.building == null && def.builder == null && u.typeId != "scout" && AiCombatDomain.forUnit(def) == AiCombatDomain.LAND
            }

            assertTrue(westEverBuiltSea, "West-shore EASY team B must build sea factories under sharedVision=true")
            assertTrue(westEverBuiltAir, "West-shore EASY team B must build air factories under sharedVision=true")
            assertTrue(westEverBuiltCrossWaterUnit, "West-shore EASY team B must produce cross-water combat units")
            assertTrue(eastP5EverBuiltSeaOrAir, "East-shore NORMAL p5 must pivot to sea/air after same-shore p6 is eliminated")
            assertTrue(
                westPureLandFinal <= 45,
                "West-shore EASY team B must NOT pile up hundreds of stranded land tanks on the beach (got $westPureLandFinal)",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun blocked_coast_in_all_cross_sea_never_causes_unbounded_overcap_factory_spam() {
        // Pure cross-sea map where the entire west coastline is building-blocked (simulating a cliff-walled
        // shoreline where seaFactory placement always returns NO_SITE_OR_BUILDER). With plenty of credits,
        // EASY AI (targetBaseFactories = 1) owning a pre-discovery landFactory may unlock at most 1 airFactory
        // and must NEVER endlessly over-build land/air factories beyond cap!
        val w = 100
        val h = 60
        val water = HashSet<Pair<Int, Int>>()
        for (r in 0 until h) {
            for (c in 28..71) {
                water += c to r
            }
        }
        val cellCount = w * h
        val landBlocked = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in water }
        val waterBlocked = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) !in water }
        val waterFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in water }
        val bldBlocked = BooleanArray(cellCount) { idx ->
            val c = idx % w
            // Block the entire coastal strip + sea tiles so seaFactory cannot find any valid coastal site
            c in 25..74
        }
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(cellCount) { idx -> if (((idx % w) to (idx / w)) in water) 2 else 1 },
            blocking = BlockingGrid(w, h, landBlocked),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount)),
            overCliffBlockingOverride = BlockingGrid(w, h, landBlocked),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount)),
            resourcePoolsOverride = BooleanArray(cellCount),
            buildingBlockedOverride = bldBlocked,
            waterCellsOverride = waterFlags,
            nativeLiquidCellsOverride = waterFlags,
            cliffCellsOverride = BooleanArray(cellCount),
            triggerInfo = MapTriggerInfo(mapType = "skirmish", properties = emptyMap()),
        )
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
        )
        val units = listOf(
            UnitSpawn("p1_cc", "p1", "commandCenter", tileCenter(88, 30), 180.0),
            UnitSpawn("p1_aa1", "p1", "c_antiAirTurret", tileCenter(85, 28), 180.0),
            UnitSpawn("p1_aa2", "p1", "c_antiAirTurret", tileCenter(85, 32), 180.0),
            UnitSpawn("p2_cc", "p2", "commandCenter", tileCenter(10, 30), 0.0),
            UnitSpawn("p2_b1", "p2", "builder", tileCenter(13, 30), 0.0),
            UnitSpawn("p2_lf", "p2", "landFactory", tileCenter(10, 24), 0.0),
            UnitSpawn("p2_s1", "p2", "scout", tileCenter(27, 30), 0.0),
            UnitSpawn("p2_s2", "p2", "scout", tileCenter(27, 15), 0.0),
            UnitSpawn("p2_s3", "p2", "scout", tileCenter(27, 45), 0.0),
        )
        val ctx = initOrFail(
            buildScenario("p025009-blocked-coast-no-overcap", map, players, units, startingCredits = 4_000L),
        )
        try {
            ctx.registerAiController(ctx.world, "p2", BasicSkirmishAiController(BasicAiDifficulty.EASY))
            val (defs, _) = corePack
            var peakFactories = 0
            var everBuiltAirFactory = false
            for (step in 0L until 9_000L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                if (step % 180L == 0L) {
                    val obs = ctx.observePlayer(ctx.world, "p2")
                    var facCount = 0
                    for (u in obs.units) {
                        if (!u.alive || u.ownerPlayerId != "p2" || u.typeId == "commandCenter") continue
                        if (defs[u.typeId]?.let { it.building != null && it.production != null } == true) {
                            facCount += 1
                            if (u.typeId.startsWith("airFactory")) everBuiltAirFactory = true
                        }
                    }
                    if (facCount > peakFactories) peakFactories = facCount
                }
            }
            assertTrue(everBuiltAirFactory, "EASY AI on cliff-walled cross-sea coast should still unlock 1 airFactory")
            assertTrue(
                peakFactories <= 2,
                "EASY AI with blocked seaFactory coast must cap at pre-existing landFactory + 1 airFactory (<= 2), got $peakFactories",
            )
        } finally {
            ctx.close()
        }
    }
}
