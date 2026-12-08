package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputProcessor
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.scenes.scene2d.utils.ScissorStack
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.SandboxCommandReceipt
import com.rustedwarfare.reforge.core.sim.SimulationKernelWarmup
import java.nio.file.Path

/**
 * Dedicated in-game match host coordinating [InGameSimulationDriver], [InGameHudCoordinator],
 * [InGameShortcutRouter], [HudCommandDispatcher], Scene2D match actors, and battlefield rendering
 * (`ENG-P024-006`).
 */
internal class InGameMatchScreen(
    private val host: ClientHostPort,
) {
    internal constructor(
        touchControls: Boolean,
        development: Boolean,
        evidence: ClientEvidence,
        soundFactory: PlaybackSoundFactory,
        hotspotProfiler: LiveHotspotProfiler,
        hotspotSummaryPath: Path?,
        uiThemeProvider: UiThemeProvider,
        fontsProvider: () -> UiFontSet?,
        fallbackFontProvider: () -> BitmapFont,
        commandIconProvider: (String) -> TextureRegion?,
        effectiveAudioVolumeProvider: () -> Float,
        userSettingsProvider: () -> UserSettings = { UserSettings() },
        touchCameraJoystickEnabledProvider: (SandboxSession?) -> Boolean,
        onRequestRestartMatch: () -> Unit,
        onRequestLeaveMatch: () -> Unit,
        onOpenInMatchSettings: () -> Unit,
        onCloseInMatchSettings: () -> Unit,
        onCloseOutGameDropdowns: () -> Boolean,
        hasActiveShellModal: () -> Boolean,
        onCloseShellModal: () -> Unit,
        onHudDirty: () -> Unit,
    ) : this(
        object : ClientHostPort {
            override val touchControls: Boolean = touchControls
            override val development: Boolean = development
            override val evidence: ClientEvidence = evidence
            override val soundFactory: PlaybackSoundFactory = soundFactory
            override val hotspotProfiler: LiveHotspotProfiler = hotspotProfiler
            override val hotspotSummaryPath: Path? = hotspotSummaryPath
            override fun currentUiTheme(): UiTheme = uiThemeProvider.currentTheme()
            override fun currentFonts(): UiFontSet? = fontsProvider()
            override fun fallbackFont(): BitmapFont = fallbackFontProvider()
            override fun commandIcon(name: String): TextureRegion? = commandIconProvider(name)
            override fun effectiveAudioVolume(): Float = effectiveAudioVolumeProvider()
            override fun currentUserSettings(): UserSettings = userSettingsProvider()
            override fun isTouchCameraJoystickEnabled(activeSession: SandboxSession?): Boolean =
                touchCameraJoystickEnabledProvider(activeSession)
            override fun requestRestartMatch() = onRequestRestartMatch()
            override fun requestLeaveMatch() = onRequestLeaveMatch()
            override fun openInMatchSettings() = onOpenInMatchSettings()
            override fun closeInMatchSettings() = onCloseInMatchSettings()
            override fun closeOutGameDropdowns(): Boolean = onCloseOutGameDropdowns()
            override fun hasActiveShellModal(): Boolean = hasActiveShellModal()
            override fun closeShellModal() = onCloseShellModal()
            override fun notifyHudStateMutated() = onHudDirty()
        },
    )

    private val touchControls: Boolean get() = host.touchControls
    private val development: Boolean get() = host.development
    /** Effective in-match developer mode: process-level `--development true` OR per-match `更多设置 -> 开发者模式 = 开` (`ENG-P025-005`). */
    val effectiveDeveloperMode: Boolean get() = development || session?.developerMode == true
    private val evidence: ClientEvidence get() = host.evidence
    private val soundFactory: PlaybackSoundFactory get() = host.soundFactory
    private val hotspotProfiler: LiveHotspotProfiler get() = host.hotspotProfiler
    private val hotspotSummaryPath: Path? get() = host.hotspotSummaryPath
    private val uiThemeProvider: UiThemeProvider = UiThemeProvider { host.currentUiTheme() }
    private val fontsProvider: () -> UiFontSet? = { host.currentFonts() }
    private val fallbackFontProvider: () -> BitmapFont = { host.fallbackFont() }
    private val commandIconProvider: (String) -> TextureRegion? = { host.commandIcon(it) }
    private val effectiveAudioVolumeProvider: () -> Float = { host.effectiveAudioVolume() }
    private val userSettingsProvider: () -> UserSettings = { host.currentUserSettings() }
    private val touchCameraJoystickEnabledProvider: (SandboxSession?) -> Boolean = { host.isTouchCameraJoystickEnabled(it) }
    private val onRequestRestartMatch: () -> Unit = { host.requestRestartMatch() }
    private val onRequestLeaveMatch: () -> Unit = { host.requestLeaveMatch() }
    private val onOpenInMatchSettings: () -> Unit = { host.openInMatchSettings() }
    private val onCloseInMatchSettings: () -> Unit = { host.closeInMatchSettings() }
    private val onCloseOutGameDropdowns: () -> Boolean = { host.closeOutGameDropdowns() }
    private val hasActiveShellModal: () -> Boolean = { host.hasActiveShellModal() }
    private val onCloseShellModal: () -> Unit = { host.closeShellModal() }
    private val onHudDirty: () -> Unit = { host.notifyHudStateMutated() }

    var session: SandboxSession? = null
        private set
    var graphics: SandboxGraphics? = null
        private set
    var activeVisuals: PreparedVisualAssets? = null
    private var sounds: SoundPlayback? = null
    internal val uiAudio: ClientUiAudioRouter = ClientUiAudioRouter(
        soundFactory = soundFactory,
        effectiveVolumeProvider = effectiveAudioVolumeProvider,
        evidence = evidence,
    )
    internal val messageStreamState: MatchMessageStreamState = MatchMessageStreamState()
    private var scriptedCamera: OfflineCameraController? = null
    private var suspendedCamera: MapCamera? = null
    private val cameraJoystick = FixedCameraJoystick()
    internal val touchOwnership = TouchPointerOwnership()
    private var minimapCapturedPointer: Int = -1
    private var minimapTouchPressX: Float = 0f
    private var minimapTouchPressY: Float = 0f
    private var minimapTouchPressWorld: Position? = null
    private var minimapTouchHoldElapsed: Float = 0f
    private var minimapTouchDragging: Boolean = false
    private var minimapTouchLongPressFired: Boolean = false
    private var minimapPulseWorld: Position? = null
    private var minimapPulseElapsed: Float = -1f

    private fun resetMinimapTouchState() {
        minimapCapturedPointer = -1
        minimapTouchPressWorld = null
        minimapTouchHoldElapsed = 0f
        minimapTouchDragging = false
        minimapTouchLongPressFired = false
    }

    private fun triggerMinimapPulse(world: Position) {
        minimapPulseWorld = world
        minimapPulseElapsed = 0f
    }

    val hudEvents = HudEventStream()
    var hudMenuOpen = false
        private set
    var inMatchSettingsOpen = false
    var commandConsoleOpen = false
        private set
    private var commandPickError: String? = null

    var debugLayerState = HudDebugLayerState()
        private set
    private var activeMapId: String = "sandbox"
    private var cachedPassableLandAnchors: List<Map<String, Double>> = emptyList()
    private var matchStartupNotices: List<String> = emptyList()

    private val simDriver = InGameSimulationDriver(
        touchControlsProvider = { touchControls },
        developmentProvider = { effectiveDeveloperMode },
        evidence = evidence,
        hotspotProfiler = hotspotProfiler,
        userSettingsProvider = userSettingsProvider,
        hudEvents = hudEvents,
        messageStreamState = messageStreamState,
        uiAudio = uiAudio,
    )
    private val hudCoordinator = InGameHudCoordinator(
        touchControlsProvider = { touchControls },
        developmentProvider = { effectiveDeveloperMode },
        uiThemeProvider = uiThemeProvider,
        fontsProvider = fontsProvider,
        hotspotProfiler = hotspotProfiler,
        hudEvents = hudEvents,
        showIdleBuilderBadgeProvider = { userSettingsProvider().showIdleBuilderBadge },
    )
    internal fun clearTouchPreviewIfReady() {
        touchOwnership.clearAll()
        resetMinimapTouchState()
        clearCameraJoystick("touch-mode-change", host.activeGeneration)
        if (actorsInitialized) {
            hudActionPanel.cancelActivePresses(clearPreview = true)
            hudGroupBar.cancelHold()
            touchLeftControls.cancelActivePresses()
            touchPlacementBar.cancelActivePresses()
            messageFeedOverlay.cancelActivePresses()
            settlementOverlay.cancelActivePresses()
            mapInput.cancelTouchOwnership()
        }
    }

    internal fun attachSessionForHeadlessTest(nextSession: SandboxSession?) {
        session = nextSession
    }

    internal val cameraJoystickPointerForTest: Int?
        get() = cameraJoystick.pointer

    internal val minimapCapturedPointerForTest: Int
        get() = minimapCapturedPointer

    internal val shortcutRouter = InGameShortcutRouter(
        object : InGameShortcutHost {
            override val touchControls: Boolean get() = this@InGameMatchScreen.touchControls
            override val isAndroidPlatform: Boolean get() = this@InGameMatchScreen.host.isAndroidPlatform
            override val development: Boolean get() = this@InGameMatchScreen.effectiveDeveloperMode
            override val actorsInitialized: Boolean get() = this@InGameMatchScreen.actorsInitialized
            override val stage: Stage get() = this@InGameMatchScreen.stage
            override val session: SandboxSession? get() = this@InGameMatchScreen.session
            override val graphics: SandboxGraphics? get() = this@InGameMatchScreen.graphics
            override val stepClock: OfflineStepClock get() = this@InGameMatchScreen.stepClock
            override val hudMenuOpen: Boolean get() = this@InGameMatchScreen.hudMenuOpen
            override val inMatchSettingsOpen: Boolean get() = this@InGameMatchScreen.inMatchSettingsOpen
            override val commandConsoleOpen: Boolean get() = this@InGameMatchScreen.commandConsoleOpen
            override val debugLayerState: HudDebugLayerState get() = this@InGameMatchScreen.debugLayerState
            override val messageStreamState: MatchMessageStreamState get() = this@InGameMatchScreen.messageStreamState
            override val uiAudio: ClientUiAudioRouter get() = this@InGameMatchScreen.uiAudio
            override val hudActionPanel: HudActionPanel get() = this@InGameMatchScreen.hudActionPanel
            override val messageFeedOverlay: MatchMessageFeedOverlay get() = this@InGameMatchScreen.messageFeedOverlay
            override val settlementOverlay: MatchSettlementOverlay get() = this@InGameMatchScreen.settlementOverlay
            override val minimapActor: Actor get() = this@InGameMatchScreen.minimapActor
            override val mapInput: SandboxInput get() = this@InGameMatchScreen.mapInput
            override val commandField: TextField get() = this@InGameMatchScreen.commandField
            override fun cameraJoystickActive(paused: Boolean): Boolean = this@InGameMatchScreen.cameraJoystickActive(paused)
            override fun clearCameraJoystick(event: String, generation: Long, systemPointer: Int?) =
                this@InGameMatchScreen.clearCameraJoystick(event, generation, systemPointer)
            override fun clearAllTouchOwnershipOnSystemCancel(generation: Long) {
                this@InGameMatchScreen.touchOwnership.clearAll()
                this@InGameMatchScreen.resetMinimapTouchState()
                if (this@InGameMatchScreen.actorsInitialized) {
                    this@InGameMatchScreen.hudGroupBar.cancelHold()
                    this@InGameMatchScreen.hudActionPanel.cancelActivePresses(clearPreview = false)
                    this@InGameMatchScreen.touchLeftControls.cancelActivePresses()
                    this@InGameMatchScreen.touchPlacementBar.cancelActivePresses()
                    this@InGameMatchScreen.messageFeedOverlay.cancelActivePresses()
                    this@InGameMatchScreen.settlementOverlay.cancelActivePresses()
                    this@InGameMatchScreen.mapInput.cancelTouchOwnership()
                }
            }
            override fun toggleDebugLayer(generation: Long) = this@InGameMatchScreen.toggleDebugLayer(generation)
            override fun toggleDebugSubLayer(layer: String, generation: Long) = this@InGameMatchScreen.toggleDebugSubLayer(layer, generation)
            override fun openCommandConsole(generation: Long, swallowKeyTyped: Boolean) =
                this@InGameMatchScreen.openCommandConsole(generation, swallowKeyTyped)
            override fun closeCommandConsole(generation: Long) = this@InGameMatchScreen.closeCommandConsole(generation)
            override fun submitCommandConsoleLine() {
                commandPickError = null
                session?.submitSandboxCommand(commandField.text)
                commandField.selectAll()
                onHudDirty()
            }
            override fun togglePauseInternal(generation: Long) = this@InGameMatchScreen.togglePauseInternal(generation)
            override fun setHudMenuOpen(open: Boolean) { this@InGameMatchScreen.hudMenuOpen = open }
            override fun resumeFromPause(generation: Long) {
                stepClock.setPaused(false)
                uiAudio.play(ClientUiSoundCue.UI_CLICK)
                simDriver.recordSimulationControl("resume", generation, session)
                onHudDirty()
            }
            override fun cancelInput(generation: Long) = this@InGameMatchScreen.cancelInput(generation)
            override fun closeOutGameDropdowns(): Boolean = host.closeOutGameDropdowns()
            override fun hasActiveShellModal(): Boolean = host.hasActiveShellModal()
            override fun closeShellModal() = host.closeShellModal()
            override fun closeInMatchSettings() = host.closeInMatchSettings()
            override fun notifyHudDirty() = host.notifyHudStateMutated()
        },
    )

    val stepClock: OfflineStepClock get() = simDriver.stepClock
    val lastPacingFrame: OfflinePacingFrame get() = simDriver.lastPacingFrame
    var ignoreNextHostFrame: Boolean
        get() = simDriver.ignoreNextHostFrame
        set(value) { simDriver.ignoreNextHostFrame = value }

    internal val toFrontCallCountForTest: Long get() = hudCoordinator.toFrontCallCountForTest

    internal fun resetHudPerfCountersForTest() {
        hudCoordinator.resetPerfCounters(
            actorsInitialized = actorsInitialized,
            hudOverlay = if (actorsInitialized) hudOverlay else null,
            hudActionPanel = if (actorsInitialized) hudActionPanel else null,
        )
    }

    private lateinit var stage: Stage
    lateinit var hudOverlay: InGameHudOverlay
        private set
    lateinit var hudActionPanel: HudActionPanel
        private set
    lateinit var hudGroupBar: HudControlGroupBar
        private set
    lateinit var hudDebugOverlay: HudDebugOverlay
        private set
    lateinit var hudConsole: HudSandboxConsole
        private set
    lateinit var messageFeedOverlay: MatchMessageFeedOverlay
        private set
    lateinit var settlementOverlay: MatchSettlementOverlay
        private set
    lateinit var minimapActor: Actor
        private set
    lateinit var cameraJoystickArea: Actor
        private set
    lateinit var touchLeftControls: TouchHudLeftControls
        private set
    lateinit var touchPlacementBar: TouchPlacementActionBar
        private set
    lateinit var mapInput: SandboxInput
        private set
    private lateinit var commandField: TextField
    private var actorsInitialized = false

    val hasSession: Boolean get() = session != null

    data class HudSyncSlice(
        val selectedId: String?,
        val selectedTypeId: String?,
        val selectedSlot: Int?,
        val selectionRevision: Long,
        val selectedCount: Int,
        val groupCountsRevision: Long,
        val patrolMode: Boolean,
        val patrolPoints: Int,
        val attackMoveMode: Boolean = false,
        val guardMode: Boolean = false,
        val formationMoveMode: Boolean = false,
        val reclaimMode: Boolean,
        val repairMode: Boolean,
        val hudMenuOpen: Boolean,
        val simPaused: Boolean,
        val simRate: OfflineRate,
        val constructionTypeId: String?,
        val placementState: PlacementState?,
        val touchPlacementLineActive: Boolean = false,
        val touchLinePreviewCount: Int = 0,
        val touchLineValidCount: Int = 0,
        val globalBuildPanelOpen: Boolean = false,
        val blueprintCopyMode: Boolean = false,
        val blueprintStampMode: Boolean = false,
        val blueprintRebuildMode: Boolean = false,
        val blueprintCancelAreaMode: Boolean = false,
        val blueprintForceBaseTier: Boolean = false,
        val destroyedRuinCount: Int = 0,
        val constructionBlueprintCount: Int = 0,
        val groundActionName: String?,
        val sandboxPick: SandboxPick?,
        val debugLayerState: HudDebugLayerState,
        val inMatchSettingsOpen: Boolean,
        val settlementPhase: SettlementOverlayPhase = SettlementOverlayPhase.HIDDEN,
        val surrenderConfirmOpen: Boolean = false,
        val messageHistoryOpen: Boolean = false,
        val canSurrender: Boolean = false,
        val isMatchFinished: Boolean = false,
        val isLocalEliminated: Boolean = false,
    )

    fun buildHudSyncSlice(): HudSyncSlice {
        val current = session
        val selected = current?.unitById(current.selectedId)
        val linePreviewForSync = if (actorsInitialized) mapInput.touchLinePlacementPreview else null
        return HudSyncSlice(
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
        )
    }

    fun currentSelectionToken(): Any? =
        hudCoordinator.currentSelectionToken(session, if (actorsInitialized) mapInput.modeRevision else 0L)

    private fun togglePauseInternal(generation: Long) {
        if (session?.isOpen != true || session?.isMatchFinished == true) return
        hudMenuOpen = false
        stepClock.setPaused(!stepClock.isPaused)
        if (stepClock.isPaused) {
            closeCommandConsole(generation)
            cancelInput()
        }
        uiAudio.play(ClientUiSoundCue.UI_CLICK)
        simDriver.recordSimulationControl(if (stepClock.isPaused) "pause" else "resume", generation, session)
        onHudDirty()
    }

    fun createActors(
        skin: Skin,
        stage: Stage,
        viewport: ScreenViewport,
        battlefieldWidthProvider: () -> Float,
        battlefieldHeightProvider: () -> Float,
        isHostPaused: () -> Boolean,
        isHostLoading: () -> Boolean,
        activeGenerationProvider: () -> Long,
    ) {
        this.stage = stage
        settlementOverlay = MatchSettlementOverlay(
            skin = skin,
            fontsProvider = fontsProvider,
            fallbackFontProvider = fallbackFontProvider,
            onSpectateChosen = {
                val cur = session
                if (cur != null && cur.isMatchFinished) {
                    cur.enterPostMatchFullMapReplay()
                }
                onHudDirty()
            },
            onRestartMatch = {
                settlementOverlay.reset()
                onRequestRestartMatch()
            },
            onReturnToLobby = {
                settlementOverlay.reset()
                onRequestLeaveMatch()
            },
            onConfirmSurrender = {
                val cur = session
                if (cur != null && cur.canSurrender) {
                    closeCommandConsole(activeGenerationProvider())
                    cancelInput(activeGenerationProvider())
                    cur.surrender()
                    settlementOverlay.stepAndObserve(cur, 0f) { tone ->
                        uiAudio.play(
                            if (tone == SettlementBannerTone.VICTORY || tone == SettlementBannerTone.DRAW || tone == SettlementBannerTone.SPECTATOR_END) {
                                ClientUiSoundCue.UI_MESSAGE
                            } else {
                                ClientUiSoundCue.ALERT_WARNING
                            },
                        )
                    }
                    onHudDirty()
                }
            },
            onUiClickSound = { uiAudio.play(ClientUiSoundCue.UI_CLICK) },
            themeProvider = uiThemeProvider,
        )
        mapInput = SandboxInput(
            { session },
            { graphics?.projection },
            { x, y ->
                battlefieldPoint(
                    x, y, Gdx.graphics.height,
                    viewport.screenX, viewport.screenY, viewport.screenWidth, viewport.screenHeight,
                    battlefieldWidthProvider().toDouble(), battlefieldHeightProvider().toDouble(),
                )
            },
            {
                !isHostPaused() && session != null && !hudMenuOpen && !inMatchSettingsOpen &&
                    !stepClock.isPaused && !settlementOverlay.blocksBattlefieldInput
            },
            { stage.keyboardFocus is TextField },
            { Gdx.input.isKeyPressed(it) },
            onHudDirty,
            evidence,
            touchControls,
            { x, y ->
                val bottom = Gdx.graphics.height - y
                x >= viewport.screenX && x < viewport.screenX + viewport.screenWidth &&
                    bottom >= viewport.screenY && bottom < viewport.screenY + viewport.screenHeight
            },
            battlefieldAt = { x, y -> battlefieldAt(x, y) },
            cameraTakeover = { reason -> takeOverCamera(reason) },
            cameraFollowsUnit = { scriptedCamera?.followsUnit == true },
            onGuardUnsupported = {
                hudEvents.pushWarning(UiStrings.get("unsupported.guard"))
                uiAudio.play(ClientUiSoundCue.UI_ERROR)
                onHudDirty()
            },
            zoomSensitivityProvider = { userSettingsProvider().cameraZoomSensitivity },
            touchControlsProvider = { touchControls },
            onTogglePause = {
                if (isHostPaused() || isHostLoading() || session?.isOpen != true || session?.isMatchFinished == true) {
                    false
                } else {
                    togglePauseInternal(activeGenerationProvider())
                    true
                }
            },
            onOpenMessageHistory = {
                if (!messageStreamState.historyOpen) {
                    messageStreamState.openHistory()
                    uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    onHudDirty()
                    true
                } else {
                    false
                }
            },
            cameraActive = {
                !isHostPaused() && session != null && !hudMenuOpen && !inMatchSettingsOpen &&
                    !settlementOverlay.blocksBattlefieldInput
            },
            onPartialShortFunds = {
                hudEvents.pushWarning(UiStrings.get("noFunds"))
                onHudDirty()
            },
            onAudioCue = { cue -> uiAudio.play(cue) },
            onOrderAttackCue = { uiAudio.playOrderAttackAlternating() },
            touchOwnership = touchOwnership,
            touchSettingsProvider = userSettingsProvider,
            onPlacementWarning = { msg ->
                hudEvents.pushWarning(msg)
                onHudDirty()
            },
        )
        hudOverlay = InGameHudOverlay(
            skin = skin,
            fontsProvider = fontsProvider,
            fallbackFontProvider = fallbackFontProvider,
            unitIconProvider = { graphics?.unitIcon(it) },
            commandIconProvider = commandIconProvider,
            themeProvider = uiThemeProvider,
            touchControlsProvider = { touchControls },
            callbacks = object : InGameHudCallbacks {
                override fun onToggleMenu() {
                    if (isHostPaused() || isHostLoading() || session?.isOpen != true || settlementOverlay.blocksBattlefieldInput) return
                    hudMenuOpen = !hudMenuOpen
                    if (hudMenuOpen) {
                        closeCommandConsole(activeGenerationProvider())
                        cancelInput()
                    }
                    uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    onHudDirty()
                }

                override fun onTogglePause() {
                    if (isHostPaused() || isHostLoading() || session?.isOpen != true || settlementOverlay.blocksBattlefieldInput) return
                    togglePauseInternal(activeGenerationProvider())
                }

                override fun onSelectRate(rate: OfflineRate) {
                    if (isHostPaused() || isHostLoading() || session?.isOpen != true) return
                    if (rate == OfflineRate.OCTUPLE && session?.isAllAiSpectator != true) return
                    stepClock.setRate(rate)
                    uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    simDriver.recordSimulationControl("speed", activeGenerationProvider(), session)
                    onHudDirty()
                }

                override fun onMenuResume() {
                    hudMenuOpen = false
                    uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    onHudDirty()
                }

                override fun onMenuRestart() {
                    hudMenuOpen = false
                    uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    onRequestRestartMatch()
                }

                override fun onMenuSurrender() {
                    hudMenuOpen = false
                    uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    settlementOverlay.openSurrenderConfirm()
                    onHudDirty()
                }

                override fun onMenuBackToStart() {
                    hudMenuOpen = false
                    uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    onRequestLeaveMatch()
                }

                override fun onMenuSettings() {
                    hudMenuOpen = false
                    uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    onOpenInMatchSettings()
                }

                override fun onToggleDebug() {
                    if (effectiveDeveloperMode && touchControls && session?.isOpen == true && !isHostLoading() && !isHostPaused() && !hudMenuOpen && !stepClock.isPaused) {
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        toggleDebugLayer(activeGenerationProvider())
                    }
                }

                override fun onToggleConsole() {
                    val gen = activeGenerationProvider()
                    if (!effectiveDeveloperMode || !touchControls || session?.isOpen != true || session?.canDeploy != true) return
                    if (commandConsoleOpen) {
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        closeCommandConsole(gen)
                    } else if (HudSandboxConsole.canOpenConsole(
                            development = effectiveDeveloperMode,
                            commandConsoleOpen = commandConsoleOpen,
                            appPaused = isHostPaused(),
                            loading = isHostLoading(),
                            hudMenuOpen = hudMenuOpen || inMatchSettingsOpen,
                            touchControls = touchControls,
                            canDeploy = session?.canDeploy == true,
                            textFieldFocused = stage.keyboardFocus is TextField,
                        )
                    ) {
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        openCommandConsole(gen, swallowKeyTyped = false)
                    }
                }

                override fun onSelectPrimaryType(typeId: String) {
                    val active = session ?: return
                    if (active.selectPrimaryByType(typeId)) {
                        mapInput.cancel()
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        onHudDirty()
                    }
                }

                override fun onRetainSelectedType(typeId: String) {
                    val active = session ?: return
                    if (active.retainSelectedType(typeId)) {
                        mapInput.cancel()
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        onHudDirty()
                    }
                }

                override fun onRemoveSelectedType(typeId: String) {
                    val active = session ?: return
                    if (active.removeSelectedType(typeId)) {
                        mapInput.cancel()
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        onHudDirty()
                    }
                }

                override fun onSelectIdleBuilder() {
                    val active = session ?: return
                    val pos = active.selectNextIdleBuilder() ?: return
                    mapInput.cancel()
                    graphics?.projection?.let { map ->
                        takeOverCamera("idle-builder")
                        map.centerBattlefieldOn(pos)
                    }
                    uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    onHudDirty()
                }

                override fun onToggleGlobalBuildPanel() {
                    if (mapInput.toggleGlobalBuildPanel()) {
                        onHudDirty()
                    }
                }

                override fun onClearSelection() {
                    val active = session ?: return
                    active.clearSelection()
                    mapInput.cancel()
                    uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    onHudDirty()
                }

                override fun onSelectAllCombatUnits() {
                    val active = session ?: return
                    if (active.selectAllCombatUnits() > 0) {
                        mapInput.cancel()
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        onHudDirty()
                    }
                }

                override fun onFocusBase() {
                    val active = session ?: return
                    val pos = active.findHomeFocusPosition() ?: return
                    graphics?.projection?.let { map ->
                        takeOverCamera("home-focus")
                        map.centerBattlefieldOn(pos)
                    }
                    uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    onHudDirty()
                }

                override fun onSelectSpectatorPerspective(playerId: String?) {
                    val current = session ?: return
                    if (current.setSpectatorPerspective(playerId)) {
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        onHudDirty()
                    }
                }

                override fun onCancelQueueSlot(kind: HudQueueKind, slot: HudQueueSlot, slotIndex: Int) {
                    val active = session ?: return
                    if (active.isAllAiSpectator) return
                    val typeId = slot.typeId ?: return
                    when (kind) {
                        HudQueueKind.PRODUCTION -> {
                            active.cancelProduction(typeId, singleFactoryOnly = true)
                            uiAudio.play(ClientUiSoundCue.UI_QUEUE_REMOVE)
                            onHudDirty()
                        }
                        HudQueueKind.UPGRADE -> {
                            val key = slot.upgradeActionKey
                            if (key != null) {
                                active.cancelUpgrade(key, singleUnitOnly = true)
                                uiAudio.play(ClientUiSoundCue.UI_QUEUE_REMOVE)
                                onHudDirty()
                            }
                        }
                        HudQueueKind.BUILD -> {
                            hudEvents.pushWarning(UiStrings.get("unsupported.cancelBuildQueue"))
                            uiAudio.play(ClientUiSoundCue.UI_ERROR)
                            hudOverlay.syncEventStream(hudEvents)
                        }
                    }
                }
            },
        ).also(stage::addActor)

        cameraJoystickArea = Actor().also { area ->
            area.setBounds(34f, 78f, 112f, 112f)
            area.addListener(object : InputListener() {
                private fun horizontal(x: Float) = 2.0 * x / area.width - 1.0
                private fun vertical(y: Float) = 2.0 * y / area.height - 1.0

                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (!cameraJoystickActive(isHostPaused()) || button != Input.Buttons.LEFT) return false
                    if (cameraJoystick.pointer != null) return false
                    if (!touchOwnership.claim(pointer, TouchPointerOwner.JOYSTICK)) return false
                    if (cameraJoystick.press(pointer, horizontal(x), vertical(y))) {
                        takeCameraFromJoystick()
                        recordCameraJoystick("pressed", pointer, activeGenerationProvider())
                        return true
                    }
                    touchOwnership.release(pointer)
                    return false
                }

                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (cameraJoystick.drag(pointer, horizontal(x), vertical(y))) {
                        takeCameraFromJoystick()
                        recordCameraJoystick("dragged", pointer, activeGenerationProvider())
                    }
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (event.isTouchFocusCancel) clearCameraJoystick("focus-cancel", activeGenerationProvider())
                    else if (cameraJoystick.release(pointer)) {
                        touchOwnership.release(pointer)
                        recordCameraJoystick("released", pointer, activeGenerationProvider())
                    }
                }
            })
            stage.addActor(area)
        }

        minimapActor = object : Actor() {
            override fun act(delta: Float) {
                super.act(delta)
                val dt = delta.takeIf { it.isFinite() && it > 0f } ?: 0f
                if (minimapPulseElapsed >= 0f) {
                    minimapPulseElapsed += dt
                    if (minimapPulseElapsed >= MINIMAP_PULSE_DURATION_SEC) {
                        minimapPulseElapsed = -1f
                        minimapPulseWorld = null
                    }
                }
                if (touchControls &&
                    minimapCapturedPointer != -1 &&
                    !minimapTouchDragging &&
                    !minimapTouchLongPressFired
                ) {
                    val world = minimapTouchPressWorld
                    if (world != null &&
                        !isHostPaused() && !hudMenuOpen && !inMatchSettingsOpen &&
                        !stepClock.isPaused && stage.keyboardFocus !is TextField &&
                        !settlementOverlay.blocksBattlefieldInput &&
                        !mapInput.hasMinimapTargetAction &&
                        mapInput.canDispatchMinimapLongPressOrder()
                    ) {
                        minimapTouchHoldElapsed += dt
                        if (minimapTouchHoldElapsed >= MINIMAP_LONG_PRESS_SEC) {
                            minimapTouchLongPressFired = true
                            if (mapInput.dispatchMinimapLongPressOrder(world)) {
                                triggerMinimapPulse(world)
                            }
                            onHudDirty()
                        }
                    } else {
                        minimapTouchHoldElapsed = 0f
                    }
                }
            }
        }.apply {
            val area = if (touchControls) MapArea(752.0, 456.0, 176.0, 112.0) else SandboxGraphics.DESKTOP_MINIMAP_AREA
            setBounds(area.left.toFloat(), area.bottom.toFloat(), area.width.toFloat(), area.height.toFloat())
            addListener(object : InputListener() {
                private fun worldAt(x: Float, y: Float, dragging: Boolean): Position? {
                    val g = graphics ?: return null
                    val areaRect = g.minimap.area
                    return g.minimap.locate(areaRect.left + x, areaRect.bottom + y, dragging)
                }

                private fun locate(x: Float, y: Float, dragging: Boolean) {
                    if (isHostPaused() || hudMenuOpen || inMatchSettingsOpen ||
                        stage.keyboardFocus is TextField || settlementOverlay.blocksBattlefieldInput
                    ) return
                    val g = graphics ?: return
                    val target = worldAt(x, y, dragging) ?: return
                    takeOverCamera("minimap")
                    g.projection.centerOn(target)
                    evidence.record("camera") {
                        mapOf("reason" to "minimap", "center" to g.projection.camera.center.fields(), "zoom" to g.projection.camera.zoom)
                    }
                }
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (session == null || isHostPaused()) return false
                    if (button == Input.Buttons.LEFT) {
                        if (minimapCapturedPointer != -1) return false
                        if (touchControls) {
                            if (!touchOwnership.claim(pointer, TouchPointerOwner.HUD_CONTROL)) return false
                            minimapCapturedPointer = pointer
                            minimapTouchPressX = x
                            minimapTouchPressY = y
                            minimapTouchHoldElapsed = 0f
                            minimapTouchDragging = false
                            minimapTouchLongPressFired = false
                            val world = worldAt(x, y, false)
                            minimapTouchPressWorld = world
                            return true
                        }
                        minimapCapturedPointer = pointer
                        locate(x, y, false)
                        return true
                    } else if (button == Input.Buttons.RIGHT && !touchControls) {
                        val g = graphics ?: return true
                        val areaRect = g.minimap.area
                        val target = g.minimap.locate(areaRect.left + x, areaRect.bottom + y, false)
                        if (target != null && !hudMenuOpen && !inMatchSettingsOpen && !stepClock.isPaused && !settlementOverlay.blocksBattlefieldInput) {
                            mapInput.dispatchMinimapRightClick(target)
                            onHudDirty()
                        }
                        return true
                    }
                    return false
                }
                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (minimapCapturedPointer != pointer) return
                    if (!touchControls) {
                        locate(x, y, true)
                        return
                    }
                    if (minimapTouchLongPressFired) return
                    if (!minimapTouchDragging) {
                        val dx = x - minimapTouchPressX
                        val dy = y - minimapTouchPressY
                        if (dx * dx + dy * dy > MINIMAP_DRAG_CANCEL_SQ) {
                            minimapTouchDragging = true
                            minimapTouchHoldElapsed = 0f
                            locate(x, y, true)
                        }
                    } else {
                        locate(x, y, true)
                    }
                }
                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (minimapCapturedPointer == pointer) {
                        val shouldHandleTouchTap = touchControls &&
                            !event.isTouchFocusCancel &&
                            !minimapTouchDragging &&
                            !minimapTouchLongPressFired &&
                            x in 0f..width &&
                            y in 0f..height
                        resetMinimapTouchState()
                        if (touchControls) touchOwnership.release(pointer)
                        if (shouldHandleTouchTap) {
                            val world = worldAt(x, y, false)
                            if (world != null &&
                                !isHostPaused() && !hudMenuOpen && !inMatchSettingsOpen &&
                                !stepClock.isPaused && stage.keyboardFocus !is TextField &&
                                !settlementOverlay.blocksBattlefieldInput &&
                                mapInput.hasMinimapTargetAction
                            ) {
                                if (mapInput.dispatchMinimapTargetTap(world)) {
                                    triggerMinimapPulse(world)
                                    onHudDirty()
                                }
                            } else {
                                locate(x, y, false)
                            }
                        }
                    }
                    if ((x < 0f || x > width || y < 0f || y > height) && stage.scrollFocus === this@apply) {
                        stage.scrollFocus = null
                    }
                }
                override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float): Boolean {
                    if (!isHostPaused() && !hudMenuOpen && !inMatchSettingsOpen &&
                        stage.keyboardFocus !is TextField && !settlementOverlay.blocksBattlefieldInput
                    ) {
                        mapInput.scrollMainBattlefieldCenter(amountY)
                    }
                    return true
                }
            })
        }.also(stage::addActor)

        hudDebugOverlay = HudDebugOverlay(
            skin = skin,
            touchControlsProvider = { touchControls },
            fontsProvider = fontsProvider,
            fallbackFontProvider = fallbackFontProvider,
            onToggleBoxes = { toggleDebugSubLayer("boxes", activeGenerationProvider()) },
            onToggleRoutes = { toggleDebugSubLayer("routes", activeGenerationProvider()) },
            onToggleDetails = { toggleDebugSubLayer("details", activeGenerationProvider()) },
            onToggleGrid = { toggleDebugSubLayer("grid", activeGenerationProvider()) },
            onToggleHotspots = { toggleDebugSubLayer("hotspots", activeGenerationProvider()) },
            themeProvider = uiThemeProvider,
        ).also(stage::addActor)

        hudGroupBar = HudControlGroupBar(
            skin = skin,
            touchControlsProvider = { touchControls },
            fontsProvider = fontsProvider,
            fallbackFontProvider = fallbackFontProvider,
            onPcGroupClick = { index ->
                mapInput.group(index)
                onHudDirty()
            },
            onTouchGroupAction = { index, outcome ->
                val owner = session ?: return@HudControlGroupBar
                val prevSelection = owner.selectedIds.toSet()
                hudActionPanel.clearTouchPreview()
                when (outcome) {
                    TouchGroupReleaseOutcome.RECALL -> {
                        val additive = mapInput.shift()
                        if (additive && mapInput.touchGestures.queueActive) mapInput.touchGestures.markQueueConsumed()
                        owner.recallGroup(index, additive = additive)?.let { center ->
                            graphics?.projection?.let { map ->
                                takeOverCamera("group")
                                map.centerBattlefieldOn(center)
                            }
                        }
                    }
                    TouchGroupReleaseOutcome.SAVE_EMPTY, TouchGroupReleaseOutcome.REPLACE -> owner.saveGroup(index)
                    TouchGroupReleaseOutcome.APPEND_AND_RECALL -> {
                        owner.appendGroup(index)
                        owner.recallGroup(index, additive = false)?.let { center ->
                            graphics?.projection?.let { map ->
                                takeOverCamera("group")
                                map.centerBattlefieldOn(center)
                            }
                        }
                    }
                    TouchGroupReleaseOutcome.NONE -> Unit
                }
                if (owner.selectedIds != prevSelection) mapInput.cancel()
                onHudDirty()
            },
            hasSelection = { session?.selectedIds?.isNotEmpty() == true },
            allowTouchHold = {
                !isHostPaused() && !hudMenuOpen && !inMatchSettingsOpen && !stepClock.isPaused &&
                    !settlementOverlay.blocksBattlefieldInput && !mapInput.hasActiveTargetState
            },
            themeProvider = uiThemeProvider,
            touchOwnership = touchOwnership,
        ).also(stage::addActor)

        messageFeedOverlay = MatchMessageFeedOverlay(
            skin = skin,
            state = messageStreamState,
            fontsProvider = fontsProvider,
            fallbackFontProvider = fallbackFontProvider,
            tileSizeProvider = { session?.mapTileSizeForView ?: (20 to 20) },
            onJumpToWorld = { worldPos ->
                graphics?.projection?.let { map ->
                    takeOverCamera("message-feed-jump")
                    map.centerBattlefieldOn(worldPos)
                    evidence.record("camera") {
                        mapOf("reason" to "message-feed-jump", "center" to map.camera.center.fields(), "zoom" to map.camera.zoom)
                    }
                }
                uiAudio.play(ClientUiSoundCue.UI_CLICK)
                onHudDirty()
            },
            themeProvider = uiThemeProvider,
            touchControlsProvider = { touchControls },
            touchOwnership = touchOwnership,
            onHistoryToggled = {
                uiAudio.play(ClientUiSoundCue.UI_CLICK)
                onHudDirty()
            },
        ).also(stage::addActor)

        stage.addActor(settlementOverlay)

        touchLeftControls = TouchHudLeftControls(
            skin = skin,
            fontsProvider = fontsProvider,
            fallbackFontProvider = fallbackFontProvider,
            themeProvider = uiThemeProvider,
            touchOwnership = touchOwnership,
            gesturesProvider = { mapInput.touchGestures },
            projectionProvider = { graphics?.projection },
            cameraTakeover = { reason -> takeOverCamera(reason) },
            onStateMutated = onHudDirty,
        ).also(stage::addActor)

        touchPlacementBar = TouchPlacementActionBar(
            skin = skin,
            fontsProvider = fontsProvider,
            fallbackFontProvider = fallbackFontProvider,
            themeProvider = uiThemeProvider,
            touchOwnership = touchOwnership,
            onCancel = {
                mapInput.cancelTouchPlacement()
                onHudDirty()
            },
            onConfirm = {
                mapInput.confirmTouchPlacement(keepMode = false)
                onHudDirty()
            },
            onContinue = {
                mapInput.confirmTouchPlacement(keepMode = true)
                onHudDirty()
            },
            onToggleLine = {
                mapInput.toggleTouchLinePlacement()
                onHudDirty()
            },
            onClearRally = {
                mapInput.clearTouchRally()
                onHudDirty()
            },
        ).also(stage::addActor)

        hudActionPanel = HudActionPanel(
            skin = skin,
            stage = stage,
            touchControlsProvider = { touchControls },
            fontsProvider = fontsProvider,
            fallbackFontProvider = fallbackFontProvider,
            unitIconProvider = { graphics?.unitIcon(it) },
            commandIconProvider = commandIconProvider,
            onCommonCommand = { cmdId ->
                val active = session ?: return@HudActionPanel
                HudCommandDispatcher.dispatchCommonCommand(active, mapInput, hudEvents, cmdId, uiAudio)
                onHudDirty()
            },
            onExclusiveAction = { key, cancel ->
                val owner = session ?: return@HudActionPanel
                HudCommandDispatcher.dispatchExclusiveAction(owner, mapInput, hudEvents, key, cancel, uiAudio)
                onHudDirty()
            },
            onDisabledFlash = { key ->
                uiAudio.play(ClientUiSoundCue.UI_ERROR)
                when (key.state) {
                    HudActionKeyState.SHORT_FUNDS -> hudEvents.pushWarning(UiStrings.get("noFunds"))
                    HudActionKeyState.DISABLED -> key.noteText?.let { hudEvents.pushWarning(it) }
                    else -> {}
                }
            },
            onSelectSlot = { slotNum ->
                val owner = session ?: return@HudActionPanel
                HudCommandDispatcher.dispatchSelectSlot(owner, mapInput, slotNum)
                uiAudio.play(ClientUiSoundCue.UI_CLICK)
                onHudDirty()
            },
            themeProvider = uiThemeProvider,
            activeGuard = {
                !isHostPaused() && !isHostLoading() && session?.isOpen == true &&
                    !hudMenuOpen && !inMatchSettingsOpen && !stepClock.isPaused && !settlementOverlay.blocksBattlefieldInput
            },
            onSyncBeforeRelease = { onHudDirty() },
            touchOwnership = touchOwnership,
            onToggleBlueprintTier = {
                if (mapInput.toggleBlueprintForceBaseTier()) {
                    uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    onHudDirty()
                }
            },
            onRebuildViewportRuins = {
                mapInput.rebuildVisibleViewportRuins(forceBaseTier = mapInput.blueprintForceBaseTier)
                onHudDirty()
            },
        )

        commandField = TextField("", skin).also {
            it.setOnlyFontChars(false)
            it.maxLength = 512
        }
        hudConsole = HudSandboxConsole(
            skin = skin,
            field = commandField,
            fontsProvider = fontsProvider,
            fallbackFontProvider = fallbackFontProvider,
            onPickSpawnOnce = {
                beginPickedCommand(SandboxPick.parseSpawn(commandField.text, repeat = false), "Enter a unit type and player", activeGenerationProvider())
            },
            onPickSpawnRepeat = {
                beginPickedCommand(SandboxPick.parseSpawn(commandField.text, repeat = true), "Enter a unit type and player", activeGenerationProvider())
            },
            onPickDestroy = {
                beginPickedCommand(SandboxPick.Destroy, "", activeGenerationProvider())
            },
            onPickHealth = {
                beginPickedCommand(SandboxPick.parseHealth(commandField.text), "Enter a signed health amount", activeGenerationProvider())
            },
            themeProvider = uiThemeProvider,
            touchControlsProvider = { touchControls },
            onSubmitCommand = { shortcutRouter.host.submitCommandConsoleLine() },
            onCloseConsole = { closeCommandConsole(activeGenerationProvider()) },
        ).also(stage::addActor)

        commandConsoleOpen = false
        hudCoordinator.resetOnActorsCreated()
        actorsInitialized = true
    }

    fun createPreStageInputProcessor(
        viewport: ScreenViewport,
        battlefieldWidthProvider: () -> Float,
        battlefieldHeightProvider: () -> Float,
        isHostPaused: () -> Boolean,
        isHostLoading: () -> Boolean,
        activeGenerationProvider: () -> Long,
        onOutGameEscapeOrBack: () -> Boolean,
        onOutGameKeyDown: (Int) -> Boolean,
    ): InputProcessor = shortcutRouter.createPreStageInputProcessor(
        viewport = viewport,
        battlefieldWidthProvider = battlefieldWidthProvider,
        battlefieldHeightProvider = battlefieldHeightProvider,
        isHostPaused = isHostPaused,
        isHostLoading = isHostLoading,
        activeGenerationProvider = activeGenerationProvider,
        onOutGameEscapeOrBack = onOutGameEscapeOrBack,
        onOutGameKeyDown = onOutGameKeyDown,
    )

    fun activateLoadedMatch(
        loaded: LoadedSandbox,
        request: SandboxLoad,
        generation: Long,
        activeRoot: Path,
        resolvedMatchTheme: UiTheme,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
        viewport: ScreenViewport,
        activeDisplayName: String,
        followScriptedCamera: Boolean,
        visualSettingsDiagnostics: Map<String, Any?>,
        onRememberVisualsAndTheme: (LoadedSandbox) -> Unit,
        onCompleteLaunchGeneration: () -> Unit,
    ) {
        val scenario = loaded.scenario
        var pendingGraphics: SandboxGraphics? = null
        var pendingSession: SandboxSession? = null
        var pendingSounds: SoundPlayback? = null
        try {
            loaded.preparationTiming?.let { timing ->
                evidence.record("load-background-ready") {
                    mapOf(
                        "generation" to generation, "startedNanos" to timing.startedNanos,
                        "scenarioPreparedNanos" to timing.scenarioPreparedNanos,
                        "visualsPreparedNanos" to timing.visualsPreparedNanos, "completedNanos" to timing.completedNanos,
                        "observedNanos" to System.nanoTime(),
                    )
                }
            }
            val graphicsStartedNanos = System.nanoTime()
            val loadedGraphics = SandboxGraphics.load(loaded, activeRoot, fullBattlefield = true, uiTheme = resolvedMatchTheme)
            pendingGraphics = loadedGraphics
            applyProjectionViewportMetrics(loadedGraphics.projection, viewport, battlefieldWidth, battlefieldHeight)
            evidence.record("load-graphics-ready") {
                mapOf(
                    "generation" to generation,
                    "startedNanos" to graphicsStartedNanos, "completedNanos" to System.nanoTime(),
                    "battlefieldFill" to true,
                    "worldWidth" to loadedGraphics.projection.worldWidth, "worldHeight" to loadedGraphics.projection.worldHeight,
                )
            }
            val generationEvidence = evidence.withGeneration(generation)
            val cameraCues = request.configuration.testScenario?.cameraCues.orEmpty()
            SimulationKernelWarmup.warmUpOnce(scenario)
            val effectiveOptions = request.configuration.options.let { baseOpts ->
                baseOpts.copy(
                    localPlayerId = loaded.resolvedLocalPlayerId ?: baseOpts.localPlayerId,
                    playerColorOverrides = if (loaded.playerColorOverrides.isNotEmpty()) loaded.playerColorOverrides else baseOpts.playerColorOverrides,
                    seatDisplayNames = if (loaded.seatDisplayNames.isNotEmpty()) loaded.seatDisplayNames else baseOpts.seatDisplayNames,
                    seatAiDifficulties = if (loaded.seatAiDifficulties.isNotEmpty()) loaded.seatAiDifficulties else baseOpts.seatAiDifficulties,
                    matchRulesContract = scenario.matchRulesContract ?: baseOpts.matchRulesContract,
                    unitLocalizedTexts = if (loaded.unitLocalizedTexts.isNotEmpty()) loaded.unitLocalizedTexts else baseOpts.unitLocalizedTexts,
                )
            }
            pendingSession = SandboxSession(
                scenario, generationEvidence, effectiveOptions,
                generation = generation, cameraCues = cameraCues,
                singleSelectionButtons = loaded.contentPack?.singleSelectionButtons.orEmpty(),
                catalogAutoDrive = loaded.catalogEntry,
            )
            pendingSession.prewarmNavigationTerrains()
            if (touchControls && pendingSession.options.cameraJoystickEnabled) {
                val map = pendingGraphics.projection
                map.restoreCamera(map.camera.copy(zoom = FixedCameraJoystick.startingZoom))
            }
            if (request.configuration.skirmishMapPath != null) {
                val focus = if (pendingSession.isAllAiSpectator) {
                    pendingSession.observation.units.firstOrNull { it.alive }
                } else {
                    pendingSession.observation.units.firstOrNull { it.alive && it.ownerPlayerId == pendingSession.localPlayerId }
                }
                if (focus != null) {
                    loadedGraphics.projection.centerOn(focus.position)
                }
                evidence.record("terrain-atlas-usage") {
                    mapOf(
                        "generation" to generation,
                        "loadedTerrainTextureCount" to loadedGraphics.loadedTerrainTextureCount,
                        "declaredTilesetCount" to scenario.map.tileSets.size,
                        "visualLayerCount" to scenario.map.visualLayers.size,
                    )
                }
            }
            val camera = if (cameraCues.isEmpty() || !followScriptedCamera) null else OfflineCameraController(loadedGraphics.projection, generationEvidence)
            pendingSounds = loaded.visuals?.resolvedSounds?.let { resources ->
                SoundPlayback(
                    pendingSession.consumeSounds(loadedGraphics.projection.soundListener()),
                    resources,
                    soundFactory,
                    evidence.withGeneration(generation),
                ).also {
                    it.volumeMultiplierProvider = effectiveAudioVolumeProvider
                }
            }
            matchStartupNotices = loaded.startupNotices
            hudEvents.clear()
            messageStreamState.clear()
            if (actorsInitialized) settlementOverlay.reset()
            inMatchSettingsOpen = false
            hudMenuOpen = false
            hudCoordinator.resetDirtyCaches(clearSnapshot = false)
            if (loaded.startupNotices.isNotEmpty()) {
                evidence.record("skirmish-startup-notices") {
                    mapOf("generation" to generation, "notices" to loaded.startupNotices)
                }
                for (notice in loaded.startupNotices) {
                    hudEvents.pushWarning(notice)
                }
            }
            evidence.recordLoadReady(generation, loaded)
            onCompleteLaunchGeneration()
            syncMinimapDock(loadedGraphics, viewport)
            graphics = loadedGraphics
            activeVisuals = loaded.visuals
            onRememberVisualsAndTheme(loaded)
            session = pendingSession
            scriptedCamera = camera
            if (touchControls) recordCameraJoystick("opened", null, generation)
            sounds = pendingSounds
            uiAudio.bindResolvedSounds(loaded.visuals?.resolvedSounds)
            messageStreamState.ingestSessionObservation(pendingSession, computeVisibleWorldRect(loadedGraphics.projection), null)
            loaded.visuals?.let { visuals -> evidence.recordVisualAssetsReady(visuals, generation) }
            preloadMatchFonts(loaded, scenario, pendingSession)
            if (visualSettingsDiagnostics.isNotEmpty()) {
                evidence.record("resource-acceptance-reuse") {
                    visualSettingsDiagnostics + mapOf("generation" to generation)
                }
            }
            activeMapId = activeDisplayName
            hotspotProfiler.resetMatch(
                mapId = activeMapId,
                widthTiles = scenario.map.widthTiles,
                heightTiles = scenario.map.heightTiles,
                visualSource = loaded.visuals?.selection?.source?.value,
                visualProfile = loaded.visuals?.profileId,
                visualIdentity = loaded.visuals?.identity,
            )
            cachedPassableLandAnchors = computePassableLandAnchors(scenario.map, pendingSession.observation)
            debugLayerState = debugLayerState.reset()
            shortcutRouter.resetKeyState()
            shortcutRouter.resetPointerState()
            simDriver.resetForNewMatch()
        } catch (failure: Exception) {
            try { pendingSounds?.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            try { pendingSession?.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            try { pendingGraphics?.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun preloadMatchFonts(loaded: LoadedSandbox, scenario: com.rustedwarfare.reforge.core.sim.Scenario, pendingSession: SandboxSession) {
        fontsProvider()?.let { fs ->
            val extras = buildList<String> {
                scenario.unitDefinitions.values.forEach { def ->
                    add(def.id)
                    def.customActions?.actions?.forEach { action ->
                        add(action.name)
                        add(action.actionId)
                    }
                }
                loaded.unitLocalizedTexts.values.forEach { loc ->
                    loc.titleZh?.let(::add)
                    loc.titleEn?.let(::add)
                    loc.descriptionZh?.let(::add)
                    loc.descriptionEn?.let(::add)
                }
                loaded.contentPack?.pack?.name?.let(::add)
                loaded.contentPack?.content?.openingPack?.name?.let(::add)
                loaded.startupNotices.forEach(::add)
                for (k in listOf(
                    "menu.surrender", "surrender.title", "surrender.desc", "surrender.confirm", "surrender.cancel",
                    "settlement.victory", "settlement.defeat", "settlement.draw", "settlement.eliminated",
                    "settlement.col.player", "settlement.col.team", "settlement.col.status",
                    "settlement.col.produced", "settlement.col.built", "settlement.col.killed",
                    "settlement.col.lost", "settlement.col.income", "settlement.total", "settlement.ffa",
                    "settlement.status.active", "settlement.status.eliminated", "settlement.status.surrendered",
                    "settlement.spectate", "settlement.restart", "settlement.backToLobby", "settlement.reopen",
                    "feed.tag.system", "feed.hint.history", "feed.baseAttacked", "feed.unitAttacked",
                    "feed.nukeDetected", "feed.nukeReady",
                )) {
                    add(UiStrings.get(k, UiLanguage.ZH))
                    add(UiStrings.get(k, UiLanguage.EN))
                }
                pendingSession.seatDisplayNames.values.forEach(::add)
            }
            if (extras.isNotEmpty()) {
                val uniqueChars = LinkedHashSet<Char>()
                for (s in extras) for (c in s) if (!c.isISOControl()) uniqueChars.add(c)
                if (uniqueChars.isNotEmpty()) {
                    val extraText = String(uniqueChars.toCharArray())
                    val layout = GlyphLayout()
                    layout.setText(fs.body, extraText)
                    layout.setText(fs.title, extraText)
                    layout.setText(fs.keyBold, extraText)
                }
            }
        }
    }

    fun stepSimulation(paused: Boolean, loading: Boolean, generation: Long): Boolean =
        simDriver.stepSimulation(
            current = session,
            graphics = graphics,
            sounds = sounds,
            scriptedCamera = scriptedCamera,
            cameraJoystick = cameraJoystick,
            cameraJoystickActive = cameraJoystickActive(paused),
            commandConsoleOpen = commandConsoleOpen,
            hudMenuOpen = hudMenuOpen,
            inMatchSettingsOpen = inMatchSettingsOpen,
            debugEnabled = debugLayerState.enabled,
            actorsInitialized = actorsInitialized,
            stage = if (actorsInitialized) stage else null,
            hudActionPanel = if (actorsInitialized) hudActionPanel else null,
            settlementOverlay = if (actorsInitialized) settlementOverlay else null,
            lastMouseMovedScreenX = shortcutRouter.lastMouseMovedScreenX,
            lastMouseMovedScreenY = shortcutRouter.lastMouseMovedScreenY,
            paused = paused,
            loading = loading,
            generation = generation,
            computeVisibleWorldRect = ::computeVisibleWorldRect,
            onTakeCameraFromJoystick = ::takeCameraFromJoystick,
            onRecordCameraJoystickPanned = { ptr, gen -> recordCameraJoystick("panned", ptr, gen) },
            onTakeOverCamera = ::takeOverCamera,
            onReleaseSounds = ::releaseSounds,
            onSettlementBannerOpened = {
                hudMenuOpen = false
                closeCommandConsole(generation)
                cancelInput(generation)
            },
            onCameraPanned = { mapInput.refreshDragOverlayAfterCameraChange() },
            onHudDirty = onHudDirty,
        )

    fun renderBattlefieldAndChrome(
        batch: SpriteBatch,
        shapes: ShapeRenderer,
        viewport: ScreenViewport,
        battlefieldCamera: OrthographicCamera,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
        paused: Boolean,
        profilingMatchFrame: Boolean,
    ) {
        val current = session ?: return
        val g = graphics ?: return
        val clip = Rectangle()
        val area = g.projection.mapArea
        val stagePerWorldX = viewport.worldWidth / battlefieldWidth
        val stagePerWorldY = viewport.worldHeight / battlefieldHeight
        stage.calculateScissors(
            Rectangle(
                (area.left * stagePerWorldX).toFloat(),
                (area.bottom * stagePerWorldY).toFloat(),
                (area.width * stagePerWorldX).toFloat(),
                (area.height * stagePerWorldY).toFloat(),
            ),
            clip,
        )
        batch.projectionMatrix = battlefieldCamera.combined
        shapes.projectionMatrix = battlefieldCamera.combined
        if (g.projection.hasPendingSmoothZoom) {
            if (g.projection.stepSmoothZoom(Gdx.graphics.deltaTime.toDouble())) {
                mapInput.refreshDragOverlayAfterCameraChange()
            }
        }
        if (actorsInitialized && touchControls && !paused && !hudMenuOpen && !inMatchSettingsOpen && !stepClock.isPaused) {
            mapInput.tickTouchGestures(Gdx.graphics.deltaTime)
        }
        val altHeld = Gdx.input != null &&
            (Gdx.input.isKeyPressed(Input.Keys.ALT_LEFT) || Gdx.input.isKeyPressed(Input.Keys.ALT_RIGHT))
        val alwaysShowHealthBars = altHeld ||
            userSettingsProvider().healthBarDisplayMode == HealthBarDisplayMode.ALWAYS
        if (ScissorStack.pushScissors(clip)) try {
            val terStart = if (profilingMatchFrame) System.nanoTime() else 0L
            TacticalBattlefieldOverlay.drawOutOfBoundsVoidAndMapFogBase(shapes, g.projection)
            batch.begin()
            g.drawTerrain(batch, current.frame)
            if (profilingMatchFrame) {
                batch.flush()
                hotspotProfiler.addClientStageNanos(HotspotStage.RENDER_TERRAIN, System.nanoTime() - terStart)
            }
            val entStart = if (profilingMatchFrame) System.nanoTime() else 0L
            val linePreviewItems = mapInput.touchLinePlacementPreview?.items.orEmpty()
            val singlePreviewForRender = if (linePreviewItems.size > 1) null else mapInput.constructionPreview
            g.drawEntities(batch, current.frame, singlePreviewForRender, current.selectedIds)
            TacticalBattlefieldOverlay.drawConstructionGhosts(
                batch = batch,
                session = current,
                projection = g.projection,
                activePreview = singlePreviewForRender,
                spriteProvider = { g.unitBodyRegion(it) },
                stampPreview = mapInput.blueprintStampPreview,
                rebuildMode = mapInput.blueprintRebuildMode,
                ghostDrawer = g.createBuildingGhostDrawer(batch),
                linePreviews = if (linePreviewItems.size > 1) linePreviewItems else emptyList(),
            )
            batch.end()
            mapInput.groundActionPreview?.takeIf { it.areaRadius > 0.0 }?.let { preview ->
                g.drawGroundActionAreaFill(shapes, preview)
            }
            Gdx.gl.glEnable(GL20.GL_BLEND)
            Gdx.gl.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
            shapes.begin(ShapeRenderer.ShapeType.Filled)
            g.drawHealthBarFills(shapes, current.frame, current.selectedIds, alwaysShowHealthBars = alwaysShowHealthBars)
            shapes.end()
            shapes.begin(ShapeRenderer.ShapeType.Line)
            g.drawOverlay(
                shapes, current.frame, current.selectedIds, mapInput.box,
                singlePreviewForRender, mapInput.groundActionPreview,
                current.selectedId.takeUnless { touchControls },
                drawLegacyRallyAndPatrol = false,
                alwaysShowHealthBars = alwaysShowHealthBars,
            )
            TacticalBattlefieldOverlay.drawTacticalWireframes(
                shapes = shapes,
                session = current,
                projection = g.projection,
                constructionPreview = singlePreviewForRender,
                theme = uiThemeProvider.currentTheme(),
                stampPreview = mapInput.blueprintStampPreview,
                rebuildMode = mapInput.blueprintRebuildMode,
                blueprintDragBox = mapInput.blueprintDragBox,
                blueprintDragBoxKind = mapInput.blueprintDragBoxKind,
                linePreviews = if (linePreviewItems.size > 1) linePreviewItems else emptyList(),
            )
            mapInput.sandboxPickPreview?.let { g.drawSandboxPick(shapes, current.frame, it) }
            if (effectiveDeveloperMode && debugLayerState.enabled) {
                CollisionBoxView.draw(
                    shapes,
                    current,
                    g.projection,
                    selectedIds = current.selectedIds,
                    showBoxes = debugLayerState.showBoxes,
                    showRoutes = debugLayerState.showRoutes,
                    showDetails = debugLayerState.showDetails,
                    showGrid = debugLayerState.showGrid,
                )
            }
            current.moveArrivalMarker?.let { arrival ->
                val projection = g.projection
                val tx = projection.x(arrival.originalTarget.x)
                val ty = projection.y(arrival.originalTarget.y)
                val sx = projection.x(arrival.stoppedAt.x)
                val sy = projection.y(arrival.stoppedAt.y)
                shapes.color = Color.YELLOW
                shapes.line(tx - 6f, ty - 6f, tx + 6f, ty + 6f)
                shapes.line(tx - 6f, ty + 6f, tx + 6f, ty - 6f)
                shapes.line(tx, ty, sx, sy)
                shapes.color = Color.GREEN
                shapes.circle(sx, sy, 7f)
            }
            if (actorsInitialized && touchControls) {
                mapInput.touchLongPressRing?.let { ring ->
                    val themeColors = uiThemeProvider.currentTheme().colors
                    shapes.color = if (ring.isBoxCharge) themeColors.value else themeColors.amber
                    val r = 16f + 10f * ring.progress
                    val cx = ring.uiCenter.x.toFloat()
                    val cy = ring.uiCenter.y.toFloat()
                    val segments = 24
                    val drawn = (segments * ring.progress).toInt().coerceAtLeast(1)
                    var prevX = cx + r
                    var prevY = cy
                    for (i in 1..drawn) {
                        val angle = (i.toDouble() / segments) * Math.PI * 2.0
                        val nx = cx + (kotlin.math.cos(angle) * r).toFloat()
                        val ny = cy + (kotlin.math.sin(angle) * r).toFloat()
                        shapes.line(prevX, prevY, nx, ny)
                        prevX = nx
                        prevY = ny
                    }
                }
            }
            shapes.end()
            g.drawFlameEffects(shapes, current.frame)
            if (profilingMatchFrame) hotspotProfiler.addClientStageNanos(HotspotStage.RENDER_ENTITIES, System.nanoTime() - entStart)
        } finally {
            ScissorStack.popScissors()
        }
        batch.projectionMatrix = viewport.camera.combined
        shapes.projectionMatrix = viewport.camera.combined
        if (!inMatchSettingsOpen) {
            val miniStart = if (profilingMatchFrame) System.nanoTime() else 0L
            val pulseProgress = if (minimapPulseElapsed >= 0f) (minimapPulseElapsed / MINIMAP_PULSE_DURATION_SEC).coerceIn(0f, 1f) else -1f
            val holdProgress = if (touchControls && minimapCapturedPointer != -1 && !minimapTouchDragging && !minimapTouchLongPressFired && minimapTouchHoldElapsed > 0.04f) {
                (minimapTouchHoldElapsed / MINIMAP_LONG_PRESS_SEC).coerceIn(0f, 1f)
            } else -1f
            g.drawMinimap(
                shapes = shapes,
                frame = current.frame,
                batch = batch,
                pulseWorld = minimapPulseWorld,
                pulseProgress = pulseProgress,
                holdWorld = if (holdProgress > 0f) minimapTouchPressWorld else null,
                holdProgress = holdProgress,
            )
            if (profilingMatchFrame) hotspotProfiler.addClientStageNanos(HotspotStage.RENDER_MINIMAP, System.nanoTime() - miniStart)
            if (cameraJoystickActive(paused)) drawCameraJoystick(shapes)
        }
    }

    fun renderModalLayerAndEndFrame(
        batch: SpriteBatch,
        viewport: ScreenViewport,
        profilingMatchFrame: Boolean,
        hudDrawStartNanos: Long,
    ) {
        val current = session
        val showHudModal = current != null && !inMatchSettingsOpen && actorsInitialized && (hudMenuOpen || stepClock.isPaused)
        val showSettlementModal = current != null && !inMatchSettingsOpen && actorsInitialized && settlementOverlay.blocksBattlefieldInput
        if (showHudModal || showSettlementModal) {
            batch.projectionMatrix = viewport.camera.combined
            batch.begin()
            if (showHudModal && !showSettlementModal) {
                hudOverlay.drawModalLayer(batch, 1f)
            }
            if (showSettlementModal) {
                settlementOverlay.drawHighestModalLayer(batch, 1f)
            }
            batch.end()
        }
        if (profilingMatchFrame && current != null) {
            val endNs = System.nanoTime()
            hotspotProfiler.addClientStageNanos(HotspotStage.RENDER_HUD, endNs - hudDrawStartNanos)
            hotspotProfiler.endMatchFrame(
                stepIndex = current.observation.stepIndex,
                executedSubsteps = lastPacingFrame.executedSteps,
                pendingSteps = lastPacingFrame.pendingSteps,
                requestedRate = stepClock.rate.multiplier,
                actualMultiplier = stepClock.actualMultiplier,
                liveUnits = current.liveUnitCountForProfiler,
                activeFlowFields = current.activeFlowFieldCountForProfiler,
                cachedFlowFields = current.cachedFlowFieldCountForProfiler,
                endNanos = endNs,
            )
        }
    }

    fun syncHud(
        stageWidth: Float,
        stageHeight: Float,
        paused: Boolean = host.isHostPaused,
        generation: Long = host.activeGeneration,
        settingsActor: Actor? = host.inMatchSettingsActor(),
    ) {
        updateHud(stageWidth, stageHeight, paused, generation, settingsActor)
    }

    fun updateHud(
        stageWidth: Float,
        stageHeight: Float,
        paused: Boolean,
        generation: Long,
        settingsActor: Actor? = null,
    ) {
        if (!actorsInitialized) return
        graphics?.let { g ->
            val dock = effectiveMinimapDock()
            val safeInsets = host.currentSafeInsets()
            if (dock != lastAppliedMinimapDock || safeInsets != lastAppliedSafeInsets) {
                syncMinimapDock(g)
            }
        }
        hudCoordinator.updateHud(
            stage = stage,
            stageWidth = stageWidth,
            stageHeight = stageHeight,
            paused = paused,
            generation = generation,
            current = session,
            graphics = graphics,
            scriptedCamera = scriptedCamera,
            stepClock = stepClock,
            lastPacingFrame = lastPacingFrame,
            lastFrameMs = simDriver.lastFrameMs,
            maxFrameMsWindow = simDriver.maxFrameMsWindow,
            lastCursorWorld = shortcutRouter.lastCursorWorld,
            activeMapId = activeMapId,
            hudMenuOpen = hudMenuOpen,
            inMatchSettingsOpen = inMatchSettingsOpen,
            commandConsoleOpen = commandConsoleOpen,
            commandPickError = commandPickError,
            debugLayerState = debugLayerState,
            joystickActive = cameraJoystickActive(paused),
            hudOverlay = hudOverlay,
            hudActionPanel = hudActionPanel,
            hudGroupBar = hudGroupBar,
            hudDebugOverlay = hudDebugOverlay,
            hudConsole = hudConsole,
            messageFeedOverlay = messageFeedOverlay,
            settlementOverlay = settlementOverlay,
            minimapActor = minimapActor,
            cameraJoystickArea = cameraJoystickArea,
            mapInput = mapInput,
            settingsActor = settingsActor,
            onCloseCommandConsole = ::closeCommandConsole,
            touchLeftControls = touchLeftControls,
            touchPlacementBar = touchPlacementBar,
            userSettings = userSettingsProvider(),
            deviceFormFactor = host.deviceFormFactor,
            safeInsets = host.currentSafeInsets(),
        )
    }

    fun drawnActions(paused: Boolean): List<DrawnAction> {
        if (!actorsInitialized) return emptyList()
        val current = session
        val entries = mutableListOf<DrawnAction>()
        if (current != null) entries += hudOverlay.drawnActions()
        if (effectiveDeveloperMode && debugLayerState.enabled) entries += hudDebugOverlay.drawnActions()
        entries += DrawnAction("camera-joystick-area", cameraJoystickArea, "Camera joystick", enabled = cameraJoystickActive(paused))
        if (effectiveDeveloperMode && commandConsoleOpen && current?.canDeploy == true) entries += hudConsole.drawnActions()
        entries += DrawnAction("minimap", minimapActor, "Minimap", enabled = current != null)
        if (current != null) {
            entries += hudActionPanel.drawnActions()
            entries += hudGroupBar.drawnActions()
            entries += messageFeedOverlay.drawnActions()
            entries += touchLeftControls.drawnActions()
            entries += touchPlacementBar.drawnActions()
            entries += settlementOverlay.drawnActions()
        }
        return entries
    }

    fun registerAutomationButtons(registerActor: (String, Actor, Boolean) -> Unit) {
        if (!actorsInitialized || session?.isOpen != true) return
        for (da in hudOverlay.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        if (effectiveDeveloperMode && debugLayerState.enabled) {
            for (da in hudDebugOverlay.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        }
        if (effectiveDeveloperMode && commandConsoleOpen && session?.canDeploy == true) {
            for (da in hudConsole.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        }
        for (da in hudActionPanel.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        for (da in hudGroupBar.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        for (da in messageFeedOverlay.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        for (da in touchLeftControls.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        for (da in touchPlacementBar.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        for (da in settlementOverlay.drawnActions()) if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
    }

    fun buildAutomationSnapshot(
        presentationReady: Boolean,
        viewport: ScreenViewport,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
    ): Map<String, Any?> {
        val current = session?.takeIf { it.isOpen }
        val g = graphics
        val w = Gdx.graphics?.width ?: 1
        val h = Gdx.graphics?.height ?: 1
        val worldToScreenMap = if (current != null && g != null && presentationReady && actorsInitialized) {
            val stagePerWorldX = viewport.worldWidth / battlefieldWidth
            val stagePerWorldY = viewport.worldHeight / battlefieldHeight
            fun toScreen(wx: Double, wy: Double): Vector2 {
                val stX = g.projection.x(wx) * stagePerWorldX
                val stY = g.projection.y(wy) * stagePerWorldY
                return stage.stageToScreenCoordinates(Vector2(stX, stY))
            }
            val p0 = toScreen(0.0, 0.0)
            val p1 = toScreen(100.0, 100.0)
            mapOf(
                "offsetX" to p0.x.toDouble(),
                "offsetY" to p0.y.toDouble(),
                "scaleX" to ((p1.x - p0.x) / 100.0),
                "scaleY" to ((p1.y - p0.y) / 100.0),
            )
        } else null

        val p1Entities = if (current != null && worldToScreenMap != null) {
            val ox = worldToScreenMap.getValue("offsetX")
            val oy = worldToScreenMap.getValue("offsetY")
            val scX = worldToScreenMap.getValue("scaleX")
            val scY = worldToScreenMap.getValue("scaleY")
            val aliveP1 = current.observation.units.filter { it.alive && it.ownerPlayerId == current.localPlayerId }
            val buildingsAndBuilders = aliveP1.filter { current.isBuilding(it.typeId) || it.typeId == "builder" }
            val mobiles = aliveP1.filter { !current.isBuilding(it.typeId) && it.typeId != "builder" }
            (buildingsAndBuilders.take(12) + mobiles.take(16)).distinctBy { it.unitId }.map { u ->
                val sx = kotlin.math.round(ox + u.position.x * scX).toInt().coerceIn(0, (w - 1).coerceAtLeast(0))
                val sy = kotlin.math.round(oy + u.position.y * scY).toInt().coerceIn(0, (h - 1).coerceAtLeast(0))
                mapOf(
                    "unitId" to u.unitId, "typeId" to u.typeId, "mobile" to !current.isBuilding(u.typeId),
                    "worldX" to u.position.x, "worldY" to u.position.y, "screenX" to sx, "screenY" to sy,
                )
            }
        } else emptyList()

        return mapOf(
            "hasSession" to (current != null),
            "stepIndex" to current?.observation?.stepIndex,
            "rate" to stepClock.rate.multiplier,
            "actualMultiplier" to stepClock.actualMultiplier,
            "pendingSteps" to lastPacingFrame.pendingSteps,
            "selectedCount" to (current?.selectedIds?.size ?: 0),
            "p1AliveCount" to (current?.observation?.units?.count { it.alive && it.ownerPlayerId == current.localPlayerId } ?: 0),
            "debugLayer" to mapOf(
                "enabled" to debugLayerState.enabled,
                "showBoxes" to debugLayerState.showBoxes,
                "showRoutes" to debugLayerState.showRoutes,
                "showDetails" to debugLayerState.showDetails,
                "showGrid" to debugLayerState.showGrid,
                "showHotspots" to debugLayerState.showHotspots,
            ),
            "visualAssets" to activeVisuals?.let {
                mapOf("source" to it.selection.source.value, "profile" to it.profileId, "identity" to it.identity)
            },
            "camera" to g?.projection?.let { map ->
                mapOf(
                    "centerX" to map.camera.center.x, "centerY" to map.camera.center.y, "zoom" to map.camera.zoom,
                    "minZoom" to map.minZoom, "maxZoom" to map.maxZoom,
                    "worldWidth" to map.worldWidth, "worldHeight" to map.worldHeight,
                )
            },
            "settlementPhase" to (if (actorsInitialized) settlementOverlay.phase.name else "HIDDEN"),
            "surrenderConfirmOpen" to (if (actorsInitialized) settlementOverlay.surrenderConfirmOpen else false),
            "commandConsoleOpen" to commandConsoleOpen,
            "effectiveDeveloperMode" to effectiveDeveloperMode,
            "messageFeedCount" to messageStreamState.allEntries.size,
            "worldToScreen" to worldToScreenMap,
            "p1Entities" to p1Entities,
            "passableLandAnchors" to cachedPassableLandAnchors,
        )
    }

    fun setCameraForAutomation(centerX: Double, centerY: Double, zoom: Double? = null): Map<String, Any?> {
        val proj = checkNotNull(graphics?.projection) { "No active map projection" }
        takeOverCamera("automation")
        if (zoom != null && zoom.isFinite() && zoom > 0.0) {
            proj.restoreCamera(proj.camera.copy(center = Position(centerX, centerY), zoom = zoom.coerceIn(proj.minZoom, proj.maxZoom)))
        } else {
            proj.centerOn(Position(centerX, centerY))
        }
        return mapOf(
            "centerX" to proj.camera.center.x, "centerY" to proj.camera.center.y, "zoom" to proj.camera.zoom,
            "minZoom" to proj.minZoom, "maxZoom" to proj.maxZoom,
        )
    }

    fun beginGlobalBlueprintPlacementForAutomation(typeId: String): Boolean =
        if (actorsInitialized) mapInput.beginGlobalBlueprintPlacement(typeId) else false

    fun pushMessageFeedForAutomation(bodyText: String, worldPos: Position? = null) {
        val step = session?.observation?.stepIndex ?: 0L
        messageStreamState.pushEntry(
            stepIndex = step,
            bodyText = bodyText,
            category = MatchFeedCategory.MILESTONE_UNIT_PRODUCED,
            worldJump = worldPos,
        )
        onHudDirty()
    }

    fun worldToScreenForAutomation(worldX: Double, worldY: Double): Pair<Int, Int>? {
        val proj = graphics?.projection ?: return null
        if (!actorsInitialized) return null
        val pt = com.badlogic.gdx.math.Vector2(proj.x(worldX), proj.y(worldY))
        stage.stageToScreenCoordinates(pt)
        return pt.x.toInt() to pt.y.toInt()
    }

    fun deployProjectiles(requestId: String, batch: SandboxCommand.ProjectileBatch): SandboxCommandReceipt {
        val active = checkNotNull(session) { "No active match" }
        check(effectiveDeveloperMode && active.canDeploy) { "Deployment is disabled" }
        return active.submitSandboxProjectiles(requestId, batch)
    }

    fun deploymentReceipt(sequence: Long): SandboxCommandReceipt? =
        session?.takeIf { effectiveDeveloperMode && it.canDeploy }?.sandboxReceipt(sequence)

    private fun applyProjectionViewportMetrics(
        projection: MapProjection,
        viewport: ScreenViewport,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
    ) {
        val safeInsets = host.currentSafeInsets()
        val sideW = UiTokens.SIDEBAR_WIDTH.coerceAtMost(
            (viewport.worldWidth - safeInsets.left.coerceAtLeast(0f) - safeInsets.right.coerceAtLeast(0f) - UiTokens.SCREEN_MARGIN * 2f).coerceAtLeast(160f),
        ).toDouble() + safeInsets.right.coerceAtLeast(0f).toDouble()
        val pxPerUi = if (battlefieldWidth > 0f && viewport.screenWidth > 0) {
            viewport.screenWidth.toDouble() / battlefieldWidth.toDouble()
        } else 1.0
        projection.updateViewportMetrics(
            width = battlefieldWidth.toDouble(),
            height = battlefieldHeight.toDouble(),
            rightInset = sideW,
            pixelsPerUiUnit = pxPerUi,
        )
    }

    private fun computeVisibleWorldRect(projection: MapProjection?): Rectangle? {
        val map = projection ?: return null
        val bfRight = map.mapArea.left + (map.mapArea.width - map.sidebarRightInset.coerceAtLeast(0.0)).coerceAtLeast(1.0)
        val tl = map.clippedWorld(map.mapArea.left, map.mapArea.bottom + map.mapArea.height) ?: return null
        val br = map.clippedWorld(bfRight, map.mapArea.bottom) ?: return null
        val minX = minOf(tl.x, br.x).toFloat()
        val maxX = maxOf(tl.x, br.x).toFloat()
        val minY = minOf(tl.y, br.y).toFloat()
        val maxY = maxOf(tl.y, br.y).toFloat()
        return Rectangle(minX, minY, (maxX - minX).coerceAtLeast(1f), (maxY - minY).coerceAtLeast(1f))
    }

    fun onResize(viewport: ScreenViewport, battlefieldWidth: Float, battlefieldHeight: Float) {
        graphics?.let { g ->
            applyProjectionViewportMetrics(g.projection, viewport, battlefieldWidth, battlefieldHeight)
            syncMinimapDock(g, viewport)
        }
    }

    fun onPause(generation: Long) {
        simDriver.onPause()
        shortcutRouter.resetPointerState()
        cancelInput(generation)
        releaseSounds()
        if (host.isAndroidPlatform) suspendedCamera = graphics?.projection?.camera ?: suspendedCamera
    }

    fun recreateTouchGraphicsAfterResume(
        originalDirectory: Path?,
        activeRoot: Path,
        activeUiTheme: UiTheme,
        viewport: ScreenViewport,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
    ) {
        graphics = session?.let { current ->
            val origRoot = TmxSkirmishScenarioBuilder.tilesetFallbackRoots(originalDirectory).firstOrNull()
            val bound = activeVisuals?.let { v -> current.renderResources.bindVisuals(v, originalTilesetRoot = origRoot) }
                ?: current.renderResources.resolveTileAtlases(null, origRoot)
            SandboxGraphics.load(bound, activeRoot, fullBattlefield = true, uiTheme = activeUiTheme)
        }
        graphics?.let { g ->
            syncMinimapDock(g, viewport)
            val map = g.projection
            applyProjectionViewportMetrics(map, viewport, battlefieldWidth, battlefieldHeight)
            suspendedCamera?.let(map::restoreCamera)
            scriptedCamera?.rebind(map)
        }
        suspendedCamera = null
    }

    fun ensureSoundsAfterResume(generation: Long) {
        val current = session ?: return
        uiAudio.bindResolvedSounds(activeVisuals?.resolvedSounds)
        if (sounds == null) {
            sounds = activeVisuals?.resolvedSounds?.let { resources ->
                SoundPlayback(
                    current.consumeSounds(checkNotNull(graphics).projection.soundListener()),
                    resources,
                    soundFactory,
                    evidence.withGeneration(generation),
                ).also {
                    it.volumeMultiplierProvider = effectiveAudioVolumeProvider
                }
            }
        }
    }

    fun onResumed(generation: Long) {
        simDriver.onResumed()
        if (touchControls && session != null) recordCameraJoystick("resumed", null, generation)
    }

    fun releaseGraphicsAndSoundsForPresentationDispose(): SandboxGraphics? {
        actorsInitialized = false
        hudCoordinator.resetDirtyCaches(clearSnapshot = false)
        releaseSounds()
        val closingGraphics = graphics
        graphics = null
        return closingGraphics
    }

    fun releaseSounds() {
        val closing = sounds
        sounds = null
        closing?.close()
        uiAudio.releaseLoadedSounds()
    }

    fun closeUiAudioFinal() = uiAudio.close()

    fun flushHotspotSummaryIfReady() {
        val out = hotspotSummaryPath ?: return
        if (hotspotProfiler.totalMatchFrames <= 0L) return
        runCatching { hotspotProfiler.writeSummaryJson(out) }.onFailure { err ->
            Gdx.app?.error("hotspot-profiler", "Failed to write hotspot-summary.json to $out", err)
        }
    }

    fun closeMatchResources(generation: Long) {
        flushHotspotSummaryIfReady()
        cachedPassableLandAnchors = emptyList()
        debugLayerState = debugLayerState.reset()
        shortcutRouter.resetForMatchClose()
        inMatchSettingsOpen = false
        hudMenuOpen = false
        hudEvents.clear()
        messageStreamState.clear()
        if (actorsInitialized) settlementOverlay.reset()
        hudCoordinator.resetDirtyCaches(clearSnapshot = true)
        closeCommandConsole(generation)
        cancelInput(generation)
        simDriver.resetForNewMatch()
        val closingSession = session; session = null
        val closingGraphics = graphics; graphics = null
        val closingSounds = sounds; sounds = null
        scriptedCamera = null
        suspendedCamera = null
        activeVisuals = null
        matchStartupNotices = emptyList()
        listOf<() -> Unit>({ closingSounds?.close() }, { uiAudio.releaseLoadedSounds() }, { closingSession?.close() }, { closingGraphics?.close() }).forEach { cleanup ->
            try {
                cleanup()
            } catch (failure: Exception) {
                evidence.recordFailure("cleanup-error", failure)
                Gdx.app?.error("p001-cleanup", "Cleanup failed", failure)
            }
        }
    }

    fun closeConsoleAndCancelInputForModal(generation: Long) {
        closeCommandConsole(generation)
        cancelInput(generation)
    }

    fun cancelInput(generation: Long = 0L) {
        touchOwnership.clearAll()
        resetMinimapTouchState()
        clearCameraJoystick("input-cancel", generation)
        shortcutRouter.resetKeyState()
        if (actorsInitialized) {
            hudGroupBar.cancelHold()
            hudActionPanel.cancelActivePresses()
            touchLeftControls.cancelActivePresses()
            touchPlacementBar.cancelActivePresses()
            messageFeedOverlay.cancelActivePresses()
            settlementOverlay.cancelActivePresses()
            mapInput.cancel()
        }
    }

    private fun openCommandConsole(generation: Long, swallowKeyTyped: Boolean = false) {
        if (!actorsInitialized) return
        mapInput.cancel()
        commandConsoleOpen = true
        shortcutRouter.swallowNextSlashTyped = swallowKeyTyped
        commandPickError = null
        commandField.text = ""
        stage.keyboardFocus = commandField
        if (touchControls) {
            Gdx.input?.setOnscreenKeyboardVisible(true)
        }
        onHudDirty()
        evidence.record("sandbox-console") { mapOf("generation" to generation, "open" to true) }
    }

    private fun closeCommandConsole(generation: Long) {
        shortcutRouter.swallowNextSlashTyped = false
        if (!commandConsoleOpen) return
        commandConsoleOpen = false
        if (actorsInitialized && stage.keyboardFocus === commandField) {
            stage.keyboardFocus = null
        }
        if (touchControls) {
            Gdx.input?.setOnscreenKeyboardVisible(false)
        }
        onHudDirty()
        evidence.record("sandbox-console") { mapOf("generation" to generation, "open" to false) }
    }

    private fun beginPickedCommand(mode: SandboxPick?, error: String, generation: Long) {
        if (mode == null) {
            commandPickError = error
        } else {
            commandPickError = null
            closeCommandConsole(generation)
            mapInput.beginSandboxPick(mode)
        }
        onHudDirty()
    }

    private fun toggleDebugLayer(generation: Long) {
        val current = session?.takeIf { it.isOpen } ?: return
        if (!effectiveDeveloperMode) return
        debugLayerState = debugLayerState.toggleEnabled()
        evidence.record("collision-box-view") {
            mapOf(
                "enabled" to debugLayerState.enabled,
                "boxes" to debugLayerState.showBoxes,
                "routes" to debugLayerState.showRoutes,
                "details" to debugLayerState.showDetails,
                "grid" to debugLayerState.showGrid,
                "generation" to generation,
                "stepIndex" to current.observation.stepIndex,
            )
        }
        onHudDirty()
    }

    private fun toggleDebugSubLayer(layer: String, generation: Long) {
        val current = session?.takeIf { it.isOpen } ?: return
        if (!effectiveDeveloperMode || !debugLayerState.enabled) return
        debugLayerState = when (layer) {
            "boxes" -> debugLayerState.toggleBoxes()
            "routes" -> debugLayerState.toggleRoutes()
            "details" -> debugLayerState.toggleDetails()
            "grid" -> debugLayerState.toggleGrid()
            "hotspots" -> debugLayerState.toggleHotspots()
            else -> debugLayerState
        }
        evidence.record("collision-box-view") {
            mapOf(
                "enabled" to debugLayerState.enabled,
                "layer" to layer,
                "boxes" to debugLayerState.showBoxes,
                "routes" to debugLayerState.showRoutes,
                "details" to debugLayerState.showDetails,
                "grid" to debugLayerState.showGrid,
                "hotspots" to debugLayerState.showHotspots,
                "generation" to generation,
                "stepIndex" to current.observation.stepIndex,
            )
        }
        onHudDirty()
    }

    fun cameraJoystickActive(paused: Boolean): Boolean {
        if (!touchControls || paused || hudMenuOpen || inMatchSettingsOpen || session == null) return false
        return touchCameraJoystickEnabledProvider(session)
    }

    private fun takeOverCamera(reason: String) {
        scriptedCamera?.takeOver(reason)
        hudEvents.setCameraFollowing(scriptedCamera?.followsUnit == true)
        if (actorsInitialized) hudOverlay.syncEventStream(hudEvents)
    }

    private fun takeCameraFromJoystick() {
        if (cameraJoystick.steering) takeOverCamera("joystick")
    }

    private fun clearCameraJoystick(event: String, generation: Long, systemPointer: Int? = null) {
        val held = cameraJoystick.pointer
        if (held != null) touchOwnership.release(held)
        if (cameraJoystick.cancel() || systemPointer != null) recordCameraJoystick(event, held, generation, systemPointer)
    }

    private fun recordCameraJoystick(event: String, pointer: Int?, generation: Long, systemPointer: Int? = null) {
        evidence.record("camera-joystick") {
            val map = graphics?.projection
            mapOf(
                "event" to event, "generation" to generation, "stepIndex" to session?.observation?.stepIndex,
                "enabled" to (session?.options?.cameraJoystickEnabled == true), "pointer" to pointer,
                "systemPointer" to systemPointer, "owner" to cameraJoystick.pointer,
                "center" to map?.camera?.center?.fields(), "zoom" to map?.camera?.zoom,
            )
        }
    }

    private fun drawCameraJoystick(shapes: ShapeRenderer) {
        val area = cameraJoystickArea
        val radius = area.width / 2f
        val x = area.x + radius
        val y = area.y + radius
        val direction = cameraJoystick.direction
        Gdx.gl.glEnable(GL20.GL_BLEND)
        Gdx.gl.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
        shapes.begin(ShapeRenderer.ShapeType.Filled)
        shapes.setColor(UiTokens.RAIL.r, UiTokens.RAIL.g, UiTokens.RAIL.b, 0.45f)
        shapes.circle(x, y, radius, 40)
        shapes.setColor(0.788f, 0.820f, 0.835f, 0.55f)
        shapes.circle(x + direction.x.toFloat() * radius * .58f, y + direction.y.toFloat() * radius * .58f, radius * .35f, 28)
        shapes.end()
        shapes.begin(ShapeRenderer.ShapeType.Line)
        shapes.setColor(UiTokens.LINE.r, UiTokens.LINE.g, UiTokens.LINE.b, 0.90f)
        shapes.circle(x, y, radius, 40)
        shapes.end()
        Gdx.gl.glDisable(GL20.GL_BLEND)
    }

    private var lastAppliedMinimapDock: MinimapDockPosition? = null
    private var lastAppliedSafeInsets: DisplaySafeInsets? = null

    private fun effectiveMinimapDock(): MinimapDockPosition =
        userSettingsProvider().effectiveMinimapDockPosition(host.deviceFormFactor)

    private fun syncMinimapDock(g: SandboxGraphics, viewport: com.badlogic.gdx.utils.viewport.Viewport = stage.viewport) {
        val dock = effectiveMinimapDock()
        val safeInsets = host.currentSafeInsets()
        lastAppliedMinimapDock = dock
        lastAppliedSafeInsets = safeInsets
        g.updateMinimapAspect(viewport.screenWidth, viewport.screenHeight, viewport.worldWidth, viewport.worldHeight, dock, safeInsets)
        syncMinimapActorBounds(g)
    }

    private fun syncMinimapActorBounds(g: SandboxGraphics) {
        if (!actorsInitialized) return
        val area = g.minimap.area
        minimapActor.setBounds(area.left.toFloat(), area.bottom.toFloat(), area.width.toFloat(), area.height.toFloat())
    }

    private fun battlefieldAt(screenX: Int, screenY: Int): Boolean {
        if (!actorsInitialized) return true
        if (settlementOverlay.blocksBattlefieldInput) return false
        val point = stage.screenToStageCoordinates(Vector2(screenX.toFloat(), screenY.toFloat()))
        if (hudOverlay.containsHudPoint(point.x, point.y)) return false
        if (hudActionPanel.containsPoint(point.x, point.y) ||
            hudActionPanel.isPointInTouchPreviewCard(point.x, point.y) ||
            hudActionPanel.isPointInTargetModeCard(point.x, point.y)
        ) return false
        if (hudGroupBar.containsPoint(point.x, point.y)) return false
        if (touchLeftControls.containsPoint(point.x, point.y)) return false
        if (touchPlacementBar.containsPoint(point.x, point.y)) return false
        if (hudConsole.containsPoint(point.x, point.y)) return false
        if (messageFeedOverlay.hit(point.x, point.y, true) != null) return false
        if (settlementOverlay.hit(point.x, point.y, true) != null) return false
        val hit = stage.hit(point.x, point.y, true)
        return hit == null || hit === stage.root || hudOverlay.isPauseOnlyScrimActor(hit)
    }

    companion object {
        internal fun dispatchCommonCommand(
            session: SandboxSession,
            mapInput: SandboxInput?,
            hudEvents: HudEventStream?,
            cmdId: String,
            uiAudio: ClientUiAudioRouter? = null,
        ) = HudCommandDispatcher.dispatchCommonCommand(session, mapInput, hudEvents, cmdId, uiAudio)

        internal fun dispatchExclusiveAction(
            session: SandboxSession,
            mapInput: SandboxInput?,
            hudEvents: HudEventStream?,
            key: HudActionKeyModel,
            cancel: Boolean,
            uiAudio: ClientUiAudioRouter? = null,
        ) = HudCommandDispatcher.dispatchExclusiveAction(session, mapInput, hudEvents, key, cancel, uiAudio)

        internal fun dispatchSelectSlot(
            session: SandboxSession,
            mapInput: SandboxInput?,
            slotNum: Int,
        ) = HudCommandDispatcher.dispatchSelectSlot(session, mapInput, slotNum)

        internal fun computePassableLandAnchors(
            map: MapDefinition,
            obs: PlayerObservation,
        ): List<Map<String, Double>> {
            val w = map.widthTiles
            val h = map.heightTiles
            if (w < 12 || h < 12) return emptyList()
            fun isClearPad(cx: Int, cy: Int, halfSpan: Int): Boolean {
                if (cx - halfSpan < 1 || cx + halfSpan >= w - 1 || cy - halfSpan < 1 || cy + halfSpan >= h - 1) return false
                for (r in (cy - halfSpan)..(cy + halfSpan)) {
                    for (c in (cx - halfSpan)..(cx + halfSpan)) {
                        if (map.blocking.isBlocked(c, r) || map.isResourcePool(c, r)) return false
                    }
                }
                return true
            }
            val base = obs.units.firstOrNull { it.alive && it.ownerPlayerId == obs.playerId }?.position
                ?: Position(w * map.tileWidth * 0.5, h * map.tileHeight * 0.5)
            val baseCol = (base.x / map.tileWidth).toInt().coerceIn(0, w - 1)
            val baseRow = (base.y / map.tileHeight).toInt().coerceIn(0, h - 1)
            val nearPads = mutableListOf<Pair<Int, Int>>()
            for (ring in 6..48 step 3) {
                if (nearPads.size >= 4) break
                val candidates = listOf(
                    (baseCol + ring) to baseRow,
                    (baseCol - ring) to baseRow,
                    baseCol to (baseRow + ring),
                    baseCol to (baseRow - ring),
                    (baseCol + ring) to (baseRow + ring),
                    (baseCol - ring) to (baseRow + ring),
                    (baseCol + ring) to (baseRow - ring),
                    (baseCol - ring) to (baseRow - ring),
                )
                for ((cc, rr) in candidates) {
                    if (nearPads.size >= 4) break
                    if (isClearPad(cc, rr, 3) && nearPads.all { kotlin.math.hypot((it.first - cc).toDouble(), (it.second - rr).toDouble()) >= 7.0 }) {
                        nearPads += cc to rr
                    }
                }
            }
            val farTargets = mutableListOf<Pair<Int, Int>>()
            val stepCol = maxOf(6, w / 9)
            val stepRow = maxOf(6, h / 9)
            for (rr in stepRow until (h - stepRow) step stepRow) {
                for (cc in stepCol until (w - stepCol) step stepCol) {
                    if (isClearPad(cc, rr, 2)) {
                        val distFromBase = kotlin.math.hypot((cc - baseCol).toDouble(), (rr - baseRow).toDouble())
                        if (distFromBase >= 22.0 && farTargets.all { kotlin.math.hypot((it.first - cc).toDouble(), (it.second - rr).toDouble()) >= 20.0 }) {
                            farTargets += cc to rr
                        }
                    }
                }
            }
            val orderedFar = farTargets.sortedBy { kotlin.math.hypot((it.first - baseCol).toDouble(), (it.second - baseRow).toDouble()) }.take(6)
            return (nearPads + orderedFar).map { (c, r) ->
                mapOf("x" to (c + 0.5) * map.tileWidth, "y" to (r + 0.5) * map.tileHeight)
            }
        }

        private const val MINIMAP_LONG_PRESS_SEC: Float = 0.35f
        private const val MINIMAP_PULSE_DURATION_SEC: Float = 0.55f
        private const val MINIMAP_DRAG_CANCEL_SQ: Float = 64f
    }
}
