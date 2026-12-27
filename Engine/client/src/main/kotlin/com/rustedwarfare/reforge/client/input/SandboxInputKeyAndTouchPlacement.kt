package com.rustedwarfare.reforge.client.input
import com.badlogic.gdx.Input
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.BlueprintPlacementRequest
import com.rustedwarfare.reforge.core.sim.BlueprintRecruitmentScope
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Keyboard shortcut dispatch, control groups, two-stage touch placement confirmation,
 * pipette sampling, and viewport ruin rebuild extracted from [SandboxInput].
 */
internal class SandboxInputKeyAndTouchPlacement(private val input: SandboxInput) {
    fun keyDown(keycode: Int): Boolean {
        if (keycode in InGameHotkeyRegistry.reservedModifierKeys) {
            input.heldModifiers.add(keycode)
            return false
        }
        if (!input.isActive() || input.isEditing() || input.isTouchControls) return false
        val current = input.currentSession() ?: return false

        if (keycode == Input.Keys.ESCAPE) {
            if (input.reconciledState() !== TargetSelectionState.Idle) {
                input.exitCurrentTargetState()
                input.notifyChanged()
                return true
            }
            if (input.globalBuildPanelOpen) {
                input.updateGlobalBuildPanelOpen(false)
                input.bumpModeRevision()
                input.notifyChanged()
                return true
            }
            if (current.selectedBlueprintId != null) {
                current.selectBlueprint(null)
                input.notifyChanged()
                return true
            }
            return false
        }

        val bindings = input.currentKeyBindings()
        val ctrl = input.control()
        val shift = input.shift()
        val alt = input.alt()

        if (current.isAllAiSpectator) {
            return handleAllAiSpectatorKeyDown(keycode, current, bindings, ctrl, shift, alt)
        }

        val action = InGameHotkeyRegistry.resolveDiscreteAction(keycode, bindings, ctrl, shift, alt)
        val hasCustomBindingOnKey = bindings.hasExactMatchInScope(KeyBindingScope.IN_MATCH, keycode, ctrl, shift, alt) ||
            bindings.isKeycodeUsedByCameraPan(keycode)
        if (!hasCustomBindingOnKey && input.formationInput.handleModeKeyDown(keycode)) {
            return true
        }
        if (action != null && input.reconciledState().let { it is TargetSelectionState.FormationDeploy || it is TargetSelectionState.RallyWait } &&
            bindings.isDefault(InGameHotkeyRegistry.actionToKeyBind(action)) &&
            input.formationInput.handleModeKeyDown(keycode)
        ) {
            return true
        }
        if (action == null) {
            if ((ctrl || shift || alt) &&
                InGameHotkeyRegistry.resolveDiscreteAction(keycode, bindings, ctrl = false, shift = false, alt = false) != null
            ) {
                input.heldActionKeys.add(keycode)
                return false
            }
            InGameHotkeyRegistry.resolveControlGroupIndex(
                keycode = keycode,
                keyBindings = bindings,
                ctrl = ctrl,
                shift = shift,
                alt = alt,
                isReplaySession = current.isReplaySession,
            )?.let { groupIdx ->
                group(groupIdx)
                return true
            }
            return false
        }
        val boundChord = bindings.chordOf(InGameHotkeyRegistry.actionToKeyBind(action))
        val unexpectedCtrl = ctrl && !boundChord.ctrl
        val unexpectedAlt = alt && !boundChord.alt
        val unexpectedShift = shift && !boundChord.shift
        when (action) {
            InGameHotkeyAction.BUILD_TURRET_T1, InGameHotkeyAction.BUILD_LASER_DEFENCE -> {
                val buildType = if (action == InGameHotkeyAction.BUILD_TURRET_T1) "c_turret_t1" else "laserDefence"
                if (!input.heldActionKeys.add(keycode)) return true
                if (unexpectedCtrl || unexpectedShift || unexpectedAlt) return false
                val found = current.constructionActions.firstOrNull { it.typeId == buildType } ?: return false
                return input.beginConstruction(found.typeId)
            }
            InGameHotkeyAction.UPGRADE -> {
                if (!input.heldActionKeys.add(keycode)) return true
                if (unexpectedCtrl || unexpectedShift || unexpectedAlt) return false
                val upg = current.actionMenu.upgrades.singleOrNull()
                    ?.takeIf { it.kind == UpgradePresentationKind.ECONOMIC || current.actionMenu.upgrades.size == 1 }
                    ?: return false
                input.cancel()
                input.heldActionKeys.add(keycode)
                val res = current.upgrade(upg.actionKey)
                if (res is ActionResult.Accepted) {
                    input.onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                    if (current.lastUpgradePartialShortFunds) input.notifyPartialShortFunds()
                } else {
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                }
                input.notifyChanged()
                return true
            }
            InGameHotkeyAction.ATTACK_MOVE -> {
                if (unexpectedCtrl || !current.canAttackMove) return false
                if (!input.heldActionKeys.add(keycode)) return true
                input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                return input.beginAttackMove()
            }
            InGameHotkeyAction.PATROL -> {
                if (!current.canPatrol) return false
                if (!input.heldActionKeys.add(keycode)) return true
                input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                return input.beginPatrol()
            }
            InGameHotkeyAction.GUARD -> {
                if (unexpectedCtrl || !current.canGuard) return false
                if (!input.heldActionKeys.add(keycode)) return true
                input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                return input.beginGuard()
            }
            InGameHotkeyAction.STOP -> {
                input.cancel()
                current.stop()
                input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                input.notifyChanged()
                return true
            }
            InGameHotkeyAction.HOLD_POSITION -> {
                if (unexpectedCtrl || unexpectedAlt || !current.canHoldPosition) return false
                if (!input.heldActionKeys.add(keycode)) return true
                input.cancel()
                input.heldActionKeys.add(keycode)
                current.holdPosition()
                input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                input.notifyChanged()
                return true
            }
            InGameHotkeyAction.FORMATION_DEPLOY, InGameHotkeyAction.RALLY_WAIT ->
                return handleCohortActionHotkey(action, keycode, current, unexpectedCtrl, unexpectedAlt)
            InGameHotkeyAction.SELECT_IDLE_BUILDER -> {
                if (unexpectedCtrl || unexpectedAlt) return false
                if (!input.heldActionKeys.add(keycode)) return true
                val pos = current.selectNextIdleBuilder() ?: return false
                input.exitCurrentTargetState()
                input.currentProjection()?.let { map ->
                    input.notifyCameraTakeover("idle-builder")
                    map.centerBattlefieldOn(pos)
                    input.recordCamera("idle-builder")
                }
                input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                input.notifyChanged()
                return true
            }
            InGameHotkeyAction.SELECT_ALL_COMBAT -> {
                if (unexpectedCtrl || unexpectedAlt) return false
                if (!input.heldActionKeys.add(keycode)) return true
                val count = current.selectAllCombatUnits()
                if (count > 0) {
                    input.exitCurrentTargetState()
                    input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                    input.notifyChanged()
                    return true
                }
                return false
            }
            InGameHotkeyAction.FOCUS_BASE -> {
                if (unexpectedCtrl || unexpectedAlt) return false
                if (!input.heldActionKeys.add(keycode)) return true
                if (input.invokeFocusBase()) {
                    input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                    return true
                }
                val pos = current.findHomeFocusPosition() ?: return false
                input.currentProjection()?.let { map ->
                    input.notifyCameraTakeover("home-focus")
                    map.centerBattlefieldOn(pos)
                    input.recordCamera("home-focus")
                }
                input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                input.notifyChanged()
                return true
            }
            InGameHotkeyAction.CYCLE_PRIMARY -> {
                if (!input.heldActionKeys.add(keycode)) return true
                // While in blueprint planning preview, Tab toggles desired upgraded tier <-> T1 base tier.
                if (input.toggleBlueprintForceBaseTier()) {
                    input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                    return true
                }
                if (current.cyclePrimarySelection()) {
                    input.exitCurrentTargetState()
                    input.onAudioCue(ClientUiSoundCue.UI_CLICK)
                    input.notifyChanged()
                    return true
                }
                return false
            }
            InGameHotkeyAction.TOGGLE_GLOBAL_BUILD_PANEL,
            InGameHotkeyAction.BLUEPRINT_PIPETTE,
            InGameHotkeyAction.BLUEPRINT_COPY_AREA,
            InGameHotkeyAction.BLUEPRINT_REBUILD_MODE,
            -> return handleBlueprintActionHotkey(action, keycode, unexpectedCtrl, unexpectedAlt, shift && !boundChord.shift)
            InGameHotkeyAction.DELETE_SELECTED -> {
                if (unexpectedCtrl || unexpectedAlt) return false
                if (!input.heldActionKeys.add(keycode)) return true
                val res = current.deleteSelected() ?: return false
                if (res is ActionResult.Accepted) {
                    input.onAudioCue(ClientUiSoundCue.UI_QUEUE_REMOVE)
                    input.notifyChanged()
                    return true
                }
                input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                return true
            }
            InGameHotkeyAction.TOGGLE_PAUSE -> {
                if (current.isReplaySession) return false
                if (!input.heldActionKeys.add(keycode)) return true
                return input.invokeTogglePause()
            }
            InGameHotkeyAction.OPEN_MESSAGE_HISTORY -> {
                if (!input.heldActionKeys.add(keycode)) return true
                return input.invokeOpenMessageHistory()
            }
        }
    }

