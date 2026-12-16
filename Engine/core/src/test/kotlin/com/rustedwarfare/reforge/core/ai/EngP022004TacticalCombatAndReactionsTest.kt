package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.*

private class RecordingAiControllerProxy(
    val delegate: BasicSkirmishAiController,
) : AiController {
    override val id: String get() = delegate.id

    var groupAttackMoveCalls: Int = 0
    var groupMoveCalls: Int = 0
    var standaloneAttackMoveCalls: Int = 0
    var surrenderCalls: Int = 0
    val submittedActions = ArrayList<Action>()
    val acceptedProduceByType = LinkedHashMap<String, Int>()
    val rejectedReasons = LinkedHashMap<String, Int>()
    val groupTargets = ArrayList<Position>()
    val groupAttackMoveUnits = ArrayList<List<String>>()

    override fun onMatchStart(context: AiMatchContext) = delegate.onMatchStart(context)

    override fun shouldRun(stepIndex: Long): Boolean = delegate.shouldRun(stepIndex)

    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
        val wrappedSink = object : AiCommandSink by sink {
            override val world: WorldHandle get() = sink.world
            override val playerId: String get() = sink.playerId
            override fun nextActionId(prefix: String): String = sink.nextActionId(prefix)

            override fun submit(action: Action): ActionResult {
                if (action is SurrenderAction) surrenderCalls += 1
                if (action is AttackMoveAction) standaloneAttackMoveCalls += 1
                submittedActions += action
                val res = sink.submit(action)
                if (res is ActionResult.Accepted && action is ProduceAction) {
                    acceptedProduceByType[action.productionTypeId] = (acceptedProduceByType[action.productionTypeId] ?: 0) + 1
                } else if (res is ActionResult.Rejected) {
                    val key = "${action::class.simpleName}:${res.error.code}"
                    rejectedReasons[key] = (rejectedReasons[key] ?: 0) + 1
                }
                return res
            }

            override fun submitGroupMove(
                unitIds: Collection<String>,
                target: Position,
                cohortEscort: Boolean,
                append: Boolean,
            ): List<ActionResult> {
                groupMoveCalls += 1
                groupTargets += target
                return sink.submitGroupMove(unitIds, target, cohortEscort, append)
            }

            override fun submitGroupAttackMove(
                unitIds: Collection<String>,
                target: Position,
                cohortEscort: Boolean,
                append: Boolean,
            ): List<ActionResult> {
                groupAttackMoveCalls += 1
                groupTargets += target
                groupAttackMoveUnits += unitIds.toList()
                return sink.submitGroupAttackMove(unitIds, target, cohortEscort, append)
            }
        }
        delegate.onStep(observation, wrappedSink)
    }

    override fun onMatchEnd() = delegate.onMatchEnd()
}

class EngP022004TacticalCombatAndReactionsTest {

    private fun loadBuiltInCore(): Pair<Map<String, UnitDefinition>, MaintenanceContract> {
        val pack = when (val loaded = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> loaded.value
            is ContentResult.Failure -> fail("Failed to load built-in reforge:core: ${loaded.error}")
        }
        val requiredIds = MaintenanceContract.requiredBuildingTypeIds(pack.units)
        val prices = requiredIds.associateWith { id ->
            val def = pack.units.getValue(id)
            def.siteConstruction?.price ?: def.construction?.price ?: def.build?.price ?: 1000L
        }
        return pack.units to MaintenanceContract(prices)
    }

