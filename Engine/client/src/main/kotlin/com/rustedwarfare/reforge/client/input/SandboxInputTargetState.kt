package com.rustedwarfare.reforge.client.input
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.FormationAssignmentStrategy
import com.rustedwarfare.reforge.core.sim.FormationShape
import com.rustedwarfare.reforge.core.sim.FormationSpacingTier
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
import com.rustedwarfare.reforge.core.sim.SandboxCommandReceipt
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.tactics.FormationPlanResult
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.session.*

/** Visual category for active battlefield planning drag rectangles. */
internal enum class BlueprintDragBoxKind {
    COPY_AREA,
    REBUILD_AREA,
    CANCEL_AREA,
}

/**
 * Single explicit target-selection state machine for battlefield pointer interaction.
 *
 * Every targeting mode shares deterministic ownership validation, `Esc` / right-click exit
 * semantics, and `modeRevision` invalidation. In [Construction], right-click exits ONLY the
 * placement targeting mode while preserving any `Shift`-queued `BuildAction` tasks already
 * submitted to builders.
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

    data class FormationDeploy(
        val session: SandboxSession,
        val revision: Long,
        val members: Set<String>,
        val shape: FormationShape = FormationShape.LINE,
        val spacingTier: FormationSpacingTier = FormationSpacingTier.STANDARD,
        val assignmentStrategy: FormationAssignmentStrategy = FormationAssignmentStrategy.ROLE_LAYERED,
        val orderKind: UnitTaskKind = UnitTaskKind.MOVE,
        val flipped180: Boolean = false,
        val anchorWorld: Position? = null,
        val dragEndWorld: Position? = null,
        val preview: FormationPlanResult? = null,
    ) : TargetSelectionState

    data class RallyWait(
        val session: SandboxSession,
        val revision: Long,
        val members: Set<String>,
        val tier: RallyThresholdTier = RallyThresholdTier.STANDARD_85,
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

    /** Global single-building blueprint placement (`B` panel or `Q` pipette). */
    data class GlobalBlueprintPlacement(
        val session: SandboxSession,
        val desiredTypeId: String,
        val forceBaseTier: Boolean = false,
    ) : TargetSelectionState

    /** Area-copy selection step (`C`). */
    data class BlueprintCopyArea(
        val session: SandboxSession,
        val forceBaseTier: Boolean = false,
    ) : TargetSelectionState

    /** Composite blueprint stamp hover & paste step (`C` -> paste). */
    data class BlueprintStampPaste(
        val session: SandboxSession,
        val template: BlueprintStampTemplate,
        val forceBaseTier: Boolean = false,
    ) : TargetSelectionState

    /** Destroyed-ruin highlight & click/box rebuild mode (`R`). */
    data class BlueprintRebuild(
        val session: SandboxSession,
        val forceBaseTier: Boolean = false,
    ) : TargetSelectionState

    /** Click/drag blueprint cancellation tool (touch/button mirror of `Alt+Right-Drag`). */
    data class BlueprintCancelArea(
        val session: SandboxSession,
    ) : TargetSelectionState
}

internal data class PatrolPress(val members: Set<String>, val append: Boolean, val cohortEscort: Boolean = false)

internal enum class TacticalPressKind { ATTACK_MOVE, GUARD, ATTACK_TARGET, FORMATION_MOVE }

internal data class TacticalTargetPress(
    val session: SandboxSession,
    val revision: Long,
    val members: Set<String>,
    val modeRevision: Long,
    val append: Boolean,
    val cohortEscort: Boolean,
    val kind: TacticalPressKind,
    val wardIdAtPress: String?,
)

internal data class CommandPress(
    val session: SandboxSession,
    val revision: Long,
    val members: Set<String>,
    val modeRevision: Long,
    val targetId: String?,
    val append: Boolean,
    val cohortEscort: Boolean = false,
)

internal data class ConstructionPress(val stateAtPress: TargetSelectionState.Construction, val append: Boolean)

internal data class ReclaimPress(val stateAtPress: TargetSelectionState.Maintenance, val targetId: String?, val append: Boolean)

internal data class SandboxPress(val owner: TargetSelectionState.SandboxPickMode, val targetId: String?)

internal data class BlueprintAreaPress(
    val session: SandboxSession,
    val kind: BlueprintDragBoxKind,
    val uiStart: Position,
    val worldStart: Position,
    var uiCurrent: Position,
    var worldCurrent: Position,
    var dragged: Boolean = false,
)

internal data class AltRightPress(
    val session: SandboxSession,
    val stateAtPress: TargetSelectionState,
    val uiStart: Position,
    val worldStart: Position,
    var uiCurrent: Position,
    var worldCurrent: Position,
    var dragged: Boolean = false,
    val commandFallback: CommandPress?,
)

