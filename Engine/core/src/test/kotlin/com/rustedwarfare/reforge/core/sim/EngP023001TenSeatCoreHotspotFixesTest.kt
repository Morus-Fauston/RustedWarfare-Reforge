package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiCommandSink
import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import java.lang.management.ManagementFactory
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*

class EngP023001TenSeatCoreHotspotFixesTest {

    private fun tick(index: Long): Step = Step(index, 1.0, "sim-tick")

    private fun spawn(id: String, owner: String, typeId: String, pos: Position, heading: Double = 0.0): UnitSpawn =
        UnitSpawn(id, owner, typeId, pos, heading)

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
        w: Int = 120,
        h: Int = 120,
        visualLayerCount: Int = 1,
        resourcePools: Set<Pair<Int, Int>> = emptySet(),
    ): MapDefinition {
        val cellCount = w * h
        val falseGrid = BooleanArray(cellCount)
        val trueGrid = BooleanArray(cellCount) { true }
        val poolFlags = if (resourcePools.isEmpty()) null else BooleanArray(cellCount) { idx ->
            ((idx % w) to (idx / w)) in resourcePools
        }
        val dummyTileSet = TileSetDefinition(1, "test", 20, 20, Path.of("dummy.png"), emptySet())
        val ground = IntArray(cellCount) { 1 }
        val layers = if (visualLayerCount <= 1) {
            emptyList()
        } else {
            listOf(
                MapVisualLayer("Ground", MapVisualLayerKind.GROUND, ground),
                MapVisualLayer("GroundDetails", MapVisualLayerKind.GROUND_DETAILS, IntArray(cellCount) { 1 }),
                MapVisualLayer("Items", MapVisualLayerKind.ITEMS, IntArray(cellCount) { 0 }),
            ).take(visualLayerCount)
        }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(dummyTileSet),
            groundGids = ground,
            blocking = BlockingGrid(w, h, falseGrid),
            visualLayers = layers,
            waterBlockingOverride = BlockingGrid(w, h, trueGrid),
            hoverBlockingOverride = BlockingGrid(w, h, falseGrid),
            overCliffBlockingOverride = BlockingGrid(w, h, falseGrid),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, falseGrid),
            resourcePoolsOverride = poolFlags,
            triggerInfo = MapTriggerInfo(mapType = "skirmish"),
        )
    }

    private fun buildScene(
        map: MapDefinition,
        players: List<Player>,
        units: List<UnitSpawn>,
        defs: Map<String, UnitDefinition>,
        maintenance: MaintenanceContract,
        worldSeed: Int = 20260701,
        rules: KnowledgeRules? = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false),
        matchRules: MatchRulesContract? = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        balances: Map<String, Long> = players.associate { it.playerId to 50_000L },
    ): Scenario {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        return Scenario(
            scenarioId = "eng-p023-001-test",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = rules,
            combatContract = CombatContract(worldSeed, -1, objIds, (units.size + 100).toLong()),
            economyContract = EconomyContract(balances),
            maintenanceContract = maintenance,
            matchRulesContract = matchRules,
        )
    }

    private fun createSim(scenario: Scenario): SimulationContext {
        return when (val init = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> init.context
            is InitResult.Rejected -> fail("Scenario rejected: ${init.error}")
        }
    }

    @Test
    fun h01_nineSeatAiSkipsNonDecisionStepsAndCoalescesSameStepSubmissionsDeterministically() {
        val (defs, maintenance) = loadBuiltInCore()
        val map = buildMap(120, 120)
        val players = listOf(Player("p1", PlayerControl.LOCAL, "t1")) +
            (2..10).map { idx -> Player("p$idx", PlayerControl.AI, "t$idx") }
        val spawns = players.mapIndexed { idx, p ->
            val col = 12 + (idx % 5) * 22
            val row = 16 + (idx / 5) * 50
            listOf(
                spawn("${p.playerId}-cc", p.playerId, "commandCenter", Position(col * 20.0 + 10.0, row * 20.0 + 10.0)),
                spawn("${p.playerId}-tank", p.playerId, "c_tank", Position(col * 20.0 + 90.0, row * 20.0 + 10.0)),
            )
        }.flatten()

        fun runTrial(): Pair<SimulationContext, List<Int>> {
            val sim = createSim(buildScene(map, players, spawns, defs, maintenance))
            val onStepCounts = IntArray(9)
            for (seat in 2..10) {
                val pid = "p$seat"
                val slot = seat - 2
                sim.registerAiController(
                    sim.world,
                    pid,
                    object : AiController {
                        override val id: String = "test-staggered-$pid"

                        override fun shouldRun(stepIndex: Long): Boolean = stepIndex > 0L && stepIndex % 10L == 0L

                        override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                            onStepCounts[slot]++
                            val tank = observation.units.firstOrNull { it.ownerPlayerId == pid && it.typeId == "c_tank" && it.alive }
                                ?: return
                            val target = Position(
                                (tank.position.x + 120.0).coerceAtMost(2200.0),
                                (tank.position.y + 80.0).coerceAtMost(2200.0),
                            )
                            val res = sink.submit(
                                MoveAction(
                                    actionId = sink.nextActionId("move"),
                                    actorPlayerId = pid,
                                    unitId = tank.unitId,
                                    target = target,
                                    world = sink.world,
                                ),
                            )
                            assertIs<ActionResult.Accepted>(res, "Expected AI move order for $pid to be accepted")
                        }
                    },
                )
            }

            assertEquals(0L, sim.materializedObservationCount, "No observation should be materialized right after setup")
            // Steps 1..9 are non-decision ticks with materializeObservation = false (4x skip-render fast path).
            for (step in 1L..9L) {
                sim.advanceSandbox(tick(step), emptyList(), materializeObservation = false)
            }
            assertEquals(
                0L,
                sim.materializedObservationCount,
                "Non-decision ticks with materializeObservation = false must incur zero world payload materializations",
            )
            assertTrue(onStepCounts.all { it == 0 }, "No AI controller should be invoked on non-decision steps 1..9")

            // Step 10: all 9 AI seats run on the SAME tick and submit orders simultaneously.
            val beforeStep10 = sim.materializedObservationCount
            sim.advanceSandbox(tick(10L), emptyList(), materializeObservation = false)
            val step10Materializations = sim.materializedObservationCount - beforeStep10
            assertTrue(
                step10Materializations <= 1L,
                "9 AI seats submitting orders on the same tick must share 1 baseline materialization, got $step10Materializations",
            )
            assertTrue(onStepCounts.all { it == 1 }, "All 9 AI controllers must execute once at step 10")

            // Advance through step 25 (another decision batch at step 20) to verify deterministic replay.
            for (step in 11L..25L) {
                sim.advanceSandbox(tick(step), emptyList(), materializeObservation = false)
            }
            return sim to onStepCounts.toList()
        }

        val (simA, countsA) = runTrial()
        val (simB, countsB) = runTrial()
        try {
            assertEquals(countsA, countsB)
            val obsA = simA.observe().also { it.ensureMaterialized() }
            val obsB = simB.observe().also { it.ensureMaterialized() }
            assertEquals(
                obsA.units.map { Triple(it.unitId, it.position, it.tasks.map { t -> t.kind to t.target }) },
                obsB.units.map { Triple(it.unitId, it.position, it.tasks.map { t -> t.kind to t.target }) },
            )
            assertEquals(obsA.economy?.balances, obsB.economy?.balances)
            for (seat in 2..10) {
                val tank = obsA.units.first { it.unitId == "p$seat-tank" }
                assertNotNull(tank.moveTarget, "Expected tank for p$seat to be actively moving")
            }
        } finally {
            simA.close()
            simB.close()
        }
    }

    @Test
    fun h02_tenSeatsWith130BuildingsHitVariableLengthBitMaskFastPathAndDetectNewSightings() {
        val (defs, maintenance) = loadBuiltInCore()
        val map = buildMap(140, 140)
        val players = (1..10).map { idx ->
            Player("p$idx", if (idx == 1) PlayerControl.LOCAL else PlayerControl.AI, "t$idx")
        }
        val spawns = ArrayList<UnitSpawn>(140)
        // 13 buildings per player * 10 players = 130 live buildings (> 64 single-Long threshold!)
        for ((pIdx, p) in players.withIndex()) {
            val baseCol = 8 + (pIdx % 5) * 26
            val baseRow = 10 + (pIdx / 5) * 65
            spawns += spawn("${p.playerId}-cc", p.playerId, "commandCenter", Position(baseCol * 20.0 + 10.0, baseRow * 20.0 + 10.0))
            for (b in 0 until 12) {
                val dc = (b % 4) * 5
                val dr = 6 + (b / 4) * 5
                val typeId = when (b % 3) {
                    0 -> "fabricatorT1"
                    1 -> "c_turret_t1"
                    else -> "landFactory"
                }
                spawns += spawn(
                    "${p.playerId}-b$b",
                    p.playerId,
                    typeId,
                    Position((baseCol + dc) * 20.0 + 10.0, (baseRow + dr) * 20.0 + 10.0),
                )
            }
        }
        // Add a fast air scout for p1 parked at its own base initially.
        spawns += spawn("p1-interceptor", "p1", "c_interceptor", Position(9 * 20.0, 11 * 20.0))

        val sim = createSim(buildScene(map, players, spawns, defs, maintenance))
        try {
            assertEquals(130, checkNotNull(sim.buildingTerrain).liveEntries.size)
            sim.advance(tick(1L))
            sim.advance(tick(2L))

            val baselineInstances = players.associate { it.playerId to checkNotNull(sim.buildingKnowledge[it.playerId]) }
            for (step in 3L..8L) {
                sim.advance(tick(step))
                for (p in players) {
                    val current = checkNotNull(sim.buildingKnowledge[p.playerId])
                    assertSame(
                        baselineInstances.getValue(p.playerId),
                        current,
                        "Expected BuildingKnowledge instance reuse above 64 buildings for ${p.playerId} on steady step $step",
                    )
                }
            }

            // Now fly p1's interceptor directly over p10's far base and confirm BuildingKnowledge updates cleanly.
            val p1BeforeRevision = checkNotNull(sim.buildingKnowledge["p1"]).revision
            val p1BeforeCount = checkNotNull(sim.buildingKnowledge["p1"]).cells.size
            val targetP10Base = Position((8 + 4 * 26) * 20.0 + 20.0, (10 + 65) * 20.0 + 20.0)
            assertIs<ActionResult.Accepted>(
                sim.submit(MoveAction("scout-p10", "p1", "p1-interceptor", targetP10Base, sim.world)),
            )
            var step = 9L
            while (step <= 900L && checkNotNull(sim.buildingKnowledge["p1"]).revision == p1BeforeRevision) {
                sim.advance(tick(step++))
            }
            val p1After = checkNotNull(sim.buildingKnowledge["p1"])
            assertTrue(p1After.revision > p1BeforeRevision, "Expected p1 buildingKnowledge revision to advance upon scouting p10 base")
            assertTrue(p1After.cells.size > p1BeforeCount, "Expected p1 authorized building cells to include newly sighted enemy buildings")
        } finally {
            sim.close()
        }
    }

    @Test
    fun h03_350x350VisualLayersShareStaticArraysAndKeepDynamicBuildingAllocationLow() {
        val (defs, maintenance) = loadBuiltInCore()
        val map350 = buildMap(350, 350, visualLayerCount = 3)
        assertEquals(3, map350.visualLayers.size)
        for (layer in map350.visualLayers) {
            assertEquals(350 * 350, layer.cellCount)
        }
        val derived = map350.withDynamicObstacles(setOf(100 to 100, 100 to 101, 101 to 100))
        assertSame(map350.visualLayers, derived.visualLayers, "withDynamicObstacles must share visualLayers without copying")
        assertTrue(derived.blocking.isBlocked(100, 100))
        assertFalse(map350.blocking.isBlocked(100, 100))

        val players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2"))
        val spawns = listOf(
            spawn("p1-cc", "p1", "commandCenter", Position(1010.0, 1010.0)),
            spawn("p2-cc", "p2", "commandCenter", Position(6010.0, 6010.0)),
            spawn("p1-turret", "p1", "c_turret_t1", Position(1210.0, 1010.0)),
        )
        val sim = createSim(buildScene(map350, players, spawns, defs, maintenance, rules = null))
        try {
            val baseBt = checkNotNull(sim.buildingTerrain)
            val allLive = sim.units.values.toList()
            val twoLive = allLive.filter { it.unitId != "p1-turret" }

            // Warm up JIT / footprint caches once.
            val warmed = BuildingTerrain.fromLive(map350, twoLive, baseBt)
            BuildingTerrain.fromLive(map350, allLive, warmed)

            val threadBean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
            if (threadBean != null && threadBean.isThreadAllocatedMemorySupported) {
                if (!threadBean.isThreadAllocatedMemoryEnabled) {
                    threadBean.isThreadAllocatedMemoryEnabled = true
                }
                val samples = LongArray(5)
                var prev = baseBt
                for (i in samples.indices) {
                    val subset = if (i % 2 == 0) twoLive else allLive
                    val beforeBytes = threadBean.getThreadAllocatedBytes(Thread.currentThread().threadId())
                    prev = BuildingTerrain.fromLive(map350, subset, prev)
                    val afterBytes = threadBean.getThreadAllocatedBytes(Thread.currentThread().threadId())
                    samples[i] = (afterBytes - beforeBytes).coerceAtLeast(0L)
                }
                samples.sort()
                val medianBytes = samples[samples.size / 2]
                assertTrue(
                    medianBytes < 300_000L,
                    "Expected 350x350 BuildingTerrain.fromLive median heap allocation < 300 KB (vs ~2.8 MB baseline), got $medianBytes bytes",
                )
            }
        } finally {
            sim.close()
        }
    }

    @Test
    fun h04_500UnitsPlusActiveAndQueuedBoardingMatchesExactTransportSemanticsInConstantTime() {
        val (defs, maintenance) = loadBuiltInCore()
        val map = buildMap(140, 140)
        val players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2"))
        val spawns = ArrayList<UnitSpawn>(510)
        spawns += spawn("p1-cc", "p1", "commandCenter", Position(210.0, 210.0))
        spawns += spawn("p2-cc", "p2", "commandCenter", Position(2510.0, 2510.0))
        // 500 background tanks spread across the map
        for (i in 0 until 500) {
            val col = 15 + (i % 25) * 4
            val row = 20 + (i / 25) * 4
            spawns += spawn("p1-bg-$i", "p1", "c_tank", Position(col * 20.0 + 10.0, row * 20.0 + 10.0))
        }
        // Boarding pair 1: immediate LOAD_INTO hovercraft
        spawns += spawn("p1-hovercraft", "p1", "hovercraft", Position(400.0, 180.0))
        spawns += spawn("p1-passenger-1", "p1", "c_tank", Position(340.0, 180.0))
        // Boarding pair 2: immediate LOAD_UP dropship
        spawns += spawn("p1-dropship", "p1", "dropship", Position(600.0, 180.0))
        spawns += spawn("p1-passenger-2", "p1", "c_tank", Position(660.0, 180.0))
        // Boarding pair 3: Shift-queued short MOVE followed by LOAD_INTO so task pops mid-match
        spawns += spawn("p1-hovercraft-2", "p1", "hovercraft", Position(860.0, 180.0))
        spawns += spawn("p1-passenger-3", "p1", "c_tank", Position(800.0, 180.0))

        val sim = createSim(buildScene(map, players, spawns, defs, maintenance, rules = null))
        try {
            assertIs<ActionResult.Accepted>(
                sim.submit(LoadAction("load-into-1", "p1", "p1-passenger-1", "p1-hovercraft", LoadDirection.INTO, sim.world)),
            )
            assertIs<ActionResult.Accepted>(
                sim.submit(LoadAction("load-up-2", "p1", "p1-dropship", "p1-passenger-2", LoadDirection.UP, sim.world)),
            )
            assertIs<ActionResult.Accepted>(
                sim.submit(MoveAction("pre-move-3", "p1", "p1-passenger-3", Position(820.0, 180.0), sim.world)),
            )
            assertIs<ActionResult.Accepted>(
                sim.submit(LoadAction("load-into-3", "p1", "p1-passenger-3", "p1-hovercraft-2", LoadDirection.INTO, sim.world, append = true)),
            )

            for (step in 1L..300L) {
                sim.advance(tick(step))
            }
            assertEquals("p1-hovercraft", sim.units.getValue("p1-passenger-1").carriedBy)
            assertEquals("p1-dropship", sim.units.getValue("p1-passenger-2").carriedBy)
            assertEquals("p1-hovercraft-2", sim.units.getValue("p1-passenger-3").carriedBy)
        } finally {
            sim.close()
        }
    }

    @Test
    fun fiveVsFiveAllyPruningTenSeatEliminationAndFactoryExitPlacementParity() {
        val (defs, maintenance) = loadBuiltInCore()
        val map = buildMap(120, 120)
        // 5v5 allied scenario: p1..p5 on team "allianceA", p6..p10 on team "allianceB"
        val players = (1..10).map { idx ->
            val team = if (idx <= 5) "allianceA" else "allianceB"
            Player("p$idx", if (idx == 1) PlayerControl.LOCAL else PlayerControl.AI, team)
        }
        val spawns = ArrayList<UnitSpawn>()
        // Cluster allianceA closely in top-left; cluster allianceB in bottom-right
        for (idx in 1..5) {
            spawns += spawn("p$idx-cc", "p$idx", "commandCenter", Position((10 + idx * 5) * 20.0 + 10.0, 210.0))
            spawns += spawn("p$idx-tank", "p$idx", "c_tank", Position((10 + idx * 5) * 20.0 + 10.0, 290.0))
        }
        for (idx in 6..10) {
            spawns += spawn("p$idx-cc", "p$idx", "commandCenter", Position((55 + (idx - 5) * 6) * 20.0 + 10.0, 2010.0))
        }
        spawns += spawn("p1-b1", "p1", "builder", Position(310.0, 410.0))
        spawns += spawn("p1-b2", "p1", "builder", Position(350.0, 410.0))

        val sim = createSim(buildScene(map, players, spawns, defs, maintenance, rules = null))
        try {
            for (step in 1L..15L) {
                sim.advance(tick(step))
            }
            // Allied tanks stand side-by-side; none should target teammates or lose HP.
            for (idx in 1..5) {
                val tank = sim.units.getValue("p$idx-tank")
                assertEquals(tank.definition.maximumHealth, tank.health)
                assertNull(tank.combat?.targetId)
            }

            // Cooperative construction (`reused` site) + placementFootprint exit-row protection:
            val factorySite = Position(20 * 20.0 + 10.0, 24 * 20.0 + 10.0)
            assertIs<ActionResult.Accepted>(
                sim.submit(BuildAction("b1-fac", "p1", "p1-b1", "landFactory", factorySite, "1".repeat(32), sim.world)),
            )
            assertIs<ActionResult.Accepted>(
                sim.submit(BuildAction("b2-fac", "p1", "p1-b2", "landFactory", factorySite, "2".repeat(32), sim.world)),
            )
            var step = 16L
            while (step <= 1500L && sim.units.values.none { it.ownerPlayerId == "p1" && it.typeId == "landFactory" && BuildingWork.isReady(it) }) {
                sim.advance(tick(step++))
            }
            val builtFactories = sim.units.values.filter { it.ownerPlayerId == "p1" && it.typeId == "landFactory" && it.alive }
            assertEquals(1, builtFactories.size, "Two builders targeting identical coordinates & type must join the same construction site")

            // `landFactory` has footprint=(-1,-1,1,1) -> rows 23..25, and placementFootprint=(-1,-1,1,3) -> rows 23..27!
            val bt = checkNotNull(sim.buildingTerrain)
            assertFalse(bt.isBuildingCell(20, 27), "Exit row +3 is outside collision footprint")
            assertTrue(bt.isPlacementCellOccupied(20, 27), "Exit row +3 must be marked occupied in placementFootprint")
            // Attempting to place a turret overlapping row 27 must not instantiate a second overlapping building.
            val overlappingTurretPos = Position(20 * 20.0 + 10.0, 27 * 20.0 + 10.0)
            sim.submit(BuildAction("b1-overlap", "p1", "p1-b1", "c_turret_t1", overlappingTurretPos, "3".repeat(32), sim.world))
            for (k in 0 until 300) {
                sim.advance(tick(step++))
            }
            assertTrue(
                sim.units.values.none { it.typeId == "c_turret_t1" && it.alive },
                "BuildingWork must block placement overlapping an existing factory's placementFootprint exit row",
            )

            // Ten-seat single-pass O(U) survival evaluation: eliminate p6..p9, match stays active; eliminate p10, allianceA wins!
            for (idx in 6..9) {
                val cc = sim.units.getValue("p$idx-cc")
                cc.health = 0.0
                cc.deathPending = true
            }
            sim.advance(tick(step++))
            for (idx in 6..9) {
                assertTrue(sim.matchRules.isPlayerEliminated("p$idx"), "Expected p$idx to be eliminated")
            }
            assertFalse(sim.matchRules.isMatchFinished, "Match must continue while p10 still has a surviving commandCenter")

            val p10Cc = sim.units.getValue("p10-cc")
            p10Cc.health = 0.0
            p10Cc.deathPending = true
            sim.advance(tick(step++))
            assertTrue(sim.matchRules.isMatchFinished, "Match must conclude immediately once all allianceB seats lose survival pivots")
            val outcome = checkNotNull(sim.observe().matchOutcome)
            assertEquals("allianceA", outcome.winningTeamId)
        } finally {
            sim.close()
        }
    }

    @Test
    fun h01_deferredWindowEventsProjectilesAndSoundsSurviveMidWindowAiWakeupAt4x() {
        val (defs, maintenance) = loadBuiltInCore()
        val map = buildMap(60, 60)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
            Player("p3", PlayerControl.AI, "t3"),
        )
        val spawns = listOf(
            spawn("p1-cc", "p1", "commandCenter", Position(120.0, 210.0)),
            spawn("p1-tank", "p1", "c_tank", Position(220.0, 210.0), heading = 90.0),
            spawn("p2-cc", "p2", "commandCenter", Position(900.0, 210.0)),
            spawn("p2-target", "p2", "c_tank", Position(320.0, 210.0), heading = 270.0),
            spawn("p2-runner", "p2", "c_tank", Position(900.0, 310.0)),
            spawn("p3-cc", "p3", "commandCenter", Position(900.0, 900.0)),
            spawn("p3-runner", "p3", "c_tank", Position(900.0, 980.0)),
        )
        val scene = buildScene(map, players, spawns, defs, maintenance, worldSeed = 778899)
        val deferredCtx = createSim(scene)
        val stepByStepCtx = createSim(scene)
        val listener = SoundListener(Position(260.0, 210.0), 400f)

        fun registerStaggeredAi(ctx: SimulationContext, pid: String, runnerId: String, wakeStep: Long) {
            ctx.registerAiController(
                ctx.world,
                pid,
                object : AiController {
                    override val id: String = "wake-$pid-$wakeStep"

                    override fun shouldRun(stepIndex: Long): Boolean = stepIndex == wakeStep

                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                        assertIs<ActionResult.Accepted>(
                            sink.submit(
                                MoveAction(
                                    actionId = sink.nextActionId("mv"),
                                    actorPlayerId = pid,
                                    unitId = runnerId,
                                    target = Position(760.0, 600.0),
                                    world = sink.world,
                                ),
                            ),
                        )
                    }
                },
            )
        }

        try {
            for (ctx in listOf(deferredCtx, stepByStepCtx)) {
                // p2 wakes up in the middle of a non-materialized 4x window (step 2); p3 wakes up at the window-end step (step 4).
                registerStaggeredAi(ctx, "p2", "p2-runner", wakeStep = 2L)
                registerStaggeredAi(ctx, "p3", "p3-runner", wakeStep = 4L)
                assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("p1-atk", "p1", "p1-tank", "p2-target", ctx.world)))
            }

            val expectedEvents = mutableListOf<Event>()
            val expectedProjEvents = mutableListOf<ProjectileEventObservation>()
            val expectedSounds = mutableListOf<String>()
            for (step in 1L..4L) {
                val isWindowEnd = step == 4L
                deferredCtx.advanceSandbox(tick(step), emptyList(), materializeObservation = isWindowEnd)
                val single = stepByStepCtx.advance(tick(step))
                expectedEvents += single.events
                expectedProjEvents += single.projectileEvents
                expectedSounds += stepByStepCtx.consumeSounds(stepByStepCtx.world, "p1", listener).sounds.map { it.eventId }
            }

            val windowObs = deferredCtx.observe()
            val windowSounds = deferredCtx.consumeSounds(deferredCtx.world, "p1", listener).sounds.map { it.eventId }
            assertTrue(expectedEvents.any { it.kind == "projectile-fired" }, "Expected tank weapon fire inside steps 1..4")
            assertTrue(expectedProjEvents.isNotEmpty(), "Expected projectile events inside steps 1..4")
            assertTrue(expectedSounds.isNotEmpty(), "Expected weapon sound triggers inside steps 1..4")
            assertEquals(expectedEvents, windowObs.events, "Mid-window AI wakeups must never drain or drop deferredWindowEvents")
            assertEquals(
                expectedProjEvents.map { it.kind to it.projectile.objectId },
                windowObs.projectileEvents.map { it.kind to it.projectile.objectId },
                "Mid-window AI wakeups must never drain or drop deferredWindowProjectileEvents",
            )
            assertEquals(expectedSounds, windowSounds, "Mid-window AI wakeups must never drain or drop deferredWindowSoundTriggers")
        } finally {
            deferredCtx.close()
            stepByStepCtx.close()
        }
    }

    @Test
    fun h01_sameStepEarlierSeatImmediateActionNeverTearsOrLeaksIntoLaterSeatBaselineObservation() {
        val (defs, maintenance) = loadBuiltInCore()
        val map = buildMap(60, 60)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
            Player("p3", PlayerControl.AI, "t3"),
        )
        // p2 and p3 bases sit within mutual sight range so p3 sees p2's construction site!
        val spawns = listOf(
            spawn("p1-cc", "p1", "commandCenter", Position(1050.0, 1050.0)),
            spawn("p2-cc", "p2", "commandCenter", Position(250.0, 250.0)),
            spawn("p2-builder", "p2", "builder", Position(310.0, 250.0)),
            spawn("p3-cc", "p3", "commandCenter", Position(450.0, 250.0)),
        )
        val sim = createSim(buildScene(map, players, spawns, defs, maintenance))
        try {
            val sitePos = Position(18 * 20.0 + 10.0, 12 * 20.0 + 10.0) // col=18, row=12 (between p2 and p3)
            var constructedSiteId: String? = null
            var p2CancelledOnDecisionStep = false
            var p3SawAliveSiteInUnits = false
            var p3SawBlockedSiteInTerrainMask = false

            sim.registerAiController(
                sim.world,
                "p2",
                object : AiController {
                    override val id: String = "p2-canceller"

                    override fun shouldRun(stepIndex: Long): Boolean = stepIndex == 1L || stepIndex == 60L

                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                        if (observation.stepIndex == 0L) {
                            assertIs<ActionResult.Accepted>(
                                sink.submit(
                                    BuildAction(
                                        sink.nextActionId("bld"),
                                        "p2",
                                        "p2-builder",
                                        "c_turret_t1",
                                        sitePos,
                                        "a".repeat(32),
                                        sink.world,
                                    ),
                                ),
                            )
                        } else {
                            val site = checkNotNull(
                                observation.units.firstOrNull { it.ownerPlayerId == "p2" && it.typeId == "c_turret_t1" && it.alive },
                            ) { "Expected unfinished c_turret_t1 site to exist before step 60" }
                            constructedSiteId = site.unitId
                            assertTrue(site.constructionProgress < 1f)
                            assertIs<ActionResult.Accepted>(
                                sink.submit(CancelConstructionAction(sink.nextActionId("cancel"), "p2", site.unitId, sink.world)),
                            )
                            p2CancelledOnDecisionStep = true
                        }
                    }
                },
            )

            sim.registerAiController(
                sim.world,
                "p3",
                object : AiController {
                    override val id: String = "p3-observer"

                    override fun shouldRun(stepIndex: Long): Boolean = stepIndex == 60L

                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                        assertTrue(p2CancelledOnDecisionStep, "Seat p2 must have already executed earlier in the same tick")
                        val siteId = checkNotNull(constructedSiteId)
                        p3SawAliveSiteInUnits = observation.units.any { it.unitId == siteId && it.alive }
                        val preview = checkNotNull(observation.previewConstruction("c_turret_t1", sitePos, defs))
                        p3SawBlockedSiteInTerrainMask = preview.state == ConstructionPreviewState.BLOCKED &&
                            observation.isKnownTerrainPassable(18, 12, MovementType.LAND) == false
                    }
                },
            )

            for (step in 1L..60L) {
                sim.advance(tick(step))
            }
            assertTrue(p2CancelledOnDecisionStep)
            assertTrue(p3SawAliveSiteInUnits, "Later seat p3 must still see step-start unit state on the same tick")
            assertTrue(
                p3SawBlockedSiteInTerrainMask,
                "Later seat p3's authorizedTerrain/buildingKnowledge must stay coherent with step-start units (no torn snapshot)",
            )
            // By step 9 (after step 8 committed), p3's fresh observation reflects the cancelled site cleanly.
            val p3After = sim.observePlayer(sim.world, "p3")
            assertFalse(p3After.units.any { it.unitId == constructedSiteId && it.alive })
            assertTrue(p3After.isKnownTerrainPassable(18, 12, MovementType.LAND))
        } finally {
            sim.close()
        }
    }
}
