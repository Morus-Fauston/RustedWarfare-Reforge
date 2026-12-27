package com.rustedwarfare.reforge.client.replay

import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.replay.ReplayHeader
import com.rustedwarfare.reforge.core.sim.replay.ReplayTape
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
 * - Corrupt or identity-mismatched on-disk `.cam.json` files enter [isSidecarOverwriteProtected]
 *   mode so subsequent keyframe edits save to a separate `.cam.json.draft` and export separately
 *   without silently overwriting the original sidecar file unless [confirmResetProtectedSidecar]
 *   is explicitly invoked;
 * - Pre-checks [ReplayDirectorTrack.MAX_KEYFRAMES] before adding new steps so pressing `K` on a
 *   `10,000`-keyframe full track surfaces a status notice instead of throwing to the UI router.
 */
internal class ReplayDirectorController {
    var track: ReplayDirectorTrack = ReplayDirectorTrack.EMPTY
        private set
    var activeReplayFile: Path? = null
        private set
    private var boundHeader: ReplayHeader? = null
    private var boundContentDigest: String? = null
    private var boundValidWorlds: Set<String>? = null
    private var boundFirstSeekStep: Long = 0L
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
    var isSidecarOverwriteProtected: Boolean = false
        private set

    internal var sidecarWriter: (Path, ReplayDirectorTrack) -> Path = ReplayDirectorTrack::saveSidecar

    fun reset() {
        track = ReplayDirectorTrack.EMPTY
        activeReplayFile = null
        boundHeader = null
        boundContentDigest = null
        boundValidWorlds = null
        boundFirstSeekStep = 0L
        followEnabled = false
        drawerOpen = false
        cinemaModeEnabled = false
        cinemaHideMapText = false
        statusNotice = null
        hasUnsavedChanges = false
        isSidecarOverwriteProtected = false
    }

    fun bindForReplay(replayFile: Path?, replayFingerprint: String?) {
        reset()
        activeReplayFile = replayFile
        val resolvedFirstSeekStep = replayFile?.takeIf { Files.isRegularFile(it, NOFOLLOW_LINKS) }
            ?.let { runCatching { ReplayArchive.load(it).firstSeekStep }.getOrNull() }
            ?: 0L
        boundFirstSeekStep = resolvedFirstSeekStep
        if (replayFile != null && ReplayArchive.existingSidecarCamPath(replayFile) != null) {
            val loaded = runCatching {
                ReplayDirectorTrack.loadSidecar(replayFile).also {
                    if (Files.isRegularFile(replayFile, NOFOLLOW_LINKS)) {
                        it.validateAgainstReplay(replayFile, firstSeekStep = resolvedFirstSeekStep)
                    }
                }
            }
            if (loaded.isSuccess) {
                track = loaded.getOrThrow()
            } else {
                track = ReplayDirectorTrack(replayFingerprint = replayFingerprint)
                isSidecarOverwriteProtected = true
                statusNotice = UiStrings.get("director.corruptProtected")
            }
        } else {
            track = ReplayDirectorTrack(replayFingerprint = replayFingerprint)
        }
        if (replayFile != null && ReplayArchiveTransactions.hasUnresolvedRecoveryForReplay(replayFile)) {
            isSidecarOverwriteProtected = true
            statusNotice = UiStrings.get("director.corruptProtected")
        }
        followEnabled = !track.isEmpty
    }

