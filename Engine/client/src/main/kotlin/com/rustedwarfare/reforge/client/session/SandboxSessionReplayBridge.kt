package com.rustedwarfare.reforge.client.session

import com.rustedwarfare.reforge.client.replay.ReplayPlaybackController
import com.rustedwarfare.reforge.client.replay.ReplaySpeed
import com.rustedwarfare.reforge.core.ai.BasicSkirmishAiController
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.hasMatchTimelineSamples
import com.rustedwarfare.reforge.core.sim.matchTimelineRevision
import com.rustedwarfare.reforge.core.sim.observeMatchTimeline
import com.rustedwarfare.reforge.core.sim.observeMatchTimelineSeries

/**
 * Replay seek, speed selection, and post-seek AI/observation rebinding extracted from
 * [SandboxSession] to keep [SandboxSession] well below the 950-line file guard (`ENG-P041-001`).
 */
internal fun SandboxSession.selectReplaySpeed(speed: ReplaySpeed) {
    replayController?.selectSpeed(speed)
}

internal fun SandboxSession.seekReplayTo(targetStep: Long): ReplayPlaybackController.SeekResult? {
    val ctrl = replayController ?: return null
    if (!isOpen) return null
    val prevDriver = ctrl.driver
    return try {
        val result = ctrl.seekTo(targetStep)
        rebindAfterReplaySeekInternal(result)
        result
    } catch (failure: com.rustedwarfare.reforge.core.sim.replay.ReplayFailure) {
        recoverAfterFailedReplaySeekInternal(prevDriver)
        throw failure
    }
}

internal fun SandboxSession.jumpReplayRelativeSeconds(deltaSec: Int): ReplayPlaybackController.SeekResult? {
    val ctrl = replayController ?: return null
    if (!isOpen) return null
    val prevDriver = ctrl.driver
    return try {
        val result = ctrl.jumpRelativeSeconds(deltaSec)
        rebindAfterReplaySeekInternal(result)
        result
    } catch (failure: com.rustedwarfare.reforge.core.sim.replay.ReplayFailure) {
        recoverAfterFailedReplaySeekInternal(prevDriver)
        throw failure
    }
}

internal fun SandboxSession.pollReplayScrubDebounce(
    nowMs: Long = System.nanoTime() / 1_000_000L,
): ReplayPlaybackController.SeekResult? {
    val ctrl = replayController ?: return null
    if (!isOpen) return null
    val prevDriver = ctrl.driver
    return try {
        val result = ctrl.pollScrubDebounce(nowMs) ?: return null
        rebindAfterReplaySeekInternal(result)
        result
    } catch (failure: com.rustedwarfare.reforge.core.sim.replay.ReplayFailure) {
        recoverAfterFailedReplaySeekInternal(prevDriver)
        throw failure
    }
}

internal fun SandboxSession.endReplayScrub(targetStep: Long): ReplayPlaybackController.SeekResult? {
    val ctrl = replayController ?: return null
    if (!isOpen) return null
    val prevDriver = ctrl.driver
    return try {
        val result = ctrl.endScrub(targetStep) ?: return null
        rebindAfterReplaySeekInternal(result)
        result
    } catch (failure: com.rustedwarfare.reforge.core.sim.replay.ReplayFailure) {
        recoverAfterFailedReplaySeekInternal(prevDriver)
        throw failure
    }
}

internal fun SandboxSession.observeMatchTimeline(): List<com.rustedwarfare.reforge.core.sim.MatchTimelineSample> {
    if (!isOpen) return emptyList()
    return commandContextInternal.observeMatchTimeline(commandContextInternal.world)
}

internal fun SandboxSession.observeMatchTimelineSeries(): com.rustedwarfare.reforge.core.sim.MatchTimelineSeries {
    if (!isOpen) return com.rustedwarfare.reforge.core.sim.MatchTimelineSeries.EMPTY
    return commandContextInternal.observeMatchTimelineSeries(commandContextInternal.world)
}

internal fun SandboxSession.hasMatchTimelineSamples(): Boolean {
    if (!isOpen) return false
    return commandContextInternal.hasMatchTimelineSamples(commandContextInternal.world)
}

internal fun SandboxSession.matchTimelineRevision(): Long {
    if (!isOpen) return -1L
    return commandContextInternal.matchTimelineRevision(commandContextInternal.world)
}

internal fun SandboxSession.consumeSilentSoundBaseline(): com.rustedwarfare.reforge.core.sim.AuthorizedSoundBatch =
    consumeSounds(
        com.rustedwarfare.reforge.core.sim.SoundListener(
            com.rustedwarfare.reforge.core.sim.Position(0.0, 0.0),
            halfWidth = 1f,
            enabled = false,
        ),
    )