    private fun handleAllAiSpectatorKeyDown(
        keycode: Int,
        current: SandboxSession,
        bindings: KeyBindings,
        ctrl: Boolean,
        shift: Boolean,
        alt: Boolean,
    ): Boolean {
        val activeScope = if (current.isReplaySession) KeyBindingScope.REPLAY else KeyBindingScope.IN_MATCH
        val claimedByBinding = bindings.hasExactMatchInScope(activeScope, keycode, ctrl, shift, alt) ||
            bindings.isChordBoundInScope(activeScope, KeyChord(keycode)) ||
            bindings.isKeycodeUsedByCameraPan(keycode)
        if (!claimedByBinding && (keycode == Input.Keys.GRAVE || keycode == Input.Keys.NUM_0)) {
            if (current.setSpectatorPerspective(null)) {
                input.onAudioCue(ClientUiSoundCue.UI_TAB_SWITCH)
                input.notifyChanged()
            }
            return true
        }
        InGameHotkeyRegistry.resolveControlGroupIndex(
            keycode = keycode,
            keyBindings = bindings,
            ctrl = ctrl,
            shift = shift,
            alt = alt,
            isReplaySession = current.isReplaySession,
        )?.let { slotNum ->
            if (current.setSpectatorPerspectiveBySlot(slotNum - 1)) {
                input.onAudioCue(ClientUiSoundCue.UI_TAB_SWITCH)
                input.notifyChanged()
            }
            return true
        }
        return when (InGameHotkeyRegistry.resolveDiscreteAction(keycode, bindings, ctrl, shift, alt)) {
            InGameHotkeyAction.FOCUS_BASE -> {
                val target = current.findHomeFocusPosition() ?: return false
                input.currentProjection()?.centerBattlefieldOn(target)
                input.recordCamera("center-home")
                true
            }
            InGameHotkeyAction.TOGGLE_PAUSE -> if (current.isReplaySession) false else input.invokeTogglePause()
            InGameHotkeyAction.OPEN_MESSAGE_HISTORY -> input.invokeOpenMessageHistory()
            else -> false
        }
    }

