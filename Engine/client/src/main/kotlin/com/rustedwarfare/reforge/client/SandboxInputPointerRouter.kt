package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Battlefield pointer-down, pointer-drag, hover, scroll-zoom, desktop click-selection, and
 * touch smart-tap router extracted from [SandboxInput].
 */
internal class SandboxInputPointerRouter(private val input: SandboxInput) {
    fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (pointer < 0 || (!input.isTouchControls && pointer != 0) || !input.isInsideViewport(screenX, screenY)) return false
        if (button == Input.Buttons.MIDDLE) {
            if (!input.isCameraActive() || input.isEditing() || input.isTouchControls || input.ownerButton != null) return false
            val current = input.currentSession() ?: return false
            val map = input.currentProjection() ?: return false
            val ui = input.toUiPoint(screenX, screenY) ?: return false
            val world = map.toWorld(ui.x, ui.y)
                ?: (if (map.overscrollFenceEnabled && map.groundPoint(ui.x, ui.y) != null) map.clippedWorld(ui.x, ui.y) else null)
                ?: return false
            input.pointerPosition = ui
            input.clientEvidence.record("pointer") {
                mapOf(
                    "screenX" to screenX, "screenY" to screenY,
                    "uiX" to ui.x, "uiY" to ui.y, "world" to world.fields(), "button" to button,
                    "selectionRevision" to current.selectionRevision, "selectionAtPress" to current.selectedIds.sorted(),
                    "append" to input.shift(),
                    "mode" to "pan",
                    "typeId" to input.constructionTypeId,
                    "targetUnitId" to current.commandTargetAt(world),
                )
            }
            val started = MapGesture(map).takeIf { it.begin(ui.x, ui.y, MapButton.PAN, input.mode(), current.selectedIds) } ?: return false
            input.gesture = started
            input.ownerButton = button
            input.ownerPointer = pointer
            input.notifyChanged()
            return true
        }
        if (!input.isActive()) return false
        if (input.isTouchControls && button == Input.Buttons.LEFT) {
            when (input.touchOwnership.claimBattlefield(pointer, screenX, screenY)) {
                BattlefieldClaimResult.REJECTED_OWNED_BY_OTHER,
                BattlefieldClaimResult.IGNORED_EXTRA_FINGER -> return false
                BattlefieldClaimResult.DUAL_ENTERED -> {
                    val cur = input.currentSession()
                    val mapNow = input.currentProjection()
                    val curState = input.reconciledState()
                    input.cancelGesture()
                    if (cur != null && mapNow != null) {
                        val isClassicLineState = input.touchSettings().touchControlPreset == TouchControlPreset.CLASSIC &&
                            (curState is TargetSelectionState.Construction || curState is TargetSelectionState.GlobalBlueprintPlacement)
                        if (isClassicLineState) {
                            val pts = input.touchOwnership.activeBattlefieldPointers()
                            if (pts.size >= 2) {
                                val uiA = input.toUiPoint(pts[0].screenX, pts[0].screenY)
                                val uiB = input.toUiPoint(pts[1].screenX, pts[1].screenY)
                                if (uiA != null && uiB != null) {
                                    input.touchPlacement.beginClassicDualLine(pts[0].pointerId, uiA, pts[1].pointerId, uiB, mapNow)
                                }
                            }
                        } else if (curState === TargetSelectionState.Idle || input.touchSettings().touchControlPreset == TouchControlPreset.MODERN) {
                            input.touchPlacement.onDualGestureTakeover()
                            input.touchGestures.beginDual(mapNow, input::toUiPoint, cur.selectedIds.toSet())
                        }
                    }
                    input.notifyChanged()
                    return true
                }
                BattlefieldClaimResult.SINGLE -> Unit
            }
        }
        val st = input.reconciledState()
        val isAltDown = input.alt()
        if (button == Input.Buttons.RIGHT && !isAltDown && st !== TargetSelectionState.Idle) {
            // Plain right-click exits ANY active target/placement/planning mode cleanly and closes the global build panel.
            // Never deletes blueprints; already Shift-queued tasks remain intact on builders.
            input.exitCurrentTargetState()
            if (input.globalBuildPanelOpen) {
                input.updateGlobalBuildPanelOpen(false)
                input.bumpModeRevision()
            }
            input.notifyChanged()
            return true
        }
        if (button == Input.Buttons.RIGHT && !isAltDown && input.globalBuildPanelOpen) {
            input.updateGlobalBuildPanelOpen(false)
            input.bumpModeRevision()
            input.notifyChanged()
            return true
        }
        if (input.ownerButton != null) {
            if (input.isTouchControls && button == Input.Buttons.LEFT) input.touchOwnership.releaseBattlefield(pointer)
            return false
        }
        val current = input.currentSession() ?: run {
            if (input.isTouchControls && button == Input.Buttons.LEFT) input.touchOwnership.releaseBattlefield(pointer)
            return false
        }
        val map = input.currentProjection() ?: run {
            if (input.isTouchControls && button == Input.Buttons.LEFT) input.touchOwnership.releaseBattlefield(pointer)
            return false
        }
        val ui = input.toUiPoint(screenX, screenY) ?: run {
            if (input.isTouchControls && button == Input.Buttons.LEFT) input.touchOwnership.releaseBattlefield(pointer)
            return false
        }

