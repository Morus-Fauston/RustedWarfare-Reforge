package com.rustedwarfare.reforge.client

import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.hud.HudCinemaRestoreCorner
import com.rustedwarfare.reforge.client.hud.MatchTimelineChartPanel
import com.rustedwarfare.reforge.client.hud.SettlementOverlayPhase
import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.client.render.SandboxGraphics
import com.rustedwarfare.reforge.client.replay.DirectorKeyframe
import com.rustedwarfare.reforge.client.replay.DirectorTransitionMode
import com.rustedwarfare.reforge.client.replay.HudReplayControlBar
import com.rustedwarfare.reforge.client.replay.HudReplayDirectorDrawer
import com.rustedwarfare.reforge.client.replay.ReplayArchive
import com.rustedwarfare.reforge.client.session.endReplayScrub
import com.rustedwarfare.reforge.core.sim.Position

/**
 * Minimap dock synchronization and HUD sync slice extraction for [InGameMatchScreen],
 * keeping [InGameMatchScreen] comfortably below the 950-line monolith guard (`ENG-P041-001`).
 */
internal fun InGameMatchScreen.buildHudSyncSliceInternal(): InGameMatchScreen.HudSyncSlice {
    val current = session
    val selected = current?.unitById(current.selectedId)
    val linePreviewForSync = if (actorsInitialized) mapInput.touchLinePlacementPreview else null
    return InGameMatchScreen.HudSyncSlice(
        selectedId = current?.selectedId,
        selectedTypeId = selected?.typeId,
        selectedSlot = selected?.attachmentOverview?.selectedSlot,
        selectionRevision = current?.selectionRevision ?: 0L,
        selectedCount = current?.selectedIds?.size ?: 0,
        groupCountsRevision = current?.groupCountsRevision ?: 0L,
        patrolMode = if (actorsInitialized) mapInput.patrolMode else false,
        patrolPoints = if (actorsInitialized) mapInput.patrolPointCount else 0,
        attackMoveMode = if (actorsInitialized) mapInput.attackMoveMode else false,
        guardMode = if (actorsInitialized) mapInput.guardMoveModeForSync else false,
        formationMoveMode = if (actorsInitialized) mapInput.formationMoveModeForSync else false,
        formationDeployMode = if (actorsInitialized) mapInput.formationDeployMode else false,
        formationSpacing = if (actorsInitialized) mapInput.formationDeployState?.spacingTier else null,
        formationFlipped = if (actorsInitialized) mapInput.formationDeployState?.flipped180 == true else false,
        rallyWaitMode = if (actorsInitialized) mapInput.rallyWaitMode else false,
        rallyTier = if (actorsInitialized) mapInput.rallyWaitState?.tier else null,
        pendingFullRallyMissionId = current?.pendingFullRallyMissionId,
        activeCohortSummary = current?.activeCohortMissionSummary,
        reclaimMode = if (actorsInitialized) mapInput.reclaimMode else false,
        repairMode = if (actorsInitialized) mapInput.repairMode else false,
        hudMenuOpen = hudMenuOpen,
        simPaused = stepClock.isPaused,
        simRate = stepClock.rate,
        constructionTypeId = if (actorsInitialized) mapInput.constructionTypeId else null,
        placementState = if (actorsInitialized) mapInput.constructionPreview?.state else null,
        touchPlacementLineActive = if (actorsInitialized) mapInput.touchPlacementLineModeActive else false,
        touchLinePreviewCount = linePreviewForSync?.totalCount ?: 0,
        touchLineValidCount = linePreviewForSync?.validCount ?: 0,
        globalBuildPanelOpen = if (actorsInitialized) mapInput.globalBuildPanelOpen else false,
        blueprintCopyMode = if (actorsInitialized) mapInput.blueprintCopyMode else false,
        blueprintStampMode = if (actorsInitialized) mapInput.blueprintStampMode else false,
        blueprintRebuildMode = if (actorsInitialized) mapInput.blueprintRebuildMode else false,
        blueprintCancelAreaMode = if (actorsInitialized) mapInput.blueprintCancelAreaMode else false,
        blueprintForceBaseTier = if (actorsInitialized) mapInput.blueprintForceBaseTier else false,
        destroyedRuinCount = current?.observation?.destroyedBuildings?.size ?: 0,
        constructionBlueprintCount = current?.observation?.constructionBlueprints?.size ?: 0,
        groundActionName = if (actorsInitialized) mapInput.groundActionName else null,
        sandboxPick = if (actorsInitialized) mapInput.sandboxPick else null,
        debugLayerState = debugLayerState,
        inMatchSettingsOpen = inMatchSettingsOpen,
        settlementPhase = if (actorsInitialized) settlementOverlay.phase else SettlementOverlayPhase.HIDDEN,
        surrenderConfirmOpen = if (actorsInitialized) settlementOverlay.surrenderConfirmOpen else false,
        messageHistoryOpen = messageStreamState.historyOpen,
        canSurrender = current?.canSurrender == true,
        isMatchFinished = current?.isMatchFinished == true,
        isLocalEliminated = current?.isLocalPlayerEliminated == true,
        activeWorldId = current?.activeWorldId.orEmpty(),
        activeWorldRevision = current?.activeWorldRevision ?: 0L,
        ownUnitsPresenceRevision = current?.ownUnitsPresenceRevision ?: 0L,
    )
}

