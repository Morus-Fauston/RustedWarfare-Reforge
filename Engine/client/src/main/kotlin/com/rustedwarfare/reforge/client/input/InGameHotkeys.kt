package com.rustedwarfare.reforge.client.input
import com.badlogic.gdx.Input
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.session.BlueprintPlanningModel
import com.rustedwarfare.reforge.client.session.SandboxSession

/**
 * Semantic in-game PC actions bound in the unified zero-conflict hotkey registry (`ENG-P018-007`,
 * Phase VIII Spec §3.2 & UI Supplement §10–§11).
 *
 * Design invariants:
 * - Camera panning exclusively uses Arrow keys (`UP / DOWN / LEFT / RIGHT`), middle-mouse drag,
 *   and optional window-edge scroll — NEVER `WASD` (freeing `A` Attack-Move and `S` Stop).
 * - `Shift` (`append` command queue) and `Alt` (`cohortEscort` formation escort) remain orthogonal
 *   modifiers and are never consumed as standalone camera or UI keys.
 */
internal enum class InGameHotkeyAction {
    ATTACK_MOVE,
    STOP,
    PATROL,
    GUARD,
    HOLD_POSITION,
    FORMATION_DEPLOY,
    RALLY_WAIT,
    UPGRADE,
    FOCUS_BASE,
    CYCLE_PRIMARY,
    SELECT_IDLE_BUILDER,
    SELECT_ALL_COMBAT,
    TOGGLE_PAUSE,
    OPEN_MESSAGE_HISTORY,
    BUILD_TURRET_T1,
    BUILD_LASER_DEFENCE,
    TOGGLE_GLOBAL_BUILD_PANEL,
    BLUEPRINT_PIPETTE,
    BLUEPRINT_COPY_AREA,
    BLUEPRINT_REBUILD_MODE,
    DELETE_SELECTED,
}

internal object InGameHotkeyRegistry {
    private val keyToAction: Map<Int, InGameHotkeyAction> = linkedMapOf(
        Input.Keys.A to InGameHotkeyAction.ATTACK_MOVE,
        Input.Keys.S to InGameHotkeyAction.STOP,
        Input.Keys.P to InGameHotkeyAction.PATROL,
        Input.Keys.G to InGameHotkeyAction.GUARD,
        Input.Keys.D to InGameHotkeyAction.HOLD_POSITION,
        Input.Keys.F to InGameHotkeyAction.FORMATION_DEPLOY,
        Input.Keys.V to InGameHotkeyAction.RALLY_WAIT,
        Input.Keys.U to InGameHotkeyAction.UPGRADE,
        Input.Keys.H to InGameHotkeyAction.FOCUS_BASE,
        Input.Keys.TAB to InGameHotkeyAction.CYCLE_PRIMARY,
        Input.Keys.PERIOD to InGameHotkeyAction.SELECT_IDLE_BUILDER,
        Input.Keys.F2 to InGameHotkeyAction.SELECT_ALL_COMBAT,
        Input.Keys.SPACE to InGameHotkeyAction.TOGGLE_PAUSE,
        Input.Keys.T to InGameHotkeyAction.OPEN_MESSAGE_HISTORY,
        Input.Keys.ENTER to InGameHotkeyAction.OPEN_MESSAGE_HISTORY,
        Input.Keys.X to InGameHotkeyAction.BUILD_TURRET_T1,
        Input.Keys.J to InGameHotkeyAction.BUILD_LASER_DEFENCE,
        Input.Keys.B to InGameHotkeyAction.TOGGLE_GLOBAL_BUILD_PANEL,
        Input.Keys.Q to InGameHotkeyAction.BLUEPRINT_PIPETTE,
        Input.Keys.C to InGameHotkeyAction.BLUEPRINT_COPY_AREA,
        Input.Keys.R to InGameHotkeyAction.BLUEPRINT_REBUILD_MODE,
        Input.Keys.FORWARD_DEL to InGameHotkeyAction.DELETE_SELECTED,
        Input.Keys.DEL to InGameHotkeyAction.DELETE_SELECTED,
    )

