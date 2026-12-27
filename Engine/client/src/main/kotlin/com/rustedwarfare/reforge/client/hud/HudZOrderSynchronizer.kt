package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Z-Order state gate, structural sidebar/action signatures, and debug overlay refresh extracted
 * from [InGameHudCoordinator].
 */
internal class HudZOrderSynchronizer(
    private val touchControlsProvider: () -> Boolean,
    private val developmentProvider: () -> Boolean,
    private val hotspotProfiler: LiveHotspotProfiler,
) {
    private data class HudZOrderKey(
        val sessionIdentity: Int,
        val generation: Long,
        val settlementBlocksInput: Boolean,
        val settlementVisible: Boolean,
        val hudMenuOpen: Boolean,
        val simPaused: Boolean,
        val debugOpen: Boolean,
        val actionCommonVisible: Boolean,
        val actionScrollVisible: Boolean,
        val touchLeftVisible: Boolean = false,
        val touchPlacementVisible: Boolean = false,
        val subWorldBarVisible: Boolean = false,
        val replayBarVisible: Boolean = false,
        val replayChartVisible: Boolean = false,
        val replayDirectorVisible: Boolean = false,
        val cinemaCornerVisible: Boolean = false,
        val showConsole: Boolean,
        val settingsModalVisible: Boolean,
    )

    private var lastZOrderKey: HudZOrderKey? = null
    var toFrontCallCountForTest: Long = 0L
        private set

    fun resetPerfCounters() {
        toFrontCallCountForTest = 0L
    }

    fun resetDirtyState() {
        lastZOrderKey = null
    }

    fun syncZOrderActors(
        stage: Stage,
        hasSession: Boolean,
        sessionId: Int,
        generation: Long,
        settlementBlocks: Boolean,
        hudMenuOpen: Boolean,
        simPaused: Boolean,
        inMatchSettingsOpen: Boolean,
        debugOpen: Boolean,
        showConsole: Boolean,
        hudOverlay: Actor,
        cameraJoystickArea: Actor,
        minimapActor: Actor,
        hudDebugOverlay: Actor,
        hudGroupBar: Actor,
        messageFeedOverlay: Actor,
        settlementOverlay: Actor,
        actionCommonActor: Actor,
        actionScrollActor: Actor,
        actionFloatingActor: Actor,
        hudConsole: Actor,
        settingsActor: Actor?,
        touchLeftControls: Actor? = null,
        touchPlacementBar: Actor? = null,
        minimapColorToggleActor: Actor? = null,
        hudSubWorldBar: Actor? = null,
        hudReplayBar: Actor? = null,
        hudReplayChartOverlay: Actor? = null,
        hudReplayDirectorDrawer: Actor? = null,
        hudCinemaRestoreCorner: Actor? = null,
    ) {
        if (!hasSession) {
            lastZOrderKey = null
            return
        }
        val settingsVisible = inMatchSettingsOpen && settingsActor != null && settingsActor.isVisible
        val zKey = HudZOrderKey(
            sessionIdentity = sessionId,
            generation = generation,
            settlementBlocksInput = settlementBlocks,
            settlementVisible = settlementOverlay.isVisible,
            hudMenuOpen = hudMenuOpen,
            simPaused = simPaused,
            debugOpen = debugOpen,
            actionCommonVisible = actionCommonActor.isVisible,
            actionScrollVisible = actionScrollActor.isVisible,
            touchLeftVisible = touchLeftControls?.isVisible == true,
            touchPlacementVisible = touchPlacementBar?.isVisible == true,
            subWorldBarVisible = hudSubWorldBar?.isVisible == true,
            replayBarVisible = hudReplayBar?.isVisible == true,
            replayChartVisible = hudReplayChartOverlay?.isVisible == true,
            replayDirectorVisible = hudReplayDirectorDrawer?.isVisible == true,
            cinemaCornerVisible = hudCinemaRestoreCorner?.isVisible == true,
            showConsole = showConsole,
            settingsModalVisible = settingsVisible,
        )
        if (zKey == lastZOrderKey) return
        lastZOrderKey = zKey

        fun maxInGameZIndexExcluding(excluded: Actor?): Int {
            var maxZ = -1
            fun consider(a: Actor) {
                if (a !== excluded) {
                    val az = a.zIndex
                    if (az > maxZ) maxZ = az
                }
            }
            consider(hudOverlay)
            consider(cameraJoystickArea)
            consider(minimapActor)
            minimapColorToggleActor?.let(::consider)
            consider(hudDebugOverlay)
            hudSubWorldBar?.let(::consider)
            hudReplayBar?.let(::consider)
            hudReplayChartOverlay?.let(::consider)
            hudReplayDirectorDrawer?.let(::consider)
            hudCinemaRestoreCorner?.let(::consider)
            consider(hudGroupBar)
            consider(messageFeedOverlay)
            consider(settlementOverlay)
            consider(actionCommonActor)
            consider(actionScrollActor)
            consider(actionFloatingActor)
            touchLeftControls?.let(::consider)
            touchPlacementBar?.let(::consider)
            consider(hudConsole)
            return maxZ
        }

        if (settlementBlocks) {
            bringAbove(settlementOverlay, maxInGameZIndexExcluding(settlementOverlay))
        } else if (hudMenuOpen) {
            bringAbove(hudOverlay, maxInGameZIndexExcluding(hudOverlay))
        } else if (simPaused) {
            val z = bringAbove(hudOverlay, maxInGameZIndexExcluding(hudOverlay))
            val mz = bringAbove(minimapActor, z)
            var topZ = mz
            if (minimapColorToggleActor != null && minimapColorToggleActor.isVisible) {
                topZ = bringAbove(minimapColorToggleActor, topZ)
            }
            if (hudReplayBar != null && hudReplayBar.isVisible) {
                topZ = bringAbove(hudReplayBar, topZ)
            }
            if (hudReplayChartOverlay != null && hudReplayChartOverlay.isVisible) {
                topZ = bringAbove(hudReplayChartOverlay, topZ)
            }
            if (hudReplayDirectorDrawer != null && hudReplayDirectorDrawer.isVisible) {
                topZ = bringAbove(hudReplayDirectorDrawer, topZ)
            }
            if (hudCinemaRestoreCorner != null && hudCinemaRestoreCorner.isVisible) {
                bringAbove(hudCinemaRestoreCorner, topZ)
            }
        } else {
            var z = hudOverlay.zIndex
            z = bringAbove(minimapActor, z)
            if (minimapColorToggleActor != null && minimapColorToggleActor.isVisible) {
                z = bringAbove(minimapColorToggleActor, z)
            }
            if (hudSubWorldBar != null && hudSubWorldBar.isVisible) {
                z = bringAbove(hudSubWorldBar, z)
            }
            if (hudReplayBar != null && hudReplayBar.isVisible) {
                z = bringAbove(hudReplayBar, z)
            }
            if (hudReplayChartOverlay != null && hudReplayChartOverlay.isVisible) {
                z = bringAbove(hudReplayChartOverlay, z)
            }
            if (hudReplayDirectorDrawer != null && hudReplayDirectorDrawer.isVisible) {
                z = bringAbove(hudReplayDirectorDrawer, z)
            }
            if (hudCinemaRestoreCorner != null && hudCinemaRestoreCorner.isVisible) {
                z = bringAbove(hudCinemaRestoreCorner, z)
            }
            if (debugOpen) z = bringAbove(hudDebugOverlay, z)
            z = bringAbove(hudGroupBar, z)
            if (touchLeftControls != null && touchLeftControls.isVisible) {
                z = bringAbove(touchLeftControls, z)
            }
            if (touchPlacementBar != null && touchPlacementBar.isVisible) {
                z = bringAbove(touchPlacementBar, z)
            }
            z = bringAbove(messageFeedOverlay, z)
            if (settlementOverlay.isVisible) z = bringAbove(settlementOverlay, z)
            if (actionCommonActor.isVisible) z = bringAbove(actionCommonActor, z)
            if (actionScrollActor.isVisible) z = bringAbove(actionScrollActor, z)
            z = bringAbove(actionFloatingActor, z)
            if (showConsole) bringAbove(hudConsole, z)
        }
        if (settingsVisible) {
            bringAbove(checkNotNull(settingsActor), maxInGameZIndexExcluding(null))
            UnifiedDropdown.bringOpenDropdownsToFront(stage)
        }
    }

    private fun bringAbove(actor: Actor, minAfterIndex: Int): Int {
        val currentZ = actor.zIndex
        if (currentZ > minAfterIndex) return currentZ
        toFrontCallCountForTest++
        actor.toFront()
        return actor.zIndex
    }

    fun refreshDebugOverlay(
        current: SandboxSession?,
        graphics: SandboxGraphics?,
        debugLayerState: HudDebugLayerState,
        stepClock: OfflineStepClock,
        lastPacingFrame: OfflinePacingFrame,
        lastFrameMs: Float,
        maxFrameMsWindow: Float,
        lastCursorWorld: Position?,
        activeMapId: String,
        stageWidth: Float,
        stageHeight: Float,
        paused: Boolean,
        sysBarBottomY: Float,
        hudDebugOverlay: HudDebugOverlay,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
        debugOpen: Boolean = developmentProvider() && debugLayerState.enabled,
    ) {
        if (!debugOpen || !developmentProvider() || !debugLayerState.enabled || current == null || !current.isOpen) {
            hudDebugOverlay.update(stageWidth, stageHeight, sysBarBottomY, null, safeInsets)
            return
        }
        val metrics = HudDebugFrameMetrics(
            fps = Gdx.graphics?.framesPerSecond ?: 0,
            frameMs = lastFrameMs,
            maxFrameMs = maxFrameMsWindow,
            rateMultiplier = stepClock.rate.multiplier,
            actualMultiplier = if (paused) 0.0 else stepClock.actualMultiplier,
            backlogSteps = lastPacingFrame.pendingSteps.toLong(),
            mapId = activeMapId,
            cursorWorld = lastCursorWorld,
            hotspotLines = if (debugLayerState.showHotspots) hotspotProfiler.formatOverlayLines() else emptyList(),
        )
        val snap = HudDebugProjection.project(
            current,
            graphics?.projection,
            debugLayerState,
            metrics,
            stageWidth,
            environment = hudDebugOverlay.environment,
            touchControls = touchControlsProvider(),
        )
        hudDebugOverlay.update(stageWidth, stageHeight, sysBarBottomY, snap, safeInsets)
    }

    fun computeNoticesBelowY(
        debugOpen: Boolean,
        hudDebugOverlay: HudDebugOverlay,
        settlementOverlay: MatchSettlementOverlay,
        hudOverlay: InGameHudOverlay,
    ): Float? {
        val dbgBottom = if (debugOpen) hudDebugOverlay.leftColumnBottomY else null
        val collapsedBottom = settlementOverlay.collapsedBarBottomY
        val spectatorBottom = hudOverlay.spectatorScoreboardBottomY
        var result = dbgBottom
        if (collapsedBottom != null) result = if (result == null) collapsedBottom else minOf(result, collapsedBottom)
        if (spectatorBottom != null) result = if (result == null) spectatorBottom else minOf(result, spectatorBottom)
        return result
    }

    fun applyFullHudLayout(
        stageWidth: Float, stageHeight: Float, paused: Boolean, current: SandboxSession?, graphics: SandboxGraphics?,
        stepClock: OfflineStepClock, lastPacingFrame: OfflinePacingFrame, lastFrameMs: Float, maxFrameMsWindow: Float,
        lastCursorWorld: Position?, activeMapId: String, hudMenuOpen: Boolean, inMatchSettingsOpen: Boolean,
        debugLayerState: HudDebugLayerState, joystickActive: Boolean, hudOverlay: InGameHudOverlay,
        hudActionPanel: HudActionPanel, hudGroupBar: HudControlGroupBar, hudDebugOverlay: HudDebugOverlay,
        messageFeedOverlay: MatchMessageFeedOverlay, settlementOverlay: MatchSettlementOverlay,
        touchLeftControls: TouchHudLeftControls?, touchPlacementBar: TouchPlacementActionBar?,
        userSettings: UserSettings, safeInsets: DisplaySafeInsets, lang: UiLanguage, worldW: Double, worldH: Double,
        hudChromeVisible: Boolean, showTouchDebugBtn: Boolean, showTouchConsoleBtn: Boolean, showConsole: Boolean,
        debugOpen: Boolean, effectiveHudSnap: HudSnapshot?, actionListSnap: HudActionListSnapshot?,
        targetModeCard: HudTargetModeCardModel?, selectionToken: Any?, groupBarVisible: Boolean,
        settlementBlocks: Boolean, hasActiveTargetState: Boolean, touchPlacementBarVisible: Boolean,
        touchPlacementSupportsConfirm: Boolean, touchPlacementSupportsContinue: Boolean,
        touchPlacementSupportsLine: Boolean, touchPlacementLineActive: Boolean, touchPlacementCanClearRally: Boolean,
        touchPlacementConfirmValid: Boolean, compactLayout: Boolean, minimapDock: MinimapDockPosition,
        feedVisible: Boolean, safeLeft: Float, safeTop: Float, safeBottom: Float,
        scratchSysBarRect: Rectangle, hudEvents: HudEventStream,
        touchPlacementSupportsFormationControls: Boolean = false,
        touchPlacementFormationSpacingLabel: String = "",
        touchPlacementSupportsRallyControls: Boolean = false,
        touchPlacementRallyTierLabel: String = "",
        hudSubWorldBar: HudSubWorldSwitchBar? = null,
        hudReplayBar: com.rustedwarfare.reforge.client.replay.HudReplayControlBar? = null,
        hudReplayChartOverlay: MatchTimelineChartPanel? = null,
        replayChartOpen: Boolean = false,
        hudReplayDirectorDrawer: com.rustedwarfare.reforge.client.replay.HudReplayDirectorDrawer? = null,
        hudCinemaRestoreCorner: HudCinemaRestoreCorner? = null,
        directorController: com.rustedwarfare.reforge.client.replay.ReplayDirectorController? = null,
    ) {
        val touchControls = touchControlsProvider()
        val sw = stageWidth.coerceAtLeast(1f)
        val sh = stageHeight.coerceAtLeast(1f)
        hudOverlay.suppressPauseModal = current?.isReplaySession == true
        val minimapWellH = HudSidebarProjection.minimapHeightRef(worldW, worldH, UiTokens.SIDEBAR_WIDTH)
        val prelimLayout = InGameHudOverlay.computeLayout(
            stageW = sw, stageH = sh, minimapWellH = minimapWellH, snapshot = effectiveHudSnap, externalActionsH = 0f,
            touchControls = touchControls, compact = compactLayout, minimapDock = minimapDock, safeInsets = safeInsets,
        )
        val sysBarMaxRightX = if (minimapDock == MinimapDockPosition.SIDEBAR_LEFT) prelimLayout.minimapRect.x - 8f else prelimLayout.sidebarLeft - 8f
        val sysBarRect = hudOverlay.measureSystemBarBounds(
            stageHeight = sh, hudSnapshot = effectiveHudSnap, showTouchDebugButton = showTouchDebugBtn,
            out = scratchSysBarRect, maxRightX = sysBarMaxRightX, showTouchConsoleButton = showTouchConsoleBtn, safeInsets = safeInsets,
        )
        val targetCardRightLimit = if (minimapDock == MinimapDockPosition.SIDEBAR_LEFT) minOf(prelimLayout.sidebarLeft, prelimLayout.minimapRect.x) else prelimLayout.sidebarLeft
        val pauseModalOpen = stepClock.isPaused && current?.isReplaySession != true
        val subWorldVisible = hudChromeVisible && !paused && !hudMenuOpen && !pauseModalOpen &&
            !settlementBlocks && current?.isMultiWorld == true
        val subWorldModels = if (subWorldVisible) {
            val activeSession = checkNotNull(current)
            activeSession.subWorldIds.map { wid ->
                HudSubWorldTabModel(
                    worldId = wid,
                    label = activeSession.subWorldLabel(wid),
                    active = wid == activeSession.activeWorldId,
                    hasOwnAliveUnits = activeSession.subWorldHasOwnAliveUnits(wid),
                )
            }
        } else emptyList()
        hudSubWorldBar?.update(
            visible = subWorldVisible,
            worlds = subWorldModels,
            sysBarRect = sysBarRect,
            maxRightX = targetCardRightLimit - 8f,
            safeInsets = safeInsets,
            isSpectatorMode = effectiveHudSnap?.isAllAiSpectator == true,
            spectatorBarBottomY = if (effectiveHudSnap?.isAllAiSpectator == true) hudOverlay.spectatorScoreboardBottomY else null,
        )
        val effectiveSysBarRightX = hudSubWorldBar?.rightXIfFirstRow ?: (sysBarRect.x + sysBarRect.width)
        val effectiveSysBarBottomY = hudSubWorldBar?.bottomYIfSecondRow ?: sysBarRect.y
        hudActionPanel.update(
            stageWidth = stageWidth, stageHeight = stageHeight, sidebarLeft = prelimLayout.sidebarLeft,
            actionsTopY = prelimLayout.actionsTopY, sidebarWidth = prelimLayout.sidebarWidth, actionsMaxHeight = prelimLayout.actionsMaxHeight,
            actionSnapshot = actionListSnap, targetModeCard = targetModeCard, primaryUnitId = current?.selectedId,
            language = lang, selectionToken = selectionToken,
            systemBarRightX = if (hudChromeVisible) effectiveSysBarRightX else 0f,
            systemBarBottomY = if (hudChromeVisible) effectiveSysBarBottomY else 0f,
            compactLayout = compactLayout,
            detachedMinimapBottomY = if (minimapDock == MinimapDockPosition.SIDEBAR_LEFT) prelimLayout.minimapRect.y else null,
            safeInsets = safeInsets, targetCardRightLimitX = targetCardRightLimit,
        )
        val groupMaxRightX = if (touchPlacementBarVisible) (prelimLayout.sidebarLeft - 220f).coerceAtLeast(safeLeft + UiTokens.SCREEN_MARGIN + 180f) else prelimLayout.sidebarLeft - 8f
        hudGroupBar.update(
            visible = groupBarVisible, joystickVisible = !inMatchSettingsOpen && joystickActive,
            countOf = { idx -> current?.groupCount(idx) ?: 0 }, lang = lang,
            groupCountsRevision = current?.groupCountsRevision ?: 0L, maxRightX = groupMaxRightX,
            battlefieldRightX = prelimLayout.sidebarLeft, safeLeft = safeLeft, safeBottom = safeBottom,
            hasOffWorldMembers = { idx -> current?.groupHasOffWorldMembers(idx) == true },
        )
        settlementOverlay.updateLayout(
            stageWidth = stageWidth, stageHeight = stageHeight, sysBarBottomY = effectiveSysBarBottomY,
            mapName = activeMapId, session = if (hudChromeVisible) current else null, lang = lang,
        )
        refreshDebugOverlay(
            current = current, graphics = graphics, debugLayerState = debugLayerState, stepClock = stepClock,
            lastPacingFrame = lastPacingFrame, lastFrameMs = lastFrameMs, maxFrameMsWindow = maxFrameMsWindow,
            lastCursorWorld = lastCursorWorld, activeMapId = activeMapId, stageWidth = stageWidth,
            stageHeight = stageHeight, paused = paused, sysBarBottomY = settlementOverlay.collapsedBarBottomY ?: effectiveSysBarBottomY,
            hudDebugOverlay = hudDebugOverlay, safeInsets = safeInsets, debugOpen = debugOpen,
        )
        val replayBarVisible = hudChromeVisible && !paused && !hudMenuOpen && !settlementBlocks && current?.isReplaySession == true
        hudReplayBar?.update(
            visible = replayBarVisible,
            session = current,
            simPaused = stepClock.isPaused,
            sidebarLeft = prelimLayout.sidebarLeft,
            safeInsets = safeInsets,
            lang = lang,
        )
        hudReplayChartOverlay?.updateFloatingOverlay(
            visible = replayBarVisible && replayChartOpen,
            session = current,
            sidebarLeft = prelimLayout.sidebarLeft,
            replayBarTopY = hudReplayBar?.barTopY ?: 0f,
            stageHeight = sh,
            safeInsets = safeInsets,
            lang = lang,
        )
        hudReplayDirectorDrawer?.let { drawer ->
            val ctrl = directorController
            drawer.setStatusNotice(ctrl?.statusNotice)
            drawer.update(
                visible = replayBarVisible && ctrl?.drawerOpen == true,
                track = ctrl?.track ?: com.rustedwarfare.reforge.client.replay.ReplayDirectorTrack.EMPTY,
                currentStep = (current?.replayController?.displayStep ?: current?.observation?.stepIndex ?: 0L).coerceAtLeast(0L),
                followEnabled = ctrl?.followEnabled == true,
                hideMapText = ctrl?.cinemaHideMapText == true,
                sidebarLeft = prelimLayout.sidebarLeft,
                replayBarTopY = hudReplayBar?.barTopY ?: 0f,
                stageHeight = sh,
                safeInsets = safeInsets,
                lang = lang,
                keyBindings = userSettings.keyBindings,
            )
        }
        hudCinemaRestoreCorner?.update(
            cinemaModeEnabled = current != null && !inMatchSettingsOpen && !settlementBlocks && directorController?.cinemaModeEnabled == true,
            stageWidth = sw,
            stageHeight = sh,
            safeInsets = safeInsets,
            lang = lang,
            keyBindings = userSettings.keyBindings,
        )
        val debugBottomY = if (debugOpen) hudDebugOverlay.leftColumnBottomY else null
        val bottomFloatingTopY = maxOf(
            hudReplayBar?.barTopY ?: 0f,
            hudReplayChartOverlay?.floatingTopY ?: 0f,
            hudReplayDirectorDrawer?.takeIf { it.isVisible }?.panelBoundsForTest()?.let { it.y + it.height } ?: 0f,
        )
        val bottomFeedClearance = updateMessageFeedLayout(
            messageFeedOverlay, hudGroupBar, userSettings, stageWidth, stageHeight,
            prelimLayout.sidebarLeft, joystickActive, debugBottomY, feedVisible, lang, safeLeft, safeTop, safeBottom,
            replayBarTopY = bottomFloatingTopY,
        )
        val capsulesBottomY = if (touchControls && messageFeedOverlay.isHistoryButtonVisible) {
            bottomFeedClearance + TouchHudLeftControls.CAPSULE_HEIGHT + TouchHudLeftControls.CAPSULE_GAP
        } else bottomFeedClearance
        touchLeftControls?.update(
            visible = hudChromeVisible && !paused && !hudMenuOpen && !pauseModalOpen && !settlementBlocks && effectiveHudSnap?.isAllAiSpectator != true,
            touchControls = touchControls, stageWidth = stageWidth, stageHeight = stageHeight,
            sysBarBottomY = effectiveSysBarBottomY, debugBottomY = debugBottomY, joystickActive = joystickActive,
            groupBarVisible = groupBarVisible, hasControllableSelection = current?.hasControllableSelection() == true,
            hasActiveTargetState = hasActiveTargetState, settings = userSettings, language = lang,
            capsulesBottomY = capsulesBottomY, safeInsets = safeInsets,
        )
        touchPlacementBar?.update(
            visible = touchPlacementBarVisible, touchControls = touchControls, stageWidth = stageWidth, stageHeight = stageHeight,
            sidebarLeftX = prelimLayout.sidebarLeft, supportsContinue = touchPlacementSupportsContinue,
            supportsLine = touchPlacementSupportsLine, lineModeActive = touchPlacementLineActive,
            canClearRally = touchPlacementCanClearRally, confirmValid = touchPlacementConfirmValid,
            language = lang, supportsConfirm = touchPlacementSupportsConfirm, safeBottom = safeBottom,
            supportsFormationControls = touchPlacementSupportsFormationControls,
            formationSpacingLabel = touchPlacementFormationSpacingLabel,
            supportsRallyControls = touchPlacementSupportsRallyControls,
            rallyTierLabel = touchPlacementRallyTierLabel,
        )
        hudOverlay.update(
            stageWidth = stageWidth, stageHeight = stageHeight, worldWidth = worldW, worldHeight = worldH,
            hudSnapshot = effectiveHudSnap, eventStream = hudEvents, externalActionsHeight = hudActionPanel.occupiedHeight,
            showTouchDebugButton = showTouchDebugBtn, debugLayerEnabled = debugOpen, noticesStartBelowY = null,
            debugOverlayBottomY = debugBottomY, showTouchConsoleButton = showTouchConsoleBtn, consoleOpen = showConsole,
            compactLayout = compactLayout, minimapDock = minimapDock, safeInsets = safeInsets,
        )
        // Re-anchor sub-world bar and top-left notices/screen-text clearance against freshly updated spectator scoreboard bounds.
        if (subWorldVisible) {
            hudSubWorldBar?.update(
                visible = true,
                worlds = subWorldModels,
                sysBarRect = hudOverlay.layout.systemBarRect,
                maxRightX = targetCardRightLimit - 8f,
                safeInsets = safeInsets,
                isSpectatorMode = effectiveHudSnap?.isAllAiSpectator == true,
                spectatorBarBottomY = if (effectiveHudSnap?.isAllAiSpectator == true) hudOverlay.spectatorScoreboardBottomY else null,
            )
        }
        val noticesBelowY = computeNoticesBelowY(debugOpen, hudDebugOverlay, settlementOverlay, hudOverlay)?.let { y ->
            hudSubWorldBar?.bottomYIfSecondRow?.let { minOf(y, it) } ?: y
        } ?: hudSubWorldBar?.bottomYIfSecondRow
        hudOverlay.syncEventStream(hudEvents, noticesBelowY)
        hudOverlay.topLeftClearanceY = InGameHudTopBarSupport.computeTopLeftScreenTextClearanceY(
            systemBarBottomY = hudOverlay.layout.systemBarRect.y,
            spectatorScoreboardBottomY = hudOverlay.spectatorScoreboardBottomY,
            subWorldBarBottomY = hudSubWorldBar?.bottomYIfSecondRow,
            debugOverlayBottomY = debugBottomY,
            settlementCollapsedBottomY = settlementOverlay.collapsedBarBottomY,
        )
    }

    fun applyLightweightHudSync(
        stageWidth: Float, stageHeight: Float, paused: Boolean, current: SandboxSession?, graphics: SandboxGraphics?,
        stepClock: OfflineStepClock, lastPacingFrame: OfflinePacingFrame, lastFrameMs: Float, maxFrameMsWindow: Float,
        lastCursorWorld: Position?, activeMapId: String, inMatchSettingsOpen: Boolean,
        debugLayerState: HudDebugLayerState, joystickActive: Boolean, hudOverlay: InGameHudOverlay,
        hudActionPanel: HudActionPanel, hudGroupBar: HudControlGroupBar, hudDebugOverlay: HudDebugOverlay,
        messageFeedOverlay: MatchMessageFeedOverlay, settlementOverlay: MatchSettlementOverlay,
        userSettings: UserSettings, safeInsets: DisplaySafeInsets, lang: UiLanguage, hudChromeVisible: Boolean,
        showConsole: Boolean, debugOpen: Boolean, effectiveHudSnap: HudSnapshot?, actionListSnap: HudActionListSnapshot?,
        targetModeCard: HudTargetModeCardModel?, selectionToken: Any?, groupBarVisible: Boolean,
        touchPlacementBarVisible: Boolean, feedVisible: Boolean, safeLeft: Float, safeTop: Float, safeBottom: Float,
        hudEvents: HudEventStream,
        hudSubWorldBar: HudSubWorldSwitchBar? = null,
        hudReplayBar: com.rustedwarfare.reforge.client.replay.HudReplayControlBar? = null,
        hudReplayChartOverlay: MatchTimelineChartPanel? = null,
        replayChartOpen: Boolean = false,
        hudReplayDirectorDrawer: com.rustedwarfare.reforge.client.replay.HudReplayDirectorDrawer? = null,
        directorController: com.rustedwarfare.reforge.client.replay.ReplayDirectorController? = null,
    ) {
        if (replayChartOpen && hudReplayChartOverlay?.isVisible == true) {
            hudReplayChartOverlay.refreshSeries(current)
        }
        if (directorController?.drawerOpen == true && hudReplayDirectorDrawer?.isVisible == true && current != null) {
            hudReplayDirectorDrawer.setStatusNotice(directorController.statusNotice)
            hudReplayDirectorDrawer.update(
                visible = hudChromeVisible && !paused && current.isReplaySession,
                track = directorController.track,
                currentStep = (current.replayController?.displayStep ?: current.observation.stepIndex).coerceAtLeast(0L),
                followEnabled = directorController.followEnabled,
                hideMapText = directorController.cinemaHideMapText,
                sidebarLeft = hudOverlay.layout.sidebarLeft,
                replayBarTopY = hudReplayBar?.barTopY ?: 0f,
                stageHeight = stageHeight.coerceAtLeast(1f),
                safeInsets = safeInsets,
                lang = lang,
                keyBindings = userSettings.keyBindings,
            )
        }
        hudActionPanel.syncModels(
            actionSnapshot = actionListSnap, targetModeCard = targetModeCard, primaryUnitId = current?.selectedId,
            language = lang, selectionToken = selectionToken,
        )
        val groupMaxRightX = if (touchPlacementBarVisible) (hudOverlay.layout.sidebarLeft - 220f).coerceAtLeast(safeLeft + UiTokens.SCREEN_MARGIN + 180f) else hudOverlay.layout.sidebarLeft - 8f
        hudGroupBar.update(
            visible = groupBarVisible, joystickVisible = !inMatchSettingsOpen && joystickActive,
            countOf = { idx -> current?.groupCount(idx) ?: 0 }, lang = lang,
            groupCountsRevision = current?.groupCountsRevision ?: 0L, maxRightX = groupMaxRightX,
            battlefieldRightX = hudOverlay.layout.sidebarLeft, safeLeft = safeLeft, safeBottom = safeBottom,
            hasOffWorldMembers = { idx -> current?.groupHasOffWorldMembers(idx) == true },
        )
        if (settlementOverlay.phase != SettlementOverlayPhase.HIDDEN || settlementOverlay.surrenderConfirmOpen) {
            settlementOverlay.updateLayout(
                stageWidth = stageWidth, stageHeight = stageHeight, sysBarBottomY = hudOverlay.layout.systemBarRect.y,
                mapName = activeMapId, session = if (hudChromeVisible) current else null, lang = lang,
            )
        }
        if (debugOpen) {
            refreshDebugOverlay(
                current = current, graphics = graphics, debugLayerState = debugLayerState, stepClock = stepClock,
                lastPacingFrame = lastPacingFrame, lastFrameMs = lastFrameMs, maxFrameMsWindow = maxFrameMsWindow,
                lastCursorWorld = lastCursorWorld, activeMapId = activeMapId, stageWidth = stageWidth,
                stageHeight = stageHeight, paused = paused, sysBarBottomY = settlementOverlay.collapsedBarBottomY ?: hudOverlay.layout.systemBarRect.y,
                hudDebugOverlay = hudDebugOverlay, safeInsets = safeInsets,
            )
        }
        val fastDebugBottomY = if (debugOpen) hudDebugOverlay.leftColumnBottomY else null
        val fastBottomFloatingTopY = maxOf(
            hudReplayBar?.barTopY ?: 0f,
            hudReplayChartOverlay?.floatingTopY ?: 0f,
            hudReplayDirectorDrawer?.takeIf { it.isVisible }?.panelBoundsForTest()?.let { it.y + it.height } ?: 0f,
        )
        updateMessageFeedLayout(
            messageFeedOverlay, hudGroupBar, userSettings, stageWidth, stageHeight,
            hudOverlay.layout.sidebarLeft, joystickActive, fastDebugBottomY, feedVisible, lang, safeLeft, safeTop, safeBottom,
            replayBarTopY = fastBottomFloatingTopY,
        )
        val noticesBelowY = computeNoticesBelowY(debugOpen, hudDebugOverlay, settlementOverlay, hudOverlay)?.let { y ->
            hudSubWorldBar?.bottomYIfSecondRow?.let { minOf(y, it) } ?: y
        } ?: hudSubWorldBar?.bottomYIfSecondRow
        hudOverlay.topLeftClearanceY = InGameHudTopBarSupport.computeTopLeftScreenTextClearanceY(
            systemBarBottomY = hudOverlay.layout.systemBarRect.y,
            spectatorScoreboardBottomY = hudOverlay.spectatorScoreboardBottomY,
            subWorldBarBottomY = hudSubWorldBar?.bottomYIfSecondRow,
            debugOverlayBottomY = fastDebugBottomY,
            settlementCollapsedBottomY = settlementOverlay.collapsedBarBottomY,
        )
        hudOverlay.syncValues(
            hudSnapshot = effectiveHudSnap, eventStream = hudEvents, debugLayerEnabled = debugOpen,
            noticesStartBelowY = noticesBelowY, consoleOpen = showConsole,
        )
    }

    private fun updateMessageFeedLayout(
        messageFeedOverlay: MatchMessageFeedOverlay, hudGroupBar: HudControlGroupBar, userSettings: UserSettings,
        stageWidth: Float, stageHeight: Float, sidebarLeft: Float, joystickActive: Boolean, debugBottomY: Float?,
        feedVisible: Boolean, lang: UiLanguage, safeLeft: Float, safeTop: Float, safeBottom: Float,
        replayBarTopY: Float = 0f,
    ): Float {
        val touchControls = touchControlsProvider()
        val hasTouchSlider = touchControls && userSettings.touchZoomSliderEnabled
        val touchColumnX = safeLeft + if (hasTouchSlider) UiTokens.SCREEN_MARGIN + TouchHudLeftControls.SLIDER_HIT_WIDTH + 6f else UiTokens.SCREEN_MARGIN
        val baseBottomClearance = safeBottom + when {
            joystickActive -> 200f
            hudGroupBar.isVisible && touchControls -> 66f
            hudGroupBar.isVisible -> 56f
            else -> 12f
        }
        val bottomFeedClearance = if (replayBarTopY > 0f) maxOf(baseBottomClearance, replayBarTopY + 8f) else baseBottomClearance
        val leftFeedClearance = if (touchControls) touchColumnX else safeLeft + 12f
        val feedMaxTopY = if (debugBottomY != null && debugBottomY < stageHeight) {
            (debugBottomY - 10f).coerceAtLeast(bottomFeedClearance + MatchMessageFeedOverlay.ROW_HEIGHT + 8f)
        } else {
            (stageHeight - safeTop - 56f).coerceAtLeast(bottomFeedClearance + MatchMessageFeedOverlay.ROW_HEIGHT + 8f)
        }
        messageFeedOverlay.updateLayout(
            stageWidth = stageWidth, stageHeight = stageHeight, bottomClearanceY = bottomFeedClearance,
            sidebarLeftX = sidebarLeft, visible = feedVisible, lang = lang,
            leftClearanceX = leftFeedClearance, maxTopY = feedMaxTopY,
        )
        return bottomFeedClearance
    }

    companion object {
        internal fun computeSidebarStructureSignature(snap: HudSnapshot?): Long {
            if (snap == null) return 0L
            var h = -3750763034362895579L
            fun mix(v: Int) {
                h = (h xor v.toLong()) * 1099511628211L
            }
            mix(if (snap.showActionsSection) 1 else 0)
            mix(if (snap.hasAliveBuilder) 1 else 0)
            mix(if (snap.globalBuildPanelOpen) 1 else 0)
            mix(if (snap.selectedBlueprintId != null) 1 else 0)
            mix(if (snap.cargoSection != null) 1 else 0)
            mix(if (snap.stockpileSection != null) 1 else 0)
            val idleBucket = when {
                !snap.showIdleBuilderBadge || snap.idleBuilderCount <= 0 -> 0
                snap.idleBuilderCount < 10 -> 1
                snap.idleBuilderCount < 100 -> 2
                else -> 3
            }
            mix(idleBucket)
            mix(snap.selectionCard?.statBars?.size ?: -1)
            val chips = snap.typeChips
            mix(chips?.chips?.size ?: -1)
            mix(if ((chips?.overflowCount ?: 0) > 0) 1 else 0)
            val queue = snap.queueSection
            if (queue == null) {
                mix(-1)
            } else {
                var slotMask = 0
                val slots = queue.slots
                for (i in 0 until minOf(5, slots.size)) {
                    if (slots[i].typeId != null) slotMask = slotMask or (1 shl i)
                }
                mix(slotMask)
            }
            return if (h == 0L) 1L else h
        }

        internal fun computeActionStructureSignature(snap: HudActionListSnapshot?): Long {
            if (snap == null || snap.isEmpty) return 0L
            var h = -3750763034362895579L
            fun mix(v: Int) {
                h = (h xor v.toLong()) * 1099511628211L
            }
            mix(if (snap.showCommonBar) 1 else 0)
            mix(if (snap.ownerSubtitle != null) 1 else 0)
            val common = snap.commonCommands
            mix(common.size)
            for (i in common.indices) {
                val c = common[i]
                mix(c.id.hashCode())
                mix(c.hotkey.hashCode())
            }
            val slots = snap.attachmentSlots
            mix(slots.size)
            for (i in slots.indices) {
                mix(slots[i].slotNumber)
            }
            val keys = snap.exclusiveKeys
            mix(keys.size)
            for (i in keys.indices) {
                mix(keys[i].id.hashCode())
                mix(keys[i].hotkeyLabel?.hashCode() ?: 0)
            }
            return if (h == 0L) 1L else h
        }
    }
}
