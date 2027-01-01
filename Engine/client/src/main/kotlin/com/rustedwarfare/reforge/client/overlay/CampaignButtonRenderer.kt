package com.rustedwarfare.reforge.client.overlay

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.rustedwarfare.reforge.client.ConstructivistChrome
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.hud.RichTextRenderer
import com.rustedwarfare.reforge.client.input.CampaignButtonInput
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.core.sim.ButtonObservation
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.text.ScreenTextAnchor
import com.rustedwarfare.reforge.core.sim.text.StyledTextSpan

/** Shared battlefield coordinates for anchor layout, sprite drawing and deferred input. */
internal class CampaignButtonRenderer {
    private val layouts = RichTextRenderer.SlotLayoutCache(96)
    private val obstacles = ArrayList<Rectangle>()
    private class Slot {
        val rect = Rectangle()
        val margin = Rectangle()
    }
    private val slots = ArrayList<Slot>()
    private val cap = GlyphLayout()
    private var hoverX = Float.NaN
    private var hoverY = Float.NaN
    private var pressing = false
    var hovered: String? = null
        private set

    fun pointer(screen: BootstrapScreen, x: Int, y: Int, down: Boolean) {
        val game = screen.inGameScreen
        val position = if (game.hasSession && game.actorsInitialized && game.mapInput.isBattlefieldAt(x, y))
            game.mapInput.toUiPoint(x, y) else null
        hoverX = position?.x?.toFloat() ?: Float.NaN
        hoverY = position?.y?.toFloat() ?: Float.NaN
        pressing = down
    }

    fun cancelPointer() {
        hoverX = Float.NaN
        hoverY = Float.NaN
        pressing = false
        hovered = null
    }

    val bounds = linkedMapOf<String, Rectangle>()
    val collapsed = linkedSetOf<String>()

    fun draw(
        batch: SpriteBatch, white: TextureRegion, font: BitmapFont, bold: BitmapFont?,
        projection: MapProjection, view: PlayerObservation, input: CampaignButtonInput,
        safe: Rectangle, hud: List<Rectangle>, units: List<Rectangle>, labels: Collection<Rectangle>,
        banner: Rectangle?, pixel: Float, stack: MarkerDisplayOverlayRenderer,
    ) {
        hovered = null
        val colors = ConstructivistChrome.theme.colors
        bounds.clear()
        collapsed.clear()
        obstacles.clear()
        obstacles.addAll(hud)
        obstacles.addAll(units)
        obstacles.addAll(labels)
        obstacles.addAll(stack.layers.values)
        obstacles.addAll(stack.bearings)
        if (banner != null) obstacles.add(banner)
        val oldColor = batch.packedColor
        try {
            for (button in view.buttons) {
                val point = button.position
                val x = point?.let { projection.x(it.x) }
                val y = point?.let { projection.y(it.y) }
                if (x != null && y != null && !safe.contains(x, y)) continue
                val compact = point != null && projection.camera.zoom < 0.85 && !input.expanded(button.id)
                val note = if (button.enabled) null else button.disabledHint
                val spans = if (note == null) button.spans else button.spans + StyledTextSpan("\n$note")
                val badge = if (compact) null else button.hotkey
                val keyFont = bold ?: font
                if (badge != null) cap.setText(keyFont, badge)
                val badgeWidth = if (badge == null) 0f else maxOf(36f, cap.width + 20f)
                val scale = (17f / font.capHeight).coerceIn(0.72f, 1.3f)
                val layout = layouts.getOrMeasure(button.id, note.orEmpty(), spans, font, bold, scale)
                val minSize = 44f * pixel
                val w = if (compact) minSize else maxOf(minSize, layout.width + 32f + badgeWidth, 104f).coerceAtMost(safe.width)
                val h = if (compact) minSize else maxOf(minSize, layout.height + 18f)
                if (w < minSize || h > safe.height) continue
                if (slots.size == bounds.size) slots.add(Slot())
                val slot = slots[bounds.size]
                val rect = locate(slot.rect, button.anchor, x, y, w, h, safe, stack.buttonBottom(button.unitId)) ?: continue
                bounds[button.id] = rect
                if (compact) collapsed.add(button.id)
                obstacles.add(slot.margin.set(rect.x - 5f, rect.y - 5f, rect.width + 10f, rect.height + 10f))
                input.place(button.id, rect, compact)
                val canClick = button.enabled && button.cooldownUntilStep <= view.stepIndex
                if (canClick && rect.contains(hoverX, hoverY)) hovered = button.id
                val inset = drawPlate(batch, white, button, rect, view.stepIndex, compact)
                if (!compact) {
                    val room = w - 30f - badgeWidth
                    if (room > 0f) RichTextRenderer.drawBlock(
                        batch, layout, font, bold, rect.x + 18f, rect.y + (h + layout.height) / 2f - inset,
                        if (canClick) colors.boneHi else colors.text, 1f, scale,
                        centerLines = true, blockWidth = room, shadow = false,
                    )
                    if (badge != null) {
                        val cx = rect.x + w - badgeWidth / 2f - 4f
                        val cy = rect.y + h / 2f - inset
                        val height = minOf(28f, h - 14f)
                        val theme = ConstructivistChrome.theme
                        val left = cx - badgeWidth / 2f + 4f
                        val bottom = cy - height / 2f
                        if (!canClick) {
                            ConstructivistChrome.fill(batch, white, left - 1f, bottom - 1f, badgeWidth - 6f,
                                height + 2f, colors.dim)
                        }
                        ConstructivistChrome.fill(batch, white, left, bottom,
                            badgeWidth - 8f, height, if (canClick) theme.outGame.primaryBg else colors.solid)
                        cap.setText(keyFont, badge, if (canClick) theme.outGame.primaryFg else colors.dim, 0f, com.badlogic.gdx.utils.Align.left, false)
                        keyFont.draw(batch, cap, cx - cap.width / 2f, cy + cap.height / 2f)
                    }
                }
            }
        } finally { batch.packedColor = oldColor }
    }

