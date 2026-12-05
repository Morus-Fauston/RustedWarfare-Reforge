package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiCommandSink
import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.ai.AiMatchContext
import com.rustedwarfare.reforge.core.ai.AiReachabilityAndGeometry
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Focused behavioral, fog-isolation, and performance-contract regressions for `ENG-P026-005`
 * (`ADR-022` / `ADR-019` / Spec §4):
 * 1. Direct lightweight AI observation (`AiSessionHost` -> `WorldObservationBuilder.observeAiSeatDirectly`)
 *    produces zero full-world UI `Observation` materializations (`materializedObservationCount == 0`) on
 *    deferred AI ticks while enforcing strict `ADR-019` fog isolation, enemy sanitization, and full
 *    economy/queue/terrain-mask parity with `observePlayer`;
 * 2. `PlayerObservation.previewConstruction` spatial occupancy index matches exact visibility/queue/blueprint
 *    overlap semantics across `replacingConstructorQueue = false / true` and repeated queries;
 * 3. `AiReachabilityAndGeometry.resolveReachableCombatTarget` positive snap cache reuses `maxSnapRing = 16`
 *    coastal scans across sibling warships on the same tick with exact tie-breaking parity;
 * 4. `MatchRuleEngine.prepareAutomaticKnowledge` zero-allocation unchanged-vision fast path and
 *    `CombatSimulation.updateNamedWeapons` hostile-free short-circuit + distance-first filtering preserve
 *    exact engagement and stationary fog semantics.
 */
class EngP026005AiCombatAndVisionPerfTest {

    private fun tick(index: Long): Step = Step(index, 1.0, "sim-tick")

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

    private fun openWaterLandSplitMap(width: Int = 60, height: Int = 40): MapDefinition {
        val cellCount = width * height
        val landBlocked = BooleanArray(cellCount)
        val waterBlocked = BooleanArray(cellCount)
        val falseGrid = BooleanArray(cellCount)
        val liquid = BooleanArray(cellCount)
        for (r in 0 until height) {
            for (c in 0 until width) {
                val idx = r * width + c
                val isWater = c < 30
                liquid[idx] = isWater
                landBlocked[idx] = isWater
                waterBlocked[idx] = !isWater
            }
        }
        val dummyTileSet = TileSetDefinition(1, "test", 20, 20, Path.of("dummy.png"), emptySet())
        val ground = IntArray(cellCount) { 1 }
        return MapDefinition(
            widthTiles = width,
            heightTiles = height,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(dummyTileSet),
            groundGids = ground,
            blocking = BlockingGrid(width, height, landBlocked),
            waterBlockingOverride = BlockingGrid(width, height, waterBlocked),
            hoverBlockingOverride = BlockingGrid(width, height, falseGrid),
            overCliffBlockingOverride = BlockingGrid(width, height, falseGrid),
            overCliffWaterBlockingOverride = BlockingGrid(width, height, falseGrid),
            waterCellsOverride = liquid,
            nativeLiquidCellsOverride = liquid,
            triggerInfo = MapTriggerInfo(mapType = "skirmish"),
        )
    }

    private fun buildScene(
        scenarioId: String,
        map: MapDefinition,
        players: List<Player>,
        units: List<UnitSpawn>,
        defs: Map<String, UnitDefinition>,
        maintenance: MaintenanceContract,
        rules: KnowledgeRules? = null,
        balances: Map<String, Long> = players.associate { it.playerId to 4_000L },
    ): Scenario {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        return Scenario(
            scenarioId = scenarioId,
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = rules,
            combatContract = CombatContract(2026005, -1, objIds, (units.size + 100).toLong()),
            economyContract = EconomyContract(balances),
            maintenanceContract = maintenance,
            matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        )
    }

    private fun createSim(scenario: Scenario): SimulationContext = when (val init = SimulationContext.initialize(scenario)) {
        is InitResult.Accepted -> init.context
        is InitResult.Rejected -> fail("Scenario rejected: ${init.error}")
    }

