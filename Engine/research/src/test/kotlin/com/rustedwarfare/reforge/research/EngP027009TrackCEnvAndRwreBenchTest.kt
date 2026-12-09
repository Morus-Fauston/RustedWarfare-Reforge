package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.sim.PlayerControl
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Contract tests for Track C [ResearchEnvironment], [FlatObservationBuffer], [ResearchWorkerDaemon],
 * and the 100% pure self-owned `RWRE-Bench v1` benchmark suite (`ADR-024 §2.4` / `ENG-P027-009`).
 */
class EngP027009TrackCEnvAndRwreBenchTest {

    @Test
    fun threeTierActionsFogRestrictionAndIllegalCommandAccountingWorkEndToEnd() {
        ResearchEnvironment().use { env ->
            val r0 = env.reset(
                seed = 303,
                scenarioId = RwreBenchV1.MACRO_LAND_DUEL,
                opponentBot = RwreBaselineBot.IDLE,
            )
            // Fog-of-war authorization check: p2-cc is hidden in eastern fog and must not appear in p1 obs.
            val visibleIds0 = r0.authorizedObservation.playerObservation.units.map { it.unitId }.toSet()
            assertTrue("p1-cc" in visibleIds0)
            assertFalse("p2-cc" in visibleIds0, "Hidden enemy base must not leak into PlayerAuthorizedObservation")
            assertEquals(5, r0.omniscientMetrics.enemyAliveUnits, "Omniscient eval metrics see full ground truth")

            val flat0 = env.currentFlatObservation()
            assertEquals(r0.authorizedObservation.flatBuffer, flat0)
            assertEquals(visibleIds0.size, flat0.unitCount)
            assertEquals(visibleIds0.size * FlatObservationBuffer.UNIT_STRIDE, flat0.unitFeatures.size)
            assertEquals(48 * 36, flat0.terrainKnowledge.size)
            assertEquals(FlatObservationBuffer.SCALAR_COUNT, flat0.scalarMetrics.size)

            // Execute all 3 action levels + 4 distinct illegal action classes:
            // (a) fog-hidden target attack, (b) out-of-bounds coordinate, (c) unknown unit, (d) insufficient funds via repeated produce.
            val expensiveSpam = List(8) { ResearchAction.Produce("p1-lf", "c_tank") }
            val r1 = env.step(
                frameSkip = 20,
                actions = listOf(
                    // Level 1: Atomic move + build
                    ResearchAction.Move("p1-tank-1", 340.0, 340.0),
                    // Level 2: Shared flow-field group move
                    ResearchAction.GroupMove(listOf("p1-tank-1", "p1-tank-2"), 420.0, 360.0),
                    // Level 3: Global construction blueprint
                    ResearchAction.PlaceBlueprint("c_turret_t1", 220.0, 440.0),
                    // Illegal: attack fog-hidden enemy
                    ResearchAction.Attack("p1-tank-1", "p2-cc"),
                    // Illegal: out-of-bounds move
                    ResearchAction.Move("p1-tank-2", -500.0, 99999.0),
                    // Illegal: nonexistent unit
                    ResearchAction.Stop("does-not-exist"),
                ) + expensiveSpam,
            )

            assertTrue(r1.illegalActions.stepAcceptedCount >= 4, "Valid 3-tier actions must be accepted")
            assertTrue(r1.illegalActions.stepRejectedCount >= 4, "Illegal commands must be rejected & counted")
            assertEquals(1, r1.illegalActions.stepRejectionReasons["fog-hidden-target"])
            assertTrue(
                (r1.illegalActions.totalRejectionReasons["insufficient-funds"] ?: 0) >= 1,
                "Overflowing credit queue must record insufficient-funds rejections: ${r1.illegalActions.totalRejectionReasons}",
            )
            assertEquals(
                1,
                r1.authorizedObservation.playerObservation.constructionBlueprints.size,
                "Level-3 PlaceBlueprint must register on authorized observation",
            )
            val bpId = r1.authorizedObservation.playerObservation.constructionBlueprints.single().blueprintId

            // Level 3 cancel blueprint works cleanly.
            val r2 = env.step(frameSkip = 5, actions = listOf(ResearchAction.CancelBlueprint(listOf(bpId))))
            assertTrue(r2.authorizedObservation.playerObservation.constructionBlueprints.isEmpty())
            assertEquals(r2.illegalActions.totalRejectedCount.toDouble(), r2.authorizedObservation.flatBuffer.scalarMetrics[7])
        }
    }

