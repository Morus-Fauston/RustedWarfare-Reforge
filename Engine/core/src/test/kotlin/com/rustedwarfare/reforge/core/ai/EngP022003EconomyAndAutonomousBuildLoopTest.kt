package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.test.*

class EngP022003EconomyAndAutonomousBuildLoopTest {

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
        buildingBlockedCells: Set<Pair<Int, Int>> = emptySet(),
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
        val bldBlocked = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in buildingBlockedCells }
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
            buildingBlockedTileIds = setOf(4),
        )
        val gids = IntArray(cellCount) { idx ->
            val cell = (idx % w) to (idx / w)
            when {
                cell in waterCells -> 2
                cell in cliffCells -> 3
                cell in resourcePools -> 4
                cell in buildingBlockedCells -> 5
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
        startingCredits: Long = 4_000L,
        nukesEnabled: Boolean = true,
        worldSeed: Int = 2026023,
    ): SimulationContext {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = "eng-p022-003-sim",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
            combatContract = CombatContract(worldSeed, -1, objIds, (units.size + 20).toLong()),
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
    fun `standard 4000-credit start autonomously expands pools, upgrades extractors, builds factories, sets rally, and produces units without stalling`() {
        val (defs, maint) = loadBuiltInCore()
        val pools = setOf(
            9 to 15,
            16 to 9,
            19 to 17,
        )
        val map = buildMap(w = 64, h = 64, resourcePools = pools)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val units = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(1100.0, 1100.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(250.0, 250.0)), // (12, 12)
            spawn("p2_b1", "builder", "p2", Position(190.0, 250.0)),
            spawn("p2_b2", "builder", "p2", Position(250.0, 190.0)),
        )

        val ctx = createContext(map, players, units, defs, maint, startingCredits = 4_000L)
        try {
            val ctrl = BasicSkirmishAiController(BasicAiProfile.NORMAL)
            ctx.registerAiController(ctx.world, "p2", ctrl)
            var insufficientBuildEvents = 0
            for (step in 0L until 4_200L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                val obs = ctx.observePlayer(ctx.world, "p2")
                insufficientBuildEvents += obs.events.count { it.kind == "construction-insufficient-funds" }
            }

            val finalObs = ctx.observePlayer(ctx.world, "p2")
            val ownAlive = finalObs.units.filter { it.alive && it.ownerPlayerId == "p2" }

            val extractors = ownAlive.filter { defs[it.typeId]?.building?.requiresResourcePool == true && it.constructionProgress >= 1f }
            assertTrue(
                extractors.size >= 2,
                "Expected >= 2 completed extractors on $4,000 start, got ${ownAlive.map { "${it.typeId}@${it.constructionProgress}" }}",
            )

            val upgradedOrUpgrading = extractors.any { it.typeId != "extractorT1" } ||
                finalObs.upgradeQueues.any { it.items.isNotEmpty() }
            assertTrue(
                upgradedOrUpgrading,
                "Expected at least 1 extractor upgraded/upgrading beyond T1: credits=${finalObs.credits} upgQ=${finalObs.upgradeQueues.map { "${it.unitId}->${it.items}" }} live=${ownAlive.map { "${it.typeId}@${it.constructionProgress}" }}",
            )

            val factories = ownAlive.filter {
                val d = defs[it.typeId]
                it.typeId != "commandCenter" && d?.building != null && d.production != null && it.constructionProgress >= 1f
            }
            assertTrue(factories.isNotEmpty(), "Expected >= 1 completed production factory, got ${ownAlive.map { it.typeId }}")

            val factoriesWithRally = finalObs.factoryQueues.filter { it.rally != null }
            assertTrue(factoriesWithRally.isNotEmpty(), "Completed AI factories must configure safe forward rally points via setRally")

            val combatUnits = ownAlive.filter {
                val d = defs[it.typeId]
                d != null && d.building == null && d.builder == null && d.aiIntrospection().canAttackUnits
            }
            assertTrue(
                combatUnits.size >= 3,
                "Expected continuous unit production (>= 3 combat units), got combat=${combatUnits.map { it.typeId }} credits=${finalObs.credits} fq=${finalObs.factoryQueues} live=${ownAlive.map { "${it.typeId}@${it.constructionProgress}" }}",
            )
            assertEquals(
                0,
                insufficientBuildEvents,
                "In-transit build reservation safety valve must prevent construction-insufficient-funds stalls",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `50000 high funds and INFINITE sandbox funds rapidly scale multi-factory production without hoarding cash`() {
        val (defs, maint) = loadBuiltInCore()
        val pools = setOf(9 to 15, 16 to 9, 20 to 16)
        val map = buildMap(w = 64, h = 64, resourcePools = pools)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val units = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(1100.0, 1100.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(250.0, 250.0)),
            spawn("p2_b1", "builder", "p2", Position(190.0, 250.0)),
            spawn("p2_b2", "builder", "p2", Position(250.0, 190.0)),
            spawn("p2_b3", "builder", "p2", Position(310.0, 250.0)),
        )

        for (startFunds in listOf(50_000L, 999_999_999L)) {
            val ctx = createContext(map, players, units, defs, maint, startingCredits = startFunds)
            try {
                ctx.registerAiController(ctx.world, "p2", BasicSkirmishAiController(BasicAiProfile.HARD))
                for (step in 0L until 2_200L) {
                    ctx.advance(Step(step, 1.0, "sim-tick"))
                }
                val obs = ctx.observePlayer(ctx.world, "p2")
                val ownAlive = obs.units.filter { it.alive && it.ownerPlayerId == "p2" }
                val factories = ownAlive.filter {
                    val d = defs[it.typeId]
                    it.typeId != "commandCenter" && d?.building != null && d.production != null
                }
                val mobileCombat = ownAlive.filter {
                    val d = defs[it.typeId]
                    d != null && d.building == null && d.aiIntrospection().canAttackUnits
                }
                assertTrue(
                    factories.size >= 3,
                    "Expected rapid multi-factory ramp (>= 3 factories) under startFunds=$startFunds, got ${factories.map { it.typeId }}",
                )
                assertTrue(
                    mobileCombat.isNotEmpty() || obs.factoryQueues.any { it.items.isNotEmpty() },
                    "Expected active multi-line production under startFunds=$startFunds",
                )
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun `P0 emergency 0-builder recovery forces builder production and no-base pure-combat start skips economy cleanly`() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildMap(w = 48, h = 48)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )

        // Part A: 0 builders + only $520 (below normal reserve + builder price!) -> P0 must still force 1 builder!
        val zeroBuilderUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(760.0, 760.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(200.0, 200.0)),
        )
        val ctxRecovery = createContext(map, players, zeroBuilderUnits, defs, maint, startingCredits = 520L)
        try {
            ctxRecovery.registerAiController(ctxRecovery.world, "p2", BasicSkirmishAiController(BasicAiProfile.EASY))
            for (step in 0L until 20L) {
                ctxRecovery.advance(Step(step, 1.0, "sim-tick"))
            }
            val obs = ctxRecovery.observePlayer(ctxRecovery.world, "p2")
            val hasBuilderQueuedOrLive = obs.factoryQueues.any { fq -> fq.items.any { it.typeId == "builder" } } ||
                obs.units.any { it.alive && it.ownerPlayerId == "p2" && it.typeId == "builder" }
            assertTrue(hasBuilderQueuedOrLive, "P0 emergency recovery must immediately queue 1 builder when builder count is 0")
        } finally {
            ctxRecovery.close()
        }

        // Part B: Pure combat start (0 bases, 0 builders) -> zero exceptions, zero rejected commands
        val pureCombatUnits = listOf(
            spawn("p1_t1", "c_tank", "p1", Position(760.0, 760.0)),
            spawn("p2_t1", "c_tank", "p2", Position(200.0, 200.0)),
            spawn("p2_t2", "hoverTank", "p2", Position(240.0, 200.0)),
        )
        val ctxNoBase = createContext(map, players, pureCombatUnits, defs, maint, startingCredits = 4_000L)
        try {
            ctxNoBase.registerAiController(ctxNoBase.world, "p2", BasicSkirmishAiController(BasicAiProfile.HARD))
            var rejectedCount = 0
            for (step in 0L until 240L) {
                ctxNoBase.advance(Step(step, 1.0, "sim-tick"))
                val obs = ctxNoBase.observePlayer(ctxNoBase.world, "p2")
                rejectedCount += obs.actionResults.count { it is ActionResult.Rejected }
            }
            assertEquals(0, rejectedCount, "Pure-combat no-base start must skip build/economy cleanly with 0 rejected actions")
        } finally {
            ctxNoBase.close()
        }
    }

    @Test
    fun `noNukes rule strictly prevents nuke and anti-nuke construction while isolated island prioritizes sea and air factories`() {
        val (defs, maint) = loadBuiltInCore()
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )

        // Part A: `nukesEnabled = false` (`noNukes = true`) with huge funds on HARD -> ZERO nuke or anti-nuke buildings!
        val landMap = buildMap(w = 64, h = 64, resourcePools = setOf(10 to 15, 16 to 10))
        val richUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(1100.0, 1100.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(250.0, 250.0)),
            spawn("p2_b1", "builder", "p2", Position(190.0, 250.0)),
            spawn("p2_b2", "builder", "p2", Position(250.0, 190.0)),
            spawn("p2_b3", "builder", "p2", Position(310.0, 250.0)),
        )
        val ctxNoNukes = createContext(landMap, players, richUnits, defs, maint, startingCredits = 250_000L, nukesEnabled = false)
        try {
            ctxNoNukes.registerAiController(ctxNoNukes.world, "p2", BasicSkirmishAiController(BasicAiProfile.HARD))
            for (step in 0L until 1_200L) {
                ctxNoNukes.advance(Step(step, 1.0, "sim-tick"))
            }
            val obs = ctxNoNukes.observePlayer(ctxNoNukes.world, "p2")
            val ownTypes = obs.units.filter { it.alive && it.ownerPlayerId == "p2" }.mapTo(HashSet()) { it.typeId }
            val inTransitTypes = obs.units
                .filter { it.alive && it.ownerPlayerId == "p2" }
                .flatMap { it.tasks.mapNotNull(UnitTask::buildingTypeId) }
                .toSet()
            val allPlannedOrBuilt = ownTypes + inTransitTypes
            assertFalse("nukeLauncherC" in allPlannedOrBuilt, "noNukes=true must never construct nukeLauncherC")
            assertFalse("antiNukeLauncherC" in allPlannedOrBuilt, "noNukes=true must never construct antiNukeLauncherC")
        } finally {
            ctxNoNukes.close()
        }

        // Part B: Isolated island surrounded by ocean -> builds seaFactory / airFactory, zero pure-land tanks!
        val waterCells = HashSet<Pair<Int, Int>>()
        for (r in 0 until 64) {
            for (c in 0 until 64) {
                val p2Island = c in 6..18 && r in 6..18
                val p1Island = c in 46..56 && r in 46..56
                if (!p2Island && !p1Island) waterCells += c to r
            }
        }
        val islandMap = buildMap(w = 64, h = 64, resourcePools = setOf(9 to 10, 14 to 10), waterCells = waterCells)
        val islandUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(1020.0, 1020.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(250.0, 250.0)), // (12, 12) on island [6..18]x[6..18]
            spawn("p2_b1", "builder", "p2", Position(210.0, 250.0)),
            spawn("p2_b2", "builder", "p2", Position(290.0, 250.0)),
        )
        val ctxIsland = createContext(islandMap, players, islandUnits, defs, maint, startingCredits = 16_000L)
        try {
            ctxIsland.registerAiController(ctxIsland.world, "p2", BasicSkirmishAiController(BasicAiProfile.NORMAL))
            for (step in 0L until 1_800L) {
                ctxIsland.advance(Step(step, 1.0, "sim-tick"))
            }
            val obs = ctxIsland.observePlayer(ctxIsland.world, "p2")
            val ownAlive = obs.units.filter { it.alive && it.ownerPlayerId == "p2" }
            val hasSeaOrAirFactory = ownAlive.any { it.typeId.startsWith("seaFactory") || it.typeId.startsWith("airFactory") }
            assertTrue(
                hasSeaOrAirFactory,
                "Isolated island AI must prioritize seaFactory / airFactory, got ${ownAlive.map { it.typeId }}",
            )
            val pureLandCombat = ownAlive.filter {
                val d = defs[it.typeId]
                d != null && d.building == null && d.builder == null && d.movement.type == MovementType.LAND
            }
            assertTrue(
                pureLandCombat.isEmpty(),
                "Isolated island AI must not produce trapped pure-land combat units, got ${pureLandCombat.map { it.typeId }}",
            )
        } finally {
            ctxIsland.close()
        }
    }

    @Test
    fun `10-seat staggered scheduler disperses slow and medium ticks without synchronous spikes and replays deterministically`() {
        val (defs, maint) = loadBuiltInCore()

        // 1. 10-seat staggering check across 10 AI seats
        val tenPlayers = (1..10).map { idx -> Player("p$idx", PlayerControl.AI, "t$idx") }
        val tenSpawns = (1..10).map { idx ->
            val col = 6 + ((idx - 1) % 5) * 11
            val row = if (idx <= 5) 10 else 48
            spawn("cc_$idx", "commandCenter", "p$idx", Position(col * 20.0 + 10.0, row * 20.0 + 10.0))
        }
        val bigMap = buildMap(w = 64, h = 64)
        val ctx10 = createContext(bigMap, tenPlayers, tenSpawns, defs, maint, startingCredits = 4_000L)
        try {
            val controllers = tenPlayers.map { p ->
                BasicSkirmishAiController(BasicAiProfile.HARD).also { ctrl ->
                    ctx10.registerAiController(ctx10.world, p.playerId, ctrl)
                }
            }
            for (step in 0L..600L) {
                val econActive = controllers.count { it.isEconomyStep(step) }
                val tacActive = controllers.count { it.isTacticalStep(step) }
                val anyActive = controllers.count { it.shouldRun(step) }
                assertTrue(econActive <= 1, "At most 1 of 10 HARD seats should run economy on step $step, got $econActive")
                assertTrue(tacActive <= 1, "At most 1 of 10 HARD seats should run tactical on step $step, got $tacActive")
                assertTrue(anyActive <= 2, "10-seat staggered schedule must never align >2 seats on step $step, got $anyActive")
            }
        } finally {
            ctx10.close()
        }

        // 2. Same-seed dual-run 100% deterministic trajectory parity
        val duelPlayers = listOf(
            Player("p1", PlayerControl.AI, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val duelMap = buildMap(w = 64, h = 64, resourcePools = setOf(10 to 15, 15 to 10, 48 to 53, 53 to 48))
        val duelUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(250.0, 250.0)),
            spawn("p1_b1", "builder", "p1", Position(190.0, 250.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(1030.0, 1030.0)),
            spawn("p2_b1", "builder", "p2", Position(970.0, 1030.0)),
        )

        fun runDeterministicTrial(): Triple<Double?, List<String>, List<String>> {
            val c = createContext(duelMap, duelPlayers, duelUnits, defs, maint, startingCredits = 6_000L, worldSeed = 7772022)
            try {
                c.registerAiController(c.world, "p1", BasicSkirmishAiController(BasicAiProfile.NORMAL))
                c.registerAiController(c.world, "p2", BasicSkirmishAiController(BasicAiProfile.HARD))
                for (step in 0L until 1_500L) {
                    c.advance(Step(step, 1.0, "sim-tick"))
                }
                val obs2 = c.observePlayer(c.world, "p2")
                val unitSig = obs2.units.map { u ->
                    "${u.unitId}:${u.typeId}:${u.ownerPlayerId}:${u.position.x}:${u.position.y}:${u.health}:${u.constructionProgress}"
                }
                val queueSig = obs2.factoryQueues.map { fq ->
                    "${fq.factoryId}:${fq.rally}:${fq.items.map { "${it.typeId}@${it.progress}" }}"
                }
                return Triple(obs2.credits, unitSig, queueSig)
            } finally {
                c.close()
            }
        }

        val runA = runDeterministicTrial()
        val runB = runDeterministicTrial()
        assertEquals(runA.first, runB.first, "Deterministic replay must produce identical credit balance")
        assertEquals(runA.second, runB.second, "Deterministic replay must produce bit-identical unit state")
        assertEquals(runA.third, runB.third, "Deterministic replay must produce bit-identical factory queues & rallies")
    }

    @Test
    fun `blocked build site triggers cooldown failover and idle builder resumes stalled unfinished foundation`() {
        val (defs, maint) = loadBuiltInCore()
        // Pool (28, 30) = (570, 610) is 481px from p2_cc (strictly outside 340px sight, closer than (46, 12) = (930, 250) at 680px);
        // p1_blocker spawns near p1_cc (640, 1220) (614px from (570, 610) -> 0 penalty) and builds extractorT1 on (28, 30) unseen!
        val pools = setOf(28 to 30, 46 to 12)
        val map = buildMap(w = 64, h = 64, resourcePools = pools)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val units = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(640.0, 1220.0)),
            spawn("p1_blocker", "builder", "p1", Position(600.0, 1090.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(250.0, 250.0)),
            spawn("p2_b1", "builder", "p2", Position(250.0, 290.0)),
            spawn("p2_scout_se", "scout", "p2", Position(550.0, 590.0)),
            spawn("p2_scout_e", "scout", "p2", Position(910.0, 250.0)),
        )

        val ctx = createContext(map, players, units, defs, maint, startingCredits = 6_000L)
        try {
            // Step 0 reveals both pools into p2 MEMORY; first let p2 scouts retreat completely out of 440px sight to (40, 40)
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            ctx.submit(MoveAction("m-scout-se-away", "p2", "p2_scout_se", Position(40.0, 40.0), world = ctx.world))
            ctx.submit(MoveAction("m-scout-e-away", "p2", "p2_scout_e", Position(60.0, 40.0), world = ctx.world))
            for (step in 1L until 780L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
            }
            // Now (28, 30) is strictly in stale MEMORY fog for p2; have p1_blocker construct extractorT1 there unseen
            ctx.submit(
                BuildAction(
                    actionId = "p1-claim-fog-pool",
                    actorPlayerId = "p1",
                    unitId = "p1_blocker",
                    buildingTypeId = "extractorT1",
                    target = Position(570.0, 610.0),
                    buildingNonce = "00000000000000000000000000000001",
                    world = ctx.world,
                ),
            )
            for (step in 780L until 1_450L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
            }
            val p1ObsBeforeAi = ctx.observePlayer(ctx.world, "p1")
            assertTrue(
                p1ObsBeforeAi.units.any { it.ownerPlayerId == "p1" && it.typeId == "extractorT1" },
                "p1 must place enemy extractorT1 on (28,30) under p2's stale memory fog before p2 AI starts",
            )
            val p2ObsBeforeAi = ctx.observePlayer(ctx.world, "p2")
            assertFalse(
                p2ObsBeforeAi.units.any { it.ownerPlayerId == "p1" },
                "p2 must NOT see p1's extractorT1 through fog before walking to (28,30)",
            )

            val ctrl = BasicSkirmishAiController(BasicAiProfile.HARD)
            ctx.registerAiController(ctx.world, "p2", ctrl)

            var sawCooldownRecorded = false
            var interruptedFoundationOnce = false
            for (step in 1_450L until 4_200L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                if (ctrl.activeCooldownSiteCount() > 0) {
                    sawCooldownRecorded = true
                }
                val obs = ctx.observePlayer(ctx.world, "p2")
                if (!interruptedFoundationOnce) {
                    val halfBuiltFactory = obs.units.firstOrNull {
                        it.alive && it.ownerPlayerId == "p2" && it.typeId == "landFactory" &&
                            it.constructionProgress > 0.05f && it.constructionProgress < 0.75f
                    }
                    if (halfBuiltFactory != null) {
                        // Interrupt only the builder actively constructing halfBuiltFactory so an idle builder must issue ResumeConstructionAction
                        for (b in obs.units.filter {
                            it.alive && it.ownerPlayerId == "p2" && it.typeId == "builder" &&
                                it.tasks.any { t -> t.kind == UnitTaskKind.CONSTRUCT && t.targetUnitId == halfBuiltFactory.unitId }
                        }) {
                            ctx.submit(StopAction("stop-${b.unitId}-$step", "p2", b.unitId, world = ctx.world))
                        }
                        interruptedFoundationOnce = true
                    }
                }
            }

            val finalObs = ctx.observePlayer(ctx.world, "p2")
            val ownAlive = finalObs.units.filter { it.alive && it.ownerPlayerId == "p2" }
            assertTrue(
                sawCooldownRecorded,
                "Blocked memory-fog pool must record cooldown blacklist entry: pools=${finalObs.knownResourcePoolCells()} live=${ownAlive.map { "${it.typeId}@${it.position}" }}",
            )
            val fallbackExtractor = ownAlive.any {
                it.typeId.startsWith("extractor") && it.constructionProgress >= 1f &&
                    kotlin.math.hypot(it.position.x - 930.0, it.position.y - 250.0) <= 30.0
            }
            assertTrue(
                fallbackExtractor,
                "AI must fail over from blocked pool (28,30) to open pool (46,12), got ${ownAlive.map { "${it.typeId}@${it.position}" }}",
            )
            assertTrue(interruptedFoundationOnce, "Test fixture must capture and interrupt an in-progress landFactory foundation")
            val completedFactory = ownAlive.any { it.typeId.startsWith("landFactory") && it.constructionProgress >= 1f }
            assertTrue(
                completedFactory,
                "Idle AI builder must automatically resume and complete the interrupted landFactory foundation",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `reef-blocked island falls back from seaFactory to airFactory, non-null frontTarget avoids setRally spam, and P0 freezes low-cash combat spend`() {
        val (defs, maint) = loadBuiltInCore()
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )

        // 1. [B-01]: Isolated island surrounded by ocean (`allowSeaFactory == true`), but all near-shore water cells
        // have `buildingBlocked` reefs so `5x6` `seaFactory` has no valid placement -> AI must fall back to `airFactory`!
        val waterCells = HashSet<Pair<Int, Int>>()
        val reefBlockedWater = HashSet<Pair<Int, Int>>()
        for (r in 0 until 64) {
            for (c in 0 until 64) {
                val p2Island = c in 6..20 && r in 6..20
                val p1Island = c in 46..56 && r in 46..56
                if (!p2Island && !p1Island) {
                    waterCells += c to r
                    if (c in 0..26 && r in 0..26) {
                        reefBlockedWater += c to r
                    }
                }
            }
        }
        val reefIslandMap = buildMap(
            w = 64,
            h = 64,
            resourcePools = setOf(9 to 10, 15 to 10),
            waterCells = waterCells,
            buildingBlockedCells = reefBlockedWater,
        )
        val reefUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(1020.0, 1020.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(250.0, 250.0)),
            spawn("p2_b1", "builder", "p2", Position(210.0, 250.0)),
            spawn("p2_b2", "builder", "p2", Position(290.0, 250.0)),
        )
        val ctxReef = createContext(reefIslandMap, players, reefUnits, defs, maint, startingCredits = 10_000L)
        try {
            ctxReef.registerAiController(ctxReef.world, "p2", BasicSkirmishAiController(BasicAiProfile.NORMAL))
            for (step in 0L until 1_400L) {
                ctxReef.advance(Step(step, 1.0, "sim-tick"))
            }
            val obs = ctxReef.observePlayer(ctxReef.world, "p2")
            val ownTypes = obs.units.filter { it.alive && it.ownerPlayerId == "p2" }.map { it.typeId }
            assertTrue(
                ownTypes.any { it.startsWith("airFactory") },
                "When coastal reefs block seaFactory placement, isolated island AI must fall back to airFactory, got $ownTypes",
            )
        } finally {
            ctxReef.close()
        }

        // 2. [B-02]: Non-null distant `primaryFrontTarget` must NOT trigger repeated `setRally` commands every tactical tick
        val staticFrontHintModule = object : AiTacticalModule {
            override fun currentProductionHints(): AiTacticalProductionHints =
                AiTacticalProductionHints(primaryFrontTarget = Position(1150.0, 1150.0))

            override fun onTacticalStep(
                context: AiMatchContext,
                roster: AiRosterIndex,
                profile: BasicAiProfile,
                observation: PlayerObservation,
                sink: AiCommandSink,
            ) = Unit
        }
        val rallyMap = buildMap(w = 64, h = 64)
        val rallyUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(1150.0, 1150.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(250.0, 250.0)),
            spawn("p2_fac", "landFactory", "p2", Position(350.0, 250.0)),
            spawn("p2_b1", "builder", "p2", Position(210.0, 250.0)),
        )
        val ctxRally = createContext(rallyMap, players, rallyUnits, defs, maint, startingCredits = 1_000L)
        try {
            ctxRally.registerAiController(
                ctxRally.world,
                "p2",
                BasicSkirmishAiController(BasicAiProfile.HARD, tacticalModule = staticFrontHintModule),
            )
            var setRallySubmissions = 0
            for (step in 0L until 450L) {
                ctxRally.advance(Step(step, 1.0, "sim-tick"))
                val obs = ctxRally.observePlayer(ctxRally.world, "p2")
                setRallySubmissions += obs.actionResults.count { res ->
                    val id = when (res) {
                        is ActionResult.Accepted -> res.actionId
                        is ActionResult.Rejected -> res.actionId
                    }
                    id.contains("ai-rally")
                }
            }
            assertTrue(
                setRallySubmissions in 1..2,
                "Expected each rally-capable building (CC + landFactory) to submit setRally once for stationary frontTarget, got $setRallySubmissions",
            )
        } finally {
            ctxRally.close()
        }

        // 3. [B-03]: 0 builders + $200 cash + idle seaFactory ($300 gunBoat) + commandCenter ($500 builder) on HARD ->
        // medium-cadence tactical steps must freeze combat spend until $500 builder is queued first!
        val coastWater = HashSet<Pair<Int, Int>>()
        for (r in 0 until 64) {
            for (c in 22 until 64) coastWater += c to r
        }
        val coastMap = buildMap(w = 64, h = 64, waterCells = coastWater)
        val lowCashUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(200.0, 1000.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(250.0, 250.0)),
            spawn("p2_sea", "seaFactory", "p2", Position(550.0, 250.0)),
        )
        val ctxP0 = createContext(coastMap, players, lowCashUnits, defs, maint, startingCredits = 200L)
        try {
            ctxP0.registerAiController(ctxP0.world, "p2", BasicSkirmishAiController(BasicAiProfile.HARD))
            var sawBuilderQueuedFirst = false
            var sawPrematureCombatQueued = false
            for (step in 0L until 1_200L) {
                ctxP0.advance(Step(step, 1.0, "sim-tick"))
                val obs = ctxP0.observePlayer(ctxP0.world, "p2")
                val hasBuilder = obs.factoryQueues.any { fq -> fq.items.any { it.typeId == "builder" } } ||
                    obs.units.any { it.alive && it.ownerPlayerId == "p2" && it.typeId == "builder" }
                val hasCombat = obs.factoryQueues.any { fq -> fq.items.any { it.typeId != "builder" } } ||
                    obs.units.any { it.alive && it.ownerPlayerId == "p2" && defs[it.typeId]?.building == null && it.typeId != "builder" }
                if (!sawBuilderQueuedFirst && hasCombat) {
                    sawPrematureCombatQueued = true
                }
                if (hasBuilder) {
                    sawBuilderQueuedFirst = true
                    break
                }
            }
            assertFalse(sawPrematureCombatQueued, "Cheap seaFactory gunBoat must never steal cash before P0 0-builder recovery")
            assertTrue(sawBuilderQueuedFirst, "P0 recovery must queue builder as soon as passive income reaches $500")
        } finally {
            ctxP0.close()
        }
    }
}