internal fun InGameMatchScreen.syncMinimapActorBoundsInternal(g: SandboxGraphics) {
    if (!actorsInitialized) return
    val area = g.minimap.area
    minimapActor.setBounds(area.left.toFloat(), area.bottom.toFloat(), area.width.toFloat(), area.height.toFloat())
    val btnSize = if (touchControls) 30f else 22f
    val well = g.minimapWellArea
    val bx = (well.left + well.width).toFloat() - btnSize - 4f
    val by = well.bottom.toFloat() + 4f
    minimapColorToggleActor.setBounds(bx, by, btnSize, btnSize)
}

internal fun InGameMatchScreen.cycleReplayPerspectiveInternal(reverse: Boolean) {
    val current = session ?: return
    if (!current.isReplaySession) return
    if (reverse) {
        if (current.setSpectatorPerspective(null)) {
            uiAudio.play(com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_TAB_SWITCH)
            onHudDirty()
        }
        return
    }
    val seats = current.spectatorParticipantIds
    val curId = current.spectatorViewPlayerId
    val nextId = if (curId == null) {
        seats.firstOrNull()
    } else {
        val idx = seats.indexOf(curId)
        if (idx < 0 || idx + 1 >= seats.size) null else seats[idx + 1]
    }
    if (current.setSpectatorPerspective(nextId)) {
        uiAudio.play(com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_TAB_SWITCH)
        onHudDirty()
    }
}

internal fun InGameMatchScreen.endReplayScrubInternal(targetStep: Long) {
    val current = session ?: return
    if (!current.isReplaySession) return
    if (current.endReplayScrub(targetStep) != null) {
        stepClock.discardCatchup()
        onHudDirty()
    }
}

internal fun InGameMatchScreen.onReplaySeekAppliedInternal() {
    stepClock.discardCatchup()
    onHudDirty()
}

internal fun InGameMatchScreen.toggleReplayChartInternal() {
    if (session?.isReplaySession != true) return
    replayChartOpen = !replayChartOpen
    if (replayChartOpen) directorController.closeDrawer()
    uiAudio.play(
        if (replayChartOpen) com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_MODAL_OPEN
        else com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_MODAL_CLOSE,
    )
    onHudDirty()
}

internal fun InGameMatchScreen.toggleDirectorDrawerInternal() {
    if (session?.isReplaySession != true) return
    val opened = directorController.toggleDrawer()
    if (opened) replayChartOpen = false
    uiAudio.play(
        if (opened) com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_MODAL_OPEN
        else com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_MODAL_CLOSE,
    )
    onHudDirty()
}

internal fun InGameMatchScreen.toggleCinemaModeInternal() {
    if (session == null) return
    directorController.toggleCinemaMode()
    graphics?.let { g ->
        if (actorsInitialized) {
            applyProjectionViewportMetrics(g.projection, stage.viewport as com.badlogic.gdx.utils.viewport.ScreenViewport, stage.viewport.worldWidth, stage.viewport.worldHeight)
        }
    }
    uiAudio.play(com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_CLICK)
    onHudDirty()
}

internal fun InGameMatchScreen.toggleCinemaHideMapTextInternal() {
    directorController.toggleCinemaHideMapText()
    uiAudio.play(com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_CLICK)
    onHudDirty()
}

internal fun InGameMatchScreen.toggleDirectorFollowInternal() {
    if (session?.isReplaySession != true) return
    if (directorController.toggleFollow()) {
        applyReplayDirectorCameraIfActive()
    }
    uiAudio.play(com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_CLICK)
    onHudDirty()
}

internal fun InGameMatchScreen.recordDirectorKeyframeInternal() {
    val active = session?.takeIf { it.isReplaySession } ?: return
    val proj = graphics?.projection ?: return
    directorController.recordCurrentKeyframe(active, proj)
    uiAudio.play(com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_CLICK)
    onHudDirty()
}

internal fun InGameMatchScreen.setDirectorModeInternal(mode: DirectorTransitionMode) {
    val active = session?.takeIf { it.isReplaySession } ?: return
    if (directorController.setTransitionModeAtCurrent(active, mode)) {
        uiAudio.play(com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_CLICK)
        onHudDirty()
    }
}

internal fun InGameMatchScreen.deleteDirectorKeyframeInternal() {
    val active = session?.takeIf { it.isReplaySession } ?: return
    if (directorController.deleteKeyframeAtCurrent(active)) {
        uiAudio.play(com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_CLICK)
        onHudDirty()
    }
}