    private fun buildMap(
        w: Int = 64,
        h: Int = 64,
        resourcePools: Set<Pair<Int, Int>> = emptySet(),
        waterCells: Set<Pair<Int, Int>> = emptySet(),
        cliffCells: Set<Pair<Int, Int>> = emptySet(),
    ): MapDefinition {
        val cellCount = w * h
        val landBlocked = BooleanArray(cellCount) { idx ->
            val cell = (idx % w) to (idx / w)
            cell in waterCells || cell in cliffCells
        }
        val waterBlocked = BooleanArray(cellCount) { idx ->
            val cell = (idx % w) to (idx / w)
            cell !in waterCells
        }
        val hoverBlocked = BooleanArray(cellCount) { idx ->
            val cell = (idx % w) to (idx / w)
            cell in cliffCells
        }
        val overCliffBlocked = BooleanArray(cellCount) { idx ->
            val cell = (idx % w) to (idx / w)
            cell in waterCells
        }
        val overCliffWaterBlocked = BooleanArray(cellCount) { false }
        val poolFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in resourcePools }
        val bldBlocked = BooleanArray(cellCount) { false }
        val waterFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in waterCells }
        val cliffFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in cliffCells }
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
                cell in cliffCells -> 3
                cell in resourcePools -> 4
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

    private fun spawn(unitId: String, typeId: String, ownerPlayerId: String, position: Position): UnitSpawn =
        UnitSpawn(unitId, ownerPlayerId, typeId, position, 0.0)

    private fun createContext(
        map: MapDefinition,
        players: List<Player>,
        units: List<UnitSpawn>,
        defs: Map<String, UnitDefinition>,
        maint: MaintenanceContract,
        startingCredits: Long = 6_000L,
        retention: TerrainRetention = TerrainRetention.MEMORY,
        nukesEnabled: Boolean = true,
        worldSeed: Int = 2026004,
    ): SimulationContext {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = "eng-p022-004-sim",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = KnowledgeRules(retention, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
            combatContract = CombatContract(worldSeed, -1, objIds, (units.size + 40).toLong()),
            economyContract = EconomyContract(players.associate { it.playerId to startingCredits }),
            maintenanceContract = maint,
            nukesEnabled = nukesEnabled,
            matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        )
        return when (val res = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> res.context
            is InitResult.Rejected -> fail("Scenario rejected: ${res.error.code} - ${res.error.message}")
        }
    }

    @Test
    fun `standard land AI vs AI develops, pushes via submitGroupAttackMove, mops up off-spawn buildings, and resolves naturally with zero SurrenderAction`() {
        val (defs, maint) = loadBuiltInCore()
        val pools = setOf(
            9 to 13, 13 to 9, 20 to 14, 14 to 20,
            42 to 46, 46 to 42,
            10 to 44, // off-spawn hidden corner pool
        )
        val map = buildMap(w = 56, h = 56, resourcePools = pools)
        val players = listOf(
            Player("p1", PlayerControl.AI, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val units = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(210.0, 210.0)),
            spawn("p1_b1", "builder", "p1", Position(170.0, 210.0)),
            spawn("p1_b2", "builder", "p1", Position(210.0, 170.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(910.0, 910.0)),
            spawn("p2_b1", "builder", "p2", Position(870.0, 910.0)),
            // Off-spawn extractor in bottom-left corner so winner must execute endgame sector mop-up!
            spawn("p2_off_ext", "extractorT1", "p2", Position(210.0, 890.0)),
        )

        val ctx = createContext(map, players, units, defs, maint, startingCredits = 6_000L)
        try {
            val p1Proxy = RecordingAiControllerProxy(BasicSkirmishAiController(BasicAiProfile.HARD))
            val p2Proxy = RecordingAiControllerProxy(BasicSkirmishAiController(BasicAiProfile.EASY))
            ctx.registerAiController(ctx.world, "p1", p1Proxy)
            ctx.registerAiController(ctx.world, "p2", p2Proxy)

            var finishedStep = -1L
            for (step in 0L until 36_000L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                val out = ctx.observePlayer(ctx.world, "p1").matchOutcome
                if (out?.isFinished == true) {
                    finishedStep = step
                    break
                }
            }

            val obs1 = ctx.observePlayer(ctx.world, "p1")
            val obs2 = ctx.observePlayer(ctx.world, "p2")
            val outcome = obs1.matchOutcome
            assertTrue(
                outcome?.isFinished == true && finishedStep >= 0L,
                "Land AI vs AI match must naturally complete within 36,000 steps (p1Credits=${obs1.credits?.toInt()} p1Prod=${p1Proxy.acceptedProduceByType} p1Rej=${p1Proxy.rejectedReasons} p1AtkCalls=${p1Proxy.groupAttackMoveCalls} p1LastTargets=${p1Proxy.groupTargets.takeLast(6).map { "(${it.x.toInt()},${it.y.toInt()})" }} p1=${obs1.units.filter { it.alive && it.ownerPlayerId == "p1" }.map { "${it.typeId}@(${it.position.x.toInt()},${it.position.y.toInt()})[hp=${it.health?.toInt()},t=${it.tasks.map { t -> t.kind }}]" }} p2=${obs2.units.filter { it.alive && it.ownerPlayerId == "p2" }.map { "${it.typeId}@(${it.position.x.toInt()},${it.position.y.toInt()})[hp=${it.health?.toInt()}]" }})",
            )
            assertTrue(
                p1Proxy.groupAttackMoveCalls >= 2,
                "Offensive squads must push using shared-flow-field submitGroupAttackMove, got ${p1Proxy.groupAttackMoveCalls}",
            )
            assertEquals(0, p1Proxy.standaloneAttackMoveCalls, "AI must never bypass submitGroupAttackMove with standalone AttackMoveAction")
            assertEquals(0, p2Proxy.standaloneAttackMoveCalls, "AI must never bypass submitGroupAttackMove with standalone AttackMoveAction")
            assertEquals(0, p1Proxy.surrenderCalls, "AI must never submit SurrenderAction")
            assertEquals(0, p2Proxy.surrenderCalls, "AI must never submit SurrenderAction")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `cross-sea island AI vs AI pushes across ocean with air, naval, and amphibious forces to natural match victory`() {
        val (defs, maint) = loadBuiltInCore()
        val waterCells = HashSet<Pair<Int, Int>>()
        for (r in 0 until 56) {
            for (c in 0 until 56) {
                val p1Island = c in 5..18 && r in 5..18
                val p2Island = c in 38..50 && r in 38..50
                if (!p1Island && !p2Island) waterCells += c to r
            }
        }
        val pools = setOf(8 to 10, 14 to 10, 14 to 15, 41 to 42, 46 to 42)
        val map = buildMap(w = 56, h = 56, resourcePools = pools, waterCells = waterCells)
        val players = listOf(
            Player("p1", PlayerControl.AI, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val units = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(230.0, 230.0)),
            spawn("p1_b1", "builder", "p1", Position(190.0, 230.0)),
            spawn("p1_b2", "builder", "p1", Position(270.0, 230.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(890.0, 890.0)),
            spawn("p2_b1", "builder", "p2", Position(850.0, 890.0)),
        )

        val ctx = createContext(map, players, units, defs, maint, startingCredits = 10_000L)
        try {
            val p1Proxy = RecordingAiControllerProxy(BasicSkirmishAiController(BasicAiProfile.HARD))
            val p2Proxy = RecordingAiControllerProxy(BasicSkirmishAiController(BasicAiProfile.EASY))
            ctx.registerAiController(ctx.world, "p1", p1Proxy)
            ctx.registerAiController(ctx.world, "p2", p2Proxy)

            for (step in 0L until 36_000L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                if (ctx.observePlayer(ctx.world, "p1").matchOutcome?.isFinished == true) {
                    break
                }
            }

            val obs1 = ctx.observePlayer(ctx.world, "p1")
            val obs2 = ctx.observePlayer(ctx.world, "p2")
            val outcome = obs1.matchOutcome
            assertTrue(
                outcome?.isFinished == true,
                "Cross-sea island AI vs AI must cross water and resolve naturally (p1Credits=${obs1.credits?.toInt()} p1Prod=${p1Proxy.acceptedProduceByType} p1Rej=${p1Proxy.rejectedReasons} p1AtkCalls=${p1Proxy.groupAttackMoveCalls} p1LastTargets=${p1Proxy.groupTargets.takeLast(6).map { "(${it.x.toInt()},${it.y.toInt()})" }} p1=${obs1.units.filter { it.alive && it.ownerPlayerId == "p1" }.map { "${it.typeId}@(${it.position.x.toInt()},${it.position.y.toInt()})[hp=${it.health?.toInt()},t=${it.tasks.map { t -> t.kind }}]" }} p2=${obs2.units.filter { it.alive && it.ownerPlayerId == "p2" }.map { "${it.typeId}@(${it.position.x.toInt()},${it.position.y.toInt()})[hp=${it.health?.toInt()}]" }})",
            )
            assertEquals(0, p1Proxy.surrenderCalls)
            assertEquals(0, p2Proxy.surrenderCalls)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `memory and hardcore fog scouting actively discovers hidden off-spawn enemy base with zero black-fog maphack`() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildMap(w = 56, h = 56, resourcePools = setOf(9 to 12, 12 to 9))
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        // p1 spawns with a decoy scout at (980, 980) that dies/stays silent while p1's real base is hidden at (960, 180) = tile (48, 9)!
        //Wait: p1's static spawn points will list both if >160px apart unless p1 starts at (960, 960) and builds/relocates or we check
        // an off-spawn extractor built by p1 in hardcore fog!
        val hiddenPos = Position(950.0, 190.0) // tile (47, 9)
        val units = listOf(
            spawn("p1_b1", "builder", "p1", Position(950.0, 950.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(210.0, 210.0)),
            spawn("p2_fac", "landFactory", "p2", Position(290.0, 210.0)),
            spawn("p2_s1", "scout", "p2", Position(250.0, 290.0)),
            spawn("p2_t1", "c_tank", "p2", Position(290.0, 290.0)),
            spawn("p2_t2", "c_tank", "p2", Position(330.0, 290.0)),
            spawn("p2_t3", "c_tank", "p2", Position(370.0, 290.0)),
        )
        val mapWithCornerPool = buildMap(w = 56, h = 56, resourcePools = setOf(9 to 12, 12 to 9, 47 to 9))

        for (retention in listOf(TerrainRetention.MEMORY, TerrainRetention.HARDCORE_FORGET)) {
            val ctx = createContext(mapWithCornerPool, players, units, defs, maint, startingCredits = 6_000L, retention = retention)
            try {
                // Before registering p2 AI, have p1_b1 walk north in black fog to build a hidden extractor at (950, 190) then get reclaimed/parked there
                ctx.advance(Step(0L, 1.0, "sim-tick"))
                ctx.submit(
                    BuildAction(
                        actionId = "p1-hidden-ext",
                        actorPlayerId = "p1",
                        unitId = "p1_b1",
                        buildingTypeId = "extractorT1",
                        target = hiddenPos,
                        buildingNonce = "000000000000000000000000000000aa",
                        world = ctx.world,
                    ),
                )
                for (step in 1L until 1_100L) {
                    ctx.advance(Step(step, 1.0, "sim-tick"))
                }
                val p2ObsStart = ctx.observePlayer(ctx.world, "p2")
                assertFalse(p2ObsStart.isCellKnown(47, 9), "Hidden enemy corner (47,9) must start unexplored under $retention")

                val p2Proxy = RecordingAiControllerProxy(BasicSkirmishAiController(BasicAiProfile.HARD))
                ctx.registerAiController(ctx.world, "p2", p2Proxy)

                var discoveredHiddenEnemy = false
                var prematurePinpointTarget = false

                for (step in 1_100L until 8_500L) {
                    val prevTargetCount = p2Proxy.groupTargets.size
                    ctx.advance(Step(step, 1.0, "sim-tick"))
                    val obs = ctx.observePlayer(ctx.world, "p2")
                    val canSeeHiddenNow = obs.units.any { it.ownerPlayerId == "p1" && hypot(it.position.x - hiddenPos.x, it.position.y - hiddenPos.y) <= 120.0 }

                    if (!discoveredHiddenEnemy && !canSeeHiddenNow) {
                        for (idx in prevTargetCount until p2Proxy.groupTargets.size) {
                            val tgt = p2Proxy.groupTargets[idx]
                            // Exact hiddenPos (950, 190) is NOT a 5x5 sector center ((4*2+1)*56/10 = 50 -> 1010, (0*2+1)*56/10 = 5 -> 110);
                            // targeting within 30px of (950, 190) before ever revealing (47, 9) would indicate black-fog maphack!
                            if (!obs.isCellKnown(47, 9) && hypot(tgt.x - hiddenPos.x, tgt.y - hiddenPos.y) <= 30.0) {
                                prematurePinpointTarget = true
                            }
                        }
                    }
                    if (canSeeHiddenNow) {
                        discoveredHiddenEnemy = true
                        break
                    }
                }

                assertFalse(prematurePinpointTarget, "AI must never pinpoint-target black-fog enemy coordinates under $retention")
                assertTrue(discoveredHiddenEnemy, "Fog scouting & sector sweep must discover hidden enemy base under $retention")
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun `base defense recall intercepts raiders and 2v2 human ally engagement lowers staging threshold to assist`() {
        val (defs, maint) = loadBuiltInCore()

        // Part A: Base/extractor perimeter defense recall
        val defMap = buildMap(w = 56, h = 56, resourcePools = setOf(14 to 12))
        val duelPlayers = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val defUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(1000.0, 1000.0)),
            spawn("p1_raider", "c_tank", "p1", Position(350.0, 250.0)), // raiding p2's extractor!
            spawn("p2_cc", "commandCenter", "p2", Position(200.0, 250.0)),
            spawn("p2_ext", "extractorT1", "p2", Position(290.0, 250.0)),
            // Only 3 tanks (< HARD squadMinUnits = 7), sitting 500px south at staging area -> must recall to defend extractor!
            spawn("p2_d1", "c_tank", "p2", Position(220.0, 720.0)),
            spawn("p2_d2", "c_tank", "p2", Position(260.0, 720.0)),
            spawn("p2_d3", "c_tank", "p2", Position(300.0, 720.0)),
        )
        val ctxDef = createContext(defMap, duelPlayers, defUnits, defs, maint, startingCredits = 500L)
        try {
            val proxy = RecordingAiControllerProxy(BasicSkirmishAiController(BasicAiProfile.HARD))
            ctxDef.registerAiController(ctxDef.world, "p2", proxy)
            for (step in 0L until 900L) {
                ctxDef.advance(Step(step, 1.0, "sim-tick"))
            }
            val obs = ctxDef.observePlayer(ctxDef.world, "p2")
            val raiderAlive = obs.units.any { it.unitId == "p1_raider" && it.alive }
            assertTrue(proxy.groupAttackMoveCalls >= 1, "Defense recall must use submitGroupAttackMove")
            assertFalse(raiderAlive, "Recalled defenders must intercept and eliminate the base raider")
        } finally {
            ctxDef.close()
        }

        // Part B: 2v2 Human Ally Combat Follow-Up
        val allyMap = buildMap(w = 64, h = 64)
        val teamPlayers = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"), // Human ally
            Player("p2", PlayerControl.AI, "teamA"),    // Friendly AI
            Player("p3", PlayerControl.LOCAL, "teamB"), // Enemy
        )
        val allyUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(200.0, 900.0)),
            spawn("p1_tank1", "heavyTank", "p1", Position(640.0, 640.0)),
            spawn("p1_tank2", "heavyTank", "p1", Position(640.0, 680.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(200.0, 200.0)),
            spawn("p2_fac", "landFactory", "p2", Position(280.0, 200.0)),
            // Only 3 c_tanks + 1 dedicated scout -> below HARD squadMinUnits=7 & squadMinTotalValue=4200, UNTIL human ally engages!
            spawn("p2_s1", "scout", "p2", Position(200.0, 280.0)),
            spawn("p2_s2", "scout", "p2", Position(230.0, 280.0)),
            spawn("p2_t1", "c_tank", "p2", Position(340.0, 240.0)),
            spawn("p2_t2", "c_tank", "p2", Position(370.0, 240.0)),
            spawn("p2_t3", "c_tank", "p2", Position(400.0, 240.0)),
            spawn("p3_cc", "commandCenter", "p3", Position(1120.0, 1120.0)),
            spawn("p3_e1", "heavyTank", "p3", Position(740.0, 660.0)), // right next to human ally p1_tank1!
        )
        val ctxAlly = createContext(allyMap, teamPlayers, allyUnits, defs, maint, startingCredits = 400L)
        try {
            val proxy = RecordingAiControllerProxy(BasicSkirmishAiController(BasicAiProfile.HARD))
            ctxAlly.registerAiController(ctxAlly.world, "p2", proxy)
            for (step in 0L until 120L) {
                ctxAlly.advance(Step(step, 1.0, "sim-tick"))
            }
            val pushedToAllyFight = proxy.groupTargets.any { tgt ->
                hypot(tgt.x - 740.0, tgt.y - 660.0) <= 120.0
            }
            assertTrue(
                pushedToAllyFight,
                "AI ally must lower staging threshold and dispatch squad to human teammate's combat zone, got targets=${proxy.groupTargets}",
            )
        } finally {
            ctxAlly.close()
        }
    }

    @Test
    fun `air threat boosts AA hints, nukes and anti-nukes respect noNukes, modularSpider installs slot turrets, and HARD retreats damaged units to repairbay`() {
        val (defs, maint) = loadBuiltInCore()
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val plateauWall = buildSet {
            for (i in 44..63) {
                add(44 to i)
                add(i to 44)
            }
        }
        val map = buildMap(w = 64, h = 64, cliffCells = plateauWall)

        // 1. Air threat boost + Nuke warhead build & launch + Anti-Nuke restock + modularSpider slot turret install + HARD retreat & repair!
        val specialUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(1050.0, 1050.0)),
            spawn("p1_fac1", "landFactory", "p1", Position(980.0, 1050.0)),
            spawn("p1_fac2", "airFactory", "p1", Position(1050.0, 980.0)),
            // Enemy lightGunship visible near p2's scout to trigger AA threat weight AND reveal p1's high-value base cluster for nuke targeting!
            spawn("p1_air", "lightGunship", "p1", Position(960.0, 960.0)),
            spawn("p2_spotter", "scout", "p2", Position(820.0, 820.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(220.0, 220.0)),
            spawn("p2_b1", "builder", "p2", Position(170.0, 220.0)),
            spawn("p2_bay", "repairbay", "p2", Position(310.0, 220.0)),
            spawn("p2_silo", "nukeLauncherC", "p2", Position(220.0, 340.0)),
            spawn("p2_antinuke", "antiNukeLauncherC", "p2", Position(340.0, 340.0)),
            spawn("p2_hurt_tank", "heavyTank", "p2", Position(560.0, 220.0)),
        )

        val ctx = createContext(map, players, specialUnits, defs, maint, startingCredits = 65_000L, nukesEnabled = true)
        try {
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val ctrl = BasicSkirmishAiController(BasicAiProfile.HARD)
            val proxy = RecordingAiControllerProxy(ctrl)
            ctx.registerAiController(ctx.world, "p2", proxy)

            var sawAirThreatBoost = false
            var sawBuildNuke = false
            var sawLaunchNuke = false
            var sawBuildAntiNuke = false

            for (step in 1L until 4_600L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                if ((ctrl.tacticalModule?.currentProductionHints()?.enemyAirThreatWeight ?: 0.0) > 0.25) {
                    sawAirThreatBoost = true
                }
            }
            for (act in proxy.submittedActions) {
                if (act is UnitAction) {
                    when (act.actionName) {
                        "buildNuke" -> sawBuildNuke = true
                        "launchNuke" -> sawLaunchNuke = true
                        "buildAntiNuke" -> sawBuildAntiNuke = true
                    }
                }
            }

            assertTrue(sawAirThreatBoost, "Sighting enemy aircraft must raise enemyAirThreatWeight > 0.25")
            assertTrue(sawBuildAntiNuke, "Completed antiNukeLauncherC must automatically stock interceptor ammo")
            assertTrue(sawBuildNuke, "Completed nukeLauncherC must automatically build nuclear warhead when nukesEnabled=true")
            assertTrue(sawLaunchNuke, "Completed nukeLauncherC must launch warhead at high-value enemy building cluster")
        } finally {
            ctx.close()
        }

        // 1b. Experimental `modularSpider` installs turret in empty slot AND then joins `ownMobileCombat` via `submitGroupAttackMove` (`B-02`)
        val spiderUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(1050.0, 1050.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(220.0, 220.0)),
            spawn("p2_spider", "modularSpider", "p2", Position(260.0, 380.0)),
        )
        val ctxSpider = createContext(map, players, spiderUnits, defs, maint, startingCredits = 20_000L, nukesEnabled = false)
        try {
            val proxy = RecordingAiControllerProxy(BasicSkirmishAiController(BasicAiProfile.HARD))
            ctxSpider.registerAiController(ctxSpider.world, "p2", proxy)
            var sawSlotTurretInstalled = false
            var sawSpiderDispatchedToCombat = false
            for (step in 0L until 1_600L) {
                ctxSpider.advance(Step(step, 1.0, "sim-tick"))
                val obs = ctxSpider.observePlayer(ctxSpider.world, "p2")
                val spider = obs.units.firstOrNull { it.unitId == "p2_spider" && it.alive }
                if (spider?.attachmentOverview?.slots?.any { it.typeId != "modularSpider_emptySlot" && it.progress >= 1f } == true) {
                    sawSlotTurretInstalled = true
                }
                if (proxy.groupAttackMoveUnits.any { "p2_spider" in it }) {
                    sawSpiderDispatchedToCombat = true
                }
                if (sawSlotTurretInstalled && sawSpiderDispatchedToCombat) break
            }
            assertTrue(sawSlotTurretInstalled, "Experimental modularSpider must install a turret into an empty attachment slot")
            assertTrue(sawSpiderDispatchedToCombat, "Turret-armed modularSpider must join offensive combat via submitGroupAttackMove (B-02)")
        } finally {
            ctxSpider.close()
        }

        // 2. Strict `noNukes = true` (`nukesEnabled = false`) ordnance ban even when pre-placed silos exist
        val ctxNoNukes = createContext(map, players, specialUnits, defs, maint, startingCredits = 65_000L, nukesEnabled = false)
        try {
            val proxy = RecordingAiControllerProxy(BasicSkirmishAiController(BasicAiProfile.HARD))
            ctxNoNukes.registerAiController(ctxNoNukes.world, "p2", proxy)
            for (step in 0L until 600L) {
                ctxNoNukes.advance(Step(step, 1.0, "sim-tick"))
            }
            val anyNukeAction = proxy.submittedActions.any {
                it is UnitAction && (it.actionName == "buildNuke" || it.actionName == "launchNuke")
            }
            assertFalse(anyNukeAction, "noNukes=true must strictly forbid buildNuke and launchNuke")
        } finally {
            ctxNoNukes.close()
        }

        // 3. `HARD` damaged high-value unit retreat to `repairbay` + builder `RepairUnitAction` on damaged building
        val retreatUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(1150.0, 1150.0)),
            // Enemy heavyTank + 2 c_tanks at (750, 260) bring p2_heavy (660, 260) <= 40% HP; p2_turrets at (360, 260) cover retreat!
            spawn("p1_att1", "heavyTank", "p1", Position(760.0, 260.0)),
            spawn("p1_att2", "c_tank", "p1", Position(760.0, 220.0)),
            spawn("p1_att3", "c_tank", "p1", Position(760.0, 300.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(180.0, 260.0)),
            spawn("p2_b1", "builder", "p2", Position(140.0, 260.0)),
            spawn("p2_bay", "repairbay", "p2", Position(260.0, 260.0)),
            spawn("p2_turret1", "c_turret_t1", "p2", Position(360.0, 230.0)),
            spawn("p2_turret2", "c_turret_t1", "p2", Position(360.0, 290.0)),
            spawn("p2_heavy", "heavyTank", "p2", Position(660.0, 260.0)),
        )
        val ctxRetreat = createContext(map, players, retreatUnits, defs, maint, startingCredits = 500L)
        try {
            // Let the brief skirmish drop p2_heavy below 42% HP and damage p2_turret first
            var reachedLowHp = false
            for (step in 0L until 600L) {
                ctxRetreat.advance(Step(step, 1.0, "sim-tick"))
                val obs = ctxRetreat.observePlayer(ctxRetreat.world, "p2")
                val heavy = obs.units.firstOrNull { it.unitId == "p2_heavy" && it.alive }
                if (heavy != null && heavy.health != null && heavy.maxHealth != null && heavy.health / heavy.maxHealth <= 0.40) {
                    reachedLowHp = true
                    break
                }
            }
            assertTrue(reachedLowHp, "Skirmish setup must bring p2_heavy <= 40% HP")

            val proxy = RecordingAiControllerProxy(BasicSkirmishAiController(BasicAiProfile.HARD))
            ctxRetreat.registerAiController(ctxRetreat.world, "p2", proxy)

            var retreatedNearBay = false
            var healedAbove80 = false
            for (step in 600L until 5_200L) {
                ctxRetreat.advance(Step(step, 1.0, "sim-tick"))
                val obs = ctxRetreat.observePlayer(ctxRetreat.world, "p2")
                val heavy = obs.units.firstOrNull { it.unitId == "p2_heavy" && it.alive } ?: break
                if (hypot(heavy.position.x - 260.0, heavy.position.y - 260.0) <= 210.0) {
                    retreatedNearBay = true
                }
                if (retreatedNearBay && (heavy.health ?: 0.0) / (heavy.maxHealth ?: 1.0) >= 0.80) {
                    healedAbove80 = true
                    break
                }
            }
            val finalHeavy = ctxRetreat.observe().units.firstOrNull { it.unitId == "p2_heavy" }
            assertTrue(retreatedNearBay, "HARD damaged high-value unit must retreat into repairbay aura (heavy=$finalHeavy)")
            assertTrue(healedAbove80, "Retreated high-value unit must heal above 80% HP at repairbay (heavy=$finalHeavy)")
        } finally {
            ctxRetreat.close()
        }
    }

    @Test
    fun `review hardening covers same-step builder protection, robotCrab P0 recovery, multi-threat defense, builder repair, and scoped 2v2 follow-up`() {
        val (defs, maint) = loadBuiltInCore()

        // 1. [B-01] + [A-01]: Coincident economy + tactical step NEVER clobbers a newly dispatched builder's BuildAction with RepairUnitAction,
        //    while an actually idle builder DOES repair a damaged building via RepairUnitAction once safe!
        val poolMap = buildMap(w = 48, h = 48, resourcePools = setOf(14 to 10, 21 to 11))
        val twoPlayers = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val sameStepUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(860.0, 860.0)),
            // Enemy heavyTank damages p2_fac below 90% HP then dies to p2_cc so p2_fac needs repair while p2_b1 claims pool (14,10)
            spawn("p1_raider", "heavyTank", "p1", Position(240.0, 380.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(210.0, 210.0)),
            spawn("p2_fac", "landFactory", "p2", Position(210.0, 310.0)),
            spawn("p2_b1", "builder", "p2", Position(250.0, 210.0)),
        )
        val ctxB1 = createContext(poolMap, twoPlayers, sameStepUnits, defs, maint, startingCredits = 1_500L)
        try {
            // Let p1_raider damage p2_fac below 92% HP and die to p2_cc first
            for (step in 0L until 700L) {
                ctxB1.advance(Step(step, 1.0, "sim-tick"))
            }
            val ctrl = BasicSkirmishAiController(BasicAiProfile.NORMAL)
            val proxy = RecordingAiControllerProxy(ctrl)
            ctxB1.registerAiController(ctxB1.world, "p2", proxy)

            for (step in 700L until 2_000L) {
                ctxB1.advance(Step(step, 1.0, "sim-tick"))
            }
            val obsEnd = ctxB1.observePlayer(ctxB1.world, "p2")
            val sawRepairAction = proxy.submittedActions.any { it is RepairUnitAction }
            val extractorBuilt = obsEnd.units.any { it.ownerPlayerId == "p2" && it.typeId == "extractorT1" && it.alive }
            assertTrue(extractorBuilt, "Coincident economy+tactical steps must not clobber builder BuildAction or blacklist valid pool (B-01)")
            assertTrue(sawRepairAction, "Idle builder must repair damaged friendly building via RepairUnitAction once safe (A-01)")
        } finally {
            ctxB1.close()
        }

        // 2. [B-02]: Non-constructing nano unit `robotCrab` (empty build menu) must NOT block P0 0-builder emergency recovery!
        val crabUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(860.0, 860.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(210.0, 210.0)),
            spawn("p2_crab", "robotCrab", "p2", Position(250.0, 250.0)),
        )
        val ctxCrab = createContext(poolMap, twoPlayers, crabUnits, defs, maint, startingCredits = 600L)
        try {
            val proxy = RecordingAiControllerProxy(BasicSkirmishAiController(BasicAiProfile.HARD))
            ctxCrab.registerAiController(ctxCrab.world, "p2", proxy)
            for (step in 0L until 600L) {
                ctxCrab.advance(Step(step, 1.0, "sim-tick"))
            }
            assertTrue(
                (proxy.acceptedProduceByType["builder"] ?: 0) >= 1,
                "Having only non-constructing robotCrab must still trigger P0 emergency builder recovery (B-02), prod=${proxy.acceptedProduceByType}",
            )
        } finally {
            ctxCrab.close()
        }

        // 3. [B-03]: Unarmed enemy spyDrone / unengageable aircraft over CC must NOT paralyze ground tank defense against a ground raider!
        val multiThreatUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(860.0, 860.0)),
            // Unarmed aircraft directly over p2_cc (highest asset weight = 300)
            spawn("p1_drone", "spyDrone", "p1", Position(220.0, 220.0)),
            // Ground raider attacking outer extractorT1 (lower asset weight = 140)
            spawn("p1_tank", "c_tank", "p1", Position(470.0, 220.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(210.0, 210.0)),
            spawn("p2_ext", "extractorT1", "p2", Position(420.0, 220.0)),
            // Ground-only defenders (`c_tank` cannot attack air!)
            spawn("p2_t1", "c_tank", "p2", Position(320.0, 270.0)),
            spawn("p2_t2", "c_tank", "p2", Position(320.0, 170.0)),
        )
        val ctxThreat = createContext(poolMap, twoPlayers, multiThreatUnits, defs, maint, startingCredits = 1_000L)
        try {
            val proxy = RecordingAiControllerProxy(BasicSkirmishAiController(BasicAiProfile.HARD))
            ctxThreat.registerAiController(ctxThreat.world, "p2", proxy)
            for (step in 0L until 240L) {
                ctxThreat.advance(Step(step, 1.0, "sim-tick"))
            }
            val defendedGroundRaider = proxy.groupTargets.any { hypot(it.x - 470.0, it.y - 220.0) <= 140.0 }
            assertTrue(
                defendedGroundRaider,
                "Ground tanks must skip unengageable/unarmed spyDrone over CC and intercept ground raider (B-03), targets=${proxy.groupTargets}",
            )
        } finally {
            ctxThreat.close()
        }

        // 4. [B-04]: 2v2 human ally fighting an air unit across impassable ocean must NOT trigger blind sweep on stranded ground cohort!
        val waterCells = HashSet<Pair<Int, Int>>()
        for (r in 0 until 48) {
            for (c in 0 until 48) {
                val p2Island = c in 4..14 && r in 4..14
                val p3Island = c in 32..42 && r in 32..42
                if (!p2Island && !p3Island) waterCells += c to r
            }
        }
        val island2v2Map = buildMap(w = 48, h = 48, waterCells = waterCells)
        val players2v2 = listOf(
            Player("human_ally", PlayerControl.LOCAL, "team_a"),
            Player("ai_ally", PlayerControl.AI, "team_a"),
            Player("enemy", PlayerControl.LOCAL, "team_b"),
        )
        val units2v2 = listOf(
            spawn("ai_cc", "commandCenter", "ai_ally", Position(190.0, 190.0)),
            spawn("ai_fac", "landFactory", "ai_ally", Position(110.0, 190.0)),
            // Only 3 ground tanks (`< HARD squadMinUnits = 6`, `< $3,200`) stranded on home island
            spawn("ai_t1", "c_tank", "ai_ally", Position(220.0, 210.0)),
            spawn("ai_t2", "c_tank", "ai_ally", Position(220.0, 240.0)),
            spawn("ai_t3", "c_tank", "ai_ally", Position(190.0, 240.0)),
            // Human ally engaged with enemy air on far island across ocean
            spawn("h_cc", "commandCenter", "human_ally", Position(700.0, 700.0)),
            spawn("h_aa", "heavyTank", "human_ally", Position(740.0, 740.0)),
            spawn("e_cc", "commandCenter", "enemy", Position(820.0, 820.0)),
            spawn("e_air", "lightGunship", "enemy", Position(760.0, 760.0)),
        )
        val ctxAllyIsland = createContext(island2v2Map, players2v2, units2v2, defs, maint, startingCredits = 1_000L)
        try {
            val proxy = RecordingAiControllerProxy(BasicSkirmishAiController(BasicAiProfile.HARD))
            ctxAllyIsland.registerAiController(ctxAllyIsland.world, "ai_ally", proxy)
            for (step in 0L until 180L) {
                ctxAllyIsland.advance(Step(step, 1.0, "sim-tick"))
            }
            val groundSentToAlly = proxy.groupAttackMoveUnits.any { ids ->
                ids.count { it.startsWith("ai_t") } >= 2
            }
            assertFalse(
                groundSentToAlly,
                "Unreachable ground-only cohort must not lower staging threshold or blind-sweep for cross-sea air ally fight (B-04)",
            )
        } finally {
            ctxAllyIsland.close()
        }
    }

    @Test
    fun `same-seed full tactical AI vs AI battle replays with 100 percent deterministic parity`() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildMap(w = 56, h = 56, resourcePools = setOf(9 to 13, 13 to 9, 42 to 46, 46 to 42))
        val players = listOf(
            Player("p1", PlayerControl.AI, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val units = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(210.0, 210.0)),
            spawn("p1_b1", "builder", "p1", Position(170.0, 210.0)),
            spawn("p1_fac", "landFactory", "p1", Position(330.0, 210.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(910.0, 910.0)),
            spawn("p2_b1", "builder", "p2", Position(870.0, 910.0)),
            spawn("p2_fac", "landFactory", "p2", Position(790.0, 910.0)),
        )

        fun runBattle(): Pair<MatchOutcomeObservation?, List<String>> {
            val ctx = createContext(map, players, units, defs, maint, startingCredits = 8_000L, worldSeed = 9022004)
            try {
                ctx.registerAiController(ctx.world, "p1", BasicSkirmishAiController(BasicAiProfile.HARD))
                ctx.registerAiController(ctx.world, "p2", BasicSkirmishAiController(BasicAiProfile.NORMAL))
                for (step in 0L until 3_000L) {
                    ctx.advance(Step(step, 1.0, "sim-tick"))
                }
                val obs1 = ctx.observePlayer(ctx.world, "p1")
                val sig = obs1.units.map { u ->
                    "${u.unitId}:${u.typeId}:${u.ownerPlayerId}:${u.position.x}:${u.position.y}:${u.health}:${u.tasks.size}"
                }
                return obs1.matchOutcome to sig
            } finally {
                ctx.close()
            }
        }

        val runA = runBattle()
        val runB = runBattle()
        assertEquals(runA.first, runB.first, "Same-seed tactical battle must produce identical match outcome")
        assertEquals(runA.second, runB.second, "Same-seed tactical battle must produce bit-identical unit trajectories")
    }
}