    val cameraPanKeys: Set<Int> = setOf(
        Input.Keys.UP,
        Input.Keys.DOWN,
        Input.Keys.LEFT,
        Input.Keys.RIGHT,
    )

    val reservedModifierKeys: Set<Int> = setOf(
        Input.Keys.SHIFT_LEFT,
        Input.Keys.SHIFT_RIGHT,
        Input.Keys.CONTROL_LEFT,
        Input.Keys.CONTROL_RIGHT,
        Input.Keys.ALT_LEFT,
        Input.Keys.ALT_RIGHT,
    )

    /** Returns every registered discrete hotkey mapping for conflict auditing in unit tests. */
    fun bindingsSnapshot(): Map<Int, InGameHotkeyAction> = keyToAction

    fun resolveDiscreteAction(keycode: Int): InGameHotkeyAction? = keyToAction[keycode]

    /**
     * Two-pass resolution of an in-match discrete hotkey action through [keyBindings]:
     * - Pass 1 matches exact modifier chords (`ignoreOptionalShift = false, ignoreOptionalAlt = false`)
     *   across all `IN_MATCH` actions so explicit `Shift+Key` / `Alt+Key` custom chords are NEVER
     *   shadowed by earlier unmodified single-key actions.
     * - Pass 2 falls back to optional `Shift` (command-queue append) / `Alt` (formation escort)
     *   tolerance ONLY when no `IN_MATCH` action owns the exact modifier chord.
     */
    fun resolveDiscreteAction(
        keycode: Int,
        keyBindings: KeyBindings,
        ctrl: Boolean = false,
        shift: Boolean = false,
        alt: Boolean = false,
    ): InGameHotkeyAction? {
        // Pass 1: exact modifier match across discrete in-match actions.
        for ((bindAction, hotkeyAction) in IN_MATCH_DISCRETE_BINDINGS) {
            if (keyBindings.matches(
                    action = bindAction,
                    keycode = keycode,
                    ctrl = ctrl,
                    shift = shift,
                    alt = alt,
                    ignoreOptionalShift = false,
                    ignoreOptionalAlt = false,
                )
            ) {
                return hotkeyAction
            }
        }
        // Preserve LibGDX DEL (67 == BACKSPACE) hardware delete alias when both DELETE_SELECTED and
        // JUMP_RECENT_ALERT remain on their unmodified factory defaults so unmodified 67 still deletes.
        if (!ctrl && !shift && !alt && keycode == Input.Keys.DEL &&
            keyBindings.chordOf(KeyBindAction.DELETE_SELECTED) == KeyBindAction.DELETE_SELECTED.defaultChord &&
            keyBindings.chordOf(KeyBindAction.JUMP_RECENT_ALERT) == KeyBindAction.JUMP_RECENT_ALERT.defaultChord
        ) {
            return InGameHotkeyAction.DELETE_SELECTED
        }
        // If another non-discrete IN_MATCH action (e.g., Alt+F minimap color, explicit Shift+Space,
        // or explicit Shift+Backspace) owns this exact chord, never fall through to a looser match.
        if (keyBindings.hasExactMatchInScope(KeyBindingScope.IN_MATCH, keycode, ctrl, shift, alt)) {
            return null
        }
        // Pass 2: RTS optional Shift/Alt modifier tolerance for unmodified single-key actions.
        for ((bindAction, hotkeyAction) in IN_MATCH_DISCRETE_BINDINGS) {
            val allowOptShift = bindAction in OPTIONAL_SHIFT_ACTIONS
            val allowOptAlt = bindAction in OPTIONAL_ALT_ACTIONS
            if ((allowOptShift || allowOptAlt) && keyBindings.matches(
                    action = bindAction,
                    keycode = keycode,
                    ctrl = ctrl,
                    shift = shift,
                    alt = alt,
                    ignoreOptionalShift = allowOptShift,
                    ignoreOptionalAlt = allowOptAlt,
                )
            ) {
                return hotkeyAction
            }
        }
        // Preserve ergonomic hardware aliases ONLY when the target action still uses its default chord
        // AND no IN_MATCH action owns the pressed chord or (for unmodified presses) that physical key.
        if (!ctrl && !alt && keycode == Input.Keys.DEL &&
            keyBindings.chordOf(KeyBindAction.DELETE_SELECTED) == KeyBindAction.DELETE_SELECTED.defaultChord &&
            (!keyBindings.isChordBoundInScope(KeyBindingScope.IN_MATCH, KeyChord(Input.Keys.DEL)) ||
                (shift && keyBindings.chordOf(KeyBindAction.JUMP_RECENT_ALERT) == KeyBindAction.JUMP_RECENT_ALERT.defaultChord))
        ) {
            return InGameHotkeyAction.DELETE_SELECTED
        }
        if (!ctrl && !shift && !alt && keycode == Input.Keys.ENTER &&
            keyBindings.chordOf(KeyBindAction.OPEN_MESSAGE_HISTORY) == KeyBindAction.OPEN_MESSAGE_HISTORY.defaultChord &&
            !keyBindings.isChordBoundInScope(KeyBindingScope.IN_MATCH, KeyChord(Input.Keys.ENTER))
        ) {
            return InGameHotkeyAction.OPEN_MESSAGE_HISTORY
        }
        return null
    }

