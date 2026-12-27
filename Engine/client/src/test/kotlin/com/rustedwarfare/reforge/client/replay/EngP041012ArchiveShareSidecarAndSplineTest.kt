package com.rustedwarfare.reforge.client.replay

import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.assets.DisplaySafeInsets
import com.rustedwarfare.reforge.client.assets.ManagedFileImport
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.diagnostics.LiveHotspotProfiler
import com.rustedwarfare.reforge.client.render.MapArea
import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MaintenanceContract
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.OfflineSandboxHost
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import com.rustedwarfare.reforge.core.sim.replay.ReplayTape
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.ln
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngP041012ArchiveShareSidecarAndSplineTest {
    @TempDir
    lateinit var tempDir: Path

    private fun buildScene(seed: Int = 41012): Scenario {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val map = MapDefinition(
            widthTiles = 16,
            heightTiles = 16,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(256) { 1 },
            blocking = BlockingGrid(16, 16, BooleanArray(256)),
            waterBlockingOverride = BlockingGrid(16, 16, BooleanArray(256) { true }),
            hoverBlockingOverride = BlockingGrid(16, 16, BooleanArray(256)),
            overCliffBlockingOverride = BlockingGrid(16, 16, BooleanArray(256)),
            overCliffWaterBlockingOverride = BlockingGrid(16, 16, BooleanArray(256)),
            mapProperties = mapOf("disableAi" to "true"),
        )
        val players = listOf(Player("p1", PlayerControl.LOCAL, "1"), Player("p2", PlayerControl.AI, "2"))
        val spawns = listOf(
            UnitSpawn("u1", "p1", "c_tank", Position(60.0, 60.0), 0.0),
            UnitSpawn("u2", "p2", "c_tank", Position(260.0, 260.0), 180.0),
        )
        return Scenario(
            scenarioId = "p041-012-scene",
            map = map,
            unitDefinitions = pack.units,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(10.0, 10.0),
            combatContract = CombatContract(seed, -1, mapOf("u1" to 1L, "u2" to 2L), 20L),
            economyContract = EconomyContract(mapOf("p1" to 4_000L, "p2" to 4_000L)),
            maintenanceContract = MaintenanceContract(
                MaintenanceContract.requiredBuildingTypeIds(pack.units).associateWith {
                    pack.units.getValue(it).construction?.price ?: pack.units.getValue(it).build?.price ?: 500L
                },
            ),
        )
    }

    private fun recordTape(
        scene: Scenario,
        steps: Long = 30L,
        seed: Long = 77L,
        moveTargetAtStep10: Position? = null,
    ): ReplayTape {
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, "a".repeat(64), "pack")
        return OfflineSandboxHost(scene).use { host ->
            val rec = ReplayRecorder(host, id, interval = 14_400, seed = seed)
            for (s in 0L..steps) {
                if (s == 10L && moveTargetAtStep10 != null) {
                    host.context.submit(MoveAction("mv-10", "p1", "u1", moveTargetAtStep10, host.context.world))
                }
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }
    }

    @Test
    fun evictionSummaryFailureKeeps21stPairAndSecondaryRollbackAndNonAtomicFallbackPreserveSurvivingBackups() {
        val diagDir = tempDir.resolve("diag-b04")
        val archive = ReplayArchive(diagDir, autoRetentionLimit = 20)
        val scene = buildScene()
        val tape = recordTape(scene, steps = 15L)

        val storedList = ArrayList<Path>()
        for (i in 1..20) {
            val prof = LiveHotspotProfiler().apply { resetMatch("m-$i", 16, 16, null, null, null) }
            val p = assertNotNull(archive.store(prof, tape))
            Files.setLastModifiedTime(p, java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L + i * 1_000L))
            storedList.add(p)
        }
        val oldest = storedList.first()
        val oldestSummary = archive.summary(oldest)
        val oldestBytes = Files.readAllBytes(oldest)

        // 1a) Simulate open-handle I/O failure on oldestSummary AFTER oldest main replay was staged for eviction
        val oldestSummaryBytes = Files.readAllBytes(oldestSummary)
        archive.transactionStepHookForTest = { step ->
            if (step == "EVICT_STAGE_SUMMARY") {
                throw IOException("Simulated open-handle lock on oldest paired summary")
            }
        }
        val prof21 = LiveHotspotProfiler().apply { resetMatch("m-21", 16, 16, null, null, null) }
        val stored21 = assertNotNull(archive.store(prof21, tape))
        archive.transactionStepHookForTest = null
        Files.setLastModifiedTime(stored21, java.nio.file.attribute.FileTime.fromMillis(1_700_000_100_000L))
        assertNotNull(archive.lastEvictionFailureForTest, "Eviction failure should be recorded without aborting 21st match publication")
        assertTrue(Files.isRegularFile(stored21), "21st replay main file must remain published")
        assertTrue(Files.isRegularFile(archive.summary(stored21)), "21st replay paired summary must NOT be deleted by old eviction error")
        assertTrue(Files.isRegularFile(oldest), "Oldest replay main file must be restored when its summary eviction fails")
        assertContentEquals(oldestBytes, Files.readAllBytes(oldest))
        assertContentEquals(oldestSummaryBytes, Files.readAllBytes(oldestSummary))

        // 1b) Non-regular directory obstruction at oldestSummary also rolls back oldest main file without touching 22nd match
        Files.delete(oldestSummary)
        Files.createDirectories(oldestSummary)
        val pinFile = oldestSummary.resolve("open-handle-pin")
        Files.write(pinFile, oldestSummaryBytes)
        val prof22 = LiveHotspotProfiler().apply { resetMatch("m-22", 16, 16, null, null, null) }
        val stored22 = assertNotNull(archive.store(prof22, tape))
        Files.setLastModifiedTime(stored22, java.nio.file.attribute.FileTime.fromMillis(1_700_000_101_000L))
        assertNotNull(archive.lastEvictionFailureForTest)
        assertTrue(Files.isRegularFile(stored22) && Files.isRegularFile(archive.summary(stored22)))
        assertTrue(Files.isRegularFile(oldest))
        assertContentEquals(oldestBytes, Files.readAllBytes(oldest))

        Files.delete(pinFile)
        Files.delete(oldestSummary)
        Files.write(oldestSummary, oldestSummaryBytes)

        // 2) Non-ATOMIC_MOVE filesystem simulation (`forceNonAtomicMoveForTest = true`):
        //    both full lifecycle (store + rename + export overwrite rollback + delete) must preserve bytes cleanly!
        archive.forceNonAtomicMoveForTest = true
        val nonAtomicStored = archive.storeDirect(tape)
        val nonAtomicRenamed = archive.rename(nonAtomicStored, "NonAtomicMatch")
        assertTrue(Files.isRegularFile(nonAtomicRenamed))
        val firstExport = archive.exportSingleReplay(nonAtomicRenamed)
        val originalExportBytes = Files.readAllBytes(firstExport)
        // Simulate failure during non-atomic overwrite after pre-existing target was backed up -> restores pre-existing target!
        archive.transactionStepHookForTest = { step ->
            if (step == "PUBLISH_COMMIT_TARGET") throw IOException("Injected non-atomic replace failure")
        }
        assertFailsWith<IOException> {
            archive.exportSingleReplay(nonAtomicRenamed)
        }
        archive.transactionStepHookForTest = null
        assertTrue(Files.isRegularFile(firstExport), "Pre-existing target must be restored on non-atomic publish failure")
        assertContentEquals(originalExportBytes, Files.readAllBytes(firstExport))
        assertTrue(archive.delete(nonAtomicRenamed))
        archive.forceNonAtomicMoveForTest = false

        // 3) Secondary rollback failure during rename: block returning stagedMain back to source, verify surviving backup + recovery manifest!
        val renameDir = tempDir.resolve("case-b04-rename/diagnostics")
        val renameArchive = ReplayArchive(renameDir)
        val victim = renameArchive.rename(renameArchive.storeDirect(tape), "PreciousRename")
        val victimBytes = Files.readAllBytes(victim)
        val track = ReplayDirectorTrack(
            keyframes = listOf(DirectorKeyframe(0L, "main", 100.0, 100.0, 1.0)),
        ).withReplayBinding(tape)
        val victimCam = ReplayDirectorTrack.saveSidecar(victim, track)
        val victimCamBytes = Files.readAllBytes(victimCam)
        renameArchive.setLocked(victim, true)

        renameArchive.transactionStepHookForTest = { step ->
            if (step == "RENAME_COMMIT_CAM") {
                Files.createDirectories(victim)
                Files.write(victim.resolve("rollback-blocker"), byteArrayOf(1))
                throw IOException("Injected commit cam failure")
            }
        }
        assertFailsWith<IOException> {
            renameArchive.rename(victim, "RenamedTarget")
        }
        renameArchive.transactionStepHookForTest = null
        val renameSurvivors = Files.newDirectoryStream(renameArchive.root).use { s ->
            s.filter { Files.isRegularFile(it) }.toList()
        }
        assertTrue(
            renameSurvivors.any { Files.readAllBytes(it).contentEquals(victimBytes) },
            "Rename rollback secondary failure must preserve the last surviving backup copy of main replay bytes",
        )
        assertTrue(
            renameSurvivors.any { it.fileName.toString().endsWith("-recovery.json") },
            "Rename rollback secondary failure must emit a .txn-*-recovery.json manifest",
        )
        assertTrue(Files.isRegularFile(victimCam) && Files.readAllBytes(victimCam).contentEquals(victimCamBytes))

        // 4) Secondary rollback failure during delete: block returning stagedMain back to source, verify surviving backup + lock state!
        val deleteDir = tempDir.resolve("case-b04-delete/diagnostics")
        val deleteArchive = ReplayArchive(deleteDir)
        val delVictim = deleteArchive.rename(deleteArchive.storeDirect(tape), "PreciousDelete")
        val delVictimBytes = Files.readAllBytes(delVictim)
        deleteArchive.setLocked(delVictim, true)
        deleteArchive.transactionStepHookForTest = { step ->
            if (step == "DELETE_COMMIT_LOCKS") {
                Files.createDirectories(delVictim)
                Files.write(delVictim.resolve("delete-rollback-blocker"), byteArrayOf(2))
                throw IOException("Injected delete commit locks failure")
            }
        }
        assertFailsWith<IOException> {
            deleteArchive.delete(delVictim)
        }
        deleteArchive.transactionStepHookForTest = null
        val deleteSurvivors = Files.newDirectoryStream(deleteArchive.root).use { s ->
            s.filter { Files.isRegularFile(it) }.toList()
        }
        assertTrue(
            deleteSurvivors.any { Files.readAllBytes(it).contentEquals(delVictimBytes) },
            "Delete rollback secondary failure must preserve surviving staged backup of main replay bytes",
        )
        assertTrue(
            deleteSurvivors.any { it.fileName.toString().endsWith("-recovery.json") },
            "Delete rollback secondary failure must emit a .txn-*-recovery.json manifest",
        )
        assertTrue(
            deleteArchive.readRetentionMetadata().locked.contains("PreciousDelete.rwrereplay"),
            "Lock table entry must remain preserved after failed delete",
        )
    }

    @Test
    fun sidecarFullDigestRejectsSameHeaderDifferentCommandsMissingFieldsCorruptOverwriteAndFullTrackOverflow() {
        val diagDir = tempDir.resolve("diag-b12")
        val archive = ReplayArchive(diagDir)
        val scene = buildScene()
        // Same map, same seed, same lastStep (30), but DIFFERENT recorded player commands at step 10!
        val tapeA = recordTape(scene, steps = 30L, seed = 888L, moveTargetAtStep10 = Position(120.0, 120.0))
        val tapeB = recordTape(scene, steps = 30L, seed = 888L, moveTargetAtStep10 = Position(220.0, 180.0))
        assertNotEquals(tapeA.contentDigestSha256(), tapeB.contentDigestSha256(), "Distinct command streams must yield distinct SHA-256")

        val fileA = archive.rename(archive.storeDirect(tapeA), "MatchA")
        val fileB = archive.rename(archive.storeDirect(tapeB), "MatchB")
        val camA = ReplayDirectorTrack(
            keyframes = listOf(DirectorKeyframe(0L, "main", 100.0, 100.0, 1.0)),
        ).withReplayBinding(tapeA)
        val camBOrig = ReplayDirectorTrack(
            keyframes = listOf(DirectorKeyframe(5L, "main", 180.0, 160.0, 1.3)),
        ).withReplayBinding(tapeB)
        ReplayDirectorTrack.saveSidecar(fileA, camA)
        ReplayDirectorTrack.saveSidecar(fileB, camBOrig)
        val camAJson = String(Files.readAllBytes(ReplayArchive.sidecarCamPath(fileA)), Charsets.UTF_8)

        // 1) Importing Match A's sidecar onto Match B (same map/seed/lastStep, different command stream) MUST be rejected & preserve Match B's cam!
        assertFailsWith<IllegalArgumentException>("Sidecar from different command stream must be rejected") {
            archive.importCamSidecar(fileB, camAJson)
        }
        assertFailsWith<IllegalArgumentException>("ManagedFileImport must also reject different-command-stream sidecar") {
            ManagedFileImport(tempDir.resolve("diag-b12").parent, null, { error("unused") }).receive(
                BootstrapScreen.ExternalDocument("MatchB.cam.json", { camAJson.byteInputStream(Charsets.UTF_8) }),
            )
        }
        assertEquals(camBOrig, ReplayDirectorTrack.loadSidecar(fileB), "Rejected cross-match sidecar must preserve original Match B sidecar")

        // 2) Missing identity fields or wrong JSON types must be rejected (never coerced to null via takeIf)
        val fpB = ReplayDirectorTrack.pairingFingerprint(tapeB)
        for (badMissing in listOf(
            """{"formatVersion":1,"keyframes":[{"stepIndex":0,"worldId":"main","x":50.0,"y":50.0,"zoom":1.0}]}""",
            """{"formatVersion":1,"replayFingerprint":"$fpB","mapContentHash":"${tapeB.terrainHash}","keyframes":[{"stepIndex":0,"worldId":"main","x":50.0,"y":50.0,"zoom":1.0}]}""",
            """{"formatVersion":1,"replayFingerprint":"$fpB","replayLastStep":30,"keyframes":[{"stepIndex":0,"worldId":"main","x":50.0,"y":50.0,"zoom":1.0}]}""",
            """{"formatVersion":1,"mapContentHash":"${tapeB.terrainHash}","replayLastStep":30,"keyframes":[{"stepIndex":0,"worldId":"main","x":50.0,"y":50.0,"zoom":1.0}]}""",
        )) {
            assertFailsWith<IllegalArgumentException>("Incomplete identity fields must be rejected: $badMissing") {
                archive.importCamSidecar(fileB, badMissing)
            }
        }
        for (badTyped in listOf(
            """{"formatVersion":1,"replayFingerprint":12345,"mapContentHash":"${tapeB.terrainHash}","replayLastStep":30,"keyframes":[{"stepIndex":0,"worldId":"main","x":50.0,"y":50.0,"zoom":1.0}]}""",
            """{"formatVersion":1,"replayFingerprint":"$fpB","mapContentHash":true,"replayLastStep":30,"keyframes":[{"stepIndex":0,"worldId":"main","x":50.0,"y":50.0,"zoom":1.0}]}""",
            """{"formatVersion":1,"replayFingerprint":"$fpB","mapContentHash":"${tapeB.terrainHash}","replayLastStep":"30","keyframes":[{"stepIndex":0,"worldId":"main","x":50.0,"y":50.0,"zoom":1.0}]}""",
            """{"formatVersion":1,"replayFingerprint":"$fpB","mapContentHash":"${tapeB.terrainHash}","replayLastStep":30,"keyframes":[{"stepIndex":1.5,"worldId":"main","x":50.0,"y":50.0,"zoom":1.0}]}""",
            """{"formatVersion":1,"replayFingerprint":"$fpB","mapContentHash":"${tapeB.terrainHash}","replayLastStep":30,"keyframes":[{"stepIndex":0,"worldId":"main","x":50.0,"y":50.0,"zoom":1.0,"transitionMode":99}]}""",
        )) {
            assertFailsWith<IllegalArgumentException>("Wrong JSON field type must be rejected: $badTyped") {
                ReplayDirectorTrack.decodeJson(badTyped)
            }
        }
        assertEquals(camBOrig, ReplayDirectorTrack.loadSidecar(fileB))

        // 3) Corrupt existing sidecar on disk enters overwrite-protected mode:
        //    - Pressing K writes to .cam.json.draft without touching original corrupt .cam.json;
        //    - exportSidecar writes separate <stem>-recovered.cam.json;
        //    - HudReplayDirectorDrawer surfaces 'director-reset-protected-cam' action;
        //    - Explicit confirmResetProtectedSidecar replaces corrupt file with valid bound track and cleans .draft!
        val corruptBytes = "{ corrupted json ---".toByteArray(Charsets.UTF_8)
        val fileBCam = ReplayArchive.sidecarCamPath(fileB)
        Files.write(fileBCam, corruptBytes)
        val controller = ReplayDirectorController()
        controller.bindForReplay(fileB, tapeB.header, setOf("main"))
        assertTrue(controller.isSidecarOverwriteProtected)

        val drawer = HudReplayDirectorDrawer(
            skin = Skin(),
            fontsProvider = { null },
            fallbackFontProvider = { error("headless") },
            onAddKeyframe = {},
            onPrevKeyframe = {},
            onNextKeyframe = {},
            onSelectMode = {},
            onDeleteKeyframe = {},
            onToggleFollow = {},
            onToggleCinema = {},
            onToggleHideMapText = {},
            onExportCam = {},
            onJumpToKeyframe = {},
            onCloseRequested = {},
            isSidecarOverwriteProtected = { controller.isSidecarOverwriteProtected },
            onResetProtectedSidecar = { controller.confirmResetProtectedSidecar() },
        )
        drawer.update(true, controller.track, 0L, false, false, 1000f, 80f, 720f, DisplaySafeInsets.ZERO, UiLanguage.ZH)
        assertTrue(drawer.drawnActions().any { it.actionId == "director-reset-protected-cam" && it.enabled })

        val projection = MapProjection(320.0, 320.0, MapArea(0.0, 0.0, 800.0, 600.0))
        SandboxSession(scene, playback = ReplayDriver(tapeB, scene.map, scene.unitDefinitions)).use { session ->
            session.tick()
            assertNotNull(controller.recordCurrentKeyframe(session, projection))
        }
        assertContentEquals(
            corruptBytes,
            Files.readAllBytes(fileBCam),
            "Pressing K after sidecar read failure must preserve original on-disk sidecar bytes",
        )
        assertTrue(Files.isRegularFile(ReplayDirectorController.draftSidecarPath(fileB)), "Draft sidecar should be written while protected")
        val recoveredExport = assertNotNull(controller.exportSidecar(archive))
        assertEquals("MatchB-recovered.cam.json", recoveredExport.fileName.toString())
        assertContentEquals(corruptBytes, Files.readAllBytes(fileBCam))

        // Explicit user reset persists the newly recorded bound track and removes the draft
        controller.confirmResetProtectedSidecar()
        assertFalse(controller.isSidecarOverwriteProtected)
        assertFalse(Files.exists(ReplayDirectorController.draftSidecarPath(fileB)))
        val persistedAfterReset = ReplayDirectorTrack.loadSidecar(fileB)
        assertEquals(1, persistedAfterReset.keyframes.size)
        persistedAfterReset.validateAgainstReplay(fileB)

        // 4) 10,000-keyframe full track: pressing K at new step 10,000 intercepts safely without throwing,
        //    while pressing K at existing step 5,000 still updates that keyframe in place!
        val longTape = recordTape(scene, steps = 10_005L, seed = 999L)
        val fullFrames = (0L until 10_000L).map { s -> DirectorKeyframe(s, "main", 100.0, 100.0, 1.0) }
        val fullController = ReplayDirectorController()
        fullController.installTrackForTest(ReplayDirectorTrack(keyframes = fullFrames))
        SandboxSession(scene, playback = ReplayDriver(longTape, scene.map, scene.unitDefinitions, targetStep = 10_000L)).use { session ->
            val rejectedNew = fullController.recordCurrentKeyframe(session, projection)
            assertNull(rejectedNew, "Adding 10,001st keyframe on a full track must return null instead of throwing")
            assertEquals(10_000, fullController.track.keyframes.size)
            assertNotNull(fullController.statusNotice)
        }
        // At existing step 5,000, updating camera zoom/position in place on the 10,000-keyframe track must succeed!
        SandboxSession(scene, playback = ReplayDriver(longTape, scene.map, scene.unitDefinitions, targetStep = 5_000L)).use { session ->
            projection.restoreCamera(MapCamera(Position(210.0, 190.0), zoom = 1.75))
            val updatedExisting = assertNotNull(
                fullController.recordCurrentKeyframe(session, projection),
                "Updating an existing step on a 10,000-keyframe track must succeed",
            )
            assertEquals(5_000L, updatedExisting.stepIndex)
            assertEquals(10_000, fullController.track.keyframes.size)
            assertEquals(1.75, assertNotNull(fullController.track.keyframeAt(5_000L)).zoom, 1e-6)
        }
    }

    @Test
    fun centripetalSplineEliminatesZoomAndCoordBoundaryClampCornersAndCachesCompiledPlanOnce() {
        // 1) Exact R2 upper-bound counterexample: steps 0, 100, 200; x = 100, 100, 100 + 200*ln(2); zoom = 10, 20, 20
        val upperTrack = ReplayDirectorTrack(
            keyframes = listOf(
                DirectorKeyframe(0L, "main", 100.0, 100.0, 10.0, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(100L, "main", 100.0, 100.0, 20.0, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(200L, "main", 100.0 + 200.0 * ln(2.0), 100.0, 20.0, DirectorTransitionMode.SPLINE),
            ),
        )
        // 2) Near-ceiling overshoot counterexample: zoom = 10, 19.99, 19.99
        val nearUpperTrack = ReplayDirectorTrack(
            keyframes = listOf(
                DirectorKeyframe(0L, "main", 100.0, 100.0, 10.0, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(100L, "main", 180.0, 120.0, 19.99, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(200L, "main", 320.0, 160.0, 19.99, DirectorTransitionMode.SPLINE),
            ),
        )
        // 3) Symmetric lower-bound + unequal step interval counterexample: steps 0, 60, 200; zoom = 0.2, 0.05, 0.05
        val lowerTrack = ReplayDirectorTrack(
            keyframes = listOf(
                DirectorKeyframe(0L, "main", 100.0, 100.0, 0.2, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(60L, "main", 160.0, 140.0, 0.05, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(200L, "main", 360.0, 280.0, 0.05, DirectorTransitionMode.SPLINE),
            ),
        )
        // 4) Coordinate upper-bound counterexample: x reaches MAX_CAMERA_COORDINATE at interior knot
        val maxCoord = ReplayDirectorTrack.MAX_CAMERA_COORDINATE
        val coordBoundTrack = ReplayDirectorTrack(
            keyframes = listOf(
                DirectorKeyframe(0L, "main", maxCoord - 5_000.0, -maxCoord + 4_000.0, 1.0, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(80L, "main", maxCoord, -maxCoord, 2.0, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(200L, "main", maxCoord, -maxCoord, 2.5, DirectorTransitionMode.SPLINE),
            ),
        )

        val eps = 1e-4
        for ((trackCase, knotStep) in listOf(
            upperTrack to 100.0,
            nearUpperTrack to 100.0,
            lowerTrack to 60.0,
            coordBoundTrack to 80.0,
        )) {
            val left = assertNotNull(trackCase.evaluate(knotStep - eps))
            val at = assertNotNull(trackCase.evaluate(knotStep))
            val right = assertNotNull(trackCase.evaluate(knotStep + eps))
            val vzL = (ln(at.zoom) - ln(left.zoom)) / eps
            val vzR = (ln(right.zoom) - ln(at.zoom)) / eps
            val vxL = (at.x - left.x) / eps
            val vxR = (right.x - at.x) / eps
            val vyL = (at.y - left.y) / eps
            val vyR = (right.y - at.y) / eps
            assertTrue(abs(vzL - vzR) < 1e-5, "d ln(zoom)/dstep corner at $knotStep: left=$vzL vs right=$vzR")
            assertTrue(abs(vxL - vxR) < 1e-3, "dx/dstep corner at $knotStep: left=$vxL vs right=$vxR")
            assertTrue(abs(vyL - vyR) < 1e-3, "dy/dstep corner at $knotStep: left=$vyL vs right=$vyR")
            for (s in 0..200) {
                val sample = assertNotNull(trackCase.evaluate(s.toDouble()))
                assertTrue(sample.zoom in DirectorKeyframe.MIN_ZOOM..DirectorKeyframe.MAX_ZOOM)
                assertTrue(sample.x in -maxCoord..maxCoord && sample.y in -maxCoord..maxCoord)
            }
        }

        // 5) Precomputed plan cache (A03): 10,000-keyframe continuous spline builds plan ONCE across 2,000 evaluations!
        val tenKFrames = (0 until ReplayDirectorTrack.MAX_KEYFRAMES).map { idx ->
            val z = (0.5 + (idx % 100) * 0.15).coerceIn(DirectorKeyframe.MIN_ZOOM, DirectorKeyframe.MAX_ZOOM)
            DirectorKeyframe(idx * 10L, "main", idx * 4.0, (idx % 200) * 3.0, z, DirectorTransitionMode.SPLINE)
        }
        val tenKTrack = ReplayDirectorTrack(keyframes = tenKFrames)
        assertEquals(0, tenKTrack.splinePlanBuildCountForTest)
        for (probeIdx in 1..2_000) {
            val stepPos = (probeIdx * 49.37) % ((ReplayDirectorTrack.MAX_KEYFRAMES - 1) * 10.0)
            val pose = assertNotNull(tenKTrack.evaluate(stepPos))
            assertTrue(pose.x.isFinite() && pose.y.isFinite() && pose.zoom in DirectorKeyframe.MIN_ZOOM..DirectorKeyframe.MAX_ZOOM)
        }
        assertEquals(1, tenKTrack.splinePlanBuildCountForTest, "10,000-frame spline plan must be compiled once and reused across playback")
    }

    @Test
    fun unresolvedRenameAndFallbackLockDoubleFailureFreezeAutoEvictionAcrossTwentyStores() {
        val scene = buildScene()
        val tape = recordTape(scene, steps = 15L, seed = 41404L)
        val autoTargetStem = "1700000000000-12345678-1234-1234-1234-123456789abc"

        // 1) Locked older replay renamed to an auto-pool filename; RENAME_COMMIT_LOCKS + RENAME_ROLLBACK_MAIN both fail!
        val renameDir = tempDir.resolve("case-b04-r4-rename/diagnostics")
        val renameArchive = ReplayArchive(renameDir)
        val precious = renameArchive.rename(renameArchive.storeDirect(tape), "OldLockedMatch")
        val preciousBytes = Files.readAllBytes(precious)
        renameArchive.setLocked(precious, true)
        renameArchive.transactionStepHookForTest = { step ->
            if (step == "RENAME_COMMIT_LOCKS") {
                throw IOException("Injected rename commit locks failure")
            }
            if (step == "RENAME_ROLLBACK_MAIN") {
                throw IOException("Injected rename rollback main failure")
            }
        }
        assertFailsWith<IOException> {
            renameArchive.rename(precious, autoTargetStem)
        }
        renameArchive.transactionStepHookForTest = null

        val survivingAtAutoName = renameArchive.root.resolve("$autoTargetStem.rwrereplay")
        assertTrue(Files.isRegularFile(survivingAtAutoName), "Sole surviving main replay must remain at target auto name")
        assertContentEquals(preciousBytes, Files.readAllBytes(survivingAtAutoName))
        Files.setLastModifiedTime(survivingAtAutoName, java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L))

        // Reopen a fresh ReplayArchive instance: pending/recovery barrier must freeze auto-pool eviction across 21+ stores!
        val reopenedRename = ReplayArchive(renameDir)
        assertTrue(reopenedRename.isLockMetadataCorrupted, "Reopened archive must flag unresolved rename recovery state")
        assertTrue(reopenedRename.isUserPreserved(survivingAtAutoName), "Frozen archive must preserve surviving renamed replay")
        assertFailsWith<IllegalStateException> {
            reopenedRename.setLocked(survivingAtAutoName, false)
        }
        repeat(21) { idx ->
            val newer = reopenedRename.storeDirect(recordTape(scene, steps = 10L, seed = 50_000L + idx))
            Files.setLastModifiedTime(newer, java.nio.file.attribute.FileTime.fromMillis(1_800_000_000_000L + idx * 1000L))
        }
        assertTrue(
            Files.isRegularFile(survivingAtAutoName),
            "Auto eviction must remain frozen across 21 new stores so surviving renamed replay is never deleted",
        )
        assertContentEquals(preciousBytes, Files.readAllBytes(survivingAtAutoName))

        // 2) Fallback non-atomic publish of replay-locks.json fails after moving old lock table AND restore also fails!
        val lockDir = tempDir.resolve("case-b04-r4-locks/diagnostics")
        val lockArchive = ReplayArchive(lockDir)
        val lockedAuto = lockArchive.storeDirect(tape)
        val lockedAutoBytes = Files.readAllBytes(lockedAuto)
        Files.setLastModifiedTime(lockedAuto, java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L))
        lockArchive.setLocked(lockedAuto, true)
        val second = lockArchive.storeDirect(recordTape(scene, steps = 12L, seed = 41405L))
        lockArchive.forceNonAtomicMoveForTest = true
        lockArchive.transactionStepHookForTest = { step ->
            if (step == "PUBLISH_COMMIT_TARGET") {
                throw IOException("Injected lock publish commit failure")
            }
            if (step == "PUBLISH_RESTORE_EXISTING") {
                throw IOException("Injected lock restore failure")
            }
        }
        assertFailsWith<IOException> {
            lockArchive.setLocked(second, true)
        }
        lockArchive.transactionStepHookForTest = null
        lockArchive.forceNonAtomicMoveForTest = false

        val reopenedLocks = ReplayArchive(lockDir)
        assertTrue(
            reopenedLocks.isLockMetadataCorrupted,
            "Dangling lock-table backup + pending marker must NOT be treated as a healthy empty lock table",
        )
        repeat(21) { idx ->
            val newer = reopenedLocks.storeDirect(recordTape(scene, steps = 10L, seed = 60_000L + idx))
            Files.setLastModifiedTime(newer, java.nio.file.attribute.FileTime.fromMillis(1_800_000_000_000L + idx * 1000L))
        }
        assertTrue(
            Files.isRegularFile(lockedAuto),
            "Locked auto replay must survive 21 new stores when lock-table publish suffered double failure",
        )
        assertContentEquals(lockedAutoBytes, Files.readAllBytes(lockedAuto))
    }

    @Test
    fun sidecarEnforcesSaveResumedFirstSeekStepLowerBoundAndStrictLongFormatVersion() {
        val scene = buildScene()
        // Build a genuine save-resumed ReplayTape whose first playable anchor is step 600 (lastStep = 630)!
        val resumedTape = com.rustedwarfare.reforge.core.sim.OfflineSandboxHost(scene).use { host ->
            for (s in 0L..600L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
            }
            val rec = ReplayRecorder(
                host,
                ReplayIdentity(com.rustedwarfare.reforge.client.ReforgeVersion.DISPLAY_VERSION, "b".repeat(64), "pack"),
                interval = 14_400,
            )
            for (s in 601L..630L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }
        assertEquals(600L, resumedTape.firstSeekStep, "Save-resumed tape must start playback at first anchor step 600")
        assertEquals(630L, resumedTape.lastStep)

        val diagDir = tempDir.resolve("case-b12-r4/diagnostics")
        val archive = ReplayArchive(diagDir)
        val replayFile = archive.rename(archive.storeDirect(resumedTape), "Resumed600")
        val origReplayBytes = Files.readAllBytes(replayFile)
        val validSidecar = ReplayDirectorTrack(
            keyframes = listOf(
                DirectorKeyframe(600L, "main", 120.0, 140.0, 1.2),
                DirectorKeyframe(620L, "main", 180.0, 160.0, 1.5),
            ),
        ).withReplayBinding(resumedTape)
        val sidecarFile = ReplayDirectorTrack.saveSidecar(replayFile, validSidecar)
        val origSidecarBytes = Files.readAllBytes(sidecarFile)
        val fp = ReplayDirectorTrack.pairingFingerprint(resumedTape)

        // 1) Keyframes below firstSeekStep (0 and 599) must be rejected by ReplayArchive & ManagedFileImport without touching original files!
        for (badStep in listOf(0L, 599L)) {
            val badJson = """
                {
                  "formatVersion": 1,
                  "replayFingerprint": "$fp",
                  "mapContentHash": "${resumedTape.terrainHash}",
                  "replayLastStep": 630,
                  "keyframes": [
                    {"stepIndex": $badStep, "worldId": "main", "x": 100.0, "y": 100.0, "zoom": 1.0, "transitionMode": "spline"}
                  ]
                }
            """.trimIndent()
            assertFailsWith<IllegalArgumentException>("Step $badStep < firstSeekStep 600 must be rejected by archive") {
                archive.importCamSidecar(replayFile, badJson)
            }
            assertFailsWith<IllegalArgumentException>("Step $badStep < firstSeekStep 600 must be rejected by ManagedFileImport") {
                ManagedFileImport(diagDir.parent, null, { error("unused") }).receive(
                    BootstrapScreen.ExternalDocument("Resumed600.cam.json", { badJson.byteInputStream(Charsets.UTF_8) }),
                )
            }
            assertContentEquals(origSidecarBytes, Files.readAllBytes(sidecarFile))
            assertContentEquals(origReplayBytes, Files.readAllBytes(replayFile))
        }

        // 2) Format version 4294967297 (2^32 + 1) must NOT narrow to Int 1!
        val wideVerJson = """
            {
              "formatVersion": 4294967297,
              "replayFingerprint": "$fp",
              "mapContentHash": "${resumedTape.terrainHash}",
              "replayLastStep": 630,
              "keyframes": [
                {"stepIndex": 600, "worldId": "main", "x": 100.0, "y": 100.0, "zoom": 1.0, "transitionMode": "spline"}
              ]
            }
        """.trimIndent()
        assertFailsWith<IllegalArgumentException>("formatVersion 2^32+1 must be rejected without Int narrowing") {
            ReplayDirectorTrack.decodeJson(wideVerJson)
        }
        assertFailsWith<IllegalArgumentException>("archive import must reject formatVersion 2^32+1") {
            archive.importCamSidecar(replayFile, wideVerJson)
        }
        assertContentEquals(origSidecarBytes, Files.readAllBytes(sidecarFile))
        assertContentEquals(origReplayBytes, Files.readAllBytes(replayFile))

        // 3) Activating ReplayDirectorController on valid firstSeekStep=600 sidecar allows editing & deleting step 600,
        //    while activating with an out-of-range step 0 sidecar on disk enters overwrite-protected mode!
        val controller = ReplayDirectorController()
        controller.bindForReplay(
            replayFile = replayFile,
            replayHeader = resumedTape.header,
            validWorldIds = setOf("main"),
            firstSeekStep = resumedTape.firstSeekStep,
        )
        assertFalse(controller.isSidecarOverwriteProtected)
        assertEquals(2, controller.track.keyframes.size)
        SandboxSession(scene, playback = ReplayDriver(resumedTape, scene.map, scene.unitDefinitions, targetStep = 600L)).use { session ->
            assertTrue(controller.setTransitionModeAtCurrent(session, DirectorTransitionMode.HOLD))
            assertEquals(DirectorTransitionMode.HOLD, assertNotNull(controller.track.keyframeAt(600L)).transitionMode)
            assertTrue(controller.deleteKeyframeAtCurrent(session))
            assertNull(controller.track.keyframeAt(600L))
            assertEquals(1, controller.track.keyframes.size)
        }

        val badOnDiskJson = """
            {
              "formatVersion": 1,
              "replayFingerprint": "$fp",
              "mapContentHash": "${resumedTape.terrainHash}",
              "replayLastStep": 630,
              "keyframes": [
                {"stepIndex": 0, "worldId": "main", "x": 100.0, "y": 100.0, "zoom": 1.0, "transitionMode": "spline"}
              ]
            }
        """.trimIndent()
        val badOnDiskBytes = badOnDiskJson.toByteArray(Charsets.UTF_8)
        Files.write(sidecarFile, badOnDiskBytes)
        val protectedController = ReplayDirectorController()
        protectedController.bindForReplay(
            replayFile = replayFile,
            replayHeader = resumedTape.header,
            validWorldIds = setOf("main"),
            firstSeekStep = resumedTape.firstSeekStep,
        )
        assertTrue(protectedController.isSidecarOverwriteProtected, "On-disk step 0 sidecar for firstSeekStep=600 replay must enter protected mode")
        assertContentEquals(badOnDiskBytes, Files.readAllBytes(sidecarFile))
    }

    @Test
    fun sameBatchMultiEvictionHaltsOnUnresolvedRecoveryAndProtectsSurvivingSidecars() {
        val scene = buildScene()
        val tape = recordTape(scene, steps = 20L, seed = 41501L)

        // 1) 21 -> 22 auto-pool stores: match 21 eviction fails cleanly and rolls back (leaving 21 replays);
        //    match 22 sees TWO eviction candidates [r1, r0]. Injecting EVICT_STAGE_SUMMARY + EVICT_ROLLBACK_MAIN
        //    on the first candidate (r1) writes unresolved recovery state and MUST immediately halt before evicting r0!
        val evictDir = tempDir.resolve("case-b04-r5-batch-evict/diagnostics")
        val evictArchive = ReplayArchive(evictDir)
        val initial = (0 until 20).map { idx ->
            val f = evictArchive.store(com.rustedwarfare.reforge.client.diagnostics.LiveHotspotProfiler(), recordTape(scene, steps = 10L, seed = 70_000L + idx))!!
            Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L + idx * 1000L))
            f
        }
        val r0 = initial[0]
        val r1 = initial[1]
        val r0MainBytes = Files.readAllBytes(r0)
        val r0SumBytes = Files.readAllBytes(evictArchive.summary(r0))

        // Match 21: temporary summary failure rolls back r0 cleanly -> 21 replays on disk, archive still healthy
        evictArchive.transactionStepHookForTest = { step ->
            if (step == "EVICT_STAGE_SUMMARY") {
                throw IOException("Injected temporary summary lock on match 21")
            }
        }
        val r20 = evictArchive.store(com.rustedwarfare.reforge.client.diagnostics.LiveHotspotProfiler(), recordTape(scene, steps = 10L, seed = 70_020L))!!
        Files.setLastModifiedTime(r20, java.nio.file.attribute.FileTime.fromMillis(1_700_000_020_000L))
        evictArchive.transactionStepHookForTest = null
        assertFalse(evictArchive.isLockMetadataCorrupted, "Cleanly rolled-back eviction on match 21 must keep archive healthy")
        assertTrue(Files.isRegularFile(r0) && Files.isRegularFile(r1))

        // Match 22: two candidates [r1 (1700000001s), r0 (1700000000s)] enter the eviction loop;
        // double-fail only the first candidate (r1), and verify r0 + r0 summary are untouched!
        var stageSumHits = 0
        evictArchive.transactionStepHookForTest = { step ->
            if (step == "EVICT_STAGE_SUMMARY" && stageSumHits == 0) {
                stageSumHits++
                throw IOException("Injected first-candidate summary failure on match 22")
            }
            if (step == "EVICT_ROLLBACK_MAIN") {
                throw IOException("Injected first-candidate rollback main failure on match 22")
            }
        }
        val r21 = evictArchive.store(com.rustedwarfare.reforge.client.diagnostics.LiveHotspotProfiler(), recordTape(scene, steps = 10L, seed = 70_021L))!!
        Files.setLastModifiedTime(r21, java.nio.file.attribute.FileTime.fromMillis(1_700_000_021_000L))
        evictArchive.transactionStepHookForTest = null

        assertTrue(evictArchive.isLockMetadataCorrupted, "Double-failed first eviction must immediately flag unresolved recovery")
        assertTrue(Files.isRegularFile(r0), "Second eviction candidate r0 must NOT be evicted after first candidate left unresolved recovery")
        assertTrue(Files.isRegularFile(evictArchive.summary(r0)), "Second eviction candidate r0 summary must remain intact")
        assertContentEquals(r0MainBytes, Files.readAllBytes(r0))
        assertContentEquals(r0SumBytes, Files.readAllBytes(evictArchive.summary(r0)))

        // 2) Rename replay A (with valid .cam.json) -> B hits triple failure (RENAME_COMMIT_LOCKS + RENAME_ROLLBACK_CAM + RENAME_ROLLBACK_MAIN):
        //    B.rwrereplay and B.cam.json are sole surviving copies in recovery manifest; sidecar import, saveSidecar,
        //    controller edit, empty-track deletion, and confirmResetProtectedSidecar must ALL preserve B.cam.json bytes!
        val camDir = tempDir.resolve("case-b04-r5-sidecar/diagnostics")
        val camArchive = ReplayArchive(camDir)
        val fileA = camArchive.rename(camArchive.storeDirect(tape), "MatchAlpha")
        val origTrack = ReplayDirectorTrack(
            keyframes = listOf(DirectorKeyframe(0L, "main", 110.0, 130.0, 1.25)),
        ).withReplayBinding(tape)
        ReplayDirectorTrack.saveSidecar(fileA, origTrack)

        camArchive.transactionStepHookForTest = { step ->
            if (step == "RENAME_COMMIT_LOCKS" || step == "RENAME_ROLLBACK_CAM" || step == "RENAME_ROLLBACK_MAIN") {
                throw IOException("Injected rename triple failure at $step")
            }
        }
        assertFailsWith<IOException> {
            camArchive.rename(fileA, "MatchBravo")
        }
        camArchive.transactionStepHookForTest = null

        val survivingMain = camArchive.root.resolve("MatchBravo.rwrereplay")
        val survivingCam = camArchive.root.resolve("MatchBravo.cam.json")
        assertTrue(Files.isRegularFile(survivingMain) && Files.isRegularFile(survivingCam))
        val survivingMainBytes = Files.readAllBytes(survivingMain)
        val survivingCamBytes = Files.readAllBytes(survivingCam)

        val altValidTrack = ReplayDirectorTrack(
            keyframes = listOf(DirectorKeyframe(10L, "main", 260.0, 280.0, 1.6)),
        ).withReplayBinding(tape)
        val altValidJson = altValidTrack.encodeJson()

        assertFailsWith<IllegalStateException>("Direct archive sidecar import must freeze while recovery is unresolved") {
            camArchive.importCamSidecar(survivingMain, altValidJson)
        }
        assertFailsWith<IllegalStateException>("ManagedFileImport sidecar replacement must freeze while recovery is unresolved") {
            ManagedFileImport(camDir.parent, null, { error("unused") }).receive(
                BootstrapScreen.ExternalDocument("MatchBravo.cam.json", { altValidJson.byteInputStream(Charsets.UTF_8) }),
            )
        }
        assertFailsWith<IllegalStateException>("Direct saveSidecar overwrite must freeze while recovery is unresolved") {
            ReplayDirectorTrack.saveSidecar(survivingMain, altValidTrack)
        }
        assertFailsWith<IllegalStateException>("Direct saveSidecar empty-track deletion must freeze while recovery is unresolved") {
            ReplayDirectorTrack.saveSidecar(survivingMain, ReplayDirectorTrack.EMPTY)
        }
        assertContentEquals(survivingCamBytes, Files.readAllBytes(survivingCam))
        assertContentEquals(survivingMainBytes, Files.readAllBytes(survivingMain))

        val director = ReplayDirectorController()
        director.bindForReplay(
            replayFile = survivingMain,
            replayHeader = tape.header,
            validWorldIds = setOf("main"),
            firstSeekStep = tape.firstSeekStep,
        )
        assertTrue(director.isSidecarOverwriteProtected, "Director bound to unresolved-recovery archive must activate overwrite protection")
        assertEquals(1, director.track.keyframes.size, "Surviving valid sidecar keyframes must still load for playback")
        SandboxSession(scene, playback = ReplayDriver(tape, scene.map, scene.unitDefinitions, targetStep = 0L)).use { session ->
            assertTrue(director.setTransitionModeAtCurrent(session, DirectorTransitionMode.CUT))
            assertTrue(Files.isRegularFile(ReplayDirectorController.draftSidecarPath(survivingMain)), "Edits must divert to .cam.json.draft")
            assertContentEquals(survivingCamBytes, Files.readAllBytes(survivingCam))

            director.confirmResetProtectedSidecar()
            assertTrue(director.isSidecarOverwriteProtected, "confirmResetProtectedSidecar must not bypass unresolved archive recovery")
            assertContentEquals(survivingCamBytes, Files.readAllBytes(survivingCam))

            assertTrue(director.deleteKeyframeAtCurrent(session))
            assertTrue(director.track.isEmpty)
            director.confirmResetProtectedSidecar()
            assertTrue(Files.isRegularFile(survivingCam), "Deleting last keyframe must NEVER delete recovery-referenced .cam.json")
            assertContentEquals(survivingCamBytes, Files.readAllBytes(survivingCam))
            assertContentEquals(survivingMainBytes, Files.readAllBytes(survivingMain))
        }

        // Also verify import-<uuid> sub-slot replay sidecars inside the same frozen archive root are protected!
        val importedSlotDir = Files.createDirectories(camArchive.root.resolve("import-slot1"))
        val importedMain = importedSlotDir.resolve("ImportedMatch.rwrereplay")
        Files.write(importedMain, survivingMainBytes)
        val importedCam = ReplayArchive.sidecarCamPath(importedMain)
        Files.write(importedCam, survivingCamBytes)
        assertFailsWith<IllegalStateException>("Imported-slot sidecar must also refuse overwrite while parent archive recovery is unresolved") {
            ReplayDirectorTrack.saveSidecar(importedMain, altValidTrack)
        }
        assertContentEquals(survivingCamBytes, Files.readAllBytes(importedCam))
    }
}