internal data class GlobalBlueprintPress(
    val stateAtPress: TargetSelectionState.GlobalBlueprintPlacement,
    val append: Boolean,
)

internal data class StampPastePress(
    val stateAtPress: TargetSelectionState.BlueprintStampPaste,
    val append: Boolean,
)

internal data class FormationDeployPress(
    val session: SandboxSession,
    val revision: Long,
    val members: Set<String>,
    val modeRevision: Long,
    val append: Boolean,
    val anchorWorld: Position,
    var currentWorld: Position,
    var dragged: Boolean = false,
)

internal data class RallyWaitPress(
    val session: SandboxSession,
    val revision: Long,
    val members: Set<String>,
    val modeRevision: Long,
    val append: Boolean,
)

internal fun SandboxInput.isTouchPlacementState(st: TargetSelectionState): Boolean =
    st is TargetSelectionState.Construction ||
        st is TargetSelectionState.GlobalBlueprintPlacement ||
        st is TargetSelectionState.BlueprintStampPaste ||
        st is TargetSelectionState.GroundAction

internal fun SandboxInput.sandboxTarget(owner: TargetSelectionState.SandboxPickMode, point: Position): String? =
    if (owner.mode is SandboxPick.Spawn) null
    else owner.session.sandboxPickTargetAt(point, requiresHealth = owner.mode is SandboxPick.Health)

internal fun SandboxInput.mode(): SelectionMode = if (shift()) SelectionMode.ADD else SelectionMode.REPLACE

internal fun SandboxInput.canTargetAt(x: Int, y: Int): Boolean = isInsideViewport(x, y) && isBattlefieldAt(x, y)

internal fun SandboxInput.maintenanceTargetAt(current: SandboxSession, repair: Boolean, world: Position): String? =
    if (repair) current.repairTargetAt(world) else current.reclaimTargetAt(world)

internal fun SandboxInput.submitMaintenance(current: SandboxSession, repair: Boolean, target: String, append: Boolean) =
    if (repair) current.repair(target, append) else current.reclaim(target, append)

/**
 * Minimap target-tap, touch long-press order, and desktop right-click order dispatcher
 * extracted from [SandboxInput].
 */
internal class SandboxInputMinimapBridge(private val input: SandboxInput) {
    val hasMinimapTargetAction: Boolean
        get() = when (input.reconciledState()) {
            is TargetSelectionState.AttackMove,
            is TargetSelectionState.FormationMove,
            is TargetSelectionState.Patrol,
            is TargetSelectionState.Guard,
            is TargetSelectionState.GroundAction,
            -> true
            else -> false
        }