        if (input.isTouchControls && button == Input.Buttons.LEFT && input.isTouchPlacementState(st)) {
            val allowUnclamped = st is TargetSelectionState.GroundAction && st.name == "blink"
            val supportsLine = st is TargetSelectionState.Construction || st is TargetSelectionState.GlobalBlueprintPlacement
            val ok = input.touchPlacement.onSingleDown(
                pointerId = pointer,
                ui = ui,
                map = map,
                supportsLine = supportsLine,
                allowUnclampedGround = allowUnclamped,
            )
            if (!ok) {
                input.touchOwnership.releaseBattlefield(pointer)
                return false
            }
            input.ownerButton = button
            input.ownerPointer = pointer
            input.pointerPosition = ui
            input.notifyChanged()
            return true
        }

        if (st is TargetSelectionState.GroundAction && st.name == "blink" && button == Input.Buttons.LEFT && map.groundPoint(ui.x, ui.y) != null) {
            input.pointerPosition = ui
            input.groundActionPress = st
            input.ownerButton = button
            input.ownerPointer = pointer
            input.notifyChanged()
            return true
        }

        val world = map.toWorld(ui.x, ui.y)
            ?: if (map.overscrollFenceEnabled && (button == Input.Buttons.MIDDLE || (button == Input.Buttons.LEFT && st === TargetSelectionState.Idle)) && map.groundPoint(ui.x, ui.y) != null) {
                map.clippedWorld(ui.x, ui.y)
            } else {
                null
            }
            ?: run {
                if (input.isTouchControls && button == Input.Buttons.LEFT) input.touchOwnership.releaseBattlefield(pointer)
                return false
            }

        // Alt + Right-Click/Drag handles blueprint cancellation in ANY state on drag, single-click blueprint
        // cancel in empty/placement/builders-only states, and preserves Alt+Right-Click cohort formation escort
        // when combat units are selected in Idle state.
        if (button == Input.Buttons.RIGHT && isAltDown && !input.isTouchControls) {
            val fallbackCmd = if (st === TargetSelectionState.Idle && current.selectedIds.isNotEmpty()) {
                CommandPress(
                    current, current.selectionRevision,
                    current.selectedIds.toSet(), input.modeRevision, current.commandTargetAt(world), input.shift(), cohortEscort = true,
                )
            } else null
            input.pointerPosition = ui
            input.altRightPress = AltRightPress(
                session = current,
                stateAtPress = st,
                uiStart = ui,
                worldStart = world,
                uiCurrent = ui,
                worldCurrent = world,
                dragged = false,
                commandFallback = fallbackCmd,
            )
            input.ownerButton = button
            input.ownerPointer = pointer
            input.notifyChanged()
            return true
        }