internal fun InGameMatchScreen.jumpDirectorKeyframeInternal(kf: DirectorKeyframe) {
    val active = session?.takeIf { it.isReplaySession } ?: return
    seekReplayTo(kf.stepIndex)
    if (active.isMultiWorld && kf.worldId != active.activeWorldId && kf.worldId in active.subWorldIds) {
        lifecycleController.switchActiveWorld(kf.worldId, fromDirector = true)
    }
    graphics?.projection?.let { proj ->
        proj.restoreCamera(MapCamera(Position(kf.x, kf.y), kf.zoom.coerceIn(proj.minZoom, proj.maxZoom)))
    }
    uiAudio.play(com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_CLICK)
    onHudDirty()
}

internal fun InGameMatchScreen.jumpDirectorRelativeInternal(next: Boolean) {
    val active = session?.takeIf { it.isReplaySession } ?: return
    val target = if (next) directorController.nextKeyframe(active) else directorController.previousKeyframe(active)
    if (target != null) jumpDirectorKeyframeInternal(target)
}

internal fun InGameMatchScreen.exportDirectorCamInternal() {
    val diag = diagnosticsDirectory ?: return
    val exported = runCatching {
        directorController.exportSidecar(ReplayArchive(diag, environment))
    }.getOrNull()
    if (exported != null) {
        directorController.setStatusNotice(com.rustedwarfare.reforge.client.assets.UiStrings.get("director.exportedCam"))
        uiAudio.play(com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_CLICK)
    } else {
        uiAudio.play(com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_ERROR)
    }
    onHudDirty()
}

internal fun InGameMatchScreen.applyReplayDirectorCameraIfActive() {
    val active = session?.takeIf { it.isOpen && it.isReplaySession } ?: return
    val proj = graphics?.projection ?: return
    directorController.applyCameraIfFollowing(active, proj) { targetWorldId ->
        lifecycleController.switchActiveWorld(targetWorldId, fromDirector = true)
    }
}

internal fun InGameMatchScreen.createReplayActorsInternal(
    skin: Skin,
    stage: Stage,
    activeGenerationProvider: () -> Long,
) {
    hudReplayBar = HudReplayControlBar(
        skin = skin,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        themeProvider = uiThemeProvider,
        onTogglePause = { togglePauseInternal(activeGenerationProvider()) },
        onSelectSpeed = { spd -> selectReplaySpeed(spd, activeGenerationProvider()) },
        onJumpRelativeSeconds = { sec -> jumpReplayRelativeSeconds(sec) },
        onScrubEnded = { step -> endReplayScrubInternal(step) },
        onDebouncedSeekApplied = { onReplaySeekAppliedInternal() },
        onCyclePerspective = { rev -> cycleReplayPerspective(rev) },
        onToggleTimelineChart = { toggleReplayChartInternal() },
        isTimelineChartOpen = { replayChartOpen },
        onToggleDirectorDrawer = { toggleDirectorDrawerInternal() },
        isDirectorActive = { directorController.drawerOpen || directorController.followEnabled },
        onToggleCinemaMode = { toggleCinemaModeInternal() },
    ).also(stage::addActor)
    hudReplayChartOverlay = MatchTimelineChartPanel(
        skin = skin,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        themeProvider = uiThemeProvider,
        embedded = false,
        onScrubEnded = { step -> endReplayScrubInternal(step) },
        onCloseRequested = {
            if (replayChartOpen) toggleReplayChartInternal()
        },
    ).also(stage::addActor)
    hudReplayDirectorDrawer = HudReplayDirectorDrawer(
        skin = skin,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        themeProvider = uiThemeProvider,
        onAddKeyframe = { recordDirectorKeyframeInternal() },
        onPrevKeyframe = { jumpDirectorRelativeInternal(next = false) },
        onNextKeyframe = { jumpDirectorRelativeInternal(next = true) },
        onSelectMode = { mode -> setDirectorModeInternal(mode) },
        onDeleteKeyframe = { deleteDirectorKeyframeInternal() },
        onToggleFollow = { toggleDirectorFollowInternal() },
        onToggleCinema = { toggleCinemaModeInternal() },
        onToggleHideMapText = { toggleCinemaHideMapTextInternal() },
        onExportCam = { exportDirectorCamInternal() },
        onJumpToKeyframe = { kf -> jumpDirectorKeyframeInternal(kf) },
        onCloseRequested = { toggleDirectorDrawerInternal() },
    ).also(stage::addActor)
    hudCinemaRestoreCorner = HudCinemaRestoreCorner(
        skin = skin,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        themeProvider = uiThemeProvider,
        onRestoreHud = { if (cinemaModeEnabled) toggleCinemaModeInternal() },
    ).also(stage::addActor)
}