    /**
     * Read-only predicate matching [SandboxSession.deleteSelected] eligibility (selected pending
     * blueprint, selected under-construction own building, or selected completed own building with
     * an available reclaim builder) so shared physical keycode `67` (`DEL == BACKSPACE`) can be
     * centrally arbitrated before alert-jump consumes the event.
     */
    internal fun hasDeletableSelection(session: SandboxSession?): Boolean {
        val s = session ?: return false
        if (!s.isOpen || s.isAllAiSpectator) return false
        if (s.selectedBlueprintId != null) return true
        if (s.canCancelConstruction()) return true
        val primaryId = s.selectedId ?: return false
        val primary = s.unitsById[primaryId] ?: return false
        if (!primary.alive || primary.ownerPlayerId != s.localPlayerId || primary.constructionProgress < 1f) return false
        if (!s.isBuilding(primary.typeId)) return false
        return BlueprintPlanningModel.findBestReclaimBuilderForBuilding(
            observation = s.observation,
            localPlayerId = s.localPlayerId,
            selectedIds = s.selectedIds,
            targetUnitId = primary.unitId,
            targetPos = primary.position,
            definitions = s.scenario.unitDefinitions,
        ) != null
    }

    /**
     * Centralized arbitration for LibGDX physical keycode `67` (`Input.Keys.DEL == Input.Keys.BACKSPACE`):
     * when `DELETE_SELECTED` remains on its default `FORWARD_DEL` (so hardware `DEL` alias is active)
     * and `JUMP_RECENT_ALERT` matches `67`, yields `67` to `DELETE_SELECTED` whenever [session] has a
     * deletable selection, and dispatches `JUMP_RECENT_ALERT` only when nothing deletable is selected.
     */
    internal fun shouldYieldKey67AlertJumpToDelete(
        keycode: Int,
        keyBindings: KeyBindings,
        ctrl: Boolean,
        shift: Boolean,
        alt: Boolean,
        session: SandboxSession?,
    ): Boolean {
        if (keycode != Input.Keys.DEL || ctrl || shift || alt) return false
        if (keyBindings.chordOf(KeyBindAction.DELETE_SELECTED) != KeyBindAction.DELETE_SELECTED.defaultChord ||
            keyBindings.chordOf(KeyBindAction.JUMP_RECENT_ALERT) != KeyBindAction.JUMP_RECENT_ALERT.defaultChord
        ) {
            return false
        }
        return hasDeletableSelection(session)
    }

