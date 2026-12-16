package com.rustedwarfare.reforge.client.input
import com.badlogic.gdx.Input
import com.rustedwarfare.reforge.client.*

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
    ): Pair<Double, Double> {
        val dt = deltaSeconds.takeIf { it.isFinite() && it > 0f }?.coerceAtMost(0.1f)?.toDouble() ?: return 0.0 to 0.0
        val sens = panSensitivity.takeIf { it.isFinite() }?.coerceIn(UserSettings.MIN_SENSITIVITY, UserSettings.MAX_SENSITIVITY)?.toDouble() ?: 1.0
        var dirX = 0.0
        var dirY = 0.0
        if (isKeyPressed(Input.Keys.LEFT)) dirX -= 1.0
        if (isKeyPressed(Input.Keys.RIGHT)) dirX += 1.0
        if (isKeyPressed(Input.Keys.UP)) dirY -= 1.0
        if (isKeyPressed(Input.Keys.DOWN)) dirY += 1.0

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
