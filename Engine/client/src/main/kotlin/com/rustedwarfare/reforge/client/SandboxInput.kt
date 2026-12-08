package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.BlueprintPlacementRequest
import com.rustedwarfare.reforge.core.sim.BlueprintRecruitmentScope
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandReceipt
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import kotlin.math.abs
import kotlin.math.hypot

/** Visual category for active battlefield planning drag rectangles (`ENG-P024-008`). */
enum class BlueprintDragBoxKind {
    COPY_AREA,
    REBUILD_AREA,
    CANCEL_AREA,
}

/**
 * Single explicit target-selection state machine for battlefield pointer interaction (`ENG-P018-007`).
 *
 * Replaces the legacy 5+ scattered boolean/owner fields so every targeting mode shares deterministic
 * ownership validation, `Esc` / right-click exit semantics, and `modeRevision` invalidation.
 * Note: In [Construction], right-click exits ONLY the placement targeting mode while preserving any
 * `Shift`-queued `BuildAction` tasks already submitted to builders.
 */
internal sealed interface TargetSelectionState {
    data object Idle : TargetSelectionState
    data class Construction(
        val session: SandboxSession,
        val revision: Long,
        val members: Set<String>,
        val typeId: String,
    ) : TargetSelectionState

    data class AttackTarget(
        val session: SandboxSession,
        val revision: Long,
        val members: Set<String>,
    ) : TargetSelectionState

    data class AttackMove(
        val session: SandboxSession,
        val revision: Long,
        val members: Set<String>,
    ) : TargetSelectionState

    data class Guard(
        val session: SandboxSession,
        val revision: Long,
        val members: Set<String>,
    ) : TargetSelectionState

    data class FormationMove(
        val session: SandboxSession,
        val revision: Long,
        val members: Set<String>,
    ) : TargetSelectionState

    data class Patrol(
        val session: SandboxSession,
        val revision: Long,
        val members: Set<String>,
        val pointCount: Int = 0,
    ) : TargetSelectionState

    data class Maintenance(
        val session: SandboxSession,
        val worker: String,
        val revision: Long,
        val repair: Boolean,
    ) : TargetSelectionState

    data class GroundAction(
        val session: SandboxSession,
        val revision: Long,
        val members: Set<String>,
        val name: String,
        val attachment: Pair<String, String>?,
    ) : TargetSelectionState

    class SandboxPickMode(
        val session: SandboxSession,
        val mode: SandboxPick,
    ) : TargetSelectionState {
        var submitted: SandboxCommandReceipt? = null
        val receipt: SandboxCommandReceipt?
            get() = submitted?.let { session.sandboxReceipt(it.sequence) ?: it }
    }

    /** Global single-building blueprint placement (`B` panel or `Q` pipette, `ENG-P024-008`). */
    data class GlobalBlueprintPlacement(
        val session: SandboxSession,
        val desiredTypeId: String,
        val forceBaseTier: Boolean = false,
    ) : TargetSelectionState

    /** Area-copy selection step (`C`, `ENG-P024-008`). */
    data class BlueprintCopyArea(
        val session: SandboxSession,
        val forceBaseTier: Boolean = false,
    ) : TargetSelectionState

    /** Composite blueprint stamp hover & paste step (`C` -> paste, `ENG-P024-008`). */
    data class BlueprintStampPaste(
        val session: SandboxSession,
        val template: BlueprintStampTemplate,
        val forceBaseTier: Boolean = false,
    ) : TargetSelectionState

    /** Destroyed-ruin highlight & click/box rebuild mode (`R`, `ENG-P024-008`). */
    data class BlueprintRebuild(
        val session: SandboxSession,
        val forceBaseTier: Boolean = false,
    ) : TargetSelectionState

    /** Click/drag blueprint cancellation tool (touch/button mirror of `Alt+Right-Drag`, `ENG-P024-008`). */
    data class BlueprintCancelArea(
        val session: SandboxSession,
    ) : TargetSelectionState
}

