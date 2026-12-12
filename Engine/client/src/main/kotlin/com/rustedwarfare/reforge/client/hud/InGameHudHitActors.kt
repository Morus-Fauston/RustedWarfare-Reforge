package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.Touchable
import kotlin.math.abs
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*

/**
 * Interactive Scene2D hit-area actors and spectator chrome controller extracted from [InGameHudOverlay].
 */
internal class HudTypeChipActor(
    private val touchControlsProvider: () -> Boolean,
    private val modifierKeyPressed: (Int) -> Boolean,
    private val onLeftClick: (ctrlDown: Boolean, shiftDown: Boolean) -> Unit,
    private val onRightClickOrLongPress: () -> Unit,
) : Actor() {
    var hovered: Boolean = false
        private set
    val longPressProgress: Float
        get() = if (pressedDown && pressedButton == Input.Buttons.LEFT && touchControlsProvider() && !longPressTriggered) {
            (pressElapsedSec / InGameHudOverlay.LONG_PRESS_REMOVE_SEC).coerceIn(0f, 1f)
        } else {
            0f
        }
    private var pressedDown: Boolean = false
    private var pressedButton: Int = -1
    private var capturedPointer: Int = -1
    private var pressElapsedSec: Float = 0f
    private var longPressTriggered: Boolean = false
    private var ctrlAtPress: Boolean = false
    private var shiftAtPress: Boolean = false

    init {
        touchable = Touchable.disabled
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (capturedPointer != -1 || (button != Input.Buttons.LEFT && button != Input.Buttons.RIGHT)) return false
                capturedPointer = pointer
                pressedDown = true
                pressedButton = button
                pressElapsedSec = 0f
                longPressTriggered = false
                ctrlAtPress = modifierKeyPressed(Input.Keys.CONTROL_LEFT) || modifierKeyPressed(Input.Keys.CONTROL_RIGHT)
                shiftAtPress = modifierKeyPressed(Input.Keys.SHIFT_LEFT) || modifierKeyPressed(Input.Keys.SHIFT_RIGHT)
                return true
            }

            override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                if (pointer == capturedPointer && (x < 0f || y < 0f || x > width || y > height)) {
                    pressedDown = false
                }
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (pointer != capturedPointer) return
                val wasLongPressed = longPressTriggered
                val wasPressed = pressedDown && pressedButton == button
                val wasCtrl = ctrlAtPress
                val wasShift = shiftAtPress
                pressedDown = false
                pressedButton = -1
                capturedPointer = -1
                pressElapsedSec = 0f
                longPressTriggered = false
                ctrlAtPress = false
                shiftAtPress = false
                if (event.isTouchFocusCancel || !wasPressed || wasLongPressed) return
                if (x < 0f || y < 0f || x > width || y > height) return
                if (button == Input.Buttons.RIGHT) {
                    onRightClickOrLongPress()
                } else if (button == Input.Buttons.LEFT) {
                    val ctrlDown = wasCtrl || modifierKeyPressed(Input.Keys.CONTROL_LEFT) || modifierKeyPressed(Input.Keys.CONTROL_RIGHT)
                    val shiftDown = wasShift || modifierKeyPressed(Input.Keys.SHIFT_LEFT) || modifierKeyPressed(Input.Keys.SHIFT_RIGHT)
                    onLeftClick(ctrlDown, shiftDown)
                }
            }

            override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                if (pointer == -1) hovered = true
            }

            override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                if (pointer == -1) hovered = false
            }
        })
    }

    override fun act(delta: Float) {
        super.act(delta)
        if (pressedDown && pressedButton == Input.Buttons.LEFT && touchControlsProvider() && !longPressTriggered) {
            pressElapsedSec += delta.coerceAtLeast(0f)
            if (pressElapsedSec >= InGameHudOverlay.LONG_PRESS_REMOVE_SEC) {
                longPressTriggered = true
                pressedDown = false
                onRightClickOrLongPress()
            }
        }
    }

    fun setActiveBounds(x: Float, y: Float, w: Float, h: Float) {
        isVisible = true
        setBounds(x, y, w, h)
        touchable = Touchable.enabled
    }

    fun disable() {
        hovered = false
        pressedDown = false
        pressedButton = -1
        capturedPointer = -1
        pressElapsedSec = 0f
        longPressTriggered = false
        ctrlAtPress = false
        shiftAtPress = false
        isVisible = false
        touchable = Touchable.disabled
        setBounds(0f, 0f, 0f, 0f)
    }
}

