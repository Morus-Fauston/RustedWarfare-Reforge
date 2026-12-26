package com.rustedwarfare.reforge.client.replay

import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.replay.ReplayHeader
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * Stateful client-side coordinator for `.cam.json` director camera tracks and orthogonal Cinema Mode:
 * - "Director Follow" ([followEnabled]) and "Cinema Mode" ([cinemaModeEnabled]) are completely
 *   independent toggles that can be freely combined;
 * - Cinema Mode preserves map `Text Display` (`WorldText` + `ScreenText`) by default unless
 *   [cinemaHideMapText] is explicitly checked;
 * - Sidecar persistence enforces pre-write quota and surfaces unsaved state without ever hiding
 *   disk errors or exporting stale on-disk tracks.
 */
internal class ReplayDirectorController {
    var track: ReplayDirectorTrack = ReplayDirectorTrack.EMPTY
        private set
    var activeReplayFile: Path? = null
        private set
    private var boundHeader: ReplayHeader? = null
    private var boundValidWorlds: Set<String>? = null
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
    var hasUnsavedChanges: Boolean = false
        private set

    internal var sidecarWriter: (Path, ReplayDirectorTrack) -> Path = ReplayDirectorTrack::saveSidecar

    fun reset() {
        track = ReplayDirectorTrack.EMPTY
        activeReplayFile = null
        boundHeader = null
        boundValidWorlds = null
        followEnabled = false
        drawerOpen = false
        cinemaModeEnabled = false
        cinemaHideMapText = false
        statusNotice = null
        hasUnsavedChanges = false
    }

    fun bindForReplay(replayFile: Path?, replayFingerprint: String?) {
        reset()
        activeReplayFile = replayFile
        if (replayFile != null && ReplayArchive.existingSidecarCamPath(replayFile) != null) {
            val loaded = runCatching { ReplayDirectorTrack.loadSidecar(replayFile) }
            if (loaded.isSuccess) {
                track = loaded.getOrThrow()
            } else {
                track = ReplayDirectorTrack(replayFingerprint = replayFingerprint)
                hasUnsavedChanges = true
                statusNotice = UiStrings.get("director.unsavedError")
            }
        } else {
            track = ReplayDirectorTrack(replayFingerprint = replayFingerprint)
        }
        followEnabled = !track.isEmpty
    }

    fun bindForReplay(replayFile: Path?, replayHeader: ReplayHeader, validWorldIds: Set<String>? = null) {
        reset()
        activeReplayFile = replayFile
        boundHeader = replayHeader
        boundValidWorlds = validWorldIds
        val defaultEmpty = ReplayDirectorTrack(
            replayFingerprint = ReplayDirectorTrack.pairingFingerprint(replayHeader),
            mapContentHash = replayHeader.terrainHash,
            replayLastStep = replayHeader.lastStep,
        )
        if (replayFile != null && ReplayArchive.existingSidecarCamPath(replayFile) != null) {
            val loaded = runCatching {
                ReplayDirectorTrack.loadSidecar(replayFile).also {
                    it.validateAgainstReplay(replayFile, replayHeader, validWorldIds)
                }
            }
            if (loaded.isSuccess) {
                track = loaded.getOrThrow().withReplayBinding(replayHeader)
            } else {
                track = defaultEmpty
                hasUnsavedChanges = true
                statusNotice = UiStrings.get("director.unsavedError")
            }
        } else {
            track = defaultEmpty
        }
        followEnabled = !track.isEmpty
    }

    fun installTrackForTest(newTrack: ReplayDirectorTrack, enableFollow: Boolean = !newTrack.isEmpty) {
        track = newTrack
        followEnabled = enableFollow && !newTrack.isEmpty
        hasUnsavedChanges = false
    }

    fun toggleDrawer(): Boolean {
        drawerOpen = !drawerOpen
        if (!hasUnsavedChanges) statusNotice = null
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
        if (!hasUnsavedChanges) statusNotice = null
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
            x = ReplayDirectorTrack.safeCoord(cam.center.x),
            y = ReplayDirectorTrack.safeCoord(cam.center.y),
            zoom = cam.zoom.coerceIn(DirectorKeyframe.MIN_ZOOM, DirectorKeyframe.MAX_ZOOM),
            transitionMode = existing?.transitionMode ?: DirectorTransitionMode.SPLINE,
        )
        val updated = track.upsert(kf)
        track = boundHeader?.let(updated::withReplayBinding) ?: updated
        persistSidecarIfBound()
        return kf
    }

    fun setTransitionModeAtCurrent(session: SandboxSession, mode: DirectorTransitionMode): Boolean {
        val step = currentStepOf(session)
        val next = track.setModeAtStep(step, mode)
        if (next === track) return false
        track = boundHeader?.let(next::withReplayBinding) ?: next
        persistSidecarIfBound()
        return true
    }

    fun deleteKeyframeAtCurrent(session: SandboxSession): Boolean {
        val step = currentStepOf(session)
        val next = track.removeAtStep(step)
        if (next === track) return false
        track = boundHeader?.let(next::withReplayBinding) ?: next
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
        if (!pose.x.isFinite() || !pose.y.isFinite() || !pose.zoom.isFinite()) return null
        if (!pose.x.toFloat().isFinite() || !pose.y.toFloat().isFinite()) return null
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
            try {
                sidecarWriter(file, track)
                hasUnsavedChanges = false
                statusNotice = null
            } catch (failure: Exception) {
                hasUnsavedChanges = true
                statusNotice = UiStrings.get("director.unsavedError")
                throw failure
            }
            return archive.exportCamSidecar(file)
        }
        val encoded = track.encodeJson().toByteArray(Charsets.UTF_8)
        require(encoded.size in 1..ReplayDirectorTrack.MAX_SIDECAR_BYTES) {
            "Encoded .cam.json exceeds 4 MiB safety limit (${encoded.size} bytes)"
        }
        Files.createDirectories(archive.exportsDir)
        val dest = archive.exportsDir.resolve("director-camera${ReplayArchive.CAM_SIDECAR_SUFFIX}")
        val tmp = Files.createTempFile(archive.exportsDir, "cam-exp-", ".tmp")
        try {
            Files.write(tmp, encoded)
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
        val file = activeReplayFile ?: run {
            hasUnsavedChanges = false
            statusNotice = null
            return
        }
        try {
            sidecarWriter(file, track)
            hasUnsavedChanges = false
            statusNotice = null
        } catch (_: Exception) {
            hasUnsavedChanges = true
            statusNotice = UiStrings.get("director.unsavedError")
        }
    }
}
