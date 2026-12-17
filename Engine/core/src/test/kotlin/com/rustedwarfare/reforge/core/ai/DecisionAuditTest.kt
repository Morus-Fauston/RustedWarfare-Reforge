package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.ai.example.ScoutAndAdvanceController
import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.*

class DecisionAuditTest {
    private fun battle() = TacticalBattle.scenario(
        100, 64, listOf(8 to 30, 85 to 30),
        List(10) { UnitSpawn("unit$it", "p1", "heavyTank", Position(350.0 + it / 5 * 50, 455.0 + it % 5 * 50), 0.0) },
    )

    @Test
    fun onlySeatObservationsAndReceiptsAreStoredAndSnapshotsSurviveWraparound() {
        val ai = BasicSkirmishAiController(BasicAiDifficulty.HARD)
        assertNull(ai.latestDecision)
        val sim = TacticalBattle.open(battle())
        try {
            sim.registerAiController(sim.world, "p1", ai)
            sim.registerAiController(sim.world, "p2", NoOpAiController)
            repeat(60) { sim.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            val first = ai.decisionHistory()
            val rally = first.first { DecisionReason.RALLY in it.reasons }
            assertEquals("p1", rally.playerId)
            assertEquals(BasicAiDifficulty.HARD, rally.difficulty)
            assertEquals(AiPersonality.BALANCED, rally.personality)
            assertEquals(0, rally.visibleEnemies)
            assertTrue(rally.ownUnits >= 10)
            assertTrue(rally.candidates.isNotEmpty())
            assertNotNull(rally.target)
            assertTrue(rally.phases.getValue(SquadPhase.RALLYING) >= 4)
            assertTrue(rally.accepted > 10 && rally.rejected == 0)
            assertEquals(rally.actionIds.size, rally.accepted + rally.rejected)
            assertTrue(rally.actionIds.any { it.startsWith("wait:") })
            assertFailsWith<UnsupportedOperationException> { (rally.actionIds as MutableList).clear() }
            assertFailsWith<UnsupportedOperationException> { (rally.phases as MutableMap).clear() }
            assertFailsWith<UnsupportedOperationException> { (first as MutableList).clear() }
            val ledger = DecisionHistory()
            repeat(DecisionHistory.CAPACITY + 5) { ledger.add(rally.copy(step = it.toLong())) }
            assertEquals(DecisionHistory.CAPACITY, ledger.snapshot().size)
            assertEquals(5L, ledger.snapshot().first().step)
            val frozen = ledger.snapshot()
            ledger.clear()
            assertNull(ledger.latest)
            assertEquals(5L, frozen.first().step)
            sim.registerAiController(sim.world, "p1", ai)
            assertNull(ai.latestDecision)
        } finally { sim.close() }
    }

    @Test
    fun eachDifficultyEnforcesCommandQuotaAtTheHostBoundary() {
        for (difficulty in BasicAiDifficulty.entries) {
            val sim = TacticalBattle.open(battle())
            val base = BasicAiProfile.forDifficulty(difficulty)
            try {
                var attempts = 0
                val tactical = object : AiTacticalModule {
                    override fun onTacticalStep(
                        context: AiMatchContext, roster: AiRosterIndex, profile: BasicAiProfile,
                        observation: PlayerObservation, sink: AiCommandSink,
                    ) {
                        repeat(100) {
                            val receipt = sink.submit(StopAction(sink.nextActionId("test"), "p1", "unit0", sink.world))
                            if (receipt is ActionResult.Accepted) attempts++
                        }
                    }
                }
                val ai = BasicSkirmishAiController(base, tacticalModule = tactical)
                sim.registerAiController(sim.world, "p1", ai)
                sim.registerAiController(sim.world, "p2", NoOpAiController)
                var s = 0L
                while (s < 100 && attempts == 0) sim.advance(Step(s++, 1.0, "sim-tick"))
                val log = assertNotNull(ai.latestDecision)
                assertEquals(s - 1, log.step)
                assertEquals(base.maxCommands, log.commands)
                assertTrue(attempts in 1..base.maxCommands)
                assertEquals(100 - attempts, log.deferred)
                assertEquals(log.actionIds.size, log.accepted + log.rejected)
            } finally { sim.close() }
        }
    }

    @Test
    fun publicExampleScoutsAdvancesAndFinishesARealMatch() {
        val sim = TacticalBattle.open(battle())
        val ai = ScoutAndAdvanceController()
        try {
            sim.registerAiController(sim.world, "p1", ai)
            sim.registerAiController(sim.world, "p2", NoOpAiController)
            var scouting = false
            var advancing = false
            var finished = false
            for (step in 0L..6000L) {
                val frame = sim.advance(Step(step, 1.0, "sim-tick"))
                val log = ai.latestDecision
                if (log != null && log.accepted > 0) {
                    assertEquals(1L, log.step % 60)
                    if (DecisionReason.SCOUT in log.reasons) {
                        assertTrue(log.candidates.isNotEmpty())
                        assertEquals(0L, log.observedStep)
                        scouting = true
                    }
                    if (DecisionReason.ADVANCE in log.reasons) advancing = true
                }
                if (frame.matchOutcome?.isFinished == true) {
                    finished = true
                    break
                }
            }
            assertTrue(scouting && advancing && finished)
        } finally { sim.close() }
    }
}