internal class HudHitActor(
    private val onClick: () -> Unit,
    private val acceptRightClick: Boolean = false,
    private val onTouchHorizontalSwipe: ((Float) -> Unit)? = null,
    private val canTouchHorizontalSwipe: () -> Boolean = { false },
) : Actor() {
    var hovered: Boolean = false
        private set
    private var capturedPointer: Int = -1
    private var pressStageX: Float = 0f
    private var lastDragStageX: Float = 0f
    private var swiping: Boolean = false

    init {
        touchable = Touchable.disabled
        addListener(object : InputListener() {
            private fun acceptedButton(button: Int): Boolean =
                button == Input.Buttons.LEFT || (acceptRightClick && button == Input.Buttons.RIGHT)

            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (capturedPointer != -1 || !acceptedButton(button)) return false
                capturedPointer = pointer
                pressStageX = event.stageX
                lastDragStageX = event.stageX
                swiping = false
                return true
            }

            override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                if (pointer != capturedPointer || onTouchHorizontalSwipe == null) return
                val totalDx = abs(event.stageX - pressStageX)
                if (!swiping && canTouchHorizontalSwipe() && totalDx > 10f) {
                    swiping = true
                }
                if (swiping) {
                    val stepDx = event.stageX - lastDragStageX
                    lastDragStageX = event.stageX
                    onTouchHorizontalSwipe.invoke(stepDx)
                } else {
                    lastDragStageX = event.stageX
                }
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (pointer != capturedPointer) return
                val wasSwiping = swiping
                capturedPointer = -1
                swiping = false
                if (!wasSwiping && !event.isTouchFocusCancel && acceptedButton(button) && x >= 0f && y >= 0f && x <= width && y <= height) {
                    onClick()
                }
            }

            override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                if (pointer == -1) hovered = true
            }

            override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                if (pointer == -1) hovered = false
            }
        })
    }

    fun setActiveBounds(x: Float, y: Float, w: Float, h: Float) {
        isVisible = true
        setBounds(x, y, w, h)
        touchable = Touchable.enabled
    }

    fun disable() {
        hovered = false
        capturedPointer = -1
        swiping = false
        isVisible = false
        touchable = Touchable.disabled
        setBounds(0f, 0f, 0f, 0f)
    }
}

