package com.rustedwarfare.reforge.client.input
import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.hypot
import kotlin.math.pow
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/** Result classification for [SandboxSession.smartTouchTap] (`ADR-023` §5 / `UI-P006-002`). */
internal enum class SmartTouchTapOutcome {
    ATTACK_ORDERED,
    ORDER_ISSUED,
    ORDER_REJECTED,
    SELECTED_UNIT,
    SELECTED_SAME_TYPE,
    SELECTED_BLUEPRINT,
    CLEARED_SELECTION,
    NO_OP,
}

/**
 * State of the single auto-resetting contextual `队列` (Queue) touch modifier capsule (`ADR-023` §6.1).
 * - [OFF]: inactive.
 * - [HELD]: active while a finger holds the capsule (releases immediately on touch-up if an order/toggle ran,
 *   or promotes to [LOCKED] on a clean quick tap).
 * - [LOCKED]: tapped on for one-handed chained orders; automatically resets to [OFF] when selection changes or clears.
 */
internal enum class TouchQueueModifierState {
    OFF,
    HELD,
    LOCKED,
}

/**
 * State of the on-demand `框选` (Box Select) capsule shown only in `MODERN` + single-finger `PAN` mode (`ADR-023` §6.1).
 * - [OFF]: single-finger drag pans camera.
 * - [HELD]: active while held with left thumb; releases immediately on lift.
 * - [ARMED_ONCE]: tapped for a single box-select drag; auto-rebounds to [OFF] once that box completes.
 */
internal enum class TouchBoxSelectModeState {
    OFF,
    HELD,
    ARMED_ONCE,
}

/** Long-press visual ring feedback snapshot rendered over the battlefield while charging long-press box/inspect. */
internal data class TouchLongPressRingOverlay(
    val uiCenter: Position,
    val progress: Float,
    val isBoxCharge: Boolean,
)

/**
 * Unified parameterized touch battlefield gesture state machine shared by both [TouchControlPreset.MODERN]
 * and [TouchControlPreset.CLASSIC] (`ADR-023` §2, §4.2, §5, §6 / `UI-P006-002`).
 *
 * Responsibilities:
 * - Dual-finger gestures:
 *   - `MODERN`: midpoint-anchored pinch zoom + simultaneous dual-finger pan.
 *   - `CLASSIC`: two-finger diagonal rectangle box-select (commits on lift with 180ms single-tap suppression).
 * - Single-finger idle gestures:
 *   - Drag `>= 10 ref`: pan camera (default) or box-select (when `BOX_SELECT` setting, box capsule, or 0.25s long-press active).
 *   - Stationary hold: `0.25s` on empty ground triggers long-press box-select with ring feedback; `0.40s` on enemy/transport/blueprint
 *     triggers long-press inspect/re-select.
 *   - Tap (`< 10 ref`, not suppressed): delegates to context-aware smart tap.
 * - Minimal modifier state: auto-resetting `队列` capsule and auto-rebounding `框选` capsule.
 */
