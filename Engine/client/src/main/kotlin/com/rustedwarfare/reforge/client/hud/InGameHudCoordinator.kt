package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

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
        val isMultiWorld: Boolean = false,
        val activeWorldId: String = "",
        val activeWorldRevision: Long = 0L,
        val ownUnitsPresenceRevision: Long = 0L,
        val isReplaySession: Boolean = false,
        val replaySpeedOrdinal: Int = 1,
        val replayEnded: Boolean = false,
        val replayChartOpen: Boolean = false,
        val directorDrawerOpen: Boolean = false,
        val directorFollowEnabled: Boolean = false,
        val directorKeyframeCount: Int = 0,
        val cinemaModeEnabled: Boolean = false,
        val cinemaHideMapText: Boolean = false,
        val spectatorPerspectiveId: String? = null,
        val keyBindingsHash: Int = 0,
        val colorblindPalette: Boolean = false,
    )

    private val zOrderSync = HudZOrderSynchronizer(touchControlsProvider, developmentProvider, hotspotProfiler)

    private var cachedSelectionToken: SelectionToken? = null
    private var lastHudSnapshot: HudSnapshot? = null
    private var lastHudLayoutKey: HudLayoutDirtyKey? = null
    private var lastConsoleOpenApplied: Boolean? = null
    private var lastConsoleFeedbackApplied: String? = null
    private var lastConsoleLangApplied: UiLanguage? = null
    private var lastForwardedCohortEventStep: Long = -1L
    private var lastForwardedCohortEventMissionId: Long = -1L
    private var lastForwardedCohortEventKind: com.rustedwarfare.reforge.core.sim.CohortMissionEventKind? = null
    private val scratchSysBarRect = Rectangle()

    val toFrontCallCountForTest: Long
        get() = zOrderSync.toFrontCallCountForTest

    fun resetPerfCounters(actorsInitialized: Boolean, hudOverlay: InGameHudOverlay?, hudActionPanel: HudActionPanel?) {
        zOrderSync.resetPerfCounters()
        if (actorsInitialized) {
            hudOverlay?.resetLayoutRecomputeCountForTest()
            hudActionPanel?.resetLayoutRecomputeCountForTest()
        }
        HudActionTooltipModel.resetConstructedCountForTest()
    }

    fun resetDirtyCaches(clearSnapshot: Boolean = false) {
        if (clearSnapshot) lastHudSnapshot = null
        lastHudLayoutKey = null
        zOrderSync.resetDirtyState()
        lastConsoleOpenApplied = null
        lastConsoleFeedbackApplied = null
        lastConsoleLangApplied = null
        lastForwardedCohortEventStep = -1L
        lastForwardedCohortEventMissionId = -1L
        lastForwardedCohortEventKind = null
        cachedSelectionToken = null
    }

    fun resetOnActorsCreated() {
        lastHudLayoutKey = null
        zOrderSync.resetDirtyState()
        lastConsoleOpenApplied = null
        lastConsoleFeedbackApplied = null
        lastConsoleLangApplied = null
        zOrderSync.resetPerfCounters()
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
        hudSubWorldBar: HudSubWorldSwitchBar? = null,
        hudReplayBar: com.rustedwarfare.reforge.client.replay.HudReplayControlBar? = null,
        hudReplayChartOverlay: MatchTimelineChartPanel? = null,
        replayChartOpen: Boolean = false,
        hudReplayDirectorDrawer: com.rustedwarfare.reforge.client.replay.HudReplayDirectorDrawer? = null,
        hudCinemaRestoreCorner: HudCinemaRestoreCorner? = null,
        directorController: com.rustedwarfare.reforge.client.replay.ReplayDirectorController? = null,
    ) {
        val cinemaMode = directorController?.cinemaModeEnabled == true
        cameraJoystickArea.isVisible = joystickActive && !cinemaMode
        cameraJoystickArea.setPosition(
            safeInsets.left.coerceAtLeast(0f) + 34f,
            safeInsets.bottom.coerceAtLeast(0f) + 78f,
        )
        if (current?.canDeploy != true) onCloseCommandConsole(generation)
        val effectiveDev = development || current?.developerMode == true
        val showConsole = effectiveDev && commandConsoleOpen && current?.canDeploy == true && !cinemaMode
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

        val hudChromeVisible = current != null && !inMatchSettingsOpen && !cinemaMode
        minimapActor.isVisible = hudChromeVisible
        hudOverlay.isVisible = hudChromeVisible
        val hudSnap = if (hudChromeVisible) {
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

        val showTouchDebugBtn = effectiveDev && touchControls && hudChromeVisible
        val showTouchConsoleBtn = effectiveDev && touchControls && hudChromeVisible && current.canDeploy
        hudEvents.setCameraFollowing(scriptedCamera?.followsUnit == true)
        if (current != null && !inMatchSettingsOpen) {
            forwardCohortMissionEvents(current, lang)
            val obs = current.observation
            val dt = if (Gdx.graphics != null) Gdx.graphics.deltaTime else (1f / 60f)
            hudOverlay.syncTacticalBanner(
                deltaSeconds = dt,
                messages = obs.authoritativeMessages,
                objectives = obs.objectives,
                messageStreamState = messageFeedOverlay.streamState,
                isMultiWorld = current.isMultiWorld,
                sessionIdentity = System.identityHashCode(current),
                screenTexts = obs.screenTexts,
            )
        } else if (current == null) {
            hudOverlay.tacticalBannerOverlay.reset()
            hudOverlay.screenTextOverlay.reset()
        }

        val activeBlueprintOrConstruction = mapInput.constructionTypeId ?: mapInput.globalBlueprintEffectiveTypeId
        val actionListSnap = if (hudChromeVisible && !paused) {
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
                formationDeployMode = mapInput.formationDeployMode,
                rallyWaitMode = mapInput.rallyWaitMode,
                globalBuildPanelOpen = mapInput.globalBuildPanelOpen,
                blueprintCopyMode = mapInput.blueprintCopyMode,
                blueprintRebuildMode = mapInput.blueprintRebuildMode,
                blueprintCancelAreaMode = mapInput.blueprintCancelAreaMode,
                keyBindings = userSettings.keyBindings,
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
            mapInput.formationDeployMode ||
            mapInput.rallyWaitMode ||
            mapInput.groundActionName != null ||
            mapInput.sandboxPick != null
        val targetModeCard = if (hasActiveTargetState && hudChromeVisible && !paused && !hudMenuOpen && !stepClock.isPaused) {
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
                formationDeployState = mapInput.formationDeployState,
                rallyWaitState = mapInput.rallyWaitState,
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
        val touchFormationControls = mapInput.isTouchFormationDeployMode
        val touchFormationSpacingLabel = mapInput.formationDeployState?.spacingTier?.let { tier ->
            when (tier) {
                com.rustedwarfare.reforge.core.sim.FormationSpacingTier.TIGHT -> UiStrings.get("hud.formation.spacing.tight", lang)
                com.rustedwarfare.reforge.core.sim.FormationSpacingTier.STANDARD -> UiStrings.get("hud.formation.spacing.standard", lang)
                com.rustedwarfare.reforge.core.sim.FormationSpacingTier.LOOSE -> UiStrings.get("hud.formation.spacing.loose", lang)
            }
        } ?: ""
        val touchRallyControls = mapInput.isTouchRallyWaitMode
        val touchRallyTierLabel = mapInput.rallyWaitState?.tier?.let { tier ->
            when (tier) {
                com.rustedwarfare.reforge.core.sim.RallyThresholdTier.FAST_60 -> UiStrings.get("hud.rally.tierShort.fast60", lang)
                com.rustedwarfare.reforge.core.sim.RallyThresholdTier.STANDARD_85 -> UiStrings.get("hud.rally.tierShort.standard85", lang)
                com.rustedwarfare.reforge.core.sim.RallyThresholdTier.FULL_100 -> UiStrings.get("hud.rally.tierShort.full100", lang)
            }
        } ?: ""
        val targetCardInteractiveSig = (targetModeCard?.let { c ->
            var h = if (c.hasInteractiveTouchRow) 1 else 0
            h = 31 * h + (c.blueprintTierActionLabel?.hashCode() ?: 0)
            h = 31 * h + if (c.blueprintForceBaseTier) 1 else 0
            h = 31 * h + if (c.showRebuildViewportAction) 1 else 0
            h = 31 * h + if (c.rebuildViewportEnabled) 1 else 0
            h
        } ?: 0) * 31 +
            (if (touchFormationControls) 1 else 0) * 7 +
            touchFormationSpacingLabel.hashCode() +
            (if (touchRallyControls) 3 else 0) * 13 +
            touchRallyTierLabel.hashCode()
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
            isMultiWorld = current?.isMultiWorld == true,
            activeWorldId = current?.activeWorldId.orEmpty(),
            activeWorldRevision = current?.activeWorldRevision ?: 0L,
            ownUnitsPresenceRevision = current?.ownUnitsPresenceRevision ?: 0L,
            isReplaySession = current?.isReplaySession == true,
            replaySpeedOrdinal = current?.replayController?.speed?.ordinal ?: 1,
            replayEnded = current?.replayController?.ended == true,
            replayChartOpen = replayChartOpen && current?.isReplaySession == true && !cinemaMode,
            directorDrawerOpen = directorController?.drawerOpen == true && current?.isReplaySession == true && !cinemaMode,
            directorFollowEnabled = directorController?.followEnabled == true,
            directorKeyframeCount = directorController?.track?.keyframes?.size ?: 0,
            cinemaModeEnabled = cinemaMode,
            cinemaHideMapText = directorController?.cinemaHideMapText == true,
            spectatorPerspectiveId = current?.spectatorViewPlayerId,
            keyBindingsHash = userSettings.keyBindings.hashCode(),
            colorblindPalette = userSettings.colorblindPalette,
        )

        val selectionToken = currentSelectionToken(current, mapInput.modeRevision)
        if (layoutKey != lastHudLayoutKey) {
            lastHudLayoutKey = layoutKey
            zOrderSync.applyFullHudLayout(
                stageWidth, stageHeight, paused, current, graphics, stepClock, lastPacingFrame, lastFrameMs, maxFrameMsWindow,
                lastCursorWorld, activeMapId, hudMenuOpen, inMatchSettingsOpen, debugLayerState, joystickActive, hudOverlay,
                hudActionPanel, hudGroupBar, hudDebugOverlay, messageFeedOverlay, settlementOverlay, touchLeftControls,
                touchPlacementBar, userSettings, safeInsets, lang, worldW, worldH, hudChromeVisible, showTouchDebugBtn,
                showTouchConsoleBtn, showConsole, debugOpen, effectiveHudSnap, actionListSnap, targetModeCard, selectionToken,
                groupBarVisible, settlementBlocks, hasActiveTargetState, touchPlacementBarVisible, touchPlacementSupportsConfirm,
                touchPlacementSupportsContinue, touchPlacementSupportsLine, touchPlacementLineActive, touchPlacementCanClearRally,
                touchPlacementConfirmValid, compactLayout, minimapDock, feedVisible, safeLeft, safeTop, safeBottom,
                scratchSysBarRect, hudEvents,
                touchPlacementSupportsFormationControls = touchFormationControls,
                touchPlacementFormationSpacingLabel = touchFormationSpacingLabel,
                touchPlacementSupportsRallyControls = touchRallyControls,
                touchPlacementRallyTierLabel = touchRallyTierLabel,
                hudSubWorldBar = hudSubWorldBar, hudReplayBar = hudReplayBar,
                hudReplayChartOverlay = hudReplayChartOverlay,
                replayChartOpen = replayChartOpen,
                hudReplayDirectorDrawer = hudReplayDirectorDrawer,
                hudCinemaRestoreCorner = hudCinemaRestoreCorner,
                directorController = directorController,
            )
        } else {
            zOrderSync.applyLightweightHudSync(
                stageWidth, stageHeight, paused, current, graphics, stepClock, lastPacingFrame, lastFrameMs, maxFrameMsWindow,
                lastCursorWorld, activeMapId, inMatchSettingsOpen, debugLayerState, joystickActive, hudOverlay, hudActionPanel,
                hudGroupBar, hudDebugOverlay, messageFeedOverlay, settlementOverlay, userSettings, safeInsets, lang,
                hudChromeVisible, showConsole, debugOpen, effectiveHudSnap, actionListSnap, targetModeCard, selectionToken,
                groupBarVisible, touchPlacementBarVisible, feedVisible, safeLeft, safeTop, safeBottom, hudEvents,
                hudSubWorldBar = hudSubWorldBar, hudReplayBar = hudReplayBar,
                hudReplayChartOverlay = hudReplayChartOverlay,
                replayChartOpen = replayChartOpen,
                hudReplayDirectorDrawer = hudReplayDirectorDrawer,
                directorController = directorController,
            )
        }

        syncZOrderIfNeeded(
            stage = stage,
            current = current,
            sessionId = sessionId,
            generation = generation,
            settlementBlocks = settlementBlocks,
            hudMenuOpen = hudMenuOpen,
            simPaused = stepClock.isPaused && current?.isReplaySession != true,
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
            hudSubWorldBar = hudSubWorldBar,
            hudReplayBar = hudReplayBar,
            hudReplayChartOverlay = hudReplayChartOverlay,
            hudReplayDirectorDrawer = hudReplayDirectorDrawer,
            hudCinemaRestoreCorner = hudCinemaRestoreCorner,
        )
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
        hudSubWorldBar: Actor? = null,
        hudReplayBar: Actor? = null,
        hudReplayChartOverlay: Actor? = null,
        hudReplayDirectorDrawer: Actor? = null,
        hudCinemaRestoreCorner: Actor? = null,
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
        hudSubWorldBar = hudSubWorldBar,
        hudReplayBar = hudReplayBar,
        hudReplayChartOverlay = hudReplayChartOverlay,
        hudReplayDirectorDrawer = hudReplayDirectorDrawer,
        hudCinemaRestoreCorner = hudCinemaRestoreCorner,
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
        hudSubWorldBar: Actor? = null,
        hudReplayBar: Actor? = null,
        hudReplayChartOverlay: Actor? = null,
        hudReplayDirectorDrawer: Actor? = null,
        hudCinemaRestoreCorner: Actor? = null,
    ) = zOrderSync.syncZOrderActors(
        stage = stage,
        hasSession = hasSession,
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
        actionCommonActor = actionCommonActor,
        actionScrollActor = actionScrollActor,
        actionFloatingActor = actionFloatingActor,
        hudConsole = hudConsole,
        settingsActor = settingsActor,
        touchLeftControls = touchLeftControls,
        touchPlacementBar = touchPlacementBar,
        minimapColorToggleActor = minimapColorToggleActor,
        hudSubWorldBar = hudSubWorldBar,
        hudReplayBar = hudReplayBar,
        hudReplayChartOverlay = hudReplayChartOverlay,
        hudReplayDirectorDrawer = hudReplayDirectorDrawer,
        hudCinemaRestoreCorner = hudCinemaRestoreCorner,
    )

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
    ) = zOrderSync.refreshDebugOverlay(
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
        sysBarBottomY = sysBarBottomY,
        hudDebugOverlay = hudDebugOverlay,
        safeInsets = safeInsets,
    )

    private fun forwardCohortMissionEvents(current: SandboxSession, lang: UiLanguage) {
        val ev = current.observation.cohortMissionEvents.lastOrNull() ?: return
        if (ev.stepIndex == lastForwardedCohortEventStep &&
            ev.missionId == lastForwardedCohortEventMissionId &&
            ev.kind == lastForwardedCohortEventKind
        ) {
            return
        }
        lastForwardedCohortEventStep = ev.stepIndex
        lastForwardedCohortEventMissionId = ev.missionId
        lastForwardedCohortEventKind = ev.kind
        val text = HudSidebarProjection.formatCohortMissionEvent(ev, lang) ?: return
        hudEvents.pushInfo(text)
    }

    companion object {
        internal fun computeSidebarStructureSignature(snap: HudSnapshot?): Long =
            HudZOrderSynchronizer.computeSidebarStructureSignature(snap)

        internal fun computeActionStructureSignature(snap: HudActionListSnapshot?): Long =
            HudZOrderSynchronizer.computeActionStructureSignature(snap)
    }
}
