package com.rustedwarfare.reforge.client.replay

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.diagnostics.LiveHotspotProfiler
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.replay.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.client.hud.HudTacticalBannerOverlay
import com.rustedwarfare.reforge.client.hud.MatchMessageStreamState
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.CRC32
import kotlin.test.*

class EngP041008PlaybackHotAnchorSoundRebindAndFailureIsolationTest {
    @TempDir lateinit var tempDir: Path

    private val tankFireEvent = ResourceId.parse("reforge:events/tank-fire")
    private val soundId = ResourceId.parse("owned:sounds/fire")
    private val combatListener = SoundListener(Position(165.0, 210.0), 300f)

    private fun combatScene(): Scenario {
        val root = Path.of(checkNotNull(System.getProperty("public.fixtures.dir"))).resolve("production-combat/combat")
        return ControlledScenario.load(root).let { source ->
            source.copy(
                units = source.units.map {
                    if (it.unitId == "b") it.copy(position = Position(220.0, 210.0)) else it
                },
            )
        }
    }

    private fun testSoundResources(): ResolvedResourceSounds {
        val sound = PreparedResourceSound(
            Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize().resolve("owned-sound-008.wav"),
            1, 22050, 10, 64, "a".repeat(64),
        )
        return ResolvedResourceSounds(
            listOf("owned:test"),
            linkedMapOf(soundId to sound),
            mapOf(tankFireEvent to ResourceSoundEvent(soundId)),
            emptyMap(),
            emptyMap(),
        )
    }

    private class RecordingSink : PlaybackSound {
        val calls = mutableListOf<Pair<Float, Float>>()
        override fun play(volume: Float, pitch: Float): Long {
            calls += volume to pitch
            return calls.size.toLong()
        }
        override fun stop() = Unit
        override fun close() = Unit
    }

    private fun minimalFastScene(): Scenario {
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        val unitType = pack.units.keys.first { pack.units.getValue(it).construction == null }
        val total = 16 * 16
        val map = MapDefinition(
            widthTiles = 16,
            heightTiles = 16,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { 1 },
            blocking = BlockingGrid(16, 16, BooleanArray(total)),
            waterBlockingOverride = BlockingGrid(16, 16, BooleanArray(total) { true }),
            hoverBlockingOverride = BlockingGrid(16, 16, BooleanArray(total)),
            overCliffBlockingOverride = BlockingGrid(16, 16, BooleanArray(total)),
            overCliffWaterBlockingOverride = BlockingGrid(16, 16, BooleanArray(total)),
            mapProperties = mapOf("disableAi" to "true"),
        )
        val players = listOf(Player("p1", PlayerControl.LOCAL, "1"), Player("p2", PlayerControl.AI, "2"))
        return Scenario(
            scenarioId = "fast-008",
            map = map,
            unitDefinitions = pack.units,
            players = players,
            units = listOf(
                UnitSpawn("unit_alpha", "p1", unitType, Position(60.0, 60.0), heading = 0.0),
                UnitSpawn("unit_bravo", "p2", unitType, Position(240.0, 240.0), heading = 0.0),
            ),
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(10.0, 10.0),
            combatContract = CombatContract(41008, -1, mapOf("unit_alpha" to 10L, "unit_bravo" to 11L), 30L),
            economyContract = EconomyContract(players.associate { it.playerId to 5_000L }),
            maintenanceContract = MaintenanceContract(
                MaintenanceContract.requiredBuildingTypeIds(pack.units).associateWith {
                    pack.units.getValue(it).construction?.price ?: pack.units.getValue(it).build?.price ?: 500L
                },
            ),
        )
    }