internal class HudSpectatorChromeController(
    private val callbacks: InGameHudCallbacks,
    private val touchControlsProvider: () -> Boolean,
    private val snapshotProvider: () -> HudSnapshot?,
    private val bodyFontProvider: () -> BitmapFont,
    private val measureCellWidth: (String, BitmapFont) -> Float,
    private val onRelayoutRequested: () -> Unit,
) {
    var scoreboardCollapsed: Boolean = false
        private set
    val perspectiveBarRect = Rectangle()
    val scoreboardRect = Rectangle()
    var barScrollX: Float = 0f
        private set
    private var barContentW: Float = 0f
    val barMaxScrollX: Float
        get() = (barContentW - perspectiveBarRect.width).coerceAtLeast(0f)

    private fun handleSwipeDelta(deltaStageX: Float) {
        val maxS = barMaxScrollX
        if (maxS <= 0.5f) return
        barScrollX = (barScrollX - deltaStageX).coerceIn(0f, maxS)
        positionPerspectiveButtons()
    }

    val perspectiveGroup: Group = object : Group() {
        init {
            isTransform = false
            touchable = Touchable.childrenOnly
        }
        override fun hit(x: Float, y: Float, touchable: Boolean): Actor? {
            if (touchable && this.touchable == Touchable.disabled) return null
            if (!isVisible) return null
            if (perspectiveBarRect.width <= 0f || perspectiveBarRect.height <= 0f) return null
            if (!perspectiveBarRect.contains(x, y)) return null
            return super.hit(x, y, touchable)
        }
    }

    val btnSpectatorAll = HudHitActor(
        onClick = { callbacks.onSelectSpectatorPerspective(null) },
        onTouchHorizontalSwipe = { dx -> if (touchControlsProvider()) handleSwipeDelta(dx) },
        canTouchHorizontalSwipe = { touchControlsProvider() && barMaxScrollX > 0.5f },
    )
    val btnSpectatorSeats = List(MatchSeatConfig.MAX_SEATS) { idx ->
        HudHitActor(
            onClick = {
                snapshotProvider()?.spectatorSeats?.getOrNull(idx)?.let { seat ->
                    callbacks.onSelectSpectatorPerspective(seat.playerId)
                }
            },
            onTouchHorizontalSwipe = { dx -> if (touchControlsProvider()) handleSwipeDelta(dx) },
            canTouchHorizontalSwipe = { touchControlsProvider() && barMaxScrollX > 0.5f },
        )
    }
    val btnScoreboardToggle = HudHitActor(onClick = {
        scoreboardCollapsed = !scoreboardCollapsed
        onRelayoutRequested()
    })
    val btnScoreboardRows = List(MatchSeatConfig.MAX_SEATS) { idx ->
        HudHitActor(onClick = {
            snapshotProvider()?.spectatorSeats?.getOrNull(idx)?.let { seat ->
                callbacks.onSelectSpectatorPerspective(seat.playerId)
            }
        })
    }

    fun attachTo(parent: Group) {
        perspectiveGroup.addActor(btnSpectatorAll)
        btnSpectatorSeats.forEach(perspectiveGroup::addActor)
        parent.addActor(perspectiveGroup)
        parent.addActor(btnScoreboardToggle)
        btnScoreboardRows.forEach(parent::addActor)
    }

    fun scoreboardBottomY(snap: HudSnapshot?): Float? =
        if (scoreboardRect.height > 0f && snap?.isAllAiSpectator == true) scoreboardRect.y else null

    fun setScoreboardCollapsed(collapsed: Boolean) {
        if (scoreboardCollapsed != collapsed) {
            scoreboardCollapsed = collapsed
            onRelayoutRequested()
        }
    }

    fun setScrollXForTest(offset: Float) {
        barScrollX = offset.coerceIn(0f, barMaxScrollX)
        positionPerspectiveButtons()
    }

    fun relayout(
        snap: HudSnapshot?,
        layout: HudOverlayLayout,
        debugActive: Boolean,
        debugLeftColumnBottomY: Float?,
        activeSafeInsets: DisplaySafeInsets,
    ) {
        if (snap == null || !snap.isAllAiSpectator || snap.menuOpen || snap.simPaused) {
            disable()
            return
        }
        val touchMode = touchControlsProvider()
        val sysRect = layout.systemBarRect
        val sysY = sysRect.y
        val barH = sysRect.height
        val maxRight = (layout.sidebarLeft - 8f).coerceAtLeast(sysRect.x + sysRect.width + 48f)
        val startX = sysRect.x + sysRect.width + 8f
        val availBarW = (maxRight - startX).coerceAtLeast(0f)
        val allLabel = if (touchMode) {
            UiStrings.get("spectator.allMap", snap.language)
        } else {
            "${UiStrings.get("spectator.allMap", snap.language)} (`)"
        }
        val wAll = measureCellWidth(allLabel, bodyFontProvider())
        val seats = snap.spectatorSeats
        if (touchMode && availBarW >= wAll) {
            var totalW = wAll
            for (i in seats.indices) {
                val seat = seats[i]
                totalW += if (seat.slotNumber >= 10) 42f else 38f
            }
            barContentW = totalW
            perspectiveBarRect.set(startX, sysY, minOf(totalW, availBarW), barH)
            barScrollX = barScrollX.coerceIn(0f, barMaxScrollX)
            positionPerspectiveButtons()
        } else if (!touchMode && startX + wAll <= maxRight) {
            barScrollX = 0f
            var px = startX
            btnSpectatorAll.setActiveBounds(px, sysY, wAll, barH)
            px += wAll
            for (i in btnSpectatorSeats.indices) {
                val seat = seats.getOrNull(i)
                if (seat != null) {
                    val cellW = if (seat.slotNumber >= 10) 34f else 28f
                    if (px + cellW <= maxRight) {
                        btnSpectatorSeats[i].setActiveBounds(px, sysY, cellW, barH)
                        px += cellW
                    } else {
                        btnSpectatorSeats[i].disable()
                    }
                } else {
                    btnSpectatorSeats[i].disable()
                }
            }
            barContentW = px - startX
            perspectiveBarRect.set(startX, sysY, px - startX, barH)
        } else {
            perspectiveBarRect.set(0f, 0f, 0f, 0f)
            barScrollX = 0f
            barContentW = 0f
            btnSpectatorAll.disable()
            btnSpectatorSeats.forEach { it.disable() }
        }

        // Collapsible economy & forces comparison panel below the top-left system bar
        val panelX = sysRect.x
        val panelW = 292f.coerceAtMost((layout.sidebarLeft - panelX - UiTokens.SCREEN_MARGIN).coerceAtLeast(220f))
        val headerH = if (touchMode) UiTokens.SPECTATOR_HEADER_H_TOUCH else UiTokens.SPECTATOR_HEADER_H_PC
        val rowH = if (touchMode) UiTokens.SPECTATOR_ROW_H_TOUCH else UiTokens.SPECTATOR_ROW_H_PC
        val bodyRows = if (scoreboardCollapsed) 0 else seats.size.coerceAtMost(btnScoreboardRows.size)
        val panelH = headerH + bodyRows * rowH + if (bodyRows > 0) 2f else 0f
        val dbgBottom = if (debugActive) debugLeftColumnBottomY else null
        val panelTop = if (dbgBottom != null) minOf(sysY - 6f, dbgBottom - 6f) else (sysY - 6f)
        val panelY = (panelTop - panelH).coerceAtLeast(activeSafeInsets.bottom.coerceAtLeast(0f) + UiTokens.SCREEN_MARGIN)
        scoreboardRect.set(panelX, panelY, panelW, panelH)
        btnScoreboardToggle.setActiveBounds(panelX, panelY + panelH - headerH, panelW, headerH)
        for (i in btnScoreboardRows.indices) {
            if (!scoreboardCollapsed && i < bodyRows) {
                val ry = panelY + panelH - headerH - (i + 1) * rowH
                btnScoreboardRows[i].setActiveBounds(panelX, ry, panelW, rowH)
            } else {
                btnScoreboardRows[i].disable()
            }
        }
    }

    private fun positionPerspectiveButtons() {
        val snap = snapshotProvider() ?: return
        if (!touchControlsProvider() || perspectiveBarRect.width <= 0f) return
        val startX = perspectiveBarRect.x
        val viewRight = perspectiveBarRect.x + perspectiveBarRect.width
        val sysY = perspectiveBarRect.y
        val barH = perspectiveBarRect.height
        val allLabel = UiStrings.get("spectator.allMap", snap.language)
        val wAll = measureCellWidth(allLabel, bodyFontProvider())
        var px = startX - barScrollX
        btnSpectatorAll.setActiveBounds(px, sysY, wAll, barH)
        if (px + wAll <= startX + 1f || px >= viewRight - 1f) {
            btnSpectatorAll.touchable = Touchable.disabled
        }
        px += wAll
        val seats = snap.spectatorSeats
        for (i in btnSpectatorSeats.indices) {
            val seat = seats.getOrNull(i)
            if (seat != null) {
                val cellW = if (seat.slotNumber >= 10) 42f else 38f
                btnSpectatorSeats[i].setActiveBounds(px, sysY, cellW, barH)
                if (px + cellW <= startX + 1f || px >= viewRight - 1f) {
                    btnSpectatorSeats[i].touchable = Touchable.disabled
                }
                px += cellW
            } else {
                btnSpectatorSeats[i].disable()
            }
        }
    }

    fun disable() {
        perspectiveBarRect.set(0f, 0f, 0f, 0f)
        scoreboardRect.set(0f, 0f, 0f, 0f)
        barScrollX = 0f
        barContentW = 0f
        btnSpectatorAll.disable()
        btnSpectatorSeats.forEach { it.disable() }
        btnScoreboardToggle.disable()
        btnScoreboardRows.forEach { it.disable() }
    }

    fun containsPoint(stageX: Float, stageY: Float): Boolean {
        if (perspectiveBarRect.width > 0f && perspectiveBarRect.contains(stageX, stageY)) return true
        if (scoreboardRect.width > 0f && scoreboardRect.contains(stageX, stageY)) return true
        return false
    }

    fun appendDrawnActions(snap: HudSnapshot, list: MutableList<DrawnAction>) {
        val lang = snap.language
        if (btnSpectatorAll.isVisible && btnSpectatorAll.touchable == Touchable.enabled) {
            list += DrawnAction("spectator-view-all", btnSpectatorAll, UiStrings.get("spectator.allMap", lang), enabled = true)
        }
        snap.spectatorSeats.forEachIndexed { idx, seat ->
            val actor = btnSpectatorSeats.getOrNull(idx)
            if (actor != null && actor.isVisible && actor.touchable == Touchable.enabled) {
                list += DrawnAction("spectator-view-seat:${seat.playerId}", actor, "${seat.slotNumber}", enabled = true)
            }
        }
        if (btnScoreboardToggle.isVisible && btnScoreboardToggle.touchable == Touchable.enabled) {
            list += DrawnAction("spectator-scoreboard-toggle", btnScoreboardToggle, UiStrings.get("spectator.scoreboardTitle", lang), enabled = true)
        }
    }

    fun draw(
        modalRenderer: HudInMatchModalRenderer,
        batch: Batch,
        white: TextureRegion,
        snap: HudSnapshot,
        alpha: Float,
        stage: Stage?,
    ) {
        modalRenderer.drawSpectatorPerspectiveBar(
            batch = batch,
            white = white,
            barRect = perspectiveBarRect,
            snap = snap,
            allActor = btnSpectatorAll,
            seatActors = btnSpectatorSeats,
            touchControls = touchControlsProvider(),
            alpha = alpha,
            scrollOffsetX = barScrollX,
            maxScrollX = barMaxScrollX,
            stage = stage,
        )
        modalRenderer.drawSpectatorScoreboard(
            batch = batch,
            white = white,
            panelRect = scoreboardRect,
            snap = snap,
            collapsed = scoreboardCollapsed,
            headerActor = btnScoreboardToggle,
            rowActors = btnScoreboardRows,
            alpha = alpha,
        )
    }
}
