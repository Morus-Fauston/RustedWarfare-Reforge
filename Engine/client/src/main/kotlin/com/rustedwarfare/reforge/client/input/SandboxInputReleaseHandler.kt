package com.rustedwarfare.reforge.client.input
import com.badlogic.gdx.Input
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.BlueprintPlacementRequest
import com.rustedwarfare.reforge.core.sim.BlueprintRecruitmentScope
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Pointer-release commit handlers for touch gestures, Alt+Right blueprint/escort disambiguation,
 * blueprint areas/stamps, construction, tactical targeting, and map intents extracted from
 * [SandboxInput].
 */
internal class SandboxInputReleaseHandler(
    private val input: SandboxInput,
    private val pointerRouter: SandboxInputPointerRouter,
) {
    fun touchUp(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (input.isTouchControls && button == Input.Buttons.LEFT) {
            val bfRelease = input.touchOwnership.releaseBattlefield(pointer)
            if (bfRelease.released && bfRelease.wasDualActive) {
                if (input.touchPlacement.isDualLineActive) {
                    input.touchPlacement.releaseClassicDualLine(pointer, bfRelease.remainingCount)
                    if (bfRelease.remainingCount <= 0) {
                        input.cancelGesture()
                    }
                    input.notifyChanged()
                    return true
                }
                val current = input.currentSession()
                input.touchGestures.releaseDual(pointer, bfRelease.remainingCount) { start, end, mode, selAtStart ->
                    if (current != null && current.isOpen) {
                        if (input.globalBuildPanelOpen) {
                            input.updateGlobalBuildPanelOpen(false)
                            input.bumpModeRevision()
                        }
                        current.selectBox(start, end, mode, selAtStart)
                        if (mode == SelectionMode.ADD) {
                            input.lastTouchQueueSelectionRev = current.selectionRevision
                        } else {
                            input.reconcileTouchQueueOnSelectionChange(current)
                        }
                        input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                    }
                }
                if (bfRelease.remainingCount <= 0) {
                    input.cancelGesture()
                }
                input.notifyChanged()
                return true
            }
            if (bfRelease.released && input.isTouchPlacementMode && input.ownerPointer == pointer) {
                val map = input.currentProjection()
                val ui = input.toUiPoint(screenX, screenY) ?: input.pointerPosition
                val st = input.reconciledState()
                if (input.isActive() && map != null && ui != null && input.isTouchPlacementState(st)) {
                    val allowUnclamped = st is TargetSelectionState.GroundAction && st.name == "blink"
                    val supportsLine = st is TargetSelectionState.Construction || st is TargetSelectionState.GlobalBlueprintPlacement
                    val lift = input.touchPlacement.onSingleUp(
                        pointerId = pointer,
                        ui = ui,
                        map = map,
                        supportsLine = supportsLine,
                        previewCurrentlyValid = input.touchPlacementConfirmValid,
                        allowUnclampedGround = allowUnclamped,
                    )
                    if (lift == TouchPlacementLiftResult.REPEAT_TAP_CONFIRM) {
                        input.confirmTouchPlacement(keepMode = input.touchPlacement.continuousSticky)
                    }
                }
                input.cancelGesture()
                input.notifyChanged()
                return true
            }
            if (bfRelease.released && input.formationDeployPress != null && input.ownerPointer == pointer) {
                val press = input.formationDeployPress!!
                val ui = input.toUiPoint(screenX, screenY) ?: input.pointerPosition
                if (ui != null) return input.formationInput.onPointerUp(press, screenX, screenY, ui)
                input.cancelGesture()
                input.notifyChanged()
                return true
            }
            if (bfRelease.released && input.rallyWaitPress != null && input.ownerPointer == pointer) {
                val press = input.rallyWaitPress!!
                val ui = input.toUiPoint(screenX, screenY) ?: input.pointerPosition
                if (ui != null) return input.formationInput.onRallyUp(press, screenX, screenY, ui)
                input.cancelGesture()
                input.notifyChanged()
                return true
            }
            if (bfRelease.released && input.touchGestures.hasActiveSingleOrDual && input.ownerPointer == pointer) {
                val current = input.currentSession()
                val map = input.currentProjection()
                val ui = input.toUiPoint(screenX, screenY) ?: input.pointerPosition
                if (input.isActive() && current != null && current.isOpen && map != null && ui != null) {
                    input.touchGestures.releaseSingleIdle(
                        pointerId = pointer,
                        screenX = screenX,
                        screenY = screenY,
                        ui = ui,
                        map = map,
                        onCommitBox = { start, end, mode, selAtStart ->
                            if (input.globalBuildPanelOpen) {
                                input.updateGlobalBuildPanelOpen(false)
                                input.bumpModeRevision()
                            }
                            current.selectBox(start, end, mode, selAtStart)
                            if (mode == SelectionMode.ADD) {
                                input.lastTouchQueueSelectionRev = current.selectionRevision
                            } else {
                                input.reconcileTouchQueueOnSelectionChange(current)
                            }
                            input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                        },
                        onSmartTap = { tapWorld, sx, sy, qActive ->
                            pointerRouter.handleTouchSmartTap(current, map, tapWorld, ui, sx, sy, qActive)
                        },
                    )
                }
                input.cancelGesture()
                input.notifyChanged()
                return true
            }
            if (bfRelease.released && input.ownerPointer == null && input.ownerButton == null) {
                return true
            }
        }
        if (input.targetState is TargetSelectionState.Maintenance && input.reconciledState() !is TargetSelectionState.Maintenance) return false
        if (input.ownerPointer != pointer || input.ownerButton != button) return false
        val current = input.currentSession()
        val ui = input.toUiPoint(screenX, screenY)
        if (button == Input.Buttons.MIDDLE) {
            if (input.isCameraActive() && !input.isEditing() && !input.isTouchControls && ui != null) {
                input.gesture?.release(ui.x, ui.y)
            }
            input.cancelGesture()
            input.notifyChanged()
            return true
        }
        if (!input.isActive() || current == null || ui == null) { input.cancel(); return true }

        input.altRightPress?.let { press ->
            return commitAltRightRelease(current, press, ui, screenX, screenY)
        }
        input.blueprintAreaPress?.let { press ->
            return commitBlueprintAreaRelease(current, press, ui)
        }
        input.globalBlueprintPress?.let { press ->
            return commitGlobalBlueprintRelease(current, press, ui, screenX, screenY)
        }
        input.stampPastePress?.let { press ->
            return commitStampPasteRelease(current, press, ui, screenX, screenY)
        }
        input.sandboxPress?.let { press ->
            return commitSandboxPickRelease(current, press, ui, screenX, screenY)
        }
        input.groundActionPress?.let { press ->
            return commitGroundActionRelease(current, press, ui, screenX, screenY)
        }
        input.reclaimPress?.let { press ->
            return commitReclaimRelease(current, press, ui, screenX, screenY)
        }
        input.constructionPress?.let { press ->
            return commitConstructionRelease(current, press, ui, screenX, screenY)
        }
        input.formationDeployPress?.let { press ->
            return input.formationInput.onPointerUp(press, screenX, screenY, ui)
        }
        input.rallyWaitPress?.let { press ->
            return input.formationInput.onRallyUp(press, screenX, screenY, ui)
        }
        input.tacticalPress?.let { press ->
            return commitTacticalRelease(current, press, ui, screenX, screenY)
        }
        input.patrolPress?.let { press ->
            return commitPatrolRelease(current, press, ui, screenX, screenY)
        }
        return commitMapIntentRelease(current, ui, screenX, screenY, button)
    }

    private fun commitAltRightRelease(
        current: SandboxSession,
        press: AltRightPress,
        ui: Position,
        screenX: Int,
        screenY: Int,
    ): Boolean {
        val map = input.currentProjection()
        val worldNow = map?.let { it.toWorld(ui.x, ui.y) ?: it.clippedWorld(ui.x, ui.y) } ?: press.worldCurrent
        press.worldCurrent = worldNow
        if (press.dragged) {
            // Alt + Right-Drag: prioritize cancelling pending blueprints inside rectangle; if none hit
            // (or explicitly in R rebuild mode with no blueprint hit), erase stale own destroyed building records.
            val areaMin = Position(minOf(press.worldStart.x, worldNow.x), minOf(press.worldStart.y, worldNow.y))
            val areaMax = Position(maxOf(press.worldStart.x, worldNow.x), maxOf(press.worldStart.y, worldNow.y))
            val hasHitBlueprint = current.observation.constructionBlueprints.any { bp ->
                bp.ownerPlayerId == current.localPlayerId &&
                    bp.position.x in areaMin.x..areaMax.x &&
                    bp.position.y in areaMin.y..areaMax.y
            }
            val res = if (hasHitBlueprint) {
                current.cancelBlueprints(areaMin = areaMin, areaMax = areaMax)
            } else {
                val hasHitRuin = current.observation.destroyedBuildings.any { r ->
                    r.ownerPlayerId == current.localPlayerId &&
                        r.position.x in areaMin.x..areaMax.x &&
                        r.position.y in areaMin.y..areaMax.y
                }
                if (hasHitRuin) {
                    current.eraseDestroyedRecords(areaMin = areaMin, areaMax = areaMax)
                } else {
                    current.cancelBlueprints(areaMin = areaMin, areaMax = areaMax)
                }
            }
            if (res is ActionResult.Accepted) input.onAudioCue(ClientUiSoundCue.UI_QUEUE_REMOVE)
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
                if (res is ActionResult.Accepted) input.onAudioCue(ClientUiSoundCue.UI_QUEUE_REMOVE)
            } else {
                val hitRuin = if (allowSingleClickCancel) current.destroyedRuinAt(worldNow) else null
                if (hitRuin != null) {
                    val res = current.eraseDestroyedRecords(recordIds = setOf(hitRuin.recordId))
                    if (res is ActionResult.Accepted) input.onAudioCue(ClientUiSoundCue.UI_QUEUE_REMOVE)
                } else {
                    // Preserve Alt+Right-Click cohort formation escort when combat units are selected.
                    press.commandFallback?.let { fb ->
                        if (input.canTargetAt(screenX, screenY) && current === fb.session && current.isOpen &&
                            current.selectionRevision == fb.revision && current.selectedIds == fb.members &&
                            input.modeRevision == fb.modeRevision && current.commandTargetAt(worldNow) == fb.targetId
                        ) {
                            val targetUnit = fb.targetId?.let { tid -> current.observation.units.firstOrNull { it.unitId == tid } }
                            val isEnemyTarget = targetUnit != null && targetUnit.ownerPlayerId != current.localPlayerId
                            val res = current.command(worldNow, fb.append, cohortEscort = true)
                            val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                            if (accepted > 0) {
                                if (isEnemyTarget) input.notifyOrderAttackCue() else input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                            } else if (fb.members.isNotEmpty()) {
                                input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                            }
                        }
                    }
                }
            }
        }
        input.cancelGesture(); input.notifyChanged(); return true
    }

    private fun commitBlueprintAreaRelease(current: SandboxSession, press: BlueprintAreaPress, ui: Position): Boolean {
        val map = input.currentProjection()
        val worldNow = map?.let { it.toWorld(ui.x, ui.y) ?: it.clippedWorld(ui.x, ui.y) } ?: press.worldCurrent
        val minWorldRadius = if (input.isTouchControls && map != null) {
            TouchBattlefieldGestureController.TOUCH_TAP_SLOP_REF / map.scale.coerceAtLeast(1e-4)
        } else {
            0.0
        }
        val st = input.reconciledState()
        when (press.kind) {
            BlueprintDragBoxKind.COPY_AREA -> if (st is TargetSelectionState.BlueprintCopyArea) {
                val template = if (press.dragged) {
                    current.extractBlueprintStamp(press.worldStart, worldNow)
                } else {
                    val hitId = if (input.isTouchControls) current.touchUnitAt(worldNow, minWorldRadius) else current.commandTargetAt(worldNow)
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
                    input.enterTargetState(TargetSelectionState.BlueprintStampPaste(current, template, st.forceBaseTier))
                    input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                } else {
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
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
                    input.onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                    val stayOpen = input.shift() || (input.isTouchControls && current.observation.destroyedBuildings.isNotEmpty())
                    if (!stayOpen) input.exitCurrentTargetState()
                } else {
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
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
                    input.onAudioCue(ClientUiSoundCue.UI_QUEUE_REMOVE)
                }
            }
        }
        input.cancelGesture(); input.notifyChanged(); return true
    }

    private fun commitGlobalBlueprintRelease(
        current: SandboxSession,
        press: GlobalBlueprintPress,
        ui: Position,
        screenX: Int,
        screenY: Int,
    ): Boolean {
        val world = if (input.canTargetAt(screenX, screenY)) input.currentProjection()?.toWorld(ui.x, ui.y) else null
        val st = input.reconciledState() as? TargetSelectionState.GlobalBlueprintPlacement
        input.pointerPosition = ui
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
                    input.onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                    if (!press.append && !input.shift()) {
                        input.exitCurrentTargetState()
                    } else {
                        input.globalBlueprintPress = null
                        input.ownerButton = null
                    }
                    input.notifyChanged(); return true
                }
            }
            input.onAudioCue(ClientUiSoundCue.UI_ERROR)
        }
        input.globalBlueprintPress = null
        input.ownerButton = null
        input.notifyChanged(); return true
    }

    private fun commitStampPasteRelease(
        current: SandboxSession,
        press: StampPastePress,
        ui: Position,
        screenX: Int,
        screenY: Int,
    ): Boolean {
        val world = if (input.canTargetAt(screenX, screenY)) input.currentProjection()?.toWorld(ui.x, ui.y) else null
        val st = input.reconciledState() as? TargetSelectionState.BlueprintStampPaste
        input.pointerPosition = ui
        if (st == press.stateAtPress && world != null) {
            val preview = current.previewBlueprintStamp(st.template, world, st.forceBaseTier)
            val placements = preview?.toPlacementRequests().orEmpty()
            if (placements.isNotEmpty()) {
                val res = current.placeBlueprints(placements)
                if (res is ActionResult.Accepted) {
                    input.onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                    if (!press.append && !input.shift()) {
                        input.exitCurrentTargetState()
                    } else {
                        input.stampPastePress = null
                        input.ownerButton = null
                    }
                    input.notifyChanged(); return true
                }
            }
            input.onAudioCue(ClientUiSoundCue.UI_ERROR)
        }
        input.stampPastePress = null
        input.ownerButton = null
        input.notifyChanged(); return true
    }

    private fun commitSandboxPickRelease(
        current: SandboxSession,
        press: SandboxPress,
        ui: Position,
        screenX: Int,
        screenY: Int,
    ): Boolean {
        val click = input.gesture?.release(ui.x, ui.y) as? MapIntent.Click
        val activePick = input.reconciledState() as? TargetSelectionState.SandboxPickMode
        val point = click?.position?.takeIf { input.canTargetAt(screenX, screenY) && activePick === press.owner }
        val target = point?.let { input.sandboxTarget(press.owner, it) }
        val text = point?.takeIf { target == press.targetId }?.let { press.owner.mode.command(it, target) }
        val receipt = text?.let(current::submitSandboxCommand)
        if (receipt != null) press.owner.submitted = receipt
        input.clientEvidence.record("sandbox-pick-release") {
            mapOf(
                "operation" to press.owner.mode.action,
                "point" to point?.fields(), "targetAtPress" to press.targetId, "targetUnitId" to target,
                "requestSequence" to receipt?.sequence, "status" to receipt?.status?.name,
            )
        }
        input.cancelGesture(); input.notifyChanged()
        return true
    }

    private fun commitGroundActionRelease(
        current: SandboxSession,
        press: TargetSelectionState.GroundAction,
        ui: Position,
        screenX: Int,
        screenY: Int,
    ): Boolean {
        val point = if (input.canTargetAt(screenX, screenY)) input.currentProjection()?.let { map ->
            if (press.name == "blink") map.groundPoint(ui.x, ui.y) else map.toWorld(ui.x, ui.y)
        } else null
        if (point != null && input.reconciledState() == press) {
            input.pointerPosition = ui
            val preview = current.previewGroundAction(press.name, point)
            if (preview?.valid == true) {
                val result = if (press.name == "transport-unload-target") current.unloadAt(point, append = input.shift())
                else current.unitAction(press.name, target = point)
                if (result is ActionResult.Accepted) {
                    input.onAudioCue(if (press.name == "launchNuke") ClientUiSoundCue.ORDER_ATTACK_ALT else ClientUiSoundCue.ORDER_MOVE)
                    input.exitCurrentTargetState()
                } else {
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
            } else preview?.rejection?.let { reason ->
                current.groundTargetRejected(reason)
                input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                input.clientEvidence.record("ground-action-rejected") { mapOf("actionName" to press.name, "position" to point.fields(), "reason" to reason) }
            }
        }
        input.cancelGesture(); input.notifyChanged(); return true
    }

    private fun commitReclaimRelease(
        current: SandboxSession,
        press: ReclaimPress,
        ui: Position,
        screenX: Int,
        screenY: Int,
    ): Boolean {
        val world = if (input.canTargetAt(screenX, screenY)) input.currentProjection()?.toWorld(ui.x, ui.y) else null
        val st = input.reconciledState() as? TargetSelectionState.Maintenance
        if (world != null && st == press.stateAtPress && current === press.stateAtPress.session &&
            (if (press.stateAtPress.repair) current.canRepair else current.canMaintain) &&
            current.selectedId == press.stateAtPress.worker && current.selectionRevision == press.stateAtPress.revision
        ) {
            if (press.targetId == null) {
                input.submitMaintenance(current, press.stateAtPress.repair, "", press.append)
                input.onAudioCue(ClientUiSoundCue.UI_ERROR)
            } else if (input.maintenanceTargetAt(current, press.stateAtPress.repair, world) == press.targetId) {
                input.submitMaintenance(current, press.stateAtPress.repair, press.targetId, press.append)
                if ((current.lastCommandBatch?.added ?: 0) > 0) {
                    input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                    if (!press.append) input.exitCurrentTargetState()
                }
            } else if (current.observation.units.none { it.unitId == press.targetId }) {
                input.submitMaintenance(current, press.stateAtPress.repair, press.targetId, press.append)
            }
        }
        input.cancelGesture(); input.notifyChanged(); return true
    }

    private fun commitConstructionRelease(
        current: SandboxSession,
        press: ConstructionPress,
        ui: Position,
        screenX: Int,
        screenY: Int,
    ): Boolean {
        val world = if (input.canTargetAt(screenX, screenY)) input.currentProjection()?.toWorld(ui.x, ui.y) else null
        val st = input.reconciledState() as? TargetSelectionState.Construction
        input.pointerPosition = ui
        if (st != press.stateAtPress) {
            input.cancelGesture(); input.notifyChanged(); return true
        }
        if (world != null) {
            val members = st.members
            current.build(st.typeId, world, press.append, checkQueuedSelfOverlap = true)
            val batch = current.lastCommandBatch
            val accepted = batch?.accepted ?: 0
            val added = batch?.added ?: 0
            input.clientEvidence.record("construction-point") {
                mapOf(
                    "typeId" to st.typeId, "point" to world.fields(),
                    "append" to press.append, "members" to members.sorted(),
                    "selectionRevision" to st.revision, "selectionAtPress" to members.sorted(), "accepted" to accepted,
                    "added" to added, "queueFull" to (batch?.queueFull ?: 0),
                )
            }
            if (added > 0) {
                input.onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                if (!press.append) input.exitCurrentTargetState()
                else { input.constructionPress = null; input.ownerButton = null }
            } else {
                input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                input.constructionPress = null; input.ownerButton = null
            }
        } else {
            input.constructionPress = null; input.ownerButton = null
        }
        input.notifyChanged(); return true
    }

    private fun commitTacticalRelease(
        current: SandboxSession,
        press: TacticalTargetPress,
        ui: Position,
        screenX: Int,
        screenY: Int,
    ): Boolean {
        val click = input.gesture?.release(ui.x, ui.y) as? MapIntent.Click
        val point = click?.position?.takeIf {
            input.canTargetAt(screenX, screenY) &&
                current === press.session &&
                current.isOpen &&
                current.selectionRevision == press.revision &&
                current.selectedIds == press.members &&
                input.modeRevision == press.modeRevision &&
                when (press.kind) {
                    TacticalPressKind.GUARD -> input.guardMode && current.canGuard
                    TacticalPressKind.ATTACK_MOVE -> input.attackMoveMode && current.canAttackMove
                    TacticalPressKind.ATTACK_TARGET -> input.attackTargetMode && current.selectedIds.isNotEmpty()
                    TacticalPressKind.FORMATION_MOVE -> input.formationMoveMode && current.canFormationMove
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
                            if (input.isTouchControls && press.append) input.touchGestures.markQueueConsumed()
                            input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                            if (!press.append) input.exitCurrentTargetState()
                        } else {
                            input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                        }
                    }
                }
                TacticalPressKind.ATTACK_MOVE -> {
                    val res = current.attackMove(point, append = press.append, cohortEscort = press.cohortEscort, members = press.members)
                    val acceptedCount = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                    if (acceptedCount > 0) {
                        if (input.isTouchControls && press.append) input.touchGestures.markQueueConsumed()
                        input.onAudioCue(ClientUiSoundCue.ORDER_ATTACK_ALT)
                        if (!press.append) input.exitCurrentTargetState()
                    } else {
                        input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                    }
                }
                TacticalPressKind.FORMATION_MOVE -> {
                    val res = current.move(point, cohortEscort = true, append = press.append)
                    val acceptedCount = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                    if (acceptedCount > 0) {
                        if (input.isTouchControls && press.append) input.touchGestures.markQueueConsumed()
                        input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                        input.exitCurrentTargetState()
                    } else {
                        input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                    }
                }
                TacticalPressKind.ATTACK_TARGET -> {
                    val targetNow = current.commandTargetAt(point)
                    if (targetNow != null && targetNow == press.wardIdAtPress) {
                        val res = current.command(point, append = press.append, cohortEscort = press.cohortEscort)
                        val acceptedCount = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                        if (acceptedCount > 0) {
                            input.notifyOrderAttackCue()
                            if (!press.append) input.exitCurrentTargetState()
                        } else {
                            input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                        }
                    } else {
                        input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                    }
                }
            }
        }
        input.cancelGesture(); input.notifyChanged(); return true
    }

    private fun commitPatrolRelease(
        current: SandboxSession,
        press: PatrolPress,
        ui: Position,
        screenX: Int,
        screenY: Int,
    ): Boolean {
        val point = if (input.canTargetAt(screenX, screenY)) input.currentProjection()?.toWorld(ui.x, ui.y) else null
        val st = input.reconciledState() as? TargetSelectionState.Patrol
        if (point != null && st != null && current.patrol(point, press.append, press.members, cohortEscort = press.cohortEscort) != null) {
            val nextCount = st.pointCount + 1
            input.replaceTargetState(st.copy(pointCount = nextCount))
            input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
            input.clientEvidence.record("patrol-point") { mapOf("point" to point.fields(), "append" to press.append, "members" to press.members.sorted(), "pointCount" to nextCount) }
        }
        input.cancelGesture(); input.notifyChanged(); return true
    }

    private fun commitMapIntentRelease(
        current: SandboxSession,
        ui: Position,
        screenX: Int,
        screenY: Int,
        button: Int,
    ): Boolean {
        val resumedPan = input.ownerButton == Input.Buttons.MIDDLE && ui != input.pointerPosition
        if (resumedPan) input.notifyCameraTakeover("pan")
        val intent = input.gesture?.release(ui.x, ui.y)
        if (resumedPan) input.recordCamera("pan")
        // A registered screen button can lie over the overscroll margin (no map click).
        // A box remains a drag even if the pointer returns to its starting point.
        if (button == Input.Buttons.LEFT && intent !is MapIntent.Box &&
            input.isBattlefieldAt(screenX, screenY) && input.campaign.release(current, ui)
        ) {
            input.cancelGesture()
            input.notifyChanged()
            return true
        }
        when (intent) {
            is MapIntent.Click -> {
                if (input.isBattlefieldAt(screenX, screenY)) {
                    pointerRouter.handleSelectionClick(
                        current = current,
                        screenX = screenX,
                        screenY = screenY,
                        worldPos = intent.position,
                        shiftDown = input.selectShiftAtPress || input.shift(),
                        ctrlDown = input.selectControlAtPress || input.control(),
                    )
                }
            }
            is MapIntent.Box -> {
                if (input.globalBuildPanelOpen) {
                    input.updateGlobalBuildPanelOpen(false)
                    input.bumpModeRevision()
                }
                current.selectBox(intent.start, intent.end, intent.mode, intent.selectionAtStart)
            }
            is MapIntent.Command -> input.commandPress?.let { press ->
                if (input.canTargetAt(screenX, screenY) && current === press.session && current.isOpen &&
                    current.selectionRevision == press.revision && current.selectedIds == press.members &&
                    input.modeRevision == press.modeRevision && current.commandTargetAt(intent.position) == press.targetId
                ) {
                    val targetUnit = press.targetId?.let { tid -> current.observation.units.firstOrNull { it.unitId == tid } }
                    val isEnemyTarget = targetUnit != null && targetUnit.ownerPlayerId != current.localPlayerId
                    val res = current.command(intent.position, press.append, press.cohortEscort)
                    val accepted = current.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                    if (accepted > 0) {
                        if (isEnemyTarget) input.notifyOrderAttackCue() else input.onAudioCue(ClientUiSoundCue.ORDER_MOVE)
                    } else if (press.members.isNotEmpty()) {
                        input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                    }
                }
            }
            null -> {
                // Single click in dark overscroll void clears selection when unmodified.
                if (button == Input.Buttons.LEFT && input.isBattlefieldAt(screenX, screenY) &&
                    !input.selectShiftAtPress && !input.shift() && !input.selectControlAtPress && !input.control() &&
                    input.currentProjection()?.let { it.overscrollFenceEnabled && it.groundPoint(ui.x, ui.y) != null && it.toWorld(ui.x, ui.y) == null } == true
                ) {
                    current.select(Position(-1e9, -1e9), SelectionMode.REPLACE)
                }
            }
        }
        input.clientEvidence.record("map-release") { mapOf("button" to button, "intent" to intent?.javaClass?.simpleName, "selectedIds" to current.selectedIds.toList()) }
        input.cancelGesture(); input.notifyChanged(); return true
    }
}