    private fun handleBlueprintActionHotkey(
        action: InGameHotkeyAction,
        keycode: Int,
        unexpectedCtrl: Boolean,
        unexpectedAlt: Boolean,
        forceBaseTier: Boolean,
    ): Boolean {
        if (unexpectedCtrl || unexpectedAlt) return false
        if (!input.heldActionKeys.add(keycode)) return true
        return when (action) {
            InGameHotkeyAction.TOGGLE_GLOBAL_BUILD_PANEL -> input.toggleGlobalBuildPanel()
            InGameHotkeyAction.BLUEPRINT_PIPETTE -> beginPipette(forceBaseTier = forceBaseTier)
            InGameHotkeyAction.BLUEPRINT_COPY_AREA -> input.beginBlueprintCopyArea(forceBaseTier = forceBaseTier)
            InGameHotkeyAction.BLUEPRINT_REBUILD_MODE -> {
                if (forceBaseTier) {
                    val curSt = input.reconciledState() as? TargetSelectionState.BlueprintRebuild
                    val useBaseTier = curSt?.forceBaseTier ?: true
                    rebuildVisibleViewportRuins(forceBaseTier = useBaseTier)
                } else {
                    input.beginBlueprintRebuild(forceBaseTier = false)
                }
            }
            else -> false
        }
    }

