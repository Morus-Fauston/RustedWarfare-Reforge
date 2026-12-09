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
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

internal object EngP025009MaritimeTestSupport {
    val corePack: Pair<Map<String, com.rustedwarfare.reforge.core.content.UnitDefinition>, MaintenanceContract> by lazy {
        val loaded = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        val requiredIds = MaintenanceContract.requiredBuildingTypeIds(loaded.units)
        val prices = requiredIds.associateWith { id ->
            val def = loaded.units.getValue(id)
            def.siteConstruction?.price ?: def.construction?.price ?: def.build?.price ?: 1000L
        }
        loaded.units to MaintenanceContract(prices)
    }

    fun buildMap(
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
            imagePath = Paths.get("dummy.png"),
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

    fun buildShoreToShore7pStyleMap(): MapDefinition {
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
            12 to 8, 16 to 12,
            12 to 36, 16 to 40,
            12 to 62, 16 to 66,
            58 to 14, 75 to 38,
            136 to 8, 132 to 12,
            136 to 36, 132 to 40,
            136 to 62, 132 to 66,
        )
        return buildMap(w, h, water, pools)
    }

    fun buildScenario(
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

    fun initOrFail(scenario: Scenario): SimulationContext =
        when (val res = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> res.context
            is InitResult.Rejected -> error("Init rejected for ${scenario.scenarioId}: ${res.error}")
        }

    fun tileCenter(c: Int, r: Int): Position = Position(c * 20.0 + 10.0, r * 20.0 + 10.0)

    fun seatUnits(playerId: String, col: Int, row: Int): List<UnitSpawn> = listOf(
        UnitSpawn("${playerId}_cc", playerId, "commandCenter", tileCenter(col, row), 0.0),
        UnitSpawn("${playerId}_b1", playerId, "builder", tileCenter(col + if (col < 75) 3 else -3, row), 0.0),
    )
}

@Tag("heavy-bench")
class EngP025009Maritime7pHeavyStressTest {

    @Test
    fun shore_to_shore_7p_mixed_teams_shared_vision_end_to_end_both_shores_build_sea_and_air() {
        val map = EngP025009MaritimeTestSupport.buildShoreToShore7pStyleMap()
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
            addAll(EngP025009MaritimeTestSupport.seatUnits("p1", 142, 64))
            addAll(EngP025009MaritimeTestSupport.seatUnits("p5", 142, 10))
            addAll(EngP025009MaritimeTestSupport.seatUnits("p7", 58, 12))
            addAll(EngP025009MaritimeTestSupport.seatUnits("p2", 6, 38))
            addAll(EngP025009MaritimeTestSupport.seatUnits("p3", 6, 10))
            addAll(EngP025009MaritimeTestSupport.seatUnits("p4", 6, 64))
            addAll(EngP025009MaritimeTestSupport.seatUnits("p6", 142, 38))
        }
        val ctx = EngP025009MaritimeTestSupport.initOrFail(
            EngP025009MaritimeTestSupport.buildScenario(
                "p025009-shore-to-shore-7p",
                map,
                players,
                units,
                shareAlliedVision = true,
                startingCredits = 4_000L,
            ),
        )
        try {
            ctx.registerAiController(ctx.world, "p1", BasicSkirmishAiController(BasicAiDifficulty.HARD))
            ctx.registerAiController(ctx.world, "p2", BasicSkirmishAiController(BasicAiDifficulty.EASY))
            ctx.registerAiController(ctx.world, "p3", BasicSkirmishAiController(BasicAiDifficulty.EASY))
            ctx.registerAiController(ctx.world, "p4", BasicSkirmishAiController(BasicAiDifficulty.EASY))
            ctx.registerAiController(ctx.world, "p5", BasicSkirmishAiController(BasicAiDifficulty.NORMAL))
            ctx.registerAiController(ctx.world, "p6", BasicSkirmishAiController(BasicAiDifficulty.NORMAL))
            ctx.registerAiController(ctx.world, "p7", BasicSkirmishAiController(BasicAiDifficulty.NORMAL))

            val (defs, _) = EngP025009MaritimeTestSupport.corePack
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
}