    /**
     * Replaces the last occurrence of [needleAscii] inside the body of an encoded `.rwrereplay`
     * with same-length [replacementAscii] and recalculates the 36-byte `CRC32 + SHA-256` outer
     * trailer so header/outer decoding succeeds while replaying the late action frame triggers a
     * genuine [ReplayFailure].
     */
    private fun tamperLastOccurrenceAndResignTrailer(rawReplay: ByteArray, needleAscii: String, replacementAscii: String): ByteArray {
        val needle = needleAscii.toByteArray(Charsets.UTF_8)
        val repl = replacementAscii.toByteArray(Charsets.UTF_8)
        require(needle.size == repl.size)
        val bodyEnd = rawReplay.size - 36
        val copy = rawReplay.copyOf()
        var matchPos = -1
        for (i in (bodyEnd - needle.size) downTo 0) {
            var ok = true
            for (j in needle.indices) {
                if (copy[i + j] != needle[j]) {
                    ok = false
                    break
                }
            }
            if (ok) {
                matchPos = i
                break
            }
        }
        require(matchPos >= 0) { "Needle '$needleAscii' not found in replay body" }
        System.arraycopy(repl, 0, copy, matchPos, repl.size)
        val crc = CRC32().apply { update(copy, 0, bodyEnd) }.value.toInt()
        ByteBuffer.wrap(copy, bodyEnd, 4).putInt(crc)
        val sha = MessageDigest.getInstance("SHA-256").apply { update(copy, 0, bodyEnd) }.digest()
        System.arraycopy(sha, 0, copy, bodyEnd + 4, 32)
        return copy
    }