    fun dispatchMinimapTargetTap(worldTarget: Position): Boolean {
        val current = input.currentSession() ?: return false
        if (current.isAllAiSpectator || !input.isActive() || !current.isOpen) return false
        val st = input.reconciledState()
        val append = input.shift()
        return when (st) {
            is TargetSelectionState.AttackMove -> {
                val res = current.attackMove(worldTarget, append = append, cohortEscort = false, members = current.selectedIds)
                val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                if (accepted > 0) {
                    if (input.isTouchControls && input.touchGestures.queueActive) input.touchGestures.markQueueConsumed()
                    input.onAudioCue(ClientUiSoundCue.ORDER_ATTACK_ALT)
                    if (!append) input.exitCurrentTargetState()
                } else {
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                input.notifyChanged()
                true
            }
            is TargetSelectionState.FormationMove -> {
                val res = current.move(worldTarget, cohortEscort = true, append = append)
                val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                if (accepted > 0) {
                    if (input.isTouchControls && input.touchGestures.queueActive) input.touchGestures.markQueueConsumed()
                    input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                    input.exitCurrentTargetState()
                } else {
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                input.notifyChanged()
                true
            }
            is TargetSelectionState.Patrol -> {
                val res = current.patrol(worldTarget, append = st.pointCount > 0 || append, members = current.selectedIds, cohortEscort = false)
                if (res != null) {
                    if (input.isTouchControls && input.touchGestures.queueActive) input.touchGestures.markQueueConsumed()
                    input.replaceTargetState(st.copy(pointCount = st.pointCount + 1))
                    input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                } else {
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                input.notifyChanged()
                true
            }
            is TargetSelectionState.Guard -> {
                val res = current.guard(targetPosition = worldTarget, append = append, cohortEscort = false, members = current.selectedIds)
                val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                if (accepted > 0) {
                    if (input.isTouchControls && input.touchGestures.queueActive) input.touchGestures.markQueueConsumed()
                    input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                    if (!append) input.exitCurrentTargetState()
                } else {
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                input.notifyChanged()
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
                        input.notifyPlacementWarning(reason)
                        input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                        input.notifyChanged()
                        return true
                    }
                    current.unitAction(st.name, target = preview.position)
                }
                val accepted = res is ActionResult.Accepted
                if (accepted) {
                    input.onAudioCue(
                        when (st.name) {
                            "launchNuke" -> ClientUiSoundCue.ORDER_ATTACK
                            else -> ClientUiSoundCue.ORDER_MOVE
                        },
                    )
                    input.touchPlacement.reset()
                    input.exitCurrentTargetState()
                } else {
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                input.notifyChanged()
                true
            }
            else -> false
        }
    }

    fun dispatchMinimapLongPressOrder(worldTarget: Position): Boolean {
        val current = input.currentSession() ?: return false
        if (current.isAllAiSpectator || !input.isActive() || !current.isOpen) return false
        if (input.reconciledState() !== TargetSelectionState.Idle) return false
        if (current.selectedIds.isEmpty()) return false
        val unitsById = current.frame.unitsById
        val selectedOwn = current.selectedIds.mapNotNull { unitsById[it] }.filter { it.alive && it.ownerPlayerId == current.localPlayerId }
        if (selectedOwn.isEmpty()) return false
        val anyMobile = selectedOwn.any { !current.isBuilding(it.typeId) }
        if (!anyMobile) {
            if (!current.hasRallyCapableFactorySelected) return false
            val res = current.unitAction("setRally", target = worldTarget)
            val ok = res is ActionResult.Accepted
            input.onAudioCue(if (ok) ClientUiSoundCue.ORDER_MOVE else ClientUiSoundCue.UI_ERROR)
            input.notifyChanged()
            return ok
        }
        val append = input.shift()
        val res = current.move(worldTarget, cohortEscort = false, append = append)
        val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
        if (accepted > 0) {
            if (input.isTouchControls && input.touchGestures.queueActive) input.touchGestures.markQueueConsumed()
            input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
        } else {
            input.onAudioCue(ClientUiSoundCue.UI_ERROR)
        }
        input.notifyChanged()
        return accepted > 0
    }

    fun canDispatchMinimapLongPressOrder(): Boolean {
        val current = input.currentSession() ?: return false
        if (current.isAllAiSpectator || !input.isActive() || !current.isOpen) return false
        if (input.reconciledState() !== TargetSelectionState.Idle) return false
        if (current.selectedIds.isEmpty()) return false
        val unitsById = current.frame.unitsById
        val selectedOwn = current.selectedIds.mapNotNull { unitsById[it] }.filter { it.alive && it.ownerPlayerId == current.localPlayerId }
        if (selectedOwn.isEmpty()) return false
        return selectedOwn.any { !current.isBuilding(it.typeId) } || current.hasRallyCapableFactorySelected
    }

    fun dispatchMinimapRightClick(worldTarget: Position): Boolean {
        val current = input.currentSession() ?: return false
        if (current.isAllAiSpectator) return false
        if (!input.isActive() || !current.isOpen || current.selectedIds.isEmpty()) return false
        val append = input.shift()
        val escort = input.alt()
        val st = input.reconciledState()
        return when (st) {
            is TargetSelectionState.AttackMove -> {
                val res = current.attackMove(worldTarget, append = append, cohortEscort = escort, members = current.selectedIds)
                val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                if (accepted > 0) {
                    input.onAudioCue(ClientUiSoundCue.ORDER_ATTACK_ALT)
                    if (!append) input.exitCurrentTargetState()
                } else {
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                input.notifyChanged()
                accepted > 0
            }
            is TargetSelectionState.Patrol -> {
                val res = current.patrol(worldTarget, append = st.pointCount > 0 || append, members = current.selectedIds, cohortEscort = escort)
                if (res != null) {
                    input.replaceTargetState(st.copy(pointCount = st.pointCount + 1))
                    input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                    input.notifyChanged()
                    true
                } else {
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                    false
                }
            }
            is TargetSelectionState.Guard -> {
                val res = current.guard(targetPosition = worldTarget, append = append, cohortEscort = escort, members = current.selectedIds)
                val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                if (accepted > 0) {
                    input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                    if (!append) input.exitCurrentTargetState()
                } else {
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                input.notifyChanged()
                accepted > 0
            }
            is TargetSelectionState.FormationMove -> {
                val res = current.move(worldTarget, cohortEscort = true, append = append)
                val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                if (accepted > 0) {
                    if (input.isTouchControls && input.touchGestures.queueActive) input.touchGestures.markQueueConsumed()
                    input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                    input.exitCurrentTargetState()
                } else {
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                input.notifyChanged()
                accepted > 0
            }
            else -> {
                if (st !== TargetSelectionState.Idle) input.exitCurrentTargetState()
                val res = current.move(worldTarget, cohortEscort = escort, append = append)
                val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                if (accepted > 0) {
                    input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                } else {
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                input.notifyChanged()
                accepted > 0
            }
        }
    }
}
