package com.rustedwarfare.reforge.client.input

import com.badlogic.gdx.Input
import com.rustedwarfare.reforge.client.audio.ClientUiSoundCue
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.FormationAssignmentStrategy
import com.rustedwarfare.reforge.core.sim.FormationShape
import com.rustedwarfare.reforge.core.sim.FormationSpacingTier
import com.rustedwarfare.reforge.core.sim.FormationSpec
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.tactics.FormationPlanResult
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Coordinates explicit formation deployment (`F` / HUD button) and rally-wait (`V` / HUD button)
 * input state, drag-heading preview calculation, PC hotkey toggles, and Android touch confirmation.
 * Normal `Idle` right-click/drag is never intercepted here.
 */
internal class FormationInputCoordinator(private val input: SandboxInput) {

    fun beginFormationDeploy(): Boolean {
        val current = input.currentSession() ?: return false
        if (!input.isActive() || input.isEditing() || (!current.canCohortCommand && !current.canFormationMove) || current.selectedIds.isEmpty()) {
            return false
        }
        val state = TargetSelectionState.FormationDeploy(
            session = current,
            revision = current.selectionRevision,
            members = current.selectedIds.toSet(),
        )
        input.enterTargetState(state)
        input.clientEvidence.record("formation-deploy-mode") { mapOf("active" to true) }
        input.notifyChanged()
        return true
    }

    fun cancelFormationDeploy() {
        if (input.reconciledState() !is TargetSelectionState.FormationDeploy) return
        input.exitCurrentTargetState()
        input.notifyChanged()
    }

    fun beginRallyWait(tier: RallyThresholdTier = RallyThresholdTier.STANDARD_85): Boolean {
        val current = input.currentSession() ?: return false
        if (!input.isActive() || input.isEditing() || (!current.canCohortCommand && !current.canFormationMove) || current.selectedIds.isEmpty()) {
            return false
        }
        input.enterTargetState(
            TargetSelectionState.RallyWait(
                session = current,
                revision = current.selectionRevision,
                members = current.selectedIds.toSet(),
                tier = tier,
            ),
        )
        input.clientEvidence.record("rally-wait-mode") { mapOf("active" to true, "tier" to tier.name) }
        input.notifyChanged()
        return true
    }

    fun cancelRallyWait() {
        if (input.reconciledState() !is TargetSelectionState.RallyWait) return
        input.exitCurrentTargetState()
        input.notifyChanged()
    }

    fun releasePendingFullRally(): Boolean {
        val current = input.currentSession() ?: return false
        val missionId = current.pendingFullRallyMissionId() ?: return false
        val res = current.releaseRally(missionId)
        if (res is ActionResult.Accepted) {
            input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
            input.notifyChanged()
            return true
        }
        input.onAudioCue(ClientUiSoundCue.UI_ERROR)
        return false
    }

    fun handleModeKeyDown(keycode: Int): Boolean {
        return when (val st = input.reconciledState()) {
            is TargetSelectionState.FormationDeploy -> handleFormationDeployKey(st, keycode)
            is TargetSelectionState.RallyWait -> handleRallyWaitKey(st, keycode)
            else -> false
        }
    }

    private fun handleFormationDeployKey(st: TargetSelectionState.FormationDeploy, keycode: Int): Boolean {
        val next = when (keycode) {
            Input.Keys.A -> {
                if (input.control() || !st.session.canAttackMove) return false
                val nextKind = if (st.orderKind == UnitTaskKind.ATTACK_MOVE) UnitTaskKind.MOVE else UnitTaskKind.ATTACK_MOVE
                st.copy(orderKind = nextKind)
            }
            Input.Keys.P -> {
                if (input.control() || !st.session.canPatrol) return false
                val nextKind = if (st.orderKind == UnitTaskKind.PATROL) UnitTaskKind.MOVE else UnitTaskKind.PATROL
                st.copy(orderKind = nextKind)
            }
            Input.Keys.R -> {
                if (input.control()) return false
                recomputePreview(st.copy(flipped180 = !st.flipped180))
            }
            Input.Keys.TAB -> {
                val nextTier = nextSpacingTier(st.spacingTier)
                recomputePreview(st.copy(spacingTier = nextTier))
            }
            Input.Keys.NUM_1 -> {
                if (input.control() || input.alt()) return false
                recomputePreview(st.copy(spacingTier = FormationSpacingTier.TIGHT))
            }
            Input.Keys.NUM_2 -> {
                if (input.control() || input.alt()) return false
                recomputePreview(st.copy(spacingTier = FormationSpacingTier.STANDARD))
            }
            Input.Keys.NUM_3 -> {
                if (input.control() || input.alt()) return false
                recomputePreview(st.copy(spacingTier = FormationSpacingTier.LOOSE))
            }
            Input.Keys.M -> {
                if (input.control()) return false
                val nextStrategy = if (st.assignmentStrategy == FormationAssignmentStrategy.ROLE_LAYERED) {
                    FormationAssignmentStrategy.NEAREST_MIN_CROSS
                } else {
                    FormationAssignmentStrategy.ROLE_LAYERED
                }
                recomputePreview(st.copy(assignmentStrategy = nextStrategy))
            }
            Input.Keys.N -> {
                if (input.control()) return false
                val nextShape = nextFormationShape(st.shape)
                recomputePreview(st.copy(shape = nextShape))
            }
            else -> return false
        }
        if (!input.heldActionKeys.add(keycode)) return true
        input.replaceTargetState(next)
        input.onAudioCue(ClientUiSoundCue.UI_CLICK)
        input.notifyChanged()
        return true
    }