/** Screen adapter; Scene2D is the first processor in the actual multiplexer. */
class SandboxInput(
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
    private val touchControls: Boolean get() = touchControlsProvider()
    internal val touchGestures: TouchBattlefieldGestureController =
        TouchBattlefieldGestureController(touchOwnership, touchSettingsProvider, clockMillis)
    internal val touchPlacement: TouchPlacementController = TouchPlacementController(clockMillis)
    private var lastTouchQueueSelectionRev: Long = -1L
    private var lastTouchOwnTypeId: String? = null
    private var lastTouchOwnMillis: Long = -1L
    private var lastTouchOwnUi: Position? = null
    private var gesture: MapGesture? = null
    private var ownerButton: Int? = null
    private var ownerPointer: Int? = null
    private var pointerPosition: Position? = null

    internal var targetState: TargetSelectionState = TargetSelectionState.Idle
        private set

    var modeRevision: Long = 0L
        private set

    private data class PatrolPress(val members: Set<String>, val append: Boolean, val cohortEscort: Boolean = false)
    private var patrolPress: PatrolPress? = null

    private data class TacticalTargetPress(
        val session: SandboxSession,
        val revision: Long,
        val members: Set<String>,
        val modeRevision: Long,
        val append: Boolean,
        val cohortEscort: Boolean,
        val kind: TacticalPressKind,
        val wardIdAtPress: String?,
    )
    private enum class TacticalPressKind { ATTACK_MOVE, GUARD, ATTACK_TARGET, FORMATION_MOVE }
    private var tacticalPress: TacticalTargetPress? = null

    private data class CommandPress(
        val session: SandboxSession,
        val revision: Long,
        val members: Set<String>,
        val modeRevision: Long,
        val targetId: String?,
        val append: Boolean,
        val cohortEscort: Boolean = false,
    )
    private var commandPress: CommandPress? = null

    private data class ConstructionPress(val stateAtPress: TargetSelectionState.Construction, val append: Boolean)
    private var constructionPress: ConstructionPress? = null

    private var groundActionPress: TargetSelectionState.GroundAction? = null

    private data class ReclaimPress(val stateAtPress: TargetSelectionState.Maintenance, val targetId: String?, val append: Boolean)
    private var reclaimPress: ReclaimPress? = null

    private data class SandboxPress(val owner: TargetSelectionState.SandboxPickMode, val targetId: String?)
    private var sandboxPress: SandboxPress? = null

    private data class BlueprintAreaPress(
        val session: SandboxSession,
        val kind: BlueprintDragBoxKind,
        val uiStart: Position,
        val worldStart: Position,
        var uiCurrent: Position,
        var worldCurrent: Position,
        var dragged: Boolean = false,
    )
    private var blueprintAreaPress: BlueprintAreaPress? = null

    private data class AltRightPress(
        val session: SandboxSession,
        val stateAtPress: TargetSelectionState,
        val uiStart: Position,
        val worldStart: Position,
        var uiCurrent: Position,
        var worldCurrent: Position,
        var dragged: Boolean = false,
        val commandFallback: CommandPress?,
    )
    private var altRightPress: AltRightPress? = null

    private data class GlobalBlueprintPress(
        val stateAtPress: TargetSelectionState.GlobalBlueprintPlacement,
        val append: Boolean,
    )
    private var globalBlueprintPress: GlobalBlueprintPress? = null

    private data class StampPastePress(
        val stateAtPress: TargetSelectionState.BlueprintStampPaste,
        val append: Boolean,
    )
    private var stampPastePress: StampPastePress? = null

    /** Explicit toggle state for the `B` global build panel (strictly false by default for empty-HUD purity). */
    var globalBuildPanelOpen: Boolean = false
        private set

    private val heldActionKeys = mutableSetOf<Int>()
    private val heldModifiers = mutableSetOf<Int>()

    // Double-left-click same-type visible own unit tracking
    private var lastOwnClickTypeId: String? = null
    private var lastOwnClickMillis: Long = -1L
    private var lastOwnClickX: Int = 0
    private var lastOwnClickY: Int = 0
    private var selectShiftAtPress: Boolean = false
    private var selectControlAtPress: Boolean = false

    private fun reconciledState(): TargetSelectionState {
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

    private fun exitCurrentTargetState() {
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

    private fun enterTargetState(next: TargetSelectionState) {
        if (targetState !== TargetSelectionState.Idle) {
            exitCurrentTargetState()
        } else {
            cancelGesture()
        }
        targetState = next
        if (touchControls && isTouchPlacementState(next)) {
            val supportsLine = next is TargetSelectionState.Construction || next is TargetSelectionState.GlobalBlueprintPlacement
            touchPlacement.enterModeAtViewportCenter(projection(), supportsLine = supportsLine)
        } else {
            touchPlacement.reset()
        }
        modeRevision++
    }

    private fun isTouchPlacementState(st: TargetSelectionState): Boolean =
        st is TargetSelectionState.Construction ||
            st is TargetSelectionState.GlobalBlueprintPlacement ||
            st is TargetSelectionState.BlueprintStampPaste ||
            st is TargetSelectionState.GroundAction

    val isTouchPlacementMode: Boolean
        get() = touchControls && isTouchPlacementState(reconciledState())

    val isTouchAreaCancelBarMode: Boolean
        get() = touchControls && when (reconciledState()) {
            is TargetSelectionState.BlueprintCopyArea,
            is TargetSelectionState.BlueprintRebuild,
            is TargetSelectionState.BlueprintCancelArea,
            is TargetSelectionState.SandboxPickMode,
            -> true
            else -> false
        }

    val showTouchPlacementBar: Boolean
        get() = isTouchPlacementMode || isTouchAreaCancelBarMode

    val touchPlacementSupportsConfirm: Boolean
        get() = isTouchPlacementMode

    val touchPlacementSupportsContinue: Boolean
        get() = when (reconciledState()) {
            is TargetSelectionState.Construction,
            is TargetSelectionState.GlobalBlueprintPlacement,
            is TargetSelectionState.BlueprintStampPaste,
            -> touchControls
            else -> false
        }

    val touchPlacementSupportsLine: Boolean
        get() = when (reconciledState()) {
            is TargetSelectionState.Construction,
            is TargetSelectionState.GlobalBlueprintPlacement,
            -> touchControls
            else -> false
        }

    val touchPlacementLineModeActive: Boolean
        get() = touchPlacementSupportsLine && touchPlacement.lineModeActive

    val touchPlacementCanClearRally: Boolean
        get() {
            if (!touchControls) return false
            val st = reconciledState() as? TargetSelectionState.GroundAction ?: return false
            if (st.name != "setRally") return false
            return st.session.actionMenu.unitActions.any { it.name == "setRally" && it.hasExistingRally }
        }

    val touchLinePlacementPreview: TouchLinePlacementPreview?
        get() {
            if (!touchControls || !touchPlacement.hasActiveLineSegment) return null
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
            if (!touchControls) return false
            val line = touchLinePlacementPreview
            if (line != null) return line.validCount > 0
            return when (val st = reconciledState()) {
                is TargetSelectionState.Construction -> constructionPreview?.state == PlacementState.CLEAR
                is TargetSelectionState.GlobalBlueprintPlacement -> constructionPreview?.let { it.state != PlacementState.BLOCKED } == true
                is TargetSelectionState.BlueprintStampPaste -> (blueprintStampPreview?.validCount ?: 0) > 0
                is TargetSelectionState.GroundAction -> groundActionPreview?.valid == true
                else -> false
            }
        }

    val hasActiveTargetState: Boolean
        get() = reconciledState() !== TargetSelectionState.Idle

    val constructionTypeId: String?
        get() = (reconciledState() as? TargetSelectionState.Construction)?.typeId

    val groundActionName: String?
        get() = (reconciledState() as? TargetSelectionState.GroundAction)?.name

    val reclaimMode: Boolean
        get() = (reconciledState() as? TargetSelectionState.Maintenance)?.repair == false

    val repairMode: Boolean
        get() = (reconciledState() as? TargetSelectionState.Maintenance)?.repair == true

    val patrolMode: Boolean
        get() = reconciledState() is TargetSelectionState.Patrol

    val patrolPointCount: Int
        get() = (reconciledState() as? TargetSelectionState.Patrol)?.pointCount ?: 0

    val attackMoveMode: Boolean
        get() = reconciledState() is TargetSelectionState.AttackMove

    val attackTargetMode: Boolean
        get() = reconciledState() is TargetSelectionState.AttackTarget

    val guardMode: Boolean
        get() = reconciledState() is TargetSelectionState.Guard

    val formationMoveMode: Boolean
        get() = reconciledState() is TargetSelectionState.FormationMove

    internal val guardMoveModeForSync: Boolean
        get() = (targetState as? TargetSelectionState.Guard) != null

    internal val formationMoveModeForSync: Boolean
        get() = (targetState as? TargetSelectionState.FormationMove) != null

    internal val sandboxPick: SandboxPick?
        get() = (reconciledState() as? TargetSelectionState.SandboxPickMode)?.mode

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
            val world = if (touchControls) {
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
            val world = if (touchControls && (st is TargetSelectionState.Construction || st is TargetSelectionState.GlobalBlueprintPlacement)) {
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

    val blueprintCopyMode: Boolean
        get() = reconciledState() is TargetSelectionState.BlueprintCopyArea

    val blueprintStampMode: Boolean
        get() = reconciledState() is TargetSelectionState.BlueprintStampPaste

    val blueprintRebuildMode: Boolean
        get() = reconciledState() is TargetSelectionState.BlueprintRebuild

    val blueprintCancelAreaMode: Boolean
        get() = reconciledState() is TargetSelectionState.BlueprintCancelArea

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
            val world = if (touchControls) {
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
        get() = if (touchControls) touchGestures.longPressRingOverlay() else null

    /** Advances touch long-press timers and auto-resets locked `队列` modifier on selection changes. */
    fun tickTouchGestures(deltaSeconds: Float) {
        if (!touchControls) return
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

    private fun sandboxTarget(owner: TargetSelectionState.SandboxPickMode, point: Position): String? =
        if (owner.mode is SandboxPick.Spawn) null
        else owner.session.sandboxPickTargetAt(point, requiresHealth = owner.mode is SandboxPick.Health)

    private fun control() = pressed(Input.Keys.CONTROL_LEFT) || pressed(Input.Keys.CONTROL_RIGHT) ||
        Input.Keys.CONTROL_LEFT in heldModifiers || Input.Keys.CONTROL_RIGHT in heldModifiers
    internal fun shift() = pressed(Input.Keys.SHIFT_LEFT) || pressed(Input.Keys.SHIFT_RIGHT) ||
        Input.Keys.SHIFT_LEFT in heldModifiers || Input.Keys.SHIFT_RIGHT in heldModifiers ||
        (touchControls && touchGestures.queueActive)
    internal fun alt() = pressed(Input.Keys.ALT_LEFT) || pressed(Input.Keys.ALT_RIGHT) ||
        Input.Keys.ALT_LEFT in heldModifiers || Input.Keys.ALT_RIGHT in heldModifiers
    private fun mode() = when {
        shift() -> SelectionMode.ADD
        else -> SelectionMode.REPLACE
    }
    private fun canTargetAt(x: Int, y: Int) = insideViewport(x, y) && battlefieldAt(x, y)

    private fun maintenanceTargetAt(current: SandboxSession, repair: Boolean, world: Position): String? =
        if (repair) current.repairTargetAt(world) else current.reclaimTargetAt(world)

    private fun submitMaintenance(current: SandboxSession, repair: Boolean, target: String, append: Boolean) =
        if (repair) current.repair(target, append) else current.reclaim(target, append)

    /**
     * True when the currently active target mode accepts a direct world coordinate tap on the minimap
     * (`UI-P006-005` Spec §10.2: attack-move / formation-move / patrol / guard / ground actions such as setRally, launchNuke, unload).
     */
    val hasMinimapTargetAction: Boolean
        get() = when (reconciledState()) {
            is TargetSelectionState.AttackMove,
            is TargetSelectionState.FormationMove,
            is TargetSelectionState.Patrol,
            is TargetSelectionState.Guard,
            is TargetSelectionState.GroundAction,
            -> true
            else -> false
        }

    /**
     * Dispatches the active target-mode order directly to [worldTarget] tapped on the minimap (`UI-P006-005`).
     * Returns `true` if a target mode consumed the tap (regardless of whether the core accepted it), `false` if not in a minimap-targetable mode.
     */
    fun dispatchMinimapTargetTap(worldTarget: Position): Boolean {
        val current = session() ?: return false
        if (current.isAllAiSpectator || !active() || !current.isOpen) return false
        val st = reconciledState()
        val append = shift()
        return when (st) {
            is TargetSelectionState.AttackMove -> {
                val res = current.attackMove(worldTarget, append = append, cohortEscort = false, members = current.selectedIds)
                val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                if (accepted > 0) {
                    if (touchControls && touchGestures.queueActive) touchGestures.markQueueConsumed()
                    onAudioCue(ClientUiSoundCue.ORDER_ATTACK_ALT)
                    if (!append) exitCurrentTargetState()
                } else {
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                changed()
                true
            }
            is TargetSelectionState.FormationMove -> {
                val res = current.move(worldTarget, cohortEscort = true, append = append)
                val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                if (accepted > 0) {
                    if (touchControls && touchGestures.queueActive) touchGestures.markQueueConsumed()
                    onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                    exitCurrentTargetState()
                } else {
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                changed()
                true
            }
            is TargetSelectionState.Patrol -> {
                val res = current.patrol(worldTarget, append = st.pointCount > 0 || append, members = current.selectedIds, cohortEscort = false)
                if (res != null) {
                    if (touchControls && touchGestures.queueActive) touchGestures.markQueueConsumed()
                    targetState = st.copy(pointCount = st.pointCount + 1)
                    onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                } else {
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                changed()
                true
            }
            is TargetSelectionState.Guard -> {
                val res = current.guard(targetPosition = worldTarget, append = append, cohortEscort = false, members = current.selectedIds)
                val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                if (accepted > 0) {
                    if (touchControls && touchGestures.queueActive) touchGestures.markQueueConsumed()
                    onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                    if (!append) exitCurrentTargetState()
                } else {
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                changed()
                true
            }
            is TargetSelectionState.GroundAction -> {
                val res = if (st.name == "transport-unload-target") {
                    current.unloadAt(worldTarget, append = append)
                } else {
                    val preview = current.previewGroundAction(st.name, worldTarget)
                    if (preview == null || !preview.valid) {
                        val reason = preview?.rejection?.let { UiStrings.rejectionReason(it) } ?: UiStrings.get("blocked")
                        preview?.rejection?.let { current.groundTargetRejected(it) }
                        onPlacementWarning(reason)
                        onAudioCue(ClientUiSoundCue.UI_ERROR)
                        changed()
                        return true
                    }
                    current.unitAction(st.name, target = preview.position)
                }
                val accepted = res is ActionResult.Accepted
                if (accepted) {
                    onAudioCue(
                        when (st.name) {
                            "launchNuke" -> ClientUiSoundCue.ORDER_ATTACK
                            else -> ClientUiSoundCue.ORDER_MOVE
                        },
                    )
                    touchPlacement.reset()
                    exitCurrentTargetState()
                } else {
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                changed()
                true
            }
            else -> false
        }
    }

    /**
     * Normal-state `0.35s` stationary long-press on the minimap (`UI-P006-005` Spec §10.2):
     * issues cross-map Move (respecting the left `队列` modifier) or Set-Rally for pure rally-capable factories.
     */
    fun dispatchMinimapLongPressOrder(worldTarget: Position): Boolean {
        val current = session() ?: return false
        if (current.isAllAiSpectator || !active() || !current.isOpen) return false
        if (reconciledState() !== TargetSelectionState.Idle) return false
        if (current.selectedIds.isEmpty()) return false
        val unitsById = current.frame.unitsById
        val selectedOwn = current.selectedIds.mapNotNull { unitsById[it] }.filter { it.alive && it.ownerPlayerId == current.localPlayerId }
        if (selectedOwn.isEmpty()) return false
        val anyMobile = selectedOwn.any { !current.isBuilding(it.typeId) }
        if (!anyMobile) {
            if (!current.hasRallyCapableFactorySelected) return false
            val res = current.unitAction("setRally", target = worldTarget)
            val ok = res is ActionResult.Accepted
            onAudioCue(if (ok) ClientUiSoundCue.ORDER_MOVE else ClientUiSoundCue.UI_ERROR)
            changed()
            return ok
        }
        val append = shift()
        val res = current.move(worldTarget, cohortEscort = false, append = append)
        val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
        if (accepted > 0) {
            if (touchControls && touchGestures.queueActive) touchGestures.markQueueConsumed()
            onAudioCue(ClientUiSoundCue.ORDER_MOVE)
        } else {
            onAudioCue(ClientUiSoundCue.UI_ERROR)
        }
        changed()
        return accepted > 0
    }

    /** True when the current selection can receive a minimap long-press move or set-rally order. */
    fun canDispatchMinimapLongPressOrder(): Boolean {
        val current = session() ?: return false
        if (current.isAllAiSpectator || !active() || !current.isOpen) return false
        if (reconciledState() !== TargetSelectionState.Idle) return false
        if (current.selectedIds.isEmpty()) return false
        val unitsById = current.frame.unitsById
        val selectedOwn = current.selectedIds.mapNotNull { unitsById[it] }.filter { it.alive && it.ownerPlayerId == current.localPlayerId }
        if (selectedOwn.isEmpty()) return false
        return selectedOwn.any { !current.isBuilding(it.typeId) } || current.hasRallyCapableFactorySelected
    }

    /**
     * Right-click pathfinding on the HUD minimap (`ENG-P018-007`):
     * Dispatches move, Attack-Move, Patrol, or Guard to [worldTarget], honoring live `Shift` (`append`)
     * and `Alt` (`cohortEscort`) modifiers.
     */
    fun dispatchMinimapRightClick(worldTarget: Position): Boolean {
        val current = session() ?: return false
        if (current.isAllAiSpectator) return false
        if (!active() || !current.isOpen || current.selectedIds.isEmpty()) return false
        val append = shift()
        val escort = alt()
        val st = reconciledState()
        return when (st) {
            is TargetSelectionState.AttackMove -> {
                val res = current.attackMove(worldTarget, append = append, cohortEscort = escort, members = current.selectedIds)
                val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                if (accepted > 0) {
                    onAudioCue(ClientUiSoundCue.ORDER_ATTACK_ALT)
                    if (!append) exitCurrentTargetState()
                } else {
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                changed()
                accepted > 0
            }
            is TargetSelectionState.Patrol -> {
                val res = current.patrol(worldTarget, append = st.pointCount > 0 || append, members = current.selectedIds, cohortEscort = escort)
                if (res != null) {
                    targetState = st.copy(pointCount = st.pointCount + 1)
                    onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                    changed()
                    true
                } else {
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                    false
                }
            }
            is TargetSelectionState.Guard -> {
                val res = current.guard(targetPosition = worldTarget, append = append, cohortEscort = escort, members = current.selectedIds)
                val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                if (accepted > 0) {
                    onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                    if (!append) exitCurrentTargetState()
                } else {
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                changed()
                accepted > 0
            }
            is TargetSelectionState.FormationMove -> {
                val res = current.move(worldTarget, cohortEscort = true, append = append)
                val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                if (accepted > 0) {
                    if (touchControls && touchGestures.queueActive) touchGestures.markQueueConsumed()
                    onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                    exitCurrentTargetState()
                } else {
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                changed()
                accepted > 0
            }
            else -> {
                if (st !== TargetSelectionState.Idle) exitCurrentTargetState()
                val res = current.move(worldTarget, cohortEscort = escort, append = append)
                val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                if (accepted > 0) {
                    onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                } else {
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                changed()
                accepted > 0
            }
        }
    }

    override fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (pointer < 0 || (!touchControls && pointer != 0) || !insideViewport(screenX, screenY)) return false
        if (button == Input.Buttons.MIDDLE) {
            if (!cameraActive() || editing() || touchControls || ownerButton != null) return false
            val current = session() ?: return false
            val map = projection() ?: return false
            val ui = uiPoint(screenX, screenY) ?: return false
            val world = map.toWorld(ui.x, ui.y)
                ?: (if (map.overscrollFenceEnabled && map.groundPoint(ui.x, ui.y) != null) map.clippedWorld(ui.x, ui.y) else null)
                ?: return false
            pointerPosition = ui
            evidence.record("pointer") {
                mapOf(
                    "screenX" to screenX, "screenY" to screenY,
                    "uiX" to ui.x, "uiY" to ui.y, "world" to world.fields(), "button" to button,
                    "selectionRevision" to current.selectionRevision, "selectionAtPress" to current.selectedIds.sorted(),
                    "append" to shift(),
                    "mode" to "pan",
                    "typeId" to constructionTypeId,
                    "targetUnitId" to current.commandTargetAt(world),
                )
            }
            val started = MapGesture(map).takeIf { it.begin(ui.x, ui.y, MapButton.PAN, mode(), current.selectedIds) } ?: return false
            gesture = started
            ownerButton = button
            ownerPointer = pointer
            changed()
            return true
        }
        if (!active()) return false
        if (touchControls && button == Input.Buttons.LEFT) {
            when (touchOwnership.claimBattlefield(pointer, screenX, screenY)) {
                BattlefieldClaimResult.REJECTED_OWNED_BY_OTHER,
                BattlefieldClaimResult.IGNORED_EXTRA_FINGER -> return false
                BattlefieldClaimResult.DUAL_ENTERED -> {
                    val cur = session()
                    val mapNow = projection()
                    val curState = reconciledState()
                    cancelGesture()
                    if (cur != null && mapNow != null) {
                        val isClassicLineState = touchSettingsProvider().touchControlPreset == TouchControlPreset.CLASSIC &&
                            (curState is TargetSelectionState.Construction || curState is TargetSelectionState.GlobalBlueprintPlacement)
                        if (isClassicLineState) {
                            val pts = touchOwnership.activeBattlefieldPointers()
                            if (pts.size >= 2) {
                                val uiA = uiPoint(pts[0].screenX, pts[0].screenY)
                                val uiB = uiPoint(pts[1].screenX, pts[1].screenY)
                                if (uiA != null && uiB != null) {
                                    touchPlacement.beginClassicDualLine(pts[0].pointerId, uiA, pts[1].pointerId, uiB, mapNow)
                                }
                            }
                        } else if (curState === TargetSelectionState.Idle || touchSettingsProvider().touchControlPreset == TouchControlPreset.MODERN) {
                            touchPlacement.onDualGestureTakeover()
                            touchGestures.beginDual(mapNow, uiPoint, cur.selectedIds.toSet())
                        }
                    }
                    changed()
                    return true
                }
                BattlefieldClaimResult.SINGLE -> Unit
            }
        }
        val st = reconciledState()
        val isAltDown = alt()
        if (button == Input.Buttons.RIGHT && !isAltDown && st !== TargetSelectionState.Idle) {
            // Plain right-click exits ANY active target/placement/planning mode cleanly and closes the global build panel.
            // Never deletes blueprints; already Shift-queued tasks remain intact on builders!
            exitCurrentTargetState()
            if (globalBuildPanelOpen) {
                globalBuildPanelOpen = false
                modeRevision++
            }
            changed()
            return true
        }
        if (button == Input.Buttons.RIGHT && !isAltDown && globalBuildPanelOpen) {
            globalBuildPanelOpen = false
            modeRevision++
            changed()
            return true
        }
        if (ownerButton != null) {
            if (touchControls && button == Input.Buttons.LEFT) touchOwnership.releaseBattlefield(pointer)
            return false
        }
        val current = session() ?: run {
            if (touchControls && button == Input.Buttons.LEFT) touchOwnership.releaseBattlefield(pointer)
            return false
        }
        val map = projection() ?: run {
            if (touchControls && button == Input.Buttons.LEFT) touchOwnership.releaseBattlefield(pointer)
            return false
        }
        val ui = uiPoint(screenX, screenY) ?: run {
            if (touchControls && button == Input.Buttons.LEFT) touchOwnership.releaseBattlefield(pointer)
            return false
        }

        if (touchControls && button == Input.Buttons.LEFT && isTouchPlacementState(st)) {
            val allowUnclamped = st is TargetSelectionState.GroundAction && st.name == "blink"
            val supportsLine = st is TargetSelectionState.Construction || st is TargetSelectionState.GlobalBlueprintPlacement
            val ok = touchPlacement.onSingleDown(
                pointerId = pointer,
                ui = ui,
                map = map,
                supportsLine = supportsLine,
                allowUnclampedGround = allowUnclamped,
            )
            if (!ok) {
                touchOwnership.releaseBattlefield(pointer)
                return false
            }
            ownerButton = button
            ownerPointer = pointer
            pointerPosition = ui
            changed()
            return true
        }

        if (st is TargetSelectionState.GroundAction && st.name == "blink" && button == Input.Buttons.LEFT && map.groundPoint(ui.x, ui.y) != null) {
            pointerPosition = ui
            groundActionPress = st
            ownerButton = button
            ownerPointer = pointer
            changed()
            return true
        }

        val world = map.toWorld(ui.x, ui.y)
            ?: if (map.overscrollFenceEnabled && (button == Input.Buttons.MIDDLE || (button == Input.Buttons.LEFT && st === TargetSelectionState.Idle)) && map.groundPoint(ui.x, ui.y) != null) {
                map.clippedWorld(ui.x, ui.y)
            } else {
                null
            }
            ?: run {
                if (touchControls && button == Input.Buttons.LEFT) touchOwnership.releaseBattlefield(pointer)
                return false
            }

        // ENG-P024-008: Alt + Right-Click/Drag handles blueprint cancellation in ANY state on drag,
        // single-click blueprint cancel in empty/placement/builders-only states, and preserves Phase VII SP
        // Alt+Right-Click cohort formation escort when combat units are selected in Idle state!
        if (button == Input.Buttons.RIGHT && isAltDown && !touchControls) {
            val fallbackCmd = if (st === TargetSelectionState.Idle && current.selectedIds.isNotEmpty()) {
                CommandPress(
                    current, current.selectionRevision,
                    current.selectedIds.toSet(), modeRevision, current.commandTargetAt(world), shift(), cohortEscort = true,
                )
            } else null
            pointerPosition = ui
            altRightPress = AltRightPress(
                session = current,
                stateAtPress = st,
                uiStart = ui,
                worldStart = world,
                uiCurrent = ui,
                worldCurrent = world,
                dragged = false,
                commandFallback = fallbackCmd,
            )
            ownerButton = button
            ownerPointer = pointer
            changed()
            return true
        }

        if (st is TargetSelectionState.SandboxPickMode && button == Input.Buttons.LEFT) {
            if (!canTargetAt(screenX, screenY)) {
                if (touchControls) touchOwnership.releaseBattlefield(pointer)
                return false
            }
            if (st.receipt?.status == SandboxCommandStatus.QUEUED) {
                if (touchControls) touchOwnership.releaseBattlefield(pointer)
                return true
            }
            val target = sandboxTarget(st, world)
            sandboxPress = SandboxPress(st, target)
            ownerButton = button
            ownerPointer = pointer
            pointerPosition = ui
            gesture = MapGesture(map).also { check(it.begin(ui.x, ui.y, MapButton.SELECT, SelectionMode.REPLACE, emptySet())) }
            evidence.record("sandbox-pick-press") {
                mapOf("operation" to st.mode.action, "point" to world.fields(), "targetUnitId" to target)
            }
            changed()
            return true
        }

        val kind = when (button) {
            Input.Buttons.LEFT -> MapButton.SELECT
            Input.Buttons.RIGHT -> MapButton.COMMAND
            Input.Buttons.MIDDLE -> if (!editing() && !touchControls) MapButton.PAN else return false
            else -> return false
        }
        pointerPosition = ui

        if (st is TargetSelectionState.GroundAction && button == Input.Buttons.LEFT) {
            groundActionPress = st
            ownerButton = button
            ownerPointer = pointer
            changed()
            return true
        }

        val append = shift()
        evidence.record("pointer") {
            mapOf(
                "screenX" to screenX, "screenY" to screenY,
                "uiX" to ui.x, "uiY" to ui.y, "world" to world.fields(), "button" to button,
                "selectionRevision" to current.selectionRevision, "selectionAtPress" to current.selectedIds.sorted(),
                "append" to append,
                "mode" to when (st) {
                    is TargetSelectionState.Maintenance -> if (st.repair) "repair" else "reclaim"
                    is TargetSelectionState.Construction -> "construction"
                    is TargetSelectionState.AttackMove -> "attack-move"
                    is TargetSelectionState.AttackTarget -> "attack-target"
                    is TargetSelectionState.Guard -> "guard"
                    is TargetSelectionState.Patrol -> "patrol"
                    else -> when (kind) {
                        MapButton.COMMAND -> "command"
                        MapButton.PAN -> "pan"
                        MapButton.SELECT -> "select"
                    }
                },
                "typeId" to constructionTypeId,
                "targetUnitId" to current.commandTargetAt(world),
            )
        }

        when (st) {
            is TargetSelectionState.Maintenance -> if (button == Input.Buttons.LEFT) {
                reclaimPress = ReclaimPress(st, maintenanceTargetAt(current, st.repair, world), append)
                ownerButton = button
                ownerPointer = pointer
                changed()
                return true
            }
            is TargetSelectionState.Construction -> if (button == Input.Buttons.LEFT) {
                constructionPress = ConstructionPress(st, append)
                ownerButton = button
                ownerPointer = pointer
                changed()
                return true
            }
            is TargetSelectionState.AttackMove -> if (button == Input.Buttons.LEFT) {
                tacticalPress = TacticalTargetPress(
                    session = current,
                    revision = current.selectionRevision,
                    members = current.selectedIds.toSet(),
                    modeRevision = modeRevision,
                    append = append,
                    cohortEscort = alt(),
                    kind = TacticalPressKind.ATTACK_MOVE,
                    wardIdAtPress = null,
                )
                gesture = MapGesture(map).also { check(it.begin(ui.x, ui.y, MapButton.SELECT, SelectionMode.REPLACE, emptySet())) }
                ownerButton = button
                ownerPointer = pointer
                changed()
                return true
            }
            is TargetSelectionState.AttackTarget -> if (button == Input.Buttons.LEFT) {
                tacticalPress = TacticalTargetPress(
                    session = current,
                    revision = current.selectionRevision,
                    members = current.selectedIds.toSet(),
                    modeRevision = modeRevision,
                    append = append,
                    cohortEscort = alt(),
                    kind = TacticalPressKind.ATTACK_TARGET,
                    wardIdAtPress = current.commandTargetAt(world),
                )
                gesture = MapGesture(map).also { check(it.begin(ui.x, ui.y, MapButton.SELECT, SelectionMode.REPLACE, emptySet())) }
                ownerButton = button
                ownerPointer = pointer
                changed()
                return true
            }
            is TargetSelectionState.Guard -> if (button == Input.Buttons.LEFT) {
                tacticalPress = TacticalTargetPress(
                    session = current,
                    revision = current.selectionRevision,
                    members = current.selectedIds.toSet(),
                    modeRevision = modeRevision,
                    append = append,
                    cohortEscort = alt(),
                    kind = TacticalPressKind.GUARD,
                    wardIdAtPress = current.friendlyGuardTargetAt(world),
                )
                gesture = MapGesture(map).also { check(it.begin(ui.x, ui.y, MapButton.SELECT, SelectionMode.REPLACE, emptySet())) }
                ownerButton = button
                ownerPointer = pointer
                changed()
                return true
            }
            is TargetSelectionState.FormationMove -> if (button == Input.Buttons.LEFT) {
                tacticalPress = TacticalTargetPress(
                    session = current,
                    revision = current.selectionRevision,
                    members = current.selectedIds.toSet(),
                    modeRevision = modeRevision,
                    append = append,
                    cohortEscort = true,
                    kind = TacticalPressKind.FORMATION_MOVE,
                    wardIdAtPress = null,
                )
                gesture = MapGesture(map).also { check(it.begin(ui.x, ui.y, MapButton.SELECT, SelectionMode.REPLACE, emptySet())) }
                ownerButton = button
                ownerPointer = pointer
                changed()
                return true
            }
            is TargetSelectionState.Patrol -> if (button == Input.Buttons.LEFT) {
                patrolPress = PatrolPress(current.selectedIds.toSet(), st.pointCount > 0 || append, cohortEscort = alt())
                ownerButton = button
                ownerPointer = pointer
                changed()
                return true
            }
            is TargetSelectionState.GlobalBlueprintPlacement -> if (button == Input.Buttons.LEFT) {
                globalBlueprintPress = GlobalBlueprintPress(st, append)
                ownerButton = button
                ownerPointer = pointer
                changed()
                return true
            }
            is TargetSelectionState.BlueprintStampPaste -> if (button == Input.Buttons.LEFT) {
                stampPastePress = StampPastePress(st, append)
                ownerButton = button
                ownerPointer = pointer
                changed()
                return true
            }
            is TargetSelectionState.BlueprintCopyArea -> if (button == Input.Buttons.LEFT) {
                blueprintAreaPress = BlueprintAreaPress(current, BlueprintDragBoxKind.COPY_AREA, ui, world, ui, world)
                ownerButton = button
                ownerPointer = pointer
                changed()
                return true
            }
            is TargetSelectionState.BlueprintRebuild -> if (button == Input.Buttons.LEFT) {
                blueprintAreaPress = BlueprintAreaPress(current, BlueprintDragBoxKind.REBUILD_AREA, ui, world, ui, world)
                ownerButton = button
                ownerPointer = pointer
                changed()
                return true
            }
            is TargetSelectionState.BlueprintCancelArea -> if (button == Input.Buttons.LEFT) {
                blueprintAreaPress = BlueprintAreaPress(current, BlueprintDragBoxKind.CANCEL_AREA, ui, world, ui, world)
                ownerButton = button
                ownerPointer = pointer
                changed()
                return true
            }
            else -> Unit
        }

        if (touchControls) {
            if (button == Input.Buttons.LEFT) {
                val minWorldRadius = TouchBattlefieldGestureController.TOUCH_TAP_SLOP_REF / map.scale.coerceAtLeast(1e-4)
                val hitId = current.touchUnitAt(world, minWorldRadius)
                val hitUnit = hitId?.let { current.unitById(it)?.takeIf { u -> u.alive } }
                val hitBp = if (hitUnit == null) current.blueprintAt(world, minWorldRadius) else null
                val startedOnEmptyGround = hitUnit == null && hitBp == null
                val hasInspectableTarget = current.hasControllableSelection() &&
                    (hitBp != null || (hitUnit != null && current.isTouchInspectableCommandTarget(hitUnit)))
                touchGestures.beginSingleIdle(
                    pointerId = pointer,
                    screenX = screenX,
                    screenY = screenY,
                    ui = ui,
                    world = world,
                    startedOnEmptyGround = startedOnEmptyGround,
                    hasInspectableTarget = hasInspectableTarget,
                    selectionAtStart = current.selectedIds.toSet(),
                )
                ownerButton = button
                ownerPointer = pointer
                pointerPosition = ui
                changed()
                return true
            }
            current.command(world)
            changed()
            return true
        }
        if (kind == MapButton.COMMAND) {
            commandPress = CommandPress(
                current, current.selectionRevision,
                current.selectedIds.toSet(), modeRevision, current.commandTargetAt(world), append, cohortEscort = alt(),
            )
        }
        val started = MapGesture(map).takeIf { it.begin(ui.x, ui.y, kind, mode(), current.selectedIds) } ?: return false
        if (kind == MapButton.SELECT) {
            selectShiftAtPress = shift()
            selectControlAtPress = control()
        }
        gesture = started
        ownerButton = button
        ownerPointer = pointer
        changed()
        return true
    }

    override fun touchDragged(screenX: Int, screenY: Int, pointer: Int): Boolean {
        if (touchControls) {
            val updated = touchOwnership.updateBattlefield(pointer, screenX, screenY)
            if (touchOwnership.isDualBattlefieldActive) {
                if (!updated) return false
                val ui = uiPoint(screenX, screenY)
                val map = projection()
                if (ui != null && map != null) {
                    if (touchPlacement.isDualLineActive) {
                        if (touchPlacement.dragClassicDualLine(pointer, ui, map)) changed()
                        return true
                    }
                    if (touchGestures.dragDual(pointer, ui, map, cameraTakeover)) {
                        changed()
                    }
                }
                return true
            }
            if (updated && isTouchPlacementMode && ownerPointer == pointer) {
                val ui = uiPoint(screenX, screenY) ?: return true
                val map = projection() ?: return true
                val st = reconciledState()
                pointerPosition = ui
                val allowUnclamped = st is TargetSelectionState.GroundAction && st.name == "blink"
                val supportsLine = st is TargetSelectionState.Construction || st is TargetSelectionState.GlobalBlueprintPlacement
                if (touchPlacement.onSingleDrag(pointer, ui, map, supportsLine, allowUnclamped)) {
                    changed()
                }
                return true
            }
            if (updated && touchGestures.hasActiveSingleOrDual && ownerPointer == pointer) {
                val ui = uiPoint(screenX, screenY) ?: return true
                val map = projection() ?: return true
                pointerPosition = ui
                if (touchGestures.dragSingleIdle(pointer, ui, map, cameraTakeover)) {
                    changed()
                }
                return true
            }
        }
        if (ownerPointer != pointer || ownerButton == null) return false
        val panAllowed = ownerButton == Input.Buttons.MIDDLE && cameraActive() && !editing() && !touchControls
        if ((!panAllowed && !active()) || (ownerButton == Input.Buttons.MIDDLE && !panAllowed)) { cancel(); return true }
        altRightPress?.let { press ->
            val ui = uiPoint(screenX, screenY) ?: return true
            pointerPosition = ui
            val map = projection() ?: return true
            val world = map.toWorld(ui.x, ui.y) ?: map.clippedWorld(ui.x, ui.y) ?: return true
            press.uiCurrent = ui
            press.worldCurrent = world
            if (!press.dragged && hypot(ui.x - press.uiStart.x, ui.y - press.uiStart.y) >= BLUEPRINT_DRAG_THRESHOLD_UI) {
                press.dragged = true
            }
            return true
        }
        blueprintAreaPress?.let { press ->
            val ui = uiPoint(screenX, screenY) ?: return true
            pointerPosition = ui
            val map = projection() ?: return true
            val world = map.toWorld(ui.x, ui.y) ?: map.clippedWorld(ui.x, ui.y) ?: return true
            press.uiCurrent = ui
            press.worldCurrent = world
            if (!press.dragged && hypot(ui.x - press.uiStart.x, ui.y - press.uiStart.y) >= BLUEPRINT_DRAG_THRESHOLD_UI) {
                press.dragged = true
            }
            return true
        }
        val ownsPoint = constructionPress != null || globalBlueprintPress != null || stampPastePress != null ||
            reclaimPress != null || commandPress != null ||
            groundActionPress != null || sandboxPress != null || tacticalPress != null || patrolPress != null
        if (ownsPoint && !canTargetAt(screenX, screenY)) { cancelGesture(); changed(); return true }
        val ui = uiPoint(screenX, screenY) ?: run {
            if (ownsPoint) cancelGesture()
            return true
        }
        if (ownsPoint && projection()?.toWorld(ui.x, ui.y) == null) {
            cancelGesture(); changed(); return true
        }
        val panning = ownerButton == Input.Buttons.MIDDLE && ui != pointerPosition
        if (panning) cameraTakeover("pan")
        pointerPosition = ui
        gesture?.drag(ui.x, ui.y)
        if (ownerButton == Input.Buttons.MIDDLE) recordCamera("pan")
        return true
    }

    override fun touchUp(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (touchControls && button == Input.Buttons.LEFT) {
            val bfRelease = touchOwnership.releaseBattlefield(pointer)
            if (bfRelease.released && bfRelease.wasDualActive) {
                if (touchPlacement.isDualLineActive) {
                    touchPlacement.releaseClassicDualLine(pointer, bfRelease.remainingCount)
                    if (bfRelease.remainingCount <= 0) {
                        cancelGesture()
                    }
                    changed()
                    return true
                }
                val current = session()
                touchGestures.releaseDual(pointer, bfRelease.remainingCount) { start, end, mode, selAtStart ->
                    if (current != null && current.isOpen) {
                        if (globalBuildPanelOpen) {
                            globalBuildPanelOpen = false
                            modeRevision++
                        }
                        current.selectBox(start, end, mode, selAtStart)
                        if (mode == SelectionMode.ADD) {
                            lastTouchQueueSelectionRev = current.selectionRevision
                        } else {
                            reconcileTouchQueueOnSelectionChange(current)
                        }
                        onAudioCue(ClientUiSoundCue.UI_CLICK)
                    }
                }
                if (bfRelease.remainingCount <= 0) {
                    cancelGesture()
                }
                changed()
                return true
            }
            if (bfRelease.released && isTouchPlacementMode && ownerPointer == pointer) {
                val map = projection()
                val ui = uiPoint(screenX, screenY) ?: pointerPosition
                val st = reconciledState()
                if (active() && map != null && ui != null && isTouchPlacementState(st)) {
                    val allowUnclamped = st is TargetSelectionState.GroundAction && st.name == "blink"
                    val supportsLine = st is TargetSelectionState.Construction || st is TargetSelectionState.GlobalBlueprintPlacement
                    val lift = touchPlacement.onSingleUp(
                        pointerId = pointer,
                        ui = ui,
                        map = map,
                        supportsLine = supportsLine,
                        previewCurrentlyValid = touchPlacementConfirmValid,
                        allowUnclampedGround = allowUnclamped,
                    )
                    if (lift == TouchPlacementLiftResult.REPEAT_TAP_CONFIRM) {
                        confirmTouchPlacement(keepMode = touchPlacement.continuousSticky)
                    }
                }
                cancelGesture()
                changed()
                return true
            }
            if (bfRelease.released && touchGestures.hasActiveSingleOrDual && ownerPointer == pointer) {
                val current = session()
                val map = projection()
                val ui = uiPoint(screenX, screenY) ?: pointerPosition
                if (active() && current != null && current.isOpen && map != null && ui != null) {
                    touchGestures.releaseSingleIdle(
                        pointerId = pointer,
                        screenX = screenX,
                        screenY = screenY,
                        ui = ui,
                        map = map,
                        onCommitBox = { start, end, mode, selAtStart ->
                            if (globalBuildPanelOpen) {
                                globalBuildPanelOpen = false
                                modeRevision++
                            }
                            current.selectBox(start, end, mode, selAtStart)
                            if (mode == SelectionMode.ADD) {
                                lastTouchQueueSelectionRev = current.selectionRevision
                            } else {
                                reconcileTouchQueueOnSelectionChange(current)
                            }
                            onAudioCue(ClientUiSoundCue.UI_CLICK)
                        },
                        onSmartTap = { tapWorld, sx, sy, qActive ->
                            handleTouchSmartTap(current, map, tapWorld, ui, sx, sy, qActive)
                        },
                    )
                }
                cancelGesture()
                changed()
                return true
            }
            if (bfRelease.released && ownerPointer == null && ownerButton == null) {
                return true
            }
        }
        if (targetState is TargetSelectionState.Maintenance && reconciledState() !is TargetSelectionState.Maintenance) return false
        if (ownerPointer != pointer || ownerButton != button) return false
        val current = session()
        val ui = uiPoint(screenX, screenY)
        if (button == Input.Buttons.MIDDLE) {
            if (cameraActive() && !editing() && !touchControls && ui != null) {
                gesture?.release(ui.x, ui.y)
            }
            cancelGesture()
            changed()
            return true
        }
        if (!active() || current == null || ui == null) { cancel(); return true }

        altRightPress?.let { press ->
            val map = projection()
            val worldNow = map?.let { it.toWorld(ui.x, ui.y) ?: it.clippedWorld(ui.x, ui.y) } ?: press.worldCurrent
            press.worldCurrent = worldNow
            if (press.dragged) {
                // Alt + Right-Drag: batch-cancel own pending blueprints inside rectangle in ANY state (never affects completed buildings)
                val areaMin = Position(minOf(press.worldStart.x, worldNow.x), minOf(press.worldStart.y, worldNow.y))
                val areaMax = Position(maxOf(press.worldStart.x, worldNow.x), maxOf(press.worldStart.y, worldNow.y))
                val res = current.cancelBlueprints(areaMin = areaMin, areaMax = areaMax)
                if (res is ActionResult.Accepted) onAudioCue(ClientUiSoundCue.UI_QUEUE_REMOVE)
            } else {
                val allowSingleClickCancel = press.stateAtPress is TargetSelectionState.Construction ||
                    press.stateAtPress is TargetSelectionState.GlobalBlueprintPlacement ||
                    press.stateAtPress is TargetSelectionState.BlueprintStampPaste ||
                    press.stateAtPress is TargetSelectionState.BlueprintCopyArea ||
                    press.stateAtPress is TargetSelectionState.BlueprintRebuild ||
                    press.stateAtPress is TargetSelectionState.BlueprintCancelArea ||
                    current.isEmptyOrBuildersOnlySelection()
                val hitBp = if (allowSingleClickCancel) current.blueprintAt(worldNow) else null
                if (hitBp != null) {
                    val res = current.cancelBlueprints(blueprintIds = setOf(hitBp.blueprintId))
                    if (res is ActionResult.Accepted) onAudioCue(ClientUiSoundCue.UI_QUEUE_REMOVE)
                } else {
                    // Preserve Phase VII SP Alt+Right-Click cohort formation escort when combat units are selected
                    press.commandFallback?.let { fb ->
                        if (canTargetAt(screenX, screenY) && current === fb.session && current.isOpen &&
                            current.selectionRevision == fb.revision && current.selectedIds == fb.members &&
                            modeRevision == fb.modeRevision && current.commandTargetAt(worldNow) == fb.targetId
                        ) {
                            val targetUnit = fb.targetId?.let { tid -> current.observation.units.firstOrNull { it.unitId == tid } }
                            val isEnemyTarget = targetUnit != null && targetUnit.ownerPlayerId != current.localPlayerId
                            val res = current.command(worldNow, fb.append, cohortEscort = true)
                            val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                            if (accepted > 0) {
                                if (isEnemyTarget) onOrderAttackCue() else onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                            } else if (fb.members.isNotEmpty()) {
                                onAudioCue(ClientUiSoundCue.UI_ERROR)
                            }
                        }
                    }
                }
            }
            cancelGesture(); changed(); return true
        }

        blueprintAreaPress?.let { press ->
            val map = projection()
            val worldNow = map?.let { it.toWorld(ui.x, ui.y) ?: it.clippedWorld(ui.x, ui.y) } ?: press.worldCurrent
            val minWorldRadius = if (touchControls && map != null) {
                TouchBattlefieldGestureController.TOUCH_TAP_SLOP_REF / map.scale.coerceAtLeast(1e-4)
            } else {
                0.0
            }
            val st = reconciledState()
            when (press.kind) {
                BlueprintDragBoxKind.COPY_AREA -> if (st is TargetSelectionState.BlueprintCopyArea) {
                    val template = if (press.dragged) {
                        current.extractBlueprintStamp(press.worldStart, worldNow)
                    } else {
                        val hitId = if (touchControls) current.touchUnitAt(worldNow, minWorldRadius) else current.commandTargetAt(worldNow)
                        val hitUnit = hitId?.let { id ->
                            current.unitById(id)?.takeIf { it.alive && it.ownerPlayerId == current.localPlayerId && current.isBuilding(it.typeId) }
                        }
                        val hitBp = if (hitUnit == null) current.blueprintAt(worldNow, minWorldRadius) else null
                        val singleType = hitUnit?.typeId ?: hitBp?.desiredTypeId
                        if (singleType != null && current.isBlueprintPlaceableType(singleType)) {
                            BlueprintStampTemplate(listOf(BlueprintStampEntry(0.0, 0.0, singleType)))
                        } else null
                    }
                    if (template != null && template.entries.isNotEmpty()) {
                        enterTargetState(TargetSelectionState.BlueprintStampPaste(current, template, st.forceBaseTier))
                        onAudioCue(ClientUiSoundCue.UI_CLICK)
                    } else {
                        onAudioCue(ClientUiSoundCue.UI_ERROR)
                    }
                }
                BlueprintDragBoxKind.REBUILD_AREA -> if (st is TargetSelectionState.BlueprintRebuild) {
                    val res = if (press.dragged) {
                        val areaMin = Position(minOf(press.worldStart.x, worldNow.x), minOf(press.worldStart.y, worldNow.y))
                        val areaMax = Position(maxOf(press.worldStart.x, worldNow.x), maxOf(press.worldStart.y, worldNow.y))
                        current.rebuildDestroyed(areaMin = areaMin, areaMax = areaMax, forceBaseTier = st.forceBaseTier)
                    } else {
                        val hitRuin = current.destroyedRuinAt(worldNow, minWorldRadius)
                        hitRuin?.let { current.rebuildDestroyed(recordIds = setOf(it.recordId), forceBaseTier = st.forceBaseTier) }
                    }
                    if (res is ActionResult.Accepted) {
                        onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                        val stayOpen = shift() || (touchControls && current.observation.destroyedBuildings.isNotEmpty())
                        if (!stayOpen) exitCurrentTargetState()
                    } else {
                        onAudioCue(ClientUiSoundCue.UI_ERROR)
                    }
                }
                BlueprintDragBoxKind.CANCEL_AREA -> if (st is TargetSelectionState.BlueprintCancelArea) {
                    val res = if (press.dragged) {
                        val areaMin = Position(minOf(press.worldStart.x, worldNow.x), minOf(press.worldStart.y, worldNow.y))
                        val areaMax = Position(maxOf(press.worldStart.x, worldNow.x), maxOf(press.worldStart.y, worldNow.y))
                        current.cancelBlueprints(areaMin = areaMin, areaMax = areaMax)
                    } else {
                        val hitBp = current.blueprintAt(worldNow, minWorldRadius)
                        hitBp?.let { current.cancelBlueprints(blueprintIds = setOf(it.blueprintId)) }
                    }
                    if (res is ActionResult.Accepted) {
                        onAudioCue(ClientUiSoundCue.UI_QUEUE_REMOVE)
                    }
                }
            }
            cancelGesture(); changed(); return true
        }

        globalBlueprintPress?.let { press ->
            val world = if (canTargetAt(screenX, screenY)) projection()?.toWorld(ui.x, ui.y) else null
            val st = reconciledState() as? TargetSelectionState.GlobalBlueprintPlacement
            pointerPosition = ui
            if (st == press.stateAtPress && world != null) {
                val effType = if (st.forceBaseTier) current.resolveBaseTierTypeId(st.desiredTypeId) else st.desiredTypeId
                val preview = current.previewBlueprint(effType, world, checkQueuedSelfOverlap = true)
                if (preview != null && preview.state != PlacementState.BLOCKED) {
                    val res = current.placeBlueprints(
                        listOf(
                            BlueprintPlacementRequest(
                                desiredTypeId = effType,
                                target = preview.position,
                                recruitmentScope = BlueprintRecruitmentScope.GLOBAL_PLAN,
                            ),
                        ),
                    )
                    if (res is ActionResult.Accepted) {
                        onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                        if (!press.append && !shift()) {
                            exitCurrentTargetState()
                        } else {
                            globalBlueprintPress = null
                            ownerButton = null
                        }
                        changed(); return true
                    }
                }
                onAudioCue(ClientUiSoundCue.UI_ERROR)
            }
            globalBlueprintPress = null
            ownerButton = null
            changed(); return true
        }

        stampPastePress?.let { press ->
            val world = if (canTargetAt(screenX, screenY)) projection()?.toWorld(ui.x, ui.y) else null
            val st = reconciledState() as? TargetSelectionState.BlueprintStampPaste
            pointerPosition = ui
            if (st == press.stateAtPress && world != null) {
                val preview = current.previewBlueprintStamp(st.template, world, st.forceBaseTier)
                val placements = preview?.toPlacementRequests().orEmpty()
                if (placements.isNotEmpty()) {
                    val res = current.placeBlueprints(placements)
                    if (res is ActionResult.Accepted) {
                        onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                        if (!press.append && !shift()) {
                            exitCurrentTargetState()
                        } else {
                            stampPastePress = null
                            ownerButton = null
                        }
                        changed(); return true
                    }
                }
                onAudioCue(ClientUiSoundCue.UI_ERROR)
            }
            stampPastePress = null
            ownerButton = null
            changed(); return true
        }

        sandboxPress?.let { press ->
            val click = gesture?.release(ui.x, ui.y) as? MapIntent.Click
            val activePick = reconciledState() as? TargetSelectionState.SandboxPickMode
            val point = click?.position?.takeIf { canTargetAt(screenX, screenY) && activePick === press.owner }
            val target = point?.let { sandboxTarget(press.owner, it) }
            val text = point?.takeIf { target == press.targetId }?.let { press.owner.mode.command(it, target) }
            val receipt = text?.let(current::submitSandboxCommand)
            if (receipt != null) press.owner.submitted = receipt
            evidence.record("sandbox-pick-release") {
                mapOf(
                    "operation" to press.owner.mode.action,
                    "point" to point?.fields(), "targetAtPress" to press.targetId, "targetUnitId" to target,
                    "requestSequence" to receipt?.sequence, "status" to receipt?.status?.name,
                )
            }
            cancelGesture(); changed()
            return true
        }

        groundActionPress?.let { press ->
            val point = if (canTargetAt(screenX, screenY)) projection()?.let { map ->
                if (press.name == "blink") map.groundPoint(ui.x, ui.y) else map.toWorld(ui.x, ui.y)
            } else null
            if (point != null && reconciledState() == press) {
                pointerPosition = ui
                val preview = current.previewGroundAction(press.name, point)
                if (preview?.valid == true) {
                    val result = if (press.name == "transport-unload-target") current.unloadAt(point, append = shift())
                    else current.unitAction(press.name, target = point)
                    if (result is ActionResult.Accepted) {
                        onAudioCue(if (press.name == "launchNuke") ClientUiSoundCue.ORDER_ATTACK_ALT else ClientUiSoundCue.ORDER_MOVE)
                        exitCurrentTargetState()
                    } else {
                        onAudioCue(ClientUiSoundCue.UI_ERROR)
                    }
                } else preview?.rejection?.let { reason ->
                    current.groundTargetRejected(reason)
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                    evidence.record("ground-action-rejected") { mapOf("actionName" to press.name, "position" to point.fields(), "reason" to reason) }
                }
            }
            cancelGesture(); changed(); return true
        }

        reclaimPress?.let { press ->
            val world = if (canTargetAt(screenX, screenY)) projection()?.toWorld(ui.x, ui.y) else null
            val st = reconciledState() as? TargetSelectionState.Maintenance
            if (world != null && st == press.stateAtPress && current === press.stateAtPress.session &&
                (if (press.stateAtPress.repair) current.canRepair else current.canMaintain) &&
                current.selectedId == press.stateAtPress.worker && current.selectionRevision == press.stateAtPress.revision
            ) {
                if (press.targetId == null) {
                    submitMaintenance(current, press.stateAtPress.repair, "", press.append)
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                } else if (maintenanceTargetAt(current, press.stateAtPress.repair, world) == press.targetId) {
                    submitMaintenance(current, press.stateAtPress.repair, press.targetId, press.append)
                    if ((current.lastCommandBatch?.added ?: 0) > 0) {
                        onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                        if (!press.append) exitCurrentTargetState()
                    }
                } else if (current.observation.units.none { it.unitId == press.targetId }) {
                    submitMaintenance(current, press.stateAtPress.repair, press.targetId, press.append)
                }
            }
            cancelGesture(); changed(); return true
        }

        constructionPress?.let { press ->
            val world = if (canTargetAt(screenX, screenY)) projection()?.toWorld(ui.x, ui.y) else null
            val st = reconciledState() as? TargetSelectionState.Construction
            pointerPosition = ui
            if (st != press.stateAtPress) {
                cancelGesture(); changed(); return true
            }
            if (world != null) {
                val members = st.members
                current.build(st.typeId, world, press.append, checkQueuedSelfOverlap = true)
                val batch = current.lastCommandBatch
                val accepted = batch?.accepted ?: 0
                val added = batch?.added ?: 0
                evidence.record("construction-point") {
                    mapOf(
                        "typeId" to st.typeId, "point" to world.fields(),
                        "append" to press.append, "members" to members.sorted(),
                        "selectionRevision" to st.revision, "selectionAtPress" to members.sorted(), "accepted" to accepted,
                        "added" to added, "queueFull" to (batch?.queueFull ?: 0),
                    )
                }
                if (added > 0) {
                    onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                    if (!press.append) exitCurrentTargetState()
                    else { constructionPress = null; ownerButton = null }
                } else {
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                    constructionPress = null; ownerButton = null
                }
            } else {
                constructionPress = null; ownerButton = null
            }
            changed(); return true
        }

        tacticalPress?.let { press ->
            val click = gesture?.release(ui.x, ui.y) as? MapIntent.Click
            val point = click?.position?.takeIf {
                canTargetAt(screenX, screenY) &&
                    current === press.session &&
                    current.isOpen &&
                    current.selectionRevision == press.revision &&
                    current.selectedIds == press.members &&
                    modeRevision == press.modeRevision &&
                    when (press.kind) {
                        TacticalPressKind.GUARD -> guardMode && current.canGuard
                        TacticalPressKind.ATTACK_MOVE -> attackMoveMode && current.canAttackMove
                        TacticalPressKind.ATTACK_TARGET -> attackTargetMode && current.selectedIds.isNotEmpty()
                        TacticalPressKind.FORMATION_MOVE -> formationMoveMode && current.canFormationMove
                    }
            }
            if (point != null) {
                when (press.kind) {
                    TacticalPressKind.GUARD -> {
                        val wardNow = current.friendlyGuardTargetAt(point)
                        if (wardNow == press.wardIdAtPress) {
                            val res = if (wardNow != null) {
                                current.guard(targetUnitId = wardNow, append = press.append, cohortEscort = press.cohortEscort, members = press.members)
                            } else {
                                current.guard(targetPosition = point, append = press.append, cohortEscort = press.cohortEscort, members = press.members)
                            }
                            val acceptedCount = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                            if (acceptedCount > 0) {
                                if (touchControls && press.append) touchGestures.markQueueConsumed()
                                onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                                if (!press.append) exitCurrentTargetState()
                            } else {
                                onAudioCue(ClientUiSoundCue.UI_ERROR)
                            }
                        }
                    }
                    TacticalPressKind.ATTACK_MOVE -> {
                        val res = current.attackMove(point, append = press.append, cohortEscort = press.cohortEscort, members = press.members)
                        val acceptedCount = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                        if (acceptedCount > 0) {
                            if (touchControls && press.append) touchGestures.markQueueConsumed()
                            onAudioCue(ClientUiSoundCue.ORDER_ATTACK_ALT)
                            if (!press.append) exitCurrentTargetState()
                        } else {
                            onAudioCue(ClientUiSoundCue.UI_ERROR)
                        }
                    }
                    TacticalPressKind.FORMATION_MOVE -> {
                        val res = current.move(point, cohortEscort = true, append = press.append)
                        val acceptedCount = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                        if (acceptedCount > 0) {
                            if (touchControls && press.append) touchGestures.markQueueConsumed()
                            onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                            exitCurrentTargetState()
                        } else {
                            onAudioCue(ClientUiSoundCue.UI_ERROR)
                        }
                    }
                    TacticalPressKind.ATTACK_TARGET -> {
                        val targetNow = current.commandTargetAt(point)
                        if (targetNow != null && targetNow == press.wardIdAtPress) {
                            val res = current.command(point, append = press.append, cohortEscort = press.cohortEscort)
                            val acceptedCount = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                            if (acceptedCount > 0) {
                                onOrderAttackCue()
                                if (!press.append) exitCurrentTargetState()
                            } else {
                                onAudioCue(ClientUiSoundCue.UI_ERROR)
                            }
                        } else {
                            onAudioCue(ClientUiSoundCue.UI_ERROR)
                        }
                    }
                }
            }
            cancelGesture(); changed(); return true
        }

        patrolPress?.let { press ->
            val point = if (canTargetAt(screenX, screenY)) projection()?.toWorld(ui.x, ui.y) else null
            val st = reconciledState() as? TargetSelectionState.Patrol
            if (point != null && st != null && current.patrol(point, press.append, press.members, cohortEscort = press.cohortEscort) != null) {
                val nextCount = st.pointCount + 1
                targetState = st.copy(pointCount = nextCount)
                onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                evidence.record("patrol-point") { mapOf("point" to point.fields(), "append" to press.append, "members" to press.members.sorted(), "pointCount" to nextCount) }
            }
            cancelGesture(); changed(); return true
        }

        val resumedPan = ownerButton == Input.Buttons.MIDDLE && ui != pointerPosition
        if (resumedPan) cameraTakeover("pan")
        val intent = gesture?.release(ui.x, ui.y)
        if (resumedPan) recordCamera("pan")
        when (intent) {
            is MapIntent.Click -> {
                if (battlefieldAt(screenX, screenY)) {
                    handleSelectionClick(
                        current = current,
                        screenX = screenX,
                        screenY = screenY,
                        worldPos = intent.position,
                        shiftDown = selectShiftAtPress || shift(),
                        ctrlDown = selectControlAtPress || control(),
                    )
                }
            }
            is MapIntent.Box -> {
                if (globalBuildPanelOpen) {
                    globalBuildPanelOpen = false
                    modeRevision++
                }
                current.selectBox(intent.start, intent.end, intent.mode, intent.selectionAtStart)
            }
            is MapIntent.Command -> commandPress?.let { press ->
                if (canTargetAt(screenX, screenY) && current === press.session && current.isOpen &&
                    current.selectionRevision == press.revision && current.selectedIds == press.members &&
                    modeRevision == press.modeRevision && current.commandTargetAt(intent.position) == press.targetId
                ) {
                    val targetUnit = press.targetId?.let { tid -> current.observation.units.firstOrNull { it.unitId == tid } }
                    val isEnemyTarget = targetUnit != null && targetUnit.ownerPlayerId != current.localPlayerId
                    val res = current.command(intent.position, press.append, press.cohortEscort)
                    val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                    if (accepted > 0) {
                        if (isEnemyTarget) onOrderAttackCue() else onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                    } else if (press.members.isNotEmpty()) {
                        onAudioCue(ClientUiSoundCue.UI_ERROR)
                    }
                }
            }
            null -> {
                // Single click in dark overscroll void clears selection when unmodified
                if (button == Input.Buttons.LEFT && battlefieldAt(screenX, screenY) &&
                    !selectShiftAtPress && !shift() && !selectControlAtPress && !control() &&
                    projection()?.let { it.overscrollFenceEnabled && it.groundPoint(ui.x, ui.y) != null && it.toWorld(ui.x, ui.y) == null } == true
                ) {
                    current.select(Position(-1e9, -1e9), SelectionMode.REPLACE)
                }
            }
        }
        evidence.record("map-release") { mapOf("button" to button, "intent" to intent?.javaClass?.simpleName, "selectedIds" to current.selectedIds.toList()) }
        cancelGesture(); changed(); return true
    }

    private fun handleTouchSmartTap(
        current: SandboxSession,
        map: MapProjection,
        worldPos: Position,
        uiPos: Position,
        screenX: Int,
        screenY: Int,
        queueActive: Boolean,
    ) {
        if (!battlefieldAt(screenX, screenY)) return
        val now = clockMillis()
        val minWorldRadius = TouchBattlefieldGestureController.TOUCH_TAP_SLOP_REF / map.scale.coerceAtLeast(1e-4)
        val hitId = current.touchUnitAt(worldPos, minWorldRadius)
        val hitOwnUnit = hitId?.let { id ->
            current.unitById(id)?.takeIf { it.alive && it.ownerPlayerId == current.localPlayerId }
        }
        val prevUi = lastTouchOwnUi
        val isDoubleTapSameType = hitOwnUnit != null && !queueActive &&
            lastTouchOwnMillis >= 0L && (now - lastTouchOwnMillis) in 0L..DOUBLE_CLICK_WINDOW_MS &&
            hitOwnUnit.typeId == lastTouchOwnTypeId &&
            prevUi != null &&
            hypot(uiPos.x - prevUi.x, uiPos.y - prevUi.y) <= TouchBattlefieldGestureController.TOUCH_DOUBLE_TAP_SLOP_REF

        val viewportBounds: Pair<Position, Position>? = if (isDoubleTapSameType) {
            val bfRight = map.mapArea.left + (map.mapArea.width - map.sidebarRightInset.coerceAtLeast(0.0)).coerceAtLeast(1.0)
            val topLeft = map.clippedWorld(map.mapArea.left, map.mapArea.bottom + map.mapArea.height)
            val bottomRight = map.clippedWorld(bfRight, map.mapArea.bottom)
            if (topLeft != null && bottomRight != null) topLeft to bottomRight else null
        } else null

        if (globalBuildPanelOpen && (hitId != null || current.blueprintAt(worldPos, minWorldRadius) != null)) {
            globalBuildPanelOpen = false
            modeRevision++
        }

        val outcome = current.smartTouchTap(
            position = worldPos,
            append = queueActive,
            minWorldRadius = minWorldRadius,
            sameTypeViewportBounds = viewportBounds,
        )
        when (outcome) {
            SmartTouchTapOutcome.ATTACK_ORDERED -> {
                lastTouchOwnMillis = -1L
                lastTouchOwnTypeId = null
                lastTouchOwnUi = null
                onOrderAttackCue()
            }
            SmartTouchTapOutcome.ORDER_ISSUED -> {
                lastTouchOwnMillis = -1L
                lastTouchOwnTypeId = null
                lastTouchOwnUi = null
                onAudioCue(ClientUiSoundCue.ORDER_MOVE)
            }
            SmartTouchTapOutcome.ORDER_REJECTED -> {
                lastTouchOwnMillis = -1L
                lastTouchOwnTypeId = null
                lastTouchOwnUi = null
                onAudioCue(ClientUiSoundCue.UI_ERROR)
            }
            SmartTouchTapOutcome.SELECTED_SAME_TYPE -> {
                lastTouchOwnMillis = -1L
                lastTouchOwnTypeId = null
                lastTouchOwnUi = null
                onAudioCue(ClientUiSoundCue.UI_CLICK)
            }
            SmartTouchTapOutcome.SELECTED_UNIT -> {
                if (hitOwnUnit != null && !queueActive) {
                    lastTouchOwnTypeId = hitOwnUnit.typeId
                    lastTouchOwnMillis = now
                    lastTouchOwnUi = uiPos
                } else {
                    lastTouchOwnMillis = -1L
                    lastTouchOwnTypeId = null
                    lastTouchOwnUi = null
                }
                onAudioCue(ClientUiSoundCue.UI_CLICK)
            }
            SmartTouchTapOutcome.SELECTED_BLUEPRINT,
            SmartTouchTapOutcome.CLEARED_SELECTION,
            -> {
                lastTouchOwnMillis = -1L
                lastTouchOwnTypeId = null
                lastTouchOwnUi = null
                onAudioCue(ClientUiSoundCue.UI_CLICK)
            }
            SmartTouchTapOutcome.NO_OP -> {
                lastTouchOwnMillis = -1L
                lastTouchOwnTypeId = null
                lastTouchOwnUi = null
            }
        }
        if (queueActive && outcome == SmartTouchTapOutcome.SELECTED_UNIT && current.hasControllableSelection()) {
            // Keep locked queue active across one-handed TOGGLE selection adjustments while controllable units remain
            lastTouchQueueSelectionRev = current.selectionRevision
        } else {
            reconcileTouchQueueOnSelectionChange(current)
        }
    }

    private fun handleSelectionClick(
        current: SandboxSession,
        screenX: Int,
        screenY: Int,
        worldPos: Position,
        shiftDown: Boolean,
        ctrlDown: Boolean,
    ) {
        val now = clockMillis()
        val hitId = current.commandTargetAt(worldPos)
        val hitOwnUnit = hitId?.let { id ->
            current.observation.units.firstOrNull { it.unitId == id && it.alive && it.ownerPlayerId == current.localPlayerId }
        }
        val map = projection()
        val isDoubleClickSameType = hitOwnUnit != null && !ctrlDown &&
            lastOwnClickMillis >= 0L && (now - lastOwnClickMillis) in 0L..DOUBLE_CLICK_WINDOW_MS &&
            hitOwnUnit.typeId == lastOwnClickTypeId &&
            abs(screenX - lastOwnClickX) <= DOUBLE_CLICK_SLOP_PX &&
            abs(screenY - lastOwnClickY) <= DOUBLE_CLICK_SLOP_PX

        // ENG-P024-007: Ctrl+Left-Click or Double-Left-Click selects visible same-type own units
        // (combining Shift appends visible same-type units to the existing selection).
        if (hitOwnUnit != null && map != null && (ctrlDown || isDoubleClickSameType)) {
            lastOwnClickMillis = -1L
            lastOwnClickTypeId = null
            val bfRight = map.mapArea.left + (map.mapArea.width - map.sidebarRightInset.coerceAtLeast(0.0)).coerceAtLeast(1.0)
            val topLeft = map.clippedWorld(map.mapArea.left, map.mapArea.bottom + map.mapArea.height)
            val bottomRight = map.clippedWorld(bfRight, map.mapArea.bottom)
            if (topLeft != null && bottomRight != null) {
                current.selectVisibleSameTypeInBounds(
                    typeId = hitOwnUnit.typeId,
                    minX = topLeft.x,
                    maxX = bottomRight.x,
                    minY = topLeft.y,
                    maxY = bottomRight.y,
                    mode = if (shiftDown) SelectionMode.ADD else SelectionMode.REPLACE,
                )
                onAudioCue(ClientUiSoundCue.UI_CLICK)
                return
            }
        }
        // ENG-P024-008: Clicking a battlefield unit or pending blueprint auto-collapses the explicit global build panel.
        if (globalBuildPanelOpen) {
            globalBuildPanelOpen = false
            modeRevision++
        }
        if (hitId == null && !shiftDown && !ctrlDown) {
            val hitBp = current.blueprintAt(worldPos)
            if (hitBp != null) {
                current.selectBlueprint(hitBp.blueprintId)
                lastOwnClickMillis = -1L
                lastOwnClickTypeId = null
                onAudioCue(ClientUiSoundCue.UI_CLICK)
                return
            }
        }
        // ENG-P024-007: Shift+Left-Click toggles membership (adds unselected unit / removes selected unit).
        val clickMode = if (shiftDown) SelectionMode.TOGGLE else SelectionMode.REPLACE
        current.select(worldPos, clickMode)
        if (hitOwnUnit != null) {
            lastOwnClickTypeId = hitOwnUnit.typeId
            lastOwnClickMillis = now
            lastOwnClickX = screenX
            lastOwnClickY = screenY
        } else {
            lastOwnClickMillis = -1L
            lastOwnClickTypeId = null
        }
    }

    override fun mouseMoved(screenX: Int, screenY: Int): Boolean {
        pointerPosition = if (canTargetAt(screenX, screenY)) uiPoint(screenX, screenY) else null
        if (targetState is TargetSelectionState.SandboxPickMode) evidence.record("sandbox-pick-hover") {
            val preview = sandboxPickPreview
            mapOf("operation" to preview?.mode?.action, "cursor" to preview?.cursor?.fields(), "targetUnitId" to preview?.targetId)
        }
        return false
    }

    private fun isLeftSelectionDragActive(): Boolean =
        ownerButton == Input.Buttons.LEFT &&
            gesture != null &&
            constructionPress == null &&
            globalBlueprintPress == null &&
            stampPastePress == null &&
            reclaimPress == null &&
            commandPress == null &&
            groundActionPress == null &&
            sandboxPress == null &&
            tacticalPress == null &&
            patrolPress == null &&
            blueprintAreaPress == null &&
            altRightPress == null

    /** Refreshes active selection drag box after smooth zoom or keyboard/edge pan updates the projection. */
    fun refreshDragOverlayAfterCameraChange() {
        val ui = pointerPosition ?: return
        if (isLeftSelectionDragActive()) {
            gesture?.refreshAfterCameraChange(ui.x, ui.y)
        }
    }

    /** Routes scroll events originating over the minimap into main battlefield center-anchored zoom (`ENG-P026-002`). */
    fun scrollMainBattlefieldCenter(amountY: Float): Boolean {
        if (!cameraActive() || editing() || touchControls) return false
        val map = projection() ?: return false
        val centerUi = map.mainBattlefieldCenterUi
        val zoomSens = zoomSensitivityProvider().takeIf(Float::isFinite)
            ?.coerceIn(UserSettings.MIN_SENSITIVITY, UserSettings.MAX_SENSITIVITY)?.toDouble() ?: 1.0
        if (smoothZoomEnabled && Gdx.graphics != null) {
            map.requestSmoothZoomAt(centerUi.x, centerUi.y, amountY.toDouble(), keepCenter = true, sensitivity = zoomSens)
        } else {
            map.zoomAt(centerUi.x, centerUi.y, amountY.toDouble(), keepCenter = true, sensitivity = zoomSens)
        }
        refreshDragOverlayAfterCameraChange()
        recordCamera("zoom")
        return true
    }

    override fun scrolled(amountX: Float, amountY: Float): Boolean {
        if (!cameraActive() || editing() || touchControls) return false
        if (ownerButton != null && ownerButton != Input.Buttons.MIDDLE && !isLeftSelectionDragActive()) return false
        val map = projection() ?: return false
        val ui = pointerPosition
            ?: liveScreenPointerProvider()?.let { (sx, sy) ->
                if (canTargetAt(sx, sy)) uiPoint(sx, sy) else null
            }?.also { pointerPosition = it }
            ?: map.mainBattlefieldCenterUi
        val validHover = if (map.overscrollFenceEnabled) {
            map.groundPoint(ui.x, ui.y, inclusiveEdges = true) != null
        } else {
            map.groundPoint(ui.x, ui.y, inclusiveEdges = true)?.let {
                it.x in 0.0..map.worldWidth && it.y in 0.0..map.worldHeight
            } == true
        }
        if (!validHover) return false
        val zoomSens = zoomSensitivityProvider().takeIf(Float::isFinite)?.coerceIn(UserSettings.MIN_SENSITIVITY, UserSettings.MAX_SENSITIVITY)?.toDouble() ?: 1.0
        if (smoothZoomEnabled && Gdx.graphics != null) {
            map.requestSmoothZoomAt(ui.x, ui.y, amountY.toDouble(), keepCenter = cameraFollowsUnit(), sensitivity = zoomSens)
        } else {
            map.zoomAt(ui.x, ui.y, amountY.toDouble(), keepCenter = cameraFollowsUnit(), sensitivity = zoomSens)
        }
        if (isLeftSelectionDragActive()) {
            gesture?.refreshAfterCameraChange(ui.x, ui.y)
        }
        recordCamera("zoom")
        return true
    }

    override fun keyDown(keycode: Int): Boolean {
        if (keycode in InGameHotkeyRegistry.reservedModifierKeys) {
            heldModifiers.add(keycode)
            return false
        }
        if (!active() || editing() || touchControls) return false
        val current = session() ?: return false

        if (keycode == Input.Keys.ESCAPE) {
            if (reconciledState() !== TargetSelectionState.Idle) {
                exitCurrentTargetState()
                changed()
                return true
            }
            if (globalBuildPanelOpen) {
                globalBuildPanelOpen = false
                modeRevision++
                changed()
                return true
            }
            if (current.selectedBlueprintId != null) {
                current.selectBlueprint(null)
                changed()
                return true
            }
            return false
        }

        if (current.isAllAiSpectator) {
            if (keycode == Input.Keys.GRAVE || keycode == Input.Keys.NUM_0) {
                if (current.setSpectatorPerspective(null)) {
                    onAudioCue(ClientUiSoundCue.UI_TAB_SWITCH)
                    changed()
                }
                return true
            }
            InGameHotkeyRegistry.controlGroupIndex(keycode)?.let { slotNum ->
                if (current.setSpectatorPerspectiveBySlot(slotNum - 1)) {
                    onAudioCue(ClientUiSoundCue.UI_TAB_SWITCH)
                    changed()
                }
                return true
            }
            when (InGameHotkeyRegistry.resolveDiscreteAction(keycode)) {
                InGameHotkeyAction.FOCUS_BASE -> {
                    val target = current.findHomeFocusPosition() ?: return false
                    projection()?.centerBattlefieldOn(target)
                    recordCamera("center-home")
                    return true
                }
                InGameHotkeyAction.TOGGLE_PAUSE -> return onTogglePause()
                InGameHotkeyAction.OPEN_MESSAGE_HISTORY -> return onOpenMessageHistory()
                else -> return false
            }
        }

        InGameHotkeyRegistry.controlGroupIndex(keycode)?.let { groupIdx ->
            group(groupIdx)
            return true
        }

        val action = InGameHotkeyRegistry.resolveDiscreteAction(keycode) ?: return false
        when (action) {
            InGameHotkeyAction.BUILD_TURRET_T1, InGameHotkeyAction.BUILD_LASER_DEFENCE -> {
                val buildType = if (action == InGameHotkeyAction.BUILD_TURRET_T1) "c_turret_t1" else "laserDefence"
                if (!heldActionKeys.add(keycode)) return true
                if (control() || shift() || alt()) return false
                val found = current.constructionActions.firstOrNull { it.typeId == buildType } ?: return false
                return beginConstruction(found.typeId)
            }
            InGameHotkeyAction.UPGRADE -> {
                if (!heldActionKeys.add(keycode)) return true
                if (control() || shift() || alt()) return false
                val upg = current.actionMenu.upgrades.singleOrNull()
                    ?.takeIf { it.kind == UpgradePresentationKind.ECONOMIC || current.actionMenu.upgrades.size == 1 }
                    ?: return false
                cancel()
                heldActionKeys.add(keycode)
                val res = current.upgrade(upg.actionKey)
                if (res is ActionResult.Accepted) {
                    onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                    if (current.lastUpgradePartialShortFunds) onPartialShortFunds()
                } else {
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                changed()
                return true
            }
            InGameHotkeyAction.ATTACK_MOVE -> {
                if (control() || !current.canAttackMove) return false
                if (!heldActionKeys.add(keycode)) return true
                onAudioCue(ClientUiSoundCue.UI_CLICK)
                return beginAttackMove()
            }
            InGameHotkeyAction.PATROL -> {
                if (!current.canPatrol) return false
                if (!heldActionKeys.add(keycode)) return true
                onAudioCue(ClientUiSoundCue.UI_CLICK)
                return beginPatrol()
            }
            InGameHotkeyAction.GUARD -> {
                if (control() || !current.canGuard) return false
                if (!heldActionKeys.add(keycode)) return true
                onAudioCue(ClientUiSoundCue.UI_CLICK)
                return beginGuard()
            }
            InGameHotkeyAction.STOP -> {
                cancel()
                current.stop()
                onAudioCue(ClientUiSoundCue.UI_CLICK)
                changed()
                return true
            }
            InGameHotkeyAction.HOLD_POSITION -> {
                if (control() || alt() || !current.canHoldPosition) return false
                if (!heldActionKeys.add(keycode)) return true
                cancel()
                heldActionKeys.add(keycode)
                current.holdPosition()
                onAudioCue(ClientUiSoundCue.UI_CLICK)
                changed()
                return true
            }
            InGameHotkeyAction.SELECT_IDLE_BUILDER -> {
                if (control() || alt()) return false
                if (!heldActionKeys.add(keycode)) return true
                val pos = current.selectNextIdleBuilder() ?: return false
                exitCurrentTargetState()
                projection()?.let { map ->
                    cameraTakeover("idle-builder")
                    map.centerBattlefieldOn(pos)
                    recordCamera("idle-builder")
                }
                onAudioCue(ClientUiSoundCue.UI_CLICK)
                changed()
                return true
            }
            InGameHotkeyAction.SELECT_ALL_COMBAT -> {
                if (control() || alt()) return false
                if (!heldActionKeys.add(keycode)) return true
                val count = current.selectAllCombatUnits()
                if (count > 0) {
                    exitCurrentTargetState()
                    onAudioCue(ClientUiSoundCue.UI_CLICK)
                    changed()
                    return true
                }
                return false
            }
            InGameHotkeyAction.FOCUS_BASE -> {
                if (control() || alt()) return false
                if (!heldActionKeys.add(keycode)) return true
                if (onFocusBase()) {
                    onAudioCue(ClientUiSoundCue.UI_CLICK)
                    return true
                }
                val pos = current.findHomeFocusPosition() ?: return false
                projection()?.let { map ->
                    cameraTakeover("home-focus")
                    map.centerBattlefieldOn(pos)
                    recordCamera("home-focus")
                }
                onAudioCue(ClientUiSoundCue.UI_CLICK)
                changed()
                return true
            }
            InGameHotkeyAction.CYCLE_PRIMARY -> {
                if (!heldActionKeys.add(keycode)) return true
                // ENG-P024-008: While in blueprint planning preview, Tab toggles desired upgraded tier <-> T1 base tier!
                if (toggleBlueprintForceBaseTier()) {
                    onAudioCue(ClientUiSoundCue.UI_CLICK)
                    return true
                }
                if (current.cyclePrimarySelection()) {
                    exitCurrentTargetState()
                    onAudioCue(ClientUiSoundCue.UI_CLICK)
                    changed()
                    return true
                }
                return false
            }
            InGameHotkeyAction.TOGGLE_GLOBAL_BUILD_PANEL -> {
                if (control() || alt()) return false
                if (!heldActionKeys.add(keycode)) return true
                return toggleGlobalBuildPanel()
            }
            InGameHotkeyAction.BLUEPRINT_PIPETTE -> {
                if (control() || alt()) return false
                if (!heldActionKeys.add(keycode)) return true
                return beginPipette(forceBaseTier = shift())
            }
            InGameHotkeyAction.BLUEPRINT_COPY_AREA -> {
                if (control() || alt()) return false
                if (!heldActionKeys.add(keycode)) return true
                return beginBlueprintCopyArea(forceBaseTier = shift())
            }
            InGameHotkeyAction.BLUEPRINT_REBUILD_MODE -> {
                if (control() || alt()) return false
                if (!heldActionKeys.add(keycode)) return true
                if (shift()) {
                    val curSt = reconciledState() as? TargetSelectionState.BlueprintRebuild
                    val useBaseTier = curSt?.forceBaseTier ?: true
                    return rebuildVisibleViewportRuins(forceBaseTier = useBaseTier)
                }
                return beginBlueprintRebuild(forceBaseTier = false)
            }
            InGameHotkeyAction.DELETE_SELECTED -> {
                if (control() || alt()) return false
                if (!heldActionKeys.add(keycode)) return true
                val res = current.deleteSelected() ?: return false
                if (res is ActionResult.Accepted) {
                    onAudioCue(ClientUiSoundCue.UI_QUEUE_REMOVE)
                    changed()
                    return true
                }
                onAudioCue(ClientUiSoundCue.UI_ERROR)
                return true
            }
            InGameHotkeyAction.TOGGLE_PAUSE -> {
                if (!heldActionKeys.add(keycode)) return true
                return onTogglePause()
            }
            InGameHotkeyAction.OPEN_MESSAGE_HISTORY -> {
                if (!heldActionKeys.add(keycode)) return true
                return onOpenMessageHistory()
            }
        }
    }

    override fun keyUp(keycode: Int): Boolean {
        if (keycode in InGameHotkeyRegistry.reservedModifierKeys) {
            heldModifiers.remove(keycode)
            return false
        }
        return heldActionKeys.remove(keycode)
    }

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
    fun confirmTouchPlacement(keepMode: Boolean): Boolean {
        if (!touchControls || !active()) return false
        val current = session() ?: return false
        val st = reconciledState()
        val effectiveKeep = keepMode && touchPlacementSupportsContinue
        when (st) {
            is TargetSelectionState.Construction -> {
                val line = touchLinePlacementPreview
                if (line != null) {
                    val valid = line.validItems
                    if (valid.isEmpty()) {
                        onPlacementWarning(UiStrings.get("touch.linePlaceAllBlocked"))
                        onAudioCue(ClientUiSoundCue.UI_ERROR)
                        changed()
                        return false
                    }
                    var totalAdded = 0
                    val baseAppend = shift() || effectiveKeep || touchPlacement.continuousSticky
                    for (idx in valid.indices) {
                        current.build(
                            typeId = st.typeId,
                            position = valid[idx].position,
                            append = baseAppend || idx > 0,
                            checkQueuedSelfOverlap = true,
                            clearSelectionOnSingle = false,
                        )
                        totalAdded += current.lastCommandBatch?.added ?: 0
                    }
                    if (totalAdded > 0) {
                        if (shift()) touchGestures.markQueueConsumed()
                        onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                        if (effectiveKeep) {
                            touchPlacement.onContinuousCommitted()
                        } else {
                            exitCurrentTargetState()
                        }
                        changed()
                        return true
                    }
                    onPlacementWarning(UiStrings.get("placeBlocked"))
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                    changed()
                    return false
                }
                val preview = constructionPreview
                if (preview == null || preview.state != PlacementState.CLEAR) {
                    val msgKey = if (preview?.state == PlacementState.UNEXPLORED) "unexploredArea" else "placeBlocked"
                    onPlacementWarning(UiStrings.get(msgKey))
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                    changed()
                    return false
                }
                val append = shift() || effectiveKeep || touchPlacement.continuousSticky
                current.build(
                    typeId = st.typeId,
                    position = preview.position,
                    append = append,
                    checkQueuedSelfOverlap = true,
                    clearSelectionOnSingle = false,
                )
                val added = current.lastCommandBatch?.added ?: 0
                if (added > 0) {
                    if (shift()) touchGestures.markQueueConsumed()
                    onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                    if (effectiveKeep) {
                        touchPlacement.onContinuousCommitted()
                    } else {
                        exitCurrentTargetState()
                    }
                    changed()
                    return true
                }
                onPlacementWarning(UiStrings.get("placeBlocked"))
                onAudioCue(ClientUiSoundCue.UI_ERROR)
                changed()
                return false
            }
            is TargetSelectionState.GlobalBlueprintPlacement -> {
                val effType = if (st.forceBaseTier) current.resolveBaseTierTypeId(st.desiredTypeId) else st.desiredTypeId
                val line = touchLinePlacementPreview
                val requests = if (line != null) {
                    line.validItems.map {
                        BlueprintPlacementRequest(effType, it.position, BlueprintRecruitmentScope.GLOBAL_PLAN)
                    }
                } else {
                    val preview = constructionPreview
                    if (preview != null && preview.state != PlacementState.BLOCKED) {
                        listOf(BlueprintPlacementRequest(effType, preview.position, BlueprintRecruitmentScope.GLOBAL_PLAN))
                    } else {
                        emptyList()
                    }
                }
                if (requests.isEmpty()) {
                    onPlacementWarning(UiStrings.get(if (line != null) "touch.linePlaceAllBlocked" else "placeBlocked"))
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                    changed()
                    return false
                }
                val res = current.placeBlueprints(requests)
                if (res is ActionResult.Accepted) {
                    onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                    if (effectiveKeep) {
                        touchPlacement.onContinuousCommitted()
                    } else {
                        exitCurrentTargetState()
                    }
                    changed()
                    return true
                }
                onPlacementWarning(UiStrings.get("placeBlocked"))
                onAudioCue(ClientUiSoundCue.UI_ERROR)
                changed()
                return false
            }
            is TargetSelectionState.BlueprintStampPaste -> {
                val preview = blueprintStampPreview
                val placements = preview?.toPlacementRequests().orEmpty()
                if (placements.isEmpty()) {
                    onPlacementWarning(UiStrings.get("placeBlocked"))
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                    changed()
                    return false
                }
                val res = current.placeBlueprints(placements)
                if (res is ActionResult.Accepted) {
                    onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                    if (effectiveKeep) {
                        touchPlacement.onContinuousCommitted()
                    } else {
                        exitCurrentTargetState()
                    }
                    changed()
                    return true
                }
                onPlacementWarning(UiStrings.get("placeBlocked"))
                onAudioCue(ClientUiSoundCue.UI_ERROR)
                changed()
                return false
            }
            is TargetSelectionState.GroundAction -> {
                val preview = groundActionPreview
                if (preview == null || !preview.valid) {
                    val reason = preview?.rejection?.let { UiStrings.rejectionReason(it) } ?: UiStrings.get("blocked")
                    preview?.rejection?.let { current.groundTargetRejected(it) }
                    onPlacementWarning(reason)
                    onAudioCue(ClientUiSoundCue.UI_ERROR)
                    changed()
                    return false
                }
                val res = if (st.name == "transport-unload-target") {
                    current.unloadAt(preview.position, append = shift())
                } else {
                    current.unitAction(st.name, target = preview.position)
                }
                if (res is ActionResult.Accepted) {
                    if (shift()) touchGestures.markQueueConsumed()
                    onAudioCue(if (st.name == "launchNuke") ClientUiSoundCue.ORDER_ATTACK_ALT else ClientUiSoundCue.ORDER_MOVE)
                    exitCurrentTargetState()
                    changed()
                    return true
                }
                onPlacementWarning(UiStrings.get("blocked"))
                onAudioCue(ClientUiSoundCue.UI_ERROR)
                changed()
                return false
            }
            else -> return false
        }
    }

    fun cancelTouchPlacement(): Boolean {
        if (!showTouchPlacementBar) return false
        exitCurrentTargetState()
        onAudioCue(ClientUiSoundCue.UI_CLICK)
        changed()
        return true
    }

    fun toggleTouchLinePlacement(): Boolean {
        if (!touchPlacementSupportsLine) return false
        val enabled = touchPlacement.toggleLineMode(supportsLine = true)
        onAudioCue(ClientUiSoundCue.UI_CLICK)
        changed()
        return enabled
    }

    fun clearTouchRally(): Boolean {
        if (!touchPlacementCanClearRally) return false
        val current = session() ?: return false
        val res = current.unitAction("setRally", cancelQueued = true)
        if (res is ActionResult.Accepted) {
            onAudioCue(ClientUiSoundCue.UI_QUEUE_REMOVE)
            exitCurrentTargetState()
            changed()
            return true
        }
        onAudioCue(ClientUiSoundCue.UI_ERROR)
        changed()
        return false
    }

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

    /** Single-building pipette (`Q` / `Shift+Q` or HUD copy button, `ENG-P024-008`). */
    fun beginPipette(forceBaseTier: Boolean = false, explicitTypeId: String? = null): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.isOpen) return false
        var pickedType: String? = explicitTypeId
        if (pickedType == null) {
            val hoverWorld = pointerPosition?.let { ui -> projection()?.toWorld(ui.x, ui.y) }
            if (hoverWorld != null) {
                val hitUnit = current.commandTargetAt(hoverWorld)?.let { id ->
                    current.unitById(id)?.takeIf { it.alive && it.ownerPlayerId == current.localPlayerId && current.isBuilding(it.typeId) }
                }
                pickedType = hitUnit?.typeId ?: current.blueprintAt(hoverWorld)?.desiredTypeId
            }
        }
        if (pickedType == null) {
            val selBp = current.selectedBlueprint
            if (selBp != null) {
                pickedType = selBp.desiredTypeId
            } else {
                val primary = current.unitById(current.selectedId)
                if (primary != null && primary.alive && primary.ownerPlayerId == current.localPlayerId && current.isBuilding(primary.typeId)) {
                    pickedType = primary.typeId
                }
            }
        }
        val targetType = pickedType?.takeIf { current.isBlueprintPlaceableType(it) } ?: return false
        return beginGlobalBlueprintPlacement(targetType, forceBaseTier = forceBaseTier)
    }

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

    /** Rebuilds all eligible destroyed own building wrecks currently visible inside the battlefield viewport (`Shift+R`). */
    fun rebuildVisibleViewportRuins(forceBaseTier: Boolean = false): Boolean {
        val current = session() ?: return false
        val map = projection() ?: return false
        if (!active() || editing() || !current.isOpen) return false
        val bfRight = map.mapArea.left + (map.mapArea.width - map.sidebarRightInset.coerceAtLeast(0.0)).coerceAtLeast(1.0)
        val topLeft = map.clippedWorld(map.mapArea.left, map.mapArea.bottom + map.mapArea.height) ?: Position(0.0, 0.0)
        val bottomRight = map.clippedWorld(bfRight, map.mapArea.bottom) ?: Position(map.worldWidth, map.worldHeight)
        val areaMin = Position(minOf(topLeft.x, bottomRight.x), minOf(topLeft.y, bottomRight.y))
        val areaMax = Position(maxOf(topLeft.x, bottomRight.x), maxOf(topLeft.y, bottomRight.y))
        val res = current.rebuildDestroyed(areaMin = areaMin, areaMax = areaMax, forceBaseTier = forceBaseTier)
        if (res is ActionResult.Accepted) {
            onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
            changed()
            return true
        }
        onAudioCue(ClientUiSoundCue.UI_ERROR)
        return false
    }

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

    fun group(index: Int) {
        if (!active() || editing()) return
        val current = session() ?: return
        val previousSelection = current.selectedIds.toSet()
        if (control()) {
            when {
                alt() -> current.stealGroup(index, appendToTarget = shift())
                shift() -> current.appendGroup(index)
                else -> current.saveGroup(index)
            }
            onAudioCue(ClientUiSoundCue.UI_CLICK)
        } else {
            current.recallGroup(index, shift())?.let {
                projection()?.let { map ->
                    cameraTakeover("group")
                    map.centerOn(it)
                    recordCamera("group")
                }
            }
            onAudioCue(ClientUiSoundCue.UI_CLICK)
        }
        if (current.selectedIds != previousSelection && reconciledState() !is TargetSelectionState.Patrol && reconciledState() !is TargetSelectionState.SandboxPickMode) {
            exitCurrentTargetState()
        }
        changed()
    }

    private fun recordCamera(reason: String) {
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

    private fun cancelGesture() {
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