    @Test
    fun allSixRwreBenchV1ScenariosAndAllBaselineBotsRunDeterministicallyWithZeroExternalAssets() {
        assertEquals(6, RwreBenchV1.scenarios.size)
        for (spec in RwreBenchV1.scenarios) {
            val sha1 = runDeterministicEpisode(spec.scenarioId, seed = 404, bot = spec.defaultOpponent, steps = 40)
            val sha2 = runDeterministicEpisode(spec.scenarioId, seed = 404, bot = spec.defaultOpponent, steps = 40)
            assertEquals(sha1, sha2, "RWRE-Bench v1 scenario '${spec.scenarioId}' must be 100% deterministic")
        }

        // Verify all 6 frozen baseline bots execute cleanly on Macro-Bench.
        for (bot in RwreBaselineBot.entries) {
            val sha = runDeterministicEpisode(RwreBenchV1.MACRO_LAND_DUEL, seed = 505, bot = bot, steps = 60)
            assertEquals(64, sha.length, "Baseline bot '$bot' must produce a valid 64-hex SHA-256")
        }
    }

    @Test
    fun workerDaemonJsonlProtocolHandlesResetStepBatchEvalAndShutdownCleanly() {
        val script = listOf(
            """{"op":"ping"}""",
            """{"op":"list_scenarios"}""",
            """{"op":"reset","scenarioId":"rwre-nav-dual-gate-v1","seed":101,"opponent":"IDLE","includeFlat":true}""",
            """{"op":"step","frameSkip":10,"actions":[{"type":"group_move","unitIds":["p1-tank-00","p1-tank-01"],"targetX":700.0,"targetY":320.0}]}""",
            """{"op":"batch_eval","scenarioId":"rwre-nav-island-channel-v1","seeds":[101],"steps":30,"frameSkip":15}""",
            """{"op":"shutdown"}""",
        ).joinToString("\n") + "\n"

        val input = ByteArrayInputStream(script.toByteArray(StandardCharsets.UTF_8))
        val output = ByteArrayOutputStream()
        ResearchWorkerDaemon().use { daemon ->
            daemon.serve(input, output)
        }

        val lines = output.toString(StandardCharsets.UTF_8).trim().lines()
        assertEquals(6, lines.size, "Expected exactly 6 JSONL responses")
        assertTrue("\"protocolVersion\":1" in lines[0])
        assertTrue("\"suite\":\"RWRE-Bench v1\"" in lines[1])
        assertTrue("\"flat\":{" in lines[2])
        assertTrue("\"stepAcceptedCount\":2" in lines[3])
        assertTrue("\"finalStateSha256\":" in lines[4])
        assertTrue("\"closed\":true" in lines[5])
    }

    @Test
    fun fogSideChannelOracleBlockedAcrossNonAttackCommandsAndAttackOrderVerified() {
        // B-3 proof: submitting Stop/Move/GroupMove targeting a fog-hidden enemy unit ID ("p2-cc") MUST
        // produce the exact same rejection code ("unknown-unit") as a completely nonexistent ID, never
        // leaking "not-owner". And Attack with an unauthorized actor fails on actor before target check.
        ResearchEnvironment().use { env ->
            val r0 = env.reset(seed = 808, scenarioId = RwreBenchV1.MACRO_LAND_DUEL, opponentBot = RwreBaselineBot.IDLE)
            val visibleIds = r0.authorizedObservation.playerObservation.units.map { it.unitId }.toSet()
            assertFalse("p2-cc" in visibleIds, "p2-cc must be hidden in fog")

            val rFog = env.step(
                frameSkip = 1,
                actions = listOf(
                    ResearchAction.Stop("p2-cc"),
                    ResearchAction.Move("p2-lf", 300.0, 300.0),
                    ResearchAction.GroupMove(listOf("p2-tank-1", "p2-tank-2"), 300.0, 300.0),
                    ResearchAction.Attack("p2-cc", "p2-lf"),
                ),
            )
            assertEquals(0, rFog.illegalActions.stepAcceptedCount)
            assertEquals(5, rFog.illegalActions.stepRejectedCount)
            assertEquals(mapOf("unknown-unit" to 5), rFog.illegalActions.stepRejectionReasons)
            assertFalse("not-owner" in rFog.illegalActions.stepRejectionReasons)
            assertFalse("fog-hidden-target" in rFog.illegalActions.stepRejectionReasons)

            val rFake = env.step(
                frameSkip = 1,
                actions = listOf(
                    ResearchAction.Stop("fake-nonexistent-1"),
                    ResearchAction.Move("fake-nonexistent-2", 300.0, 300.0),
                    ResearchAction.GroupMove(listOf("fake-nonexistent-3", "fake-nonexistent-4"), 300.0, 300.0),
                    ResearchAction.Attack("fake-nonexistent-5", "fake-nonexistent-6"),
                ),
            )
            assertEquals(rFog.illegalActions.stepRejectionReasons, rFake.illegalActions.stepRejectionReasons)
        }
    }