    fun bindForReplay(
        replayFile: Path?,
        replayHeader: ReplayHeader,
        validWorldIds: Set<String>? = null,
        replayContentDigest: String? = null,
        firstSeekStep: Long? = null,
    ) {
        reset()
        activeReplayFile = replayFile
        boundHeader = replayHeader
        boundValidWorlds = validWorldIds
        val resolvedDigest = replayContentDigest
            ?: replayFile?.takeIf { Files.isRegularFile(it, NOFOLLOW_LINKS) }
                ?.let { runCatching { ReplayTape.contentDigestSha256(it) }.getOrNull() }
        boundContentDigest = resolvedDigest
        val resolvedFirstSeekStep = firstSeekStep
            ?: replayFile?.takeIf { Files.isRegularFile(it, NOFOLLOW_LINKS) }
                ?.let { runCatching { ReplayArchive.load(it).firstSeekStep }.getOrNull() }
            ?: 0L
        boundFirstSeekStep = resolvedFirstSeekStep
        val defaultEmpty = ReplayDirectorTrack(
            replayFingerprint = resolvedDigest?.let { ReplayDirectorTrack.pairingFingerprint(replayHeader, it) },
            mapContentHash = replayHeader.terrainHash,
            replayLastStep = replayHeader.lastStep,
        )
        if (replayFile != null && ReplayArchive.existingSidecarCamPath(replayFile) != null) {
            val loaded = runCatching {
                ReplayDirectorTrack.loadSidecar(replayFile).also {
                    it.validateAgainstReplay(
                        replayFile = replayFile,
                        header = replayHeader,
                        knownWorldIds = validWorldIds,
                        replayContentDigest = resolvedDigest,
                        firstSeekStep = resolvedFirstSeekStep,
                    )
                }
            }
            if (loaded.isSuccess) {
                track = applyActiveBinding(loaded.getOrThrow())
            } else {
                track = defaultEmpty
                isSidecarOverwriteProtected = true
                statusNotice = UiStrings.get("director.corruptProtected")
            }
        } else {
            track = defaultEmpty
        }
        if (replayFile != null && ReplayArchiveTransactions.hasUnresolvedRecoveryForReplay(replayFile)) {
            isSidecarOverwriteProtected = true
            statusNotice = UiStrings.get("director.corruptProtected")
        }
        followEnabled = !track.isEmpty
    }

    /**
     * Explicit user confirmation to unlock overwrite protection after a sidecar read/pairing error,
     * persisting the current in-memory track (or removing the damaged sidecar if empty).
     */
    fun confirmResetProtectedSidecar() {
        if (!isSidecarOverwriteProtected) return
        if (activeReplayFile?.let { ReplayArchiveTransactions.hasUnresolvedRecoveryForReplay(it) } == true) {
            persistSidecarIfBound()
            hasUnsavedChanges = true
            statusNotice = UiStrings.get("director.corruptProtected")
            return
        }
        isSidecarOverwriteProtected = false
        persistSidecarIfBound()
        if (hasUnsavedChanges) {
            isSidecarOverwriteProtected = true
            statusNotice = UiStrings.get("director.unsavedError")
            return
        }
        activeReplayFile?.let { file ->
            runCatching { Files.deleteIfExists(draftSidecarPath(file)) }
        }
    }

    fun installTrackForTest(newTrack: ReplayDirectorTrack, enableFollow: Boolean = !newTrack.isEmpty) {
        track = newTrack
        followEnabled = enableFollow && !newTrack.isEmpty
        hasUnsavedChanges = false
        isSidecarOverwriteProtected = false
    }

