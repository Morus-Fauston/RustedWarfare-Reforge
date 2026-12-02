package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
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
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.SandboxCommandReceipt
import com.rustedwarfare.reforge.core.sim.SimulationKernelWarmup
import java.nio.file.Path

/**
 * Dedicated in-game match host (`ENG-P018-002`, deepened in `ENG-P023-004` H-07).
 *
 * Owns:
 * - Fixed 60Hz simulation stepping (`OfflineStepClock`), sound consumption, and touch camera joystick steering;
 * - Multi-pass world battlefield rendering (`SandboxGraphics` terrain, entities, area fills, overlays, flame effects,
 *   debug collision boxes, move arrival markers, minimap, and joystick);
 * - Modern constructivist HUD orchestration (`InGameHudOverlay`, `HudActionPanel`, `HudControlGroupBar`,
 *   `HudDebugOverlay`, `HudSandboxConsole`, `HudEventStream`, and `SandboxInput`);
 * - Internal two-tier HUD dirty gate (structural layout key vs lightweight value refresh) and Stage Z-order gate;
 * - F3 debug hotkeys, sandbox console hotkeys, in-match `Esc`/`BACK` handling, `LiveHotspotProfiler` telemetry,
 *   and `DrawnAction` / `automationStatus` contracts.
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

    val stepClock = OfflineStepClock()
    var lastPacingFrame = OfflinePacingFrame(0, 0.0)
        private set
    var ignoreNextHostFrame = true
    private var lastPacingRecordedNanos = 0L

    val hudEvents = HudEventStream()
    var hudMenuOpen = false
        private set
    var inMatchSettingsOpen = false
    var commandConsoleOpen = false
        private set
    private var swallowNextSlashTyped = false
    private var commandPickError: String? = null

    var debugLayerState = HudDebugLayerState()
        private set
    private var f3Held = false
    private var f3ComboUsed = false
    private var lastFrameMs: Float = 0f
    private var maxFrameMsWindow: Float = 0f
    private var maxFrameMsResetTimer: Float = 0f
    private var lastCursorWorld: Position? = null
    private var lastMouseMovedScreenX: Int = -1
    private var lastMouseMovedScreenY: Int = -1
    private var activeMapId: String = "sandbox"
    private var cachedPassableLandAnchors: List<Map<String, Double>> = emptyList()
    private var matchStartupNotices: List<String> = emptyList()

    private var lastObservedEventSampleId: String? = null
    private val lastObservedActionResultIds = LinkedHashSet<String>()
    private var lastArrivalNoticeKey: String? = null
    private var lastHudSnapshot: HudSnapshot? = null

    private data class SelectionToken(
        val sessionIdentity: Int,
        val generation: Long,
        val selectionRevision: Long,
        val selectedId: String?,
        val selectedTypeId: String?,
        val selectedSlot: Int?,
        val modeRevision: Long,
    )
    private var cachedSelectionToken: SelectionToken? = null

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
        val paused: Boolean,
        val hudMenuOpen: Boolean,
        val simPaused: Boolean,
        val canSurrender: Boolean,
        val showTouchDebugBtn: Boolean,
        val debugOpen: Boolean,
        val showConsole: Boolean,
        val joystickActive: Boolean,
        val groupBarVisible: Boolean,
        val settlementPhase: SettlementOverlayPhase,
        val surrenderConfirmOpen: Boolean,
        val sidebarStructureSig: Long,
        val actionStructureSig: Long,
    )
    private var lastHudLayoutKey: HudLayoutDirtyKey? = null
    private var lastConsoleOpenApplied: Boolean? = null
    private var lastConsoleFeedbackApplied: String? = null
    private var lastConsoleLangApplied: UiLanguage? = null
    private val scratchSysBarRect = Rectangle()

    private data class HudZOrderKey(
        val sessionIdentity: Int,
        val generation: Long,
        val settlementBlocksInput: Boolean,
        val settlementVisible: Boolean,
        val hudModalOpen: Boolean,
        val debugOpen: Boolean,
        val actionCommonVisible: Boolean,
        val actionScrollVisible: Boolean,
        val showConsole: Boolean,
        val settingsModalVisible: Boolean,
    )
    private var lastZOrderKey: HudZOrderKey? = null

    internal var toFrontCallCountForTest: Long = 0L
        private set

    internal fun resetHudPerfCountersForTest() {
        toFrontCallCountForTest = 0L
        if (actorsInitialized) {
            hudOverlay.resetLayoutRecomputeCountForTest()
            hudActionPanel.resetLayoutRecomputeCountForTest()
        }
        HudActionTooltipModel.resetConstructedCountForTest()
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
    lateinit var mapInput: SandboxInput
        private set
    private lateinit var commandField: TextField
    private var actorsInitialized = false

    val hasSession: Boolean get() = session != null

    /**
     * Low-frequency structural HUD state slice (`ENG-P023-004` H-07).
     * Intentionally excludes `step`, live `UnitObservation` coordinates/cooldowns, credits, and `ActionMenuView`.
     */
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
        val reclaimMode: Boolean,
        val repairMode: Boolean,
        val hudMenuOpen: Boolean,
        val simPaused: Boolean,
        val simRate: OfflineRate,
        val constructionTypeId: String?,
        val placementState: PlacementState?,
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
            reclaimMode = if (actorsInitialized) mapInput.reclaimMode else false,
            repairMode = if (actorsInitialized) mapInput.repairMode else false,
            hudMenuOpen = hudMenuOpen,
            simPaused = stepClock.isPaused,
            simRate = stepClock.rate,
            constructionTypeId = if (actorsInitialized) mapInput.constructionTypeId else null,
            placementState = if (actorsInitialized) mapInput.constructionPreview?.state else null,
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

    fun currentSelectionToken(): Any? {
        val current = session ?: run {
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
        val modeRev = if (actorsInitialized) mapInput.modeRevision else 0L
        val prev = cachedSelectionToken
        if (prev != null &&
            prev.sessionIdentity == sid &&
            prev.generation == gen &&
            prev.selectionRevision == selRev &&
            prev.selectedId == selId &&
            prev.selectedTypeId == selType &&
            prev.selectedSlot == selSlot &&
            prev.modeRevision == modeRev
        ) {
            return prev
        }
        return SelectionToken(sid, gen, selRev, selId, selType, selSlot, modeRev).also {
            cachedSelectionToken = it
        }
    }

    private fun togglePauseInternal(generation: Long) {
        if (session?.isOpen != true || session?.isMatchFinished == true) return
        hudMenuOpen = false
        stepClock.setPaused(!stepClock.isPaused)
        if (stepClock.isPaused) {
            closeCommandConsole(generation)
            cancelInput()
        }
        uiAudio.play(ClientUiSoundCue.UI_CLICK)
        recordSimulationControl(if (stepClock.isPaused) "pause" else "resume", generation)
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
                            if (tone == SettlementBannerTone.VICTORY || tone == SettlementBannerTone.DRAW) {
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
            onAudioCue = { cue -> uiAudio.play(cue) },
            onOrderAttackCue = { uiAudio.playOrderAttackAlternating() },
        )
        hudOverlay = InGameHudOverlay(
            skin = skin,
            fontsProvider = fontsProvider,
            fallbackFontProvider = fallbackFontProvider,
            unitIconProvider = { graphics?.unitIcon(it) },
            commandIconProvider = commandIconProvider,
            themeProvider = uiThemeProvider,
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
                    stepClock.setRate(rate)
                    uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    recordSimulationControl("speed", activeGenerationProvider())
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
                    if (development && touchControls && session?.isOpen == true && !isHostLoading() && !isHostPaused() && !hudMenuOpen && !stepClock.isPaused) {
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        toggleDebugLayer(activeGenerationProvider())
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

                override fun onCancelQueueSlot(kind: HudQueueKind, slot: HudQueueSlot, slotIndex: Int) {
                    val active = session ?: return
                    val typeId = slot.typeId ?: return
                    when (kind) {
                        HudQueueKind.PRODUCTION -> {
                            active.cancelProduction(typeId)
                            uiAudio.play(ClientUiSoundCue.UI_QUEUE_REMOVE)
                            onHudDirty()
                        }
                        HudQueueKind.UPGRADE -> {
                            val key = slot.upgradeActionKey
                            if (key != null) {
                                active.cancelUpgrade(key)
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
                    if (cameraJoystick.press(pointer, horizontal(x), vertical(y))) {
                        takeCameraFromJoystick()
                        recordCameraJoystick("pressed", pointer, activeGenerationProvider())
                    }
                    return true
                }

                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (cameraJoystick.drag(pointer, horizontal(x), vertical(y))) {
                        takeCameraFromJoystick()
                        recordCameraJoystick("dragged", pointer, activeGenerationProvider())
                    }
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (event.isTouchFocusCancel) clearCameraJoystick("focus-cancel", activeGenerationProvider())
                    else if (cameraJoystick.release(pointer)) recordCameraJoystick("released", pointer, activeGenerationProvider())
                }
            })
            stage.addActor(area)
        }

        minimapActor = Actor().apply {
            val area = if (touchControls) MapArea(752.0, 456.0, 176.0, 112.0) else SandboxGraphics.DESKTOP_MINIMAP_AREA
            setBounds(area.left.toFloat(), area.bottom.toFloat(), area.width.toFloat(), area.height.toFloat())
            addListener(object : InputListener() {
                private var owned = false
                private fun locate(x: Float, y: Float, dragging: Boolean) {
                    if (isHostPaused() || stage.keyboardFocus is TextField || settlementOverlay.blocksBattlefieldInput) return
                    val g = graphics ?: return
                    val areaRect = g.minimap.area
                    val target = g.minimap.locate(areaRect.left + x, areaRect.bottom + y, dragging) ?: return
                    takeOverCamera("minimap")
                    g.projection.centerOn(target)
                    evidence.record("camera") {
                        mapOf("reason" to "minimap", "center" to g.projection.camera.center.fields(), "zoom" to g.projection.camera.zoom)
                    }
                }
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (pointer != 0 || session == null || isHostPaused()) return false
                    if (button == Input.Buttons.LEFT) {
                        owned = true
                        locate(x, y, false)
                    } else if (button == Input.Buttons.RIGHT && !touchControls) {
                        val g = graphics ?: return true
                        val areaRect = g.minimap.area
                        val target = g.minimap.locate(areaRect.left + x, areaRect.bottom + y, false)
                        if (target != null && !hudMenuOpen && !inMatchSettingsOpen && !stepClock.isPaused && !settlementOverlay.blocksBattlefieldInput) {
                            mapInput.dispatchMinimapRightClick(target)
                            onHudDirty()
                        }
                    }
                    return true
                }
                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (owned && pointer == 0) locate(x, y, true)
                }
                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) { owned = false }
                override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float) = true
            })
        }.also(stage::addActor)

        hudDebugOverlay = HudDebugOverlay(
            skin = skin,
            touchControls = touchControls,
            fontsProvider = fontsProvider,
            fallbackFontProvider = fallbackFontProvider,
            onToggleBoxes = { toggleDebugSubLayer("boxes", activeGenerationProvider()) },
            onToggleRoutes = { toggleDebugSubLayer("routes", activeGenerationProvider()) },
            onToggleDetails = { toggleDebugSubLayer("details", activeGenerationProvider()) },
            onToggleGrid = { toggleDebugSubLayer("grid", activeGenerationProvider()) },
            themeProvider = uiThemeProvider,
        ).also(stage::addActor)

        hudGroupBar = HudControlGroupBar(
            skin = skin,
            touchControls = touchControls,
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
                        owner.recallGroup(index, additive = false)?.let { center ->
                            graphics?.projection?.let { map ->
                                takeOverCamera("group")
                                map.centerOn(center)
                            }
                        }
                    }
                    TouchGroupReleaseOutcome.SAVE_EMPTY, TouchGroupReleaseOutcome.REPLACE -> {
                        owner.saveGroup(index)
                    }
                    TouchGroupReleaseOutcome.APPEND_AND_RECALL -> {
                        owner.appendGroup(index)
                        owner.recallGroup(index, additive = false)?.let { center ->
                            graphics?.projection?.let { map ->
                                takeOverCamera("group")
                                map.centerOn(center)
                            }
                        }
                    }
                    TouchGroupReleaseOutcome.NONE -> Unit
                }
                if (owner.selectedIds != prevSelection) {
                    mapInput.cancel()
                }
                onHudDirty()
            },
            hasSelection = { session?.selectedIds?.isNotEmpty() == true },
            allowTouchHold = {
                !isHostPaused() && !hudMenuOpen && !inMatchSettingsOpen && !stepClock.isPaused &&
                    mapInput.constructionTypeId == null && !mapInput.reclaimMode &&
                    !mapInput.repairMode && !mapInput.patrolMode && !mapInput.attackMoveMode &&
                    !mapInput.guardMode && mapInput.groundActionName == null
            },
            themeProvider = uiThemeProvider,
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
        ).also(stage::addActor)

        stage.addActor(settlementOverlay)

        hudActionPanel = HudActionPanel(
            skin = skin,
            stage = stage,
            touchControls = touchControls,
            fontsProvider = fontsProvider,
            fallbackFontProvider = fallbackFontProvider,
            unitIconProvider = { graphics?.unitIcon(it) },
            commandIconProvider = commandIconProvider,
            onCommonCommand = { cmdId ->
                val active = session ?: return@HudActionPanel
                dispatchCommonCommand(active, mapInput, hudEvents, cmdId, uiAudio)
                onHudDirty()
            },
            onExclusiveAction = { key, cancel ->
                val owner = session ?: return@HudActionPanel
                dispatchExclusiveAction(owner, mapInput, hudEvents, key, cancel, uiAudio)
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
                dispatchSelectSlot(owner, mapInput, slotNum)
                uiAudio.play(ClientUiSoundCue.UI_CLICK)
                onHudDirty()
            },
            themeProvider = uiThemeProvider,
            activeGuard = {
                !isHostPaused() && !isHostLoading() && session?.isOpen == true &&
                    !hudMenuOpen && !inMatchSettingsOpen && !stepClock.isPaused && !settlementOverlay.blocksBattlefieldInput
            },
            onSyncBeforeRelease = { onHudDirty() },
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
        ).also(stage::addActor)

        commandConsoleOpen = false
        lastHudLayoutKey = null
        lastZOrderKey = null
        lastConsoleOpenApplied = null
        lastConsoleFeedbackApplied = null
        lastConsoleLangApplied = null
        toFrontCallCountForTest = 0L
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
    ): InputProcessor = object : InputAdapter() {
        override fun touchCancelled(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
            if (cameraJoystickActive(isHostPaused())) clearCameraJoystick("system-cancel", activeGenerationProvider(), pointer)
            return false
        }

        override fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
            if (touchControls && pointer == 0 && actorsInitialized && hudActionPanel.hasTouchPreview) {
                val pt = stage.screenToStageCoordinates(Vector2(screenX.toFloat(), screenY.toFloat()))
                if (hudActionPanel.isPointInTouchPreviewCard(pt.x, pt.y)) {
                    return true
                }
                if (!hudActionPanel.isPointOnExclusiveKey(pt.x, pt.y)) {
                    hudActionPanel.clearTouchPreview()
                }
            }
            if (messageStreamState.historyOpen && pointer == 0 && button == Input.Buttons.LEFT && actorsInitialized) {
                val pt = stage.screenToStageCoordinates(Vector2(screenX.toFloat(), screenY.toFloat()))
                if (messageFeedOverlay.hit(pt.x, pt.y, true) == null) {
                    messageStreamState.closeHistory()
                    onHudDirty()
                }
            }
            if (!touchControls && session != null && pointer == 0) {
                graphics?.projection?.let { proj ->
                    val bfPt = battlefieldPoint(
                        screenX, screenY, Gdx.graphics.height,
                        viewport.screenX, viewport.screenY, viewport.screenWidth, viewport.screenHeight,
                        battlefieldWidthProvider().toDouble(), battlefieldHeightProvider().toDouble(),
                    )
                    if (bfPt != null) lastCursorWorld = proj.toWorld(bfPt.x, bfPt.y)
                }
            }
            return !hudMenuOpen && !inMatchSettingsOpen && !stepClock.isPaused && !settlementOverlay.blocksBattlefieldInput &&
                pointer == 0 && button == Input.Buttons.RIGHT && mapInput.cancelSandboxPick()
        }

        override fun mouseMoved(screenX: Int, screenY: Int): Boolean {
            if (!touchControls && session != null && !inMatchSettingsOpen) {
                lastMouseMovedScreenX = screenX
                lastMouseMovedScreenY = screenY
                graphics?.projection?.let { proj ->
                    val bfPt = battlefieldPoint(
                        screenX, screenY, Gdx.graphics.height,
                        viewport.screenX, viewport.screenY, viewport.screenWidth, viewport.screenHeight,
                        battlefieldWidthProvider().toDouble(), battlefieldHeightProvider().toDouble(),
                    )
                    if (bfPt != null) lastCursorWorld = proj.toWorld(bfPt.x, bfPt.y)
                }
                if (!commandConsoleOpen) {
                    val point = stage.screenToStageCoordinates(Vector2(screenX.toFloat(), screenY.toFloat()))
                    val hit = stage.hit(point.x, point.y, true)
                    stage.scrollFocus = settlementOverlay.scrollTarget(hit)
                        ?: messageFeedOverlay.scrollTarget(hit)
                        ?: hudActionPanel.scrollTarget(hit)
                        ?: minimapActor.takeIf { hit === it }
                }
            }
            return false
        }

        override fun keyDown(keycode: Int): Boolean {
            val gen = activeGenerationProvider()
            if (development && !touchControls && session?.isOpen == true && !isHostLoading() && !isHostPaused() && !hudMenuOpen && !inMatchSettingsOpen && !stepClock.isPaused) {
                if (keycode == Input.Keys.F3) {
                    if (!f3Held) {
                        f3Held = true
                        f3ComboUsed = false
                    }
                    return true
                }
                val f3PressedNow = f3Held || Gdx.input.isKeyPressed(Input.Keys.F3)
                if (f3PressedNow && debugLayerState.enabled) {
                    when (keycode) {
                        Input.Keys.B -> { f3ComboUsed = true; toggleDebugSubLayer("boxes", gen); return true }
                        Input.Keys.R -> { f3ComboUsed = true; toggleDebugSubLayer("routes", gen); return true }
                        Input.Keys.D -> { f3ComboUsed = true; toggleDebugSubLayer("details", gen); return true }
                        Input.Keys.G -> { f3ComboUsed = true; toggleDebugSubLayer("grid", gen); return true }
                        Input.Keys.H -> { f3ComboUsed = true; toggleDebugSubLayer("hotspots", gen); return true }
                    }
                }
            }
            if (HudSandboxConsole.isConsoleOpenKey(keycode) && HudSandboxConsole.canOpenConsole(
                    development = development,
                    commandConsoleOpen = commandConsoleOpen,
                    appPaused = isHostPaused(),
                    loading = isHostLoading(),
                    hudMenuOpen = hudMenuOpen || inMatchSettingsOpen,
                    touchControls = touchControls,
                    canDeploy = session?.canDeploy == true,
                    textFieldFocused = stage.keyboardFocus is TextField,
                )) {
                openCommandConsole(gen, swallowKeyTyped = true)
                return true
            }
            if (!commandConsoleOpen) {
                if (!touchControls && session?.isOpen == true && !isHostLoading() && !isHostPaused() &&
                    !hudMenuOpen && !inMatchSettingsOpen && !settlementOverlay.blocksBattlefieldInput &&
                    stage.keyboardFocus !is TextField
                ) {
                    if (keycode == Input.Keys.SPACE && session?.isMatchFinished != true) {
                        togglePauseInternal(gen)
                        return true
                    }
                    if ((keycode == Input.Keys.T || keycode == Input.Keys.ENTER) && !messageStreamState.historyOpen) {
                        messageStreamState.openHistory()
                        if (actorsInitialized) {
                            stage.scrollFocus = messageFeedOverlay.defaultScrollActor
                        }
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        onHudDirty()
                        return true
                    }
                }
                if (keycode == Input.Keys.ESCAPE || touchControls && keycode == Input.Keys.BACK) {
                    if (session == null) {
                        return onOutGameEscapeOrBack()
                    }
                    if (inMatchSettingsOpen) {
                        if (onCloseOutGameDropdowns()) {
                            onHudDirty()
                            return true
                        }
                        if (hasActiveShellModal()) {
                            onCloseShellModal()
                        } else {
                            onCloseInMatchSettings()
                        }
                        onHudDirty()
                        return true
                    }
                    if (actorsInitialized && settlementOverlay.surrenderConfirmOpen) {
                        settlementOverlay.closeSurrenderConfirm()
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        onHudDirty()
                        return true
                    }
                    if (actorsInitialized && settlementOverlay.phase == SettlementOverlayPhase.EXPANDED) {
                        settlementOverlay.collapseToSpectate()
                        if (stage.scrollFocus === settlementOverlay.defaultScrollActor) {
                            stage.scrollFocus = null
                        }
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        onHudDirty()
                        return true
                    }
                    if (messageStreamState.historyOpen) {
                        messageStreamState.closeHistory()
                        if (actorsInitialized && stage.scrollFocus === messageFeedOverlay.defaultScrollActor) {
                            stage.scrollFocus = null
                        }
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        onHudDirty()
                        return true
                    }
                    if (hudMenuOpen) {
                        hudMenuOpen = false
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        onHudDirty()
                        return true
                    }
                    if (stepClock.isPaused) {
                        stepClock.setPaused(false)
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        recordSimulationControl("resume", gen)
                        onHudDirty()
                        return true
                    }
                    val hasActiveTargetMode = mapInput.hasActiveTargetState
                    if (hasActiveTargetMode && touchControls && keycode == Input.Keys.BACK) {
                        mapInput.cancel()
                        onHudDirty()
                        return true
                    }
                    if (!hasActiveTargetMode && (!actorsInitialized || settlementOverlay.phase != SettlementOverlayPhase.BANNER)) {
                        hudMenuOpen = true
                        cancelInput()
                        uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        onHudDirty()
                        return true
                    }
                }
                if (session == null && !isHostLoading()) {
                    return onOutGameKeyDown(keycode)
                }
                return false
            }
            if (keycode == Input.Keys.ESCAPE) {
                closeCommandConsole(gen)
                onHudDirty()
                return true
            }
            if (keycode == Input.Keys.ENTER) {
                commandPickError = null
                session?.submitSandboxCommand(commandField.text)
                commandField.selectAll()
                onHudDirty()
                return true
            }
            return false
        }

        override fun keyUp(keycode: Int): Boolean {
            if (keycode == Input.Keys.F3 && f3Held) {
                val usedCombo = f3ComboUsed
                f3Held = false
                f3ComboUsed = false
                if (!usedCombo && development && !touchControls && session?.isOpen == true && !isHostLoading() && !isHostPaused() && !hudMenuOpen && !inMatchSettingsOpen && !stepClock.isPaused) {
                    toggleDebugLayer(activeGenerationProvider())
                }
                return true
            }
            return false
        }

        override fun keyTyped(character: Char): Boolean {
            if (swallowNextSlashTyped) {
                swallowNextSlashTyped = false
                if (HudSandboxConsole.isConsoleOpenChar(character)) return true
            }
            if (HudSandboxConsole.isConsoleOpenChar(character) && HudSandboxConsole.canOpenConsole(
                    development = development,
                    commandConsoleOpen = commandConsoleOpen,
                    appPaused = isHostPaused(),
                    loading = isHostLoading(),
                    hudMenuOpen = hudMenuOpen || inMatchSettingsOpen,
                    touchControls = touchControls,
                    canDeploy = session?.canDeploy == true,
                    textFieldFocused = stage.keyboardFocus is TextField,
                )) {
                openCommandConsole(activeGenerationProvider(), swallowKeyTyped = false)
                return true
            }
            return commandConsoleOpen && (character == '\r' || character == '\n')
        }
    }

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
            )
            pendingSession.prewarmNavigationTerrains()
            if (touchControls && pendingSession.options.cameraJoystickEnabled) {
                val map = pendingGraphics.projection
                map.restoreCamera(map.camera.copy(zoom = FixedCameraJoystick.startingZoom))
            }
            if (request.configuration.skirmishMapPath != null) {
                val focus = pendingSession.observation.units.firstOrNull { it.alive && it.ownerPlayerId == pendingSession.localPlayerId }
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
            lastObservedEventSampleId = null
            lastObservedActionResultIds.clear()
            lastArrivalNoticeKey = null
            lastHudLayoutKey = null
            lastZOrderKey = null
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
            loadedGraphics.updateMinimapAspect(viewport.screenWidth, viewport.screenHeight, viewport.worldWidth, viewport.worldHeight)
            syncMinimapActorBounds(loadedGraphics)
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
                    // Preload settlement, surrender & feed strings so dynamic glyphs are warm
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
            f3Held = false
            f3ComboUsed = false
            lastMouseMovedScreenX = -1
            lastMouseMovedScreenY = -1
            stepClock.reset()
            lastPacingFrame = OfflinePacingFrame(0, 0.0)
            ignoreNextHostFrame = true
            lastPacingRecordedNanos = 0L
        } catch (failure: Exception) {
            try { pendingSounds?.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            try { pendingSession?.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            try { pendingGraphics?.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    fun stepSimulation(paused: Boolean, loading: Boolean, generation: Long): Boolean {
        val current = session
        val profilingMatchFrame = current != null && !paused && !loading && !ignoreNextHostFrame
        if (profilingMatchFrame) {
            hotspotProfiler.beginMatchFrame()
        } else if (current != null) {
            current.simHotspotCollector.reset()
            current.drainPublishFrameNanos()
        }
        if (current != null && !paused) {
            val elapsed = if (ignoreNextHostFrame) 0.0 else Gdx.graphics.deltaTime.toDouble()
            ignoreNextHostFrame = false
            sounds?.beginFrame()
            try {
                val simFrameStartNanos = System.nanoTime()
                var publishedInLoop = false
                if (!current.isMatchFinished) {
                    val targetBaseSteps = stepClock.rate.multiplier
                    lastPacingFrame = stepClock.advanceWithLastFlag(
                        realSeconds = elapsed,
                        canRunExtraCatchup = { (System.nanoTime() - simFrameStartNanos) < 8_500_000L },
                        canContinueFrame = { completed ->
                            val simElapsed = System.nanoTime() - simFrameStartNanos
                            val avgStepNs = simElapsed / completed
                            val budgetNs = if (completed < targetBaseSteps) 13_000_000L else 11_000_000L
                            completed <= targetBaseSteps && (simElapsed + avgStepNs) < budgetNs
                        },
                    ) { isLastSubstep ->
                        if (current.isMatchFinished) return@advanceWithLastFlag
                        val publishRender = isLastSubstep || current.requiresPerStepObservation(scriptedCamera != null)
                        current.tick(publishRenderFrame = publishRender)
                        if (publishRender) {
                            publishedInLoop = true
                            scriptedCamera?.let(current::updateCamera)
                        }
                        sounds?.let { player ->
                            val sndStart = if (profilingMatchFrame) System.nanoTime() else 0L
                            player.consume(current.consumeSounds(checkNotNull(graphics).projection.soundListener()))
                            if (profilingMatchFrame) hotspotProfiler.addClientStageNanos(HotspotStage.CLIENT_OBSERVE, System.nanoTime() - sndStart)
                        }
                    }
                } else {
                    lastPacingFrame = OfflinePacingFrame(0, 0.0)
                }
                if (lastPacingFrame.executedSteps > 0 && !publishedInLoop) {
                    current.flushPendingRenderFrame()
                    scriptedCamera?.let(current::updateCamera)
                }
                if (profilingMatchFrame) {
                    hotspotProfiler.absorbSimCollector(current.simHotspotCollector)
                    hotspotProfiler.addClientStageNanos(HotspotStage.CLIENT_OBSERVE, current.drainPublishFrameNanos())
                }
                if (cameraJoystickActive(paused)) graphics?.projection?.let { map ->
                    if (cameraJoystick.apply(map, elapsed, ::takeCameraFromJoystick)) {
                        recordCameraJoystick("panned", cameraJoystick.pointer, generation)
                    }
                }
                if (!touchControls && !commandConsoleOpen && !hudMenuOpen && !inMatchSettingsOpen &&
                    (!actorsInitialized || !settlementOverlay.blocksBattlefieldInput) &&
                    (!actorsInitialized || stage.keyboardFocus !is TextField)
                ) {
                    graphics?.projection?.let { map ->
                        val us = userSettingsProvider()
                        val (uiDx, uiDy) = InGameHotkeyRegistry.computeCameraPanDeltaUi(
                            deltaSeconds = elapsed.toFloat(),
                            panSensitivity = us.cameraPanSensitivity,
                            isKeyPressed = { Gdx.input.isKeyPressed(it) },
                            windowEdgeScrollEnabled = us.windowEdgeScroll,
                            pointerScreenX = lastMouseMovedScreenX,
                            pointerScreenY = lastMouseMovedScreenY,
                            windowWidth = Gdx.graphics.width,
                            windowHeight = Gdx.graphics.height,
                            allowEdgeScroll = !messageStreamState.historyOpen,
                        )
                        if (uiDx != 0.0 || uiDy != 0.0) {
                            takeOverCamera("keyboard-or-edge-pan")
                            map.panBy(uiDx, uiDy)
                            evidence.record("camera") {
                                mapOf("reason" to "keyboard-or-edge-pan", "center" to map.camera.center.fields(), "zoom" to map.camera.zoom)
                            }
                        }
                    }
                }
                recordSimulationPacing(generation)
            } catch (failure: Exception) {
                preserveFailure(failure) { releaseSounds() }
                throw failure
            }
            val evtStart = if (profilingMatchFrame) System.nanoTime() else 0L
            val dt = Gdx.graphics.deltaTime.coerceAtLeast(0f)
            hudEvents.update(dt)
            messageStreamState.update(dt)
            if (actorsInitialized) {
                hudActionPanel.tickEffects(dt)
                val prevPhase = settlementOverlay.phase
                settlementOverlay.stepAndObserve(current, dt) { tone ->
                    hudMenuOpen = false
                    closeCommandConsole(generation)
                    cancelInput(generation)
                    uiAudio.play(
                        if (tone == SettlementBannerTone.VICTORY || tone == SettlementBannerTone.DRAW) {
                            ClientUiSoundCue.UI_MESSAGE
                        } else {
                            ClientUiSoundCue.ALERT_WARNING
                        },
                    )
                }
                if (settlementOverlay.phase != prevPhase) {
                    if (settlementOverlay.phase == SettlementOverlayPhase.EXPANDED) {
                        stage.scrollFocus = settlementOverlay.defaultScrollActor
                    } else if (stage.scrollFocus === settlementOverlay.defaultScrollActor) {
                        stage.scrollFocus = null
                    }
                    onHudDirty()
                }
            }
            syncHudEventsFromSession(current)
            if (profilingMatchFrame) hotspotProfiler.addClientStageNanos(HotspotStage.CLIENT_OBSERVE, System.nanoTime() - evtStart)
        }
        val frameDt = Gdx.graphics.deltaTime.coerceAtLeast(0f)
        lastFrameMs = frameDt * 1000f
        maxFrameMsResetTimer += frameDt
        if (maxFrameMsResetTimer >= 2.0f) {
            maxFrameMsResetTimer = 0f
            maxFrameMsWindow = lastFrameMs
        } else if (lastFrameMs > maxFrameMsWindow) {
            maxFrameMsWindow = lastFrameMs
        }
        return profilingMatchFrame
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
            g.drawEntities(batch, current.frame, mapInput.constructionPreview, current.selectedIds)
            TacticalBattlefieldOverlay.drawConstructionGhosts(batch, current, g.projection, mapInput.constructionPreview) {
                g.unitBodyRegion(it)
            }
            batch.end()
            mapInput.groundActionPreview?.takeIf { it.areaRadius > 0.0 }?.let { preview ->
                g.drawGroundActionAreaFill(shapes, preview)
            }
            shapes.begin(ShapeRenderer.ShapeType.Line)
            g.drawOverlay(
                shapes, current.frame, current.selectedIds, mapInput.box,
                mapInput.constructionPreview, mapInput.groundActionPreview,
                current.selectedId.takeUnless { touchControls },
                drawLegacyRallyAndPatrol = false,
            )
            TacticalBattlefieldOverlay.drawTacticalWireframes(
                shapes = shapes,
                session = current,
                projection = g.projection,
                constructionPreview = mapInput.constructionPreview,
                theme = uiThemeProvider.currentTheme(),
            )
            mapInput.sandboxPickPreview?.let { g.drawSandboxPick(shapes, current.frame, it) }
            if (development && debugLayerState.enabled) {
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
            g.drawMinimap(shapes, current.frame, batch)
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
        updateHud(
            stageWidth = stageWidth,
            stageHeight = stageHeight,
            paused = paused,
            generation = generation,
            settingsActor = settingsActor,
        )
    }

    fun updateHud(
        stageWidth: Float,
        stageHeight: Float,
        paused: Boolean,
        generation: Long,
        settingsActor: Actor? = null,
    ) {
        if (!actorsInitialized) return
        val current = session
        val joystickActive = cameraJoystickActive(paused)
        cameraJoystickArea.isVisible = joystickActive
        if (current?.canDeploy != true) closeCommandConsole(generation)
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
            )
        } else null
        val worldW = graphics?.projection?.worldWidth ?: 1000.0
        val worldH = graphics?.projection?.worldHeight ?: 1000.0

        val showTouchDebugBtn = development && touchControls && hudChromeVisible
        hudEvents.setCameraFollowing(scriptedCamera?.followsUnit == true)

        val actionListSnap = if (!inMatchSettingsOpen && !paused && current != null) {
            HudActionProjection.projectActionList(
                session = current,
                activeConstructionTypeId = mapInput.constructionTypeId,
                reclaimMode = mapInput.reclaimMode,
                repairMode = mapInput.repairMode,
                patrolMode = mapInput.patrolMode,
                activeGroundActionName = mapInput.groundActionName,
                touchControls = touchControls,
                attackMoveMode = mapInput.attackMoveMode,
                guardMode = mapInput.guardMode,
            )
        } else null

        val hasActiveTargetState = mapInput.constructionTypeId != null ||
            mapInput.reclaimMode ||
            mapInput.repairMode ||
            mapInput.patrolMode ||
            mapInput.attackMoveMode ||
            mapInput.guardMode ||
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
        val groupBarVisible = hudChromeVisible && !paused && !hudMenuOpen && !stepClock.isPaused && !settlementBlocks
        val debugOpen = development && debugLayerState.enabled && hudChromeVisible
        val sessionId = if (current != null) System.identityHashCode(current) else 0
        val themeId = System.identityHashCode(uiThemeProvider.currentTheme())
        val fontsId = System.identityHashCode(fontsProvider())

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
            paused = paused,
            hudMenuOpen = hudMenuOpen,
            simPaused = stepClock.isPaused,
            canSurrender = effectiveHudSnap?.canSurrender == true,
            showTouchDebugBtn = showTouchDebugBtn,
            debugOpen = debugOpen,
            showConsole = showConsole,
            joystickActive = joystickActive,
            groupBarVisible = groupBarVisible,
            settlementPhase = settlementOverlay.phase,
            surrenderConfirmOpen = settlementOverlay.surrenderConfirmOpen,
            sidebarStructureSig = computeSidebarStructureSignature(effectiveHudSnap),
            actionStructureSig = computeActionStructureSignature(actionListSnap),
        )

        val selectionToken = currentSelectionToken()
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
            )
            val sysBarRect = hudOverlay.measureSystemBarBounds(sh, effectiveHudSnap, showTouchDebugBtn, scratchSysBarRect)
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
            )
            hudGroupBar.update(
                visible = groupBarVisible,
                joystickVisible = !inMatchSettingsOpen && joystickActive,
                countOf = { idx -> current?.groupCount(idx) ?: 0 },
                lang = lang,
                groupCountsRevision = current?.groupCountsRevision ?: 0L,
            )
            settlementOverlay.updateLayout(
                stageWidth = stageWidth,
                stageHeight = stageHeight,
                sysBarBottomY = sysBarRect.y,
                mapName = activeMapId,
                session = if (hudChromeVisible) current else null,
                lang = lang,
            )
            val bottomFeedClearance = when {
                joystickActive -> 196f
                hudGroupBar.isVisible -> 56f
                else -> 12f
            }
            messageFeedOverlay.updateLayout(
                stageWidth = stageWidth,
                stageHeight = stageHeight,
                bottomClearanceY = bottomFeedClearance,
                sidebarLeftX = prelimLayout.sidebarLeft,
                visible = hudChromeVisible && !paused && !hudMenuOpen && !settlementBlocks,
                lang = lang,
            )
            refreshDebugOverlay(current, stageWidth, stageHeight, paused, sysBarRect.y)
            val noticesBelowY = computeNoticesBelowY(debugOpen)
            // Single authoritative layout pass per structural transition (eliminates double hudOverlay.update).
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
            )
        } else {
            hudActionPanel.syncModels(
                actionSnapshot = actionListSnap,
                targetModeCard = targetModeCard,
                primaryUnitId = current?.selectedId,
                language = lang,
                selectionToken = selectionToken,
            )
            hudGroupBar.update(
                visible = groupBarVisible,
                joystickVisible = !inMatchSettingsOpen && joystickActive,
                countOf = { idx -> current?.groupCount(idx) ?: 0 },
                lang = lang,
                groupCountsRevision = current?.groupCountsRevision ?: 0L,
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
            val bottomFeedClearance = when {
                joystickActive -> 196f
                hudGroupBar.isVisible -> 56f
                else -> 12f
            }
            messageFeedOverlay.updateLayout(
                stageWidth = stageWidth,
                stageHeight = stageHeight,
                bottomClearanceY = bottomFeedClearance,
                sidebarLeftX = hudOverlay.layout.sidebarLeft,
                visible = hudChromeVisible && !paused && !hudMenuOpen && !settlementBlocks,
                lang = lang,
            )
            if (debugOpen) {
                refreshDebugOverlay(current, stageWidth, stageHeight, paused, hudOverlay.layout.systemBarRect.y)
            }
            val noticesBelowY = computeNoticesBelowY(debugOpen)
            hudOverlay.syncValues(
                hudSnapshot = effectiveHudSnap,
                eventStream = hudEvents,
                debugLayerEnabled = debugOpen,
                noticesStartBelowY = noticesBelowY,
            )
        }

        syncZOrderIfNeeded(
            current = current,
            sessionId = sessionId,
            generation = generation,
            settlementBlocks = settlementBlocks,
            debugOpen = debugOpen,
            showConsole = showConsole,
            settingsActor = settingsActor,
        )
    }

    private fun computeNoticesBelowY(debugOpen: Boolean): Float? {
        val dbgBottom = if (debugOpen) hudDebugOverlay.leftColumnBottomY else null
        val collapsedBottom = settlementOverlay.collapsedBarBottomY
        return when {
            dbgBottom != null && collapsedBottom != null -> minOf(dbgBottom, collapsedBottom)
            dbgBottom != null -> dbgBottom
            else -> collapsedBottom
        }
    }

    private fun syncZOrderIfNeeded(
        current: SandboxSession?,
        sessionId: Int,
        generation: Long,
        settlementBlocks: Boolean,
        debugOpen: Boolean,
        showConsole: Boolean,
        settingsActor: Actor?,
    ) {
        if (current == null) {
            lastZOrderKey = null
            return
        }
        val hudModalOpen = hudMenuOpen || stepClock.isPaused
        val settingsVisible = inMatchSettingsOpen && settingsActor != null && settingsActor.isVisible
        val zKey = HudZOrderKey(
            sessionIdentity = sessionId,
            generation = generation,
            settlementBlocksInput = settlementBlocks,
            settlementVisible = settlementOverlay.isVisible,
            hudModalOpen = hudModalOpen,
            debugOpen = debugOpen,
            actionCommonVisible = hudActionPanel.commonActor.isVisible,
            actionScrollVisible = hudActionPanel.scrollActor.isVisible,
            showConsole = showConsole,
            settingsModalVisible = settingsVisible,
        )
        if (zKey == lastZOrderKey) return
        lastZOrderKey = zKey

        if (settlementBlocks) {
            val maxOther = maxInGameZIndexExcluding(settlementOverlay)
            bringAbove(settlementOverlay, maxOther)
        } else if (hudModalOpen) {
            val maxOther = maxInGameZIndexExcluding(hudOverlay)
            bringAbove(hudOverlay, maxOther)
        } else {
            var z = hudOverlay.zIndex
            z = bringAbove(minimapActor, z)
            if (debugOpen) z = bringAbove(hudDebugOverlay, z)
            z = bringAbove(hudGroupBar, z)
            z = bringAbove(messageFeedOverlay, z)
            if (settlementOverlay.isVisible) z = bringAbove(settlementOverlay, z)
            if (hudActionPanel.commonActor.isVisible) z = bringAbove(hudActionPanel.commonActor, z)
            if (hudActionPanel.scrollActor.isVisible) z = bringAbove(hudActionPanel.scrollActor, z)
            z = bringAbove(hudActionPanel.floatingActor, z)
            if (showConsole) bringAbove(hudConsole, z)
        }
        if (settingsVisible) {
            val maxInGame = maxInGameZIndexExcluding(null)
            bringAbove(checkNotNull(settingsActor), maxInGame)
            UnifiedDropdown.bringOpenDropdownsToFront(stage)
        }
    }

    private fun maxInGameZIndexExcluding(excluded: Actor?): Int {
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
        consider(hudDebugOverlay)
        consider(hudGroupBar)
        consider(messageFeedOverlay)
        consider(settlementOverlay)
        consider(hudActionPanel.commonActor)
        consider(hudActionPanel.scrollActor)
        consider(hudActionPanel.floatingActor)
        consider(hudConsole)
        return maxZ
    }

    private fun bringAbove(actor: Actor, minAfterIndex: Int): Int {
        val currentZ = actor.zIndex
        if (currentZ > minAfterIndex) return currentZ
        toFrontCallCountForTest++
        actor.toFront()
        return actor.zIndex
    }

    private fun computeSidebarStructureSignature(snap: HudSnapshot?): Long {
        if (snap == null) return 0L
        var h = -3750763034362895579L
        fun mix(v: Int) {
            h = (h xor v.toLong()) * 1099511628211L
        }
        mix(if (snap.showActionsSection) 1 else 0)
        mix(if (snap.cargoSection != null) 1 else 0)
        mix(if (snap.stockpileSection != null) 1 else 0)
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

    private fun computeActionStructureSignature(snap: HudActionListSnapshot?): Long {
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

    private fun refreshDebugOverlay(
        current: SandboxSession?,
        stageWidth: Float,
        stageHeight: Float,
        paused: Boolean,
        sysBarBottomY: Float = hudOverlay.layout.systemBarRect.y,
    ) {
        if (!actorsInitialized) return
        if (!development || !debugLayerState.enabled || current == null || !current.isOpen) {
            hudDebugOverlay.update(stageWidth, stageHeight, sysBarBottomY, null)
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
        val snap = HudDebugProjection.project(current, graphics?.projection, debugLayerState, metrics, stageWidth)
        hudDebugOverlay.update(stageWidth, stageHeight, sysBarBottomY, snap)
    }

    fun drawnActions(paused: Boolean): List<DrawnAction> {
        if (!actorsInitialized) return emptyList()
        val current = session
        val entries = mutableListOf<DrawnAction>()
        if (current != null) {
            entries += hudOverlay.drawnActions()
        }
        if (development && debugLayerState.enabled) {
            entries += hudDebugOverlay.drawnActions()
        }
        entries += DrawnAction("camera-joystick-area", cameraJoystickArea, "Camera joystick", enabled = cameraJoystickActive(paused))
        if (development && commandConsoleOpen && current?.canDeploy == true) {
            entries += hudConsole.drawnActions()
        }
        entries += DrawnAction("minimap", minimapActor, "Minimap", enabled = current != null)
        if (current != null) {
            entries += hudActionPanel.drawnActions()
            entries += hudGroupBar.drawnActions()
            entries += settlementOverlay.drawnActions()
        }
        return entries
    }

    fun registerAutomationButtons(registerActor: (String, Actor, Boolean) -> Unit) {
        if (!actorsInitialized || session?.isOpen != true) return
        for (da in hudOverlay.drawnActions()) {
            if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        }
        for (da in hudActionPanel.drawnActions()) {
            if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        }
        for (da in settlementOverlay.drawnActions()) {
            if (da.button == "left") registerActor(da.actionId, da.actor, da.enabled)
        }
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
            val buildingsAndBuilders = aliveP1.filter {
                current.isBuilding(it.typeId) || it.typeId == "builder"
            }
            val mobiles = aliveP1.filter { !current.isBuilding(it.typeId) && it.typeId != "builder" }
            (buildingsAndBuilders.take(12) + mobiles.take(16)).distinctBy { it.unitId }.map { u ->
                val sx = kotlin.math.round(ox + u.position.x * scX).toInt().coerceIn(0, (w - 1).coerceAtLeast(0))
                val sy = kotlin.math.round(oy + u.position.y * scY).toInt().coerceIn(0, (h - 1).coerceAtLeast(0))
                mapOf(
                    "unitId" to u.unitId,
                    "typeId" to u.typeId,
                    "mobile" to !current.isBuilding(u.typeId),
                    "worldX" to u.position.x,
                    "worldY" to u.position.y,
                    "screenX" to sx,
                    "screenY" to sy,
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
            "centerX" to proj.camera.center.x,
            "centerY" to proj.camera.center.y,
            "zoom" to proj.camera.zoom,
            "minZoom" to proj.minZoom,
            "maxZoom" to proj.maxZoom,
        )
    }

    fun deployProjectiles(requestId: String, batch: SandboxCommand.ProjectileBatch): SandboxCommandReceipt {
        val active = checkNotNull(session) { "No active match" }
        check(development && active.canDeploy) { "Deployment is disabled" }
        return active.submitSandboxProjectiles(requestId, batch)
    }

    fun deploymentReceipt(sequence: Long): SandboxCommandReceipt? =
        session?.takeIf { development && it.canDeploy }?.sandboxReceipt(sequence)

    private fun applyProjectionViewportMetrics(
        projection: MapProjection,
        viewport: ScreenViewport,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
    ) {
        val sideW = UiTokens.SIDEBAR_WIDTH.coerceAtMost((viewport.worldWidth - UiTokens.SCREEN_MARGIN * 2f).coerceAtLeast(160f)).toDouble()
        val pxPerUi = if (battlefieldWidth > 0f && viewport.screenWidth > 0) {
            viewport.screenWidth.toDouble() / battlefieldWidth.toDouble()
        } else {
            1.0
        }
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
            g.updateMinimapAspect(viewport.screenWidth, viewport.screenHeight, viewport.worldWidth, viewport.worldHeight)
            syncMinimapActorBounds(g)
        }
    }

    fun onPause(generation: Long) {
        stepClock.discardCatchup()
        ignoreNextHostFrame = true
        lastMouseMovedScreenX = -1
        lastMouseMovedScreenY = -1
        cancelInput(generation)
        releaseSounds()
        if (touchControls) {
            suspendedCamera = graphics?.projection?.camera ?: suspendedCamera
        }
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
            g.updateMinimapAspect(viewport.screenWidth, viewport.screenHeight, viewport.worldWidth, viewport.worldHeight)
            syncMinimapActorBounds(g)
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
        stepClock.discardCatchup()
        ignoreNextHostFrame = true
        if (touchControls && session != null) recordCameraJoystick("resumed", null, generation)
    }

    fun releaseGraphicsAndSoundsForPresentationDispose(): SandboxGraphics? {
        actorsInitialized = false
        lastHudLayoutKey = null
        lastZOrderKey = null
        lastConsoleOpenApplied = null
        lastConsoleFeedbackApplied = null
        lastConsoleLangApplied = null
        cachedSelectionToken = null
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

    fun closeUiAudioFinal() {
        uiAudio.close()
    }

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
        f3Held = false
        f3ComboUsed = false
        lastCursorWorld = null
        lastMouseMovedScreenX = -1
        lastMouseMovedScreenY = -1
        inMatchSettingsOpen = false
        hudMenuOpen = false
        hudEvents.clear()
        messageStreamState.clear()
        if (actorsInitialized) settlementOverlay.reset()
        lastObservedEventSampleId = null
        lastObservedActionResultIds.clear()
        lastArrivalNoticeKey = null
        lastHudSnapshot = null
        lastHudLayoutKey = null
        lastZOrderKey = null
        cachedSelectionToken = null
        closeCommandConsole(generation)
        cancelInput(generation)
        stepClock.reset()
        lastPacingFrame = OfflinePacingFrame(0, 0.0)
        ignoreNextHostFrame = true
        lastPacingRecordedNanos = 0L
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
        clearCameraJoystick("input-cancel", generation)
        f3Held = false
        f3ComboUsed = false
        if (actorsInitialized) {
            hudGroupBar.cancelHold()
            hudActionPanel.cancelActivePresses()
            mapInput.cancel()
        }
    }

    private fun openCommandConsole(generation: Long, swallowKeyTyped: Boolean = false) {
        if (!actorsInitialized) return
        mapInput.cancel()
        commandConsoleOpen = true
        swallowNextSlashTyped = swallowKeyTyped
        commandPickError = null
        commandField.text = ""
        stage.keyboardFocus = commandField
        onHudDirty()
        evidence.record("sandbox-console") { mapOf("generation" to generation, "open" to true) }
    }

    private fun closeCommandConsole(generation: Long) {
        swallowNextSlashTyped = false
        if (!commandConsoleOpen) return
        commandConsoleOpen = false
        if (actorsInitialized && stage.keyboardFocus === commandField) {
            stage.keyboardFocus = null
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
        if (!development) return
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
        if (!development || !debugLayerState.enabled) return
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

    private fun syncHudEventsFromSession(current: SandboxSession) {
        val obs = current.observation
        hudEvents.setCameraFollowing(scriptedCamera?.followsUnit == true)
        messageStreamState.ingestSessionObservation(
            session = current,
            viewportWorldBounds = computeVisibleWorldRect(graphics?.projection),
            audioRouter = uiAudio,
        )
        if (obs.sampleId != lastObservedEventSampleId) {
            lastObservedEventSampleId = obs.sampleId
            for (result in obs.actionResults) {
                if (result is ActionResult.Rejected) {
                    val key = "${result.actionId}:${result.error.code}"
                    if (lastObservedActionResultIds.add(key)) {
                        hudEvents.pushRejectionCode(result.error.code, showRawCode = development || debugLayerState.enabled)
                        uiAudio.play(ClientUiSoundCue.UI_ERROR)
                    }
                }
            }
            while (lastObservedActionResultIds.size > 128) {
                val iter = lastObservedActionResultIds.iterator()
                if (iter.hasNext()) {
                    iter.next()
                    iter.remove()
                } else {
                    break
                }
            }
            val arrivals = current.selectedMoveArrivals
            if (arrivals.isNotEmpty()) {
                val maxStep = arrivals.maxOf { it.stepIndex }
                val arrivalKey = "$maxStep:" + arrivals.joinToString("|") { m ->
                    "${m.originalTarget.x.toInt()},${m.originalTarget.y.toInt()}:${m.stoppedAt.x.toInt()},${m.stoppedAt.y.toInt()}"
                }
                if (arrivalKey != lastArrivalNoticeKey) {
                    lastArrivalNoticeKey = arrivalKey
                    val msg = if (arrivals.size > 1) {
                        UiStrings.format("arrivalDeviatedMulti", "N" to arrivals.size)
                    } else {
                        UiStrings.get("arrivalDeviated")
                    }
                    hudEvents.pushInfo(msg)
                }
            }
        }
    }

    private fun recordSimulationControl(action: String, generation: Long) {
        lastPacingRecordedNanos = 0L
        evidence.record("simulation-control") {
            mapOf(
                "generation" to generation,
                "action" to action,
                "rate" to stepClock.rate.multiplier,
                "paused" to stepClock.isPaused,
                "stepIndex" to session?.observation?.stepIndex,
            )
        }
    }

    private fun recordSimulationPacing(generation: Long) {
        if (evidence === ClientEvidence.NONE) return
        val now = System.nanoTime()
        if (lastPacingRecordedNanos != 0L && now - lastPacingRecordedNanos < 500_000_000L) return
        lastPacingRecordedNanos = now
        evidence.record("simulation-pacing") {
            mapOf(
                "generation" to generation,
                "rate" to stepClock.rate.multiplier,
                "paused" to stepClock.isPaused,
                "actualMultiplier" to stepClock.actualMultiplier,
                "frameSteps" to lastPacingFrame.executedSteps,
                "pendingSteps" to lastPacingFrame.pendingSteps,
                "stepIndex" to session?.observation?.stepIndex,
                "hostNanos" to now,
            )
        }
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
        shapes.circle(
            x + direction.x.toFloat() * radius * .58f,
            y + direction.y.toFloat() * radius * .58f,
            radius * .35f,
            28,
        )
        shapes.end()
        shapes.begin(ShapeRenderer.ShapeType.Line)
        shapes.setColor(UiTokens.LINE.r, UiTokens.LINE.g, UiTokens.LINE.b, 0.90f)
        shapes.circle(x, y, radius, 40)
        shapes.end()
        Gdx.gl.glDisable(GL20.GL_BLEND)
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
        if (hudActionPanel.containsPoint(point.x, point.y) || hudActionPanel.isPointInTouchPreviewCard(point.x, point.y)) return false
        if (hudGroupBar.containsPoint(point.x, point.y)) return false
        if (hudConsole.containsPoint(point.x, point.y)) return false
        if (messageFeedOverlay.hit(point.x, point.y, true) != null) return false
        if (settlementOverlay.hit(point.x, point.y, true) != null) return false
        val hit = stage.hit(point.x, point.y, true)
        return hit == null || hit === stage.root
    }

    companion object {
        internal fun dispatchCommonCommand(
            session: SandboxSession,
            mapInput: SandboxInput?,
            @Suppress("UNUSED_PARAMETER") hudEvents: HudEventStream?,
            cmdId: String,
            uiAudio: ClientUiAudioRouter? = null,
        ) {
            uiAudio?.play(ClientUiSoundCue.UI_CLICK)
            when (cmdId) {
                "stop" -> {
                    mapInput?.cancel()
                    session.stop()
                }
                "choose-attack-move" -> if (mapInput?.attackMoveMode == true) mapInput.cancelAttackMove() else mapInput?.beginAttackMove()
                "choose-patrol" -> if (mapInput?.patrolMode == true) mapInput.cancelPatrol() else mapInput?.beginPatrol()
                "choose-guard" -> if (mapInput?.guardMode == true) mapInput.cancelGuard() else mapInput?.beginGuard()
            }
        }

        internal fun dispatchExclusiveAction(
            session: SandboxSession,
            mapInput: SandboxInput?,
            hudEvents: HudEventStream?,
            key: HudActionKeyModel,
            cancel: Boolean,
            uiAudio: ClientUiAudioRouter? = null,
        ) {
            val arg = key.id.substringAfter(':')
            when (key.id.substringBefore(':')) {
                "produce" -> {
                    val res = if (cancel) session.cancelProduction(arg) else session.produce(arg)
                    if (res is ActionResult.Accepted) {
                        uiAudio?.play(if (cancel) ClientUiSoundCue.UI_QUEUE_REMOVE else ClientUiSoundCue.UI_QUEUE_ADD)
                    } else {
                        uiAudio?.play(ClientUiSoundCue.UI_ERROR)
                    }
                }
                "upgrade" -> {
                    val res = if (cancel) session.cancelUpgrade(arg) else session.upgrade(arg)
                    if (res is ActionResult.Accepted) {
                        uiAudio?.play(if (cancel) ClientUiSoundCue.UI_QUEUE_REMOVE else ClientUiSoundCue.UI_QUEUE_ADD)
                    } else {
                        uiAudio?.play(ClientUiSoundCue.UI_ERROR)
                    }
                }
                "choose-construction" -> {
                    if (mapInput?.beginConstruction(arg) == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
                }
                "unit-action" -> {
                    if (key.isTargetAction && !cancel) {
                        if (mapInput?.beginGroundAction(arg) == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
                    } else {
                        val res = session.unitAction(arg, cancelQueued = cancel)
                        if (res is ActionResult.Accepted) {
                            uiAudio?.play(if (cancel) ClientUiSoundCue.UI_QUEUE_REMOVE else ClientUiSoundCue.UI_CLICK)
                        } else {
                            uiAudio?.play(ClientUiSoundCue.UI_ERROR)
                        }
                    }
                }
                "submarine-surface", "submarine-dive" -> {
                    session.submarineDepth(key.id == "submarine-surface")
                    uiAudio?.play(ClientUiSoundCue.UI_CLICK)
                }
                "amphibious-fly", "amphibious-dive" -> {
                    session.amphibiousFlight(key.id == "amphibious-fly")
                    uiAudio?.play(ClientUiSoundCue.UI_CLICK)
                }
                "transport-unload-target" -> {
                    if (mapInput?.beginGroundAction("transport-unload-target") == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
                }
                "transport-unload", "transport-cancel-unload" -> {
                    session.unload(key.id == "transport-unload")
                    uiAudio?.play(ClientUiSoundCue.UI_CLICK)
                }
                "cancel-construction" -> {
                    mapInput?.cancel()
                    val res = session.cancelConstruction()
                    if (res is ActionResult.Accepted) uiAudio?.play(ClientUiSoundCue.UI_QUEUE_REMOVE)
                }
                "choose-reclaim" -> if (mapInput?.beginReclaim() == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
                "choose-repair" -> if (mapInput?.beginRepair() == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
                else -> {
                    uiAudio?.play(ClientUiSoundCue.UI_ERROR)
                    hudEvents?.pushWarning(UiStrings.get("unsupported.generic"))
                }
            }
        }

        internal fun dispatchSelectSlot(
            session: SandboxSession,
            mapInput: SandboxInput?,
            slotNum: Int,
        ) {
            mapInput?.cancel()
            val currentSlot = session.unitById(session.selectedId)?.attachmentOverview?.selectedSlot
            if (currentSlot == slotNum) {
                session.unitAction("selectSlotBuild")
            } else {
                session.unitAction("selectSlot$slotNum")
            }
        }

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
    }
}