internal class TouchBattlefieldGestureController(
    private val ownership: TouchPointerOwnership,
    private val settingsProvider: () -> UserSettings,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    // --- Contextual modifier states ---
    var queueModifierState: TouchQueueModifierState = TouchQueueModifierState.OFF
        private set
    private var queueHeldPointer: Int = -1
    private var queueUsedWhileHeld: Boolean = false

    var boxSelectModeState: TouchBoxSelectModeState = TouchBoxSelectModeState.OFF
        private set
    private var boxHeldPointer: Int = -1
    private var boxUsedWhileHeld: Boolean = false

    val queueActive: Boolean
        get() = queueModifierState != TouchQueueModifierState.OFF

    val boxSelectActive: Boolean
        get() = boxSelectModeState != TouchBoxSelectModeState.OFF

    /** Returns `true` when the on-demand `框选` capsule should be displayed (MODERN + PAN idle only). */
    fun shouldShowBoxSelectCapsule(hasActiveTargetState: Boolean): Boolean {
        val s = settingsProvider()
        return !hasActiveTargetState &&
            s.touchControlPreset == TouchControlPreset.MODERN &&
            s.touchSingleFingerDragMode == TouchSingleDragMode.PAN
    }

    // --- Queue capsule lifecycle ---
    fun onQueueCapsuleDown(pointerId: Int): Boolean {
        if (queueHeldPointer != -1) return false
        if (!ownership.claim(pointerId, TouchPointerOwner.MODIFIER_CAPSULE)) return false
        queueHeldPointer = pointerId
        queueUsedWhileHeld = false
        if (queueModifierState == TouchQueueModifierState.OFF) {
            queueModifierState = TouchQueueModifierState.HELD
        }
        return true
    }

    fun onQueueCapsuleUp(pointerId: Int, inside: Boolean, cancelled: Boolean) {
        if (pointerId != queueHeldPointer) return
        queueHeldPointer = -1
        ownership.release(pointerId)
        if (cancelled) {
            queueModifierState = TouchQueueModifierState.OFF
            queueUsedWhileHeld = false
            return
        }
        if (queueUsedWhileHeld) {
            // Left thumb held queue while right hand issued orders -> release turns it off cleanly
            queueModifierState = TouchQueueModifierState.OFF
        } else if (inside) {
            // Clean tap toggles LOCKED <-> OFF
            queueModifierState = if (queueModifierState == TouchQueueModifierState.LOCKED) {
                TouchQueueModifierState.OFF
            } else {
                TouchQueueModifierState.LOCKED
            }
        } else if (queueModifierState == TouchQueueModifierState.HELD) {
            queueModifierState = TouchQueueModifierState.OFF
        }
        queueUsedWhileHeld = false
    }

    fun markQueueConsumed() {
        if (queueHeldPointer != -1) {
            queueUsedWhileHeld = true
        }
    }

    /** Automatically resets locked `队列` modifier when selection changes or becomes empty (`ADR-023` §6.1). */
    fun onSelectionChanged(hasControllableSelection: Boolean) {
        if (!hasControllableSelection || queueModifierState == TouchQueueModifierState.LOCKED) {
            if (queueHeldPointer == -1) {
                queueModifierState = TouchQueueModifierState.OFF
            }
        }
    }

    // --- Box-select capsule lifecycle ---
    fun onBoxCapsuleDown(pointerId: Int): Boolean {
        if (boxHeldPointer != -1) return false
        if (!ownership.claim(pointerId, TouchPointerOwner.MODIFIER_CAPSULE)) return false
        boxHeldPointer = pointerId
        boxUsedWhileHeld = false
        if (boxSelectModeState == TouchBoxSelectModeState.OFF) {
            boxSelectModeState = TouchBoxSelectModeState.HELD
        }
        return true
    }

    fun onBoxCapsuleUp(pointerId: Int, inside: Boolean, cancelled: Boolean) {
        if (pointerId != boxHeldPointer) return
        boxHeldPointer = -1
        ownership.release(pointerId)
        if (cancelled) {
            boxSelectModeState = TouchBoxSelectModeState.OFF
            boxUsedWhileHeld = false
            return
        }
        if (boxUsedWhileHeld) {
            boxSelectModeState = TouchBoxSelectModeState.OFF
        } else if (inside) {
            boxSelectModeState = if (boxSelectModeState == TouchBoxSelectModeState.ARMED_ONCE) {
                TouchBoxSelectModeState.OFF
            } else {
                TouchBoxSelectModeState.ARMED_ONCE
            }
        } else if (boxSelectModeState == TouchBoxSelectModeState.HELD) {
            boxSelectModeState = TouchBoxSelectModeState.OFF
        }
        boxUsedWhileHeld = false
    }

    fun cancelHeldQueue() {
        if (queueHeldPointer != -1) {
            ownership.release(queueHeldPointer)
            queueHeldPointer = -1
        }
        queueUsedWhileHeld = false
        if (queueModifierState == TouchQueueModifierState.HELD) {
            queueModifierState = TouchQueueModifierState.OFF
        }
    }

    fun cancelHeldBox() {
        if (boxHeldPointer != -1) {
            ownership.release(boxHeldPointer)
            boxHeldPointer = -1
        }
        boxUsedWhileHeld = false
        if (boxSelectModeState == TouchBoxSelectModeState.HELD) {
            boxSelectModeState = TouchBoxSelectModeState.OFF
        }
    }

    private fun consumeBoxSelectAfterCommit() {
        if (boxHeldPointer != -1) {
            boxUsedWhileHeld = true
        }
        if (boxSelectModeState == TouchBoxSelectModeState.ARMED_ONCE) {
            boxSelectModeState = TouchBoxSelectModeState.OFF
        }
    }

    // --- Single-finger idle gesture state ---
    private enum class SingleMode {
        PENDING,
        PANNING,
        BOX_SELECTING,
        LONG_PRESS_INSPECTED,
    }

    private data class SingleState(
        val pointerId: Int,
        val startScreenX: Int,
        val startScreenY: Int,
        val startUi: Position,
        var lastUi: Position,
        val startWorld: Position,
        var currentWorld: Position,
        val startMillis: Long,
        var heldSeconds: Float = 0f,
        var mode: SingleMode = SingleMode.PENDING,
        val startedOnEmptyGround: Boolean,
        val hasInspectableTarget: Boolean,
        val selectionAtStart: Set<String>,
    )

    private var single: SingleState? = null

    // --- Dual-finger battlefield gesture state ---
    private enum class DualKind {
        PINCH_ZOOM_PAN,
        CLASSIC_BOX_SELECT,
    }

    private data class DualState(
        val kind: DualKind,
        val pointerA: Int,
        val pointerB: Int,
        var uiA: Position,
        var uiB: Position,
        var worldA: Position,
        var worldB: Position,
        var prevMidUi: Position,
        var prevDistance: Double,
        var committed: Boolean = false,
        val selectionAtStart: Set<String>,
    )

    private var dual: DualState? = null

    val hasActiveSingleOrDual: Boolean
        get() = single != null || dual != null

    /** Active world-space selection rectangle (either single-finger or classic dual-finger diagonal box). */
    fun activeSelectionBox(): Pair<Position, Position>? {
        val d = dual
        if (d != null && d.kind == DualKind.CLASSIC_BOX_SELECT && !d.committed) {
            return d.worldA to d.worldB
        }
        val s = single
        if (s != null && s.mode == SingleMode.BOX_SELECTING) {
            return s.startWorld to s.currentWorld
        }
        return null
    }

    /** Visual charging ring shown during long-press on empty ground (`0.25s`) or inspectable target (`0.40s`). */
    fun longPressRingOverlay(): TouchLongPressRingOverlay? {
        val s = single ?: return null
        if (s.mode != SingleMode.PENDING || s.heldSeconds < 0.06f) return null
        return when {
            s.startedOnEmptyGround && settingsProvider().touchSingleFingerDragMode == TouchSingleDragMode.PAN && !boxSelectActive -> {
                val p = (s.heldSeconds / LONG_PRESS_BOX_SEC).coerceIn(0f, 1f)
                TouchLongPressRingOverlay(s.startUi, p, isBoxCharge = true)
            }
            s.hasInspectableTarget -> {
                val p = (s.heldSeconds / LONG_PRESS_INSPECT_SEC).coerceIn(0f, 1f)
                TouchLongPressRingOverlay(s.startUi, p, isBoxCharge = false)
            }
            else -> null
        }
    }

    fun beginSingleIdle(
        pointerId: Int,
        screenX: Int,
        screenY: Int,
        ui: Position,
        world: Position,
        startedOnEmptyGround: Boolean,
        hasInspectableTarget: Boolean,
        selectionAtStart: Set<String>,
    ) {
        dual = null
        single = SingleState(
            pointerId = pointerId,
            startScreenX = screenX,
            startScreenY = screenY,
            startUi = ui,
            lastUi = ui,
            startWorld = world,
            currentWorld = world,
            startMillis = clockMillis(),
            startedOnEmptyGround = startedOnEmptyGround,
            hasInspectableTarget = hasInspectableTarget,
            selectionAtStart = selectionAtStart,
        )
    }

    fun beginDual(
        map: MapProjection,
        uiPoint: (Int, Int) -> Position?,
        selectionAtStart: Set<String>,
    ): Boolean {
        val pts = ownership.activeBattlefieldPointers()
        if (pts.size < 2) return false
        val pA = pts[0]
        val pB = pts[1]
        val uiA = uiPoint(pA.screenX, pA.screenY) ?: return false
        val uiB = uiPoint(pB.screenX, pB.screenY) ?: return false
        val worldA = map.toWorld(uiA.x, uiA.y) ?: map.clippedWorld(uiA.x, uiA.y) ?: return false
        val worldB = map.toWorld(uiB.x, uiB.y) ?: map.clippedWorld(uiB.x, uiB.y) ?: return false
        single = null
        val preset = settingsProvider().touchControlPreset
        val kind = if (preset == TouchControlPreset.CLASSIC) DualKind.CLASSIC_BOX_SELECT else DualKind.PINCH_ZOOM_PAN
        val mid = Position((uiA.x + uiB.x) * 0.5, (uiA.y + uiB.y) * 0.5)
        val dist = hypot(uiB.x - uiA.x, uiB.y - uiA.y).coerceAtLeast(MIN_PINCH_DISTANCE_UI)
        dual = DualState(
            kind = kind,
            pointerA = pA.pointerId,
            pointerB = pB.pointerId,
            uiA = uiA,
            uiB = uiB,
            worldA = worldA,
            worldB = worldB,
            prevMidUi = mid,
            prevDistance = dist,
            selectionAtStart = selectionAtStart,
        )
        return true
    }

    fun dragSingleIdle(
        pointerId: Int,
        ui: Position,
        map: MapProjection,
        cameraTakeover: (String) -> Unit,
    ): Boolean {
        val s = single ?: return false
        if (s.pointerId != pointerId) return false
        val world = map.toWorld(ui.x, ui.y) ?: map.clippedWorld(ui.x, ui.y) ?: s.currentWorld
        s.currentWorld = world
        if (s.mode == SingleMode.LONG_PRESS_INSPECTED) {
            s.lastUi = ui
            return true
        }
        val totalDist = hypot(ui.x - s.startUi.x, ui.y - s.startUi.y)
        if (s.mode == SingleMode.PENDING && totalDist >= DRAG_THRESHOLD_UI) {
            val useBox = boxSelectActive || settingsProvider().touchSingleFingerDragMode == TouchSingleDragMode.BOX_SELECT
            s.mode = if (useBox) SingleMode.BOX_SELECTING else SingleMode.PANNING
        }
        if (s.mode == SingleMode.PANNING) {
            val dx = ui.x - s.lastUi.x
            val dy = ui.y - s.lastUi.y
            val panSens = settingsProvider().cameraPanSensitivity.takeIf(Float::isFinite)?.coerceIn(0.25f, 3.0f)?.toDouble() ?: 1.0
            if (dx != 0.0 || dy != 0.0) {
                cameraTakeover("touch-pan")
                map.panBy(dx * panSens, dy * panSens)
            }
        }
        s.lastUi = ui
        return true
    }

    fun dragDual(
        pointerId: Int,
        ui: Position,
        map: MapProjection,
        cameraTakeover: (String) -> Unit,
    ): Boolean {
        val d = dual ?: return false
        if (d.committed) return false
        val world = map.toWorld(ui.x, ui.y) ?: map.clippedWorld(ui.x, ui.y)
        when (pointerId) {
            d.pointerA -> {
                d.uiA = ui
                if (world != null) d.worldA = world
            }
            d.pointerB -> {
                d.uiB = ui
                if (world != null) d.worldB = world
            }
            else -> return false
        }
        if (d.kind == DualKind.PINCH_ZOOM_PAN) {
            val mid = Position((d.uiA.x + d.uiB.x) * 0.5, (d.uiA.y + d.uiB.y) * 0.5)
            val dist = hypot(d.uiB.x - d.uiA.x, d.uiB.y - d.uiA.y).coerceAtLeast(MIN_PINCH_DISTANCE_UI)
            val midDx = mid.x - d.prevMidUi.x
            val midDy = mid.y - d.prevMidUi.y
            val ratioRaw = dist / d.prevDistance.coerceAtLeast(MIN_PINCH_DISTANCE_UI)
            val zoomSens = settingsProvider().cameraZoomSensitivity.takeIf(Float::isFinite)?.coerceIn(0.25f, 3.0f)?.toDouble() ?: 1.0
            val zoomFactor = ratioRaw.pow(zoomSens)
            if (midDx != 0.0 || midDy != 0.0) {
                cameraTakeover("touch-pinch")
                map.panBy(midDx, midDy)
            }
            if (kotlin.math.abs(zoomFactor - 1.0) > 1e-4) {
                cameraTakeover("touch-pinch")
                map.setZoomPreservingAnchor(map.camera.zoom * zoomFactor, mid.x, mid.y, keepCenter = false)
            }
            d.prevMidUi = mid
            d.prevDistance = dist
        }
        return true
    }

    /** Advances stationary hold timers (`0.25s` long-press box select / `0.40s` long-press inspect). */
    fun tick(
        deltaSeconds: Float,
        onLongPressInspect: (Position) -> Boolean,
    ): Boolean {
        val s = single ?: return false
        if (s.mode != SingleMode.PENDING || !deltaSeconds.isFinite() || deltaSeconds <= 0f) return false
        s.heldSeconds += deltaSeconds
        if (s.startedOnEmptyGround && !boxSelectActive &&
            settingsProvider().touchSingleFingerDragMode == TouchSingleDragMode.PAN &&
            s.heldSeconds >= LONG_PRESS_BOX_SEC
        ) {
            s.mode = SingleMode.BOX_SELECTING
            return true
        }
        if (s.hasInspectableTarget && s.heldSeconds >= LONG_PRESS_INSPECT_SEC) {
            if (onLongPressInspect(s.startWorld)) {
                s.mode = SingleMode.LONG_PRESS_INSPECTED
                return true
            }
        }
        return false
    }

    /** Completes a dual-finger gesture on finger lift (freezes/commits on first finger lift to prevent trailing-finger jump). */
    fun releaseDual(
        pointerId: Int,
        remainingBattlefieldCount: Int,
        onCommitBox: (start: Position, end: Position, mode: SelectionMode, selectionAtStart: Set<String>) -> Unit,
    ): Boolean {
        val d = dual ?: return false
        if (pointerId != d.pointerA && pointerId != d.pointerB) return false
        if (!d.committed) {
            d.committed = true
            if (d.kind == DualKind.CLASSIC_BOX_SELECT) {
                val span = hypot(d.uiB.x - d.uiA.x, d.uiB.y - d.uiA.y)
                if (span >= MIN_CLASSIC_BOX_SPAN_UI) {
                    val selMode = if (queueActive) SelectionMode.ADD else SelectionMode.REPLACE
                    if (queueActive) markQueueConsumed()
                    onCommitBox(d.worldA, d.worldB, selMode, d.selectionAtStart)
                }
            }
        }
        if (remainingBattlefieldCount <= 0) {
            dual = null
        }
        return true
    }

    /** Completes a single-finger idle gesture on lift: commits box select, ends pan, or dispatches smart tap. */
    fun releaseSingleIdle(
        pointerId: Int,
        screenX: Int,
        screenY: Int,
        ui: Position,
        map: MapProjection,
        onCommitBox: (start: Position, end: Position, mode: SelectionMode, selectionAtStart: Set<String>) -> Unit,
        onSmartTap: (world: Position, screenX: Int, screenY: Int, queueActive: Boolean) -> Unit,
    ): Boolean {
        val s = single ?: return false
        if (s.pointerId != pointerId) return false
        single = null
        when (s.mode) {
            SingleMode.BOX_SELECTING -> {
                val endWorld = map.toWorld(ui.x, ui.y) ?: map.clippedWorld(ui.x, ui.y) ?: s.currentWorld
                val selMode = if (queueActive) SelectionMode.ADD else SelectionMode.REPLACE
                if (queueActive) markQueueConsumed()
                onCommitBox(s.startWorld, endWorld, selMode, s.selectionAtStart)
                consumeBoxSelectAfterCommit()
            }
            SingleMode.PANNING, SingleMode.LONG_PRESS_INSPECTED -> Unit
            SingleMode.PENDING -> {
                if (!ownership.isSingleTapSuppressed()) {
                    val tapWorld = map.toWorld(ui.x, ui.y) ?: s.startWorld
                    val useQueue = queueActive
                    if (useQueue) markQueueConsumed()
                    onSmartTap(tapWorld, screenX, screenY, useQueue)
                }
            }
        }
        return true
    }

    fun cancelBattlefieldGesturesOnly() {
        single = null
        dual = null
    }

    fun clearAll() {
        single = null
        dual = null
        if (queueHeldPointer != -1) {
            ownership.release(queueHeldPointer)
            queueHeldPointer = -1
        }
        if (boxHeldPointer != -1) {
            ownership.release(boxHeldPointer)
            boxHeldPointer = -1
        }
        queueModifierState = TouchQueueModifierState.OFF
        queueUsedWhileHeld = false
        boxSelectModeState = TouchBoxSelectModeState.OFF
        boxUsedWhileHeld = false
    }

    companion object {
        const val DRAG_THRESHOLD_UI: Double = 10.0
        const val LONG_PRESS_BOX_SEC: Float = 0.25f
        const val LONG_PRESS_INSPECT_SEC: Float = 0.40f
        const val MIN_PINCH_DISTANCE_UI: Double = 12.0
        const val MIN_CLASSIC_BOX_SPAN_UI: Double = 12.0
        const val TOUCH_TAP_SLOP_REF: Double = 22.0
        const val TOUCH_DOUBLE_TAP_SLOP_REF: Double = 24.0
    }
}
