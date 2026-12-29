package com.rustedwarfare.reforge.client.input
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/** Screen adapter; Scene2D is the first processor in the actual multiplexer. */
internal class SandboxInput(
    private val session: () -> SandboxSession?,
    private val projection: () -> MapProjection?,
    private val uiPoint: (Int, Int) -> Position?,
    private val active: () -> Boolean,
    private val editing: () -> Boolean,
    private val pressed: (Int) -> Boolean,
    private val changed: () -> Unit = {},
    private val evidence: ClientEvidence = ClientEvidence.NONE,
    touchControls: Boolean = false,
    private val insideViewport: (Int, Int) -> Boolean = { _, _ -> true },
    private val battlefieldAt: (Int, Int) -> Boolean = { _, _ -> true },
    private val cameraTakeover: (String) -> Unit = {},
    private val cameraFollowsUnit: () -> Boolean = { false },
    private val onGuardUnsupported: () -> Unit = {},
    private val zoomSensitivityProvider: () -> Float = { 1.0f },
    private val onFocusBase: () -> Boolean = { false },
    private val onTogglePause: () -> Boolean = { false },
    private val onOpenMessageHistory: () -> Boolean = { false },
    internal val onAudioCue: (ClientUiSoundCue) -> Unit = {},
    private val onOrderAttackCue: () -> Unit = {},
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val touchControlsProvider: () -> Boolean = { touchControls },
    private val liveScreenPointerProvider: () -> Pair<Int, Int>? = {
        if (Gdx.input != null) Gdx.input.x to Gdx.input.y else null
    },
    private val smoothZoomEnabled: Boolean = true,
    private val cameraActive: () -> Boolean = active,
    private val onPartialShortFunds: () -> Unit = {},
    internal val touchOwnership: TouchPointerOwnership = TouchPointerOwnership(clockMillis),
    private val touchSettingsProvider: () -> UserSettings = { UserSettings() },
    private val onPlacementWarning: (String) -> Unit = {},
) : InputAdapter() {
    internal val isTouchControls: Boolean get() = touchControlsProvider()
    internal val clientEvidence: ClientEvidence get() = evidence
    internal val isSmoothZoomEnabled: Boolean get() = smoothZoomEnabled
    internal val touchGestures: TouchBattlefieldGestureController =
        TouchBattlefieldGestureController(touchOwnership, touchSettingsProvider, clockMillis)
    internal val touchPlacement: TouchPlacementController = TouchPlacementController(clockMillis)

    internal var lastTouchQueueSelectionRev: Long = -1L
    internal var lastTouchOwnTypeId: String? = null
    internal var lastTouchOwnMillis: Long = -1L
    internal var lastTouchOwnUi: Position? = null
    internal var gesture: MapGesture? = null
    internal var ownerButton: Int? = null
    internal var ownerPointer: Int? = null
    internal var pointerPosition: Position? = null

    internal var targetState: TargetSelectionState = TargetSelectionState.Idle
        private set

    var modeRevision: Long = 0L
        private set

    internal var patrolPress: PatrolPress? = null
    internal var tacticalPress: TacticalTargetPress? = null
    internal var commandPress: CommandPress? = null
    internal var constructionPress: ConstructionPress? = null
    internal var groundActionPress: TargetSelectionState.GroundAction? = null
    internal var reclaimPress: ReclaimPress? = null
    internal var sandboxPress: SandboxPress? = null
    internal var blueprintAreaPress: BlueprintAreaPress? = null
    internal var altRightPress: AltRightPress? = null
    internal var globalBlueprintPress: GlobalBlueprintPress? = null
    internal var stampPastePress: StampPastePress? = null
    internal var formationDeployPress: FormationDeployPress? = null
    internal var rallyWaitPress: RallyWaitPress? = null
    internal val formationInput = FormationInputCoordinator(this)

    /** Explicit toggle state for the `B` global build panel (strictly false by default for empty-HUD purity). */
    var globalBuildPanelOpen: Boolean = false
        private set

    internal val heldActionKeys = mutableSetOf<Int>()
    internal val heldModifiers = mutableSetOf<Int>()

    // Double-left-click same-type visible own unit tracking.
    internal var lastOwnClickTypeId: String? = null
    internal var lastOwnClickMillis: Long = -1L
    internal var lastOwnClickX: Int = 0
    internal var lastOwnClickY: Int = 0
    internal var selectShiftAtPress: Boolean = false
    internal var selectControlAtPress: Boolean = false

    private val minimapBridge = SandboxInputMinimapBridge(this)
    internal val campaign = CampaignButtonInput()
    private val pointerRouter = SandboxInputPointerRouter(this)
    private val releaseHandler = SandboxInputReleaseHandler(this, pointerRouter)
    private val keyAndTouchPlacement = SandboxInputKeyAndTouchPlacement(this)

    internal fun currentSession(): SandboxSession? = session()
    internal fun currentProjection(): MapProjection? = projection()
    internal fun toUiPoint(screenX: Int, screenY: Int): Position? = uiPoint(screenX, screenY)
    internal fun isActive(): Boolean = active()
    internal fun isCameraActive(): Boolean = cameraActive()
    internal fun isEditing(): Boolean = editing()
    internal fun notifyChanged() = changed()
    internal fun isInsideViewport(screenX: Int, screenY: Int): Boolean = insideViewport(screenX, screenY)
    internal fun isBattlefieldAt(screenX: Int, screenY: Int): Boolean = battlefieldAt(screenX, screenY)
    internal fun notifyCameraTakeover(reason: String) = cameraTakeover(reason)
    internal fun isCameraFollowingUnit(): Boolean = cameraFollowsUnit()
    internal fun zoomSensitivity(): Float = zoomSensitivityProvider()
    internal fun invokeFocusBase(): Boolean = onFocusBase()
    internal fun invokeTogglePause(): Boolean = onTogglePause()
    internal fun invokeOpenMessageHistory(): Boolean = onOpenMessageHistory()
    internal fun notifyOrderAttackCue() = onOrderAttackCue()
    internal fun nowMillis(): Long = clockMillis()
    internal fun liveScreenPointer(): Pair<Int, Int>? = liveScreenPointerProvider()
    internal fun notifyPartialShortFunds() = onPartialShortFunds()
    internal fun touchSettings(): UserSettings = touchSettingsProvider()
    internal fun currentKeyBindings(): KeyBindings = touchSettingsProvider().keyBindings
    internal fun notifyPlacementWarning(reason: String) = onPlacementWarning(reason)
    internal fun replaceTargetState(next: TargetSelectionState) { targetState = next }
    internal fun bumpModeRevision() { modeRevision++ }
    internal fun updateGlobalBuildPanelOpen(open: Boolean) { globalBuildPanelOpen = open }

    internal fun reconciledState(): TargetSelectionState {
        val current = session()
        val st = targetState
        when (st) {
            TargetSelectionState.Idle -> return st
            is TargetSelectionState.Construction -> {
                if (!active() || current !== st.session || !current.isOpen ||
                    current.selectionRevision != st.revision || current.selectedIds != st.members
                ) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.AttackTarget -> {
                if (!active() || current !== st.session || !current.isOpen || current.selectedIds.isEmpty()) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.AttackMove -> {
                if (!active() || current !== st.session || current.canAttackMove != true) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.Guard -> {
                if (!active() || current !== st.session || current.canGuard != true) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.FormationMove -> {
                if (!active() || current !== st.session || current.canFormationMove != true) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.FormationDeploy -> {
                if (!active() || current !== st.session || (!current.canCohortCommand && !current.canFormationMove) ||
                    current.selectionRevision != st.revision || current.selectedIds != st.members
                ) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.RallyWait -> {
                if (!active() || current !== st.session || (!current.canCohortCommand && !current.canFormationMove) ||
                    current.selectionRevision != st.revision || current.selectedIds != st.members
                ) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.Patrol -> {
                if (!active() || current !== st.session || !current.isOpen) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.Maintenance -> {
                val validCap = if (st.repair) current?.canRepair == true else (current?.canMaintain == true || current?.hasMaintainerInSelection() == true)
                if (!active() || current !== st.session || !current.isOpen || !validCap ||
                    current.selectedId != st.worker || current.selectionRevision != st.revision
                ) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.GroundAction -> {
                val validGround = active() && current === st.session && current.isOpen &&
                    current.selectionRevision == st.revision && current.selectedIds == st.members && (
                        if (st.name == "transport-unload-target") current.canTargetUnload()
                        else current.actionMenu.unitActions.any { it.name == st.name && it.available && it.attachmentContext == st.attachment }
                    )
                if (!validGround) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.SandboxPickMode -> {
                if (!active() || editing() || current !== st.session || !st.session.canDeploy) {
                    exitCurrentTargetState()
                } else if (st.receipt?.status == SandboxCommandStatus.APPLIED && (st.mode as? SandboxPick.Spawn)?.repeat != true) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.GlobalBlueprintPlacement -> {
                if (!active() || current !== st.session || !current.isOpen) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.BlueprintCopyArea -> {
                if (!active() || current !== st.session || !current.isOpen) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.BlueprintStampPaste -> {
                if (!active() || current !== st.session || !current.isOpen || st.template.entries.isEmpty()) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.BlueprintRebuild -> {
                if (!active() || current !== st.session || !current.isOpen) {
                    exitCurrentTargetState()
                }
            }
            is TargetSelectionState.BlueprintCancelArea -> {
                if (!active() || current !== st.session || !current.isOpen) {
                    exitCurrentTargetState()
                }
            }
        }
        if (globalBuildPanelOpen && (!active() || current == null || !current.isOpen || !current.hasAliveBuilder)) {
            globalBuildPanelOpen = false
            modeRevision++
        }
        return targetState
    }

    internal fun exitCurrentTargetState() {
        val prev = targetState
        if (prev === TargetSelectionState.Idle) {
            cancelGesture()
            return
        }
        targetState = TargetSelectionState.Idle
        touchPlacement.reset()
        modeRevision++
        cancelGesture()
        when (prev) {
            TargetSelectionState.Idle -> Unit
            is TargetSelectionState.Construction -> evidence.record("construction-mode") { mapOf("active" to false) }
            is TargetSelectionState.AttackTarget -> evidence.record("attack-target-mode") { mapOf("active" to false) }
            is TargetSelectionState.AttackMove -> evidence.record("attack-move-mode") { mapOf("active" to false) }
            is TargetSelectionState.Guard -> evidence.record("guard-mode") { mapOf("active" to false) }
            is TargetSelectionState.FormationMove -> evidence.record("formation-move-mode") { mapOf("active" to false) }
            is TargetSelectionState.FormationDeploy -> evidence.record("formation-deploy-mode") { mapOf("active" to false) }
            is TargetSelectionState.RallyWait -> evidence.record("rally-wait-mode") { mapOf("active" to false) }
            is TargetSelectionState.Patrol -> evidence.record("patrol-mode") { mapOf("active" to false, "pointCount" to prev.pointCount) }
            is TargetSelectionState.Maintenance -> evidence.record(if (prev.repair) "repair-mode" else "reclaim-mode") { mapOf("active" to false) }
            is TargetSelectionState.GroundAction -> evidence.record("ground-action-mode") { mapOf("active" to false, "actionName" to prev.name) }
            is TargetSelectionState.SandboxPickMode -> evidence.record("sandbox-pick-mode") { mapOf("active" to false, "operation" to prev.mode.action) }
            is TargetSelectionState.GlobalBlueprintPlacement,
            is TargetSelectionState.BlueprintCopyArea,
            is TargetSelectionState.BlueprintStampPaste,
            is TargetSelectionState.BlueprintRebuild,
            is TargetSelectionState.BlueprintCancelArea,
            -> Unit
        }
    }

    internal fun enterTargetState(next: TargetSelectionState) {
        if (targetState !== TargetSelectionState.Idle) {
            exitCurrentTargetState()
        } else {
            cancelGesture()
        }
        targetState = next
        if (isTouchControls && isTouchPlacementState(next)) {
            val supportsLine = next is TargetSelectionState.Construction || next is TargetSelectionState.GlobalBlueprintPlacement
            touchPlacement.enterModeAtViewportCenter(projection(), supportsLine = supportsLine)
        } else {
            touchPlacement.reset()
        }
        modeRevision++
    }

    val isTouchPlacementMode: Boolean
        get() = isTouchControls && isTouchPlacementState(reconciledState())

    val isTouchAreaCancelBarMode: Boolean
        get() = isTouchControls && when (reconciledState()) {
            is TargetSelectionState.BlueprintCopyArea,
            is TargetSelectionState.BlueprintRebuild,
            is TargetSelectionState.BlueprintCancelArea,
            is TargetSelectionState.SandboxPickMode,
            -> true
            else -> false
        }

    val showTouchPlacementBar: Boolean
        get() = isTouchPlacementMode || isTouchAreaCancelBarMode || isTouchFormationDeployMode || isTouchRallyWaitMode

    val isTouchFormationDeployMode: Boolean
        get() = isTouchControls && reconciledState() is TargetSelectionState.FormationDeploy

    val isTouchRallyWaitMode: Boolean
        get() = isTouchControls && reconciledState() is TargetSelectionState.RallyWait

    val touchPlacementSupportsConfirm: Boolean
        get() = isTouchPlacementMode || isTouchFormationDeployMode

    val touchPlacementSupportsContinue: Boolean
        get() = when (reconciledState()) {
            is TargetSelectionState.Construction,
            is TargetSelectionState.GlobalBlueprintPlacement,
            is TargetSelectionState.BlueprintStampPaste,
            -> isTouchControls
            else -> false
        }

    val touchPlacementSupportsLine: Boolean
        get() = when (reconciledState()) {
            is TargetSelectionState.Construction,
            is TargetSelectionState.GlobalBlueprintPlacement,
            -> isTouchControls
            else -> false
        }

    val touchPlacementLineModeActive: Boolean
        get() = touchPlacementSupportsLine && touchPlacement.lineModeActive

    val touchPlacementCanClearRally: Boolean
        get() {
            if (!isTouchControls) return false
            val st = reconciledState() as? TargetSelectionState.GroundAction ?: return false
            if (st.name != "setRally") return false
            return st.session.actionMenu.unitActions.any { it.name == "setRally" && it.hasExistingRally }
        }

    val touchLinePlacementPreview: TouchLinePlacementPreview?
        get() {
            if (!isTouchControls || !touchPlacement.hasActiveLineSegment) return null
            return when (val st = reconciledState()) {
                is TargetSelectionState.Construction -> touchPlacement.computeLinePreview(st.session, st.typeId, isBlueprint = false)
                is TargetSelectionState.GlobalBlueprintPlacement -> {
                    val effType = if (st.forceBaseTier) st.session.resolveBaseTierTypeId(st.desiredTypeId) else st.desiredTypeId
                    touchPlacement.computeLinePreview(st.session, effType, isBlueprint = true)
                }
                else -> null
            }
        }

    val touchPlacementConfirmValid: Boolean
        get() {
            if (!isTouchControls) return false
            val line = touchLinePlacementPreview
            if (line != null) return line.validCount > 0
            return when (val st = reconciledState()) {
                is TargetSelectionState.Construction -> constructionPreview?.state == PlacementState.CLEAR
                is TargetSelectionState.GlobalBlueprintPlacement -> constructionPreview?.let { it.state != PlacementState.BLOCKED } == true
                is TargetSelectionState.BlueprintStampPaste -> (blueprintStampPreview?.validCount ?: 0) > 0
                is TargetSelectionState.GroundAction -> groundActionPreview?.valid == true
                is TargetSelectionState.FormationDeploy -> st.preview?.assignments?.any { it.reachable } == true
                else -> false
            }
        }

    val hasActiveTargetState: Boolean get() = reconciledState() !== TargetSelectionState.Idle
    val constructionTypeId: String? get() = (reconciledState() as? TargetSelectionState.Construction)?.typeId
    val groundActionName: String? get() = (reconciledState() as? TargetSelectionState.GroundAction)?.name
    val reclaimMode: Boolean get() = (reconciledState() as? TargetSelectionState.Maintenance)?.repair == false
    val repairMode: Boolean get() = (reconciledState() as? TargetSelectionState.Maintenance)?.repair == true
    val patrolMode: Boolean get() = reconciledState() is TargetSelectionState.Patrol
    val patrolPointCount: Int get() = (reconciledState() as? TargetSelectionState.Patrol)?.pointCount ?: 0
    val attackMoveMode: Boolean get() = reconciledState() is TargetSelectionState.AttackMove
    val attackTargetMode: Boolean get() = reconciledState() is TargetSelectionState.AttackTarget
    val guardMode: Boolean get() = reconciledState() is TargetSelectionState.Guard
    val formationMoveMode: Boolean get() = reconciledState() is TargetSelectionState.FormationMove
    val formationDeployMode: Boolean get() = reconciledState() is TargetSelectionState.FormationDeploy
    val formationDeployState: TargetSelectionState.FormationDeploy? get() = reconciledState() as? TargetSelectionState.FormationDeploy
    val rallyWaitMode: Boolean get() = reconciledState() is TargetSelectionState.RallyWait
    val rallyWaitState: TargetSelectionState.RallyWait? get() = reconciledState() as? TargetSelectionState.RallyWait
    internal val guardMoveModeForSync: Boolean get() = (targetState as? TargetSelectionState.Guard) != null
    internal val formationMoveModeForSync: Boolean get() = (targetState as? TargetSelectionState.FormationMove) != null
    internal val sandboxPick: SandboxPick? get() = (reconciledState() as? TargetSelectionState.SandboxPickMode)?.mode

    internal val sandboxPickFeedback: String?
        get() = (reconciledState() as? TargetSelectionState.SandboxPickMode)?.let { owner ->
            owner.receipt?.takeIf { it.sequence == owner.session.lastSandboxReceipt?.sequence }
                ?.let { owner.session.sandboxCommandFeedback }
        }

    internal val sandboxPickPreview: SandboxPickPreview?
        get() {
            val owner = reconciledState() as? TargetSelectionState.SandboxPickMode ?: return null
            val ui = pointerPosition ?: return null
            val world = projection()?.toWorld(ui.x, ui.y) ?: return null
            return SandboxPickPreview(ui, sandboxTarget(owner, world), owner.mode)
        }

    val groundActionPreview: GroundActionPreview?
        get() {
            val name = groundActionName ?: return null
            val world = if (isTouchControls) {
                touchPlacement.stagedWorld ?: pointerPosition?.let { ui ->
                    projection()?.let { map -> if (name == "blink") map.groundPoint(ui.x, ui.y) else map.toWorld(ui.x, ui.y) }
                }
            } else {
                val ui = pointerPosition ?: return null
                val map = projection() ?: return null
                if (name == "blink") map.groundPoint(ui.x, ui.y) else map.toWorld(ui.x, ui.y)
            } ?: return null
            return session()?.previewGroundAction(name, world)
        }

    val constructionPreview: ConstructionPreview?
        get() {
            val st = reconciledState()
            val world = if (isTouchControls && (st is TargetSelectionState.Construction || st is TargetSelectionState.GlobalBlueprintPlacement)) {
                touchPlacement.stagedWorld ?: pointerPosition?.let { ui -> projection()?.toWorld(ui.x, ui.y) }
            } else {
                val ui = pointerPosition ?: return null
                projection()?.toWorld(ui.x, ui.y)
            } ?: return null
            return when (st) {
                is TargetSelectionState.Construction -> st.session.previewConstruction(st.typeId, world)
                is TargetSelectionState.GlobalBlueprintPlacement -> {
                    val effType = if (st.forceBaseTier) st.session.resolveBaseTierTypeId(st.desiredTypeId) else st.desiredTypeId
                    st.session.previewBlueprint(effType, world)
                }
                else -> null
            }
        }

    val globalBlueprintDesiredTypeId: String?
        get() = (reconciledState() as? TargetSelectionState.GlobalBlueprintPlacement)?.desiredTypeId

    val globalBlueprintEffectiveTypeId: String?
        get() {
            val st = reconciledState() as? TargetSelectionState.GlobalBlueprintPlacement ?: return null
            return if (st.forceBaseTier) st.session.resolveBaseTierTypeId(st.desiredTypeId) else st.desiredTypeId
        }

    val blueprintCopyMode: Boolean get() = reconciledState() is TargetSelectionState.BlueprintCopyArea
    val blueprintStampMode: Boolean get() = reconciledState() is TargetSelectionState.BlueprintStampPaste
    val blueprintRebuildMode: Boolean get() = reconciledState() is TargetSelectionState.BlueprintRebuild
    val blueprintCancelAreaMode: Boolean get() = reconciledState() is TargetSelectionState.BlueprintCancelArea

    val blueprintForceBaseTier: Boolean
        get() = when (val st = reconciledState()) {
            is TargetSelectionState.GlobalBlueprintPlacement -> st.forceBaseTier
            is TargetSelectionState.BlueprintCopyArea -> st.forceBaseTier
            is TargetSelectionState.BlueprintStampPaste -> st.forceBaseTier
            is TargetSelectionState.BlueprintRebuild -> st.forceBaseTier
            else -> false
        }

    val blueprintStampPreview: BlueprintStampPreview?
        get() {
            val st = reconciledState() as? TargetSelectionState.BlueprintStampPaste ?: return null
            val world = if (isTouchControls) {
                touchPlacement.stagedWorld ?: pointerPosition?.let { ui -> projection()?.toWorld(ui.x, ui.y) }
            } else {
                val ui = pointerPosition ?: return null
                projection()?.toWorld(ui.x, ui.y)
            } ?: return null
            return st.session.previewBlueprintStamp(st.template, world, st.forceBaseTier)
        }

    val blueprintDragBoxKind: BlueprintDragBoxKind?
        get() = when {
            altRightPress?.dragged == true -> BlueprintDragBoxKind.CANCEL_AREA
            blueprintAreaPress?.dragged == true -> blueprintAreaPress?.kind
            else -> null
        }

    val blueprintDragBox: Pair<Position, Position>?
        get() = when {
            altRightPress?.dragged == true -> altRightPress?.let { it.worldStart to it.worldCurrent }
            blueprintAreaPress?.dragged == true -> blueprintAreaPress?.let { it.worldStart to it.worldCurrent }
            else -> null
        }

    val box: Pair<Position, Position>?
        get() = touchGestures.activeSelectionBox()
            ?: gesture?.box.takeIf { sandboxPress == null && tacticalPress == null && blueprintAreaPress == null && altRightPress == null }

    internal val touchLongPressRing: TouchLongPressRingOverlay?
        get() = if (isTouchControls) touchGestures.longPressRingOverlay() else null

    /** Advances touch long-press timers and auto-resets locked queue modifier on selection changes. */
    fun tickTouchGestures(deltaSeconds: Float) {
        if (!isTouchControls) return
        val current = session()
        if (current != null && current.isOpen) {
            reconcileTouchQueueOnSelectionChange(current)
            val map = projection()
            val minWorldRadius = if (map != null) {
                TouchBattlefieldGestureController.TOUCH_TAP_SLOP_REF / map.scale.coerceAtLeast(1e-4)
            } else {
                0.0
            }
            if (touchGestures.tick(deltaSeconds) { world -> current.touchLongPressInspect(world, minWorldRadius) }) {
                onAudioCue(ClientUiSoundCue.UI_CLICK)
                reconcileTouchQueueOnSelectionChange(current)
                changed()
            }
        } else {
            touchGestures.onSelectionChanged(hasControllableSelection = false)
        }
    }

    internal fun reconcileTouchQueueOnSelectionChange(current: SandboxSession?) {
        if (current == null || !current.isOpen) {
            lastTouchQueueSelectionRev = -1L
            touchGestures.onSelectionChanged(hasControllableSelection = false)
            return
        }
        val rev = current.selectionRevision
        val controllable = current.hasControllableSelection()
        if (!controllable) {
            lastTouchQueueSelectionRev = rev
            touchGestures.onSelectionChanged(hasControllableSelection = false)
        } else if (lastTouchQueueSelectionRev != -1L && rev != lastTouchQueueSelectionRev) {
            lastTouchQueueSelectionRev = rev
            touchGestures.onSelectionChanged(hasControllableSelection = true)
        } else {
            lastTouchQueueSelectionRev = rev
        }
    }

    internal fun beginSandboxPick(mode: SandboxPick): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.canDeploy) return false
        cancel()
        enterTargetState(TargetSelectionState.SandboxPickMode(current, mode))
        evidence.record("sandbox-pick-mode") {
            mapOf("active" to true, "operation" to mode.action, "repeat" to ((mode as? SandboxPick.Spawn)?.repeat == true))
        }
        changed()
        return true
    }

    internal fun cancelSandboxPick(): Boolean {
        if (reconciledState() !is TargetSelectionState.SandboxPickMode) return false
        exitCurrentTargetState()
        changed()
        return true
    }

    internal fun control() = pressed(Input.Keys.CONTROL_LEFT) || pressed(Input.Keys.CONTROL_RIGHT) ||
        Input.Keys.CONTROL_LEFT in heldModifiers || Input.Keys.CONTROL_RIGHT in heldModifiers

    internal fun shift() = pressed(Input.Keys.SHIFT_LEFT) || pressed(Input.Keys.SHIFT_RIGHT) ||
        Input.Keys.SHIFT_LEFT in heldModifiers || Input.Keys.SHIFT_RIGHT in heldModifiers ||
        (isTouchControls && touchGestures.queueActive)

    internal fun alt() = pressed(Input.Keys.ALT_LEFT) || pressed(Input.Keys.ALT_RIGHT) ||
        Input.Keys.ALT_LEFT in heldModifiers || Input.Keys.ALT_RIGHT in heldModifiers

    /** True when the currently active target mode accepts a direct world coordinate tap on the minimap. */
    val hasMinimapTargetAction: Boolean get() = minimapBridge.hasMinimapTargetAction

    /** Dispatches the active target-mode order directly to [worldTarget] tapped on the minimap. */
    fun dispatchMinimapTargetTap(worldTarget: Position): Boolean = minimapBridge.dispatchMinimapTargetTap(worldTarget)

    /** Dispatches a normal-state stationary long-press order on the minimap. */
    fun dispatchMinimapLongPressOrder(worldTarget: Position): Boolean = minimapBridge.dispatchMinimapLongPressOrder(worldTarget)

    /** True when the current selection can receive a minimap long-press move or set-rally order. */
    fun canDispatchMinimapLongPressOrder(): Boolean = minimapBridge.canDispatchMinimapLongPressOrder()

    /** Right-click pathfinding on the HUD minimap. */
    fun dispatchMinimapRightClick(worldTarget: Position): Boolean = minimapBridge.dispatchMinimapRightClick(worldTarget)

    override fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean =
        pointerRouter.touchDown(screenX, screenY, pointer, button)

    override fun touchDragged(screenX: Int, screenY: Int, pointer: Int): Boolean =
        pointerRouter.touchDragged(screenX, screenY, pointer)

    override fun touchUp(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean =
        releaseHandler.touchUp(screenX, screenY, pointer, button)

    override fun mouseMoved(screenX: Int, screenY: Int): Boolean =
        pointerRouter.mouseMoved(screenX, screenY)

    /** Refreshes active selection drag box after smooth zoom or keyboard/edge pan updates the projection. */
    fun refreshDragOverlayAfterCameraChange() = pointerRouter.refreshDragOverlayAfterCameraChange()

    /** Routes scroll events originating over the minimap into main battlefield center-anchored zoom. */
    fun scrollMainBattlefieldCenter(amountY: Float): Boolean = pointerRouter.scrollMainBattlefieldCenter(amountY)

    override fun scrolled(amountX: Float, amountY: Float): Boolean = pointerRouter.scrolled(amountX, amountY)

    override fun keyDown(keycode: Int): Boolean {
        if (active() && !editing() && !isTouchControls && !control() && !alt() && !shift() &&
            reconciledState() === TargetSelectionState.Idle && session()?.let { campaign.key(it, keycode) } == true
        ) return true
        return keyAndTouchPlacement.keyDown(keycode)
    }

    override fun keyUp(keycode: Int): Boolean = keyAndTouchPlacement.keyUp(keycode)

    fun beginAttackTarget(): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || current.selectedIds.isEmpty()) return false
        enterTargetState(TargetSelectionState.AttackTarget(current, current.selectionRevision, current.selectedIds.toSet()))
        evidence.record("attack-target-mode") { mapOf("active" to true) }
        changed()
        return true
    }

    fun beginAttackMove(): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.canAttackMove) return false
        enterTargetState(TargetSelectionState.AttackMove(current, current.selectionRevision, current.selectedIds.toSet()))
        evidence.record("attack-move-mode") { mapOf("active" to true) }
        changed()
        return true
    }

    fun beginGuard(): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.canGuard) return false
        enterTargetState(TargetSelectionState.Guard(current, current.selectionRevision, current.selectedIds.toSet()))
        evidence.record("guard-mode") { mapOf("active" to true) }
        changed()
        return true
    }

    fun beginFormationMove(): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.canFormationMove) return false
        enterTargetState(TargetSelectionState.FormationMove(current, current.selectionRevision, current.selectedIds.toSet()))
        evidence.record("formation-move-mode") { mapOf("active" to true) }
        changed()
        return true
    }

    fun beginPatrol(): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.canPatrol) return false
        enterTargetState(TargetSelectionState.Patrol(current, current.selectionRevision, current.selectedIds.toSet(), pointCount = 0))
        evidence.record("patrol-mode") { mapOf("active" to true, "pointCount" to 0) }
        changed()
        return true
    }

    fun beginConstruction(typeId: String): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || current.constructionActions.none { it.typeId == typeId }) return false
        enterTargetState(TargetSelectionState.Construction(current, current.selectionRevision, current.selectedIds.toSet(), typeId))
        evidence.record("construction-mode") {
            mapOf(
                "active" to true, "typeId" to typeId,
                "members" to current.selectedIds.sorted(), "selectionRevision" to current.selectionRevision,
                "selectionAtPress" to current.selectedIds.sorted(),
            )
        }
        changed()
        return true
    }

    fun beginReclaim(): Boolean = beginMaintenance(false)
    fun beginRepair(): Boolean = beginMaintenance(true)

    private fun beginMaintenance(repair: Boolean): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.isOpen ||
            (if (repair) !current.canRepair else (!current.canMaintain && !current.hasMaintainerInSelection()))
        ) {
            return false
        }
        enterTargetState(TargetSelectionState.Maintenance(current, checkNotNull(current.selectedId), current.selectionRevision, repair))
        evidence.record(if (repair) "repair-mode" else "reclaim-mode") { mapOf("active" to true) }
        changed()
        return true
    }

    fun beginGroundAction(name: String): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.isOpen) return false
        val attachmentContext: Pair<String, String>? = if (name == "transport-unload-target") {
            if (!current.canTargetUnload()) return false
            null
        } else {
            val action = current.actionMenu.unitActions.singleOrNull {
                it.name == name && it.available && it.groundTargeted
            } ?: return false
            action.attachmentContext
        }
        cancel()
        enterTargetState(TargetSelectionState.GroundAction(current, current.selectionRevision, current.selectedIds.toSet(), name, attachmentContext))
        evidence.record("ground-action-mode") { mapOf("active" to true, "actionName" to name) }
        changed()
        return true
    }

    /** Confirms the active two-stage touch placement preview (single ghost, line row, stamp, or ground skill). */
    fun confirmTouchPlacement(keepMode: Boolean): Boolean = keyAndTouchPlacement.confirmTouchPlacement(keepMode)

    fun cancelTouchPlacement(): Boolean = keyAndTouchPlacement.cancelTouchPlacement()

    fun toggleTouchLinePlacement(): Boolean = keyAndTouchPlacement.toggleTouchLinePlacement()

    fun clearTouchRally(): Boolean = keyAndTouchPlacement.clearTouchRally()

    fun cancelAttackMove() {
        if (!attackMoveMode) return
        exitCurrentTargetState()
        changed()
    }

    fun cancelGuard() {
        if (!guardMode) return
        exitCurrentTargetState()
        changed()
    }

    fun cancelFormationMove() {
        if (!formationMoveMode) return
        exitCurrentTargetState()
        changed()
    }

    fun cancelPatrol() {
        if (!patrolMode) return
        exitCurrentTargetState()
        changed()
    }

    fun cancelAttackTarget() {
        if (!attackTargetMode) return
        exitCurrentTargetState()
        changed()
    }

    /** Toggles the explicit `B` global build panel (only available when local player has alive builders). */
    fun toggleGlobalBuildPanel(): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.isOpen) return false
        if (globalBuildPanelOpen) {
            globalBuildPanelOpen = false
            modeRevision++
            onAudioCue(ClientUiSoundCue.UI_MODAL_CLOSE)
            changed()
            return true
        }
        if (!current.hasAliveBuilder) return false
        if (reconciledState() !== TargetSelectionState.Idle) exitCurrentTargetState()
        globalBuildPanelOpen = true
        modeRevision++
        onAudioCue(ClientUiSoundCue.UI_MODAL_OPEN)
        changed()
        return true
    }

    fun closeGlobalBuildPanel(): Boolean {
        if (!globalBuildPanelOpen) return false
        globalBuildPanelOpen = false
        modeRevision++
        changed()
        return true
    }

    fun beginGlobalBlueprintPlacement(desiredTypeId: String, forceBaseTier: Boolean = false): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.isOpen) return false
        if (!current.isBlueprintPlaceableType(desiredTypeId)) return false
        enterTargetState(TargetSelectionState.GlobalBlueprintPlacement(current, desiredTypeId, forceBaseTier))
        onAudioCue(ClientUiSoundCue.UI_CLICK)
        changed()
        return true
    }

    /** Single-building pipette (`Q` / `Shift+Q` or HUD copy button). */
    fun beginPipette(forceBaseTier: Boolean = false, explicitTypeId: String? = null): Boolean =
        keyAndTouchPlacement.beginPipette(forceBaseTier, explicitTypeId)

    fun beginBlueprintCopyArea(forceBaseTier: Boolean = false): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.isOpen) return false
        enterTargetState(TargetSelectionState.BlueprintCopyArea(current, forceBaseTier))
        onAudioCue(ClientUiSoundCue.UI_CLICK)
        changed()
        return true
    }

    fun beginBlueprintRebuild(forceBaseTier: Boolean = false): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.isOpen) return false
        enterTargetState(TargetSelectionState.BlueprintRebuild(current, forceBaseTier))
        onAudioCue(ClientUiSoundCue.UI_CLICK)
        changed()
        return true
    }

    /** Rebuilds all eligible destroyed own building records currently visible inside the battlefield viewport (`Shift+R`). */
    fun rebuildVisibleViewportRuins(forceBaseTier: Boolean = false): Boolean =
        keyAndTouchPlacement.rebuildVisibleViewportRuins(forceBaseTier)

    fun beginBlueprintCancelArea(): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.isOpen) return false
        enterTargetState(TargetSelectionState.BlueprintCancelArea(current))
        onAudioCue(ClientUiSoundCue.UI_CLICK)
        changed()
        return true
    }

    /** Toggles `forceBaseTier` (upgraded target <-> T1 base) while in any blueprint planning mode (`Tab`). */
    fun toggleBlueprintForceBaseTier(): Boolean {
        val next = when (val st = reconciledState()) {
            is TargetSelectionState.GlobalBlueprintPlacement -> st.copy(forceBaseTier = !st.forceBaseTier)
            is TargetSelectionState.BlueprintCopyArea -> st.copy(forceBaseTier = !st.forceBaseTier)
            is TargetSelectionState.BlueprintStampPaste -> st.copy(forceBaseTier = !st.forceBaseTier)
            is TargetSelectionState.BlueprintRebuild -> st.copy(forceBaseTier = !st.forceBaseTier)
            else -> return false
        }
        targetState = next
        modeRevision++
        changed()
        return true
    }

    fun group(index: Int) = keyAndTouchPlacement.group(index)

    internal fun recordCamera(reason: String) {
        val map = projection() ?: return
        evidence.record("camera") { mapOf("reason" to reason, "center" to map.camera.center.fields(), "zoom" to map.camera.zoom) }
    }

    override fun touchCancelled(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        touchGestures.clearAll()
        touchPlacement.cancelActivePointerOnly()
        touchOwnership.clearAll()
        cancelGesture()
        changed()
        return false
    }

    fun cancelTouchOwnership() {
        touchGestures.clearAll()
        touchPlacement.cancelActivePointerOnly()
        touchOwnership.clearAll()
        cancelGesture()
    }

    internal fun cancelGesture() {
        campaign.cancel()
        touchGestures.cancelBattlefieldGesturesOnly()
        touchPlacement.cancelActivePointerOnly()
        gesture?.cancel()
        gesture = null
        patrolPress = null
        tacticalPress = null
        commandPress = null
        constructionPress = null
        reclaimPress = null
        groundActionPress = null
        sandboxPress = null
        blueprintAreaPress = null
        altRightPress = null
        globalBlueprintPress = null
        stampPastePress = null
        formationDeployPress = null
        rallyWaitPress = null
        ownerButton = null
        ownerPointer = null
        pointerPosition = null
        selectShiftAtPress = false
        selectControlAtPress = false
    }

    fun cancel() {
        touchGestures.clearAll()
        touchPlacement.reset()
        touchOwnership.clearAll()
        exitCurrentTargetState()
        if (globalBuildPanelOpen) {
            globalBuildPanelOpen = false
            modeRevision++
        }
        heldActionKeys.clear()
        heldModifiers.clear()
    }

    companion object {
        const val DOUBLE_CLICK_WINDOW_MS: Long = 380L
        const val DOUBLE_CLICK_SLOP_PX: Int = 16
        const val BLUEPRINT_DRAG_THRESHOLD_UI: Double = 6.0
    }
}
