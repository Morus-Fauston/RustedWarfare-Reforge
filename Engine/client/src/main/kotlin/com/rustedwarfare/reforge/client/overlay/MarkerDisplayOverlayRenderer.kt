package com.rustedwarfare.reforge.client.overlay

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.hud.RichTextRenderer
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.client.render.displayedBodyPosition
import com.rustedwarfare.reforge.client.session.SandboxFrame
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.TacticalDisplay
import kotlin.math.*

/** One vertical cursor per visible target. No retained reference to a simulation entity. */
internal class MarkerDisplayOverlayRenderer {
    private val geometry = MarkerGeometry()
    private val layouts = RichTextRenderer.SlotLayoutCache(256)
    private val cursors = hashMapOf<String, Float>()
    private val movement = hashMapOf<String, Motion>()
    private var world = ""
    private var lastStep = -1L
    val layers = linkedMapOf<String, Rectangle>()
    val bearings = arrayListOf<Rectangle>()

    private class Motion(var point: Position, var step: Long, var origin: Position = point, var t: Float = 1f) {
        fun follow(next: Position, now: Long, dt: Float): Position {
            if (step != now) {
                origin = point
                point = next
                t = if (now - step == 1L && hypot(next.x - origin.x, next.y - origin.y) < 24.0) 0f else 1f
                step = now
            }
            t = min(1f, t + dt * 60f)
            return if (t == 1f) point else Position(origin.x + (point.x - origin.x) * t, origin.y + (point.y - origin.y) * t)
        }
    }

    fun clear() {
        cursors.clear()
        layers.clear()
        bearings.clear()
    }

    fun buttonBottom(id: String?) = cursors[id]

    private fun bearing(
        batch: SpriteBatch, pixel: TextureRegion, x: Float, y: Float, safe: Rectangle,
        obstacles: List<Rectangle>, banner: Rectangle?, rgb: Int,
    ) {
        val cx = safe.x + safe.width / 2
        val cy = safe.y + safe.height / 2
        val dx = x - cx
        val dy = y - cy
        val length = hypot(dx, dy)
        if (length <= 0f || min(safe.width, safe.height) <= 48f) return
        val scale = min((safe.width / 2 - 24f) / abs(dx), (safe.height / 2 - 24f) / abs(dy))
        val box = Rectangle(0f, 0f, 40f, 40f)
        var distance = length * scale
        while (distance > 0f) {
            val bx = cx + dx / length * distance
            val by = cy + dy / length * distance
            box.setCenter(bx, by)
            if (obstacles.none { it.overlaps(box) } && banner?.overlaps(box) != true &&
                layers.values.none { it.overlaps(box) } && bearings.none { it.overlaps(box) }) {
                geometry.arrow(batch, pixel, bx, by, atan2(dy, dx), rgb)
                bearings.add(box)
                return
            }
            distance -= 6f
        }
    }

    fun draw(
        batch: SpriteBatch, pixel: TextureRegion, body: BitmapFont, bold: BitmapFont?, projection: MapProjection,
        frame: SandboxFrame, stack: UnitOverheadStackLayout, safe: Rectangle, hud: List<Rectangle>, banner: Rectangle?, dt: Float,
    ) {
        val view = frame.observation
        if (world != view.subWorldId || lastStep > view.stepIndex || lastStep + 1 < view.stepIndex) movement.clear()
        world = view.subWorldId
        lastStep = view.stepIndex
        val wave = (.5 + .5 * sin(view.stepIndex * .08726646)).toFloat()
        val old = batch.packedColor
        try {
            for (m in view.unitTexts) {
                drawMark(batch, pixel, body, bold, projection, frame, stack, safe, hud, banner, m, wave, dt)
            }
            for (m in view.markers) {
                drawMark(batch, pixel, body, bold, projection, frame, stack, safe, hud, banner, m, wave, dt)
            }
            movement.values.removeAll { it.step != lastStep }
        } finally {
            batch.packedColor = old
        }
    }