    internal fun actionToKeyBind(action: InGameHotkeyAction): KeyBindAction = when (action) {
        InGameHotkeyAction.ATTACK_MOVE -> KeyBindAction.ATTACK_MOVE
        InGameHotkeyAction.STOP -> KeyBindAction.STOP
        InGameHotkeyAction.PATROL -> KeyBindAction.PATROL
        InGameHotkeyAction.GUARD -> KeyBindAction.GUARD
        InGameHotkeyAction.HOLD_POSITION -> KeyBindAction.HOLD_POSITION
        InGameHotkeyAction.FORMATION_DEPLOY -> KeyBindAction.FORMATION_DEPLOY
        InGameHotkeyAction.RALLY_WAIT -> KeyBindAction.RALLY_WAIT
        InGameHotkeyAction.UPGRADE -> KeyBindAction.UPGRADE
        InGameHotkeyAction.FOCUS_BASE -> KeyBindAction.FOCUS_BASE
        InGameHotkeyAction.CYCLE_PRIMARY -> KeyBindAction.CYCLE_PRIMARY
        InGameHotkeyAction.SELECT_IDLE_BUILDER -> KeyBindAction.SELECT_IDLE_BUILDER
        InGameHotkeyAction.SELECT_ALL_COMBAT -> KeyBindAction.SELECT_ALL_COMBAT
        InGameHotkeyAction.TOGGLE_PAUSE -> KeyBindAction.TOGGLE_PAUSE
        InGameHotkeyAction.OPEN_MESSAGE_HISTORY -> KeyBindAction.OPEN_MESSAGE_HISTORY
        InGameHotkeyAction.BUILD_TURRET_T1 -> KeyBindAction.BUILD_TURRET_T1
        InGameHotkeyAction.BUILD_LASER_DEFENCE -> KeyBindAction.BUILD_LASER_DEFENCE
        InGameHotkeyAction.TOGGLE_GLOBAL_BUILD_PANEL -> KeyBindAction.TOGGLE_GLOBAL_BUILD_PANEL
        InGameHotkeyAction.BLUEPRINT_PIPETTE -> KeyBindAction.BLUEPRINT_PIPETTE
        InGameHotkeyAction.BLUEPRINT_COPY_AREA -> KeyBindAction.BLUEPRINT_COPY_AREA
        InGameHotkeyAction.BLUEPRINT_REBUILD_MODE -> KeyBindAction.BLUEPRINT_REBUILD_MODE
        InGameHotkeyAction.DELETE_SELECTED -> KeyBindAction.DELETE_SELECTED
    }

    private val IN_MATCH_DISCRETE_BINDINGS: List<Pair<KeyBindAction, InGameHotkeyAction>> = listOf(
        KeyBindAction.ATTACK_MOVE to InGameHotkeyAction.ATTACK_MOVE,
        KeyBindAction.STOP to InGameHotkeyAction.STOP,
        KeyBindAction.PATROL to InGameHotkeyAction.PATROL,
        KeyBindAction.GUARD to InGameHotkeyAction.GUARD,
        KeyBindAction.HOLD_POSITION to InGameHotkeyAction.HOLD_POSITION,
        KeyBindAction.FORMATION_DEPLOY to InGameHotkeyAction.FORMATION_DEPLOY,
        KeyBindAction.RALLY_WAIT to InGameHotkeyAction.RALLY_WAIT,
        KeyBindAction.UPGRADE to InGameHotkeyAction.UPGRADE,
        KeyBindAction.FOCUS_BASE to InGameHotkeyAction.FOCUS_BASE,
        KeyBindAction.CYCLE_PRIMARY to InGameHotkeyAction.CYCLE_PRIMARY,
        KeyBindAction.SELECT_IDLE_BUILDER to InGameHotkeyAction.SELECT_IDLE_BUILDER,
        KeyBindAction.SELECT_ALL_COMBAT to InGameHotkeyAction.SELECT_ALL_COMBAT,
        KeyBindAction.TOGGLE_PAUSE to InGameHotkeyAction.TOGGLE_PAUSE,
        KeyBindAction.OPEN_MESSAGE_HISTORY to InGameHotkeyAction.OPEN_MESSAGE_HISTORY,
        KeyBindAction.BUILD_TURRET_T1 to InGameHotkeyAction.BUILD_TURRET_T1,
        KeyBindAction.BUILD_LASER_DEFENCE to InGameHotkeyAction.BUILD_LASER_DEFENCE,
        KeyBindAction.TOGGLE_GLOBAL_BUILD_PANEL to InGameHotkeyAction.TOGGLE_GLOBAL_BUILD_PANEL,
        KeyBindAction.BLUEPRINT_PIPETTE to InGameHotkeyAction.BLUEPRINT_PIPETTE,
        KeyBindAction.BLUEPRINT_COPY_AREA to InGameHotkeyAction.BLUEPRINT_COPY_AREA,
        KeyBindAction.BLUEPRINT_REBUILD_MODE to InGameHotkeyAction.BLUEPRINT_REBUILD_MODE,
        KeyBindAction.DELETE_SELECTED to InGameHotkeyAction.DELETE_SELECTED,
    )