    private fun handleRallyWaitKey(st: TargetSelectionState.RallyWait, keycode: Int): Boolean {
        if (input.control() || input.alt()) return false
        val nextTier = when (keycode) {
            Input.Keys.TAB, Input.Keys.V -> nextRallyTier(st.tier)
            Input.Keys.NUM_1 -> RallyThresholdTier.FAST_60
            Input.Keys.NUM_2 -> RallyThresholdTier.STANDARD_85
            Input.Keys.NUM_3 -> RallyThresholdTier.FULL_100
            else -> return false
        }
        if (!input.heldActionKeys.add(keycode)) return true
        input.replaceTargetState(st.copy(tier = nextTier))
        input.clientEvidence.record("rally-wait-tier") { mapOf("tier" to nextTier.name) }
        input.onAudioCue(ClientUiSoundCue.UI_CLICK)
        input.notifyChanged()
        return true
    }

    fun cycleRallyTier(): Boolean {
        val st = input.reconciledState() as? TargetSelectionState.RallyWait ?: return false
        val nextTier = nextRallyTier(st.tier)
        input.replaceTargetState(st.copy(tier = nextTier))
        input.clientEvidence.record("rally-wait-tier") { mapOf("tier" to nextTier.name) }
        input.onAudioCue(ClientUiSoundCue.UI_CLICK)
        input.notifyChanged()
        return true
    }

    fun selectRallyTier(tier: RallyThresholdTier): Boolean {
        val st = input.reconciledState() as? TargetSelectionState.RallyWait ?: return false
        input.replaceTargetState(st.copy(tier = tier))
        input.clientEvidence.record("rally-wait-tier") { mapOf("tier" to tier.name) }
        input.onAudioCue(ClientUiSoundCue.UI_CLICK)
        input.notifyChanged()
        return true
    }

    fun flip180(): Boolean {
        val st = input.reconciledState() as? TargetSelectionState.FormationDeploy ?: return false
        input.replaceTargetState(recomputePreview(st.copy(flipped180 = !st.flipped180)))
        input.onAudioCue(ClientUiSoundCue.UI_CLICK)
        input.notifyChanged()
        return true
    }

    fun cycleSpacing(): Boolean {
        val st = input.reconciledState() as? TargetSelectionState.FormationDeploy ?: return false
        input.replaceTargetState(recomputePreview(st.copy(spacingTier = nextSpacingTier(st.spacingTier))))
        input.onAudioCue(ClientUiSoundCue.UI_CLICK)
        input.notifyChanged()
        return true
    }

    fun confirmTouchFormation(): Boolean {
        val st = input.reconciledState() as? TargetSelectionState.FormationDeploy ?: return false
        val preview = st.preview ?: return false
        val anchor = st.anchorWorld ?: return false
        if (preview.assignments.none { it.reachable }) {
            input.onAudioCue(ClientUiSoundCue.UI_ERROR)
            return false
        }
        val spec = buildSpec(st, anchor)
        val append = input.shift() || input.touchGestures.queueActive
        val res = st.session.deployFormation(
            spec = spec,
            orderKind = st.orderKind,
            append = append,
            cohortEscort = true,
            members = st.members,
        )
        val accepted = if (res == null) 0 else (st.session.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0)
        if (accepted > 0) {
            if (input.isTouchControls && append) input.touchGestures.markQueueConsumed()
            input.onAudioCue(
                if (st.orderKind == UnitTaskKind.ATTACK_MOVE) ClientUiSoundCue.ORDER_ATTACK_ALT else ClientUiSoundCue.ORDER_MOVE,
            )
            if (!append) input.exitCurrentTargetState()
            input.notifyChanged()
            return true
        }
        input.onAudioCue(ClientUiSoundCue.UI_ERROR)
        return false
    }

