package com.rustedwarfare.reforge.client.hud

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.assets.DisplaySafeInsets
import com.rustedwarfare.reforge.client.assets.UiFontSet
import com.rustedwarfare.reforge.client.assets.UiTheme
import com.rustedwarfare.reforge.client.assets.UiThemeColors
import com.rustedwarfare.reforge.client.assets.UiThemeProvider
import com.rustedwarfare.reforge.client.assets.UiTokens
import com.rustedwarfare.reforge.client.input.TouchPointerOwner
import com.rustedwarfare.reforge.client.input.TouchPointerOwnership
import kotlin.math.ceil

/** Immutable view model for a single sub-world tab in [HudSubWorldSwitchBar] (`ENG-P039-004`). */
internal data class HudSubWorldTabModel(
    val worldId: String,
    val label: String,
    val active: Boolean,
    val hasOwnAliveUnits: Boolean,
)

/**
 * Compact constructivist top-bar sub-world selector (`ENG-P039-004`):
 * - **Single-world contract (`worlds.size <= 1`)**: `isVisible = false`, `touchable = Touchable.disabled`,
 *   zero bounds, zero child actors, zero hit rects, and zero draw calls (100% indistinguishable from
 *   Phase 12 single-world HUD).
 * - **Multi-world contract (`worlds.size >= 2`)**: sits cleanly in the top battlefield info bar right
 *   of `systemBarRect` (or wraps cleanly onto row 2 below `systemBarRect` / spectator bar when space
 *   is tight or notch `DisplaySafeInsets` shrink the top span), clamping strictly within safe margins
 *   and right-sidebar / detached-minimap boundaries.
 */