    private val OPTIONAL_SHIFT_ACTIONS: Set<KeyBindAction> = setOf(
        KeyBindAction.ATTACK_MOVE,
        KeyBindAction.STOP,
        KeyBindAction.PATROL,
        KeyBindAction.GUARD,
        KeyBindAction.HOLD_POSITION,
        KeyBindAction.FORMATION_DEPLOY,
        KeyBindAction.RALLY_WAIT,
        KeyBindAction.FOCUS_BASE,
        KeyBindAction.CYCLE_PRIMARY,
        KeyBindAction.SELECT_IDLE_BUILDER,
        KeyBindAction.SELECT_ALL_COMBAT,
        KeyBindAction.TOGGLE_GLOBAL_BUILD_PANEL,
        KeyBindAction.BLUEPRINT_PIPETTE,
        KeyBindAction.BLUEPRINT_COPY_AREA,
        KeyBindAction.BLUEPRINT_REBUILD_MODE,
        KeyBindAction.DELETE_SELECTED,
        KeyBindAction.TOGGLE_PAUSE,
    )

    private val OPTIONAL_ALT_ACTIONS: Set<KeyBindAction> = setOf(
        KeyBindAction.ATTACK_MOVE,
        KeyBindAction.STOP,
        KeyBindAction.PATROL,
        KeyBindAction.GUARD,
        KeyBindAction.CYCLE_PRIMARY,
    )

    fun controlGroupIndex(keycode: Int): Int? = when (keycode) {
        Input.Keys.NUM_0 -> 0
        Input.Keys.NUM_1 -> 1
        Input.Keys.NUM_2 -> 2
        Input.Keys.NUM_3 -> 3
        Input.Keys.NUM_4 -> 4
        Input.Keys.NUM_5 -> 5
        Input.Keys.NUM_6 -> 6
        Input.Keys.NUM_7 -> 7
        Input.Keys.NUM_8 -> 8
        Input.Keys.NUM_9 -> 9
        else -> null
    }

    /**
     * Scope-aware control group resolution: suppresses hardcoded `1..0` group recall/save whenever
     * an action in the active scope (including camera pan keys) owns [keycode] or the pressed chord.
     */
    fun resolveControlGroupIndex(
        keycode: Int,
        keyBindings: KeyBindings,
        ctrl: Boolean = false,
        shift: Boolean = false,
        alt: Boolean = false,
        isReplaySession: Boolean = false,
    ): Int? {
        val idx = controlGroupIndex(keycode) ?: return null
        val activeScope = if (isReplaySession) KeyBindingScope.REPLAY else KeyBindingScope.IN_MATCH
        if (keyBindings.hasExactMatchInScope(activeScope, keycode, ctrl, shift, alt)) return null
        if (keyBindings.isChordBoundInScope(activeScope, KeyChord(keycode))) return null
        if (keyBindings.isKeycodeUsedByCameraPan(keycode)) return null
        return idx
    }

    private val CAMERA_PAN_ACTIONS: List<KeyBindAction> = listOf(
        KeyBindAction.CAMERA_LEFT,
        KeyBindAction.CAMERA_RIGHT,
        KeyBindAction.CAMERA_UP,
        KeyBindAction.CAMERA_DOWN,
    )

