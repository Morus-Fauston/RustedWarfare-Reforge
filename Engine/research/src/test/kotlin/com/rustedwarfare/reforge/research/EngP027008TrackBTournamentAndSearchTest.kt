package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.ai.BasicAiControllerFactory
import com.rustedwarfare.reforge.core.ai.BasicAiDifficulty
import com.rustedwarfare.reforge.core.ai.NoOpAiController
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.AttackMoveAction
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.MaintenanceContract
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SearchForkDeterminizationUnit
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.nio.file.Files
import java.util.Locale
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Verification suite for Track B multi-seed symmetric Round-Robin / Elo [TournamentRunner] and
 * [ForwardSearchRolloutEvaluator] (`ADR-024 §2.4` / `ENG-P027-008`).
 */
class EngP027008TrackBTournamentAndSearchTest {

    private val corePack: Pair<Map<String, UnitDefinition>, MaintenanceContract> by lazy {
        val pack = when (val loaded = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> loaded.value
            is ContentResult.Failure -> fail("Failed to load built-in reforge:core: ${loaded.error}")
        }
        val requiredIds = MaintenanceContract.requiredBuildingTypeIds(pack.units)
        val prices = requiredIds.associateWith { id ->
            val def = pack.units.getValue(id)
            def.siteConstruction?.price ?: def.construction?.price ?: def.build?.price ?: 1000L
        }
        pack.units to MaintenanceContract(prices)
    }

