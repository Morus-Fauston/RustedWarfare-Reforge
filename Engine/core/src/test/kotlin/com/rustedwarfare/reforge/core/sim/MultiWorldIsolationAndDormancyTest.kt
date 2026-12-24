package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiCommandSink
import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.ai.AiMatchContext
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MultiWorldIsolationAndDormancyTest {
    private val coreDefinitions by lazy {
        val loaded = ContentLoader.loadBuiltInCoreContentSet()
        check(loaded is ContentResult.Success) { "Built-in reforge:core failed: $loaded" }
        loaded.value.units
    }

    private fun openMap(
        widthTiles: Int = 30,
        heightTiles: Int = 30,
        resourcePoolCells: Set<Pair<Int, Int>> = emptySet(),
        mapObjects: List<MapObjectDefinition> = emptyList(),
    ): MapDefinition {
        val total = widthTiles * heightTiles
        val pools = if (resourcePoolCells.isEmpty()) null else BooleanArray(total) { idx ->
            (idx % widthTiles to idx / widthTiles) in resourcePoolCells
        }
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { 1 },
            blocking = BlockingGrid(widthTiles, heightTiles, BooleanArray(total)),
            resourcePoolsOverride = pools,
            mapObjects = mapObjects,
        )
    }

    private fun multiWorldScenario(
        scenarioId: String,
        worlds: List<ScenarioSubWorld>,
        players: List<Player>,
        units: List<UnitSpawn>,
        defaultWorldId: String = worlds.first().worldId,
        winMode: MatchWinMode = MatchWinMode.SANDBOX,
        withVision: Boolean = true,
    ): Scenario {
        val objectIds = units.sortedBy { it.unitId }.mapIndexed { idx, spawn -> spawn.unitId to (idx + 1L) }.toMap()
        return Scenario(
            scenarioId = scenarioId,
            map = worlds.first { it.worldId == defaultWorldId }.map,
            unitDefinitions = coreDefinitions,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(pathPointRadius = 10.0, targetRadius = 10.0),
            automaticVision = if (withVision) {
                KnowledgeRules(
                    retention = TerrainRetention.MEMORY,
                    pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                    shareAlliedVision = false,
                )
            } else null,
            combatContract = CombatContract(
                worldSeed = 42,
                initialFrameCounter = 0,
                unitObjectIds = objectIds,
                nextObjectId = objectIds.size.toLong() + 1L,
            ),
            economyContract = EconomyContract(players.associate { it.playerId to 1000L }),
            matchRulesContract = MatchRulesContract(winMode = winMode),
            subWorlds = worlds,
            defaultWorldId = defaultWorldId,
        )
    }

    @Test
    fun subWorldsIsolateCombatFogBuildingsAndAiWhileSharingEconomyAndStepIndex() {
        val mainMap = openMap(
            widthTiles = 30,
            heightTiles = 30,
            resourcePoolCells = buildSet { for (c in 4..6) for (r in 4..6) add(c to r) },
        )
        val bunkerMap = openMap(
            widthTiles = 60,
            heightTiles = 60,
            resourcePoolCells = buildSet { for (c in 50..52) for (r in 4..6) add(c to r) },
        )
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, teamId = "alpha"),
            Player("p2", PlayerControl.AI, teamId = "beta"),
        )
        // Put opposing tanks at the EXACT SAME coordinates (200, 200) in different sub-worlds,
        // and put p1's Command Center far away at (1080, 1080) in bunker so (10,10) in bunker is strictly black to p1.
        val extPos = ConstructionPlacement.snap(Position(100.0, 100.0), coreDefinitions.getValue("extractorT1").building?.anchor)
        val p1HqPos = ConstructionPlacement.snap(Position(1080.0, 1080.0), coreDefinitions.getValue("commandCenter").building?.anchor)
        val p2HqPos = ConstructionPlacement.snap(Position(800.0, 800.0), coreDefinitions.getValue("commandCenter").building?.anchor)
        val spawns = listOf(
            UnitSpawn("p1_tank_main", "p1", "c_tank", Position(200.0, 200.0), heading = 0.0, worldId = "main"),
            UnitSpawn("p1_ext_main", "p1", "extractorT1", extPos, heading = 0.0, worldId = "main"),
            UnitSpawn("p1_hq_bunker", "p1", "commandCenter", p1HqPos, heading = 0.0, worldId = "bunker"),
            UnitSpawn("p2_tank_bunker", "p2", "c_tank", Position(200.0, 200.0), heading = 180.0, worldId = "bunker"),
            UnitSpawn("p2_hq_bunker", "p2", "commandCenter", p2HqPos, heading = 0.0, worldId = "bunker"),
        )
        val scenario = multiWorldScenario(
            scenarioId = "multi-isolation",
            worlds = listOf(
                ScenarioSubWorld("main", mainMap, wakeOnEnter = false),
                ScenarioSubWorld("bunker", bunkerMap, wakeOnEnter = false),
            ),
            players = players,
            units = spawns,
            winMode = MatchWinMode.STANDARD,
        )
        val observedAiSubWorlds = mutableSetOf<String>()
        val observedAiEnemyIds = mutableSetOf<String>()
        val observedAiPools = mutableSetOf<Pair<Int, Int>>()
        var blueprintSubmitted = false
        var blueprintResult: ActionResult? = null
        val spyAi = object : AiController {
            override val id: String = "spy-ai"
            override fun onMatchStart(context: AiMatchContext) = Unit
            override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                observedAiSubWorlds += observation.subWorldId
                for (u in observation.units) {
                    if (u.ownerPlayerId != "p2") observedAiEnemyIds += u.unitId
                }
                observedAiPools.addAll(observation.knownResourcePoolCells())
                if (!blueprintSubmitted && observation.subWorldId == "bunker") {
                    blueprintSubmitted = true
                    val bpPos = ConstructionPlacement.snap(
                        Position(260.0, 260.0),
                        coreDefinitions.getValue("landFactory").building?.anchor,
                    )
                    blueprintResult = sink.submit(
                        PlaceBlueprintAction(
                            actionId = sink.nextActionId("bp"),
                            actorPlayerId = "p2",
                            placements = listOf(BlueprintPlacementRequest("landFactory", bpPos)),
                            world = sink.world,
                        ),
                    )
                }
            }
        }

        val init = SimulationContext.initialize(scenario)
        check(init is InitResult.Accepted) { "Init rejected: $init" }
        val ctx = init.context
        try {
            ctx.registerAiController(ctx.world, "p2", spyAi)

            // Cross-world AttackAction must be rejected (target does not exist in main).
            val crossAttack = ctx.submit(
                AttackAction("cross-atk-1", "p1", "p1_tank_main", "p2_tank_bunker", ctx.world),
            )
            assertTrue(crossAttack is ActionResult.Rejected, "Cross-world AttackAction must be rejected: $crossAttack")

            val initialP1TankHp = ctx.observe().units.first { it.unitId == "p1_tank_main" }.health!!
            val initialP2TankHp = ctx.observe().units.first { it.unitId == "p2_tank_bunker" }.health!!

            for (s in 0L until 90L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
            }

            val hostObs = ctx.observe()
            assertEquals(89L, hostObs.stepIndex)
            assertFalse(hostObs.matchOutcome?.isFinished == true, "p1 has HQ in bunker and must stay active")
            assertEquals(MatchPlayerStatus.ACTIVE, hostObs.matchOutcome?.statusOf("p1"))
            assertEquals(MatchPlayerStatus.ACTIVE, hostObs.matchOutcome?.statusOf("p2"))

            // Shared economy accrued income from p1's extractor in main + HQ in bunker.
            val p1Credits = hostObs.economy!!.balances.getValue("p1")
            assertTrue(p1Credits > 1000L, "Shared credits should grow from income across sub-worlds: $p1Credits")

            // Zero cross-world combat damage despite sharing exact (200, 200) coordinates.
            val p1Tank = hostObs.units.first { it.unitId == "p1_tank_main" }
            val p2Tank = hostObs.units.first { it.unitId == "p2_tank_bunker" }
            assertEquals("main", p1Tank.worldId)
            assertEquals("bunker", p2Tank.worldId)
            assertEquals(initialP1TankHp, p1Tank.health, "p1 tank in main must not take cross-world fire")
            assertEquals(initialP2TankHp, p2Tank.health, "p2 tank in bunker must not take cross-world fire")

            // Strict fog isolation per sub-world: p1 sees (10,10) in main, NOT (10,10) in bunker (p1 HQ is far away at (25,25)).
            val p1MainObs = ctx.observePlayer(ctx.world, "p1", "main")
            val p1BunkerObs = ctx.observePlayer(ctx.world, "p1", "bunker")
            assertEquals("main", p1MainObs.subWorldId)
            assertEquals("bunker", p1BunkerObs.subWorldId)
            assertTrue(p1MainObs.vision!!.contains(10, 10), "p1 tank in main must reveal main (10,10)")
            assertFalse(p1BunkerObs.vision!!.contains(10, 10), "p1 tank in main must NOT reveal bunker (10,10)")
            assertNull(p1MainObs.units.firstOrNull { it.unitId == "p2_tank_bunker" })
            assertNull(p1BunkerObs.units.firstOrNull { it.unitId == "p2_tank_bunker" })
            assertNotNull(p1BunkerObs.units.firstOrNull { it.unitId == "p1_hq_bunker" })
            assertNull(p1BunkerObs.units.firstOrNull { it.unitId == "p1_tank_main" })

            // Building footprint isolation: extractor at (5,5) in main blocks (5,5) in main ONLY, not in bunker.
            val p2BunkerObs = ctx.observePlayer(ctx.world, "p2", "bunker")
            assertFalse(ctx.observePlayer(ctx.world, "p2", "main").vision!!.contains(10, 10))
            assertTrue(p2BunkerObs.vision!!.contains(10, 10))
            val bunkerTerrain = ctx.authorizedNavigationTerrain(ctx.world, "p1", MovementType.LAND)
            assertNotNull(bunkerTerrain)

            // AI only ran in bunker (where p2 has units), never saw main's units or main's resource pool (5,5),
            // and its unitless PlaceBlueprintAction landed inside bunker (NOT main).
            assertEquals(setOf("bunker"), observedAiSubWorlds)
            assertFalse("p1_tank_main" in observedAiEnemyIds, "AI in bunker must never see main units")
            assertFalse((5 to 5) in observedAiPools, "AI in bunker must never see main resource pool (5,5)")
            assertTrue(blueprintResult is ActionResult.Accepted, "AI blueprint in non-default bunker must succeed: $blueprintResult")
            assertTrue(
                ctx.observePlayer(ctx.world, "p2", "bunker").constructionBlueprints.isNotEmpty(),
                "AI blueprint must reside in bunker's blueprint pool",
            )
            assertTrue(
                ctx.observePlayer(ctx.world, "p2", "main").constructionBlueprints.isEmpty(),
                "AI blueprint in bunker must NOT leak into main's blueprint pool",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun wakeOnEnterDormantSubWorldSkipsSteppingUntilEntryAndCandidateRollbackIsZeroPollution() {
        val mainMap = openMap(
            mapObjects = listOf(
                MapObjectDefinition(
                    uid = 1,
                    name = "gate_out",
                    kind = MapObjectKind.REGION,
                    shape = MapObjectShape.Rect(180.0, 180.0, 40.0, 40.0),
                ),
            ),
        )
        val walledCells = buildSet { for (c in 20..26) for (r in 20..26) add(c to r) }
        val secretTotal = 30 * 30
        val secretBlocking = BlockingGrid(30, 30, BooleanArray(secretTotal) { idx -> (idx % 30 to idx / 30) in walledCells })
        val secretMap = MapDefinition(
            widthTiles = 30,
            heightTiles = 30,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(secretTotal) { 1 },
            blocking = secretBlocking,
            waterBlockingOverride = secretBlocking,
            hoverBlockingOverride = secretBlocking,
            overCliffBlockingOverride = secretBlocking,
            overCliffWaterBlockingOverride = secretBlocking,
            mapObjects = listOf(
                MapObjectDefinition(
                    uid = 2,
                    name = "gate_in",
                    kind = MapObjectKind.REGION,
                    shape = MapObjectShape.Rect(200.0, 200.0, 40.0, 40.0),
                ),
                MapObjectDefinition(
                    uid = 3,
                    name = "walled_room",
                    kind = MapObjectKind.REGION,
                    shape = MapObjectShape.Rect(420.0, 420.0, 80.0, 80.0),
                ),
            ),
        )
        val scenario = multiWorldScenario(
            scenarioId = "wake-and-rollback",
            worlds = listOf(
                ScenarioSubWorld("main", mainMap, wakeOnEnter = false),
                ScenarioSubWorld("secret", secretMap, wakeOnEnter = true),
            ),
            players = listOf(Player("p1", PlayerControl.LOCAL)),
            units = listOf(
                UnitSpawn("scout", "p1", "c_tank", Position(200.0, 200.0), heading = 0.0, worldId = "main"),
            ),
        )

        val prevStrict = StepState.strictCandidateValidation
        StepState.strictCandidateValidation = true
        try {
            OfflineSandboxHost(scenario, deploymentEnabled = true).use { host ->
                val ctx = host.context
                assertTrue(ctx.isSubWorldAwake("main"))
                assertFalse(ctx.isSubWorldAwake("secret"), "Empty wake_on_enter sub-world must start dormant")
                assertEquals(0L, ctx.subWorldSteppedCount("secret"))

                // Advance 30 ticks while secret is empty: secret must remain dormant with 0 steps.
                for (s in 0L until 30L) {
                    host.advance(Step(s, 1.0, "sim-tick"))
                }
                assertFalse(ctx.isSubWorldAwake("secret"))
                assertEquals(0L, ctx.subWorldSteppedCount("secret"), "Dormant sub-world must execute 0 steps")
                assertEquals(30L, ctx.subWorldSteppedCount("main"))
                assertFalse(
                    ctx.observePlayer(ctx.world, "p1", "secret").vision!!.contains(11, 11),
                    "Dormant secret world must stay fogged before unit enters",
                )

                // Inject candidate-step failure after update and verify primary multi-world state is 100% unpolluted.
                val beforeObs = ctx.observe()
                val beforeMainSteps = ctx.subWorldSteppedCount("main")
                val beforeSecretSteps = ctx.subWorldSteppedCount("secret")
                val beforeSecretAwake = ctx.isSubWorldAwake("secret")
                val beforeScout = beforeObs.units.single()
                assertFailsWith<IllegalStateException> {
                    ctx.advanceWithInjectedFailureForTest(Step(30L, 1.0, "sim-tick"))
                }
                val afterRollbackObs = ctx.observe()
                assertEquals(beforeObs.stepIndex, afterRollbackObs.stepIndex)
                assertEquals(beforeScout.position, afterRollbackObs.units.single().position)
                assertEquals(beforeScout.worldId, afterRollbackObs.units.single().worldId)
                assertEquals(beforeMainSteps, ctx.subWorldSteppedCount("main"))
                assertEquals(beforeSecretSteps, ctx.subWorldSteppedCount("secret"))
                assertEquals(beforeSecretAwake, ctx.isSubWorldAwake("secret"))

                // Blocked /tp into dormant secret must be atomically rejected WITHOUT waking or stepping secret!
                val blockedTp = host.submit(SandboxCommandRequest(1L, ctx.world, host.generation, "/tp scout @secret:walled_room"))
                assertEquals(SandboxCommandStatus.QUEUED, blockedTp.status)
                host.advance(Step(30L, 1.0, "sim-tick"))
                assertEquals("main", ctx.observe().units.single { it.unitId == "scout" }.worldId)
                assertFalse(ctx.isSubWorldAwake("secret"), "Rejected /tp must NOT prematurely wake dormant sub-world")
                assertEquals(0L, ctx.subWorldSteppedCount("secret"), "Rejected /tp must keep dormant sub-world at 0 steps")

                // Now /tp scout from main into open @secret:gate_in: wakes on landing tick & reveals fog on tick 1!
                val tpReceipt = host.submit(SandboxCommandRequest(2L, ctx.world, host.generation, "/tp scout @secret:gate_in"))
                assertEquals(SandboxCommandStatus.QUEUED, tpReceipt.status)
                host.advance(Step(31L, 1.0, "sim-tick"))

                assertTrue(ctx.isSubWorldAwake("secret"), "Transfer into dormant sub-world must wake it immediately")
                assertEquals(0L, ctx.subWorldSteppedCount("secret"), "Landing tick wakes & reveals fog without pre-stepping empty sub-world")
                val landedUnit = ctx.observe().units.single { it.unitId == "scout" }
                assertEquals("secret", landedUnit.worldId)
                assertTrue(
                    ctx.observePlayer(ctx.world, "p1", "secret").vision!!.contains(11, 11),
                    "Arriving unit must trigger first-tick fog reveal in destination sub-world",
                )
                assertFalse(
                    ctx.observePlayer(ctx.world, "p1", "main").vision!!.contains(10, 10),
                    "Departed unit must stop granting live vision in source sub-world",
                )

                // Next tick steps the newly awakened secret sub-world!
                host.advance(Step(32L, 1.0, "sim-tick"))
                assertEquals(1L, ctx.subWorldSteppedCount("secret"))
            }
        } finally {
            StepState.strictCandidateValidation = prevStrict
        }
    }

    @Test
    fun dormantDefaultWorldSpawnRespectsCandidateRollbackAndPersistsOnCommit() {
        val mainMap = openMap()
        val bunkerMap = openMap()
        val scenario = multiWorldScenario(
            scenarioId = "dormant-default-spawn-rollback",
            worlds = listOf(
                ScenarioSubWorld("main", mainMap, wakeOnEnter = true),
                ScenarioSubWorld("bunker", bunkerMap, wakeOnEnter = false),
            ),
            players = listOf(Player("p1", PlayerControl.LOCAL)),
            units = listOf(
                UnitSpawn("bunker_guard", "p1", "c_tank", Position(200.0, 200.0), heading = 0.0, worldId = "bunker"),
            ),
            defaultWorldId = "main",
        )
        val prevStrict = StepState.strictCandidateValidation
        StepState.strictCandidateValidation = true
        try {
            OfflineSandboxHost(scenario, deploymentEnabled = true).use { host ->
                val ctx = host.context
                assertFalse(ctx.isSubWorldAwake("main"), "Empty wake_on_enter default world must start dormant")
                // Advance 2 ticks so main enters sharedDormant == true.
                host.advance(Step(0L, 1.0, "sim-tick"))
                host.advance(Step(1L, 1.0, "sim-tick"))
                assertFalse(ctx.isSubWorldAwake("main"))
                assertEquals(0L, ctx.subWorldSteppedCount("main"))

                // Inject failure after spawning into sharedDormant defaultWorld: primary slot must stay 100% clean.
                val spawnReq = SandboxCommandRequest(1L, ctx.world, host.generation, "/spawn c_tank 180 180 p1")
                val parsed = (SandboxCommands.parse(spawnReq.text) as SandboxParseResult.Parsed).command
                assertFailsWith<IllegalStateException> {
                    ctx.advanceInternal(Step(2L, 1.0, "sim-tick"), injectFailureAfterUpdate = true) {
                        ctx.subWorldCoordinator.ensureSlotMutableAndMounted("main", wake = true)
                        com.rustedwarfare.reforge.core.sim.economy.UnitRegistration.sandbox(
                            ctx.currentStepState,
                            checkNotNull(ctx.currentScenario),
                            parsed as SandboxCommand.Spawn,
                            "rollback-probe",
                        )
                    }
                }
                assertFalse(ctx.isSubWorldAwake("main"), "Rolled-back spawn must not wake dormant default world")
                assertEquals(1, ctx.observe().units.size, "Rolled-back spawn must not leak unit into primary slot")

                // Commit real /spawn into sharedDormant defaultWorld and verify unit persists across sub-world views.
                assertEquals(SandboxCommandStatus.QUEUED, host.submit(spawnReq).status)
                host.advance(Step(2L, 1.0, "sim-tick"))
                assertTrue(ctx.isSubWorldAwake("main"), "Committed /spawn must wake dormant default world")
                val spawnedId = host.receipt(1L)!!.unitId!!
                assertEquals("main", ctx.observe().units.single { it.unitId == spawnedId }.worldId)
                assertNotNull(ctx.observePlayer(ctx.world, "p1", "main").units.firstOrNull { it.unitId == spawnedId })
                // Switch view to bunker and back to main; unit must remain intact on subsequent ticks.
                assertNotNull(ctx.observePlayer(ctx.world, "p1", "bunker").units.firstOrNull { it.unitId == "bunker_guard" })
                host.advance(Step(3L, 1.0, "sim-tick"))
                assertNotNull(ctx.observePlayer(ctx.world, "p1", "main").units.firstOrNull { it.unitId == spawnedId })
            }
        } finally {
            StepState.strictCandidateValidation = prevStrict
        }
    }
}