    @Test
    fun `direct lightweight AI observation achieves zero UI materialization and preserves strict ADR-019 fog parity`() {
        val (defs, maintenance) = loadBuiltInCore()
        val map = openWaterLandSplitMap(width = 80, height = 40)
        // Place p1 on east land (x=1100), p2 visible scout nearby (x=1180), and p2 hidden base far away (x=1520)
        val scenario = buildScene(
            scenarioId = "p026-005-ai-direct-fog",
            map = map,
            players = listOf(
                Player("p1", PlayerControl.AI, "t1"),
                Player("p2", PlayerControl.AI, "t2"),
            ),
            units = listOf(
                UnitSpawn("p1-fac", "p1", "landFactory", Position(1100.0, 400.0), heading = 0.0),
                UnitSpawn("p1-tank", "p1", "c_tank", Position(1140.0, 400.0), heading = 0.0),
                UnitSpawn("p2-visible", "p2", "c_tank", Position(1180.0, 400.0), heading = 180.0),
                UnitSpawn("p2-hidden", "p2", "landFactory", Position(1520.0, 740.0), heading = 180.0),
            ),
            defs = defs,
            maintenance = maintenance,
            rules = KnowledgeRules(
                retention = TerrainRetention.MEMORY,
                pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                shareAlliedVision = true,
            ),
        )

        var capturedP1Obs: PlayerObservation? = null
        var p1Steps = 0
        val ctx = createSim(scenario)
        try {
            ctx.registerAiController(
                ctx.world,
                "p1",
                object : AiController {
                    override val id: String = "p026-005-p1"
                    override fun shouldRun(stepIndex: Long): Boolean = stepIndex % 2L == 0L
                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                        p1Steps++
                        capturedP1Obs = observation
                        if (observation.stepIndex == 0L) {
                            sink.submit(ProduceAction(sink.nextActionId("prod"), "p1", "p1-fac", "c_tank", "00000000000000000000000000000011", sink.world))
                        }
                    }
                },
            )
            ctx.registerAiController(
                ctx.world,
                "p2",
                object : AiController {
                    override val id: String = "p026-005-p2"
                    override fun shouldRun(stepIndex: Long): Boolean = stepIndex == 0L
                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                        sink.submit(MoveAction(sink.nextActionId("mv"), "p2", "p2-visible", Position(1300.0, 400.0), sink.world))
                    }
                },
            )

            // Advance 6 deferred steps (4x/8x non-render fast path): zero full-world UI materializations!
            for (step in 1L..6L) {
                ctx.advanceSandbox(tick(step), emptyList(), materializeObservation = false)
            }
            assertEquals(
                0L,
                ctx.materializedObservationCount,
                "Deferred AI steps must bypass full-world UI Observation materialization completely",
            )
            assertTrue(p1Steps >= 3, "Expected p1 AI to run on even steps, got $p1Steps")

            val directObs = checkNotNull(capturedP1Obs)
            val fullPlayerObs = ctx.observePlayer(ctx.world, "p1")

            // Strict ADR-019 fog isolation: hidden enemy factory must NEVER leak
            assertNull(directObs.units.firstOrNull { it.unitId == "p2-hidden" }, "Fog-hidden enemy must not leak to AI")
            val visEnemy = directObs.units.firstOrNull { it.unitId == "p2-visible" }
            assertNotNull(visEnemy, "In-vision enemy tank must appear in lightweight AI observation")
            assertNull(visEnemy.moveTarget, "Enemy moveTarget must stay sanitized")
            assertTrue(visEnemy.tasks.isEmpty(), "Enemy tasks must stay sanitized")
            assertNull(visEnemy.attackTargetId, "Enemy attackTargetId must stay sanitized")
            assertNull(visEnemy.factoryRally, "Enemy factoryRally must stay sanitized")

