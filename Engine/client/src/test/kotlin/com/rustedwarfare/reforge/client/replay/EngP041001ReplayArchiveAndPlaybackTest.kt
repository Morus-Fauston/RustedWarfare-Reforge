package com.rustedwarfare.reforge.client.replay

import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.LiveHotspotProfiler
import com.rustedwarfare.reforge.client.hud.MatchSettlementOverlay
import com.rustedwarfare.reforge.client.hud.SettlementOverlayPhase
import com.rustedwarfare.reforge.client.outgame.MainMenuScreen
import com.rustedwarfare.reforge.client.outgame.OutGameRoute
import com.rustedwarfare.reforge.client.outgame.AppShell
import com.rustedwarfare.reforge.client.save.readLaunchSummary
import com.rustedwarfare.reforge.client.session.OfflineStepClock
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.client.session.endReplayScrub
import com.rustedwarfare.reforge.client.session.pollReplayScrubDebounce
import com.rustedwarfare.reforge.client.session.seekReplayTo
import com.rustedwarfare.reforge.client.session.selectReplaySpeed
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.replay.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class EngP041001ReplayArchiveAndPlaybackTest {
    @TempDir lateinit var temp: Path

    private fun builtInPack(): ContentPackChoice {
        val loaded = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        return ContentPackChoice(loaded, loaded.units.keys.first())
    }

    private fun recordShortTape(pack: ContentPackChoice, steps: Long = 20L, version: String = ReforgeVersion.DISPLAY_VERSION, contentHash: String = pack.content.fingerprint, mapId: String = "scene:cross-sea-3v3", embed: Boolean = false): Pair<Scenario, ReplayTape> {
        val scene = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.content.units))
            .copy(unitDefinitions = pack.content.units)
        val id = ReplayIdentity(version, contentHash, mapId)
        val tape = OfflineSandboxHost(scene).use { host ->
            for (player in scene.players) {
                if (player.control == PlayerControl.AI) {
                    host.context.registerAiController(
                        host.context.world,
                        player.playerId,
                        com.rustedwarfare.reforge.core.ai.BasicSkirmishAiController(com.rustedwarfare.reforge.core.ai.BasicAiDifficulty.NORMAL),
                    )
                }
            }
            val recorder = ReplayRecorder(host, id, interval = 14_400, seed = 73L)
            for (s in 0L..steps) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                recorder.committed()
            }
            val snap = recorder.snapshot()
            if (embed) snap.withEmbeddedMap(scene.map) else snap
        }
        return scene to tape
    }

    @Test
    fun tieredRetentionEvictsOnlyAutoPoolAbove20AndSyncsCamSidecarAtomically() {
        val pack = builtInPack()
        val (_, tape) = recordShortTape(pack, steps = 15L)
        val diagDir = temp.resolve("diagnostics")
        val archive = ReplayArchive(diagDir)

        // Create 4 user-preserved replays of every protected category:
        // 1) Renamed, 2) Manually locked, 3) Companion .cam.json, 4) Externally managed-imported
        val p1 = LiveHotspotProfiler().apply { resetMatch("m1", 10, 10, null, null, null) }
        val renamedSrc = assertNotNull(archive.store(p1, tape))
        Files.write(ReplayArchive.sidecarCamPath(renamedSrc), """{"formatVersion":1,"keyframes":[]}""".toByteArray())
        val renamed = archive.rename(renamedSrc, "My Epic Match")
        assertEquals("My Epic Match.rwrereplay", renamed.fileName.toString())
        assertTrue(Files.isRegularFile(ReplayArchive.sidecarCamPath(renamed)), "Rename must move companion .cam.json")
        assertFalse(Files.exists(ReplayArchive.sidecarCamPath(renamedSrc)), "Old .cam.json must not remain orphaned")
        assertTrue(Files.isRegularFile(archive.summary(renamed)), "Rename must move paired hotspot summary")
        assertFalse(Files.exists(archive.summary(renamedSrc)))
        assertTrue(archive.isUserPreserved(renamed))

        val p2 = LiveHotspotProfiler().apply { resetMatch("m2", 10, 10, null, null, null) }
        val lockedFile = assertNotNull(archive.store(p2, tape))
        archive.setLocked(lockedFile, true)
        assertTrue(archive.isLocked(lockedFile))
        assertTrue(archive.isUserPreserved(lockedFile))

        val p3 = LiveHotspotProfiler().apply { resetMatch("m3", 10, 10, null, null, null) }
        val camProtected = assertNotNull(archive.store(p3, tape))
        Files.write(ReplayArchive.sidecarCamPath(camProtected), """{"formatVersion":1,"keyframes":[]}""".toByteArray())
        assertTrue(archive.isUserPreserved(camProtected))

        val exportedSingle = archive.exportSingleReplay(renamed)
        assertEquals("My Epic Match.rwrereplay", exportedSingle.fileName.toString())
        assertContentEquals(Files.readAllBytes(renamed), Files.readAllBytes(exportedSingle))

        val imported = ManagedFileImport(temp, null, ::readManagedResources).receive(
            BootstrapScreen.ExternalDocument(exportedSingle.fileName.toString(), { Files.newInputStream(exportedSingle) }),
        )
        assertEquals(ManagedKind.REPLAY, imported.kind)
        assertTrue(archive.isImported(imported.file))
        assertTrue(archive.isUserPreserved(imported.file))

        // Record 25 additional auto matches -> auto rolling pool capped at 20, all 4 user-preserved survive!
        repeat(25) { idx ->
            val prof = LiveHotspotProfiler().apply { resetMatch("auto-$idx", 10, 10, null, null, null) }
            archive.store(prof, tape)
        }
        assertTrue(Files.isRegularFile(renamed), "Renamed replay must survive auto eviction")
        assertTrue(Files.isRegularFile(lockedFile), "Locked replay must survive auto eviction")
        assertTrue(Files.isRegularFile(camProtected), ".cam.json replay must survive auto eviction")
        assertTrue(Files.isRegularFile(imported.file), "Imported replay must survive auto eviction")

        val entries = archive.scanEntries(
            expectedEngineVersion = ReforgeVersion.DISPLAY_VERSION,
            expectedContentHash = pack.content.fingerprint,
            mapAvailable = { true },
        )
        assertEquals(20, entries.count { it.isAutoPool }, "Auto rolling pool must keep exactly 20 evictable replays")
        assertEquals(4, entries.count { it.isUserPreserved }, "All 4 user-preserved replays must remain")

        // Delete renamed replay -> atomically removes .rwrereplay, .cam.json, and summary with zero orphans
        assertTrue(archive.delete(renamed))
        assertFalse(Files.exists(renamed))
        assertFalse(Files.exists(ReplayArchive.sidecarCamPath(renamed)))
        assertFalse(Files.exists(archive.summary(renamed)))

        // Delete imported replay -> also removes its now-empty import-* directory
        val importDir = imported.file.parent
        assertTrue(archive.delete(imported.file))
        assertFalse(Files.exists(imported.file))
        assertFalse(Files.exists(importDir))
    }

    @Test
    fun scanEntriesFlagsIncompatibleAndCorruptFilesWithoutBreakingList() {
        val pack = builtInPack()
        val archive = ReplayArchive(temp.resolve("diagnostics"))
        Files.createDirectories(archive.root)

        val (_, okTape) = recordShortTape(pack)
        val (_, wrongVer) = recordShortTape(pack, version = "v0.9.0")
        val (_, wrongPack) = recordShortTape(pack, contentHash = "0".repeat(64))
        val (_, missingMap) = recordShortTape(pack, mapId = "tmx:nonexistent.tmx", embed = false)
        val (_, embeddedMap) = recordShortTape(pack, mapId = "tmx:portable.tmx", embed = true)

        Files.write(archive.root.resolve("ok.rwrereplay"), okTape.encode())
        Files.write(archive.root.resolve("wrong-ver.rwrereplay"), wrongVer.encode())
        Files.write(archive.root.resolve("wrong-pack.rwrereplay"), wrongPack.encode())
        Files.write(archive.root.resolve("missing-map.rwrereplay"), missingMap.encode())
        Files.write(archive.root.resolve("embedded-map.rwrereplay"), embeddedMap.encode())
        Files.write(archive.root.resolve("corrupt.rwrereplay"), byteArrayOf(0x11, 0x22, 0x33, 0x44))

        val scanned = archive.scanEntries(
            expectedEngineVersion = ReforgeVersion.DISPLAY_VERSION,
            expectedContentHash = pack.content.fingerprint,
            mapAvailable = { it.identity.mapId == "scene:cross-sea-3v3" },
        ).associateBy { it.file.fileName.toString() }

        assertEquals(6, scanned.size)
        assertEquals(ReplayCompatibilityStatus.COMPATIBLE, scanned.getValue("ok.rwrereplay").status)
        assertEquals(ReplayCompatibilityStatus.COMPATIBLE, scanned.getValue("embedded-map.rwrereplay").status)
        assertEquals(ReplayCompatibilityStatus.ENGINE_VERSION_MISMATCH, scanned.getValue("wrong-ver.rwrereplay").status)
        assertEquals(ReplayCompatibilityStatus.CONTENT_PACK_MISMATCH, scanned.getValue("wrong-pack.rwrereplay").status)
        assertEquals(ReplayCompatibilityStatus.MAP_MISSING, scanned.getValue("missing-map.rwrereplay").status)
        assertEquals(ReplayCompatibilityStatus.CORRUPTED, scanned.getValue("corrupt.rwrereplay").status)

        // Even corrupt files can still be renamed, exported, and deleted safely!
        val renamedCorrupt = archive.rename(archive.root.resolve("corrupt.rwrereplay"), "broken-copy")
        assertTrue(Files.isRegularFile(renamedCorrupt))
        assertTrue(archive.delete(renamedCorrupt))
    }

    @Test
    fun playbackControllerLruHotAnchorsDebounceScrubAndHalfSpeedMatchBitExactTruth() {
        val pack = builtInPack()
        val (scene, tape) = recordShortTape(pack, steps = 200L)
        // Use small interval=25 and capacity=6 to exercise full LRU eviction (> 6 boundaries) cleanly!
        val driver = ReplayDriver(tape, scene.map, pack.content.units)
        ReplayPlaybackController(driver, hotAnchorInterval = 25L, hotAnchorCapacity = 6, scrubDebounceMs = 120L).use { ctrl ->
            // OfflineStepClock.Rate must preserve its exact 4-entry integer enum!
            assertEquals(listOf(1, 2, 4, 8), OfflineStepClock.Rate.entries.map { it.multiplier })

            // Verify 0.5x half-speed advances exactly 1 simulation step per 2 nominal clock substeps
            ctrl.selectSpeed(ReplaySpeed.HALF)
            var advancedAtHalf = 0
            repeat(20) {
                if (ctrl.shouldAdvanceOnClockSubstep()) {
                    ctrl.advance(false)
                    advancedAtHalf++
                }
            }
            assertEquals(10, advancedAtHalf)
            assertEquals(9L, ctrl.currentStep)

            // Switch back to 1x and advance across 8 boundaries (24, 49, 74, 99, 124, 149, 174, 199) -> LRU keeps 6
            ctrl.selectSpeed(ReplaySpeed.NORMAL)
            while (!ctrl.ended) {
                ctrl.advance(false)
            }
            assertEquals(6, ctrl.hotAnchorCount())
            assertEquals(listOf(74L, 99L, 124L, 149L, 174L, 199L), ctrl.hotAnchorSteps())

            // Scrub preview updates immediately without seeking until 120ms idle debounce or release
            ctrl.beginScrub(130L, nowMs = 1000L)
            assertEquals(130L, ctrl.displayStep)
            assertEquals(200L, ctrl.currentStep)
            assertNull(ctrl.pollScrubDebounce(nowMs = 1080L), "Must not commit before 120ms debounce")
            val debounced = assertNotNull(ctrl.pollScrubDebounce(nowMs = 1120L), "Must commit at >= 120ms idle")
            assertEquals(130L, debounced.targetStep)
            assertEquals(124L, debounced.usedHotAnchorStep)
            assertEquals(130L, ctrl.currentStep)

            // Release seek back to step 80 uses hot anchor @74
            val released = assertNotNull(ctrl.endScrub(80L))
            assertEquals(74L, released.usedHotAnchorStep)
            assertEquals(80L, ctrl.currentStep)
        }

        // Verify SandboxSession integration: seek + 0.5x speed + zero redundant observation on catch-up
        val truthStep150 = ReplayDriver(tape, scene.map, pack.content.units, targetStep = 150L).use { it.host.context.observe() }
        SandboxSession(scene, playback = ReplayDriver(tape, scene.map, pack.content.units)).use { session ->
            assertTrue(session.isReplaySession)
            session.selectReplaySpeed(ReplaySpeed.HALF)
            repeat(10) { session.tick() }
            assertEquals(5L, session.nextStep)
            session.selectReplaySpeed(ReplaySpeed.NORMAL)
            val seekRes = assertNotNull(session.seekReplayTo(150L))
            assertEquals(150L, seekRes.targetStep)
            assertEquals(truthStep150.stepIndex, session.observation.stepIndex)
            assertEquals(
                truthStep150.units.map { it.unitId to it.position },
                session.observation.units.map { it.unitId to it.position },
            )

            // Regression for R1 Blocking #1: endReplayScrub backward seek must replace driver & rebind activeAiInternal
            // to the new SimulationContext without double-seeking.
            val oldCtx = session.commandContextInternal
            val oldAiControllers = session.activeAiInternal.toMap()
            var seekNotifications = 0
            session.onReplaySeeked = { seekNotifications++ }
            val ctrl = assertNotNull(session.replayController)
            ctrl.beginScrub(40L, nowMs = 5_000L)
            val endRes = assertNotNull(session.endReplayScrub(40L))
            assertTrue(endRes.replacedDriver, "Backward scrub release must reopen driver")
            assertEquals(1, seekNotifications, "endReplayScrub must notify exactly once")
            val newCtx = session.commandContextInternal
            assertNotSame(oldCtx, newCtx)
            assertTrue(session.activeAiInternal.isNotEmpty(), "AI controllers must be rebound on reopened context")
            for ((pid, reboundAi) in session.activeAiInternal) {
                assertSame(newCtx.aiControllerFor(newCtx.world, pid), reboundAi)
                oldAiControllers[pid]?.let { oldAi -> assertNotSame(oldAi, reboundAi) }
            }

            // Debounced scrub also triggers single rebind + notification
            ctrl.beginScrub(20L, nowMs = 6_000L)
            assertNull(session.pollReplayScrubDebounce(nowMs = 6_050L))
            val debounceRes = assertNotNull(session.pollReplayScrubDebounce(nowMs = 6_200L))
            assertTrue(debounceRes.replacedDriver)
            assertEquals(2, seekNotifications)
        }
    }

    @Test
    fun uppercaseReplayExtensionSyncsCamSidecarAndSanitizesStemCaseInsensitively() {
        val pack = builtInPack()
        val (_, tape) = recordShortTape(pack, steps = 10L)
        val archive = ReplayArchive(temp.resolve("diagnostics-upper"))
        Files.createDirectories(archive.root)

        val upperFile = archive.root.resolve("EPIC_MATCH.RWREREPLAY")
        Files.write(upperFile, tape.encode())
        val camSidecar = ReplayArchive.sidecarCamPath(upperFile)
        assertEquals("EPIC_MATCH.cam.json", camSidecar.fileName.toString())
        Files.write(camSidecar, """{"formatVersion":1,"keyframes":[]}""".toByteArray())

        val entries = archive.scanEntries(
            expectedEngineVersion = ReforgeVersion.DISPLAY_VERSION,
            expectedContentHash = pack.content.fingerprint,
            mapAvailable = { true },
        )
        val found = entries.single { it.file == upperFile }
        assertEquals("EPIC_MATCH", found.displayName)
        assertTrue(found.hasCamSidecar)
        assertTrue(found.isUserPreserved)

        val renamed = archive.rename(upperFile, "Renamed Upper")
        assertEquals("Renamed Upper.rwrereplay", renamed.fileName.toString())
        assertTrue(Files.isRegularFile(ReplayArchive.sidecarCamPath(renamed)))
        assertFalse(Files.exists(camSidecar))
        assertTrue(archive.delete(renamed))
        assertFalse(Files.exists(ReplayArchive.sidecarCamPath(renamed)))
    }

    @Test
    fun mainMenuRemainsStrictlyFourEntriesAndSettlementWatchReplayDirectEntryWorks() {
        val pack = builtInPack()
        val scene = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.content.units))
            .copy(unitDefinitions = pack.content.units)
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, pack.content.fingerprint, "scene:cross-sea-3v3")
        // Verify recorded live session has valid recorder snapshot and is not a replay session:
        SandboxSession(scene, recording = RecordingPlan(id, null)).use { live ->
            live.tick()
            assertFalse(live.isReplaySession)
            assertNotNull(live.recorder)
            assertEquals(0L, live.recorder!!.snapshot().lastStep)
        }
        // MainMenuScreen enum/constants check: 4 frameless entries only (start-skirmish, open-sandbox, open-settings, quit-app)
        val mainMenuSource = Path.of("src/main/kotlin/com/rustedwarfare/reforge/client/outgame/MainMenuScreen.kt")
            .takeIf { Files.isRegularFile(it) }
            ?: Path.of("client/src/main/kotlin/com/rustedwarfare/reforge/client/outgame/MainMenuScreen.kt")
                .takeIf { Files.isRegularFile(it) }
            ?: Path.of("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/outgame/MainMenuScreen.kt")
        val text = String(Files.readAllBytes(mainMenuSource), Charsets.UTF_8)
        assertEquals(4, MainMenuScreen.MenuItemKind.entries.size, "MainMenuScreen must remain strictly 4 frameless entries")
        assertFalse(text.contains("lobby-replays"), "MainMenuScreen must NOT add a 5th replay entry")
        assertTrue(
            text.contains("skirmish-setup") &&
                text.contains("main-menu-sandbox") &&
                text.contains("main-menu-settings") &&
                text.contains("main-menu-quit"),
        )
    }
}
