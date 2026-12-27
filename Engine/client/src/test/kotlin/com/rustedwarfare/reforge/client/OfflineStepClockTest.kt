package com.rustedwarfare.reforge.client

import kotlin.test.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.session.*

class OfflineStepClockTest {
    @Test fun shortSpikesDiscardOverdueOfflineDebtAndCapSubstepsAtNominalPlusOne() {
        for (rate in OfflineRate.entries) {
            val clock = OfflineStepClock().apply { setRate(rate) }
            val limit = rate.multiplier + 1
            val spikeDt = (limit + 6.25) / (60.0 * rate.multiplier)
            val frame = clock.advance(spikeDt) {}
            assertEquals(limit, frame.executedSteps)
            assertEquals(0.5, frame.pendingSteps, 1e-9)
            assertEquals(6.25 - 0.5, clock.discardedSteps, 1e-9)
            // Follow-up nominal 60Hz frames stay strictly within <= 1.05 * rate.multiplier
            var totalSteps = frame.executedSteps
            repeat(30) {
                totalSteps += clock.advance(1.0 / 60.0) {}.executedSteps
            }
            val measured = clock.actualMultiplier
            assertNotNull(measured)
            assertTrue(
                measured <= rate.multiplier * OfflineStepClock.MAX_RECOVERY_MULTIPLIER + 1e-6,
                "Expected measured <= ${rate.multiplier * OfflineStepClock.MAX_RECOVERY_MULTIPLIER}, got $measured",
            )
            assertEquals(OfflinePacingFrame(0, 0.5), clock.advance(0.0) {})
        }
    }

