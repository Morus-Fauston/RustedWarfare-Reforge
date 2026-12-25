package com.rustedwarfare.reforge.client
import com.rustedwarfare.reforge.client.save.*

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.InputProcessor
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.SandboxCommandReceipt
import java.nio.file.Path
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Dedicated in-game match host coordinating [InGameSimulationDriver], [InGameHudCoordinator],
 * [InGameShortcutRouter], [HudCommandDispatcher], Scene2D match actors, and battlefield rendering.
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

    internal val touchControls: Boolean get() = host.touchControls
    private val development: Boolean get() = host.development
    /** Effective in-match developer mode: process-level `--development true` OR per-match developer toggle. */
    val effectiveDeveloperMode: Boolean get() = development || session?.developerMode == true
    internal val evidence: ClientEvidence get() = host.evidence
    internal val soundFactory: PlaybackSoundFactory get() = host.soundFactory
    internal val hotspotProfiler: LiveHotspotProfiler get() = host.hotspotProfiler
    internal val environment get() = host.environment
    internal val diagnosticsDirectory: Path? get() = host.diagnosticsDirectory
    internal val hotspotSummaryPath: Path? get() = host.hotspotSummaryPath
    internal val uiThemeProvider: UiThemeProvider = UiThemeProvider { host.currentUiTheme() }
    internal val fontsProvider: () -> UiFontSet? = { host.currentFonts() }
    internal val fallbackFontProvider: () -> BitmapFont = { host.fallbackFont() }
    internal val commandIconProvider: (String) -> TextureRegion? = { host.commandIcon(it) }
    internal val effectiveAudioVolumeProvider: () -> Float = { host.effectiveAudioVolume() }
    internal val userSettingsProvider: () -> UserSettings = { host.currentUserSettings() }
    private val touchCameraJoystickEnabledProvider: (SandboxSession?) -> Boolean = { host.isTouchCameraJoystickEnabled(it) }
    internal val onRequestRestartMatch: () -> Unit = { host.requestRestartMatch() }
    internal val onRequestLeaveMatch: () -> Unit = { host.requestLeaveMatch() }
    internal val onOpenInMatchSettings: () -> Unit = { host.openInMatchSettings() }
    internal val onHudDirty: () -> Unit = { host.notifyHudStateMutated() }

    var session: SandboxSession? = null
        internal set
    internal var saveControls: SaveControls? = null
    var graphics: SandboxGraphics? = null
        internal set
    var activeVisuals: PreparedVisualAssets? = null
    internal var sounds: SoundPlayback? = null
    internal val uiAudio: ClientUiAudioRouter = host.uiAudio ?: ClientUiAudioRouter(
        soundFactory = soundFactory,
        effectiveVolumeProvider = effectiveAudioVolumeProvider,
        evidence = evidence,
    )
    internal val messageStreamState: MatchMessageStreamState = MatchMessageStreamState()
    internal var scriptedCamera: OfflineCameraController? = null
    internal var suspendedCamera: MapCamera? = null
    internal val cameraJoystick = FixedCameraJoystick()
    internal val touchOwnership = TouchPointerOwnership()
    internal var minimapCapturedPointer: Int = -1
    internal var minimapTouchPressX: Float = 0f
    internal var minimapTouchPressY: Float = 0f
    internal var minimapTouchPressWorld: Position? = null
    internal var minimapTouchHoldElapsed: Float = 0f
    internal var minimapTouchDragging: Boolean = false
    internal var minimapTouchLongPressFired: Boolean = false
    internal var minimapPulseWorld: Position? = null
    internal var minimapPulseElapsed: Float = -1f
    internal var cancelMinimapColorTogglePress: () -> Unit = {}

    internal fun resetMinimapTouchState() {
        minimapCapturedPointer = -1
        minimapTouchPressWorld = null
        minimapTouchHoldElapsed = 0f
        minimapTouchDragging = false
        minimapTouchLongPressFired = false
    }

    internal fun triggerMinimapPulse(world: Position) {
        minimapPulseWorld = world
        minimapPulseElapsed = 0f
    }

    val hudEvents = HudEventStream()
    var hudMenuOpen = false
        internal set
    var inMatchSettingsOpen = false
    var commandConsoleOpen = false
        internal set
    internal var commandPickError: String? = null
    internal fun currentSafeInsets(): DisplaySafeInsets = host.currentSafeInsets()

    var debugLayerState = HudDebugLayerState()
        internal set
    internal var activeMapId: String = "sandbox"
    internal var cachedPassableLandAnchors: List<Map<String, Double>> = emptyList()
    internal var matchStartupNotices: List<String> = emptyList()

    internal val simDriver = InGameSimulationDriver(
        touchControlsProvider = { touchControls },
        developmentProvider = { effectiveDeveloperMode },
        evidence = evidence,
        hotspotProfiler = hotspotProfiler,
        userSettingsProvider = userSettingsProvider,
        hudEvents = hudEvents,
        messageStreamState = messageStreamState,
        uiAudio = uiAudio,
    )
    internal val hudCoordinator = InGameHudCoordinator(
        touchControlsProvider = { touchControls },
        developmentProvider = { effectiveDeveloperMode },
        uiThemeProvider = uiThemeProvider,
        fontsProvider = fontsProvider,
        hotspotProfiler = hotspotProfiler,
        hudEvents = hudEvents,
        showIdleBuilderBadgeProvider = { userSettingsProvider().showIdleBuilderBadge },
    )

    private val actorFactory = InGameMatchActorFactory(this)
    internal val renderPipeline = InGameMatchRenderPipeline(this)
    internal val lifecycleController = InGameMatchLifecycleController(this)

    internal fun clearTouchPreviewIfReady() {
        touchOwnership.clearAll()
        resetMinimapTouchState()
        cancelMinimapColorTogglePress()
        clearCameraJoystick("touch-mode-change", host.activeGeneration)
        shortcutRouter.resetOnInputModeSwitch()
        if (actorsInitialized) {
            hudActionPanel.cancelActivePresses(clearPreview = true)
            hudGroupBar.cancelHold()
            hudSubWorldBar.cancelActivePresses()
            touchLeftControls.cancelActivePresses()
            touchPlacementBar.cancelActivePresses()
            messageFeedOverlay.cancelActivePresses()
            settlementOverlay.cancelActivePresses()
            mapInput.cancel()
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
                this@InGameMatchScreen.cancelMinimapColorTogglePress()
                if (this@InGameMatchScreen.actorsInitialized) {
                    this@InGameMatchScreen.hudGroupBar.cancelHold()
                    this@InGameMatchScreen.hudSubWorldBar.cancelActivePresses()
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
            override fun toggleMinimapColorMode() = this@InGameMatchScreen.toggleMinimapColorMode()
            override fun jumpToRecentAlert(): Boolean = this@InGameMatchScreen.jumpToRecentAlert()
            override fun cycleSubWorld(delta: Int): Boolean = this@InGameMatchScreen.cycleActiveWorld(delta)
            override fun selectRate(rate: OfflineRate, generation: Long) =
                this@InGameMatchScreen.selectRate(rate, generation)
            override fun notifyHudDirty() = host.notifyHudStateMutated()
        },
    )

    val stepClock: OfflineStepClock get() = simDriver.stepClock

    fun selectRate(rate: OfflineRate, generation: Long) {
        stepClock.setRate(rate)
        uiAudio.play(ClientUiSoundCue.UI_CLICK)
        simDriver.recordSimulationControl("speed", generation, session)
        onHudDirty()
    }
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

    internal lateinit var stage: Stage
    lateinit var hudOverlay: InGameHudOverlay
        internal set
    lateinit var hudActionPanel: HudActionPanel
        internal set
    lateinit var hudGroupBar: HudControlGroupBar
        internal set
    lateinit var hudSubWorldBar: HudSubWorldSwitchBar
        internal set
    lateinit var hudDebugOverlay: HudDebugOverlay
        internal set
    lateinit var hudConsole: HudSandboxConsole
        internal set
    lateinit var messageFeedOverlay: MatchMessageFeedOverlay
        internal set
    internal var exportRecording: (() -> Boolean)? = null
    lateinit var settlementOverlay: MatchSettlementOverlay
        internal set
    lateinit var minimapActor: Actor
        internal set
    lateinit var minimapColorToggleActor: Actor
        internal set
    lateinit var cameraJoystickArea: Actor
        internal set
    lateinit var touchLeftControls: TouchHudLeftControls
        internal set
    lateinit var touchPlacementBar: TouchPlacementActionBar
        internal set
    lateinit var mapInput: SandboxInput
        internal set
    internal lateinit var commandField: TextField
    internal var actorsInitialized = false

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
        val formationDeployMode: Boolean = false,
        val formationSpacing: com.rustedwarfare.reforge.core.sim.FormationSpacingTier? = null,
        val formationFlipped: Boolean = false,
        val rallyWaitMode: Boolean = false,
        val rallyTier: com.rustedwarfare.reforge.core.sim.RallyThresholdTier? = null,
        val pendingFullRallyMissionId: Long? = null,
        val activeCohortSummary: com.rustedwarfare.reforge.core.sim.CohortMissionSummary? = null,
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
        val activeWorldId: String = "",
        val activeWorldRevision: Long = 0L,
        val ownUnitsPresenceRevision: Long = 0L,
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

    fun currentSelectionToken(): Any? =
        hudCoordinator.currentSelectionToken(session, if (actorsInitialized) mapInput.modeRevision else 0L)

    internal fun togglePauseInternal(generation: Long) {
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
    ) = actorFactory.createActors(
        skin = skin,
        stage = stage,
        viewport = viewport,
        battlefieldWidthProvider = battlefieldWidthProvider,
        battlefieldHeightProvider = battlefieldHeightProvider,
        isHostPaused = isHostPaused,
        isHostLoading = isHostLoading,
        activeGenerationProvider = activeGenerationProvider,
    )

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

    internal fun syncRuntimeScriptedCamera() {
        val current = session?.takeIf { it.isOpen } ?: return
        val g = graphics ?: return
        if (scriptedCamera == null && current.hasPendingRuntimeCameraMotions) {
            scriptedCamera = OfflineCameraController(g.projection)
        }
        val cam = scriptedCamera ?: return
        if (current.hasPendingRuntimeCameraMotions || cam.isScriptedControlActive) {
            current.updateCamera(cam)
            hudEvents.setCameraFollowing(cam.followsUnit)
        }
    }

    fun stepSimulation(paused: Boolean, loading: Boolean, generation: Long): Boolean {
        if (scriptedCamera == null && session?.hasPendingRuntimeCameraMotions == true) {
            graphics?.let { scriptedCamera = OfflineCameraController(it.projection) }
        }
        return simDriver.stepSimulation(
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
    }

    fun renderBattlefieldAndChrome(
        batch: SpriteBatch,
        shapes: ShapeRenderer,
        viewport: ScreenViewport,
        battlefieldCamera: OrthographicCamera,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
        paused: Boolean,
        profilingMatchFrame: Boolean,
    ) = renderPipeline.renderBattlefieldAndChrome(
        batch = batch,
        shapes = shapes,
        viewport = viewport,
        battlefieldCamera = battlefieldCamera,
        battlefieldWidth = battlefieldWidth,
        battlefieldHeight = battlefieldHeight,
        paused = paused,
        profilingMatchFrame = profilingMatchFrame,
    )

    fun renderModalLayerAndEndFrame(
        batch: SpriteBatch,
        viewport: ScreenViewport,
        profilingMatchFrame: Boolean,
        hudDrawStartNanos: Long,
    ) = renderPipeline.renderModalLayerAndEndFrame(batch, viewport, profilingMatchFrame, hudDrawStartNanos)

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
        minimapColorToggleActor.isVisible = session != null && !inMatchSettingsOpen && !hudMenuOpen &&
            !settlementOverlay.blocksBattlefieldInput
        if (minimapColorToggleActor.isVisible) {
            graphics?.let { syncMinimapActorBounds(it) }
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
            minimapColorToggleActor = minimapColorToggleActor,
            hudSubWorldBar = hudSubWorldBar,
        )
    }

    internal fun switchActiveWorld(targetWorldId: String): Boolean =
        lifecycleController.switchActiveWorld(targetWorldId)

    internal fun cycleActiveWorld(delta: Int): Boolean =
        lifecycleController.cycleActiveWorld(delta)

    internal fun toggleMinimapColorMode() {
        var nextMode = userSettingsProvider().minimapColorMode.toggled()
        host.updateUserSettings { cur ->
            nextMode = cur.minimapColorMode.toggled()
            cur.copy(minimapColorMode = nextMode)
        }
        hudEvents.pushInfo(nextMode.localizedLabel())
        uiAudio.play(ClientUiSoundCue.UI_CLICK)
        onHudDirty()
    }

    internal fun jumpToRecentAlert(): Boolean {
        val target = messageStreamState.nextAlertJumpPosition() ?: return false
        val map = graphics?.projection ?: return false
        takeOverCamera("alert-jump")
        map.centerBattlefieldOn(target)
        triggerMinimapPulse(target)
        uiAudio.play(ClientUiSoundCue.UI_CLICK)
        onHudDirty()
        return true
    }

    fun drawnActions(paused: Boolean): List<DrawnAction> = lifecycleController.drawnActions(paused)

    fun registerAutomationButtons(registerActor: (String, Actor, Boolean) -> Unit) =
        lifecycleController.registerAutomationButtons(registerActor)

    fun buildAutomationSnapshot(
        presentationReady: Boolean,
        viewport: ScreenViewport,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
    ): Map<String, Any?> = renderPipeline.buildAutomationSnapshot(presentationReady, viewport, battlefieldWidth, battlefieldHeight)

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
        val pt = Vector2(proj.x(worldX), proj.y(worldY))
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

    internal fun applyProjectionViewportMetrics(
        projection: MapProjection,
        viewport: ScreenViewport,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
    ) = lifecycleController.applyProjectionViewportMetrics(projection, viewport, battlefieldWidth, battlefieldHeight)

    internal fun computeVisibleWorldRect(projection: MapProjection?): Rectangle? =
        lifecycleController.computeVisibleWorldRect(projection)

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
    ) = lifecycleController.recreateTouchGraphicsAfterResume(
        originalDirectory, activeRoot, activeUiTheme, viewport, battlefieldWidth, battlefieldHeight,
    )

    fun ensureSoundsAfterResume(generation: Long) = lifecycleController.ensureSoundsAfterResume(generation)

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

    fun flushHotspotSummaryIfReady() = lifecycleController.flushHotspotSummaryIfReady()

    fun closeMatchResources(generation: Long) = lifecycleController.closeMatchResources(generation)

    fun closeConsoleAndCancelInputForModal(generation: Long) {
        closeCommandConsole(generation)
        cancelInput(generation)
    }

    fun cancelInput(generation: Long = 0L) {
        touchOwnership.clearAll()
        resetMinimapTouchState()
        cancelMinimapColorTogglePress()
        clearCameraJoystick("input-cancel", generation)
        shortcutRouter.resetKeyState()
        if (actorsInitialized) {
            hudGroupBar.cancelHold()
            hudSubWorldBar.cancelActivePresses()
            hudActionPanel.cancelActivePresses()
            touchLeftControls.cancelActivePresses()
            touchPlacementBar.cancelActivePresses()
            messageFeedOverlay.cancelActivePresses()
            settlementOverlay.cancelActivePresses()
            mapInput.cancel()
        }
    }

    internal fun openCommandConsole(generation: Long, swallowKeyTyped: Boolean = false) =
        lifecycleController.openCommandConsole(generation, swallowKeyTyped)

    internal fun closeCommandConsole(generation: Long) = lifecycleController.closeCommandConsole(generation)

    internal fun beginPickedCommand(mode: SandboxPick?, error: String, generation: Long) =
        lifecycleController.beginPickedCommand(mode, error, generation)

    internal fun toggleDebugLayer(generation: Long) = lifecycleController.toggleDebugLayer(generation)

    internal fun toggleDebugSubLayer(layer: String, generation: Long) =
        lifecycleController.toggleDebugSubLayer(layer, generation)

    fun cameraJoystickActive(paused: Boolean): Boolean {
        if (!touchControls || paused || hudMenuOpen || inMatchSettingsOpen || session == null) return false
        return touchCameraJoystickEnabledProvider(session)
    }

    internal fun takeOverCamera(reason: String) {
        scriptedCamera?.takeOver(reason)
        hudEvents.setCameraFollowing(scriptedCamera?.followsUnit == true)
        if (actorsInitialized) hudOverlay.syncEventStream(hudEvents)
    }

    internal fun takeCameraFromJoystick() {
        if (cameraJoystick.steering) takeOverCamera("joystick")
    }

    internal fun clearCameraJoystick(event: String, generation: Long, systemPointer: Int? = null) {
        val held = cameraJoystick.pointer
        if (held != null) touchOwnership.release(held)
        if (cameraJoystick.cancel() || systemPointer != null) recordCameraJoystick(event, held, generation, systemPointer)
    }

    internal fun recordCameraJoystick(event: String, pointer: Int?, generation: Long, systemPointer: Int? = null) {
        evidence.record("camera-joystick") {
            if (session?.generation != generation) return@record mapOf("event" to event, "generation" to generation)
            val map = graphics?.projection
            mapOf(
                "event" to event, "generation" to generation, "stepIndex" to session?.observation?.stepIndex,
                "enabled" to (session?.options?.cameraJoystickEnabled == true), "pointer" to pointer,
                "systemPointer" to systemPointer, "owner" to cameraJoystick.pointer,
                "center" to map?.camera?.center?.fields(), "zoom" to map?.camera?.zoom,
            )
        }
    }

    private var lastAppliedMinimapDock: MinimapDockPosition? = null
    private var lastAppliedSafeInsets: DisplaySafeInsets? = null

    private fun effectiveMinimapDock(): MinimapDockPosition =
        userSettingsProvider().effectiveMinimapDockPosition(host.deviceFormFactor)

    internal fun syncMinimapDock(g: SandboxGraphics, viewport: com.badlogic.gdx.utils.viewport.Viewport = stage.viewport) {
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
        val btnSize = if (touchControls) 30f else 22f
        val well = g.minimapWellArea
        val bx = (well.left + well.width).toFloat() - btnSize - 4f
        val by = well.bottom.toFloat() + 4f
        minimapColorToggleActor.setBounds(bx, by, btnSize, btnSize)
    }

    internal fun battlefieldAt(screenX: Int, screenY: Int): Boolean =
        lifecycleController.battlefieldAt(screenX, screenY)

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
        ): List<Map<String, Double>> = InGameMatchRenderPipeline.computePassableLandAnchors(map, obs)

        internal const val MINIMAP_LONG_PRESS_SEC: Float = 0.35f
        internal const val MINIMAP_PULSE_DURATION_SEC: Float = 0.55f
        internal const val MINIMAP_DRAG_CANCEL_SQ: Float = 64f
    }
}