    fun onPointerDown(
        current: SandboxSession,
        st: TargetSelectionState,
        pointer: Int,
        button: Int,
        world: Position,
        append: Boolean,
    ): Boolean {
        return when (st) {
            is TargetSelectionState.FormationDeploy -> {
                val updated = recomputePreview(
                    st.copy(
                        anchorWorld = world,
                        dragEndWorld = world,
                    ),
                )
                input.replaceTargetState(updated)
                input.formationDeployPress = FormationDeployPress(
                    session = current,
                    revision = current.selectionRevision,
                    members = st.members,
                    modeRevision = input.modeRevision,
                    append = append,
                    anchorWorld = world,
                    currentWorld = world,
                )
                input.ownerButton = button
                input.ownerPointer = pointer
                input.notifyChanged()
                true
            }
            is TargetSelectionState.RallyWait -> {
                input.rallyWaitPress = RallyWaitPress(
                    session = current,
                    revision = current.selectionRevision,
                    members = st.members,
                    modeRevision = input.modeRevision,
                    append = append,
                )
                input.ownerButton = button
                input.ownerPointer = pointer
                input.notifyChanged()
                true
            }
            else -> false
        }
    }

    fun onPointerDragged(press: FormationDeployPress, world: Position): Boolean {
        press.currentWorld = world
        if (!press.dragged && hypot(world.x - press.anchorWorld.x, world.y - press.anchorWorld.y) >= DRAG_HEADING_MIN_WORLD) {
            press.dragged = true
        }
        val st = input.reconciledState() as? TargetSelectionState.FormationDeploy ?: return false
        val updated = recomputePreview(
            st.copy(
                anchorWorld = press.anchorWorld,
                dragEndWorld = world,
            ),
        )
        input.replaceTargetState(updated)
        input.notifyChanged()
        return true
    }

    fun onPointerUp(press: FormationDeployPress, screenX: Int, screenY: Int, ui: Position): Boolean {
        val current = input.currentSession()
        val st = input.reconciledState() as? TargetSelectionState.FormationDeploy
        if (current == null || st == null || !input.isActive() ||
            current !== press.session ||
            current.selectionRevision != press.revision ||
            input.modeRevision != press.modeRevision
        ) {
            input.cancelGesture()
            input.notifyChanged()
            return true
        }
        val map = input.currentProjection()
        val endWorld = if (input.canTargetAt(screenX, screenY)) map?.toWorld(ui.x, ui.y) else press.currentWorld
        val updated = recomputePreview(
            st.copy(
                anchorWorld = press.anchorWorld,
                dragEndWorld = endWorld ?: press.currentWorld,
            ),
        )
        input.replaceTargetState(updated)
        if (input.isTouchControls) {
            // Touch keeps preview active until user taps [✓] confirm (or [×] cancel) on TouchPlacementActionBar.
            input.cancelGesture()
            input.notifyChanged()
            return true
        }
        val preview = updated.preview
        if (preview != null && preview.assignments.any { it.reachable }) {
            val spec = buildSpec(updated, press.anchorWorld)
            val res = current.deployFormation(
                spec = spec,
                orderKind = updated.orderKind,
                append = press.append,
                cohortEscort = true,
                members = press.members,
            )
            val accepted = if (res == null) 0 else (current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0)
            if (accepted > 0) {
                input.onAudioCue(
                    if (updated.orderKind == UnitTaskKind.ATTACK_MOVE) ClientUiSoundCue.ORDER_ATTACK_ALT else ClientUiSoundCue.ORDER_MOVE,
                )
                if (!press.append) input.exitCurrentTargetState()
            } else {
                input.onAudioCue(ClientUiSoundCue.UI_ERROR)
            }
        } else {
            input.onAudioCue(ClientUiSoundCue.UI_ERROR)
        }
        input.cancelGesture()
        input.notifyChanged()
        return true
    }