internal fun SandboxSession.rebindAfterReplaySeekInternal(result: ReplayPlaybackController.SeekResult) {
    commandContextInternal.hotspotCollector = simHotspotCollector
    if (result.replacedDriver) rebindReplayAiControllers()
    nextStep = replayController?.nextStep ?: nextStep
    hasUnpublishedStep = false
    orderRipples.clear()
    menuObservation = null
    recentCohortMissionEvent = null
    cachedScoreboardSampleId = null
    cachedLocalIncomeSampleId = null
    refreshFrameAfterWorldSwitch()
    onSoundBaselineRebind?.invoke(consumeSilentSoundBaseline())
    onReplaySeeked?.invoke(result)
}

internal fun SandboxSession.recoverAfterFailedReplaySeekInternal(previousDriver: com.rustedwarfare.reforge.core.sim.replay.ReplayDriver) {
    val ctrl = replayController ?: return
    if (ctrl.driver.isFailed) return
    val replaced = ctrl.driver !== previousDriver
    commandContextInternal.hotspotCollector = simHotspotCollector
    if (replaced) rebindReplayAiControllers()
    nextStep = ctrl.nextStep
    hasUnpublishedStep = false
    orderRipples.clear()
    menuObservation = null
    recentCohortMissionEvent = null
    cachedScoreboardSampleId = null
    cachedLocalIncomeSampleId = null
    refreshFrameAfterWorldSwitch()
    if (replaced) {
        onSoundBaselineRebind?.invoke(consumeSilentSoundBaseline())
    }
}

internal fun SandboxSession.rebindReplayAiControllers() {
    val ctx = commandContextInternal
    activeAiInternal.clear()
    for (player in scenario.players) {
        if (player.control != PlayerControl.AI) continue
        val controller = ctx.aiControllerFor(ctx.world, player.playerId)
        if (controller is BasicSkirmishAiController) activeAiInternal[player.playerId] = controller
    }
}

internal fun SandboxSession.emitOrderRippleInternal(
    position: com.rustedwarfare.reforge.core.sim.Position,
    kind: com.rustedwarfare.reforge.client.overlay.OrderRippleKind,
    nowNanos: Long,
) {
    if (!position.x.isFinite() || !position.y.isFinite()) return
    if (orderRipples.size >= 16) orderRipples.removeAt(0)
    orderRipples.add(com.rustedwarfare.reforge.client.overlay.OrderRippleEffect(position.x, position.y, kind, nowNanos))
}

internal fun SandboxSession.activeOrderRipplesInternal(nowNanos: Long): List<com.rustedwarfare.reforge.client.overlay.OrderRippleEffect> {
    if (orderRipples.isEmpty()) return emptyList()
    var idx = 0
    while (idx < orderRipples.size) {
        val r = orderRipples[idx]
        val ageSec = (nowNanos - r.createdAtNanos).coerceAtLeast(0L) / 1_000_000_000f
        if (ageSec >= r.durationSec) orderRipples.removeAt(idx) else idx++
    }
    return orderRipples
}

internal fun SandboxSession.resolveActiveCohortMissionSummaryInternal(): com.rustedwarfare.reforge.core.sim.CohortMissionSummary? {
    if (!isOpen || selectedIds.isEmpty()) return null
    val missions = observation.cohortMissionsForSelection(selectedIds)
    if (missions.isEmpty()) return null
    return missions.firstOrNull { it.kind == com.rustedwarfare.reforge.core.sim.CohortMissionKind.RALLY_WAIT }
        ?: missions.firstOrNull { it.kind == com.rustedwarfare.reforge.core.sim.CohortMissionKind.PATROL }
        ?: missions.firstOrNull { it.isFormationDeployment }
        ?: missions.firstOrNull()
}

internal fun SandboxSession.resolvePendingFullRallyMissionIdInternal(): Long? {
    if (!isOpen) return null
    val missions = if (selectedIds.isNotEmpty()) {
        observation.cohortMissionsForSelection(selectedIds)
    } else {
        observation.cohortMissions
    }
    return missions.firstOrNull {
        it.kind == com.rustedwarfare.reforge.core.sim.CohortMissionKind.RALLY_WAIT &&
            it.rallyTier == com.rustedwarfare.reforge.core.sim.RallyThresholdTier.FULL_100 &&
            (it.rallyReleaseReason == null || it.rallyReleaseReason == com.rustedwarfare.reforge.core.sim.RallyReleaseReason.WAITING) &&
            (it.missingShortfallCount > 0 || it.arrivedCount < it.activeMemberCount)
    }?.missionId
}
