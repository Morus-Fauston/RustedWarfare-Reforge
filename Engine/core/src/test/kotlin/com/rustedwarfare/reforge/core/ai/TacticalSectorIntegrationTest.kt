package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.*

internal object TacticalBattle {
    fun scenario(w: Int, h: Int, seats: List<Pair<Int, Int>>, extra: List<UnitSpawn> = emptyList(),
        water: Set<Pair<Int, Int>> = emptySet(), cliffs: Set<Pair<Int, Int>> = emptySet(),
        pools: Set<Pair<Int, Int>> = seats.map { (x, y) -> x + 5 to y }.toSet(),
    ): Scenario {
        val players = seats.indices.map { Player("p${it + 1}", PlayerControl.AI, "team$it") }
        val (defs, maintenance) = EngP022005MatchAuditSupport.corePack
        val spawns = EngP022005MatchAuditSupport.duelSpawns(seats, players.map { it.playerId }) + extra
        return Scenario(
            scenarioId = "sector-battle",
            map = EngP022005MatchAuditSupport.buildMap(w, h, pools, water, cliffs),
            unitDefinitions = defs, players = players, units = spawns,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = KnowledgeRules(TerrainRetention.HARDCORE_FORGET, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false),
            combatContract = CombatContract(90901, -1, spawns.mapIndexed { i, u -> u.unitId to i + 1L }.toMap(), 10000L),
            economyContract = EconomyContract(players.associate { it.playerId to 4000L }),
            maintenanceContract = maintenance, nukesEnabled = true,
            matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        )
    }

    fun open(scenario: Scenario, threads: Int = 1): SimulationContext {
        val init = SimulationContext.initialize(scenario, KinematicsExperimentConfig(avoidanceThreads = threads))
        return assertIs<InitResult.Accepted>(init, init.toString()).context
    }
}

class TacticalSectorIntegrationTest {
    @Test
    fun isolatedFirstSectorDoesNotStarveReachablePatrol() {
        val sea = (15..43).flatMap { x -> (0..63).map { y -> x to y } }.toSet()
        val scout = UnitSpawn("scout", "p1", "c_tank", Position(110.0, 110.0), 0.0)
        val input = TacticalBattle.scenario(64, 64, listOf(8 to 12, 54 to 54), listOf(scout), sea)
        val sim = TacticalBattle.open(input.copy(automaticVision = null))
        try {
            lateinit var seat: AiMatchContext
            sim.registerAiController(sim.world, "p1", object : AiController {
                override val id = "patrol"
                override fun onMatchStart(context: AiMatchContext) { seat = context }
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
            })
            sim.advance(Step(0, 1.0, "sim-tick"))
            val obs = sim.observePlayer(sim.world, "p1")
            val unit = obs.units.first { it.unitId == scout.unitId }
            val tracker = AiIntelAndThreatTracker(AiReachabilityAndGeometry())
            tracker.onMatchStart(seat)
            tracker.sectors.update(obs, listOf(unit), emptyList())
            val target = assertNotNull(tracker.selectNextSweepSectorPosition(seat, obs, unit, obs.stepIndex))
            assertTrue(target.x < 360)
        } finally {
            sim.close()
        }
    }

    @Test
    fun noStartingBaseDoesNotPublishAmbushesAsSpawnPoints() {
        val input = TacticalBattle.scenario(96, 96, listOf(10 to 10, 84 to 84),
            listOf(UnitSpawn("ambush", "p2", "c_turret_t1", Position(850.0, 1690.0), 0.0)))
        val sim = TacticalBattle.open(input.copy(units = input.units.map {
            if (it.unitId == "p2-cc") it.copy(typeId = "c_tank") else it
        }))
        try {
            lateinit var seat: AiMatchContext
            sim.registerAiController(sim.world, "p1", object : AiController {
                override val id = "observer"
                override fun onMatchStart(context: AiMatchContext) { seat = context }
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
            })
            assertTrue(seat.initialSpawnPointsByPlayer.getValue("p2").isEmpty())
        } finally {
            sim.close()
        }
    }