            // Exact parity with full PlayerObservation on own economy, queues, visible unit IDs, and terrain mask
            assertEquals(fullPlayerObs.units.map { it.unitId }, directObs.units.map { it.unitId })
            assertEquals(fullPlayerObs.balance, directObs.balance)
            assertEquals(fullPlayerObs.factoryQueues.map { it.factoryId }, directObs.factoryQueues.map { it.factoryId })
            assertTrue(directObs.isCellKnown(55, 20), "Own factory tile must be known in authorizedTerrain")
            assertTrue(!directObs.isCellKnown(76, 37), "Unexplored enemy corner must remain unknown in authorizedTerrain")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `previewConstruction spatial occupancy index preserves exact overlap and replacingConstructorQueue semantics`() {
        val (defs, maintenance) = loadBuiltInCore()
        val map = openWaterLandSplitMap(width = 60, height = 40)
        val scenario = buildScene(
            scenarioId = "p026-005-preview-index",
            map = map,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1")),
            units = listOf(
                UnitSpawn("b1", "p1", "builder", Position(820.0, 400.0), heading = 0.0),
                UnitSpawn("b2", "p1", "builder", Position(820.0, 440.0), heading = 0.0),
                UnitSpawn("existing-fac", "p1", "landFactory", Position(900.0, 400.0), heading = 0.0),
            ),
            defs = defs,
            maintenance = maintenance,
        )

        val ctx = createSim(scenario)
        try {
            val buildType = checkNotNull(defs.getValue("builder").builder).buildingTypeIds.first { id ->
                val d = defs[id]
                d?.building != null && !d.building.requiresResourcePool && d.foundationMovementType != MovementType.WATER
            }
            val queuedPos = Position(1000.0, 400.0)
            val buildRes = ctx.submit(BuildAction("act-b1", "p1", "b1", buildType, queuedPos, "00000000000000000000000000000001", ctx.world))
            assertTrue(buildRes is ActionResult.Accepted, "BuildAction must be accepted: $buildRes")
            val bpPos = Position(1080.0, 400.0)
            val bpRes = ctx.submit(
                PlaceBlueprintAction(
                    actionId = "act-bp",
                    actorPlayerId = "p1",
                    placements = listOf(BlueprintPlacementRequest(buildType, bpPos)),
                    world = ctx.world,
                ),
            )
            assertTrue(bpRes is ActionResult.Accepted, "PlaceBlueprintAction must be accepted: $bpRes")

            val obs = ctx.observePlayer(ctx.world, "p1")
            // 1. Overlaps existing live building -> BLOCKED
            val hitExisting = checkNotNull(obs.previewConstruction(buildType, Position(900.0, 400.0), defs))
            assertEquals(ConstructionPreviewState.BLOCKED, hitExisting.state)

            // 2. Overlaps b1's queued build: blocked normally & when replacing b2, CLEAR when replacing b1 itself
            val hitQueuedDefault = checkNotNull(obs.previewConstruction(buildType, queuedPos, defs))
            assertEquals(ConstructionPreviewState.BLOCKED, hitQueuedDefault.state)
            val hitQueuedOtherBuilder = checkNotNull(
                obs.previewConstruction(buildType, queuedPos, defs, constructorUnitIds = setOf("b2"), replacingConstructorQueue = true),
            )
            assertEquals(ConstructionPreviewState.BLOCKED, hitQueuedOtherBuilder.state)
            val clearReplacingSelf = checkNotNull(
                obs.previewConstruction(buildType, queuedPos, defs, constructorUnitIds = setOf("b1"), replacingConstructorQueue = true),
            )
            assertEquals(ConstructionPreviewState.CLEAR, clearReplacingSelf.state)

            // 3. Overlaps own blueprint -> BLOCKED when checkQueuedSelfOverlap=true, CLEAR when false
            val hitBp = checkNotNull(obs.previewConstruction(buildType, bpPos, defs, checkQueuedSelfOverlap = true))
            assertEquals(ConstructionPreviewState.BLOCKED, hitBp.state)
            val ignoreBp = checkNotNull(obs.previewConstruction(buildType, bpPos, defs, checkQueuedSelfOverlap = false))
            assertEquals(ConstructionPreviewState.CLEAR, ignoreBp.state)

            // 4. Open land spot -> CLEAR (exercises cached index reuse)
            val clearSpot = checkNotNull(obs.previewConstruction(buildType, Position(1000.0, 540.0), defs))
            assertEquals(ConstructionPreviewState.CLEAR, clearSpot.state)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `naval coastal target snapping reuses positive per-step cache across sibling warships with exact tie-break`() {
        val (defs, maintenance) = loadBuiltInCore()
        val map = openWaterLandSplitMap(width = 60, height = 40)
        // Ships on west water (x < 600), hostile building slightly inland on east land (col=33, x=670)
        val scenario = buildScene(
            scenarioId = "p026-005-naval-snap-cache",
            map = map,
            players = listOf(
                Player("p1", PlayerControl.AI, "t1"),
                Player("p2", PlayerControl.AI, "t2"),
            ),
            units = listOf(
                UnitSpawn("ship-n", "p1", "gunBoat", Position(520.0, 340.0), heading = 0.0),
                UnitSpawn("ship-m", "p1", "gunBoat", Position(520.0, 400.0), heading = 0.0),
                UnitSpawn("ship-s", "p1", "gunBoat", Position(520.0, 460.0), heading = 0.0),
                UnitSpawn("enemy-base", "p2", "landFactory", Position(670.0, 400.0), heading = 0.0),
            ),
            defs = defs,
            maintenance = maintenance,
        )

        var capturedCtx: AiMatchContext? = null
        val ctx = createSim(scenario)
        try {
            ctx.registerAiController(
                ctx.world,
                "p1",
                object : AiController {
                    override val id: String = "p026-005-naval"
                    override fun onMatchStart(context: AiMatchContext) {
                        capturedCtx = context
                    }
                    override fun shouldRun(stepIndex: Long): Boolean = false
                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
                },
            )
            val aiCtx = checkNotNull(capturedCtx)
            val obs = ctx.observePlayer(ctx.world, "p1")
            val ships = obs.units.filter { it.ownerPlayerId == "p1" }.sortedBy { it.unitId }
            assertEquals(3, ships.size)
            val target = Position(670.0, 400.0)

            val cachedGeom = AiReachabilityAndGeometry()
            cachedGeom.beginStep(obs.stepIndex)
            val cachedResults = ships.map { ship ->
                cachedGeom.resolveReachableCombatTarget(aiCtx, obs, ship, target)
            }
            assertEquals(1, cachedGeom.lastStepSnapRingScans, "3 sibling warships targeting the same inland building must scan 33x33 ring once")
            assertEquals(2, cachedGeom.lastStepSnapCacheHits, "2nd and 3rd warships must hit the positive per-step snap cache")

            // Verify bit-exact parity against fresh uncached scans per ship
            for (i in ships.indices) {
                val fresh = AiReachabilityAndGeometry()
                fresh.beginStep(obs.stepIndex)
                val expected = fresh.resolveReachableCombatTarget(aiCtx, obs, ships[i], target)
                assertNotNull(expected)
                assertEquals(expected, cachedResults[i], "Cached snap target for ${ships[i].unitId} must match uncached scan bit-for-bit")
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `stationary vision fast path and named-weapon engagement stay exact across idle and combat steps`() {
        val (defs, maintenance) = loadBuiltInCore()
        val map = openWaterLandSplitMap(width = 60, height = 40)
        val scenario = buildScene(
            scenarioId = "p026-005-vision-and-combat",
            map = map,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "t1"),
                Player("p2", PlayerControl.LOCAL, "t2"),
            ),
            units = listOf(
                UnitSpawn("bs-1", "p1", "battleShip", Position(300.0, 400.0), heading = 0.0),
                UnitSpawn("enemy-ship", "p2", "gunBoat", Position(420.0, 400.0), heading = 180.0),
            ),
            defs = defs,
            maintenance = maintenance,
            rules = KnowledgeRules(
                retention = TerrainRetention.MEMORY,
                pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                shareAlliedVision = true,
            ),
        )

        val ctx = createSim(scenario)
        try {
            val initialHp = checkNotNull(ctx.observe().units.first { it.unitId == "enemy-ship" }.health)
            // Step 1..25: battleship has named weapons & enemy gunBoat within 120px and visible; must engage and damage
            for (s in 1L..25L) {
                ctx.advance(tick(s))
            }
            val afterEnemy = ctx.observe().units.first { it.unitId == "enemy-ship" }
            assertTrue(
                !afterEnemy.alive || checkNotNull(afterEnemy.health) < initialHp,
                "Named-weapon battleship must still acquire and damage in-range visible enemy after distance-first filter",
            )
            // Vision snapshot stays valid on stationary steps
            val p1Obs = ctx.observePlayer(ctx.world, "p1")
            assertTrue(p1Obs.isCellKnown(15, 20), "Battleship tile must remain visible under unchanged-vision fast path")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `direct AI observation matches observePlayer field-for-field on same tick across HARD vs NORMAL match`() {
        val (defs, maintenance) = loadBuiltInCore()
        val map = openWaterLandSplitMap(width = 64, height = 64)
        val scenario = buildScene(
            scenarioId = "p026-005-parity-same-tick",
            map = map,
            players = listOf(
                Player("p1", PlayerControl.AI, "t1"),
                Player("p2", PlayerControl.AI, "t2"),
            ),
            units = listOf(
                UnitSpawn("p1-cc", "p1", "commandCenter", Position(700.0, 200.0), 0.0),
                UnitSpawn("p2-cc", "p2", "commandCenter", Position(1100.0, 1000.0), 0.0),
            ),
            defs = defs,
            maintenance = maintenance,
            rules = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false),
        )
        val ctx = createSim(scenario)
        try {
            ctx.registerAiController(ctx.world, "p1", com.rustedwarfare.reforge.core.ai.BasicAiControllerFactory.create(com.rustedwarfare.reforge.core.ai.BasicAiDifficulty.HARD))
            ctx.registerAiController(ctx.world, "p2", com.rustedwarfare.reforge.core.ai.BasicAiControllerFactory.create(com.rustedwarfare.reforge.core.ai.BasicAiDifficulty.NORMAL))
            for (s in 1L..600L) {
                if (s % 20L == 0L) {
                    // Snapshot lightweight direct AI projection BEFORE observePlayer drains deferred windows,
                    // then compare field-for-field against full UI observePlayer on the exact same tick.
                    val (ev, res, own) = ctx.observations.collectAiBatchEventsAndResults()
                    val (recl, _) = ctx.observations.buildUnitVisibilityMetadata()
                    val directBySeat = listOf("p1", "p2").associateWith { pid ->
                        ctx.observations.observeAiSeatDirectly(ctx.world, scenario, pid, ev, res, own, recl)
                    }
                    for (pid in listOf("p1", "p2")) {
                        val direct = directBySeat.getValue(pid)
                        val ref = ctx.observePlayer(ctx.world, pid)
                        assertEquals(ref.stepIndex, direct.stepIndex, "stepIndex diff at $s/$pid")
                        assertEquals(ref.balance, direct.balance, "balance diff at $s/$pid")
                        assertEquals(ref.credits, direct.credits, "credits diff at $s/$pid")
                        assertEquals(ref.events, direct.events, "events diff at $s/$pid")
                        assertEquals(ref.actionResults, direct.actionResults, "actionResults diff at $s/$pid")
                        assertEquals(ref.factoryQueues, direct.factoryQueues, "factoryQueues diff at $s/$pid")
                        assertEquals(ref.upgradeQueues, direct.upgradeQueues, "upgradeQueues diff at $s/$pid")
                        assertEquals(ref.constructionBlueprints, direct.constructionBlueprints, "blueprints diff at $s/$pid")
                        assertEquals(ref.destroyedBuildings, direct.destroyedBuildings, "destroyed diff at $s/$pid")
                        val normRefUnits = ref.units.map { it.copy(mechPose = null, waterPose = null, hoverPose = null, flightPose = null) }
                        assertEquals(normRefUnits, direct.units, "units diff at $s/$pid")
                    }
                }
                ctx.advanceSandbox(tick(s), emptyList(), materializeObservation = false)
            }
        } finally {
            ctx.close()
        }
    }
}