    private fun matchesCameraPanChord(
        chord: KeyChord,
        keyBindings: KeyBindings,
        ctrl: Boolean,
        shift: Boolean,
        alt: Boolean,
        suppressReplayBoundKeys: Boolean,
    ): Boolean {
        if (chord.isUnbound) return false
        if (suppressReplayBoundKeys &&
            (keyBindings.hasExactMatchInScope(KeyBindingScope.REPLAY, chord.keycode, ctrl, shift, alt) ||
                keyBindings.isChordBoundInScope(KeyBindingScope.REPLAY, chord))
        ) {
            return false
        }
        if (chord.matches(chord.keycode, ctrl, shift, alt, ignoreOptionalShift = false, ignoreOptionalAlt = false)) {
            return true
        }
        if (keyBindings.hasExactMatchInScope(KeyBindingScope.IN_MATCH, chord.keycode, ctrl, shift, alt)) {
            return false
        }
        return chord.matches(
            pressedKeycode = chord.keycode,
            ctrlPressed = ctrl,
            shiftPressed = shift,
            altPressed = alt,
            ignoreOptionalShift = true,
            ignoreOptionalAlt = true,
        )
    }

    fun resolveActiveCameraPanChord(
        keycode: Int,
        keyBindings: KeyBindings,
        ctrl: Boolean,
        shift: Boolean,
        alt: Boolean,
        suppressReplayBoundKeys: Boolean,
    ): KeyChord? {
        // Pass 1: exact modifier match takes strict precedence so e.g. Shift+Right (CAMERA_LEFT)
        // is resolved ahead of bare Right (CAMERA_RIGHT).
        for (action in CAMERA_PAN_ACTIONS) {
            val chord = keyBindings.chordOf(action)
            if (chord.isUnbound || chord.keycode != keycode) continue
            if (suppressReplayBoundKeys &&
                (keyBindings.hasExactMatchInScope(KeyBindingScope.REPLAY, chord.keycode, ctrl, shift, alt) ||
                    keyBindings.isChordBoundInScope(KeyBindingScope.REPLAY, chord))
            ) {
                continue
            }
            if (chord.matches(chord.keycode, ctrl, shift, alt, ignoreOptionalShift = false, ignoreOptionalAlt = false)) {
                return chord
            }
        }
        // Pass 2: optional Shift/Alt loose match when no exact binding claims this key combo.
        for (action in CAMERA_PAN_ACTIONS) {
            val chord = keyBindings.chordOf(action)
            if (!chord.isUnbound && chord.keycode == keycode &&
                matchesCameraPanChord(chord, keyBindings, ctrl, shift, alt, suppressReplayBoundKeys)
            ) {
                return chord
            }
        }
        return null
    }

    fun isKeyActiveForCameraPan(
        keycode: Int,
        keyBindings: KeyBindings,
        ctrl: Boolean,
        shift: Boolean,
        alt: Boolean,
        suppressReplayBoundKeys: Boolean,
    ): Boolean = resolveActiveCameraPanChord(
        keycode = keycode,
        keyBindings = keyBindings,
        ctrl = ctrl,
        shift = shift,
        alt = alt,
        suppressReplayBoundKeys = suppressReplayBoundKeys,
    ) != null