        if (st is TargetSelectionState.SandboxPickMode && button == Input.Buttons.LEFT) {
            if (!input.canTargetAt(screenX, screenY)) {
                if (input.isTouchControls) input.touchOwnership.releaseBattlefield(pointer)
                return false
            }
            if (st.receipt?.status == SandboxCommandStatus.QUEUED) {
                if (input.isTouchControls) input.touchOwnership.releaseBattlefield(pointer)
                return true
            }
            val target = input.sandboxTarget(st, world)
            input.sandboxPress = SandboxPress(st, target)
            input.ownerButton = button
            input.ownerPointer = pointer
            input.pointerPosition = ui
            input.gesture = MapGesture(map).also { check(it.begin(ui.x, ui.y, MapButton.SELECT, SelectionMode.REPLACE, emptySet())) }
            input.clientEvidence.record("sandbox-pick-press") {
                mapOf("operation" to st.mode.action, "point" to world.fields(), "targetUnitId" to target)
            }
            input.notifyChanged()
            return true
        }

        val kind = when (button) {
            Input.Buttons.LEFT -> MapButton.SELECT
            Input.Buttons.RIGHT -> MapButton.COMMAND
            Input.Buttons.MIDDLE -> if (!input.isEditing() && !input.isTouchControls) MapButton.PAN else return false
            else -> return false
        }
        input.pointerPosition = ui

        if (st is TargetSelectionState.GroundAction && button == Input.Buttons.LEFT) {
            input.groundActionPress = st
            input.ownerButton = button
            input.ownerPointer = pointer
            input.notifyChanged()
            return true
        }