    private fun symmetricSkirmishMap(): MapDefinition {
        val w = 48
        val h = 36
        val cellCount = w * h
        val pools = setOf(6 to 10, 6 to 25, 41 to 10, 41 to 25)
        val poolFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in pools }
        val emptyBool = BooleanArray(cellCount) { false }
        val allBlocked = BooleanArray(cellCount) { true }
        val gids = IntArray(cellCount) { 1 }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = gids,
            blocking = BlockingGrid(w, h, emptyBool),
            waterBlockingOverride = BlockingGrid(w, h, allBlocked),
            hoverBlockingOverride = BlockingGrid(w, h, emptyBool),
            overCliffBlockingOverride = BlockingGrid(w, h, emptyBool),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, emptyBool),
            resourcePoolsOverride = poolFlags,
            buildingBlockedOverride = emptyBool,
            waterCellsOverride = emptyBool,
            nativeLiquidCellsOverride = emptyBool,
            cliffCellsOverride = emptyBool,
            triggerInfo = MapTriggerInfo(mapType = "skirmish", properties = emptyMap()),
        )
    }

    internal fun buildSymmetricSkirmishScenario(seed: Int): Scenario {
        val (defs, maintenance) = corePack
        val map = symmetricSkirmishMap()
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(180.0, 360.0), heading = 0.0),
            UnitSpawn("p1-lf", "p1", "landFactory", Position(250.0, 300.0), heading = 0.0),
            UnitSpawn("p1-b1", "p1", "builder", Position(160.0, 430.0), heading = 0.0),
            UnitSpawn("p1-t1", "p1", "c_tank", Position(300.0, 340.0), heading = 0.0),
            UnitSpawn("p1-t2", "p1", "c_tank", Position(300.0, 380.0), heading = 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(780.0, 360.0), heading = 180.0),
            UnitSpawn("p2-lf", "p2", "landFactory", Position(710.0, 300.0), heading = 180.0),
            UnitSpawn("p2-b1", "p2", "builder", Position(800.0, 430.0), heading = 180.0),
            UnitSpawn("p2-t1", "p2", "c_tank", Position(660.0, 340.0), heading = 180.0),
            UnitSpawn("p2-t2", "p2", "c_tank", Position(660.0, 380.0), heading = 180.0),
        )
        val objIds = spawns.sortedBy { it.unitId }.withIndex().associate { (i, s) -> s.unitId to (i + 1).toLong() }
        return Scenario(
            scenarioId = "trackb-symmetric-skirmish",
            map = map,
            unitDefinitions = defs,
            players = listOf(
                Player("p1", PlayerControl.AI, "t1"),
                Player("p2", PlayerControl.AI, "t2"),
            ),
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(
                worldSeed = seed,
                initialFrameCounter = -1,
                unitObjectIds = objIds,
                nextObjectId = (objIds.size + 1).toLong(),
            ),
            economyContract = EconomyContract(initialBalances = mapOf("p1" to 2_000L, "p2" to 2_000L)),
            maintenanceContract = maintenance,
            automaticVision = KnowledgeRules(
                retention = TerrainRetention.MEMORY,
                pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                initialTerrainKnown = false,
                shareAlliedVision = true,
            ),
            matchRulesContract = MatchRulesContract(
                winMode = MatchWinMode.STANDARD,
                incomeMultiplier = 1.0f,
            ),
        )
    }

    @Test
    fun roundRobinSideSwappingTournamentIsDeterministicAndComputesEloAndWilsonCi95() {
        val agents = listOf(
            TournamentAgent("hard") { BasicAiControllerFactory.create(BasicAiDifficulty.HARD) },
            TournamentAgent("normal") { BasicAiControllerFactory.create(BasicAiDifficulty.NORMAL) },
            TournamentAgent("easy") { BasicAiControllerFactory.create(BasicAiDifficulty.EASY) },
            TournamentAgent("idle") { NoOpAiController },
        )
        val config = TournamentConfig(
            experimentId = "eng-p027-008-round-robin-demo",
            scenarioId = "trackb-symmetric-skirmish",
            seeds = listOf(101, 202),
            maxStepsPerMatch = 360,
            gitSha = "test-sha",
        )

        val run1 = TournamentRunner.runRoundRobin(agents, ::buildSymmetricSkirmishScenario, config)
        val run2 = TournamentRunner.runRoundRobin(agents, ::buildSymmetricSkirmishScenario, config)

        // 4 agents -> C(4,2) = 6 pairs × 2 side-swaps × 2 seeds = 24 games total; 12 games per agent.
        assertEquals(24, run1.matches.size)
        assertEquals(4, run1.standings.size)
        assertEquals(run1.matches, run2.matches, "Repeated round-robin tournament must be 100% deterministic")
        assertEquals(run1.standings, run2.standings, "Repeated standings/Elo/CI95 must be 100% deterministic")

        val meanElo = run1.standings.map { it.elo }.average()
        assertTrue(abs(meanElo - 1200.0) < 1e-6, "Zero-sum Elo mean must stay at 1200.0, got $meanElo")
        for (st in run1.standings) {
            assertEquals(12, st.games)
            assertEquals(st.games, st.wins + st.draws + st.losses)
            assertTrue(st.scoreCi95Low in 0.0..st.scoreRate + 1e-9, "CI95 low invalid for ${st.agentId}")
            assertTrue(st.scoreCi95High in st.scoreRate - 1e-9..1.0, "CI95 high invalid for ${st.agentId}")
        }

        val prevLocale = Locale.getDefault()
        val tmpDir = Files.createTempDirectory("eng-p027-008-tournament")
        try {
            Locale.setDefault(Locale.GERMANY)
            run1.writeAll(tmpDir)
            val standingsCsv = Files.readString(tmpDir.resolve("standings.csv"))
            val summaryJson = Files.readString(tmpDir.resolve("tournament_summary.json"))
            val summaryMd = Files.readString(tmpDir.resolve("tournament_summary.md"))
            val manifestJson = Files.readString(tmpDir.resolve("ExperimentManifest.json"))
            assertEquals(5, standingsCsv.trim().lines().size)
            assertTrue(standingsCsv.lines()[1].split(',').size == 11, "CSV columns broken under Locale.GERMANY")
            assertTrue("\"standings\": [" in summaryJson)
            assertTrue("Wilson 95% CI" in summaryMd)
            assertTrue("\"engineVersion\": \"${ResearchStateHash.RESEARCH_ENGINE_VERSION}\"" in manifestJson)
        } finally {
            Locale.setDefault(prevLocale)
            tmpDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun forwardSearchRolloutEvaluatorUsesFogSafeForkWithoutPollutingParent() {
        val scenario = buildSymmetricSkirmishScenario(seed = 505).copy(
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "t1"),
                Player("p2", PlayerControl.LOCAL, "t2"),
            ),
        )
        val init = SimulationContext.initialize(scenario)
        assertTrue(init is InitResult.Accepted)
        val ctx = init.context
        try {
            for (stepNo in 0L until 5L) {
                ctx.advance(Step(stepNo, 1.0, "sim-tick"))
            }
            val beforeHash = ResearchStateHash.simulationStateSha256(ctx)

            val candidates = listOf(
                ForwardSearchCandidate("hold") { _, _ -> emptyList() },
                ForwardSearchCandidate("advance-center") { cloneWorld, startStep ->
                    listOf(
                        AttackMoveAction(
                            actionId = "fs-amove-1",
                            actorPlayerId = "p1",
                            unitId = "p1-t1",
                            target = Position(480.0, 340.0),
                            world = cloneWorld,
                            atStep = startStep + 1L,
                        ),
                        AttackMoveAction(
                            actionId = "fs-amove-2",
                            actorPlayerId = "p1",
                            unitId = "p1-t2",
                            target = Position(480.0, 380.0),
                            world = cloneWorld,
                            atStep = startStep + 1L,
                        ),
                    )
                },
                ForwardSearchCandidate("flank-north") { cloneWorld, startStep ->
                    listOf(
                        MoveAction(
                            actionId = "fs-move-1",
                            actorPlayerId = "p1",
                            unitId = "p1-t1",
                            target = Position(460.0, 180.0),
                            world = cloneWorld,
                            atStep = startStep + 1L,
                        ),
                    )
                },
            )

            val evaluator = ForwardSearchRolloutEvaluator(horizonSteps = 45)
            val decision1 = evaluator.selectBest(
                context = ctx,
                perspectivePlayerId = "p1",
                candidates = candidates,
                determinizationSeeds = listOf(11, 22),
            ) { det ->
                det.addHypothesizedUnit(
                    SearchForkDeterminizationUnit(
                        unitId = "hyp-scout-${det.searchSeed}",
                        ownerPlayerId = "p2",
                        typeId = "c_tank",
                        position = Position(540.0, 360.0),
                        heading = 180.0,
                    ),
                )
            }
            val decision2 = evaluator.selectBest(
                context = ctx,
                perspectivePlayerId = "p1",
                candidates = candidates,
                determinizationSeeds = listOf(11, 22),
            ) { det ->
                det.addHypothesizedUnit(
                    SearchForkDeterminizationUnit(
                        unitId = "hyp-scout-${det.searchSeed}",
                        ownerPlayerId = "p2",
                        typeId = "c_tank",
                        position = Position(540.0, 360.0),
                        heading = 180.0,
                    ),
                )
            }

            assertEquals(3, decision1.candidates.size)
            assertEquals(decision1, decision2, "Forward-search rollouts must be 100% reproducible")
            assertEquals(
                beforeHash,
                ResearchStateHash.simulationStateSha256(ctx),
                "Parent SimulationContext must remain 100% untouched after forward-search rollouts",
            )
        } finally {
            ctx.close()
        }
    }
}
