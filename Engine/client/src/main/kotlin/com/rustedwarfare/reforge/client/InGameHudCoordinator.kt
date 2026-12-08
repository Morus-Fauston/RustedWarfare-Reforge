package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.rustedwarfare.reforge.core.sim.Position

/**
 * Deep module owning the two-tier HUD dirty gate (`HudLayoutDirtyKey` vs lightweight value sync),
 * structural sidebar/action signatures, Z-Order gate (`HudZOrderKey`), selection token caching,
 * and debug overlay refresh (`ENG-P024-006`, preserving `ENG-P023-004` zero-rebuild steady-state gates).
 */
internal class InGameHudCoordinator(
    private val touchControlsProvider: () -> Boolean,
    private val developmentProvider: () -> Boolean,
    private val uiThemeProvider: UiThemeProvider,
    private val fontsProvider: () -> UiFontSet?,
    private val hotspotProfiler: LiveHotspotProfiler,
    private val hudEvents: HudEventStream,
    private val showIdleBuilderBadgeProvider: () -> Boolean = { false },
) {
    internal constructor(
        touchControls: Boolean,
        development: Boolean,
        uiThemeProvider: UiThemeProvider,
        fontsProvider: () -> UiFontSet?,
        hotspotProfiler: LiveHotspotProfiler,
        hudEvents: HudEventStream,
    ) : this(
        touchControlsProvider = { touchControls },
        developmentProvider = { development },
        uiThemeProvider = uiThemeProvider,
        fontsProvider = fontsProvider,
        hotspotProfiler = hotspotProfiler,
        hudEvents = hudEvents,
    )

    private val touchControls: Boolean get() = touchControlsProvider()
    private val development: Boolean get() = developmentProvider()
    private data class SelectionToken(
        val sessionIdentity: Int,
        val generation: Long,
        val selectionRevision: Long,
        val selectedId: String?,
        val selectedTypeId: String?,
        val selectedSlot: Int?,
        val modeRevision: Long,
    )

    private data class HudLayoutDirtyKey(
        val sessionIdentity: Int,
        val generation: Long,
        val stageWidth: Float,
        val stageHeight: Float,
        val worldWidth: Double,
        val worldHeight: Double,
        val language: UiLanguage,
        val themeIdentity: Int,
        val fontsIdentity: Int,
        val hudChromeVisible: Boolean,
        val touchControls: Boolean,
        val isAllAiSpectator: Boolean,
        val spectatorSeatCount: Int,
        val spectatorScoreboardCollapsed: Boolean,
        val paused: Boolean,
        val hudMenuOpen: Boolean,
        val simPaused: Boolean,
        val canSurrender: Boolean,
        val showIdleBuilderBadge: Boolean,
        val showTouchDebugBtn: Boolean,
        val showTouchConsoleBtn: Boolean = false,
        val debugOpen: Boolean,
        val debugHotspots: Boolean,
        val showConsole: Boolean,
        val joystickActive: Boolean,
        val groupBarVisible: Boolean,
        val settlementPhase: SettlementOverlayPhase,
        val surrenderConfirmOpen: Boolean,
        val sidebarStructureSig: Long,
        val actionStructureSig: Long,
        val touchControlPreset: TouchControlPreset = TouchControlPreset.MODERN,
        val touchZoomSliderEnabled: Boolean = false,
        val touchSingleDragMode: TouchSingleDragMode = TouchSingleDragMode.PAN,
        val hasControllableSelection: Boolean = false,
        val hasActiveTargetState: Boolean = false,
        val touchPlacementVisible: Boolean = false,
        val touchPlacementSupportsConfirm: Boolean = false,
        val touchPlacementSupportsContinue: Boolean = false,
        val touchPlacementSupportsLine: Boolean = false,
        val touchPlacementLineActive: Boolean = false,
        val touchPlacementCanClearRally: Boolean = false,
        val touchPlacementConfirmValid: Boolean = false,
        val targetCardInteractiveSig: Int = 0,
        val compactLayout: Boolean = false,
        val minimapDock: MinimapDockPosition = MinimapDockPosition.SIDEBAR_TOP,
        val feedHistoryBtnVisible: Boolean = false,
        val formFactor: DeviceFormFactor = DeviceFormFactor.DESKTOP,
        val safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
    )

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
        val showConsole: Boolean,
        val settingsModalVisible: Boolean,
    )

    private var cachedSelectionToken: SelectionToken? = null
    private var lastHudSnapshot: HudSnapshot? = null
    private var lastHudLayoutKey: HudLayoutDirtyKey? = null
    private var lastZOrderKey: HudZOrderKey? = null
    private var lastConsoleOpenApplied: Boolean? = null
    private var lastConsoleFeedbackApplied: String? = null
    private var lastConsoleLangApplied: UiLanguage? = null
    private val scratchSysBarRect = Rectangle()

    var toFrontCallCountForTest: Long = 0L
        private set

    fun resetPerfCounters(actorsInitialized: Boolean, hudOverlay: InGameHudOverlay?, hudActionPanel: HudActionPanel?) {
        toFrontCallCountForTest = 0L
        if (actorsInitialized) {
            hudOverlay?.resetLayoutRecomputeCountForTest()
            hudActionPanel?.resetLayoutRecomputeCountForTest()
        }
        HudActionTooltipModel.resetConstructedCountForTest()
    }

    fun resetDirtyCaches(clearSnapshot: Boolean = false) {
        if (clearSnapshot) lastHudSnapshot = null
        lastHudLayoutKey = null
        lastZOrderKey = null
        lastConsoleOpenApplied = null
        lastConsoleFeedbackApplied = null
        lastConsoleLangApplied = null
        cachedSelectionToken = null
    }

    fun resetOnActorsCreated() {
        lastHudLayoutKey = null
        lastZOrderKey = null
        lastConsoleOpenApplied = null
        lastConsoleFeedbackApplied = null
        lastConsoleLangApplied = null
        toFrontCallCountForTest = 0L
    }

    fun currentSelectionToken(current: SandboxSession?, modeRevision: Long): Any? {
        if (current == null) {
            cachedSelectionToken = null
            return null
        }
        val selectedUnit = current.unitById(current.selectedId)
        val sid = System.identityHashCode(current)
        val gen = current.generation
        val selRev = current.selectionRevision
        val selId = current.selectedId
        val selType = selectedUnit?.typeId
        val selSlot = selectedUnit?.attachmentOverview?.selectedSlot
        val prev = cachedSelectionToken
        if (prev != null &&
            prev.sessionIdentity == sid &&
            prev.generation == gen &&
            prev.selectionRevision == selRev &&
            prev.selectedId == selId &&
            prev.selectedTypeId == selType &&
            prev.selectedSlot == selSlot &&
            prev.modeRevision == modeRevision
        ) {
            return prev
        }
        return SelectionToken(sid, gen, selRev, selId, selType, selSlot, modeRevision).also {
            cachedSelectionToken = it
        }
    }

    fun updateHud(
        stage: Stage,
        stageWidth: Float,
        stageHeight: Float,
        paused: Boolean,
        generation: Long,
        current: SandboxSession?,
        graphics: SandboxGraphics?,
        scriptedCamera: OfflineCameraController?,
        stepClock: OfflineStepClock,
        lastPacingFrame: OfflinePacingFrame,
        lastFrameMs: Float,
        maxFrameMsWindow: Float,
        lastCursorWorld: Position?,
        activeMapId: String,
        hudMenuOpen: Boolean,
        inMatchSettingsOpen: Boolean,
        commandConsoleOpen: Boolean,
        commandPickError: String?,
        debugLayerState: HudDebugLayerState,
        joystickActive: Boolean,
        hudOverlay: InGameHudOverlay,
        hudActionPanel: HudActionPanel,
        hudGroupBar: HudControlGroupBar,
        hudDebugOverlay: HudDebugOverlay,
        hudConsole: HudSandboxConsole,
        messageFeedOverlay: MatchMessageFeedOverlay,
        settlementOverlay: MatchSettlementOverlay,
        minimapActor: Actor,
        cameraJoystickArea: Actor,
        mapInput: SandboxInput,
        settingsActor: Actor?,
        onCloseCommandConsole: (Long) -> Unit,
        touchLeftControls: TouchHudLeftControls? = null,
        touchPlacementBar: TouchPlacementActionBar? = null,
        userSettings: UserSettings = UserSettings(),
        deviceFormFactor: DeviceFormFactor = if (touchControls) DeviceFormFactor.PHONE else DeviceFormFactor.DESKTOP,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
        minimapColorToggleActor: Actor? = null,
    ) {
        cameraJoystickArea.isVisible = joystickActive
        cameraJoystickArea.setPosition(
            safeInsets.left.coerceAtLeast(0f) + 34f,
            safeInsets.bottom.coerceAtLeast(0f) + 78f,
        )
        if (current?.canDeploy != true) onCloseCommandConsole(generation)
        val showConsole = development && commandConsoleOpen && current?.canDeploy == true
        val lang = UiStrings.currentLanguage
        val consoleFeedback = if (showConsole) (commandPickError ?: checkNotNull(current).sandboxCommandFeedback) else ""
        if (showConsole != lastConsoleOpenApplied ||
            (showConsole && (consoleFeedback != lastConsoleFeedbackApplied || lang != lastConsoleLangApplied))
        ) {
            lastConsoleOpenApplied = showConsole
            lastConsoleFeedbackApplied = consoleFeedback
            lastConsoleLangApplied = lang
            hudConsole.update(
                open = showConsole,
                stageWidth = stageWidth,
                stageHeight = stageHeight,
                feedback = consoleFeedback,
                lang = lang,
            )
        }

        val hudChromeVisible = current != null && !inMatchSettingsOpen
        minimapActor.isVisible = hudChromeVisible
        val hudSnap = if (!inMatchSettingsOpen && current != null) {
            HudSidebarProjection.project(
                session = current,
                menuOpen = hudMenuOpen,
                simPaused = stepClock.isPaused,
                activeRate = stepClock.rate,
                globalBuildPanelOpen = mapInput.globalBuildPanelOpen,
                showIdleBuilderBadge = showIdleBuilderBadgeProvider(),
            )
        } else null
        val worldW = graphics?.projection?.worldWidth ?: 1000.0
        val worldH = graphics?.projection?.worldHeight ?: 1000.0

        val showTouchDebugBtn = development && touchControls && hudChromeVisible
        val showTouchConsoleBtn = development && touchControls && hudChromeVisible && current.canDeploy
        hudEvents.setCameraFollowing(scriptedCamera?.followsUnit == true)

        val activeBlueprintOrConstruction = mapInput.constructionTypeId ?: mapInput.globalBlueprintEffectiveTypeId
        val actionListSnap = if (!inMatchSettingsOpen && !paused && current != null) {
            HudActionProjection.projectActionList(
                session = current,
                activeConstructionTypeId = activeBlueprintOrConstruction,
                reclaimMode = mapInput.reclaimMode,
                repairMode = mapInput.repairMode,
                patrolMode = mapInput.patrolMode,
                activeGroundActionName = mapInput.groundActionName,
                touchControls = touchControls,
                attackMoveMode = mapInput.attackMoveMode,
                guardMode = mapInput.guardMode,
                formationMoveMode = mapInput.formationMoveMode,
                globalBuildPanelOpen = mapInput.globalBuildPanelOpen,
                blueprintCopyMode = mapInput.blueprintCopyMode,
                blueprintRebuildMode = mapInput.blueprintRebuildMode,
                blueprintCancelAreaMode = mapInput.blueprintCancelAreaMode,
            )
        } else null

        val hasActiveTargetState = mapInput.constructionTypeId != null ||
            mapInput.globalBlueprintDesiredTypeId != null ||
            mapInput.blueprintCopyMode ||
            mapInput.blueprintStampMode ||
            mapInput.blueprintRebuildMode ||
            mapInput.blueprintCancelAreaMode ||
            mapInput.reclaimMode ||
            mapInput.repairMode ||
            mapInput.patrolMode ||
            mapInput.attackMoveMode ||
            mapInput.guardMode ||
            mapInput.formationMoveMode ||
            mapInput.groundActionName != null ||
            mapInput.sandboxPick != null
        val targetModeCard = if (hasActiveTargetState && !inMatchSettingsOpen && !paused && !hudMenuOpen && !stepClock.isPaused && current != null) {
            HudActionProjection.projectTargetModeCard(
                session = current,
                constructionTypeId = mapInput.constructionTypeId,
                constructionPreview = mapInput.constructionPreview,
                reclaimMode = mapInput.reclaimMode,
                repairMode = mapInput.repairMode,
                patrolMode = mapInput.patrolMode,
                patrolPointCount = mapInput.patrolPointCount,
                groundActionName = mapInput.groundActionName,
                groundActionPreview = mapInput.groundActionPreview,
                sandboxPick = mapInput.sandboxPick,
                touchControls = touchControls,
                attackMoveMode = mapInput.attackMoveMode,
                guardMode = mapInput.guardMode,
                formationMoveMode = mapInput.formationMoveMode,
                globalBlueprintDesiredTypeId = mapInput.globalBlueprintDesiredTypeId,
                blueprintForceBaseTier = mapInput.blueprintForceBaseTier,
                blueprintCopyMode = mapInput.blueprintCopyMode,
                blueprintStampPreview = mapInput.blueprintStampPreview,
                blueprintRebuildMode = mapInput.blueprintRebuildMode,
                blueprintCancelAreaMode = mapInput.blueprintCancelAreaMode,
                linePlacementPreview = mapInput.touchLinePlacementPreview,
                lineModeActive = mapInput.touchPlacementLineModeActive,
            )
        } else null

        val showActionsSection = actionListSnap != null && !actionListSnap.isEmpty
        val effectiveHudSnap = if (hudSnap != null && hudSnap.showActionsSection != showActionsSection) {
            hudSnap.copy(showActionsSection = showActionsSection)
        } else {
            hudSnap
        }
        lastHudSnapshot = effectiveHudSnap

        val settlementBlocks = settlementOverlay.blocksBattlefieldInput
        val groupBarVisible = hudChromeVisible && !paused && !hudMenuOpen && !stepClock.isPaused &&
            !settlementBlocks && effectiveHudSnap?.isAllAiSpectator != true
        val touchPlacementBarVisible = hudChromeVisible && !paused && !hudMenuOpen && !stepClock.isPaused &&
            !settlementBlocks && effectiveHudSnap?.isAllAiSpectator != true && mapInput.showTouchPlacementBar
        val touchPlacementSupportsConfirm = mapInput.touchPlacementSupportsConfirm
        val touchPlacementSupportsContinue = mapInput.touchPlacementSupportsContinue
        val touchPlacementSupportsLine = mapInput.touchPlacementSupportsLine
        val touchPlacementLineActive = mapInput.touchPlacementLineModeActive
        val touchPlacementCanClearRally = mapInput.touchPlacementCanClearRally
        val touchPlacementConfirmValid = mapInput.touchPlacementConfirmValid
        val targetCardInteractiveSig = targetModeCard?.let { c ->
            var h = if (c.hasInteractiveTouchRow) 1 else 0
            h = 31 * h + (c.blueprintTierActionLabel?.hashCode() ?: 0)
            h = 31 * h + if (c.blueprintForceBaseTier) 1 else 0
            h = 31 * h + if (c.showRebuildViewportAction) 1 else 0
            h = 31 * h + if (c.rebuildViewportEnabled) 1 else 0
            h
        } ?: 0
        val debugOpen = development && debugLayerState.enabled && hudChromeVisible
        val sessionId = if (current != null) System.identityHashCode(current) else 0
        val themeId = System.identityHashCode(uiThemeProvider.currentTheme())
        val fontsId = System.identityHashCode(fontsProvider())
        val compactLayout = userSettings.effectiveHudLayoutDensity(deviceFormFactor) == HudLayoutDensity.COMPACT
        val minimapDock = userSettings.effectiveMinimapDockPosition(deviceFormFactor)
        val feedVisible = hudChromeVisible && !paused && !hudMenuOpen && !settlementBlocks && !showConsole
        val feedHistoryBtnVisible = messageFeedOverlay.willShowHistoryButton(touchControls, feedVisible)
        val safeLeft = safeInsets.left.coerceAtLeast(0f)
        val safeTop = safeInsets.top.coerceAtLeast(0f)
        val safeBottom = safeInsets.bottom.coerceAtLeast(0f)

        val layoutKey = HudLayoutDirtyKey(
            sessionIdentity = sessionId,
            generation = generation,
            stageWidth = stageWidth,
            stageHeight = stageHeight,
            worldWidth = worldW,
            worldHeight = worldH,
            language = lang,
            themeIdentity = themeId,
            fontsIdentity = fontsId,
            hudChromeVisible = hudChromeVisible,
            touchControls = touchControls,
            isAllAiSpectator = effectiveHudSnap?.isAllAiSpectator == true,
            spectatorSeatCount = effectiveHudSnap?.spectatorSeats?.size ?: 0,
            spectatorScoreboardCollapsed = hudOverlay.isSpectatorScoreboardCollapsed,
            paused = paused,
            hudMenuOpen = hudMenuOpen,
            simPaused = stepClock.isPaused,
            canSurrender = effectiveHudSnap?.canSurrender == true,
            showIdleBuilderBadge = effectiveHudSnap?.showIdleBuilderBadge == true,
            showTouchDebugBtn = showTouchDebugBtn,
            showTouchConsoleBtn = showTouchConsoleBtn,
            debugOpen = debugOpen,
            debugHotspots = debugOpen && debugLayerState.showHotspots,
            showConsole = showConsole,
            joystickActive = joystickActive,
            groupBarVisible = groupBarVisible,
            settlementPhase = settlementOverlay.phase,
            surrenderConfirmOpen = settlementOverlay.surrenderConfirmOpen,
            sidebarStructureSig = computeSidebarStructureSignature(effectiveHudSnap),
            actionStructureSig = computeActionStructureSignature(actionListSnap),
            touchControlPreset = userSettings.touchControlPreset,
            touchZoomSliderEnabled = userSettings.touchZoomSliderEnabled,
            touchSingleDragMode = userSettings.touchSingleFingerDragMode,
            hasControllableSelection = current?.hasControllableSelection() == true,
            hasActiveTargetState = hasActiveTargetState,
            touchPlacementVisible = touchPlacementBarVisible,
            touchPlacementSupportsConfirm = touchPlacementSupportsConfirm,
            touchPlacementSupportsContinue = touchPlacementSupportsContinue,
            touchPlacementSupportsLine = touchPlacementSupportsLine,
            touchPlacementLineActive = touchPlacementLineActive,
            touchPlacementCanClearRally = touchPlacementCanClearRally,
            touchPlacementConfirmValid = touchPlacementConfirmValid,
            targetCardInteractiveSig = targetCardInteractiveSig,
            compactLayout = compactLayout,
            minimapDock = minimapDock,
            feedHistoryBtnVisible = feedHistoryBtnVisible,
            formFactor = deviceFormFactor,
            safeInsets = safeInsets,
        )

        val selectionToken = currentSelectionToken(current, mapInput.modeRevision)
        if (layoutKey != lastHudLayoutKey) {
            lastHudLayoutKey = layoutKey
            val sw = stageWidth.coerceAtLeast(1f)
            val sh = stageHeight.coerceAtLeast(1f)
            val minimapWellH = HudSidebarProjection.minimapHeightRef(worldW, worldH, UiTokens.SIDEBAR_WIDTH)
            val prelimLayout = InGameHudOverlay.computeLayout(
                stageW = sw,
                stageH = sh,
                minimapWellH = minimapWellH,
                snapshot = effectiveHudSnap,
                externalActionsH = 0f,
                touchControls = touchControls,
                compact = compactLayout,
                minimapDock = minimapDock,
                safeInsets = safeInsets,
            )
            val sysBarMaxRightX = if (minimapDock == MinimapDockPosition.SIDEBAR_LEFT) {
                prelimLayout.minimapRect.x - 8f
            } else {
                prelimLayout.sidebarLeft - 8f
            }
            val sysBarRect = hudOverlay.measureSystemBarBounds(
                stageHeight = sh,
                hudSnapshot = effectiveHudSnap,
                showTouchDebugButton = showTouchDebugBtn,
                out = scratchSysBarRect,
                maxRightX = sysBarMaxRightX,
                showTouchConsoleButton = showTouchConsoleBtn,
                safeInsets = safeInsets,
            )
            val targetCardRightLimit = if (minimapDock == MinimapDockPosition.SIDEBAR_LEFT) {
                minOf(prelimLayout.sidebarLeft, prelimLayout.minimapRect.x)
            } else {
                prelimLayout.sidebarLeft
            }
            hudActionPanel.update(
                stageWidth = stageWidth,
                stageHeight = stageHeight,
                sidebarLeft = prelimLayout.sidebarLeft,
                actionsTopY = prelimLayout.actionsTopY,
                sidebarWidth = prelimLayout.sidebarWidth,
                actionsMaxHeight = prelimLayout.actionsMaxHeight,
                actionSnapshot = actionListSnap,
                targetModeCard = targetModeCard,
                primaryUnitId = current?.selectedId,
                language = lang,
                selectionToken = selectionToken,
                systemBarRightX = if (hudChromeVisible) sysBarRect.x + sysBarRect.width else 0f,
                systemBarBottomY = if (hudChromeVisible) sysBarRect.y else 0f,
                compactLayout = compactLayout,
                detachedMinimapBottomY = if (minimapDock == MinimapDockPosition.SIDEBAR_LEFT) prelimLayout.minimapRect.y else null,
                safeInsets = safeInsets,
                targetCardRightLimitX = targetCardRightLimit,
            )
            val groupMaxRightX = if (touchPlacementBarVisible) {
                (prelimLayout.sidebarLeft - 220f).coerceAtLeast(safeLeft + UiTokens.SCREEN_MARGIN + 180f)
            } else {
                prelimLayout.sidebarLeft - 8f
            }
            hudGroupBar.update(
                visible = groupBarVisible,
                joystickVisible = !inMatchSettingsOpen && joystickActive,
                countOf = { idx -> current?.groupCount(idx) ?: 0 },
                lang = lang,
                groupCountsRevision = current?.groupCountsRevision ?: 0L,
                maxRightX = groupMaxRightX,
                battlefieldRightX = prelimLayout.sidebarLeft,
                safeLeft = safeLeft,
                safeBottom = safeBottom,
            )
            settlementOverlay.updateLayout(
                stageWidth = stageWidth,
                stageHeight = stageHeight,
                sysBarBottomY = sysBarRect.y,
                mapName = activeMapId,
                session = if (hudChromeVisible) current else null,
                lang = lang,
            )
            refreshDebugOverlay(
                current = current,
                graphics = graphics,
                debugLayerState = debugLayerState,
                stepClock = stepClock,
                lastPacingFrame = lastPacingFrame,
                lastFrameMs = lastFrameMs,
                maxFrameMsWindow = maxFrameMsWindow,
                lastCursorWorld = lastCursorWorld,
                activeMapId = activeMapId,
                stageWidth = stageWidth,
                stageHeight = stageHeight,
                paused = paused,
                sysBarBottomY = sysBarRect.y,
                hudDebugOverlay = hudDebugOverlay,
                safeInsets = safeInsets,
            )
            val debugBottomY = if (debugOpen) hudDebugOverlay.leftColumnBottomY else null
            val hasTouchSlider = touchControls && userSettings.touchZoomSliderEnabled
            val touchColumnX = safeLeft + if (hasTouchSlider) UiTokens.SCREEN_MARGIN + TouchHudLeftControls.SLIDER_HIT_WIDTH + 6f else UiTokens.SCREEN_MARGIN
            val bottomFeedClearance = safeBottom + when {
                joystickActive -> 200f
                hudGroupBar.isVisible && touchControls -> 66f
                hudGroupBar.isVisible -> 56f
                else -> 12f
            }
            val leftFeedClearance = if (touchControls) touchColumnX else safeLeft + 12f
            val feedMaxTopY = if (debugBottomY != null && debugBottomY < stageHeight) {
                (debugBottomY - 10f).coerceAtLeast(bottomFeedClearance + MatchMessageFeedOverlay.ROW_HEIGHT + 8f)
            } else {
                (stageHeight - safeTop - 56f).coerceAtLeast(bottomFeedClearance + MatchMessageFeedOverlay.ROW_HEIGHT + 8f)
            }
            messageFeedOverlay.updateLayout(
                stageWidth = stageWidth,
                stageHeight = stageHeight,
                bottomClearanceY = bottomFeedClearance,
                sidebarLeftX = prelimLayout.sidebarLeft,
                visible = feedVisible,
                lang = lang,
                leftClearanceX = leftFeedClearance,
                maxTopY = feedMaxTopY,
            )
            val capsulesBottomY = if (touchControls && messageFeedOverlay.isHistoryButtonVisible) {
                bottomFeedClearance + TouchHudLeftControls.CAPSULE_HEIGHT + TouchHudLeftControls.CAPSULE_GAP
            } else {
                bottomFeedClearance
            }
            touchLeftControls?.update(
                visible = hudChromeVisible && !paused && !hudMenuOpen && !stepClock.isPaused && !settlementBlocks && effectiveHudSnap?.isAllAiSpectator != true,
                touchControls = touchControls,
                stageWidth = stageWidth,
                stageHeight = stageHeight,
                sysBarBottomY = sysBarRect.y,
                debugBottomY = debugBottomY,
                joystickActive = joystickActive,
                groupBarVisible = groupBarVisible,
                hasControllableSelection = current?.hasControllableSelection() == true,
                hasActiveTargetState = hasActiveTargetState,
                settings = userSettings,
                language = lang,
                capsulesBottomY = capsulesBottomY,
                safeInsets = safeInsets,
            )
            touchPlacementBar?.update(
                visible = touchPlacementBarVisible,
                touchControls = touchControls,
                stageWidth = stageWidth,
                stageHeight = stageHeight,
                sidebarLeftX = prelimLayout.sidebarLeft,
                supportsContinue = touchPlacementSupportsContinue,
                supportsLine = touchPlacementSupportsLine,
                lineModeActive = touchPlacementLineActive,
                canClearRally = touchPlacementCanClearRally,
                confirmValid = touchPlacementConfirmValid,
                language = lang,
                supportsConfirm = touchPlacementSupportsConfirm,
                safeBottom = safeBottom,
            )
            val noticesBelowY = computeNoticesBelowY(debugOpen, hudDebugOverlay, settlementOverlay, hudOverlay)
            hudOverlay.update(
                stageWidth = stageWidth,
                stageHeight = stageHeight,
                worldWidth = worldW,
                worldHeight = worldH,
                hudSnapshot = effectiveHudSnap,
                eventStream = hudEvents,
                externalActionsHeight = hudActionPanel.occupiedHeight,
                showTouchDebugButton = showTouchDebugBtn,
                debugLayerEnabled = debugOpen,
                noticesStartBelowY = noticesBelowY,
                debugOverlayBottomY = debugBottomY,
                showTouchConsoleButton = showTouchConsoleBtn,
                consoleOpen = showConsole,
                compactLayout = compactLayout,
                minimapDock = minimapDock,
                safeInsets = safeInsets,
            )
        } else {
            hudActionPanel.syncModels(
                actionSnapshot = actionListSnap,
                targetModeCard = targetModeCard,
                primaryUnitId = current?.selectedId,
                language = lang,
                selectionToken = selectionToken,
            )
            val groupMaxRightX = if (touchPlacementBarVisible) {
                (hudOverlay.layout.sidebarLeft - 220f).coerceAtLeast(safeLeft + UiTokens.SCREEN_MARGIN + 180f)
            } else {
                hudOverlay.layout.sidebarLeft - 8f
            }
            hudGroupBar.update(
                visible = groupBarVisible,
                joystickVisible = !inMatchSettingsOpen && joystickActive,
                countOf = { idx -> current?.groupCount(idx) ?: 0 },
                lang = lang,
                groupCountsRevision = current?.groupCountsRevision ?: 0L,
                maxRightX = groupMaxRightX,
                battlefieldRightX = hudOverlay.layout.sidebarLeft,
                safeLeft = safeLeft,
                safeBottom = safeBottom,
            )
            if (settlementOverlay.phase != SettlementOverlayPhase.HIDDEN || settlementOverlay.surrenderConfirmOpen) {
                settlementOverlay.updateLayout(
                    stageWidth = stageWidth,
                    stageHeight = stageHeight,
                    sysBarBottomY = hudOverlay.layout.systemBarRect.y,
                    mapName = activeMapId,
                    session = if (hudChromeVisible) current else null,
                    lang = lang,
                )
            }
            if (debugOpen) {
                refreshDebugOverlay(
                    current = current,
                    graphics = graphics,
                    debugLayerState = debugLayerState,
                    stepClock = stepClock,
                    lastPacingFrame = lastPacingFrame,
                    lastFrameMs = lastFrameMs,
                    maxFrameMsWindow = maxFrameMsWindow,
                    lastCursorWorld = lastCursorWorld,
                    activeMapId = activeMapId,
                    stageWidth = stageWidth,
                    stageHeight = stageHeight,
                    paused = paused,
                    sysBarBottomY = hudOverlay.layout.systemBarRect.y,
                    hudDebugOverlay = hudDebugOverlay,
                    safeInsets = safeInsets,
                )
            }
            val hasTouchSlider = touchControls && userSettings.touchZoomSliderEnabled
            val touchColumnX = safeLeft + if (hasTouchSlider) UiTokens.SCREEN_MARGIN + TouchHudLeftControls.SLIDER_HIT_WIDTH + 6f else UiTokens.SCREEN_MARGIN
            val bottomFeedClearance = safeBottom + when {
                joystickActive -> 200f
                hudGroupBar.isVisible && touchControls -> 66f
                hudGroupBar.isVisible -> 56f
                else -> 12f
            }
            val leftFeedClearance = if (touchControls) touchColumnX else safeLeft + 12f
            val fastDebugBottomY = if (debugOpen) hudDebugOverlay.leftColumnBottomY else null
            val feedMaxTopY = if (fastDebugBottomY != null && fastDebugBottomY < stageHeight) {
                (fastDebugBottomY - 10f).coerceAtLeast(bottomFeedClearance + MatchMessageFeedOverlay.ROW_HEIGHT + 8f)
            } else {
                (stageHeight - safeTop - 56f).coerceAtLeast(bottomFeedClearance + MatchMessageFeedOverlay.ROW_HEIGHT + 8f)
            }
            messageFeedOverlay.updateLayout(
                stageWidth = stageWidth,
                stageHeight = stageHeight,
                bottomClearanceY = bottomFeedClearance,
                sidebarLeftX = hudOverlay.layout.sidebarLeft,
                visible = feedVisible,
                lang = lang,
                leftClearanceX = leftFeedClearance,
                maxTopY = feedMaxTopY,
            )
            val noticesBelowY = computeNoticesBelowY(debugOpen, hudDebugOverlay, settlementOverlay, hudOverlay)
            hudOverlay.syncValues(
                hudSnapshot = effectiveHudSnap,
                eventStream = hudEvents,
                debugLayerEnabled = debugOpen,
                noticesStartBelowY = noticesBelowY,
                consoleOpen = showConsole,
            )
        }

        syncZOrderIfNeeded(
            stage = stage,
            current = current,
            sessionId = sessionId,
            generation = generation,
            settlementBlocks = settlementBlocks,
            hudMenuOpen = hudMenuOpen,
            simPaused = stepClock.isPaused,
            inMatchSettingsOpen = inMatchSettingsOpen,
            debugOpen = debugOpen,
            showConsole = showConsole,
            hudOverlay = hudOverlay,
            cameraJoystickArea = cameraJoystickArea,
            minimapActor = minimapActor,
            hudDebugOverlay = hudDebugOverlay,
            hudGroupBar = hudGroupBar,
            messageFeedOverlay = messageFeedOverlay,
            settlementOverlay = settlementOverlay,
            hudActionPanel = hudActionPanel,
            hudConsole = hudConsole,
            settingsActor = settingsActor,
            touchLeftControls = touchLeftControls,
            touchPlacementBar = touchPlacementBar,
            minimapColorToggleActor = minimapColorToggleActor,
        )
    }

    private fun computeNoticesBelowY(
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

    private fun syncZOrderIfNeeded(
        stage: Stage,
        current: SandboxSession?,
        sessionId: Int,
        generation: Long,
        settlementBlocks: Boolean,
        hudMenuOpen: Boolean,
        simPaused: Boolean,
        inMatchSettingsOpen: Boolean,
        debugOpen: Boolean,
        showConsole: Boolean,
        hudOverlay: InGameHudOverlay,
        cameraJoystickArea: Actor,
        minimapActor: Actor,
        hudDebugOverlay: HudDebugOverlay,
        hudGroupBar: HudControlGroupBar,
        messageFeedOverlay: MatchMessageFeedOverlay,
        settlementOverlay: MatchSettlementOverlay,
        hudActionPanel: HudActionPanel,
        hudConsole: HudSandboxConsole,
        settingsActor: Actor?,
        touchLeftControls: Actor? = null,
        touchPlacementBar: Actor? = null,
        minimapColorToggleActor: Actor? = null,
    ) = syncZOrderActors(
        stage = stage,
        hasSession = current != null,
        sessionId = sessionId,
        generation = generation,
        settlementBlocks = settlementBlocks,
        hudMenuOpen = hudMenuOpen,
        simPaused = simPaused,
        inMatchSettingsOpen = inMatchSettingsOpen,
        debugOpen = debugOpen,
        showConsole = showConsole,
        hudOverlay = hudOverlay,
        cameraJoystickArea = cameraJoystickArea,
        minimapActor = minimapActor,
        hudDebugOverlay = hudDebugOverlay,
        hudGroupBar = hudGroupBar,
        messageFeedOverlay = messageFeedOverlay,
        settlementOverlay = settlementOverlay,
        actionCommonActor = hudActionPanel.commonActor,
        actionScrollActor = hudActionPanel.scrollActor,
        actionFloatingActor = hudActionPanel.floatingActor,
        hudConsole = hudConsole,
        settingsActor = settingsActor,
        touchLeftControls = touchLeftControls,
        touchPlacementBar = touchPlacementBar,
        minimapColorToggleActor = minimapColorToggleActor,
    )

    internal fun syncZOrderActors(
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
            if (minimapColorToggleActor != null && minimapColorToggleActor.isVisible) {
                bringAbove(minimapColorToggleActor, mz)
            }
        } else {
            var z = hudOverlay.zIndex
            z = bringAbove(minimapActor, z)
            if (minimapColorToggleActor != null && minimapColorToggleActor.isVisible) {
                z = bringAbove(minimapColorToggleActor, z)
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

    private fun refreshDebugOverlay(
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
    ) {
        if (!development || !debugLayerState.enabled || current == null || !current.isOpen) {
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
        val snap = HudDebugProjection.project(current, graphics?.projection, debugLayerState, metrics, stageWidth, touchControls = touchControls)
        hudDebugOverlay.update(stageWidth, stageHeight, sysBarBottomY, snap, safeInsets)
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
            }
            return if (h == 0L) 1L else h
        }
    }
}