    private fun locate(test: Rectangle, anchor: ScreenTextAnchor?, px: Float?, py: Float?, w: Float, h: Float, safe: Rectangle, floor: Float?): Rectangle? {
        if (w > safe.width || h > safe.height) return null
        val left = when (anchor) {
            ScreenTextAnchor.TOP_LEFT -> safe.x + 6f
            ScreenTextAnchor.TOP_RIGHT -> safe.x + safe.width - w - 6f
            else -> (px ?: (safe.x + safe.width / 2f)) - w / 2f
        }
        val bottom = when (anchor) {
            null -> floor ?: (checkNotNull(py) + 36f)
            ScreenTextAnchor.BOTTOM_CENTER -> safe.y + 12f
            ScreenTextAnchor.CENTER -> safe.y + (safe.height - h) / 2f
            else -> safe.y + safe.height - h - 8f
        }
        test.set(0f, 0f, w, h)
        val up = anchor == null || anchor == ScreenTextAnchor.BOTTOM_CENTER
        // First keep the semantic column, then try adjacent columns if a full stack would clip.
        for (column in 0..(safe.width / w).toInt() * 2) {
            val offset = ((column + 1) / 2) * (w + 8f) * if (column % 2 == 0) 1f else -1f
            test.x = (left + offset).coerceIn(safe.x, safe.x + safe.width - w)
            for (i in 0..(safe.height / 6f).toInt()) {
                for (direction in 0..1) {
                    val sign = if (up == (direction == 0)) 1f else -1f
                    test.y = bottom + sign * i * 6f
                    if (floor != null && test.y < floor) continue
                    if (test.y < safe.y || test.y + h > safe.y + safe.height) continue
                    if (obstacles.none { it.overlaps(test) }) return test
                }
            }
        }
        return null
    }

    private fun drawPlate(
        batch: SpriteBatch, white: TextureRegion, button: ButtonObservation, rect: Rectangle, step: Long, compact: Boolean,
    ): Float {
        val colors = ConstructivistChrome.theme.colors
        val w = rect.width
        val h = rect.height
        val remaining = (button.cooldownUntilStep - step).coerceAtLeast(0L)
        val active = button.enabled && remaining == 0L
        val over = hovered == button.id
        val pressed = (over && pressing) || button.lastClickStep?.let { step - it in 0L..7L } == true
        val rim = if (!active) colors.line else if (over || pressed) colors.bone else colors.dim
        val face = when {
            pressed -> colors.cellFlash
            over -> colors.cellHover
            active -> colors.solid
            else -> colors.cell
        }
        fun bar(color: Color, dx: Float, dy: Float, width: Float, height: Float) =
            ConstructivistChrome.fill(batch, white, rect.x + dx, rect.y + dy, width, height, color)
        bar(rim, 0f, 0f, w, h)
        bar(face, 2f, 2f, w - 4f, h - 4f)
        bar(if (active) colors.rust else colors.dim, 2f, 2f, 5f, h - 4f)
        if (remaining > 0L && button.cooldownTicks > 0) {
            val fraction = (remaining.toFloat() / button.cooldownTicks).coerceIn(0f, 1f)
            bar(colors.well, 7f, 2f, (w - 9f) * fraction, h - 4f)
            bar(colors.dim, 7f, 2f, (w - 9f) * fraction, 3f)
        }
        if (compact) {
            bar(colors.text, w / 2 - 6f, h / 2 - 1.5f, 16f, 3f)
            bar(colors.text, w / 2 + .5f, h / 2 - 8f, 3f, 16f)
        }
        return if (pressed) 2f else 0f
    }
}