        val append = input.shift()
        input.clientEvidence.record("pointer") {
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
                "typeId" to input.constructionTypeId,
                "targetUnitId" to current.commandTargetAt(world),
            )
        }

        when (st) {
            is TargetSelectionState.Maintenance -> if (button == Input.Buttons.LEFT) {
                input.reclaimPress = ReclaimPress(st, input.maintenanceTargetAt(current, st.repair, world), append)
                input.ownerButton = button
                input.ownerPointer = pointer
                input.notifyChanged()
                return true
            }
            is TargetSelectionState.Construction -> if (button == Input.Buttons.LEFT) {
                input.constructionPress = ConstructionPress(st, append)
                input.ownerButton = button
                input.ownerPointer = pointer
                input.notifyChanged()
                return true
            }
            is TargetSelectionState.AttackMove -> if (button == Input.Buttons.LEFT) {
                input.tacticalPress = TacticalTargetPress(
                    session = current,
                    revision = current.selectionRevision,
                    members = current.selectedIds.toSet(),
                    modeRevision = input.modeRevision,
                    append = append,
                    cohortEscort = input.alt(),
                    kind = TacticalPressKind.ATTACK_MOVE,
                    wardIdAtPress = null,
                )
                input.gesture = MapGesture(map).also { check(it.begin(ui.x, ui.y, MapButton.SELECT, SelectionMode.REPLACE, emptySet())) }
                input.ownerButton = button
                input.ownerPointer = pointer
                input.notifyChanged()
                return true
            }
            is TargetSelectionState.AttackTarget -> if (button == Input.Buttons.LEFT) {
                input.tacticalPress = TacticalTargetPress(
                    session = current,
                    revision = current.selectionRevision,
                    members = current.selectedIds.toSet(),
                    modeRevision = input.modeRevision,
                    append = append,
                    cohortEscort = input.alt(),
                    kind = TacticalPressKind.ATTACK_TARGET,
                    wardIdAtPress = current.commandTargetAt(world),
                )
                input.gesture = MapGesture(map).also { check(it.begin(ui.x, ui.y, MapButton.SELECT, SelectionMode.REPLACE, emptySet())) }
                input.ownerButton = button
                input.ownerPointer = pointer
                input.notifyChanged()
                return true
            }
            is TargetSelectionState.Guard -> if (button == Input.Buttons.LEFT) {
                input.tacticalPress = TacticalTargetPress(
                    session = current,
                    revision = current.selectionRevision,
                    members = current.selectedIds.toSet(),
                    modeRevision = input.modeRevision,
                    append = append,
                    cohortEscort = input.alt(),
                    kind = TacticalPressKind.GUARD,
                    wardIdAtPress = current.friendlyGuardTargetAt(world),
                )
                input.gesture = MapGesture(map).also { check(it.begin(ui.x, ui.y, MapButton.SELECT, SelectionMode.REPLACE, emptySet())) }
                input.ownerButton = button
                input.ownerPointer = pointer
                input.notifyChanged()
                return true
            }
            is TargetSelectionState.FormationMove -> if (button == Input.Buttons.LEFT) {
                input.tacticalPress = TacticalTargetPress(
                    session = current,
                    revision = current.selectionRevision,
                    members = current.selectedIds.toSet(),
                    modeRevision = input.modeRevision,
                    append = append,
                    cohortEscort = true,
                    kind = TacticalPressKind.FORMATION_MOVE,
                    wardIdAtPress = null,
                )
                input.gesture = MapGesture(map).also { check(it.begin(ui.x, ui.y, MapButton.SELECT, SelectionMode.REPLACE, emptySet())) }
                input.ownerButton = button
                input.ownerPointer = pointer
                input.notifyChanged()
                return true
            }
            is TargetSelectionState.Patrol -> if (button == Input.Buttons.LEFT) {
                input.patrolPress = PatrolPress(current.selectedIds.toSet(), st.pointCount > 0 || append, cohortEscort = input.alt())
                input.ownerButton = button
                input.ownerPointer = pointer
                input.notifyChanged()
                return true
            }
            is TargetSelectionState.GlobalBlueprintPlacement -> if (button == Input.Buttons.LEFT) {
                input.globalBlueprintPress = GlobalBlueprintPress(st, append)
                input.ownerButton = button
                input.ownerPointer = pointer
                input.notifyChanged()
                return true
            }
            is TargetSelectionState.BlueprintStampPaste -> if (button == Input.Buttons.LEFT) {
                input.stampPastePress = StampPastePress(st, append)
                input.ownerButton = button
                input.ownerPointer = pointer
                input.notifyChanged()
                return true
            }
            is TargetSelectionState.BlueprintCopyArea -> if (button == Input.Buttons.LEFT) {
                input.blueprintAreaPress = BlueprintAreaPress(current, BlueprintDragBoxKind.COPY_AREA, ui, world, ui, world)
                input.ownerButton = button
                input.ownerPointer = pointer
                input.notifyChanged()
                return true
            }
            is TargetSelectionState.BlueprintRebuild -> if (button == Input.Buttons.LEFT) {
                input.blueprintAreaPress = BlueprintAreaPress(current, BlueprintDragBoxKind.REBUILD_AREA, ui, world, ui, world)
                input.ownerButton = button
                input.ownerPointer = pointer
                input.notifyChanged()
                return true
            }
            is TargetSelectionState.BlueprintCancelArea -> if (button == Input.Buttons.LEFT) {
                input.blueprintAreaPress = BlueprintAreaPress(current, BlueprintDragBoxKind.CANCEL_AREA, ui, world, ui, world)
                input.ownerButton = button
                input.ownerPointer = pointer
                input.notifyChanged()
                return true
            }
            else -> Unit
        }

        if (input.isTouchControls) {
            if (button == Input.Buttons.LEFT) {
                val minWorldRadius = TouchBattlefieldGestureController.TOUCH_TAP_SLOP_REF / map.scale.coerceAtLeast(1e-4)
                val hitId = current.touchUnitAt(world, minWorldRadius)
                val hitUnit = hitId?.let { current.unitById(it)?.takeIf { u -> u.alive } }
                val hitBp = if (hitUnit == null) current.blueprintAt(world, minWorldRadius) else null
                val startedOnEmptyGround = hitUnit == null && hitBp == null
                val hasInspectableTarget = current.hasControllableSelection() &&
                    (hitBp != null || (hitUnit != null && current.isTouchInspectableCommandTarget(hitUnit)))
                input.touchGestures.beginSingleIdle(
                    pointerId = pointer,
                    screenX = screenX,
                    screenY = screenY,
                    ui = ui,
                    world = world,
                    startedOnEmptyGround = startedOnEmptyGround,
                    hasInspectableTarget = hasInspectableTarget,
                    selectionAtStart = current.selectedIds.toSet(),
                )
                input.ownerButton = button
                input.ownerPointer = pointer
                input.pointerPosition = ui
                input.notifyChanged()
                return true
            }
            current.command(world)
            input.notifyChanged()
            return true
        }
        if (kind == MapButton.COMMAND) {
            input.commandPress = CommandPress(
                current, current.selectionRevision,
                current.selectedIds.toSet(), input.modeRevision, current.commandTargetAt(world), append, cohortEscort = input.alt(),
            )
        }
        val started = MapGesture(map).takeIf { it.begin(ui.x, ui.y, kind, input.mode(), current.selectedIds) } ?: return false
        if (kind == MapButton.SELECT) {
            input.selectShiftAtPress = input.shift()
            input.selectControlAtPress = input.control()
        }
        input.gesture = started
        input.ownerButton = button
        input.ownerPointer = pointer
        input.notifyChanged()
        return true
    }

    fun touchDragged(screenX: Int, screenY: Int, pointer: Int): Boolean {
        if (input.isTouchControls) {
            val updated = input.touchOwnership.updateBattlefield(pointer, screenX, screenY)
            if (input.touchOwnership.isDualBattlefieldActive) {
                if (!updated) return false
                val ui = input.toUiPoint(screenX, screenY)
                val map = input.currentProjection()
                if (ui != null && map != null) {
                    if (input.touchPlacement.isDualLineActive) {
                        if (input.touchPlacement.dragClassicDualLine(pointer, ui, map)) input.notifyChanged()
                        return true
                    }
                    if (input.touchGestures.dragDual(pointer, ui, map, input::notifyCameraTakeover)) {
                        input.notifyChanged()
                    }
                }
                return true
            }
            if (updated && input.isTouchPlacementMode && input.ownerPointer == pointer) {
                val ui = input.toUiPoint(screenX, screenY) ?: return true
                val map = input.currentProjection() ?: return true
                val st = input.reconciledState()
                input.pointerPosition = ui
                val allowUnclamped = st is TargetSelectionState.GroundAction && st.name == "blink"
                val supportsLine = st is TargetSelectionState.Construction || st is TargetSelectionState.GlobalBlueprintPlacement
                if (input.touchPlacement.onSingleDrag(pointer, ui, map, supportsLine, allowUnclamped)) {
                    input.notifyChanged()
                }
                return true
            }
            if (updated && input.touchGestures.hasActiveSingleOrDual && input.ownerPointer == pointer) {
                val ui = input.toUiPoint(screenX, screenY) ?: return true
                val map = input.currentProjection() ?: return true
                input.pointerPosition = ui
                if (input.touchGestures.dragSingleIdle(pointer, ui, map, input::notifyCameraTakeover)) {
                    input.notifyChanged()
                }
                return true
            }
        }
        if (input.ownerPointer != pointer || input.ownerButton == null) return false
        val panAllowed = input.ownerButton == Input.Buttons.MIDDLE && input.isCameraActive() && !input.isEditing() && !input.isTouchControls
        if ((!panAllowed && !input.isActive()) || (input.ownerButton == Input.Buttons.MIDDLE && !panAllowed)) { input.cancel(); return true }
        input.altRightPress?.let { press ->
            val ui = input.toUiPoint(screenX, screenY) ?: return true
            input.pointerPosition = ui
            val map = input.currentProjection() ?: return true
            val world = map.toWorld(ui.x, ui.y) ?: map.clippedWorld(ui.x, ui.y) ?: return true
            press.uiCurrent = ui
            press.worldCurrent = world
            if (!press.dragged && hypot(ui.x - press.uiStart.x, ui.y - press.uiStart.y) >= SandboxInput.BLUEPRINT_DRAG_THRESHOLD_UI) {
                press.dragged = true
            }
            return true
        }
        input.blueprintAreaPress?.let { press ->
            val ui = input.toUiPoint(screenX, screenY) ?: return true
            input.pointerPosition = ui
            val map = input.currentProjection() ?: return true
            val world = map.toWorld(ui.x, ui.y) ?: map.clippedWorld(ui.x, ui.y) ?: return true
            press.uiCurrent = ui
            press.worldCurrent = world
            if (!press.dragged && hypot(ui.x - press.uiStart.x, ui.y - press.uiStart.y) >= SandboxInput.BLUEPRINT_DRAG_THRESHOLD_UI) {
                press.dragged = true
            }
            return true
        }
        val ownsPoint = input.constructionPress != null || input.globalBlueprintPress != null || input.stampPastePress != null ||
            input.reclaimPress != null || input.commandPress != null ||
            input.groundActionPress != null || input.sandboxPress != null || input.tacticalPress != null || input.patrolPress != null
        if (ownsPoint && !input.canTargetAt(screenX, screenY)) { input.cancelGesture(); input.notifyChanged(); return true }
        val ui = input.toUiPoint(screenX, screenY) ?: run {
            if (ownsPoint) input.cancelGesture()
            return true
        }
        if (ownsPoint && input.currentProjection()?.toWorld(ui.x, ui.y) == null) {
            input.cancelGesture(); input.notifyChanged(); return true
        }
        val panning = input.ownerButton == Input.Buttons.MIDDLE && ui != input.pointerPosition
        if (panning) input.notifyCameraTakeover("pan")
        input.pointerPosition = ui
        input.gesture?.drag(ui.x, ui.y)
        if (input.ownerButton == Input.Buttons.MIDDLE) input.recordCamera("pan")
        return true
    }

    fun handleTouchSmartTap(
        current: SandboxSession,
        map: MapProjection,
        worldPos: Position,
        uiPos: Position,
        screenX: Int,
        screenY: Int,
        queueActive: Boolean,
    ) {
        if (!input.isBattlefieldAt(screenX, screenY)) return
        val now = input.nowMillis()
        val minWorldRadius = TouchBattlefieldGestureController.TOUCH_TAP_SLOP_REF / map.scale.coerceAtLeast(1e-4)
        val hitId = current.touchUnitAt(worldPos, minWorldRadius)
        val hitOwnUnit = hitId?.let { id ->
            current.unitById(id)?.takeIf { it.alive && it.ownerPlayerId == current.localPlayerId }
        }
        val prevUi = input.lastTouchOwnUi
        val isDoubleTapSameType = hitOwnUnit != null && !queueActive &&
            input.lastTouchOwnMillis >= 0L && (now - input.lastTouchOwnMillis) in 0L..SandboxInput.DOUBLE_CLICK_WINDOW_MS &&
            hitOwnUnit.typeId == input.lastTouchOwnTypeId &&
            prevUi != null &&
            hypot(uiPos.x - prevUi.x, uiPos.y - prevUi.y) <= TouchBattlefieldGestureController.TOUCH_DOUBLE_TAP_SLOP_REF

        val viewportBounds: Pair<Position, Position>? = if (isDoubleTapSameType) {
            val bfRight = map.mapArea.left + (map.mapArea.width - map.sidebarRightInset.coerceAtLeast(0.0)).coerceAtLeast(1.0)
            val topLeft = map.clippedWorld(map.mapArea.left, map.mapArea.bottom + map.mapArea.height)
            val bottomRight = map.clippedWorld(bfRight, map.mapArea.bottom)
            if (topLeft != null && bottomRight != null) topLeft to bottomRight else null
        } else null

        if (input.globalBuildPanelOpen && (hitId != null || current.blueprintAt(worldPos, minWorldRadius) != null)) {
            input.updateGlobalBuildPanelOpen(false)
            input.bumpModeRevision()
        }

        val outcome = current.smartTouchTap(
            position = worldPos,
            append = queueActive,
            minWorldRadius = minWorldRadius,
            sameTypeViewportBounds = viewportBounds,
        )
        when (outcome) {
            SmartTouchTapOutcome.ATTACK_ORDERED -> {
                input.lastTouchOwnMillis = -1L
                input.lastTouchOwnTypeId = null
                input.lastTouchOwnUi = null
                input.notifyOrderAttackCue()
            }
            SmartTouchTapOutcome.ORDER_ISSUED -> {
                input.lastTouchOwnMillis = -1L
                input.lastTouchOwnTypeId = null
                input.lastTouchOwnUi = null
                input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
            }
            SmartTouchTapOutcome.ORDER_REJECTED -> {
                input.lastTouchOwnMillis = -1L
                input.lastTouchOwnTypeId = null
                input.lastTouchOwnUi = null
                input.onAudioCue(ClientUiSoundCue.UI_ERROR)
            }
            SmartTouchTapOutcome.SELECTED_SAME_TYPE -> {
                input.lastTouchOwnMillis = -1L
                input.lastTouchOwnTypeId = null
                input.lastTouchOwnUi = null
                input.onAudioCue(ClientUiSoundCue.UI_CLICK)
            }
            SmartTouchTapOutcome.SELECTED_UNIT -> {
                if (hitOwnUnit != null && !queueActive) {
                    input.lastTouchOwnTypeId = hitOwnUnit.typeId
                    input.lastTouchOwnMillis = now
                    input.lastTouchOwnUi = uiPos
                } else {
                    input.lastTouchOwnMillis = -1L
                    input.lastTouchOwnTypeId = null
                    input.lastTouchOwnUi = null
                }
                input.onAudioCue(ClientUiSoundCue.UI_CLICK)
            }
            SmartTouchTapOutcome.SELECTED_BLUEPRINT,
            SmartTouchTapOutcome.CLEARED_SELECTION,
            -> {
                input.lastTouchOwnMillis = -1L
                input.lastTouchOwnTypeId = null
                input.lastTouchOwnUi = null
                input.onAudioCue(ClientUiSoundCue.UI_CLICK)
            }
            SmartTouchTapOutcome.NO_OP -> {
                input.lastTouchOwnMillis = -1L
                input.lastTouchOwnTypeId = null
                input.lastTouchOwnUi = null
            }
        }
        if (queueActive && outcome == SmartTouchTapOutcome.SELECTED_UNIT && current.hasControllableSelection()) {
            // Keep locked queue active across one-handed TOGGLE selection adjustments while controllable units remain.
            input.lastTouchQueueSelectionRev = current.selectionRevision
        } else {
            input.reconcileTouchQueueOnSelectionChange(current)
        }
    }

    fun handleSelectionClick(
        current: SandboxSession,
        screenX: Int,
        screenY: Int,
        worldPos: Position,
        shiftDown: Boolean,
        ctrlDown: Boolean,
    ) {
        val now = input.nowMillis()
        val hitId = current.commandTargetAt(worldPos)
        val hitOwnUnit = hitId?.let { id ->
            current.observation.units.firstOrNull { it.unitId == id && it.alive && it.ownerPlayerId == current.localPlayerId }
        }
        val map = input.currentProjection()
        val isDoubleClickSameType = hitOwnUnit != null && !ctrlDown &&
            input.lastOwnClickMillis >= 0L && (now - input.lastOwnClickMillis) in 0L..SandboxInput.DOUBLE_CLICK_WINDOW_MS &&
            hitOwnUnit.typeId == input.lastOwnClickTypeId &&
            abs(screenX - input.lastOwnClickX) <= SandboxInput.DOUBLE_CLICK_SLOP_PX &&
            abs(screenY - input.lastOwnClickY) <= SandboxInput.DOUBLE_CLICK_SLOP_PX

        // Ctrl+Left-Click or Double-Left-Click selects visible same-type own units
        // (combining Shift appends visible same-type units to the existing selection).
        if (hitOwnUnit != null && map != null && (ctrlDown || isDoubleClickSameType)) {
            input.lastOwnClickMillis = -1L
            input.lastOwnClickTypeId = null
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
                input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                return
            }
        }
        // Clicking a battlefield unit or pending blueprint auto-collapses the explicit global build panel.
        if (input.globalBuildPanelOpen) {
            input.updateGlobalBuildPanelOpen(false)
            input.bumpModeRevision()
        }
        if (hitId == null && !shiftDown && !ctrlDown) {
            val hitBp = current.blueprintAt(worldPos)
            if (hitBp != null) {
                current.selectBlueprint(hitBp.blueprintId)
                input.lastOwnClickMillis = -1L
                input.lastOwnClickTypeId = null
                input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                return
            }
        }
        // Shift+Left-Click toggles membership (adds unselected unit / removes selected unit).
        val clickMode = if (shiftDown) SelectionMode.TOGGLE else SelectionMode.REPLACE
        current.select(worldPos, clickMode)
        if (hitOwnUnit != null) {
            input.lastOwnClickTypeId = hitOwnUnit.typeId
            input.lastOwnClickMillis = now
            input.lastOwnClickX = screenX
            input.lastOwnClickY = screenY
        } else {
            input.lastOwnClickMillis = -1L
            input.lastOwnClickTypeId = null
        }
    }

    fun mouseMoved(screenX: Int, screenY: Int): Boolean {
        input.pointerPosition = if (input.canTargetAt(screenX, screenY)) input.toUiPoint(screenX, screenY) else null
        if (input.targetState is TargetSelectionState.SandboxPickMode) input.clientEvidence.record("sandbox-pick-hover") {
            val preview = input.sandboxPickPreview
            mapOf("operation" to preview?.mode?.action, "cursor" to preview?.cursor?.fields(), "targetUnitId" to preview?.targetId)
        }
        return false
    }

    fun isLeftSelectionDragActive(): Boolean =
        input.ownerButton == Input.Buttons.LEFT &&
            input.gesture != null &&
            input.constructionPress == null &&
            input.globalBlueprintPress == null &&
            input.stampPastePress == null &&
            input.reclaimPress == null &&
            input.commandPress == null &&
            input.groundActionPress == null &&
            input.sandboxPress == null &&
            input.tacticalPress == null &&
            input.patrolPress == null &&
            input.blueprintAreaPress == null &&
            input.altRightPress == null

    fun refreshDragOverlayAfterCameraChange() {
        val ui = input.pointerPosition ?: return
        if (isLeftSelectionDragActive()) {
            input.gesture?.refreshAfterCameraChange(ui.x, ui.y)
        }
    }

    fun scrollMainBattlefieldCenter(amountY: Float): Boolean {
        if (!input.isCameraActive() || input.isEditing() || input.isTouchControls) return false
        val map = input.currentProjection() ?: return false
        val centerUi = map.mainBattlefieldCenterUi
        val zoomSens = input.zoomSensitivity().takeIf(Float::isFinite)
            ?.coerceIn(UserSettings.MIN_SENSITIVITY, UserSettings.MAX_SENSITIVITY)?.toDouble() ?: 1.0
        if (input.isSmoothZoomEnabled && Gdx.graphics != null) {
            map.requestSmoothZoomAt(centerUi.x, centerUi.y, amountY.toDouble(), keepCenter = true, sensitivity = zoomSens)
        } else {
            map.zoomAt(centerUi.x, centerUi.y, amountY.toDouble(), keepCenter = true, sensitivity = zoomSens)
        }
        refreshDragOverlayAfterCameraChange()
        input.recordCamera("zoom")
        return true
    }

    fun scrolled(amountX: Float, amountY: Float): Boolean {
        if (!input.isCameraActive() || input.isEditing() || input.isTouchControls) return false
        if (input.ownerButton != null && input.ownerButton != Input.Buttons.MIDDLE && !isLeftSelectionDragActive()) return false
        val map = input.currentProjection() ?: return false
        val ui = input.pointerPosition
            ?: input.liveScreenPointer()?.let { (sx, sy) ->
                if (input.canTargetAt(sx, sy)) input.toUiPoint(sx, sy) else null
            }?.also { input.pointerPosition = it }
            ?: map.mainBattlefieldCenterUi
        val validHover = if (map.overscrollFenceEnabled) {
            map.groundPoint(ui.x, ui.y, inclusiveEdges = true) != null
        } else {
            map.groundPoint(ui.x, ui.y, inclusiveEdges = true)?.let {
                it.x in 0.0..map.worldWidth && it.y in 0.0..map.worldHeight
            } == true
        }
        if (!validHover) return false
        val zoomSens = input.zoomSensitivity().takeIf(Float::isFinite)?.coerceIn(UserSettings.MIN_SENSITIVITY, UserSettings.MAX_SENSITIVITY)?.toDouble() ?: 1.0
        if (input.isSmoothZoomEnabled && Gdx.graphics != null) {
            map.requestSmoothZoomAt(ui.x, ui.y, amountY.toDouble(), keepCenter = input.isCameraFollowingUnit(), sensitivity = zoomSens)
        } else {
            map.zoomAt(ui.x, ui.y, amountY.toDouble(), keepCenter = input.isCameraFollowingUnit(), sensitivity = zoomSens)
        }
        if (isLeftSelectionDragActive()) {
            input.gesture?.refreshAfterCameraChange(ui.x, ui.y)
        }
        input.recordCamera("zoom")
        return true
    }
}