    @Test
    fun maxStepsOneAndBatchEvalOneStepAndUnfoggedTerrainBlockingEncodeAccurately() {
        // B-4 & NB-1 proof:
        // 1) reset(maxStepsOverride = 1) starts with done == false, advances 1 real tick, then finishes with done == true.
        // 2) batch_eval(steps = 1) genuinely advances 1 step and reports stepsPlayed == 1 (hash != unstepped initial).
        // 3) Nav-Bench (no fog) encodes blocked cliff cells as 4 and passable cells as 3.
        ResearchEnvironment().use { env ->
            val r0 = env.reset(
                seed = 909,
                scenarioId = RwreBenchV1.NAV_DUAL_GATE,
                opponentBot = RwreBaselineBot.IDLE,
                maxStepsOverride = 1,
            )
            assertFalse(r0.done, "reset(maxSteps=1) must NOT be done before advancing any step")
            assertFalse(env.hasAdvancedSteps)
            val grid = r0.authorizedObservation.flatBuffer.terrainKnowledge
            assertTrue(grid.any { it == 4 }, "Unfogged Nav-Bench must encode blocked cliff cells as 4")
            assertTrue(grid.any { it == 3 }, "Unfogged Nav-Bench must encode passable cells as 3")

            val r1 = env.step(frameSkip = 1)
            assertTrue(r1.done, "After advancing 1 step under maxSteps=1, done must be true")
            assertTrue(env.hasAdvancedSteps)
            assertEquals(0L, r1.omniscientMetrics.stepIndex)
        }

        val script = listOf(
            """{"op":"batch_eval","scenarioId":"rwre-nav-dual-gate-v1","seeds":[909],"steps":1,"frameSkip":1}""",
            """not valid json""",
            """{"op":"unknown_op"}""",
            """{"op":"step","frameSkip":0}""",
            """{"op":"ping"}""",
            """{"op":"shutdown"}""",
        ).joinToString("\n") + "\n"
        val out = ByteArrayOutputStream()
        ResearchWorkerDaemon().use { it.serve(ByteArrayInputStream(script.toByteArray(StandardCharsets.UTF_8)), out) }
        val lines = out.toString(StandardCharsets.UTF_8).trim().lines()
        assertEquals(6, lines.size)
        assertTrue("\"stepsPlayed\":1" in lines[0] && "\"done\":true" in lines[0], "batch_eval(steps=1) failed: ${lines[0]}")
        assertTrue("\"ok\":false" in lines[1] && "\"invalid-json\"" in lines[1])
        assertTrue("\"ok\":false" in lines[2] && "\"unknown-op\"" in lines[2])
        assertTrue("\"ok\":false" in lines[3])
        assertTrue("\"ok\":true" in lines[4] && "\"protocolVersion\":1" in lines[4], "Daemon must recover cleanly after errors")
        assertTrue("\"closed\":true" in lines[5])
    }

    private fun runDeterministicEpisode(
        scenarioId: String,
        seed: Int,
        bot: RwreBaselineBot,
        steps: Int,
    ): String {
        ResearchEnvironment().use { env ->
            var res = env.reset(seed = seed, scenarioId = scenarioId, opponentBot = bot, maxStepsOverride = steps)
            var remaining = steps
            while (!res.done && remaining > 0) {
                val skip = minOf(10, remaining)
                res = env.step(frameSkip = skip)
                remaining -= skip
            }
            return res.omniscientMetrics.stateSha256
        }
    }
}