    fun toggleDrawer(): Boolean {
        drawerOpen = !drawerOpen
        if (!hasUnsavedChanges && !isSidecarOverwriteProtected) statusNotice = null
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
        if (!hasUnsavedChanges && !isSidecarOverwriteProtected) statusNotice = null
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

    fun recordCurrentKeyframe(session: SandboxSession, projection: MapProjection): DirectorKeyframe? {
        val step = currentStepOf(session)
        val maxAllowedStep = boundHeader?.lastStep ?: track.replayLastStep
        if (step < boundFirstSeekStep || (maxAllowedStep != null && step > maxAllowedStep)) {
            statusNotice = UiStrings.get("director.unsavedError")
            return null
        }
        val existing = track.keyframeAt(step)
        if (existing == null && track.keyframes.size >= ReplayDirectorTrack.MAX_KEYFRAMES) {
            statusNotice = UiStrings.get("director.maxKeyframesReached")
            return null
        }
        val cam = projection.camera
        val kf = DirectorKeyframe(
            stepIndex = step,
            worldId = session.activeWorldId,
            x = ReplayDirectorTrack.safeCoord(cam.center.x),
            y = ReplayDirectorTrack.safeCoord(cam.center.y),
            zoom = cam.zoom.coerceIn(DirectorKeyframe.MIN_ZOOM, DirectorKeyframe.MAX_ZOOM),
            transitionMode = existing?.transitionMode ?: DirectorTransitionMode.SPLINE,
        )
        val updated = track.upsert(kf)
        track = applyActiveBinding(updated)
        persistSidecarIfBound()
        return kf
    }

    fun setTransitionModeAtCurrent(session: SandboxSession, mode: DirectorTransitionMode): Boolean {
        val step = currentStepOf(session)
        val next = track.setModeAtStep(step, mode)
        if (next === track) return false
        track = applyActiveBinding(next)
        persistSidecarIfBound()
        return true
    }

    fun deleteKeyframeAtCurrent(session: SandboxSession): Boolean {
        val step = currentStepOf(session)
        val next = track.removeAtStep(step)
        if (next === track) return false
        track = applyActiveBinding(next)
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
        val recoveryFrozen = file != null && ReplayArchiveTransactions.hasUnresolvedRecoveryForReplay(file)
        if (file != null && !isSidecarOverwriteProtected && !recoveryFrozen) {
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
        val exportName = if (file != null) {
            val stem = ReplayArchive.stripReplaySuffix(file.fileName.toString())
            "$stem-recovered${ReplayArchive.CAM_SIDECAR_SUFFIX}"
        } else {
            "director-camera${ReplayArchive.CAM_SIDECAR_SUFFIX}"
        }
        val dest = archive.exportsDir.resolve(exportName)
        writeAtomicBytes(dest, encoded)
        return dest
    }

    fun setStatusNotice(text: String?) {
        statusNotice = text
    }

    private fun applyActiveBinding(candidate: ReplayDirectorTrack): ReplayDirectorTrack {
        val header = boundHeader ?: return candidate
        val digest = boundContentDigest
        return if (digest != null) {
            candidate.withReplayBinding(header, digest)
        } else {
            ReplayDirectorTrack(
                formatVersion = candidate.formatVersion,
                replayFingerprint = candidate.replayFingerprint,
                keyframes = candidate.keyframes,
                mapContentHash = header.terrainHash,
                replayLastStep = header.lastStep,
            )
        }
    }

    private fun currentStepOf(session: SandboxSession): Long =
        (session.replayController?.displayStep ?: session.observation.stepIndex).coerceAtLeast(0L)

    private fun persistSidecarIfBound() {
        val file = activeReplayFile ?: run {
            hasUnsavedChanges = false
            statusNotice = null
            return
        }
        if (ReplayArchiveTransactions.hasUnresolvedRecoveryForReplay(file)) {
            isSidecarOverwriteProtected = true
        }
        if (isSidecarOverwriteProtected) {
            hasUnsavedChanges = !track.isEmpty
            statusNotice = UiStrings.get("director.corruptProtected")
            val draft = draftSidecarPath(file)
            runCatching {
                if (track.isEmpty) {
                    Files.deleteIfExists(draft)
                } else {
                    val encoded = track.encodeJson().toByteArray(Charsets.UTF_8)
                    if (encoded.size in 1..ReplayDirectorTrack.MAX_SIDECAR_BYTES) {
                        writeAtomicBytes(draft, encoded)
                    }
                }
            }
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

    companion object {
        fun draftSidecarPath(replayFile: Path): Path {
            val cam = ReplayArchive.sidecarCamPath(replayFile)
            return cam.resolveSibling(cam.fileName.toString() + ".draft")
        }

        private fun writeAtomicBytes(dest: Path, encoded: ByteArray) {
            Files.createDirectories(dest.parent)
            val tmp = Files.createTempFile(dest.parent, "cam-exp-", ".tmp")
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
        }
    }
}
