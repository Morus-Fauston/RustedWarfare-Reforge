package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandReceipt
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import kotlin.math.abs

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
    private val touchControls: Boolean = false,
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
) : InputAdapter() {
    private var gesture: MapGesture? = null
    private var ownerButton: Int? = null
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
    private enum class TacticalPressKind { ATTACK_MOVE, GUARD, ATTACK_TARGET }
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
        modeRevision++
        cancelGesture()
        when (prev) {
            TargetSelectionState.Idle -> Unit
            is TargetSelectionState.Construction -> evidence.record("construction-mode") { mapOf("active" to false) }
            is TargetSelectionState.AttackTarget -> evidence.record("attack-target-mode") { mapOf("active" to false) }
            is TargetSelectionState.AttackMove -> evidence.record("attack-move-mode") { mapOf("active" to false) }
            is TargetSelectionState.Guard -> evidence.record("guard-mode") { mapOf("active" to false) }
            is TargetSelectionState.Patrol -> evidence.record("patrol-mode") { mapOf("active" to false, "pointCount" to prev.pointCount) }
            is TargetSelectionState.Maintenance -> evidence.record(if (prev.repair) "repair-mode" else "reclaim-mode") { mapOf("active" to false) }
            is TargetSelectionState.GroundAction -> evidence.record("ground-action-mode") { mapOf("active" to false, "actionName" to prev.name) }
            is TargetSelectionState.SandboxPickMode -> evidence.record("sandbox-pick-mode") { mapOf("active" to false, "operation" to prev.mode.action) }
        }
    }

    private fun enterTargetState(next: TargetSelectionState) {
        if (targetState !== TargetSelectionState.Idle) {
            exitCurrentTargetState()
        } else {
            cancelGesture()
        }
        targetState = next
        modeRevision++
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

    internal val guardMoveModeForSync: Boolean
        get() = (targetState as? TargetSelectionState.Guard) != null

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
            val ui = pointerPosition ?: return null
            val map = projection() ?: return null
            val world = (if (name == "blink") map.groundPoint(ui.x, ui.y) else map.toWorld(ui.x, ui.y)) ?: return null
            return session()?.previewGroundAction(name, world)
        }

    val constructionPreview: ConstructionPreview?
        get() {
            val st = reconciledState() as? TargetSelectionState.Construction ?: return null
            val ui = pointerPosition ?: return null
            val world = projection()?.toWorld(ui.x, ui.y) ?: return null
            return st.session.previewConstruction(st.typeId, world)
        }

    val box: Pair<Position, Position>?
        get() = gesture?.box.takeIf { sandboxPress == null && tacticalPress == null }

    internal fun beginSandboxPick(mode: SandboxPick): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || touchControls || !current.canDeploy) return false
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
        Input.Keys.SHIFT_LEFT in heldModifiers || Input.Keys.SHIFT_RIGHT in heldModifiers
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
     * Right-click pathfinding on the HUD minimap (`ENG-P018-007`):
     * Dispatches move, Attack-Move, Patrol, or Guard to [worldTarget], honoring live `Shift` (`append`)
     * and `Alt` (`cohortEscort`) modifiers.
     */
    fun dispatchMinimapRightClick(worldTarget: Position): Boolean {
        val current = session() ?: return false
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
        if (!active() || pointer != 0 || !insideViewport(screenX, screenY)) return false
        val st = reconciledState()
        if (button == Input.Buttons.RIGHT && st !== TargetSelectionState.Idle) {
            // Right-click exits ANY active target selection mode cleanly.
            // In Construction mode, already Shift-queued BuildAction tasks remain intact on builders!
            exitCurrentTargetState()
            changed()
            return true
        }
        if (ownerButton != null) return false
        val current = session() ?: return false
        val map = projection() ?: return false
        val ui = uiPoint(screenX, screenY) ?: return false

        if (st is TargetSelectionState.GroundAction && st.name == "blink" && button == Input.Buttons.LEFT && map.groundPoint(ui.x, ui.y) != null) {
            pointerPosition = ui
            groundActionPress = st
            ownerButton = button
            changed()
            return true
        }

        val world = map.toWorld(ui.x, ui.y)
            ?: if (map.overscrollFenceEnabled && (button == Input.Buttons.MIDDLE || (button == Input.Buttons.LEFT && st === TargetSelectionState.Idle)) && map.groundPoint(ui.x, ui.y) != null) {
                map.clippedWorld(ui.x, ui.y)
            } else {
                null
            }
            ?: return false

        if (st is TargetSelectionState.SandboxPickMode && button == Input.Buttons.LEFT) {
            if (!canTargetAt(screenX, screenY)) return false
            if (st.receipt?.status == SandboxCommandStatus.QUEUED) return true
            val target = sandboxTarget(st, world)
            sandboxPress = SandboxPress(st, target)
            ownerButton = button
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
                changed()
                return true
            }
            is TargetSelectionState.Construction -> if (button == Input.Buttons.LEFT) {
                constructionPress = ConstructionPress(st, append)
                ownerButton = button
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
                changed()
                return true
            }
            is TargetSelectionState.Patrol -> if (button == Input.Buttons.LEFT) {
                patrolPress = PatrolPress(current.selectedIds.toSet(), st.pointCount > 0 || append, cohortEscort = alt())
                ownerButton = button
                changed()
                return true
            }
            else -> Unit
        }

        if (touchControls) {
            if (button == Input.Buttons.LEFT) current.tap(world) else current.command(world)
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
        changed()
        return true
    }

    override fun touchDragged(screenX: Int, screenY: Int, pointer: Int): Boolean {
        if (pointer != 0 || ownerButton == null) return false
        if (!active() || (ownerButton == Input.Buttons.MIDDLE && editing())) { cancel(); return true }
        val ownsPoint = constructionPress != null || reclaimPress != null || commandPress != null ||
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
        if (targetState is TargetSelectionState.Maintenance && reconciledState() !is TargetSelectionState.Maintenance) return false
        if (pointer != 0 || ownerButton != button) return false
        val current = session()
        val ui = uiPoint(screenX, screenY)
        if (!active() || current == null || ui == null) { cancel(); return true }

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
                            onAudioCue(ClientUiSoundCue.ORDER_ATTACK_ALT)
                            if (!press.append) exitCurrentTargetState()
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
            is MapIntent.Box -> current.selectBox(intent.start, intent.end, intent.mode, intent.selectionAtStart)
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

    override fun scrolled(amountX: Float, amountY: Float): Boolean {
        if (!active() || editing() || touchControls || ownerButton != null) return false
        val map = projection() ?: return false
        val ui = pointerPosition ?: return false
        val validHover = if (map.overscrollFenceEnabled) map.groundPoint(ui.x, ui.y) != null else map.toWorld(ui.x, ui.y) != null
        if (!validHover) return false
        val zoomSens = zoomSensitivityProvider().takeIf(Float::isFinite)?.coerceIn(UserSettings.MIN_SENSITIVITY, UserSettings.MAX_SENSITIVITY)?.toDouble() ?: 1.0
        map.zoomAt(ui.x, ui.y, amountY.toDouble(), keepCenter = cameraFollowsUnit(), sensitivity = zoomSens)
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
            return false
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
                if (res is ActionResult.Accepted) onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD) else onAudioCue(ClientUiSoundCue.UI_ERROR)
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
                if (current.cyclePrimarySelection()) {
                    exitCurrentTargetState()
                    onAudioCue(ClientUiSoundCue.UI_CLICK)
                    changed()
                    return true
                }
                return false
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

    private fun cancelGesture() {
        gesture?.cancel()
        gesture = null
        patrolPress = null
        tacticalPress = null
        commandPress = null
        constructionPress = null
        reclaimPress = null
        groundActionPress = null
        sandboxPress = null
        ownerButton = null
        pointerPosition = null
        selectShiftAtPress = false
        selectControlAtPress = false
    }

    fun cancel() {
        exitCurrentTargetState()
        heldActionKeys.clear()
        heldModifiers.clear()
    }

    companion object {
        const val DOUBLE_CLICK_WINDOW_MS: Long = 380L
        const val DOUBLE_CLICK_SLOP_PX: Int = 16
    }
}
