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
 * Dedicated in-game match host extracted from [BootstrapScreen] (ENG-P018-002).
 *
 * Owns:
 * - Fixed 60Hz simulation stepping (`OfflineStepClock`), sound consumption, and touch camera joystick steering;
 * - Multi-pass world battlefield rendering (`SandboxGraphics` terrain, entities, area fills, overlays, flame effects,
 *   debug collision boxes, move arrival markers, minimap, and joystick);
 * - Modern constructivist HUD orchestration (`InGameHudOverlay`, `HudActionPanel`, `HudControlGroupBar`,
 *   `HudDebugOverlay`, `HudSandboxConsole`, `HudEventStream`, and `SandboxInput`);
 * - F3 debug hotkeys, sandbox console hotkeys, in-match `Esc`/`BACK` handling, `LiveHotspotProfiler` telemetry,
 *   and `DrawnAction` / `automationStatus` contracts.
 */
internal class InGameMatchScreen(
    private val touchControls: Boolean,
    private val development: Boolean,
    private val evidence: ClientEvidence,
    private val soundFactory: PlaybackSoundFactory,
    private val hotspotProfiler: LiveHotspotProfiler,
    private val hotspotSummaryPath: Path?,
    private val uiThemeProvider: UiThemeProvider,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val commandIconProvider: (String) -> TextureRegion?,
    private val effectiveAudioVolumeProvider: () -> Float,
    private val touchCameraJoystickEnabledProvider: (SandboxSession?) -> Boolean,
    private val onRequestRestartMatch: () -> Unit,
    private val onRequestLeaveMatch: () -> Unit,
    private val onOpenInMatchSettings: () -> Unit,
    private val onCloseInMatchSettings: () -> Unit,
    private val onCloseOutGameDropdowns: () -> Boolean,
    private val hasActiveShellModal: () -> Boolean,
    private val onCloseShellModal: () -> Unit,
    private val onHudDirty: () -> Unit,
) {
    var session: SandboxSession? = null
        private set
    var graphics: SandboxGraphics? = null
        private set
    var activeVisuals: PreparedVisualAssets? = null
    private var sounds: SoundPlayback? = null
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
    private var activeMapId: String = "sandbox"
    private var cachedPassableLandAnchors: List<Map<String, Double>> = emptyList()
    private var matchStartupNotices: List<String> = emptyList()

    private var lastObservedEventSampleId: String? = null
    private val lastObservedActionResultIds = LinkedHashSet<String>()
    private var lastArrivalNoticeKey: String? = null
    private var lastHudSnapshot: HudSnapshot? = null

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
    lateinit var minimapActor: Actor
        private set
    lateinit var cameraJoystickArea: Actor
        private set
    lateinit var mapInput: SandboxInput
        private set
    private lateinit var commandField: TextField
    private var actorsInitialized = false

    val hasSession: Boolean get() = session != null

    data class HudSyncSlice(
        val selected: com.rustedwarfare.reforge.core.sim.UnitObservation?,
        val selectedIds: Set<String>,
        val groups: List<Int>,
        val feedback: String?,
        val step: Long?,
        val balance: Long?,
        val queue: com.rustedwarfare.reforge.core.sim.FactoryQueueObservation?,
        val patrolMode: Boolean,
        val patrolPoints: Int,
        val attackMoveMode: Boolean = false,
        val guardMode: Boolean = false,
        val reclaimMode: Boolean,
        val repairMode: Boolean,
        val workerQueueText: String?,
        val menu: ActionMenuView?,
        val hudMenuOpen: Boolean,
        val simPaused: Boolean,
        val simRate: OfflineRate,
        val constructionTypeId: String?,
        val placementState: PlacementState?,
        val groundActionName: String?,
        val sandboxPick: SandboxPick?,
        val debugLayerState: HudDebugLayerState,
        val inMatchSettingsOpen: Boolean,
    )

    fun buildHudSyncSlice(): HudSyncSlice {
        val current = session
        val menu = current?.actionMenu
        val selected = current?.observation?.units?.find { it.unitId == current.selectedId }
        return HudSyncSlice(
            selected = selected,
            selectedIds = current?.selectedIds ?: emptySet(),
            groups = HudControlGroupLogic.GROUP_ORDER.map { current?.groupCount(it) ?: 0 },
            feedback = current?.feedback,
            step = current?.observation?.stepIndex,
            balance = menu?.balance,
            queue = menu?.factoryQueue,
            patrolMode = if (actorsInitialized) mapInput.patrolMode else false,
            patrolPoints = if (actorsInitialized) mapInput.patrolPointCount else 0,
            attackMoveMode = if (actorsInitialized) mapInput.attackMoveMode else false,
            guardMode = if (actorsInitialized) mapInput.guardMoveModeForSync else false,
            reclaimMode = if (actorsInitialized) mapInput.reclaimMode else false,
            repairMode = if (actorsInitialized) mapInput.repairMode else false,
            workerQueueText = menu?.workerQueueText,
            menu = menu,
            hudMenuOpen = hudMenuOpen,
            simPaused = stepClock.isPaused,
            simRate = stepClock.rate,
            constructionTypeId = if (actorsInitialized) mapInput.constructionTypeId else null,
            placementState = if (actorsInitialized) mapInput.constructionPreview?.state else null,
            groundActionName = if (actorsInitialized) mapInput.groundActionName else null,
            sandboxPick = if (actorsInitialized) mapInput.sandboxPick else null,
            debugLayerState = debugLayerState,
            inMatchSettingsOpen = inMatchSettingsOpen,
        )
    }

    fun currentSelectionToken(): Any? {
        val current = session ?: return null
        val selectedUnit = current.observation.units.firstOrNull { it.unitId == current.selectedId }
        val modeRev = if (actorsInitialized) mapInput.modeRevision else 0L
        return listOf(
            System.identityHashCode(current),
            current.generation,
            current.selectionRevision,
            current.selectedIds,
            current.selectedId,
            selectedUnit?.typeId,
            selectedUnit?.attachmentOverview?.selectedSlot,
            modeRev,
        )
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
            { !isHostPaused() && session != null && !hudMenuOpen && !inMatchSettingsOpen && !stepClock.isPaused },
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
            callbacks = object : InGameHudCallbacks {
                override fun onToggleMenu() {
                    if (isHostPaused() || isHostLoading() || session?.isOpen != true) return
                    hudMenuOpen = !hudMenuOpen
                    if (hudMenuOpen) {
                        closeCommandConsole(activeGenerationProvider())
                        cancelInput()
                    }
                    onHudDirty()
                }

                override fun onTogglePause() {
                    if (isHostPaused() || isHostLoading() || session?.isOpen != true) return
                    hudMenuOpen = false
                    stepClock.setPaused(!stepClock.isPaused)
                    if (stepClock.isPaused) {
                        closeCommandConsole(activeGenerationProvider())
                        cancelInput()
                    }
                    recordSimulationControl(if (stepClock.isPaused) "pause" else "resume", activeGenerationProvider())
                    onHudDirty()
                }

                override fun onSelectRate(rate: OfflineRate) {
                    if (isHostPaused() || isHostLoading() || session?.isOpen != true) return
                    stepClock.setRate(rate)
                    recordSimulationControl("speed", activeGenerationProvider())
                    onHudDirty()
                }

                override fun onMenuResume() {
                    hudMenuOpen = false
                    onHudDirty()
                }

                override fun onMenuRestart() {
                    hudMenuOpen = false
                    onRequestRestartMatch()
                }

                override fun onMenuBackToStart() {
                    hudMenuOpen = false
                    onRequestLeaveMatch()
                }

                override fun onMenuSettings() {
                    hudMenuOpen = false
                    onOpenInMatchSettings()
                }

                override fun onToggleDebug() {
                    if (development && touchControls && session?.isOpen == true && !isHostLoading() && !isHostPaused() && !hudMenuOpen && !stepClock.isPaused) {
                        toggleDebugLayer(activeGenerationProvider())
                    }
                }

                override fun onSelectPrimaryType(typeId: String) {
                    val active = session ?: return
                    if (active.selectPrimaryByType(typeId)) {
                        mapInput.cancel()
                        onHudDirty()
                    }
                }

                override fun onCancelQueueSlot(kind: HudQueueKind, slot: HudQueueSlot, slotIndex: Int) {
                    val active = session ?: return
                    val typeId = slot.typeId ?: return
                    when (kind) {
                        HudQueueKind.PRODUCTION -> {
                            active.cancelProduction(typeId)
                            onHudDirty()
                        }
                        HudQueueKind.UPGRADE -> {
                            val key = slot.upgradeActionKey
                            if (key != null) {
                                active.cancelUpgrade(key)
                                onHudDirty()
                            }
                        }
                        HudQueueKind.BUILD -> {
                            hudEvents.pushWarning(UiStrings.get("unsupported.cancelBuildQueue"))
                            hudOverlay.syncEventStream(hudEvents)
                        }
                    }
                }
            },
        ).also(stage::addActor)

        minimapActor = Actor().apply {
            val area = if (touchControls) MapArea(752.0, 456.0, 176.0, 112.0) else SandboxGraphics.DESKTOP_MINIMAP_AREA
            setBounds(area.left.toFloat(), area.bottom.toFloat(), area.width.toFloat(), area.height.toFloat())
            addListener(object : InputListener() {
                private var owned = false
                private fun locate(x: Float, y: Float, dragging: Boolean) {
                    if (isHostPaused() || stage.keyboardFocus is TextField) return
                    val g = graphics ?: return
                    val areaRect = g.minimap.area
                    val target = g.minimap.locate(areaRect.left + x, areaRect.bottom + y, dragging) ?: return
                    takeOverCamera("minimap")
                    g.projection.centerOn(target)
                    evidence.record("camera", mapOf("reason" to "minimap",
                        "center" to g.projection.camera.center.fields(), "zoom" to g.projection.camera.zoom))
                }
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (pointer != 0 || session == null || isHostPaused()) return false
                    if (button == Input.Buttons.LEFT) { owned = true; locate(x, y, false) }
                    return true
                }
                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (owned && pointer == 0) locate(x, y, true)
                }
                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) { owned = false }
                override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float) = true
            })
        }.also(stage::addActor)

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
                dispatchCommonCommand(active, mapInput, hudEvents, cmdId)
                onHudDirty()
            },
            onExclusiveAction = { key, cancel ->
                val owner = session ?: return@HudActionPanel
                dispatchExclusiveAction(owner, mapInput, hudEvents, key, cancel)
                onHudDirty()
            },
            onDisabledFlash = { key ->
                when (key.state) {
                    HudActionKeyState.SHORT_FUNDS -> hudEvents.pushWarning(UiStrings.get("noFunds"))
                    HudActionKeyState.DISABLED -> key.noteText?.let { hudEvents.pushWarning(it) }
                    else -> {}
                }
            },
            onSelectSlot = { slotNum ->
                val owner = session ?: return@HudActionPanel
                dispatchSelectSlot(owner, mapInput, slotNum)
                onHudDirty()
            },
            themeProvider = uiThemeProvider,
            activeGuard = { !isHostPaused() && !isHostLoading() && session?.isOpen == true && !hudMenuOpen && !inMatchSettingsOpen && !stepClock.isPaused },
            onSyncBeforeRelease = { onHudDirty() },
        )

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
            return !hudMenuOpen && !inMatchSettingsOpen && !stepClock.isPaused &&
                pointer == 0 && button == Input.Buttons.RIGHT && mapInput.cancelSandboxPick()
        }

        override fun mouseMoved(screenX: Int, screenY: Int): Boolean {
            if (!touchControls && session != null && !inMatchSettingsOpen) {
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
                    stage.scrollFocus = hudActionPanel.scrollTarget(hit) ?: minimapActor.takeIf { hit === it }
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
                    if (hudMenuOpen) {
                        hudMenuOpen = false
                        onHudDirty()
                        return true
                    }
                    if (stepClock.isPaused) {
                        stepClock.setPaused(false)
                        recordSimulationControl("resume", gen)
                        onHudDirty()
                        return true
                    }
                    val hasActiveTargetMode = mapInput.constructionTypeId != null ||
                        mapInput.reclaimMode || mapInput.repairMode || mapInput.patrolMode ||
                        mapInput.attackMoveMode || mapInput.guardMode ||
                        mapInput.groundActionName != null || mapInput.sandboxPick != null
                    if (hasActiveTargetMode && touchControls && keycode == Input.Keys.BACK) {
                        mapInput.cancel()
                        onHudDirty()
                        return true
                    }
                    if (!hasActiveTargetMode) {
                        hudMenuOpen = true
                        cancelInput()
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
                evidence.record("load-background-ready", mapOf(
                    "generation" to generation, "startedNanos" to timing.startedNanos,
                    "scenarioPreparedNanos" to timing.scenarioPreparedNanos,
                    "visualsPreparedNanos" to timing.visualsPreparedNanos, "completedNanos" to timing.completedNanos,
                    "observedNanos" to System.nanoTime(),
                ))
            }
            val graphicsStartedNanos = System.nanoTime()
            pendingGraphics = SandboxGraphics.load(loaded, activeRoot, fullBattlefield = true, uiTheme = resolvedMatchTheme)
            pendingGraphics.projection.resizeBattlefield(battlefieldWidth.toDouble(), battlefieldHeight.toDouble())
            evidence.record("load-graphics-ready", mapOf(
                "generation" to generation,
                "startedNanos" to graphicsStartedNanos, "completedNanos" to System.nanoTime(),
                "battlefieldFill" to true,
                "worldWidth" to pendingGraphics.projection.worldWidth, "worldHeight" to pendingGraphics.projection.worldHeight,
            ))
            val generationEvidence = evidence.withGeneration(generation)
            val cameraCues = request.configuration.testScenario?.cameraCues.orEmpty()
            SimulationKernelWarmup.warmUpOnce(scenario)
            val effectiveOptions = request.configuration.options.let { baseOpts ->
                baseOpts.copy(
                    localPlayerId = loaded.resolvedLocalPlayerId ?: baseOpts.localPlayerId,
                    playerColorOverrides = if (loaded.playerColorOverrides.isNotEmpty()) loaded.playerColorOverrides else baseOpts.playerColorOverrides,
                    seatDisplayNames = if (loaded.seatDisplayNames.isNotEmpty()) loaded.seatDisplayNames else baseOpts.seatDisplayNames,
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
                    pendingGraphics.projection.centerOn(focus.position)
                }
                evidence.record("terrain-atlas-usage", mapOf(
                    "generation" to generation,
                    "loadedTerrainTextureCount" to pendingGraphics.loadedTerrainTextureCount,
                    "declaredTilesetCount" to scenario.map.tileSets.size,
                    "visualLayerCount" to scenario.map.visualLayers.size,
                ))
            }
            val camera = if (cameraCues.isEmpty() || !followScriptedCamera) null else OfflineCameraController(pendingGraphics.projection, generationEvidence)
            pendingSounds = loaded.visuals?.resolvedSounds?.let { resources ->
                SoundPlayback(
                    pendingSession.consumeSounds(pendingGraphics.projection.soundListener()),
                    resources,
                    soundFactory,
                    evidence.withGeneration(generation),
                ).also {
                    it.volumeMultiplierProvider = effectiveAudioVolumeProvider
                }
            }
            matchStartupNotices = loaded.startupNotices
            hudEvents.clear()
            inMatchSettingsOpen = false
            hudMenuOpen = false
            lastObservedEventSampleId = null
            lastObservedActionResultIds.clear()
            lastArrivalNoticeKey = null
            if (loaded.startupNotices.isNotEmpty()) {
                evidence.record("skirmish-startup-notices", mapOf("generation" to generation, "notices" to loaded.startupNotices))
                for (notice in loaded.startupNotices) {
                    hudEvents.pushWarning(notice)
                }
            }
            evidence.recordLoadReady(generation, loaded)
            onCompleteLaunchGeneration()
            pendingGraphics.updateMinimapAspect(viewport.screenWidth, viewport.screenHeight, viewport.worldWidth, viewport.worldHeight)
            syncMinimapActorBounds(pendingGraphics)
            graphics = pendingGraphics
            activeVisuals = loaded.visuals
            onRememberVisualsAndTheme(loaded)
            session = pendingSession
            scriptedCamera = camera
            if (touchControls) recordCameraJoystick("opened", null, generation)
            sounds = pendingSounds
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
                evidence.record("resource-acceptance-reuse", visualSettingsDiagnostics + mapOf("generation" to generation))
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
                    lastPacingFrame = stepClock.advanceWithLastFlag(
                        realSeconds = elapsed,
                        canRunExtraCatchup = { (System.nanoTime() - simFrameStartNanos) < 6_500_000L },
                        canContinueFrame = { completed ->
                            val simElapsed = System.nanoTime() - simFrameStartNanos
                            val avgStepNs = simElapsed / completed
                            (simElapsed + avgStepNs) < 9_500_000L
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
                recordSimulationPacing(generation)
            } catch (failure: Exception) {
                preserveFailure(failure) { releaseSounds() }
                throw failure
            }
            val evtStart = if (profilingMatchFrame) System.nanoTime() else 0L
            hudEvents.update(Gdx.graphics.deltaTime)
            if (actorsInitialized) hudActionPanel.tickEffects(Gdx.graphics.deltaTime)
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
            batch.begin()
            g.drawTerrain(batch, current.frame)
            if (profilingMatchFrame) {
                batch.flush()
                hotspotProfiler.addClientStageNanos(HotspotStage.RENDER_TERRAIN, System.nanoTime() - terStart)
            }
            val entStart = if (profilingMatchFrame) System.nanoTime() else 0L
            g.drawEntities(batch, current.frame, mapInput.constructionPreview, current.selectedIds)
            batch.end()
            mapInput.groundActionPreview?.takeIf { it.areaRadius > 0.0 }?.let { preview ->
                g.drawGroundActionAreaFill(shapes, preview)
            }
            shapes.begin(ShapeRenderer.ShapeType.Line)
            g.drawOverlay(
                shapes, current.frame, current.selectedIds, mapInput.box,
                mapInput.constructionPreview, mapInput.groundActionPreview,
                current.selectedId.takeUnless { touchControls },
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
        if (current != null && !inMatchSettingsOpen && actorsInitialized && (hudMenuOpen || stepClock.isPaused)) {
            batch.projectionMatrix = viewport.camera.combined
            batch.begin()
            hudOverlay.drawModalLayer(batch, 1f)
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

    fun syncUnchangedFrameHud(stageWidth: Float, stageHeight: Float, paused: Boolean) {
        val current = session ?: return
        if (!actorsInitialized) return
        refreshDebugOverlay(current, stageWidth, stageHeight, paused)
        val dbgOpen = development && debugLayerState.enabled
        val belowY = if (dbgOpen) hudDebugOverlay.leftColumnBottomY else null
        hudOverlay.syncEventStream(hudEvents, noticesStartBelowY = belowY)
    }

    fun updateHud(
        stageWidth: Float,
        stageHeight: Float,
        paused: Boolean,
        generation: Long,
        settingsScreen: SettingsScreen?,
    ) {
        if (!actorsInitialized) return
        val current = session
        cameraJoystickArea.isVisible = cameraJoystickActive(paused)
        if (current?.canDeploy != true) closeCommandConsole(generation)
        val showConsole = development && commandConsoleOpen && current?.canDeploy == true
        hudConsole.update(
            open = showConsole,
            stageWidth = stageWidth,
            stageHeight = stageHeight,
            feedback = commandPickError ?: current?.sandboxCommandFeedback.orEmpty(),
            lang = UiStrings.currentLanguage,
        )

        val hudChromeVisible = current != null && !inMatchSettingsOpen
        minimapActor.isVisible = hudChromeVisible
        val hudSnap = if (current != null && !inMatchSettingsOpen) {
            HudSidebarProjection.project(
                session = current,
                menuOpen = hudMenuOpen,
                simPaused = stepClock.isPaused,
                activeRate = stepClock.rate,
            )
        } else null
        lastHudSnapshot = hudSnap
        val worldW = graphics?.projection?.worldWidth ?: 1000.0
        val worldH = graphics?.projection?.worldHeight ?: 1000.0

        val showTouchDebugBtn = development && touchControls && hudChromeVisible
        hudEvents.setCameraFollowing(scriptedCamera?.followsUnit == true)
        hudOverlay.update(
            stageWidth = stageWidth,
            stageHeight = stageHeight,
            worldWidth = worldW,
            worldHeight = worldH,
            hudSnapshot = hudSnap,
            eventStream = hudEvents,
            externalActionsHeight = 0f,
            showTouchDebugButton = showTouchDebugBtn,
        )
        val railLayout = hudOverlay.layout
        val actionListSnap = if (current != null && !inMatchSettingsOpen && !paused) {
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
        val targetModeCard = if (current != null && !inMatchSettingsOpen && !paused && !hudMenuOpen && !stepClock.isPaused) {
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
        val effectiveHudSnap = hudSnap?.copy(showActionsSection = actionListSnap != null && !actionListSnap.isEmpty)
        hudActionPanel.update(
            stageWidth = stageWidth,
            stageHeight = stageHeight,
            sidebarLeft = railLayout.sidebarLeft,
            actionsTopY = railLayout.actionsTopY,
            sidebarWidth = railLayout.sidebarWidth,
            actionsMaxHeight = railLayout.actionsMaxHeight,
            actionSnapshot = actionListSnap,
            targetModeCard = targetModeCard,
            primaryUnitId = current?.selectedId,
            language = UiStrings.currentLanguage,
            selectionToken = currentSelectionToken(),
            systemBarRightX = if (hudChromeVisible) railLayout.systemBarRect.x + railLayout.systemBarRect.width else 0f,
            systemBarBottomY = if (hudChromeVisible) railLayout.systemBarRect.y else 0f,
        )
        hudGroupBar.update(
            visible = hudChromeVisible && !paused && !hudMenuOpen && !stepClock.isPaused,
            joystickVisible = !inMatchSettingsOpen && cameraJoystickActive(paused),
            countOf = { idx -> current?.groupCount(idx) ?: 0 },
            lang = UiStrings.currentLanguage,
        )
        val debugOpen = development && debugLayerState.enabled && hudChromeVisible
        refreshDebugOverlay(current, stageWidth, stageHeight, paused)
        val noticesBelowY = if (debugOpen) hudDebugOverlay.leftColumnBottomY else null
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
        if (current != null) {
            if (hudMenuOpen || stepClock.isPaused) {
                hudOverlay.toFront()
            } else {
                minimapActor.toFront()
                if (debugOpen) hudDebugOverlay.toFront()
                hudGroupBar.toFront()
                hudActionPanel.toFront()
                if (showConsole) {
                    hudConsole.toFront()
                }
            }
            if (inMatchSettingsOpen && settingsScreen != null && settingsScreen.isVisible) {
                settingsScreen.toFront()
            }
        }
    }

    private fun refreshDebugOverlay(
        current: SandboxSession?,
        stageWidth: Float,
        stageHeight: Float,
        paused: Boolean,
    ) {
        if (!actorsInitialized) return
        if (!development || !debugLayerState.enabled || current == null || !current.isOpen) {
            hudDebugOverlay.update(stageWidth, stageHeight, hudOverlay.layout.systemBarRect.y, null)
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
        hudDebugOverlay.update(stageWidth, stageHeight, hudOverlay.layout.systemBarRect.y, snap)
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
                    "worldWidth" to map.worldWidth, "worldHeight" to map.worldHeight,
                )
            },
            "worldToScreen" to worldToScreenMap,
            "p1Entities" to p1Entities,
            "passableLandAnchors" to cachedPassableLandAnchors,
        )
    }

    fun setCameraForAutomation(centerX: Double, centerY: Double, zoom: Double? = null): Map<String, Any?> {
        val proj = checkNotNull(graphics?.projection) { "No active map projection" }
        takeOverCamera("automation")
        if (zoom != null && zoom.isFinite() && zoom > 0.0) {
            proj.restoreCamera(proj.camera.copy(center = Position(centerX, centerY), zoom = zoom.coerceIn(0.2, 4.0)))
        } else {
            proj.centerOn(Position(centerX, centerY))
        }
        return mapOf("centerX" to proj.camera.center.x, "centerY" to proj.camera.center.y, "zoom" to proj.camera.zoom)
    }

    fun deployProjectiles(requestId: String, batch: SandboxCommand.ProjectileBatch): SandboxCommandReceipt {
        val active = checkNotNull(session) { "No active match" }
        check(development && active.canDeploy) { "Deployment is disabled" }
        return active.submitSandboxProjectiles(requestId, batch)
    }

    fun deploymentReceipt(sequence: Long): SandboxCommandReceipt? =
        session?.takeIf { development && it.canDeploy }?.sandboxReceipt(sequence)

    fun onResize(viewport: ScreenViewport, battlefieldWidth: Float, battlefieldHeight: Float) {
        graphics?.projection?.resizeBattlefield(battlefieldWidth.toDouble(), battlefieldHeight.toDouble())
        graphics?.let { g ->
            g.updateMinimapAspect(viewport.screenWidth, viewport.screenHeight, viewport.worldWidth, viewport.worldHeight)
            syncMinimapActorBounds(g)
        }
    }

    fun onPause(generation: Long) {
        stepClock.discardCatchup()
        ignoreNextHostFrame = true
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
            map.resizeBattlefield(battlefieldWidth.toDouble(), battlefieldHeight.toDouble())
            suspendedCamera?.let(map::restoreCamera)
            scriptedCamera?.rebind(map)
        }
        suspendedCamera = null
    }

    fun ensureSoundsAfterResume(generation: Long) {
        val current = session ?: return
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
        releaseSounds()
        val closingGraphics = graphics
        graphics = null
        return closingGraphics
    }

    fun releaseSounds() {
        val closing = sounds
        sounds = null
        closing?.close()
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
        inMatchSettingsOpen = false
        hudMenuOpen = false
        hudEvents.clear()
        lastObservedEventSampleId = null
        lastObservedActionResultIds.clear()
        lastArrivalNoticeKey = null
        lastHudSnapshot = null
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
        listOf<() -> Unit>({ closingSounds?.close() }, { closingSession?.close() }, { closingGraphics?.close() }).forEach { cleanup ->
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
        evidence.record("sandbox-console", mapOf("generation" to generation, "open" to true))
    }

    private fun closeCommandConsole(generation: Long) {
        swallowNextSlashTyped = false
        if (!commandConsoleOpen) return
        commandConsoleOpen = false
        if (actorsInitialized && stage.keyboardFocus === commandField) {
            stage.keyboardFocus = null
        }
        onHudDirty()
        evidence.record("sandbox-console", mapOf("generation" to generation, "open" to false))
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
        evidence.recordWhenEnabled("collision-box-view") {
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
        evidence.recordWhenEnabled("collision-box-view") {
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
        if (obs.sampleId != lastObservedEventSampleId) {
            lastObservedEventSampleId = obs.sampleId
            for (result in obs.actionResults) {
                if (result is ActionResult.Rejected) {
                    val key = "${result.actionId}:${result.error.code}"
                    if (lastObservedActionResultIds.add(key)) {
                        hudEvents.pushRejectionCode(result.error.code, showRawCode = development || debugLayerState.enabled)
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
            for (event in obs.events) {
                when (event.kind) {
                    "unit-produced" -> {
                        val unit = obs.units.firstOrNull { it.unitId == event.unitId && it.ownerPlayerId == obs.playerId }
                        if (unit != null) {
                            val title = current.localizedUnitTitle(unit.typeId, UiStrings.currentLanguage)
                            hudEvents.pushInfo(UiStrings.format("done", "NAME" to title))
                        }
                    }
                    "unit-damaged" -> {
                        val unit = obs.units.firstOrNull { it.unitId == event.unitId && it.ownerPlayerId == obs.playerId }
                        if (unit != null) {
                            hudEvents.pushInfo(UiStrings.get("damage"))
                        }
                    }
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
        evidence.recordWhenEnabled("simulation-control") {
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
        evidence.record("simulation-pacing", mapOf(
            "generation" to generation,
            "rate" to stepClock.rate.multiplier,
            "paused" to stepClock.isPaused,
            "actualMultiplier" to stepClock.actualMultiplier,
            "frameSteps" to lastPacingFrame.executedSteps,
            "pendingSteps" to lastPacingFrame.pendingSteps,
            "stepIndex" to session?.observation?.stepIndex,
            "hostNanos" to now,
        ))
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
        evidence.recordWhenEnabled("camera-joystick") {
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
        val point = stage.screenToStageCoordinates(Vector2(screenX.toFloat(), screenY.toFloat()))
        if (hudOverlay.containsHudPoint(point.x, point.y)) return false
        if (hudActionPanel.containsPoint(point.x, point.y) || hudActionPanel.isPointInTouchPreviewCard(point.x, point.y)) return false
        if (hudGroupBar.containsPoint(point.x, point.y)) return false
        if (hudConsole.containsPoint(point.x, point.y)) return false
        val hit = stage.hit(point.x, point.y, true)
        return hit == null || hit === stage.root
    }

    companion object {
        internal fun dispatchCommonCommand(
            session: SandboxSession,
            mapInput: SandboxInput?,
            @Suppress("UNUSED_PARAMETER") hudEvents: HudEventStream?,
            cmdId: String,
        ) {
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
        ) {
            val arg = key.id.substringAfter(':')
            when (key.id.substringBefore(':')) {
                "produce" -> if (cancel) session.cancelProduction(arg) else session.produce(arg)
                "upgrade" -> if (cancel) session.cancelUpgrade(arg) else session.upgrade(arg)
                "choose-construction" -> mapInput?.beginConstruction(arg)
                "unit-action" -> if (key.isTargetAction && !cancel) mapInput?.beginGroundAction(arg)
                    else session.unitAction(arg, cancelQueued = cancel)
                "submarine-surface", "submarine-dive" -> session.submarineDepth(key.id == "submarine-surface")
                "amphibious-fly", "amphibious-dive" -> session.amphibiousFlight(key.id == "amphibious-fly")
                "transport-unload-target" -> mapInput?.beginGroundAction("transport-unload-target")
                "transport-unload", "transport-cancel-unload" -> session.unload(key.id == "transport-unload")
                "cancel-construction" -> {
                    mapInput?.cancel()
                    session.cancelConstruction()
                }
                "choose-reclaim" -> mapInput?.beginReclaim()
                "choose-repair" -> mapInput?.beginRepair()
                else -> hudEvents?.pushWarning(UiStrings.get("unsupported.generic"))
            }
        }

        internal fun dispatchSelectSlot(
            session: SandboxSession,
            mapInput: SandboxInput?,
            slotNum: Int,
        ) {
            mapInput?.cancel()
            val currentSlot = session.observation.units.firstOrNull { it.unitId == session.selectedId }?.attachmentOverview?.selectedSlot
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
