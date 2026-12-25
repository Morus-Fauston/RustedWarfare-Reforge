package com.rustedwarfare.reforge.core.sim.primitives

import com.rustedwarfare.reforge.core.ai.AiCommandSink
import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.BlueprintPlacementRequest
import com.rustedwarfare.reforge.core.sim.BuildAction
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CombatTestContent
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.MatchMessageChannel
import com.rustedwarfare.reforge.core.sim.MatchOutcomeKind
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.ObjectiveStatus
import com.rustedwarfare.reforge.core.sim.OfflineSandboxHost
import com.rustedwarfare.reforge.core.sim.PlaceBlueprintAction
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProduceAction
import com.rustedwarfare.reforge.core.content.ReadOnlyTestContentPacks
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.ScenarioSubWorld
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.executePrimitiveTextFromScript
import com.rustedwarfare.reforge.core.sim.observePlayer
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EngP040002OrderDiplomacyTileSetAndOutcomeTest {

    private fun tileSetForTest(): TileSetDefinition = TileSetDefinition(
        firstGid = 1,
        name = "terrain",
        tileWidth = 20,
        tileHeight = 20,
        imagePath = Path.of("terrain.png"),
        blockedTileIds = setOf(2),
        tileCount = 8,
        columns = 4,
        resourcePoolTileIds = setOf(5),
        waterTileIds = setOf(1),
        waterBridgeTileIds = setOf(3),
        hoverBlockedTileIds = setOf(2),
        overCliffBlockedTileIds = setOf(2),
        buildingBlockedTileIds = setOf(2),
    )

    private fun testMap(
        w: Int = 30,
        h: Int = 20,
        objects: List<MapObjectDefinition> = emptyList(),
        groundGids: IntArray = IntArray(w * h) { 1 }, // local 0 = land
        itemsGids: IntArray = IntArray(w * h) { 0 },
    ): MapDefinition {
        val ts = listOf(tileSetForTest())
        val landBlocked = BooleanArray(w * h) { i ->
            val gLocal = groundGids[i] - 1
            val iLocal = itemsGids[i] - 1
            val isWater = gLocal == 1
            val isBridge = iLocal == 3
            (isWater && !isBridge) || gLocal == 2
        }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = ts,
            groundGids = groundGids,
            blocking = BlockingGrid(w, h, landBlocked),
            visualLayers = listOf(
                MapVisualLayer("Ground", MapVisualLayerKind.GROUND, groundGids),
                MapVisualLayer("Items", MapVisualLayerKind.ITEMS, itemsGids),
            ),
            mapObjects = objects,
        )
    }

    private val fullUnitDefs by lazy {
        val root = ReadOnlyTestContentPacks.publicFixturesRoot().resolve("phase-seven-sandbox/json/package")
        ReadOnlyTestContentPacks.loadStaticPack(root).units
    }

    private fun initContext(scenario: Scenario): SimulationContext =
        when (val res = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> res.context
            is InitResult.Rejected -> error("Scenario init rejected: ${res.error.code} - ${res.error.message}")
        }

    private fun baseScenario(
        map: MapDefinition = testMap(),
        players: List<Player> = listOf(
            Player("p1", PlayerControl.LOCAL, "blue"),
            Player("p2", PlayerControl.AI, "red"),
        ),
        units: List<UnitSpawn> = emptyList(),
        fog: KnowledgeRules? = null,
        winMode: MatchWinMode = MatchWinMode.SANDBOX,
    ): Scenario {
        val sample = CombatTestContent.scenario()
        val objectIds = units.withIndex().associate { (i, u) -> u.unitId to (i + 1L) }
        return sample.copy(
            map = map,
            unitDefinitions = fullUnitDefs,
            players = players,
            units = units,
            automaticVision = fog,
            combatContract = CombatContract(
                worldSeed = 777,
                initialFrameCounter = -1,
                unitObjectIds = objectIds,
                nextObjectId = (units.size + 100L),
            ),
            economyContract = EconomyContract(players.associate { it.playerId to 10_000L }),
            matchRulesContract = MatchRulesContract(winMode = winMode),
            subWorlds = emptyList(),
            defaultWorldId = Scenario.DEFAULT_SUB_WORLD_ID,
        )
    }

    @Test
    fun orderMovesAttacksPatrolsGuardsAndStopsAcrossSubWorldsSafely() {
        val wpMain = MapObjectDefinition(1, "wp_east", MapObjectKind.WAYPOINT, shape = MapObjectShape.Point(420.0, 180.0))
        val wpSub = MapObjectDefinition(2, "wp_bunker", MapObjectKind.WAYPOINT, shape = MapObjectShape.Point(220.0, 120.0))
        val mainMap = testMap(30, 20, listOf(wpMain))
        val subMap = testMap(20, 15, listOf(wpSub))
        val base = CombatTestContent.scenario()
        val spawns = listOf(
            UnitSpawn("t1", "p1", "c_tank", Position(80.0, 180.0), 0.0, worldId = "main"),
            UnitSpawn("t2", "p1", "c_tank", Position(80.0, 210.0), 0.0, worldId = "main"),
            UnitSpawn("sub_t1", "p1", "c_tank", Position(60.0, 120.0), 0.0, worldId = "bunker"),
        )
        val scenario = base.copy(
            map = mainMap,
            unitDefinitions = fullUnitDefs,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "blue"),
                Player("p2", PlayerControl.AI, "red"),
            ),
            units = spawns,
            combatContract = CombatContract(
                worldSeed = 777,
                initialFrameCounter = -1,
                unitObjectIds = mapOf("t1" to 1L, "t2" to 2L, "sub_t1" to 3L),
                nextObjectId = 100L,
            ),
            economyContract = EconomyContract(mapOf("p1" to 5_000L, "p2" to 5_000L)),
            subWorlds = listOf(
                ScenarioSubWorld("main", mainMap, wakeOnEnter = false),
                ScenarioSubWorld("bunker", subMap, wakeOnEnter = false),
            ),
            defaultWorldId = "main",
        )
        val ctx = initContext(scenario)
        try {
            // Order targeting @main:wp_east with cross-world @e[world=*,owner=p1]: only main units accept,
            // bunker unit MUST NOT receive foreign main coordinates (420, 180 > bunker width 400).
            val rMove = ctx.executePrimitiveTextFromScript("order @e[world=*,owner=p1] move @main:wp_east")
            assertEquals(SandboxCommandStatus.APPLIED, rMove.status)
            assertEquals(setOf("t1", "t2"), rMove.affectedUnitIds.toSet())

            for (s in 0L until 90L) ctx.advance(Step(s, 1.0, "sim-tick"))
            val mainUnits = ctx.observePlayer(ctx.world, "p1", "main").units.associateBy { it.unitId }
            val subUnits = ctx.observePlayer(ctx.world, "p1", "bunker").units.associateBy { it.unitId }
            assertTrue(mainUnits.getValue("t1").position.x > 110.0, "t1 must advance east via shared flow: ${mainUnits.getValue("t1").position}")
            assertTrue(mainUnits.getValue("t2").position.x > 110.0, "t2 must advance east via shared flow: ${mainUnits.getValue("t2").position}")
            assertEquals(60.0, subUnits.getValue("sub_t1").position.x, 1e-6, "bunker unit must remain untouched")

            // Attack-move, patrol, guard, and stop
            val rAtk = ctx.executePrimitiveTextFromScript("order @e[world=main,owner=p1] attack-move 460 180")
            assertEquals(SandboxCommandStatus.APPLIED, rAtk.status)
            ctx.advance(Step(90L, 1.0, "sim-tick"))
            assertEquals(UnitTaskKind.ATTACK_MOVE, ctx.observePlayer(ctx.world, "p1", "main").units.first { it.unitId == "t1" }.tasks.firstOrNull()?.kind)

            val rPatrol = ctx.executePrimitiveTextFromScript("order t1 patrol 300 100")
            assertEquals(SandboxCommandStatus.APPLIED, rPatrol.status)
            ctx.advance(Step(91L, 1.0, "sim-tick"))
            assertEquals(UnitTaskKind.PATROL, ctx.observePlayer(ctx.world, "p1", "main").units.first { it.unitId == "t1" }.tasks.firstOrNull()?.kind)

            val rGuard = ctx.executePrimitiveTextFromScript("order t2 guard t1")
            assertEquals(SandboxCommandStatus.APPLIED, rGuard.status)
            ctx.advance(Step(92L, 1.0, "sim-tick"))
            assertEquals(UnitTaskKind.GUARD, ctx.observePlayer(ctx.world, "p1", "main").units.first { it.unitId == "t2" }.tasks.firstOrNull()?.kind)

            val rStop = ctx.executePrimitiveTextFromScript("order @e[world=main,owner=p1] stop")
            assertEquals(SandboxCommandStatus.APPLIED, rStop.status)
            ctx.advance(Step(93L, 1.0, "sim-tick"))
            assertTrue(ctx.observePlayer(ctx.world, "p1", "main").units.first { it.unitId == "t1" }.tasks.isEmpty())
        } finally {
            ctx.close()
        }
    }

    @Test
    fun allyTogglesCombatTargetingAndSharedFogVision() {
        val fog = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true)
        val scenario = baseScenario(
            fog = fog,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "blue"),
                Player("p2", PlayerControl.AI, "red"),
                Player("p3", PlayerControl.AI, "green"),
            ),
            units = listOf(
                UnitSpawn("p1_tank", "p1", "c_tank", Position(100.0, 100.0), 0.0),
                UnitSpawn("p2_tank", "p2", "c_tank", Position(150.0, 100.0), 180.0),
                UnitSpawn("p2_far", "p2", "c_tank", Position(500.0, 300.0), 0.0),
            ),
        )
        val ctx = initContext(scenario)
        try {
            // Initially hostile: p1 does not see p2_far under fog, and p1_tank & p2_tank shoot each other.
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val obsBefore = ctx.observePlayer(ctx.world, "p1")
            assertFalse("p2" in obsBefore.alliedPlayerIds)
            assertTrue(obsBefore.units.none { it.unitId == "p2_far" }, "Hostile p2_far must be hidden in fog")

            // Ally p1 and p2 -> shared vision reveals p2_far immediately and firing stops!
            val rAlly = ctx.executePrimitiveTextFromScript("ally p1 p2 allied")
            assertEquals(SandboxCommandStatus.APPLIED, rAlly.status)
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            val obsAllied = ctx.observePlayer(ctx.world, "p1")
            assertTrue("p2" in obsAllied.alliedPlayerIds, "p2 must now be allied with p1")
            assertTrue(obsAllied.units.any { it.unitId == "p2_far" }, "Shared allied fog vision must reveal p2_far")
            val hp1Before = obsAllied.units.first { it.unitId == "p1_tank" }.health!!
            val hp2Before = obsAllied.units.first { it.unitId == "p2_tank" }.health!!
            for (s in 2L until 25L) ctx.advance(Step(s, 1.0, "sim-tick"))
            val obsAfterPeace = ctx.observePlayer(ctx.world, "p1")
            assertEquals(hp1Before, obsAfterPeace.units.first { it.unitId == "p1_tank" }.health!!, 1e-6)
            assertEquals(hp2Before, obsAfterPeace.units.first { it.unitId == "p2_tank" }.health!!, 1e-6)

            // Betrayal: ally p1 p2 hostile -> combat resumes and damage occurs!
            val rHostile = ctx.executePrimitiveTextFromScript("ally p1 p2 hostile")
            assertEquals(SandboxCommandStatus.APPLIED, rHostile.status)
            for (s in 25L until 95L) ctx.advance(Step(s, 1.0, "sim-tick"))
            val obsAfterWar = ctx.observePlayer(ctx.world, "p1")
            assertFalse("p2" in obsAfterWar.alliedPlayerIds)
            val hp1War = obsAfterWar.units.firstOrNull { it.unitId == "p1_tank" }?.health ?: 0.0
            val hp2War = obsAfterWar.units.firstOrNull { it.unitId == "p2_tank" }?.health ?: 0.0
            assertTrue(hp1War < hp1Before || hp2War < hp2Before, "Hostile betrayal must resume combat")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun ruleDisableAiForbidBuildAndOutcomeSettleDeterministically() {
        var aiSteps = 0
        val countingAi = object : AiController {
            override val id: String = "counting-ai"
            override fun shouldRun(stepIndex: Long): Boolean = true
            override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                aiSteps++
            }
        }
        val scenario = baseScenario(
            units = listOf(
                UnitSpawn("p1_builder", "p1", "builder", Position(120.0, 120.0), 0.0),
                UnitSpawn("p1_factory", "p1", "landFactory", Position(200.0, 120.0), 0.0),
                UnitSpawn("p2_tank", "p2", "c_tank", Position(420.0, 120.0), 0.0),
            ),
            winMode = MatchWinMode.SANDBOX,
        )
        val ctx = initContext(scenario)
        try {
            ctx.registerAiController(ctx.world, "p2", countingAi)
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            assertEquals(1, aiSteps)

            // Disable p2 AI
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("rule disableAi p2 true").status)
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            ctx.advance(Step(2L, 1.0, "sim-tick"))
            assertEquals(1, aiSteps, "Disabled AI seat must not run")

            // Re-enable p2 AI
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("rule disableAi p2 false").status)
            ctx.advance(Step(3L, 1.0, "sim-tick"))
            assertEquals(2, aiSteps, "Re-enabled AI seat must resume")

            // Forbid building `landFactory` and producing `c_tank` for p1
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("rule forbid_build add owner=p1 landFactory").status)
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("rule forbid_build add c_tank").status)
            val obsForbid = ctx.observePlayer(ctx.world, "p1")
            assertTrue("landFactory" in obsForbid.forbiddenBuildTypes)
            assertTrue("c_tank" in obsForbid.forbiddenBuildTypes)

            val rejBp = ctx.submit(
                PlaceBlueprintAction(
                    actionId = "bp-forbid",
                    actorPlayerId = "p1",
                    world = ctx.world,
                    placements = listOf(BlueprintPlacementRequest(desiredTypeId = "landFactory", target = Position(120.0, 220.0))),
                ),
            )
            assertEquals("build-forbidden", assertIs<ActionResult.Rejected>(rejBp).error.code)

            val rejBuild = ctx.submit(
                BuildAction(
                    actionId = "bld-forbid",
                    actorPlayerId = "p1",
                    unitId = "p1_builder",
                    buildingTypeId = "landFactory",
                    target = Position(120.0, 220.0),
                    buildingNonce = "00000000000000000000000000000010",
                    world = ctx.world,
                ),
            )
            assertEquals("build-forbidden", assertIs<ActionResult.Rejected>(rejBuild).error.code)

            val rejProd = ctx.submit(
                ProduceAction("prod-forbid", "p1", "p1_factory", "c_tank", "00000000000000000000000000000001", ctx.world),
            )
            assertEquals("build-forbidden", assertIs<ActionResult.Rejected>(rejProd).error.code)

            // Clear forbid_build -> allowed again
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("rule forbid_build clear").status)
            val okProd = ctx.submit(
                ProduceAction("prod-ok", "p1", "p1_factory", "c_tank", "00000000000000000000000000000002", ctx.world),
            )
            assertIs<ActionResult.Accepted>(okProd)

            // Direct outcome settlement even in SANDBOX mode
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("outcome victory p1").status)
            val obsEnd = ctx.observePlayer(ctx.world, "p1")
            val outcome = assertNotNull(obsEnd.matchOutcome)
            assertTrue(outcome.isFinished)
            assertEquals(MatchOutcomeKind.TEAM_VICTORY, outcome.kind)
            assertTrue("p1" in outcome.winningPlayerIds)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun tileSetMultiLayerRebakeThreeTierConflictAndTerrainRevision() {
        val bridgeRegion = MapObjectDefinition(
            uid = 1,
            name = "bridge_span",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(200.0, 100.0, 60.0, 40.0), // cols 10..12, rows 5..6
        )
        val w = 30
        val h = 20
        val ground = IntArray(w * h) { 1 } // land
        val items = IntArray(w * h) { 0 }
        // Make cols 10..12, rows 5..6 a water river with bridge items (localId 3 -> gid 4)
        for (r in 5..6) {
            for (c in 10..12) {
                ground[r * w + c] = 2 // localId 1 = water
                items[r * w + c] = 4 // localId 3 = waterBridge
            }
        }
        val fog = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false)
        val scenario = baseScenario(
            map = testMap(w, h, listOf(bridgeRegion), ground, items),
            fog = fog,
            units = listOf(
                UnitSpawn("bridge_tank", "p1", "c_tank", Position(230.0, 110.0), 0.0),
                UnitSpawn("bridge_heli", "p1", "helicopter", Position(230.0, 130.0), 0.0),
            ),
        )
        val ctx = initContext(scenario)
        try {
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val revBefore = assertNotNull(ctx.observePlayer(ctx.world, "p1").knowledge).terrainRevision
            assertTrue(ctx.observePlayer(ctx.world, "p1").isKnownTerrainPassable(11, 5, MovementType.LAND))

            // 1. Default on_conflict=reject must atomically reject entire bridge_span (0 cells mutated)
            val rej = ctx.executePrimitiveTextFromScript("tile set @bridge_span ground=terrain:1 items=clear")
            assertEquals(SandboxCommandStatus.REJECTED, rej.status)
            assertEquals("tile-conflict-rejected", rej.code)
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            assertEquals(0L, ctx.observePlayer(ctx.world, "p1").tileDeltaRevision)

            // 2. on_conflict=push pushes land tank onto adjacent legal land cell & clears bridge into water
            val pushRes = ctx.executePrimitiveTextFromScript("tile set @bridge_span ground=terrain:1,0 items=clear on_conflict=push")
            assertEquals(SandboxCommandStatus.APPLIED, pushRes.status)
            ctx.advance(Step(2L, 1.0, "sim-tick"))
            val obsAfterPush = ctx.observePlayer(ctx.world, "p1")
            assertEquals(1L, obsAfterPush.tileDeltaRevision)
            assertTrue(obsAfterPush.tileDeltas.size == 6, "3x2 bridge span = 6 cells")
            assertTrue(assertNotNull(obsAfterPush.knowledge).terrainRevision > revBefore, "terrainRevision must bump on tile set")
            assertFalse(obsAfterPush.isKnownTerrainPassable(11, 5, MovementType.LAND), "Blown bridge cell must now block LAND")
            assertTrue(obsAfterPush.isKnownTerrainPassable(11, 5, MovementType.WATER), "Blown bridge cell must allow WATER")
            val pushedTank = obsAfterPush.units.first { it.unitId == "bridge_tank" }
            assertTrue(pushedTank.alive, "Pushed tank must survive")
            assertTrue(
                pushedTank.position.x < 200.0 || pushedTank.position.x >= 260.0 ||
                    pushedTank.position.y < 100.0 || pushedTank.position.y >= 140.0,
                "Pushed tank must relocate outside blocked water span: ${pushedTank.position}",
            )
            // Helicopter (AIR) was never conflicted and stays right over the river
            assertTrue(obsAfterPush.units.first { it.unitId == "bridge_heli" }.alive)

            // 3. Rebuild bridge via items=terrain:3,0 then spawn a tank on it & test on_conflict=destroy
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("tile set @bridge_span ground=terrain:1 items=terrain:3").status)
            ctx.advance(Step(3L, 1.0, "sim-tick"))
            assertTrue(ctx.observePlayer(ctx.world, "p1").isKnownTerrainPassable(11, 5, MovementType.LAND))
            val spawnRes = ctx.executePrimitiveTextFromScript("spawn c_tank 230 110 p1")
            assertEquals(SandboxCommandStatus.APPLIED, spawnRes.status)
            val victimId = assertNotNull(spawnRes.unitId)
            ctx.advance(Step(4L, 1.0, "sim-tick"))
            assertTrue(ctx.observePlayer(ctx.world, "p1").units.any { it.unitId == victimId && it.alive })

            assertEquals(
                SandboxCommandStatus.APPLIED,
                ctx.executePrimitiveTextFromScript("tile set @bridge_span ground=terrain:1 items=clear on_conflict=destroy").status,
            )
            ctx.advance(Step(5L, 1.0, "sim-tick"))
            val obsDestroy = ctx.observePlayer(ctx.world, "p1")
            val victimAfter = obsDestroy.units.firstOrNull { it.unitId == victimId }
            assertTrue(victimAfter == null || !victimAfter.alive, "on_conflict=destroy must destroy non-air unit on blocked tile")
            assertTrue(obsDestroy.units.first { it.unitId == "bridge_heli" }.alive, "AIR unit must remain unharmed")

            // 4. Static building conflict under push must still reject atomically
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("spawn landFactory 100 100 p1").status)
            ctx.advance(Step(6L, 1.0, "sim-tick"))
            val bldPushRej = ctx.executePrimitiveTextFromScript("tile set 5 5 ground=terrain:2 on_conflict=push")
            assertEquals(SandboxCommandStatus.REJECTED, bldPushRej.status)
            assertEquals("tile-conflict-building", bldPushRej.code)

            // 5. Explicit semantics=resource_pool override works
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("tile set 2 2 semantics=resource_pool").status)
            ctx.advance(Step(7L, 1.0, "sim-tick"))
            assertTrue(ctx.observePlayer(ctx.world, "p1").hasKnownResourcePool(2, 2))
        } finally {
            ctx.close()
        }
    }

    @Test
    fun messageChannelsAudienceFilteringAndObjectiveTable() {
        val scenario = baseScenario(
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "blue"),
                Player("p2", PlayerControl.LOCAL, "red"),
            ),
            units = listOf(UnitSpawn("u1", "p1", "c_tank", Position(100.0, 100.0), 0.0)),
        )
        val ctx = initContext(scenario)
        try {
            assertEquals(
                SandboxCommandStatus.APPLIED,
                ctx.executePrimitiveTextFromScript("""msg all "Global Alert" channel=banner duration=2s""").status,
            )
            assertEquals(
                SandboxCommandStatus.APPLIED,
                ctx.executePrimitiveTextFromScript("""msg player:p1 "Secret Blue Intel" channel=feed""").status,
            )
            assertEquals(
                SandboxCommandStatus.APPLIED,
                ctx.executePrimitiveTextFromScript("""objective set obj1 active "Capture East Bridge"""").status,
            )
            assertEquals(
                SandboxCommandStatus.APPLIED,
                ctx.executePrimitiveTextFromScript("""objective set obj2 active "Hold Main Base"""").status,
            )
            assertEquals(
                SandboxCommandStatus.APPLIED,
                ctx.executePrimitiveTextFromScript("""objective set obj1 completed "Bridge Secured"""").status,
            )
            ctx.advance(Step(0L, 1.0, "sim-tick"))

            val p1Obs = ctx.observePlayer(ctx.world, "p1")
            val p2Obs = ctx.observePlayer(ctx.world, "p2")
            assertEquals(2, p1Obs.authoritativeMessages.size)
            assertEquals(MatchMessageChannel.BANNER, p1Obs.authoritativeMessages[0].channel)
            assertEquals(120, p1Obs.authoritativeMessages[0].durationTicks)
            assertEquals("Global Alert", p1Obs.authoritativeMessages[0].text)
            assertEquals(MatchMessageChannel.FEED, p1Obs.authoritativeMessages[1].channel)
            assertEquals("Secret Blue Intel", p1Obs.authoritativeMessages[1].text)

            // p2 must only see Global Alert, never p1's private message
            assertEquals(1, p2Obs.authoritativeMessages.size)
            assertEquals("Global Alert", p2Obs.authoritativeMessages[0].text)

            // Objective order preserved on in-place update
            assertEquals(listOf("obj1", "obj2"), p1Obs.objectives.map { it.id })
            assertEquals(ObjectiveStatus.COMPLETED, p1Obs.objectives[0].status)
            assertEquals("Bridge Secured", p1Obs.objectives[0].text)

            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("objective clear obj1").status)
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            assertEquals(listOf("obj2"), ctx.observePlayer(ctx.world, "p1").objectives.map { it.id })
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("objective clear *").status)
            ctx.advance(Step(2L, 1.0, "sim-tick"))
            assertTrue(ctx.observePlayer(ctx.world, "p1").objectives.isEmpty())
        } finally {
            ctx.close()
        }
    }

    @Test
    fun authoritativeOrderActionIdsAreDeterministicAcrossIndependentSessions() {
        fun runOnce(): List<String> {
            val sc = baseScenario(
                players = listOf(Player("p1", PlayerControl.LOCAL, "blue")),
                units = listOf(
                    UnitSpawn("t1", "p1", "c_tank", Position(100.0, 100.0), 0.0),
                    UnitSpawn("t2", "p1", "c_tank", Position(100.0, 140.0), 0.0),
                ),
            )
            val ctx = initContext(sc)
            return try {
                assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("order @e[owner=p1] move 260 120").status)
                ctx.advance(Step(0L, 1.0, "sim-tick"))
                ctx.observePlayer(ctx.world, "p1").actionResults.map { it.actionId }
            } finally {
                ctx.close()
            }
        }
        val first = runOnce()
        val second = runOnce()
        assertTrue(first.size >= 2)
        assertEquals(first, second, "Order actionIds must be 100% deterministic across independent sessions")
    }
}
