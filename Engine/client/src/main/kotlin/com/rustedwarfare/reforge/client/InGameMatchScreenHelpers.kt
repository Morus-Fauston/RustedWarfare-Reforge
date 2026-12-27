package com.rustedwarfare.reforge.client

import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.rustedwarfare.reforge.client.audio.ClientUiAudioRouter
import com.rustedwarfare.reforge.client.audio.ClientUiSoundCue
import com.rustedwarfare.reforge.client.hud.HudActionPanel
import com.rustedwarfare.reforge.client.hud.HudCinemaRestoreCorner
import com.rustedwarfare.reforge.client.hud.HudDebugLayerState
import com.rustedwarfare.reforge.client.hud.MatchMessageFeedOverlay
import com.rustedwarfare.reforge.client.hud.MatchMessageStreamState
import com.rustedwarfare.reforge.client.hud.MatchSettlementOverlay
import com.rustedwarfare.reforge.client.hud.MatchTimelineChartPanel
import com.rustedwarfare.reforge.client.hud.SettlementOverlayPhase
import com.rustedwarfare.reforge.client.input.InGameShortcutHost
import com.rustedwarfare.reforge.client.input.KeyBindings
import com.rustedwarfare.reforge.client.input.SandboxInput
import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.client.render.SandboxGraphics
import com.rustedwarfare.reforge.client.replay.DirectorKeyframe
import com.rustedwarfare.reforge.client.replay.DirectorTransitionMode
import com.rustedwarfare.reforge.client.replay.HudReplayControlBar
import com.rustedwarfare.reforge.client.replay.HudReplayDirectorDrawer
import com.rustedwarfare.reforge.client.replay.ReplayArchive
import com.rustedwarfare.reforge.client.session.OfflineRate
import com.rustedwarfare.reforge.client.session.OfflineStepClock
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.client.session.endReplayScrub
import com.rustedwarfare.reforge.client.session.jumpReplayRelativeSeconds
import com.rustedwarfare.reforge.client.session.pollReplayScrubDebounce
import com.rustedwarfare.reforge.client.session.seekReplayTo
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.replay.ReplayFailure

