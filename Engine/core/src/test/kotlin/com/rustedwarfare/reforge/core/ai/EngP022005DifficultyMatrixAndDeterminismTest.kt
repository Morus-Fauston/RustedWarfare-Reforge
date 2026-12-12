package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Fast mandatory PR contract suite for `ENG-P022-005` counterfactual black-fog isolation,
 * zero credit-cheat invariant, and same-seed replay determinism across `MEMORY` and `HARDCORE_FORGET`.
 * Multi-hour 16-match statistical difficulty gradients and 5-mode 260k-step completion matrices live in
 * [EngP022005DifficultyMatrixHeavyStressTest] (`@Tag("heavy-bench")`).
 */
class EngP022005DifficultyMatrixAndDeterminismTest {

    @Test
    fun `memory and hardcore fog enforce zero black-fog leak, zero credit cheat, and 100 percent replay determinism`() {
        val (landMap, landSpawns) = EngP022005MatchAuditSupport.buildSymmetricLandMap()
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
        )
        val (defs, maint) = EngP022005MatchAuditSupport.corePack
        val baseSpawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(landSpawns[0].first * 20.0 + 10.0, landSpawns[0].second * 20.0 + 10.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(landSpawns[1].first * 20.0 + 10.0, landSpawns[1].second * 20.0 + 10.0), 0.0),
        )
        val trapSpawns = baseSpawns + UnitSpawn("p2-secret-tank", "p2", "c_tank", Position(140.0, 1080.0), 0.0)

        // 1. Counterfactual zero-leak proof under HARDCORE_FORGET:
        // Compare identical matches WITH vs WITHOUT `p2-secret-tank` hidden in black fog.
        // Prior to visual contact, `p1` must NEVER target `p2-secret-tank` AND must emit the exact
        // same action stream (proving the hidden unit in black fog has zero causal influence on AI decisions).
        fun runFogAudit(scenarioId: String, spawns: List<UnitSpawn>): Pair<List<String>, Boolean> {
            val scenario = Scenario(
                scenarioId = scenarioId,
                map = landMap,
                unitDefinitions = defs,
                players = players,
                units = spawns,
                coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
                timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
                movementContract = MovementContract(16.0, 4.0),
                automaticVision = KnowledgeRules(TerrainRetention.HARDCORE_FORGET, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false),
                combatContract = CombatContract(90901, -1, spawns.mapIndexed { i, u -> u.unitId to (i + 1L) }.toMap(), 80L),
                economyContract = EconomyContract(mapOf("p1" to 4_000L, "p2" to 4_000L)),
                maintenanceContract = maint,
                nukesEnabled = true,
                matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
            )
            val ctx = (SimulationContext.initialize(scenario) as InitResult.Accepted).context
            try {
                val p1Delegate = BasicSkirmishAiController(BasicAiProfile.HARD)
                var p1SawSecret = false
                var p1LeakedSecret = false
                val preContactTrace = ArrayList<String>()
                ctx.registerAiController(ctx.world, "p1", object : AiController {
                    override val id: String get() = p1Delegate.id
                    override fun onMatchStart(context: AiMatchContext) = p1Delegate.onMatchStart(context)
                    override fun shouldRun(stepIndex: Long): Boolean = p1Delegate.shouldRun(stepIndex)
                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                        if (observation.units.any { it.unitId == "p2-secret-tank" }) p1SawSecret = true
                        val wrapped = object : AiCommandSink by sink {
                            override fun submit(action: Action): ActionResult {
                                if (!p1SawSecret) {
                                    if (action is AttackAction && action.targetUnitId == "p2-secret-tank") {
                                        p1LeakedSecret = true
                                    }
                                    preContactTrace += "${observation.stepIndex}:${action.javaClass.simpleName}:${action.actionId}"
                                }
                                return sink.submit(action)
                            }

                            override fun submitGroupAttackMove(
                                unitIds: Collection<String>,
                                target: Position,
                                cohortEscort: Boolean,
                                append: Boolean,
                            ): List<ActionResult> {
                                if (!p1SawSecret) {
                                    preContactTrace += "${observation.stepIndex}:GAM:${unitIds.size}@${target.x.toInt()},${target.y.toInt()}"
                                }
                                return sink.submitGroupAttackMove(unitIds, target, cohortEscort, append)
                            }
                        }
                        p1Delegate.onStep(observation, wrapped)
                    }

                    override fun onMatchEnd() = p1Delegate.onMatchEnd()
                })
                ctx.registerAiController(ctx.world, "p2", NoOpAiController)
                var prevCredits = 4_000.0
                for (s in 0L until 2_400L) {
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                    val curCredits = ctx.observePlayer(ctx.world, "p1").credits ?: 0.0
                    val delta = curCredits - prevCredits
                    assertTrue(delta < 500.0, "Unexpected credit jump on step $s: $prevCredits -> $curCredits")
                    prevCredits = curCredits
                    if (p1SawSecret) break
                }
                return preContactTrace to p1LeakedSecret
            } finally {
                ctx.close()
            }
        }

        val (traceWithSecret, leakedSecret) = runFogAudit("eng-p022-005-fog-trap-with", trapSpawns)
        val (traceWithoutSecret, _) = runFogAudit("eng-p022-005-fog-trap-without", baseSpawns)
        assertFalse(leakedSecret, "AI must never target a unit hidden in black fog prior to visual contact")
        assertTrue(traceWithSecret.isNotEmpty(), "AI must submit active commands during fog audit")
        assertEquals(
            traceWithoutSecret.take(traceWithSecret.size),
            traceWithSecret,
            "Prior to visual contact, AI decisions must be 100% invariant to a hidden enemy unit in black fog",
        )

        // 2. 100% same-seed replay determinism across BOTH Memory Fog and Hardcore Fog
        // (3,600 steps covers opening expansion, factory build, scouting reveal/forget, and active squad push)
        for (retention in listOf(TerrainRetention.MEMORY, TerrainRetention.HARDCORE_FORGET)) {
            val runA = EngP022005MatchAuditSupport.runAuditedMatch(
                label = "det-fast-${retention.name.lowercase()}-A",
                mapKind = "land-64x64",
                map = landMap,
                players = players,
                spawns = EngP022005MatchAuditSupport.duelSpawns(landSpawns, listOf("p1", "p2")),
                aiDifficulties = mapOf("p1" to BasicAiDifficulty.HARD, "p2" to BasicAiDifficulty.NORMAL),
                seed = 777101,
                retention = retention,
                maxSteps = 3_600L,
            )
            val runB = EngP022005MatchAuditSupport.runAuditedMatch(
                label = "det-fast-${retention.name.lowercase()}-B",
                mapKind = "land-64x64",
                map = landMap,
                players = players,
                spawns = EngP022005MatchAuditSupport.duelSpawns(landSpawns, listOf("p1", "p2")),
                aiDifficulties = mapOf("p1" to BasicAiDifficulty.HARD, "p2" to BasicAiDifficulty.NORMAL),
                seed = 777101,
                retention = retention,
                maxSteps = 3_600L,
            )
            assertTrue((runA.submittedActionsByPlayer["p1"] ?: 0) > 0, "p1 must actively issue commands under $retention")
            assertTrue((runA.submittedActionsByPlayer["p2"] ?: 0) > 0, "p2 must actively issue commands under $retention")
            assertEquals(runA.finished, runB.finished)
            assertEquals(runA.finishStep, runB.finishStep)
            assertEquals(runA.winnerTeamId, runB.winnerTeamId)
            assertEquals(runA.submittedActionsByPlayer, runB.submittedActionsByPlayer, "Action counts must match under $retention")
            assertEquals(runA.finalCreditsByPlayer, runB.finalCreditsByPlayer, "Final credits must match under $retention")
            assertEquals(runA.unitSignature, runB.unitSignature, "Unit positions & HP must match 100% under $retention")
            assertEquals(0, runA.surrenderCalls)
            assertTrue(runA.fogLeakViolations.isEmpty())
        }
    }
}