    @Test
    fun roundTripReplaysNewBannersAndSilentlyBaselinesPastKills() {
        val scene = minimalFastScene()
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, "a".repeat(64), "pack")
        val tape = OfflineSandboxHost(scene, true).use { host ->
            val recorder = ReplayRecorder(host, id, interval = 14_400)
            val commands = mapOf(
                50L to "/msg all Earlier channel=banner duration=3s",
                110L to "/msg all Again channel=banner duration=3s",
                210L to "/damage unit_bravo 99999 source=p1",
                2900L to "/msg all Late channel=banner duration=3s",
            )
            for (step in 0L..3000L) {
                commands[step]?.let { line ->
                    val command = SandboxCommandRequest(step, host.context.world, host.generation, line)
                    assertEquals(SandboxCommandStatus.QUEUED, host.submit(command).status, line)
                }
                host.advance(Step(step, 1.0, "sim-tick"), false)
                recorder.committed()
                if (step in commands) assertEquals(SandboxCommandStatus.APPLIED, host.receipt(step)?.status, commands[step])
            }
            recorder.snapshot()
        }
        fun digest(driver: ReplayDriver): ByteArray {
            val header = SaveSlotHeader("slot-1", SaveMatchMode.FREE_SANDBOX, "pack", "Match",
                3000, 50.0, "2P", 1, "test", "a".repeat(64), emptyList())
            MatchSaveRepository(tempDir).save(header) { writeWorld(driver.host.context) }
            return MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(tempDir.resolve("slot-1.sav")))
        }
        // Checkpoints also include the publication window and per-seat sound consumption.
        // Give continuous playback exactly the same final publication and silent listener.
        val continuous = ReplayDriver(tape, scene.map, scene.unitDefinitions)
        val baseline = SandboxSession(scene, playback = continuous).use { session ->
            repeat(3001) { session.tick(publishRenderFrame = it == 3000) }
            session.consumeSilentSoundBaseline()
            assertEquals(3000L, session.observation.stepIndex)
            digest(continuous)
        }
        val driver = ReplayDriver(ReplayTape.decode(tape.encode()), scene.map, scene.unitDefinitions)
        SandboxSession(scene, playback = driver).use { session ->
            val banners = HudTacticalBannerOverlay()
            val feed = MatchMessageStreamState()
            val ctrl = assertNotNull(session.replayController)
            val rebound = mutableListOf<Long>()
            session.onSoundBaselineRebind = { sounds ->
                assertTrue(sounds.sounds.isEmpty())
                rebound.add(sounds.stepIndex)
            }
            session.onReplaySeeked = { rebindReplayMessages(session, feed, banners) }
            fun refresh() {
                val obs = session.observation
                feed.ingestSessionObservation(session, null, null)
                banners.sync(0f, obs.authoritativeMessages, obs.objectives, feed, System.identityHashCode(session))
            }
            fun seek(step: Long) {
                assertNotNull(session.seekReplayTo(step))
                refresh()
                assertNull(banners.currentBannerForTest)
                assertTrue(feed.allEntries.isEmpty())
            }
            seek(3000)
            assertContentEquals(baseline, digest(ctrl.driver))
            seek(100)
            repeat(10) { session.tick(); refresh() }
            assertEquals("Again", assertNotNull(banners.currentBannerForTest).text)
            seek(3000)
            assertEquals(listOf(3000L, 100L, 3000L), rebound)
            assertContentEquals(baseline, digest(ctrl.driver))
        }
    }

    @Test
    fun controllerSeekFromMinusOneTo2000Merges899And1799HotAnchorsIntoLru() {
        val scene = minimalFastScene()
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, "a".repeat(64), "pack")
        val tape = OfflineSandboxHost(scene).use { host ->
            val rec = ReplayRecorder(host, id, interval = 14_400)
            for (s in 0L..2050L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }
        assertTrue(tape.keySteps.isEmpty(), "Fixture must have zero persistent file anchors")

        SandboxSession(scene, playback = ReplayDriver(tape, scene.map, scene.unitDefinitions)).use { session ->
            val ctrl = assertNotNull(session.replayController)
            assertEquals(-1L, ctrl.driver.currentStep)
            assertTrue(ctrl.hotAnchorSteps().isEmpty())

            ctrl.beginScrub(2000L, nowMs = 1000L)
            val jumped = assertNotNull(session.endReplayScrub(2000L))
            assertEquals(2000L, jumped.targetStep)
            assertEquals(listOf(899L, 1799L), ctrl.hotAnchorSteps(), "Reopen catch-up must populate 899 and 1799 hot anchors")

            val back = assertNotNull(session.seekReplayTo(1850L))
            assertEquals(1799L, back.usedHotAnchorStep, "Subsequent backward seek to 1850 must hit hot anchor @1799")
            assertEquals(1850L, session.observation.stepIndex)
        }
    }

    @Test
    fun replaySeekDriverReplacementAndListenerPerspectiveSwitchRebindSoundWithoutReplayingHistory() {
        val scene = combatScene()
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, "b".repeat(64), "pack")
        val tape = OfflineSandboxHost(scene).use { host ->
            val rec = ReplayRecorder(host, id, interval = 14_400)
            for (s in 0L..260L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }

        SandboxSession(scene, playback = ReplayDriver(tape, scene.map, scene.unitDefinitions)).use { session ->
            val sink = RecordingSink()
            SoundPlayback(session.consumeSounds(combatListener), testSoundResources(), PlaybackSoundFactory { sink }).use { player ->
                player.minReplayCooldownFrames = 0L
                player.minReplayCooldownSteps = 0L
                player.minReplayCooldownNanos = 0L
                session.onSoundBaselineRebind = { baseline -> player.rebindBaseline(baseline) }

                fun stepUntilNextAudibleShot(maxTicks: Int = 200): Int {
                    val before = sink.calls.size
                    repeat(maxTicks) {
                        player.beginFrame()
                        session.tick()
                        player.consume(session.consumeSounds(combatListener))
                        if (sink.calls.size > before) return sink.calls.size - before
                    }
                    error("Expected next audible shot within $maxTicks ticks at step=${session.observation.stepIndex}")
                }

                // 1) Advance across two real shots so step and serial are high
                assertTrue(stepUntilNextAudibleShot() >= 1)
                assertTrue(stepUntilNextAudibleShot() >= 1)
                val callsBeforeRewind = sink.calls.size
                assertTrue(callsBeforeRewind >= 2)

                // 2) Rewind to step 0 (replaces ReplayDriver -> new SimulationWorld, lower stepIndex & reset serial)
                val rewindRes = assertNotNull(session.seekReplayTo(0L))
                assertTrue(rewindRes.replacedDriver)
                assertEquals(callsBeforeRewind, sink.calls.size, "Seek catch-up must never replay historical sound triggers")
                player.beginFrame()
                player.consume(session.consumeSounds(combatListener))
                assertEquals(callsBeforeRewind, sink.calls.size, "Post-seek baseline step must not replay old shot")

                // Resuming playback immediately plays the very next shot in the new world!
                assertTrue(stepUntilNextAudibleShot() >= 1)

                // 3) Advance several ticks so current listener serial grows, then switch spectator listener seat!
                repeat(30) {
                    player.beginFrame()
                    session.tick()
                    player.consume(session.consumeSounds(combatListener))
                }
                val callsBeforeSeatSwitch = sink.calls.size
                val secondSeat = session.spectatorParticipantIds.last()
                assertTrue(session.setSpectatorPerspective(secondSeat))
                assertEquals(callsBeforeSeatSwitch, sink.calls.size, "Switching spectator listener must not replay history")
                player.beginFrame()
                player.consume(session.consumeSounds(combatListener))
                assertEquals(callsBeforeSeatSwitch, sink.calls.size)

                // Next shot under the newly selected listener seat plays cleanly (not blocked by previous seat's higher serial)!
                assertTrue(stepUntilNextAudibleShot() >= 1)

                // 4) Non-rebound foreign world batches are STILL strictly rejected!
                val callsBeforeForeign = sink.calls.size
                SandboxSession(scene).use { foreign ->
                    var foreignBatch = foreign.consumeSounds(combatListener)
                    repeat(60) {
                        if (foreignBatch.sounds.isNotEmpty()) return@repeat
                        foreign.tick()
                        foreignBatch = foreign.consumeSounds(combatListener)
                    }
                    assertTrue(foreignBatch.sounds.isNotEmpty())
                    player.beginFrame()
                    player.consume(foreignBatch)
                    assertEquals(callsBeforeForeign, sink.calls.size, "Un-rebound foreign world batch must still be rejected")
                }
            }
        }
    }

    @Test
    fun corruptLateFrameReplayFailureIsSafelyIsolatedAcrossInPlaceFastForwardDebounceReleaseAndJumps() {
        val scene = minimalFastScene()
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, "c".repeat(64), "pack")
        val cleanTape = OfflineSandboxHost(scene).use { host ->
            val rec = ReplayRecorder(host, id, interval = 14_400)
            for (s in 0L..60L) {
                if (s == 45L) {
                    host.context.submit(
                        MoveAction("late-move-45", "p1", "unit_alpha", Position(180.0, 180.0), host.context.world),
                    )
                }
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }
        // Tamper the step-45 action target unitId ("unit_alpha" -> "unit_ghost") and re-sign outer trailer!
        val corruptBytes = tamperLastOccurrenceAndResignTrailer(cleanTape.encode(), "unit_alpha", "unit_ghost")
        val corruptTape = ReplayTape.decode(corruptBytes)

        var leaveRequested = 0
        val dummyHost = object : ClientHostPort {
            override val touchControls: Boolean = false
            override val development: Boolean = false
            override val evidence: ClientEvidence = ClientEvidence.NONE
            override val soundFactory: PlaybackSoundFactory = PlaybackSoundFactory { RecordingSink() }
            override val hotspotProfiler: LiveHotspotProfiler = LiveHotspotProfiler()
            override val hotspotSummaryPath: Path? = null
            override fun currentUiTheme(): UiTheme = UiTheme.DEFAULT
            override fun currentFonts(): UiFontSet? = null
            override fun fallbackFont(): BitmapFont = error("headless")
            override fun commandIcon(name: String) = null
            override fun effectiveAudioVolume(): Float = 1f
            override fun isTouchCameraJoystickEnabled(activeSession: SandboxSession?): Boolean = false
            override fun requestRestartMatch() = Unit
            override fun requestLeaveMatch() { leaveRequested++ }
            override fun openInMatchSettings() = Unit
            override fun closeInMatchSettings() = Unit
        }

        val matchScreen = InGameMatchScreen(dummyHost)
        SandboxSession(scene, playback = ReplayDriver(corruptTape, scene.map, scene.unitDefinitions)).use { session ->
            matchScreen.attachSessionForHeadlessTest(session)
            val ctrl = assertNotNull(session.replayController)

            // Advance cleanly to step 10
            assertNotNull(session.seekReplayTo(10L))
            assertEquals(10L, ctrl.currentStep)
            assertFalse(ctrl.driver.isFailed)

            // 1) Direct seekReplayTo(50) (hits in-place fastForwardTo failure at step 45!):
            // Must NOT throw out of InGameMatchScreen, must recover a non-failed driver at step 10, and pause clock!
            matchScreen.stepClock.setPaused(false)
            matchScreen.seekReplayTo(50L)
            assertFalse(ctrl.driver.isFailed, "Controller must never retain a failed ReplayDriver after in-place seek failure")
            assertEquals(10L, ctrl.currentStep, "Controller must recover back to last good step 10")
            assertTrue(matchScreen.stepClock.isPaused, "Replay failure isolation must pause playback clock")
            assertFalse(ctrl.isScrubbing)

            // 2) Relative jump (+10s -> step 60) also isolated cleanly
            matchScreen.stepClock.setPaused(false)
            matchScreen.jumpReplayRelativeSeconds(10)
            assertFalse(ctrl.driver.isFailed)
            assertEquals(10L, ctrl.currentStep)
            assertTrue(matchScreen.stepClock.isPaused)

            // 3) HudReplayControlBar 120ms debounce inside act() AND scrub release are isolated without throwing
            var fakeNowMs = 1_000L
            val bar = HudReplayControlBar(
                skin = Skin(),
                fontsProvider = { null },
                fallbackFontProvider = { error("headless") },
                onTogglePause = {},
                onSelectSpeed = {},
                onJumpRelativeSeconds = { matchScreen.jumpReplayRelativeSeconds(it) },
                onScrubEnded = { matchScreen.endReplayScrubInternal(it) },
                onDebouncedSeek = { nowMs -> matchScreen.pollReplayScrubDebounceInternal(nowMs) },
                onCyclePerspective = {},
                clockMillis = { fakeNowMs },
            )
            bar.update(true, session, simPaused = false, sidebarLeft = 1000f, safeInsets = DisplaySafeInsets.ZERO, lang = UiLanguage.ZH)
            ctrl.beginScrub(55L, nowMs = fakeNowMs)
            fakeNowMs += 150L
            bar.act(0.016f) // Triggers debounced seek to 55 -> safely isolated!
            assertFalse(ctrl.isScrubbing, "Failed debounced seek must cancel active scrub")
            assertFalse(ctrl.driver.isFailed)
            assertEquals(10L, ctrl.currentStep)

            ctrl.beginScrub(58L, nowMs = fakeNowMs)
            matchScreen.endReplayScrubInternal(58L) // Simulates scrubber release / timeline chart seek -> safely isolated!
            assertFalse(ctrl.isScrubbing)
            assertFalse(ctrl.driver.isFailed)
            assertEquals(10L, ctrl.currentStep)
            assertEquals(0, leaveRequested, "Recoverable seek failure must keep healthy driver in-session")

            // Verify recovered driver still advances normally within valid range [11..20]!
            session.tick()
            assertEquals(11L, ctrl.currentStep)
        }

        // 4) Ended replay restart via togglePauseInternal is also guarded by ReplayFailure isolation!
        val earlyCorruptTape = OfflineSandboxHost(scene).use { host ->
            val rec = ReplayRecorder(host, id, interval = 3)
            for (s in 0L..5L) {
                if (s == 0L) {
                    host.context.submit(
                        MoveAction("early-move-0", "p1", "unit_alpha", Position(180.0, 180.0), host.context.world),
                    )
                }
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }
        val earlyCorruptDecoded = ReplayTape.decode(
            tamperLastOccurrenceAndResignTrailer(earlyCorruptTape.encode(), "unit_alpha", "unit_ghost"),
        )
        // First verify clean ended replay restarts to step 0 and unpauses cleanly:
        SandboxSession(scene, playback = ReplayDriver(cleanTape, scene.map, scene.unitDefinitions)).use { cleanEndSession ->
            while (!assertNotNull(cleanEndSession.replayController).ended) cleanEndSession.tick()
            assertTrue(cleanEndSession.replayController!!.ended)
            matchScreen.stepClock.setPaused(true)
            matchScreen.attachSessionForHeadlessTest(cleanEndSession)
            matchScreen.togglePauseInternal(1L)
            assertEquals(0L, cleanEndSession.replayController!!.currentStep)
            assertFalse(matchScreen.stepClock.isPaused)
        }
        // Now open earlyCorruptDecoded at its clean step-5 file anchor so ctrl.ended == true while
        // seeking back to minSeekStep (0L) hits the tampered step-0 frame and throws ReplayFailure:
        // togglePauseInternal must isolate ReplayFailure via seekReplayToInternal without crashing!
        SandboxSession(
            scene,
            playback = ReplayDriver(earlyCorruptDecoded, scene.map, scene.unitDefinitions, targetStep = 5L),
        ).use { endedBadRestartSession ->
            val endedCtrl = assertNotNull(endedBadRestartSession.replayController)
            assertTrue(endedCtrl.ended, "Driver opened at lastStep anchor must start in ended == true state")
            assertEquals(0L, endedCtrl.minSeekStep)
            matchScreen.stepClock.setPaused(false)
            matchScreen.attachSessionForHeadlessTest(endedBadRestartSession)
            matchScreen.togglePauseInternal(1L)
            assertFalse(endedCtrl.driver.isFailed, "Failed ended-restart must keep existing driver healthy")
            assertEquals(5L, endedCtrl.currentStep, "Failed ended-restart must remain at healthy ended step")
            assertTrue(matchScreen.stepClock.isPaused, "Failed ended-restart must pause clock instead of unpausing")
        }
    }
}