    private fun drawMark(
        batch: SpriteBatch, pixel: TextureRegion, body: BitmapFont, bold: BitmapFont?, projection: MapProjection,
        frame: SandboxFrame, stack: UnitOverheadStackLayout, safe: Rectangle, hud: List<Rectangle>, banner: Rectangle?, m: TacticalDisplay,
        wave: Float, dt: Float,
    ) {
        val unit = m.unitId?.let { frame.unitsById[it] }
        val position = unit?.displayedBodyPosition() ?: m.position
        val id = m.unitId
        val center = if (id == null) position else movement.getOrPut(id) { Motion(position, lastStep) }
            .follow(position, lastStep, if (cursors.containsKey(id)) 0f else dt)
        val x = projection.x(center.x)
        val y = projection.y(center.y)
        if (!x.isFinite() || !y.isFinite()) return
        if (m.offscreen && !safe.contains(x, y)) {
            bearing(batch, pixel, x, y, safe, hud, banner, m.color)
            return
        }
        val hw = max(5f, (m.width * projection.scale * .5).toFloat())
        val hh = max(5f, (m.height * projection.scale * .5).toFloat())
        if (m.shape == "circle" || m.shape == "rect") {
            val round = m.shape == "circle"
            val pad = if (id == null) 0f else 6f
            val w = (if (round) max(hw, hh) else hw) + pad
            val h = (if (round) max(hw, hh) else hh) + pad
            if (x + w > safe.x && y + h > safe.y && x - w < safe.x + safe.width && y - h < safe.y + safe.height) {
                val pulse = if (m.pulse) wave else 1f
                geometry.outline(batch, pixel, x, y, w, h, round, m.color, .65f + .35f * pulse, .85f + .65f * pulse)
            }
            return
        }
        if (id == null || !safe.contains(x, y)) return
        val floor = cursors.getOrPut(id) {
            val width = (hw * 2).coerceIn(18f, 68f)
            val top = max(y, projection.y(position.y)) + hh
            val bars = stack.bars(id, projection.x(position.x), top, width, unit?.shield != null)
            layers["bars:$id"] = bars
            stack.next(bars)
        }
        if (m.shape == "arrow") {
            val rect = Rectangle(x - 15, floor + 6f * wave, 30f, 24f)
            if (!safe.contains(rect) || hud.any { it.overlaps(rect) } || banner?.overlaps(rect) == true) return
            geometry.arrow(batch, pixel, x, rect.y + 13, -PI.toFloat() / 2, m.color)
            layers["arrow:${m.id}"] = rect
            cursors[id] = stack.next(rect) + 6f * (1f - wave)
            return
        }
        val alpha = m.expires?.let { ((it - lastStep) / 24f).coerceIn(0f, 1f) } ?: 1f
        val scale = (16f / body.capHeight).coerceIn(.72f, 1.3f)
        val layout = layouts.getOrMeasure(m.id, "", m.spans, body, bold, scale)
        val width = min(safe.width, layout.width + 26f)
        val left = (x - width / 2).coerceIn(safe.x, max(safe.x, safe.x + safe.width - width))
        val rect = Rectangle(left, floor + m.offsetY.toFloat().coerceAtLeast(0f), width, layout.height + 16)
        if (!safe.contains(rect) || hud.any { it.overlaps(rect) } || banner?.overlaps(rect) == true) return
        layers["text:${m.id}"] = rect
        cursors[id] = stack.next(rect)
        val colors = com.rustedwarfare.reforge.client.ConstructivistChrome.theme.colors
        val previous = batch.packedColor
        val face = colors.solid
        batch.setColor(face.r, face.g, face.b, face.a * alpha)
        batch.draw(pixel, left, rect.y, width, rect.height)
        val edge = colors.rust
        batch.setColor(edge.r, edge.g, edge.b, edge.a * alpha)
        batch.draw(pixel, left, rect.y, 3f, rect.height)
        batch.packedColor = previous
        RichTextRenderer.drawBlock(batch, layout, body, bold, left + 13f, rect.y + rect.height - 8f, colors.text,
            alpha, scale, centerLines = true, blockWidth = (width - 26f).coerceAtLeast(1f),
            shadow = layout.lines.any { line -> line.spans.any { it.colorRgb != null } })
    }
}
