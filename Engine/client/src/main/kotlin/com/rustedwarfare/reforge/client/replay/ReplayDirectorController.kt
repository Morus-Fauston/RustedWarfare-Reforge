package com.rustedwarfare.reforge.client.replay

import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.sim.Position
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * Stateful client-side coordinator for `.cam.json` director camera tracks and orthogonal Cinema Mode
 * (`ENG-P041-003` / `ADR-031 §8`):
 * - "Director Follow" ([followEnabled]) and "Cinema Mode" ([cinemaModeEnabled]) are completely
 *   independent toggles that can be freely combined;
 * - Cinema Mode preserves map `Text Display` (`WorldText` + `ScreenText`) by default unless
 *   [cinemaHideMapText] is explicitly checked;
 * - Manual camera takeover disables [followEnabled] without losing a single stored keyframe.
 */
internal class ReplayDirectorController {
    var track: ReplayDirectorTrack = ReplayDirectorTrack.EMPTY
        private set
    var activeReplayFile: Path? = null
        private set
    var followEnabled: Boolean = false
        private set
    var drawerOpen: Boolean = false
        private set
    var cinemaModeEnabled: Boolean = false
        private set
    var cinemaHideMapText: Boolean = false
        private set
    var statusNotice: String? = null
        private set

    fun reset() {
        track = ReplayDirectorTrack.EMPTY
        activeReplayFile = null
        followEnabled = false
        drawerOpen = false
        cinemaModeEnabled = false
        cinemaHideMapText = false
        statusNotice = null
    }

    fun bindForReplay(replayFile: Path?, replayFingerprint: String?) {
        reset()
        activeReplayFile = replayFile
        track = if (replayFile != null) {
            runCatching { ReplayDirectorTrack.loadSidecar(replayFile) }
                .getOrElse { ReplayDirectorTrack(replayFingerprint = replayFingerprint) }
        } else {
            ReplayDirectorTrack(replayFingerprint = replayFingerprint)
        }
        followEnabled = !track.isEmpty
    }

    fun installTrackForTest(newTrack: ReplayDirectorTrack, enableFollow: Boolean = !newTrack.isEmpty) {
        track = newTrack
        followEnabled = enableFollow && !newTrack.isEmpty
    }

    fun toggleDrawer(): Boolean {
        drawerOpen = !drawerOpen
        statusNotice = null
        return drawerOpen
    }

    fun closeDrawer() {
        drawerOpen = false
    }

    fun toggleFollow(): Boolean {
        if (track.isEmpty) {
            followEnabled = false
            return false
        }
        followEnabled = !followEnabled
        statusNotice = null
        return followEnabled
    }

    fun setFollow(enabled: Boolean) {
        followEnabled = enabled && !track.isEmpty
    }

    fun onManualCameraTakeover(): Boolean {
        if (!followEnabled) return false
        followEnabled = false
        return true
    }

    fun toggleCinemaMode(): Boolean {
        cinemaModeEnabled = !cinemaModeEnabled
        return cinemaModeEnabled
    }

    fun setCinemaMode(enabled: Boolean) {
        cinemaModeEnabled = enabled
    }

    fun toggleCinemaHideMapText(): Boolean {
        cinemaHideMapText = !cinemaHideMapText
        return cinemaHideMapText
    }

    fun setCinemaHideMapText(hide: Boolean) {
        cinemaHideMapText = hide
    }

    fun recordCurrentKeyframe(session: SandboxSession, projection: MapProjection): DirectorKeyframe {
        val step = currentStepOf(session)
        val cam = projection.camera
        val existing = track.keyframeAt(step)
        val kf = DirectorKeyframe(
            stepIndex = step,
            worldId = session.activeWorldId,
            x = cam.center.x,
            y = cam.center.y,
            zoom = cam.zoom.coerceIn(DirectorKeyframe.MIN_ZOOM, DirectorKeyframe.MAX_ZOOM),
            transitionMode = existing?.transitionMode ?: DirectorTransitionMode.SPLINE,
        )
        track = track.upsert(kf)
        persistSidecarIfBound()
        statusNotice = null
        return kf
    }

    fun setTransitionModeAtCurrent(session: SandboxSession, mode: DirectorTransitionMode): Boolean {
        val step = currentStepOf(session)
        val next = track.setModeAtStep(step, mode)
        if (next === track) return false
        track = next
        persistSidecarIfBound()
        return true
    }

    fun deleteKeyframeAtCurrent(session: SandboxSession): Boolean {
        val step = currentStepOf(session)
        val next = track.removeAtStep(step)
        if (next === track) return false
        track = next
        if (track.isEmpty) followEnabled = false
        persistSidecarIfBound()
        return true
    }

    fun previousKeyframe(session: SandboxSession): DirectorKeyframe? =
        track.previousKeyframeBefore(currentStepOf(session))

    fun nextKeyframe(session: SandboxSession): DirectorKeyframe? =
        track.nextKeyframeAfter(currentStepOf(session))

    fun applyCameraIfFollowing(
        session: SandboxSession,
        projection: MapProjection,
        switchWorldForDirector: (String) -> Boolean,
    ): DirectorCameraPose? {
        if (!followEnabled || !session.isReplaySession || track.isEmpty) return null
        val stepPos = currentStepOf(session).toDouble()
        val pose = track.evaluate(stepPos) ?: return null
        if (session.isMultiWorld && pose.worldId != session.activeWorldId && pose.worldId in session.subWorldIds) {
            switchWorldForDirector(pose.worldId)
        }
        val clampedZoom = pose.zoom.coerceIn(projection.minZoom, projection.maxZoom)
        projection.restoreCamera(MapCamera(Position(pose.x, pose.y), clampedZoom))
        return pose
    }

    fun exportSidecar(archive: ReplayArchive): Path? {
        if (track.isEmpty) return null
        val file = activeReplayFile
        if (file != null) {
            persistSidecarIfBound()
            return archive.exportCamSidecar(file)
        }
        Files.createDirectories(archive.exportsDir)
        val dest = archive.exportsDir.resolve("director-camera${ReplayArchive.CAM_SIDECAR_SUFFIX}")
        val tmp = Files.createTempFile(archive.exportsDir, "cam-exp-", ".tmp")
        try {
            Files.write(tmp, track.encodeJson().toByteArray(Charsets.UTF_8))
            try {
                Files.move(tmp, dest, REPLACE_EXISTING, ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, dest, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
        return dest
    }

    fun setStatusNotice(text: String?) {
        statusNotice = text
    }

    private fun currentStepOf(session: SandboxSession): Long =
        (session.replayController?.displayStep ?: session.observation.stepIndex).coerceAtLeast(0L)

    private fun persistSidecarIfBound() {
        val file = activeReplayFile ?: return
        runCatching { ReplayDirectorTrack.saveSidecar(file, track) }
    }
}