    @Test fun upshift_preserves_fraction_and_rejected_frame_time_never_changes_the_existing_budget() {
        val clock = OfflineStepClock()
        assertEquals(OfflinePacingFrame(0, .5), clock.advance(1.0 / 120) {})
        clock.setRate(OfflineRate.QUADRUPLE)
        assertEquals(OfflinePacingFrame(2, .5), clock.advance(1.0 / 120) {})
        for (invalid in listOf(-1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { clock.advance(invalid) { fail("Invalid time reached a simulation tick") } }
        }
        assertEquals(OfflinePacingFrame(1, 0.0), clock.advance(1.0 / 480) {})
    }

    @Test fun platform_catchup_discard_preserves_the_players_pause_and_rate() {
        val clock = OfflineStepClock()
        clock.setRate(OfflineRate.QUADRUPLE)
        clock.setPaused(true)
        clock.discardCatchup()
        assertEquals(OfflineRate.QUADRUPLE, clock.rate)
        assertTrue(clock.isPaused)
        assertEquals(OfflinePacingFrame(0, 0.0), clock.advance(120.0) { fail("Suspended world advanced") })
        clock.discardCatchup()
        assertTrue(clock.isPaused)
        clock.setPaused(false)
        assertEquals(OfflinePacingFrame(4, 0.0), clock.advance(1.0 / 60) {})
    }

    @Test fun a_failed_callback_is_never_counted_as_a_completed_step() {
        val clock = OfflineStepClock()
        val original = IllegalStateException("failed complete step")
        assertSame(original, assertFailsWith<IllegalStateException> { clock.advance(1.0 / 60) { throw original } })
        assertEquals(OfflinePacingFrame(1, 0.0), clock.advance(0.0) {})
    }

    @Test fun measured_rate_reports_completed_steps_and_exposes_slow_frames_instead_of_claiming_requested_speed() {
        val clock = OfflineStepClock()
        clock.setRate(OfflineRate.QUADRUPLE)
        assertNull(clock.actualMultiplier)
        repeat(64) { clock.advance(1.0 / 128) {} }
        assertEquals(4.0, clock.actualMultiplier)
        clock.setPaused(true)
        assertEquals(0.0, clock.actualMultiplier)
        clock.reset()
        assertNull(clock.actualMultiplier)
        clock.setRate(OfflineRate.QUADRUPLE)
        clock.advance(.5) {}
        assertEquals(5.0 / 30.0, checkNotNull(clock.actualMultiplier), 1e-9)
        assertTrue(checkNotNull(clock.actualMultiplier) < clock.rate.multiplier)
    }

    @Test fun pausing_keeps_the_rate_without_scheduling_paused_wall_time_or_a_resume_catchup() {
        val clock = OfflineStepClock()
        clock.setRate(OfflineRate.QUADRUPLE)
        var completed = 0
        assertEquals(OfflinePacingFrame(5, 0.5), clock.advance(.5) { completed++ })
        clock.setPaused(true)
        assertEquals(OfflinePacingFrame(0, 0.5), clock.advance(60.0) { completed++ })
        assertEquals(5, completed)
        assertEquals(OfflineRate.QUADRUPLE, clock.rate)
        clock.setPaused(false)
        assertEquals(OfflinePacingFrame(0, 0.0), clock.advance(0.0) { completed++ })
        clock.reset()
        assertEquals(OfflineRate.NORMAL, clock.rate)
        assertFalse(clock.isPaused)
        assertEquals(OfflinePacingFrame(1, 0.0), clock.advance(1.0 / 60) { completed++ })
    }

    @Test fun ordinary_frames_keep_bounded_backlog_but_slowing_discards_old_wall_catchup() {
        val clock = OfflineStepClock()
        clock.setRate(OfflineRate.QUADRUPLE)
        assertEquals(OfflinePacingFrame(5, 0.5), clock.advance(.5) {})
        assertEquals(114.5, clock.discardedSteps, 1e-9)
        assertEquals(OfflinePacingFrame(0, 0.5), clock.advance(0.0) {})
        clock.setRate(OfflineRate.NORMAL)
        assertEquals(OfflinePacingFrame(0, 0.0), clock.advance(0.0) {})
        assertEquals(OfflinePacingFrame(1, 0.0), clock.advance(1.0 / 60) {})
    }

    @Test fun rates_schedule_more_complete_steps_without_changing_the_step_callback() {
        for ((rate, expected) in listOf(OfflineRate.NORMAL to 10, OfflineRate.DOUBLE to 20, OfflineRate.QUADRUPLE to 40)) {
            val clock = OfflineStepClock()
            clock.setRate(rate)
            var completed = 0
            repeat(10) {
                val frame = clock.advance(1.0 / 60) { completed++ }
                assertEquals(rate.multiplier, frame.executedSteps)
                assertEquals(0.0, frame.pendingSteps)
            }
            assertEquals(expected, completed)
        }
    }

    @Test fun multi_substep_4x_frame_projects_observation_only_on_last_substep_while_preserving_events() {
        val clock = OfflineStepClock()
        clock.setRate(OfflineRate.QUADRUPLE)
        val flags4 = mutableListOf<Boolean>()
        val frame4 = clock.advanceWithLastFlag(1.0 / 60.0) { isLast -> flags4 += isLast }
        assertEquals(4, frame4.executedSteps)
        assertEquals(listOf(false, false, false, true), flags4)

        val flagsSpike = mutableListOf<Boolean>()
        val frameSpike = clock.advanceWithLastFlag(0.5) { isLast -> flagsSpike += isLast }
        assertEquals(5, frameSpike.executedSteps)
        assertEquals(listOf(false, false, false, false, true), flagsSpike)

        val fixtures = java.nio.file.Path.of(
            System.getProperty("p001.inputs.dir")
                ?: java.nio.file.Path.of(checkNotNull(System.getProperty("public.fixtures.dir")))
                    .resolve("content-movement-knowledge/P001-移动沙盒输入").toString()
        )
        val loaded = ControlledScenario.load(fixtures)
        val lightweightEvents = mutableListOf<String>()
        val lightweightSink = object : ClientEvidence {
            override val capturesObservations: Boolean get() = false
            override fun acceptRecord(kind: String, values: Map<String, Any?>) {
                lightweightEvents += kind
            }
        }
        SandboxSession(loaded, lightweightSink, SandboxOptions(deploymentEnabled = true)).use { session ->
            val tankType = loaded.unitDefinitions.keys.first { loaded.unitDefinitions.getValue(it).movement.type != com.rustedwarfare.reforge.core.content.MovementType.NONE }
            val spawnEntries = (0 until 4).map { i ->
                com.rustedwarfare.reforge.core.sim.SandboxCommand.Deployment(
                    "t$i",
                    com.rustedwarfare.reforge.core.sim.SandboxCommand.Spawn(
                        tankType,
                        com.rustedwarfare.reforge.core.sim.Position(60.0 + i * 24.0, 60.0),
                        "p1",
                    ),
                )
            }
            session.submitSandboxBatch(com.rustedwarfare.reforge.core.sim.SandboxCommand.SpawnBatch(spawnEntries))
            session.tick()

            val framesBefore = session.publishedFrameCount
            // Select all friendly units in box -> lightweight sink must batch into 1 publishFrame!
            session.selectBox(
                com.rustedwarfare.reforge.core.sim.Position(0.0, 0.0),
                com.rustedwarfare.reforge.core.sim.Position(2000.0, 2000.0),
            )
            assertTrue(session.selectedIds.size >= 4, "Expected >= 4 selected units, got ${session.selectedIds.size}")
            assertEquals(framesBefore + 1L, session.publishedFrameCount,
                "Multi-unit selectBox with non-observation lightweight sink must publish only once")

            val beforeMoveFrames = session.publishedFrameCount
            session.move(com.rustedwarfare.reforge.core.sim.Position(180.0, 120.0))
            assertEquals(beforeMoveFrames + 1L, session.publishedFrameCount,
                "Multi-unit move dispatch with non-observation lightweight sink must publish only once")

            session.saveGroup(1)
            val beforeRecallFrames = session.publishedFrameCount
            session.recallGroup(1)
            assertEquals(beforeRecallFrames + 1L, session.publishedFrameCount,
                "Multi-unit recallGroup with non-observation lightweight sink must publish only once")

            // Simulate a 4x render frame (4 substeps): only the last substep should materialize & publish,
            // while events emitted on substep 0 (e.g. movement-started) remain visible in the end-of-frame observation!
            val pubBefore4x = session.publishedFrameCount
            val matBefore4x = session.materializedObservationCountForTest
            val stepBefore = session.nextStep
            val stepClock = OfflineStepClock().apply { setRate(OfflineRate.QUADRUPLE) }
            stepClock.advanceWithLastFlag(1.0 / 60.0) { isLast ->
                session.tick(publishRenderFrame = isLast || session.requiresPerStepObservation(false))
            }
            assertEquals(stepBefore + 4L, session.nextStep, "All 4 simulation substeps must advance")
            assertEquals(stepBefore + 3L, session.observation.stepIndex, "Final published frame must reflect end-of-frame step")
            assertEquals(1L, session.publishedFrameCount - pubBefore4x,
                "4x render frame must execute publishFrame() only ONCE on the final substep")
            assertEquals(1L, session.materializedObservationCountForTest - matBefore4x,
                "4x render frame must materialize full sorted Observation only ONCE on the final substep")
            assertTrue(session.observation.events.any { it.kind == "movement-started" },
                "Events emitted on intermediate substeps must be preserved in end-of-frame PlayerObservation, got=${session.observation.events}")
            // A per-step observer can disappear after an intermediate publish
            // (for example, when the last pending unload has been serviced).
            val beforeCut = session.publishedFrameCount
            val firstStep = session.nextStep
            val elapsedNs = longArrayOf(5_000_000L, 9_500_000L, 11_500_000L)
            val listener = com.rustedwarfare.reforge.core.sim.SoundListener(
                com.rustedwarfare.reforge.core.sim.Position(180.0, 120.0), 300f,
            )
            val drained = mutableListOf<Long>()
            val cut = InGameSimulationDriver.advanceFrame(stepClock, session, 1.0 / 60, { done ->
                InGameSimulationDriver.canFitStep(done, elapsedNs[done - 1], 16_000_000L)
            }, drainPublishedSounds = {
                drained += session.consumeSounds(listener).stepIndex
            }) { last ->
                session.tick(publishRenderFrame = last || session.nextStep == firstStep)
            }
            assertEquals(listOf(firstStep, firstStep + 2), drained)
            assertTrue(session.consumeSounds(listener).sounds.isEmpty())
            assertEquals(OfflinePacingFrame(3, 1.0), cut)
            assertEquals(firstStep + 2, session.observation.stepIndex)
            assertEquals(beforeCut + 2, session.publishedFrameCount)
            InGameSimulationDriver.advanceFrame(stepClock, session, 0.0, { true }) { last ->
                session.tick(publishRenderFrame = last)
            }
            assertEquals(firstStep + 3, session.observation.stepIndex)
            assertEquals(beforeCut + 3, session.publishedFrameCount)
            assertFalse("observation" in lightweightEvents,
                "Lightweight non-observation sink must never serialize per-step observations")
        }
    }

    @Test fun floatFrameDeltasNeverOvershootAtFiftyHzAfterSlowFrame() {
        val clock = OfflineStepClock().apply { setRate(OfflineRate.OCTUPLE) }
        val slow = clock.advanceWithLastFlag(0.5, canContinueFrame = { false }) {}
        assertEquals(1, slow.executedSteps)
        assertEquals(8.5, slow.pendingSteps, 1e-9)
        assertEquals(230.5, clock.discardedSteps, 1e-9)
        val dt = (1f / 50f).toDouble()
        var accounted = 0.0
        repeat(30) { idx ->
            val n = idx + 1
            val frame = clock.advance(dt) {}
            assertTrue(frame.executedSteps <= 9, "Offline anti-overshoot caps 8x frame at <= 9 substeps, got ${frame.executedSteps}")
            accounted += frame.executedSteps + clock.discardedSteps
            assertEquals(
                8.5 + n * dt * 480.0,
                accounted + frame.pendingSteps,
                1e-9,
                "Exact step-budget conservation violated at frame $n",
            )
        }
        val measured = checkNotNull(clock.actualMultiplier)
        assertTrue(measured <= 8.0 * OfflineStepClock.MAX_RECOVERY_MULTIPLIER + 1e-6, "Measured rate $measured exceeded 1.05x cap")
    }

    @Test fun predictionReservesPublicationTimeAndHonoursTheSimulationFloor() {
        val minimum = InGameSimulationDriver.simulationBudget(16_500_000L)
        assertEquals(1_000_000L, minimum)
        assertTrue(InGameSimulationDriver.canFitStep(1, 300_000L, minimum))
        val budget = InGameSimulationDriver.simulationBudget(1_000_000L)
        assertTrue(InGameSimulationDriver.canFitStep(3, 11_500_000L, budget, target = 8))
        assertFalse(InGameSimulationDriver.canFitStep(3, 11_500_000L, budget, target = 4))
        assertTrue(InGameSimulationDriver.canFitStep(7, 13_000_000L, budget))
        assertFalse(InGameSimulationDriver.canFitStep(7, 13_900_000L, budget))
    }

    @Test fun replay_tail_does_not_count_empty_callbacks_as_completed_ticks() {
        val clock = OfflineStepClock()
        clock.setRate(OfflineRate.OCTUPLE)
        var remaining = 1
        val frame = clock.advanceWithLastFlag(1.0 / 60.0, canContinueFrame = { completed ->
            InGameSimulationDriver.canFitStep(completed, 100L, 10_000_000L, remaining == 0)
        }) { remaining-- }
        assertEquals(0, remaining)
        assertEquals(OfflinePacingFrame(1, 7.0), frame)
    }

    @Test fun overloaded_frames_keep_progress_and_bound_the_debt_while_reserving_render_time() {
        val profiler = LiveHotspotProfiler()
        val clock = OfflineStepClock()
        clock.setRate(OfflineRate.OCTUPLE)
        val cold = InGameSimulationDriver.simulationBudget(profiler.recentRenderNanos)
        assertEquals(17_000_000L - profiler.recentRenderNanos, cold)
        repeat(120) { i ->
            profiler.beginMatchFrame()
            val budget = InGameSimulationDriver.simulationBudget(profiler.recentRenderNanos)
            if (i > 40) assertTrue(budget in 9_000_000L..9_100_000L)
            var elapsed = 0L
            val frame = clock.advanceWithLastFlag(.5, canContinueFrame = { completed ->
                InGameSimulationDriver.canFitStep(completed, elapsed, budget)
            }) { elapsed += 18_000_000L }
            assertEquals(1, frame.executedSteps)
            assertEquals(8.5, frame.pendingSteps, 1e-9)
            assertEquals(if (i == 0) 230.5 else 239.0, clock.discardedSteps, 1e-9)
            profiler.addDiscardedSteps(clock.discardedSteps)
            profiler.addClientStageNanos(HotspotStage.RENDER_HUD, 5_000_000L)
            profiler.addClientStageNanos(HotspotStage.RENDER_TERRAIN, 3_000_000L)
            profiler.endMatchFrame(i.toLong(), 1, frame.pendingSteps, 8, clock.actualMultiplier, 0, 0, 0)
        }
        assertEquals(28671.5, profiler.buildSummary().discardedSteps, 1e-9)
        assertTrue(
            profiler.toSummaryJson().contains("\"discardedSteps\": 28671.5000"),
            "Summary JSON must serialize exact 4-decimal discardedSteps 28671.5000",
        )
        assertFalse(InGameSimulationDriver.canFitStep(2, 6_500_000L,
            InGameSimulationDriver.simulationBudget(profiler.recentRenderNanos)))
        assertTrue(InGameSimulationDriver.canFitStep(2, 6_500_000L, cold))
        val drain = clock.advance(0.0) {}
        assertEquals(8, drain.executedSteps)
        assertEquals(0.5, drain.pendingSteps, 1e-9)
        assertEquals(0.0, clock.discardedSteps, 1e-9)
        profiler.resetMatch()
        assertEquals(0.0, profiler.buildSummary().discardedSteps)
        assertEquals(cold, InGameSimulationDriver.simulationBudget(profiler.recentRenderNanos))
    }

    @Test fun frame_budget_guard_guarantees_forward_progress_and_carries_bounded_substeps() {
        val clock = OfflineStepClock()
        clock.setRate(OfflineRate.QUADRUPLE)
        val seen = mutableListOf<Int>()
        val frame1 = clock.advanceWithLastFlag(
            realSeconds = 1.0 / 60.0,
            canContinueFrame = { completed -> completed < 2 },
        ) { _ ->
            seen += 1
        }
        assertEquals(2, frame1.executedSteps, "Should stop after budget limit while advancing >= 1 step")
        assertEquals(2.0, frame1.pendingSteps, 1e-9, "Remaining substeps must stay in pending backlog")
        assertEquals(2, seen.size)

        val frame2 = clock.advanceWithLastFlag(realSeconds = 1.0 / 60.0) { _ -> seen += 1 }
        assertEquals(5, frame2.executedSteps, "Subsequent cheap frame caps recovery at rate + 1 (5) without overshooting")
        assertEquals(0.5, frame2.pendingSteps, 1e-9)
        assertEquals(0.5, clock.discardedSteps, 1e-9)
        assertEquals(7, seen.size)
    }
}