    /**
     * Computes per-frame UI-space camera pan delta `(uiDx, uiDy)` from held arrow keys and optional
     * desktop window-edge scroll.
     *
     * Recall [MapProjection.panBy] convention: `center.x -= uiDx / scale`, `center.y += uiDy / scale`.
     * Therefore moving camera RIGHT (`+worldX`) corresponds to negative `uiDx`, and moving camera UP
     * (`-worldY`, top of map) corresponds to negative `uiDy`.
     */
    fun computeCameraPanDeltaUi(
        deltaSeconds: Float,
        panSensitivity: Float,
        isKeyPressed: (Int) -> Boolean,
        windowEdgeScrollEnabled: Boolean,
        pointerScreenX: Int,
        pointerScreenY: Int,
        windowWidth: Int,
        windowHeight: Int,
        allowEdgeScroll: Boolean,
        keyBindings: KeyBindings = KeyBindings.DEFAULT,
        suppressReplayBoundKeys: Boolean = false,
        isPanKeySuppressed: (Int) -> Boolean = { false },
        lockedPanChordForKey: (Int) -> KeyChord? = { null },
    ): Pair<Double, Double> {
        val dt = deltaSeconds.takeIf { it.isFinite() && it > 0f }?.coerceAtMost(0.1f)?.toDouble() ?: return 0.0 to 0.0
        val sens = panSensitivity.takeIf { it.isFinite() }?.coerceIn(UserSettings.MIN_SENSITIVITY, UserSettings.MAX_SENSITIVITY)?.toDouble() ?: 1.0
        val ctrl = isKeyPressed(Input.Keys.CONTROL_LEFT) || isKeyPressed(Input.Keys.CONTROL_RIGHT)
        val shift = isKeyPressed(Input.Keys.SHIFT_LEFT) || isKeyPressed(Input.Keys.SHIFT_RIGHT)
        val alt = isKeyPressed(Input.Keys.ALT_LEFT) || isKeyPressed(Input.Keys.ALT_RIGHT)
        fun isPanHeld(action: KeyBindAction): Boolean {
            val chord = keyBindings.chordOf(action)
            if (chord.isUnbound || !isKeyPressed(chord.keycode) || isPanKeySuppressed(chord.keycode)) return false
            val lockedChord = lockedPanChordForKey(chord.keycode)
            if (lockedChord != null) {
                if (chord != lockedChord) return false
                return chord.matches(
                    pressedKeycode = chord.keycode,
                    ctrlPressed = ctrl,
                    shiftPressed = shift,
                    altPressed = alt,
                    ignoreOptionalShift = false,
                    ignoreOptionalAlt = false,
                )
            }
            return matchesCameraPanChord(chord, keyBindings, ctrl, shift, alt, suppressReplayBoundKeys)
        }
        var dirX = 0.0
        var dirY = 0.0
        if (isPanHeld(KeyBindAction.CAMERA_LEFT)) dirX -= 1.0
        if (isPanHeld(KeyBindAction.CAMERA_RIGHT)) dirX += 1.0
        if (isPanHeld(KeyBindAction.CAMERA_UP)) dirY -= 1.0
        if (isPanHeld(KeyBindAction.CAMERA_DOWN)) dirY += 1.0

        if (windowEdgeScrollEnabled && allowEdgeScroll && windowWidth >= 120 && windowHeight >= 120 &&
            pointerScreenX in 0 until windowWidth && pointerScreenY in 0 until windowHeight
        ) {
            val edgePx = EDGE_SCROLL_MARGIN_PX
            if (pointerScreenX < edgePx) dirX -= 1.0
            else if (pointerScreenX >= windowWidth - edgePx) dirX += 1.0
            if (pointerScreenY < edgePx) dirY -= 1.0
            else if (pointerScreenY >= windowHeight - edgePx) dirY += 1.0
        }

        dirX = dirX.coerceIn(-1.0, 1.0)
        dirY = dirY.coerceIn(-1.0, 1.0)
        if (dirX == 0.0 && dirY == 0.0) return 0.0 to 0.0

        val norm = if (dirX != 0.0 && dirY != 0.0) INV_SQRT_2 else 1.0
        val speedUi = BASE_PAN_UI_UNITS_PER_SEC * sens * dt * norm
        // MapProjection.panBy(uiDx, uiDy) shifts camera.center by (-uiDx/scale, +uiDy/scale)
        val uiDx = -dirX * speedUi
        val uiDy = dirY * speedUi
        return uiDx to uiDy
    }

    const val BASE_PAN_UI_UNITS_PER_SEC: Double = 540.0
    const val EDGE_SCROLL_MARGIN_PX: Int = 10
    private const val INV_SQRT_2: Double = 0.7071067811865475
}
