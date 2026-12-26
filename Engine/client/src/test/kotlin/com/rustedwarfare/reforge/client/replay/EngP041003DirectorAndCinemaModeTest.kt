package com.rustedwarfare.reforge.client.replay

import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.hud.HudCinemaRestoreCorner
import com.rustedwarfare.reforge.client.hud.HudScreenTextOverlay
import com.rustedwarfare.reforge.client.hud.RichTextRenderer
import com.rustedwarfare.reforge.client.input.SandboxInput
import com.rustedwarfare.reforge.client.render.MapArea
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.sim.OfflineSandboxHost
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import com.rustedwarfare.reforge.core.sim.text.ScreenTextAnchor
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.test.*

class EngP041003DirectorAndCinemaModeTest {
    @TempDir lateinit var tempDir: Path

    private fun sha256(file: Path): String =
        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)).joinToString("") { "%02x".format(it) }

    private fun sha256Text(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    @Test
    fun centripetalCatmullRomEliminatesShortToLongOvershootAndLogZoomInterpolatesSmoothly() {
        // Classic overshoot stress test: tightly spaced keyframes (0, 10) at x=100,104 followed by a long pan to x=1100!
        // Uniform Catmull-Rom produces severe backward swing (< 100); Centripetal (alpha=0.5) remains well-bounded.
        val track = ReplayDirectorTrack(
            keyframes = listOf(
                DirectorKeyframe(0L, "surface", 100.0, 200.0, 1.0, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(60L, "surface", 104.0, 200.0, 1.0, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(180L, "surface", 1100.0, 200.0, 2.0, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(300L, "surface", 1200.0, 400.0, 2.5, DirectorTransitionMode.SPLINE),
            ),
        )
        // Inspect the tight segment [0..60]: centripetal spline must not wildly overshoot backward or forward
        var prevX = 100.0
        for (step in 1..59) {
            val pose = assertNotNull(track.evaluate(step.toDouble()))
            assertEquals("surface", pose.worldId)
            assertTrue(pose.x in 95.0..115.0, "Tight segment step=$step x=${pose.x} must stay tightly bounded (no uniform-spline blowup)")
            assertTrue(pose.zoom in 0.95..1.10)
            prevX = pose.x
        }
        // Inspect the long pan [60..180]: monotonic progression with smooth logarithmic zoom!
        var lastX = 104.0
        var lastZoom = 1.0
        for (step in 61..179) {
            val pose = assertNotNull(track.evaluate(step.toDouble()))
            assertTrue(pose.x >= lastX - 1e-6, "Long pan step=$step must remain monotonic (${pose.x} vs $lastX)")
            assertTrue(pose.x in 104.0..1100.0 + 1e-6)
            assertTrue(pose.zoom >= lastZoom - 1e-6, "Log-zoom must increase smoothly from 1.0 to 2.0")
            lastX = pose.x
            lastZoom = pose.zoom
        }
        // Two-point isolated spline segment checks exact ln(zoom) midpoint = sqrt(z1 * z2)!
        val twoPoint = ReplayDirectorTrack(
            keyframes = listOf(
                DirectorKeyframe(0L, "surface", 0.0, 0.0, 0.5, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(100L, "surface", 500.0, 200.0, 2.0, DirectorTransitionMode.SPLINE),
            ),
        )
        val mid = assertNotNull(twoPoint.evaluate(50.0))
        assertTrue(abs(mid.x - 250.0) < 1e-6)
        assertTrue(abs(mid.y - 100.0) < 1e-6)
        val expectedMidZoom = exp(0.5 * (ln(0.5) + ln(2.0))) // geometric mean = 1.0
        assertTrue(abs(mid.zoom - expectedMidZoom) < 1e-6, "Midpoint ln(zoom) should equal geometric mean 1.0, got ${mid.zoom}")
        assertTrue(prevX > 0.0)
    }

    @Test
    fun holdCutAndCrossWorldTransitionsBehaveDeterministically() {
        val track = ReplayDirectorTrack(
            keyframes = listOf(
                DirectorKeyframe(0L, "surface", 100.0, 100.0, 1.0, DirectorTransitionMode.HOLD),
                DirectorKeyframe(100L, "surface", 400.0, 400.0, 1.5, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(200L, "bunker", 80.0, 90.0, 1.2, DirectorTransitionMode.SPLINE), // Cross-world -> forced CUT!
                DirectorKeyframe(300L, "bunker", 280.0, 190.0, 1.8, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(400L, "bunker", 900.0, 900.0, 0.8, DirectorTransitionMode.CUT),
            ),
        )
        // [0..99] HOLD stays 100% stationary at (100, 100, 1.0)
        for (s in listOf(0, 25, 50, 99)) {
            val p = assertNotNull(track.evaluate(s.toDouble()))
            assertEquals("surface", p.worldId)
            assertEquals(100.0, p.x, 1e-9)
            assertEquals(100.0, p.y, 1e-9)
            assertEquals(1.0, p.zoom, 1e-9)
        }
        // [100..199] before cross-world keyframe @200 -> forced cut means no cross-world interpolation before step 200
        val beforeCross = assertNotNull(track.evaluate(150.0))
        assertEquals("surface", beforeCross.worldId)
        assertEquals(400.0, beforeCross.x, 1e-9)
        // At step 200 -> hard cut to bunker!
        val atCross = assertNotNull(track.evaluate(200.0))
        assertEquals("bunker", atCross.worldId)
        assertTrue(atCross.hardCut)
        assertEquals(80.0, atCross.x, 1e-9)
        // [200..300] restarts a fresh smooth spline inside bunker!
        val midBunker = assertNotNull(track.evaluate(250.0))
        assertEquals("bunker", midBunker.worldId)
        assertFalse(midBunker.hardCut)
        assertTrue(midBunker.x in 150.0..210.0)
        // [300..399] before explicit CUT @400 stays on step 300 pose; @400 hard-cuts to (900, 900, 0.8)
        val beforeCut = assertNotNull(track.evaluate(350.0))
        assertEquals(280.0, beforeCut.x, 1e-9)
        val atCut = assertNotNull(track.evaluate(400.0))
        assertTrue(atCut.hardCut)
        assertEquals(900.0, atCut.x, 1e-9)
        assertEquals(0.8, atCut.zoom, 1e-9)
    }

    @Test
    fun sidecarPersistenceExportAndManagedImportLeaveReplayBinarySha256Untouched() {
        val loaded = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        val scene = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(loaded.units))
            .copy(unitDefinitions = loaded.units)
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, sha256Text(loaded.id), "scene:cross-sea-3v3")
        val tape = OfflineSandboxHost(scene).use { host ->
            val rec = ReplayRecorder(host, id, interval = 14_400, seed = 11L)
            for (s in 0L..125L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }
        val archive = ReplayArchive(tempDir.resolve("diagnostics"))
        val stored = archive.storeDirect(tape)
        val renamed = archive.rename(stored, "Director Match")
        val initialSize = Files.size(renamed)
        val initialSha = sha256(renamed)

        // Repeatedly upsert, update transition mode, save, and delete keyframes -> .rwrereplay SHA-256 NEVER changes!
        var track = ReplayDirectorTrack()
            .upsert(DirectorKeyframe(0L, "main", 200.0, 200.0, 1.0, DirectorTransitionMode.SPLINE))
            .upsert(DirectorKeyframe(120L, "main", 600.0, 350.0, 1.4, DirectorTransitionMode.CUT))
            .withReplayBinding(tape.header)
        val camFile = ReplayDirectorTrack.saveSidecar(renamed, track)
        assertTrue(Files.isRegularFile(camFile))
        assertEquals(track, ReplayDirectorTrack.loadSidecar(renamed))
        assertTrue(archive.hasCamSidecar(renamed))
        assertTrue(archive.isUserPreserved(renamed))

        track = track.setModeAtStep(120L, DirectorTransitionMode.HOLD)
        ReplayDirectorTrack.saveSidecar(renamed, track)
        assertEquals(DirectorTransitionMode.HOLD, ReplayDirectorTrack.loadSidecar(renamed).keyframeAt(120L)?.transitionMode)

        // Export .cam.json sidecar independently and re-import via ManagedFileImport paired by basename!
        val exportedCam = assertNotNull(archive.exportCamSidecar(renamed))
        assertEquals("Director Match.cam.json", exportedCam.fileName.toString())
        Files.deleteIfExists(camFile)
        assertFalse(archive.hasCamSidecar(renamed))
        val imported = ManagedFileImport(tempDir, null, ::readManagedResources).receive(
            BootstrapScreen.ExternalDocument(exportedCam.fileName.toString(), { Files.newInputStream(exportedCam) }),
        )
        assertEquals(ManagedKind.REPLAY, imported.kind)
        assertTrue(archive.hasCamSidecar(renamed))
        assertEquals(track, ReplayDirectorTrack.loadSidecar(renamed))

        // Delete all keyframes -> removes empty sidecar; replay binary STILL bit-identical!
        ReplayDirectorTrack.saveSidecar(renamed, ReplayDirectorTrack.EMPTY)
        assertFalse(Files.exists(camFile))
        assertEquals(initialSize, Files.size(renamed), ".rwrereplay byte length must never change")
        assertEquals(initialSha, sha256(renamed), ".rwrereplay SHA-256 must remain 100% invariant")
    }

    @Test
    fun cinemaAndDirectorFollowAreOrthogonalManualTakeoverPreservesKeyframesAndStubRetired() {
        val ctrl = ReplayDirectorController()
        val track = ReplayDirectorTrack(
            keyframes = listOf(
                DirectorKeyframe(0L, "main", 100.0, 100.0, 1.0, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(200L, "main", 500.0, 300.0, 1.5, DirectorTransitionMode.SPLINE),
            ),
        )
        ctrl.installTrackForTest(track, enableFollow = true)
        assertTrue(ctrl.followEnabled)
        assertFalse(ctrl.cinemaModeEnabled)
        assertFalse(ctrl.cinemaHideMapText, "Cinema mode must preserve map Text Display by default")

        // All 4 combinations of (followEnabled, cinemaModeEnabled) work independently!
        assertTrue(ctrl.toggleCinemaMode())
        assertTrue(ctrl.followEnabled && ctrl.cinemaModeEnabled)
        assertFalse(ctrl.toggleFollow())
        assertTrue(!ctrl.followEnabled && ctrl.cinemaModeEnabled)
        assertTrue(ctrl.toggleCinemaHideMapText())
        assertTrue(ctrl.cinemaHideMapText)
        assertFalse(ctrl.toggleCinemaMode())
        assertTrue(!ctrl.followEnabled && !ctrl.cinemaModeEnabled)
        assertTrue(ctrl.toggleFollow())
        assertTrue(ctrl.followEnabled && !ctrl.cinemaModeEnabled)

        // Manual camera takeover turns off followEnabled WITHOUT losing any stored keyframes!
        assertTrue(ctrl.onManualCameraTakeover())
        assertFalse(ctrl.followEnabled)
        assertEquals(2, ctrl.track.keyframes.size, "Manual takeover must never delete keyframes")

        // Cinema restore corner stays hidden until revealed and restores HUD cleanly
        var restored = false
        val corner = HudCinemaRestoreCorner(
            skin = Skin(),
            fontsProvider = { null },
            fallbackFontProvider = { error("headless") },
            onRestoreHud = { restored = true },
        )
        corner.update(true, 1280f, 720f, DisplaySafeInsets.ZERO, UiLanguage.ZH)
        assertTrue(corner.isVisible)
        assertFalse(corner.isPillRevealed, "Restore pill must draw zero pixels until hovered/touched")
        corner.setForceRevealedForTest(true)
        assertTrue(corner.isPillRevealed)
        corner.update(false, 1280f, 720f, DisplaySafeInsets.ZERO, UiLanguage.ZH)
        assertFalse(corner.isVisible)
        assertFalse(restored)

        // Verify ENG-P041-001 onToggleDirectorOrCinema FRONTIER-STUB is retired from HudReplayControlBar
        val barSource = listOf(
            Path.of("src/main/kotlin/com/rustedwarfare/reforge/client/replay/HudReplayControlBar.kt"),
            Path.of("client/src/main/kotlin/com/rustedwarfare/reforge/client/replay/HudReplayControlBar.kt"),
            Path.of("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/replay/HudReplayControlBar.kt"),
        ).first { Files.isRegularFile(it) }
        val text = String(Files.readAllBytes(barSource), Charsets.UTF_8)
        assertFalse(text.contains("replaced by ENG-P041-003"), "ENG-P041-001 director/cinema frontier stub must be retired")
    }

    @Test
    fun mouseWheelZoomTakesOverDirectorFollowPreservingKeyframesAndCinemaMode() {
        val ctrl = ReplayDirectorController()
        ctrl.installTrackForTest(
            ReplayDirectorTrack(
                keyframes = listOf(
                    DirectorKeyframe(0L, "main", 200.0, 200.0, 1.0, DirectorTransitionMode.SPLINE),
                    DirectorKeyframe(200L, "main", 700.0, 400.0, 1.5, DirectorTransitionMode.SPLINE),
                ),
            ),
            enableFollow = true,
        )
        ctrl.toggleCinemaMode()
        assertTrue(ctrl.followEnabled && ctrl.cinemaModeEnabled)

        val projection = MapProjection(2000.0, 2000.0, MapArea(0.0, 0.0, 1280.0, 720.0))
        val takeoverReasons = mutableListOf<String>()
        val input = SandboxInput(
            session = { null },
            projection = { projection },
            uiPoint = { x, y -> Position(x.toDouble(), y.toDouble()) },
            active = { true },
            editing = { false },
            pressed = { false },
            cameraTakeover = { reason ->
                takeoverReasons += reason
                ctrl.onManualCameraTakeover()
            },
            smoothZoomEnabled = false,
        )

        // Direct battlefield mouse-wheel zoom must invoke cameraTakeover("zoom") and disengage follow
        assertTrue(input.scrolled(0f, -1f))
        assertEquals(listOf("zoom"), takeoverReasons)
        assertFalse(ctrl.followEnabled, "Mouse wheel zoom must disengage director follow")
        assertTrue(ctrl.cinemaModeEnabled, "Mouse wheel zoom must NOT exit cinema mode")
        assertEquals(2, ctrl.track.keyframes.size, "Mouse wheel takeover must preserve all keyframes")

        // Center-scroll path also triggers takeover cleanly
        assertTrue(ctrl.toggleFollow())
        assertTrue(input.scrollMainBattlefieldCenter(-1f))
        assertEquals(listOf("zoom", "zoom"), takeoverReasons)
        assertFalse(ctrl.followEnabled)
    }

    @Test
    fun cutToSplineToSplineMaintainsC1TangentNaNSafeEmptyImportRejectedAndCinemaScreenTextCentered() {
        // 1) CUT -> SPLINE -> SPLINE keeps C1 continuity across the middle spline knot & rejects NaN/Inf
        val track = ReplayDirectorTrack(
            keyframes = listOf(
                DirectorKeyframe(0L, "main", 100.0, 100.0, 1.0, DirectorTransitionMode.CUT),
                DirectorKeyframe(100L, "main", 300.0, 260.0, 1.0, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(200L, "main", 500.0, 100.0, 1.0, DirectorTransitionMode.SPLINE),
            ),
        )
        assertNull(track.evaluate(Double.NaN))
        assertNull(track.evaluate(Double.POSITIVE_INFINITY))
        val eps = 1e-3
        val left = assertNotNull(track.evaluate(100.0 - eps))
        val mid = assertNotNull(track.evaluate(100.0))
        val right = assertNotNull(track.evaluate(100.0 + eps))
        val slopeLeftX = (mid.x - left.x) / eps
        val slopeRightX = (right.x - mid.x) / eps
        val slopeLeftY = (mid.y - left.y) / eps
        val slopeRightY = (right.y - mid.y) / eps
        assertTrue(abs(slopeLeftX - slopeRightX) < 0.05, "C1 tangent X mismatch: $slopeLeftX vs $slopeRightX")
        assertTrue(abs(slopeLeftY - slopeRightY) < 0.05, "C1 tangent Y mismatch: $slopeLeftY vs $slopeRightY")

        // 2) Importing an empty-keyframes .cam.json fails and never deletes an existing sidecar
        val loaded = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        val scene = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(loaded.units))
            .copy(unitDefinitions = loaded.units)
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, sha256Text(loaded.id), "scene:cross-sea-3v3")
        val tape = OfflineSandboxHost(scene).use { host ->
            val rec = ReplayRecorder(host, id, interval = 14_400, seed = 17L)
            for (s in 0L..5L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }
        val archive = ReplayArchive(tempDir.resolve("diag-empty-import"))
        val replayFile = archive.rename(archive.storeDirect(tape), "KeepExistingCam")
        val originalTrack = ReplayDirectorTrack()
            .upsert(DirectorKeyframe(0L, "main", 250.0, 250.0, 1.0, DirectorTransitionMode.SPLINE))
            .withReplayBinding(tape.header)
        ReplayDirectorTrack.saveSidecar(replayFile, originalTrack)
        val emptyCamBytes = ReplayDirectorTrack.EMPTY.encodeJson().toByteArray(Charsets.UTF_8)
        assertFailsWith<IllegalArgumentException> {
            ManagedFileImport(tempDir, null, ::readManagedResources).receive(
                BootstrapScreen.ExternalDocument("KeepExistingCam.cam.json", { emptyCamBytes.inputStream() }),
            )
        }
        assertEquals(originalTrack, ReplayDirectorTrack.loadSidecar(replayFile), "Rejected empty import must keep existing sidecar")

        // 3) Cinema full-width ScreenText layout centers TOP_CENTER at stageWidth / 2 (zero sidebar shift)
        val dummyLayout = RichTextRenderer.BlockLayout(emptyList(), 200f, 24f)
        val placedCinema = HudScreenTextOverlay.layoutItems(
            items = listOf(
                HudScreenTextOverlay.MeasuredItem(
                    key = "scr:banner",
                    anchor = ScreenTextAnchor.TOP_CENTER,
                    isObjective = false,
                    objectiveStatus = null,
                    accentRgb = null,
                    width = 200f,
                    height = 28f,
                    layout = dummyLayout,
                ),
            ),
            stageWidth = 1280f,
            stageHeight = 720f,
            safeInsets = DisplaySafeInsets.ZERO,
            isMultiWorld = false,
            activeBannerHeightOffset = 0f,
            fullWidthCinema = true,
        )
        assertEquals(1, placedCinema.size)
        val centerX = placedCinema.first().rect.x + placedCinema.first().rect.width * 0.5f
        assertEquals(640f, centerX, 1f, "Cinema mode TOP_CENTER text must be centered on full 1280px frame")
    }
}