    fun onRallyUp(press: RallyWaitPress, screenX: Int, screenY: Int, ui: Position): Boolean {
        val current = input.currentSession()
        val st = input.reconciledState() as? TargetSelectionState.RallyWait
        val point = if (input.canTargetAt(screenX, screenY)) input.currentProjection()?.toWorld(ui.x, ui.y) else null
        if (current != null &&
            st != null &&
            point != null &&
            input.isActive() &&
            current === press.session &&
            current.selectionRevision == press.revision &&
            input.modeRevision == press.modeRevision
        ) {
            val res = current.rallyWait(
                position = point,
                tier = st.tier,
                append = press.append,
                cohortEscort = true,
                members = press.members,
            )
            val accepted = if (res == null) 0 else (current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0)
            if (accepted > 0) {
                if (input.isTouchControls && press.append) input.touchGestures.markQueueConsumed()
                input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                if (!press.append) input.exitCurrentTargetState()
            } else {
                input.onAudioCue(ClientUiSoundCue.UI_ERROR)
            }
        }
        input.cancelGesture()
        input.notifyChanged()
        return true
    }

    private fun recomputePreview(st: TargetSelectionState.FormationDeploy): TargetSelectionState.FormationDeploy {
        val anchor = st.anchorWorld ?: return st.copy(preview = null)
        val spec = buildSpec(st, anchor)
        val plan: FormationPlanResult = st.session.previewFormation(spec, st.members)
        return st.copy(preview = plan)
    }

    private fun buildSpec(st: TargetSelectionState.FormationDeploy, anchor: Position): FormationSpec {
        val dragEnd = st.dragEndWorld
        val (lineStart, lineEnd) = if (dragEnd != null && hypot(dragEnd.x - anchor.x, dragEnd.y - anchor.y) >= DRAG_HEADING_MIN_WORLD) {
            anchor to dragEnd
        } else {
            val headingRad = Math.toRadians(defaultHeadingFromSquadCentroid(st.session, st.members, anchor))
            val rightX = kotlin.math.cos(headingRad)
            val rightY = kotlin.math.sin(headingRad)
            val halfSpan = 60.0
            Position(anchor.x - rightX * halfSpan, anchor.y - rightY * halfSpan) to
                Position(anchor.x + rightX * halfSpan, anchor.y + rightY * halfSpan)
        }
        return FormationSpec(
            lineStart = lineStart,
            lineEnd = lineEnd,
            shape = st.shape,
            spacing = st.spacingTier,
            assignment = st.assignmentStrategy,
            flipFacing = st.flipped180,
        )
    }

    private fun defaultHeadingFromSquadCentroid(session: SandboxSession, members: Set<String>, anchor: Position): Double {
        var sx = 0.0
        var sy = 0.0
        var count = 0
        for (id in members) {
            val u = session.unitsById[id] ?: continue
            if (!u.alive) continue
            sx += u.position.x
            sy += u.position.y
            count++
        }
        if (count == 0) return 0.0
        val cx = sx / count
        val cy = sy / count
        return if (hypot(anchor.x - cx, anchor.y - cy) >= 4.0) {
            // ScreenPlane heading in degrees: 0° = North (0,-1), 90° = East (1,0).
            ((Math.toDegrees(atan2(anchor.x - cx, -(anchor.y - cy))) % 360.0) + 360.0) % 360.0
        } else {
            0.0
        }
    }

    companion object {
        private const val DRAG_HEADING_MIN_WORLD = 12.0

        private fun nextSpacingTier(cur: FormationSpacingTier): FormationSpacingTier = when (cur) {
            FormationSpacingTier.TIGHT -> FormationSpacingTier.STANDARD
            FormationSpacingTier.STANDARD -> FormationSpacingTier.LOOSE
            FormationSpacingTier.LOOSE -> FormationSpacingTier.TIGHT
        }

        private fun nextFormationShape(cur: FormationShape): FormationShape = when (cur) {
            FormationShape.LINE -> FormationShape.COLUMN
            FormationShape.COLUMN -> FormationShape.RECTANGLE
            FormationShape.RECTANGLE -> FormationShape.LINE
        }

        private fun nextRallyTier(cur: RallyThresholdTier): RallyThresholdTier = when (cur) {
            RallyThresholdTier.FAST_60 -> RallyThresholdTier.STANDARD_85
            RallyThresholdTier.STANDARD_85 -> RallyThresholdTier.FULL_100
            RallyThresholdTier.FULL_100 -> RallyThresholdTier.FAST_60
        }
    }
}
