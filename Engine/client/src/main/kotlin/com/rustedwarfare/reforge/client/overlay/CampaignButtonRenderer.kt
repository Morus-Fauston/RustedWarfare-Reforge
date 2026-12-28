package com.rustedwarfare.reforge.client.overlay

import com.badlogic.gdx.graphics.Color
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
    private val ivory = Color.valueOf("FFF4D8")
    private val muted = Color.valueOf("B7C3C7")
    private val amber = Color.valueOf("FFB743")
    private val steel = Color.valueOf("79868D")
    private val burnt = Color.valueOf("A85420")
    private val plate = Color.valueOf("161E25FA")
    private val disabled = Color.valueOf("232C32FA")
    private val flash = Color.valueOf("884619")
    val bounds = linkedMapOf<String, Rectangle>()
    val collapsed = linkedSetOf<String>()

    fun draw(
        batch: SpriteBatch, white: TextureRegion, font: BitmapFont, bold: BitmapFont?,
        projection: MapProjection, view: PlayerObservation, input: CampaignButtonInput,
        safe: Rectangle, hud: List<Rectangle>, units: List<Rectangle>, labels: Collection<Rectangle>,
        banner: Rectangle?, pixel: Float, stack: MarkerDisplayOverlayRenderer,
    ) {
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
                val note = if (!button.enabled) button.disabledHint else button.hotkey?.let { "  ·  $it" }
                val spans = if (note == null) button.spans else button.spans + StyledTextSpan(
                    if (button.enabled) note else "\n$note", colorRgb = if (button.enabled) 0xFFB743 else 0xB7C3C7,
                )
                val scale = (17f / font.capHeight).coerceIn(0.72f, 1.3f)
                val layout = layouts.getOrMeasure(button.id, note.orEmpty(), spans, font, bold, scale)
                val minSize = 44f * pixel
                val w = if (compact) minSize else maxOf(minSize, layout.width + 40f, 104f).coerceAtMost(safe.width)
                val h = if (compact) minSize else maxOf(minSize, layout.height + 18f)
                if (w < minSize || h > safe.height) continue
                val rect = locate(button.anchor, x, y, w, h, safe, stack.buttonBottom(button.unitId)) ?: continue
                bounds[button.id] = rect
                if (compact) collapsed.add(button.id)
                obstacles.add(Rectangle(rect.x - 5f, rect.y - 5f, rect.width + 10f, rect.height + 10f))
                input.place(button.id, rect, compact)
                drawPlate(batch, white, button, rect, view.stepIndex, compact)
                if (!compact) {
                    RichTextRenderer.drawBlock(
                        batch, layout, font, bold, rect.x + 16f, rect.y + (h + layout.height) / 2f,
                        if (button.enabled) ivory else muted, if (button.enabled) 1f else .82f, scale,
                        centerLines = true, blockWidth = w - 32f,
                    )
                }
            }
        } finally { batch.packedColor = oldColor }
    }

    private fun locate(anchor: ScreenTextAnchor?, px: Float?, py: Float?, w: Float, h: Float, safe: Rectangle, floor: Float?): Rectangle? {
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
        val test = Rectangle(0f, 0f, w, h)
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
    ) {
        val x = rect.x
        val y = rect.y
        val w = rect.width
        val h = rect.height
        val age = button.lastClickStep?.let { (step - it).toInt() } ?: -1
        val remaining = (button.cooldownUntilStep - step).coerceAtLeast(0L)
        val ink = if (!button.enabled) steel else if (remaining > 0L) burnt else amber
        val face = when {
            age in 0..8 -> flash
            button.enabled -> plate
            else -> disabled
        }
        fun bar(color: Color, dx: Float, dy: Float, width: Float, height: Float) {
            batch.color = color
            batch.draw(white, x + dx, y + dy, width, height)
        }
        // Stepped chamfers, side latches and a recessed countdown rail on the existing white atlas region.
        bar(ink, 6f, 0f, w - 12f, h)
        bar(ink, 3f, 3f, w - 6f, h - 6f)
        bar(ink, 0f, 6f, w, h - 12f)
        bar(face, 7f, 2f, w - 14f, h - 4f)
        bar(face, 5f, 4f, w - 10f, h - 8f)
        bar(face, 2f, 7f, w - 4f, h - 14f)
        val latch = if (age in 0..11) 7f - age * .35f else 3f
        bar(ink, 2f, h / 2 - 7f, latch, 14f)
        bar(ink, w - latch - 2f, h / 2 - 7f, latch, 14f)
        if (remaining > 0L && button.cooldownTicks > 0) {
            val fraction = (remaining.toFloat() / button.cooldownTicks).coerceIn(0f, 1f)
            bar(burnt, 8f, 3f, w - 16f, 4f)
            bar(amber, 8f, 3f, (w - 16f) * fraction, 4f)
        }
        if (compact) {
            bar(ink, w / 2 - 8f, h / 2 - 1.5f, 16f, 3f)
            bar(ink, w / 2 - 1.5f, h / 2 - 8f, 3f, 16f)
        }
    }
}