internal class HudSubWorldSwitchBar(
    private val skin: Skin,
    private val touchControlsProvider: () -> Boolean,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val onSelectWorld: (String) -> Unit,
    private val themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
    private val touchOwnership: TouchPointerOwnership? = null,
) : Group() {
    private val touchControls: Boolean get() = touchControlsProvider()
    private val colors: UiThemeColors get() = themeProvider.currentTheme().colors
    private val drawPrimitives = HudDrawPrimitives()

    private val tabActors = LinkedHashMap<String, SubWorldTabActor>()
    private var tabs: List<HudSubWorldTabModel> = emptyList()
    private val barBounds = Rectangle()
    private var visibleBar: Boolean = false
    private var occupiesSecondRow: Boolean = false

    val isOnSecondRow: Boolean get() = visibleBar && occupiesSecondRow
    val bottomYIfSecondRow: Float? get() = if (visibleBar && occupiesSecondRow) barBounds.y else null
    val rightXIfFirstRow: Float? get() = if (visibleBar && !occupiesSecondRow) barBounds.x + barBounds.width else null
    val tabCountForTest: Int get() = if (visibleBar) tabActors.size else 0

    private inner class SubWorldTabActor(var model: HudSubWorldTabModel) : Actor() {
        var hovered: Boolean = false
            private set
        var pressed: Boolean = false
            private set
        private var pressPointer: Int = -1

        fun cancelPress() {
            val ptr = pressPointer
            pressed = false
            pressPointer = -1
            if (ptr != -1 && touchControls) {
                touchOwnership?.release(ptr)
            }
        }

        init {
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (pressPointer != -1 || button != Input.Buttons.LEFT) return false
                    if (!touchControls && pointer != 0) return false
                    if (touchControls && touchOwnership != null && !touchOwnership.claim(pointer, TouchPointerOwner.HUD_CONTROL)) {
                        return false
                    }
                    pressPointer = pointer
                    pressed = true
                    event.stop()
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != pressPointer) return
                    val wasPressed = pressed
                    cancelPress()
                    event.stop()
                    if (!wasPressed || event.isTouchFocusCancel) return
                    if (x in 0f..width && y in 0f..height) {
                        onSelectWorld(model.worldId)
                    }
                }

                override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                    if (pointer == -1 && !touchControls) hovered = true
                }

                override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                    if (pointer == -1) hovered = false
                }
            })
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            drawTab(batch, this, parentAlpha)
        }
    }

    fun cancelActivePresses() {
        tabActors.values.forEach { it.cancelPress() }
    }

    fun update(
        visible: Boolean,
        worlds: List<HudSubWorldTabModel>,
        sysBarRect: Rectangle,
        maxRightX: Float,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
        isSpectatorMode: Boolean = false,
        spectatorBarBottomY: Float? = null,
    ) {
        if (!visible || worlds.size <= 1) {
            hideCompletely()
            return
        }
        visibleBar = true
        isVisible = true
        touchable = Touchable.childrenOnly

        val prevIds = tabs.map { it.worldId }
        val nextIds = worlds.map { it.worldId }
        tabs = worlds
        if (prevIds != nextIds) {
            cancelActivePresses()
            clearChildren()
            tabActors.clear()
            for (model in worlds) {
                val actor = SubWorldTabActor(model)
                tabActors[model.worldId] = actor
                addActor(actor)
            }
        } else {
            for (model in worlds) {
                tabActors[model.worldId]?.model = model
            }
        }

        val font = tabFont()
        val tabH = if (touchControls) TOUCH_TAB_H else sysBarRect.height.coerceAtLeast(PC_TAB_H)
        val desiredWidths = FloatArray(worlds.size) { i ->
            val textW = ceil(drawPrimitives.measureWidth(font, worlds[i].label))
            (TAB_PAD_L + DOT_SIZE + DOT_GAP + textW + TAB_PAD_R).coerceIn(MIN_TAB_W, MAX_TAB_W)
        }
        val gapsW = (worlds.size - 1).coerceAtLeast(0) * TAB_GAP
        val desiredStripW = desiredWidths.sum() + gapsW + OUTER_PAD * 2f

        val safeLeft = safeInsets.left.coerceAtLeast(0f)
        val row1Left = sysBarRect.x + sysBarRect.width + BAR_GAP_FROM_SYSBAR
        val row1Avail = (maxRightX - row1Left).coerceAtLeast(0f)
        val row2Left = safeLeft + UiTokens.SCREEN_MARGIN
        val row2Avail = (maxRightX - row2Left).coerceAtLeast(MIN_TAB_W * 2f + TAB_GAP + OUTER_PAD * 2f)

        val placeOnRow1 = !isSpectatorMode && desiredStripW <= row1Avail
        occupiesSecondRow = !placeOnRow1
        val originX = if (placeOnRow1) row1Left else row2Left
        val availW = if (placeOnRow1) row1Avail else row2Avail
        val originY = if (placeOnRow1) {
            sysBarRect.y + (sysBarRect.height - tabH) * 0.5f
        } else {
            val anchorTop = (spectatorBarBottomY ?: sysBarRect.y) - ROW2_TOP_GAP
            (anchorTop - tabH).coerceAtLeast(40f)
        }

        val finalWidths = FloatArray(worlds.size)
        if (desiredStripW <= availW || desiredWidths.sum() <= 1f) {
            for (i in desiredWidths.indices) finalWidths[i] = desiredWidths[i]
        } else {
            val budget = (availW - gapsW - OUTER_PAD * 2f).coerceAtLeast(worlds.size * COMPACT_MIN_TAB_W)
            val totalDesired = desiredWidths.sum()
            for (i in desiredWidths.indices) {
                finalWidths[i] = (desiredWidths[i] / totalDesired * budget).coerceAtLeast(COMPACT_MIN_TAB_W)
            }
        }
        val stripW = (finalWidths.sum() + gapsW + OUTER_PAD * 2f).coerceAtMost(availW.coerceAtLeast(MIN_TAB_W))
        barBounds.set(originX, originY, stripW, tabH)

        var cx = originX + OUTER_PAD
        val innerH = (tabH - OUTER_PAD * 2f).coerceAtLeast(18f)
        val innerY = originY + OUTER_PAD
        for (i in worlds.indices) {
            val actor = tabActors[worlds[i].worldId] ?: continue
            val w = finalWidths[i]
            actor.setBounds(cx, innerY, w, innerH)
            actor.touchable = Touchable.enabled
            cx += w + TAB_GAP
        }
    }

    private fun hideCompletely() {
        cancelActivePresses()
        if (tabActors.isNotEmpty()) {
            clearChildren()
            tabActors.clear()
        }
        tabs = emptyList()
        visibleBar = false
        occupiesSecondRow = false
        isVisible = false
        touchable = Touchable.disabled
        barBounds.set(0f, 0f, 0f, 0f)
    }

    override fun hit(x: Float, y: Float, touchable: Boolean): Actor? {
        if (!isVisible || !visibleBar || tabs.size <= 1) return null
        if (!barBounds.contains(x, y)) return null
        return super.hit(x, y, touchable)
    }

    fun containsPoint(stageX: Float, stageY: Float): Boolean =
        isVisible && visibleBar && tabs.size > 1 && barBounds.contains(stageX, stageY)

    fun barBoundsForTest(): Rectangle = Rectangle(barBounds)

    fun drawnActions(): List<DrawnAction> {
        if (!isVisible || !visibleBar || tabs.size <= 1) return emptyList()
        return tabs.mapNotNull { tab ->
            val actor = tabActors[tab.worldId] ?: return@mapNotNull null
            DrawnAction("subworld:${tab.worldId}", actor, tab.label, enabled = true)
        }
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        if (!isVisible || !visibleBar || tabs.size <= 1) return
        val white = skin.getRegion("white")
        val orig = batch.packedColor
        val alpha = parentAlpha * color.a
        drawPrimitives.fillRect(batch, white, barBounds.x, barBounds.y, barBounds.width, barBounds.height, colors.solid, alpha * 0.94f)
        drawPrimitives.strokeRect(batch, white, barBounds.x, barBounds.y, barBounds.width, barBounds.height, colors.line, alpha)
        batch.packedColor = orig
        super.draw(batch, parentAlpha)
    }

    private fun drawTab(batch: Batch, actor: SubWorldTabActor, parentAlpha: Float) {
        val m = actor.model
        val white = skin.getRegion("white")
        val orig = batch.packedColor
        val alpha = parentAlpha * color.a
        val x = actor.x
        val y = actor.y
        val w = actor.width
        val h = actor.height

        val bg = when {
            m.active -> colors.cellHover
            actor.pressed -> colors.cell
            actor.hovered -> colors.groupHoverBg
            else -> colors.rail
        }
        drawPrimitives.fillRect(batch, white, x, y, w, h, bg, alpha)
        val border = if (m.active) colors.rust else colors.line
        drawPrimitives.strokeRect(batch, white, x, y, w, h, border, alpha * if (m.active) 1f else 0.75f)
        if (m.active) {
            drawPrimitives.fillRect(batch, white, x + 1f, y + 1f, (w - 2f).coerceAtLeast(1f), 2f, colors.rust, alpha)
        }

        // Own-troop presence micro-indicator square
        val dotX = x + TAB_PAD_L
        val dotY = y + (h - DOT_SIZE) * 0.5f
        if (m.hasOwnAliveUnits) {
            drawPrimitives.fillRect(batch, white, dotX, dotY, DOT_SIZE, DOT_SIZE, TROOP_PRESENCE_DOT_COLOR, alpha)
        } else {
            drawPrimitives.strokeRect(batch, white, dotX, dotY, DOT_SIZE, DOT_SIZE, colors.dim, alpha * 0.65f)
        }

        // Clipped/ellipsized tab label
        val font = tabFont()
        val textX = dotX + DOT_SIZE + DOT_GAP
        val textMaxW = (x + w - TAB_PAD_R - textX).coerceAtLeast(12f)
        val display = fitText(font, m.label, textMaxW)
        val textColor = if (m.active) colors.text else colors.dim
        drawPrimitives.drawTextLeft(batch, font, display, textX, y + h * 0.5f, textColor, alpha)
        batch.packedColor = orig
    }

    private fun fitText(font: BitmapFont, raw: String, maxWidth: Float): String {
        if (drawPrimitives.measureWidth(font, raw) <= maxWidth) return raw
        val ellipsis = "…"
        var end = raw.length - 1
        while (end > 1 && drawPrimitives.measureWidth(font, raw.substring(0, end) + ellipsis) > maxWidth) {
            end--
        }
        return raw.substring(0, end.coerceAtLeast(1)) + ellipsis
    }

    private fun tabFont(): BitmapFont = fontsProvider()?.small ?: fontsProvider()?.body ?: fallbackFontProvider()

    companion object {
        private const val PC_TAB_H: Float = 28f
        private const val TOUCH_TAB_H: Float = 32f
        private const val OUTER_PAD: Float = 2f
        private const val TAB_GAP: Float = 3f
        private const val BAR_GAP_FROM_SYSBAR: Float = 8f
        private const val ROW2_TOP_GAP: Float = 6f
        private const val TAB_PAD_L: Float = 8f
        private const val TAB_PAD_R: Float = 8f
        private const val DOT_SIZE: Float = 6f
        private const val DOT_GAP: Float = 5f
        private const val MIN_TAB_W: Float = 58f
        private const val COMPACT_MIN_TAB_W: Float = 44f
        private const val MAX_TAB_W: Float = 164f
        private val TROOP_PRESENCE_DOT_COLOR = Color(0.28f, 0.88f, 0.46f, 1f)
    }
}