    private fun handleCohortActionHotkey(
        action: InGameHotkeyAction,
        keycode: Int,
        current: SandboxSession,
        unexpectedCtrl: Boolean,
        unexpectedAlt: Boolean,
    ): Boolean {
        if (unexpectedCtrl || unexpectedAlt || (!current.canCohortCommand && !current.canFormationMove)) return false
        if (!input.heldActionKeys.add(keycode)) return true
        input.onAudioCue(ClientUiSoundCue.UI_CLICK)
        return when (action) {
            InGameHotkeyAction.FORMATION_DEPLOY -> input.formationInput.beginFormationDeploy()
            InGameHotkeyAction.RALLY_WAIT -> input.formationInput.beginRallyWait()
            else -> false
        }
    }

    fun keyUp(keycode: Int): Boolean {
        if (keycode in InGameHotkeyRegistry.reservedModifierKeys) {
            input.heldModifiers.remove(keycode)
            return false
        }
        return input.heldActionKeys.remove(keycode)
    }

    fun confirmTouchPlacement(keepMode: Boolean): Boolean {
        if (!input.isTouchControls || !input.isActive()) return false
        val current = input.currentSession() ?: return false
        val st = input.reconciledState()
        val effectiveKeep = keepMode && input.touchPlacementSupportsContinue
        when (st) {
            is TargetSelectionState.FormationDeploy -> return input.formationInput.confirmTouchFormation()
            is TargetSelectionState.Construction -> {
                val line = input.touchLinePlacementPreview
                if (line != null) {
                    val valid = line.validItems
                    if (valid.isEmpty()) {
                        input.notifyPlacementWarning(UiStrings.get("touch.linePlaceAllBlocked"))
                        input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                        input.notifyChanged()
                        return false
                    }
                    var totalAdded = 0
                    val baseAppend = input.shift() || effectiveKeep || input.touchPlacement.continuousSticky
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
                        if (input.shift()) input.touchGestures.markQueueConsumed()
                        input.onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                        if (effectiveKeep) {
                            input.touchPlacement.onContinuousCommitted()
                        } else {
                            input.exitCurrentTargetState()
                        }
                        input.notifyChanged()
                        return true
                    }
                    input.notifyPlacementWarning(UiStrings.get("placeBlocked"))
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                    input.notifyChanged()
                    return false
                }
                val preview = input.constructionPreview
                if (preview == null || preview.state != PlacementState.CLEAR) {
                    val msgKey = if (preview?.state == PlacementState.UNEXPLORED) "unexploredArea" else "placeBlocked"
                    input.notifyPlacementWarning(UiStrings.get(msgKey))
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                    input.notifyChanged()
                    return false
                }
                val append = input.shift() || effectiveKeep || input.touchPlacement.continuousSticky
                current.build(
                    typeId = st.typeId,
                    position = preview.position,
                    append = append,
                    checkQueuedSelfOverlap = true,
                    clearSelectionOnSingle = false,
                )
                val added = current.lastCommandBatch?.added ?: 0
                if (added > 0) {
                    if (input.shift()) input.touchGestures.markQueueConsumed()
                    input.onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                    if (effectiveKeep) {
                        input.touchPlacement.onContinuousCommitted()
                    } else {
                        input.exitCurrentTargetState()
                    }
                    input.notifyChanged()
                    return true
                }
                input.notifyPlacementWarning(UiStrings.get("placeBlocked"))
                input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                input.notifyChanged()
                return false
            }
            is TargetSelectionState.GlobalBlueprintPlacement -> {
                val effType = if (st.forceBaseTier) current.resolveBaseTierTypeId(st.desiredTypeId) else st.desiredTypeId
                val line = input.touchLinePlacementPreview
                val requests = if (line != null) {
                    line.validItems.map {
                        BlueprintPlacementRequest(effType, it.position, BlueprintRecruitmentScope.GLOBAL_PLAN)
                    }
                } else {
                    val preview = input.constructionPreview
                    if (preview != null && preview.state != PlacementState.BLOCKED) {
                        listOf(BlueprintPlacementRequest(effType, preview.position, BlueprintRecruitmentScope.GLOBAL_PLAN))
                    } else {
                        emptyList()
                    }
                }
                if (requests.isEmpty()) {
                    input.notifyPlacementWarning(UiStrings.get(if (line != null) "touch.linePlaceAllBlocked" else "placeBlocked"))
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                    input.notifyChanged()
                    return false
                }
                val res = current.placeBlueprints(requests)
                if (res is ActionResult.Accepted) {
                    input.onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                    if (effectiveKeep) {
                        input.touchPlacement.onContinuousCommitted()
                    } else {
                        input.exitCurrentTargetState()
                    }
                    input.notifyChanged()
                    return true
                }
                input.notifyPlacementWarning(UiStrings.get("placeBlocked"))
                input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                input.notifyChanged()
                return false
            }
            is TargetSelectionState.BlueprintStampPaste -> {
                val preview = input.blueprintStampPreview
                val placements = preview?.toPlacementRequests().orEmpty()
                if (placements.isEmpty()) {
                    input.notifyPlacementWarning(UiStrings.get("placeBlocked"))
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                    input.notifyChanged()
                    return false
                }
                val res = current.placeBlueprints(placements)
                if (res is ActionResult.Accepted) {
                    input.onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
                    if (effectiveKeep) {
                        input.touchPlacement.onContinuousCommitted()
                    } else {
                        input.exitCurrentTargetState()
                    }
                    input.notifyChanged()
                    return true
                }
                input.notifyPlacementWarning(UiStrings.get("placeBlocked"))
                input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                input.notifyChanged()
                return false
            }
            is TargetSelectionState.GroundAction -> {
                val preview = input.groundActionPreview
                if (preview == null || !preview.valid) {
                    val reason = preview?.rejection?.let { UiStrings.rejectionReason(it) } ?: UiStrings.get("blocked")
                    preview?.rejection?.let { current.groundTargetRejected(it) }
                    input.notifyPlacementWarning(reason)
                    input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                    input.notifyChanged()
                    return false
                }
                val res = if (st.name == "transport-unload-target") {
                    current.unloadAt(preview.position, append = input.shift())
                } else {
                    current.unitAction(st.name, target = preview.position)
                }
                if (res is ActionResult.Accepted) {
                    if (input.shift()) input.touchGestures.markQueueConsumed()
                    input.onAudioCue(if (st.name == "launchNuke") ClientUiSoundCue.ORDER_ATTACK_ALT else ClientUiSoundCue.ORDER_MOVE)
                    input.exitCurrentTargetState()
                    input.notifyChanged()
                    return true
                }
                input.notifyPlacementWarning(UiStrings.get("blocked"))
                input.onAudioCue(ClientUiSoundCue.UI_ERROR)
                input.notifyChanged()
                return false
            }
            else -> return false
        }
    }

    fun cancelTouchPlacement(): Boolean {
        if (!input.showTouchPlacementBar) return false
        input.exitCurrentTargetState()
        input.onAudioCue(ClientUiSoundCue.UI_CLICK)
        input.notifyChanged()
        return true
    }

    fun toggleTouchLinePlacement(): Boolean {
        if (!input.touchPlacementSupportsLine) return false
        val enabled = input.touchPlacement.toggleLineMode(supportsLine = true)
        input.onAudioCue(ClientUiSoundCue.UI_CLICK)
        input.notifyChanged()
        return enabled
    }

    fun clearTouchRally(): Boolean {
        if (!input.touchPlacementCanClearRally) return false
        val current = input.currentSession() ?: return false
        val res = current.unitAction("setRally", cancelQueued = true)
        if (res is ActionResult.Accepted) {
            input.onAudioCue(ClientUiSoundCue.UI_QUEUE_REMOVE)
            input.exitCurrentTargetState()
            input.notifyChanged()
            return true
        }
        input.onAudioCue(ClientUiSoundCue.UI_ERROR)
        input.notifyChanged()
        return false
    }

    fun beginPipette(forceBaseTier: Boolean = false, explicitTypeId: String? = null): Boolean {
        val current = input.currentSession() ?: return false
        if (!input.isActive() || input.isEditing() || !current.isOpen) return false
        var pickedType: String? = explicitTypeId
        if (pickedType == null) {
            val hoverWorld = input.pointerPosition?.let { ui -> input.currentProjection()?.toWorld(ui.x, ui.y) }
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
        return input.beginGlobalBlueprintPlacement(targetType, forceBaseTier = forceBaseTier)
    }

    fun rebuildVisibleViewportRuins(forceBaseTier: Boolean = false): Boolean {
        val current = input.currentSession() ?: return false
        val map = input.currentProjection() ?: return false
        if (!input.isActive() || input.isEditing() || !current.isOpen) return false
        val bfRight = map.mapArea.left + (map.mapArea.width - map.sidebarRightInset.coerceAtLeast(0.0)).coerceAtLeast(1.0)
        val topLeft = map.clippedWorld(map.mapArea.left, map.mapArea.bottom + map.mapArea.height) ?: Position(0.0, 0.0)
        val bottomRight = map.clippedWorld(bfRight, map.mapArea.bottom) ?: Position(map.worldWidth, map.worldHeight)
        val areaMin = Position(minOf(topLeft.x, bottomRight.x), minOf(topLeft.y, bottomRight.y))
        val areaMax = Position(maxOf(topLeft.x, bottomRight.x), maxOf(topLeft.y, bottomRight.y))
        val res = current.rebuildDestroyed(areaMin = areaMin, areaMax = areaMax, forceBaseTier = forceBaseTier)
        if (res is ActionResult.Accepted) {
            input.onAudioCue(ClientUiSoundCue.UI_QUEUE_ADD)
            input.notifyChanged()
            return true
        }
        input.onAudioCue(ClientUiSoundCue.UI_ERROR)
        return false
    }

    fun group(index: Int) {
        if (!input.isActive() || input.isEditing()) return
        val current = input.currentSession() ?: return
        val previousSelection = current.selectedIds.toSet()
        val previousWorldId = current.activeWorldId
        if (input.control()) {
            when {
                input.alt() -> current.stealGroup(index, appendToTarget = input.shift())
                input.shift() -> current.appendGroup(index)
                else -> current.saveGroup(index)
            }
            input.onAudioCue(ClientUiSoundCue.UI_CLICK)
        } else {
            current.recallGroup(index, input.shift())?.let {
                input.currentProjection()?.let { map ->
                    input.notifyCameraTakeover("group")
                    map.centerBattlefieldOn(it)
                    input.recordCamera("group")
                }
            }
            input.onAudioCue(ClientUiSoundCue.UI_CLICK)
        }
        val worldChanged = current.activeWorldId != previousWorldId
        if (worldChanged || (current.selectedIds != previousSelection &&
            input.reconciledState() !is TargetSelectionState.Patrol &&
            input.reconciledState() !is TargetSelectionState.SandboxPickMode)
        ) {
            input.exitCurrentTargetState()
        }
        input.notifyChanged()
    }
}