    @Test
    fun hiddenFortificationsDoNotChangeAnySectorOrOrder() {
        val coast = (0..14).flatMap { x -> (80..95).map { y -> x to y } }.toSet()
        val secret = listOf("c_turret_t1", "c_antiAirTurret", "c_experimentalTank", "c_turret_t1").mapIndexed { i, type ->
            UnitSpawn("hidden$i", "p2", type, Position(410.0 + i * 100, 1690.0), 0.0)
        } + UnitSpawn("hiddenSub", "p2", "heavySub", Position(150.0, 1750.0), 0.0, initialSubmarineSurfaced = false)
        fun run(extra: List<UnitSpawn>): List<Any> {
            val forces = List(9) { UnitSpawn("guard$it", "p1", "c_tank", Position(110.0 + it * 40, 330.0), 0.0) }
            val scenario = TacticalBattle.scenario(96, 96, listOf(10 to 10, 84 to 84), forces + extra, coast)
            val sim = TacticalBattle.open(scenario)
            val trace = mutableListOf<Any>()
            val ai = BasicSkirmishAiController(BasicAiProfile.HARD)
            var orders = 0
            var ticks = 0
            try {
                sim.registerAiController(sim.world, "p2", NoOpAiController)
                sim.registerAiController(sim.world, "p1", object : AiController by ai {
                    override fun onMatchStart(context: AiMatchContext) {
                        assertEquals(listOf(Position(1690.0, 1690.0)), context.initialSpawnPointsByPlayer["p2"])
                        ai.onMatchStart(context)
                    }

                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                        assertFalse(observation.units.any { it.unitId.startsWith("hidden") })
                        trace.add(observation.stepIndex)
                        ai.onStep(observation, object : AiCommandSink by sink {
                            override fun submitFormationDeploy(
                                unitIds: Collection<String>, spec: FormationSpec, orderKind: UnitTaskKind, cohortEscort: Boolean,
                                append: Boolean, rallyApproachLinkId: String?, atStep: Long?,
                            ): List<ActionResult> {
                                orders++
                                trace.add(listOf("form", unitIds.toList(), spec, orderKind, cohortEscort, append, rallyApproachLinkId, atStep))
                                return sink.submitFormationDeploy(unitIds, spec, orderKind, cohortEscort, append, rallyApproachLinkId, atStep)
                            }

                            override fun submitGroupRallyWait(
                                unitIds: Collection<String>, target: Position, tier: RallyThresholdTier, cohortEscort: Boolean,
                                append: Boolean, rallyApproachLinkId: String?, atStep: Long?, timeoutSteps: Long?,
                            ): List<ActionResult> {
                                orders++
                                trace.add(listOf("rally", unitIds.toList(), target, tier, cohortEscort, append, rallyApproachLinkId, atStep, timeoutSteps))
                                return sink.submitGroupRallyWait(unitIds, target, tier, cohortEscort, append, rallyApproachLinkId, atStep, timeoutSteps)
                            }

                            override fun submitGroupPatrol(
                                unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean, atStep: Long?,
                            ): List<ActionResult> {
                                orders++
                                trace.add(listOf("patrol", unitIds.toList(), target, cohortEscort, append, atStep))
                                return sink.submitGroupPatrol(unitIds, target, cohortEscort, append, atStep)
                            }

                            override fun submitReleaseRally(missionId: Long): ActionResult {
                                orders++
                                trace.add(listOf("release", missionId))
                                return sink.submitReleaseRally(missionId)
                            }

                            override fun submit(action: Action): ActionResult {
                                orders++
                                trace.add(action.toString().replace(action.world.toString(), "world"))
                                return sink.submit(action)
                            }

                            override fun submitGroupMove(unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean): List<ActionResult> {
                                orders++
                                trace.add(listOf("move", unitIds.toList(), target, cohortEscort, append))
                                return sink.submitGroupMove(unitIds, target, cohortEscort, append)
                            }

                            override fun submitGroupAttackMove(unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean): List<ActionResult> {
                                orders++
                                trace.add(listOf("advance", unitIds.toList(), target, cohortEscort, append))
                                return sink.submitGroupAttackMove(unitIds, target, cohortEscort, append)
                            }
                        })
                        val map = (ai.tacticalModule as AiTacticalSquadCoordinator).sectors
                        if (map.step == observation.stepIndex) ticks++
                        trace.add(List(map.size) { map.at(it) })
                        trace.add(assertNotNull(ai.latestDecision))
                        trace.add(ai.tacticalModule.routeEvents.toList())
                        trace.add(ai.tacticalModule.squadStatus.toList())
                    }
                })
                repeat(600) { sim.advance(Step(it.toLong(), 1.0, "sim-tick")) }
                assertTrue(ticks >= 8 && orders > 0, "ticks=$ticks orders=$orders")
                return trace
            } finally {
                sim.close()
            }
        }
        val plain = run(emptyList())
        val hidden = run(secret + UnitSpawn("a-factory", "p2", "landFactory", Position(850.0, 1690.0), 0.0))
        assertEquals(plain.size, hidden.size)
        plain.indices.forEach { assertEquals(plain[it], hidden[it], "trace[$it]") }
    }
}