/**
 * Minimap dock synchronization and HUD sync slice extraction for [InGameMatchScreen],
 * keeping [InGameMatchScreen] comfortably below the 950-line monolith guard.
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

internal fun InGameMatchScreen.executeGuardedReplaySeekInternal(
    playClickCue: Boolean = false,
    seekAction: (SandboxSession) -> com.rustedwarfare.reforge.client.replay.ReplayPlaybackController.SeekResult?,
): Boolean {
    val current = session?.takeIf { it.isReplaySession } ?: return false
    return try {
        val result = seekAction(current)
        if (result != null) {
            stepClock.discardCatchup()
            if (playClickCue) uiAudio.play(ClientUiSoundCue.UI_CLICK)
            onHudDirty()
            true
        } else {
            false
        }
    } catch (failure: ReplayFailure) {
        handleReplaySeekFailureInternal(current, failure)
        false
    }
}

private fun InGameMatchScreen.handleReplaySeekFailureInternal(current: SandboxSession, failure: ReplayFailure) {
    if (actorsInitialized) {
        hudReplayBar.cancelActivePresses()
        hudReplayChartOverlay.cancelActivePresses()
    } else {
        current.replayController?.cancelScrub()
    }
    stepClock.setPaused(true)
    stepClock.discardCatchup()
    com.badlogic.gdx.Gdx.app?.error("replay", failure.message ?: "Replay seek failed", failure)
    val ctrl = current.replayController
    if (ctrl == null || ctrl.driver.isFailed) {
        leaveMatchOnFatalReplayFailureInternal()
        return
    }
    hudEvents.pushWarning(com.rustedwarfare.reforge.client.assets.UiStrings.get("replay.seekFailed"))
    uiAudio.play(ClientUiSoundCue.UI_ERROR)
    onHudDirty()
}

internal fun InGameMatchScreen.seekReplayToInternal(targetStep: Long): Boolean =
    executeGuardedReplaySeekInternal(playClickCue = false) { it.seekReplayTo(targetStep) }

internal fun InGameMatchScreen.jumpReplayRelativeSecondsInternal(deltaSec: Int): Boolean =
    executeGuardedReplaySeekInternal(playClickCue = true) { it.jumpReplayRelativeSeconds(deltaSec) }

internal fun InGameMatchScreen.pollReplayScrubDebounceInternal(nowMs: Long): Boolean =
    executeGuardedReplaySeekInternal(playClickCue = false) { it.pollReplayScrubDebounce(nowMs) }

internal fun InGameMatchScreen.endReplayScrubInternal(targetStep: Long) {
    executeGuardedReplaySeekInternal(playClickCue = false) { it.endReplayScrub(targetStep) }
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
    val recorded = directorController.recordCurrentKeyframe(active, proj)
    uiAudio.play(
        if (recorded != null) {
            com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_CLICK
        } else {
            com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_ERROR
        },
    )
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
    if (!seekReplayToInternal(kf.stepIndex)) return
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

internal fun InGameMatchScreen.resetProtectedDirectorSidecarInternal() {
    if (!directorController.isSidecarOverwriteProtected) return
    directorController.confirmResetProtectedSidecar()
    uiAudio.play(
        if (!directorController.isSidecarOverwriteProtected) {
            com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_CLICK
        } else {
            com.rustedwarfare.reforge.client.audio.ClientUiSoundCue.UI_ERROR
        },
    )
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
        onDebouncedSeek = { nowMs -> pollReplayScrubDebounceInternal(nowMs) },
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
        isSidecarOverwriteProtected = { directorController.isSidecarOverwriteProtected },
        onResetProtectedSidecar = { resetProtectedDirectorSidecarInternal() },
    ).also(stage::addActor)
    hudCinemaRestoreCorner = HudCinemaRestoreCorner(
        skin = skin,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        themeProvider = uiThemeProvider,
        onRestoreHud = { if (cinemaModeEnabled) toggleCinemaModeInternal() },
    ).also(stage::addActor)
}

internal fun InGameMatchScreen.createShortcutHostInternal(host: ClientHostPort): InGameShortcutHost =
    object : InGameShortcutHost {
        override val touchControls: Boolean get() = this@createShortcutHostInternal.touchControls
        override val isAndroidPlatform: Boolean get() = host.isAndroidPlatform
        override val development: Boolean get() = this@createShortcutHostInternal.effectiveDeveloperMode
        override val actorsInitialized: Boolean get() = this@createShortcutHostInternal.actorsInitialized
        override val stage: Stage get() = this@createShortcutHostInternal.stage
        override val session: SandboxSession? get() = this@createShortcutHostInternal.session
        override val graphics: SandboxGraphics? get() = this@createShortcutHostInternal.graphics
        override val stepClock: OfflineStepClock get() = this@createShortcutHostInternal.stepClock
        override val hudMenuOpen: Boolean get() = this@createShortcutHostInternal.hudMenuOpen
        override val inMatchSettingsOpen: Boolean get() = this@createShortcutHostInternal.inMatchSettingsOpen
        override val commandConsoleOpen: Boolean get() = this@createShortcutHostInternal.commandConsoleOpen
        override val debugLayerState: HudDebugLayerState get() = this@createShortcutHostInternal.debugLayerState
        override val messageStreamState: MatchMessageStreamState get() = this@createShortcutHostInternal.messageStreamState
        override val uiAudio: ClientUiAudioRouter get() = this@createShortcutHostInternal.uiAudio
        override val hudActionPanel: HudActionPanel get() = this@createShortcutHostInternal.hudActionPanel
        override val messageFeedOverlay: MatchMessageFeedOverlay get() = this@createShortcutHostInternal.messageFeedOverlay
        override val settlementOverlay: MatchSettlementOverlay get() = this@createShortcutHostInternal.settlementOverlay
        override val minimapActor: Actor get() = this@createShortcutHostInternal.minimapActor
        override val mapInput: SandboxInput get() = this@createShortcutHostInternal.mapInput
        override val commandField: TextField get() = this@createShortcutHostInternal.commandField
        override val keyBindings: KeyBindings get() = this@createShortcutHostInternal.userSettingsProvider().keyBindings
        override fun handleInMatchSettingsKeyDown(keycode: Int): Boolean = host.handleInMatchSettingsKeyDown(keycode)
        override fun cameraJoystickActive(paused: Boolean): Boolean = this@createShortcutHostInternal.cameraJoystickActive(paused)
        override fun clearCameraJoystick(event: String, generation: Long, systemPointer: Int?) =
            this@createShortcutHostInternal.clearCameraJoystick(event, generation, systemPointer)
        override fun clearAllTouchOwnershipOnSystemCancel(generation: Long) {
            this@createShortcutHostInternal.touchOwnership.clearAll()
            this@createShortcutHostInternal.resetMinimapTouchState()
            this@createShortcutHostInternal.cancelMinimapColorTogglePress()
            if (this@createShortcutHostInternal.actorsInitialized) {
                this@createShortcutHostInternal.hudGroupBar.cancelHold()
                this@createShortcutHostInternal.hudSubWorldBar.cancelActivePresses()
                this@createShortcutHostInternal.hudReplayBar.cancelActivePresses()
                this@createShortcutHostInternal.hudActionPanel.cancelActivePresses(clearPreview = false)
                this@createShortcutHostInternal.touchLeftControls.cancelActivePresses()
                this@createShortcutHostInternal.touchPlacementBar.cancelActivePresses()
                this@createShortcutHostInternal.messageFeedOverlay.cancelActivePresses()
                this@createShortcutHostInternal.settlementOverlay.cancelActivePresses()
                this@createShortcutHostInternal.mapInput.cancelTouchOwnership()
            }
        }
        override fun toggleDebugLayer(generation: Long) = this@createShortcutHostInternal.toggleDebugLayer(generation)
        override fun toggleDebugSubLayer(layer: String, generation: Long) = this@createShortcutHostInternal.toggleDebugSubLayer(layer, generation)
        override fun openCommandConsole(generation: Long, swallowKeyTyped: Boolean) =
            this@createShortcutHostInternal.openCommandConsole(generation, swallowKeyTyped)
        override fun closeCommandConsole(generation: Long) = this@createShortcutHostInternal.closeCommandConsole(generation)
        override fun submitCommandConsoleLine() {
            commandPickError = null
            session?.submitSandboxCommand(commandField.text)
            commandField.selectAll()
            onHudDirty()
        }
        override fun togglePauseInternal(generation: Long) = this@createShortcutHostInternal.togglePauseInternal(generation)
        override fun setHudMenuOpen(open: Boolean) { this@createShortcutHostInternal.hudMenuOpen = open }
        override fun resumeFromPause(generation: Long) {
            stepClock.setPaused(false)
            uiAudio.play(ClientUiSoundCue.UI_CLICK)
            simDriver.recordSimulationControl("resume", generation, session)
            onHudDirty()
        }
        override fun cancelInput(generation: Long) = this@createShortcutHostInternal.cancelInput(generation)
        override fun closeOutGameDropdowns(): Boolean = host.closeOutGameDropdowns()
        override fun hasActiveShellModal(): Boolean = host.hasActiveShellModal()
        override fun closeShellModal() = host.closeShellModal()
        override fun closeInMatchSettings() = host.closeInMatchSettings()
        override fun toggleMinimapColorMode() = this@createShortcutHostInternal.toggleMinimapColorMode()
        override fun jumpToRecentAlert(): Boolean = this@createShortcutHostInternal.jumpToRecentAlert()
        override fun cycleSubWorld(delta: Int): Boolean = this@createShortcutHostInternal.cycleActiveWorld(delta)
        override val cinemaModeEnabled: Boolean get() = this@createShortcutHostInternal.cinemaModeEnabled
        override fun toggleCinemaMode() = this@createShortcutHostInternal.toggleCinemaModeInternal()
        override fun jumpReplayRelativeSeconds(deltaSec: Int) = this@createShortcutHostInternal.jumpReplayRelativeSeconds(deltaSec)
        override fun cycleReplayPerspective(reverse: Boolean) = this@createShortcutHostInternal.cycleReplayPerspective(reverse)
        override fun toggleReplayChart() = this@createShortcutHostInternal.toggleReplayChartInternal()
        override fun toggleDirectorDrawer() = this@createShortcutHostInternal.toggleDirectorDrawerInternal()
        override fun recordDirectorKeyframe() = this@createShortcutHostInternal.recordDirectorKeyframeInternal()
        override fun toggleDirectorFollow() = this@createShortcutHostInternal.toggleDirectorFollowInternal()
        override fun jumpDirectorKeyframe(next: Boolean) = this@createShortcutHostInternal.jumpDirectorRelativeInternal(next)
        override fun selectRate(rate: OfflineRate, generation: Long) =
            this@createShortcutHostInternal.selectRate(rate, generation)
        override fun notifyHudDirty() = host.notifyHudStateMutated()
    }
