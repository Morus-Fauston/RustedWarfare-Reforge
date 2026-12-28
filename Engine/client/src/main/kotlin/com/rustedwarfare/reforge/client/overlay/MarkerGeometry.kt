package com.rustedwarfare.reforge.client.overlay

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import kotlin.math.*

/** Adjacent strips share their end vertices, including the one-pixel alpha fringes. */
internal class MarkerGeometry {
    private val vertices = FloatArray(20)

    private fun vertex(offset: Int, x: Float, y: Float, color: Float, pixel: TextureRegion) {
        vertices[offset] = x
        vertices[offset + 1] = y
        vertices[offset + 2] = color
        vertices[offset + 3] = (pixel.u + pixel.u2) * .5f
        vertices[offset + 4] = (pixel.v + pixel.v2) * .5f
    }

    private fun tint(rgb: Int, a: Float) = Color.toFloatBits(
        (rgb ushr 16 and 255) / 255f, (rgb ushr 8 and 255) / 255f, (rgb and 255) / 255f, a,
    )

    fun outline(
        batch: SpriteBatch, pixel: TextureRegion, x: Float, y: Float, halfW: Float, halfH: Float,
        round: Boolean, rgb: Int, alpha: Float, weight: Float,
    ) {
        val n = if (round) (max(halfW, halfH) * .85f).toInt().coerceIn(32, 240) else 4
        val outer = tint(rgb, 0f)
        val solid = tint(rgb, alpha)
        var px = 1f
        var py = if (round) 0f else -1f
        for (i in 1..n) {
            val angle = i * (2 * PI / n)
            val nx = if (round) cos(angle).toFloat() else if (i == 1 || i == 4) 1f else -1f
            val ny = if (round) sin(angle).toFloat() else if (i <= 2) 1f else -1f
            for (lane in -1..1) {
                val a = if (lane < 0) -weight - 1f else if (lane == 0) -weight else weight
                val b = if (lane > 0) weight + 1f else if (lane == 0) weight else -weight
                val ca = if (lane < 0) outer else solid
                val cb = if (lane > 0) outer else solid
                vertex(0, x + px * (halfW + a), y + py * (halfH + a), ca, pixel)
                vertex(5, x + px * (halfW + b), y + py * (halfH + b), cb, pixel)
                vertex(10, x + nx * (halfW + b), y + ny * (halfH + b), cb, pixel)
                vertex(15, x + nx * (halfW + a), y + ny * (halfH + a), ca, pixel)
                batch.draw(pixel.texture, vertices, 0, 20)
            }
            px = nx
            py = ny
        }
    }

    fun arrow(batch: SpriteBatch, pixel: TextureRegion, x: Float, y: Float, angle: Float, rgb: Int) {
        val dx = cos(angle)
        val dy = sin(angle)
        for (border in 1 downTo 0) {
            val ink = if (border == 1) tint(0x10191f, .96f) else tint(rgb, 1f)
            val reach = 10f + 3f * border
            val wing = 12f + 3f * border
            val back = 8f + 3f * border
            for (side in -1..1 step 2) {
                vertex(0, x + dx * reach, y + dy * reach, ink, pixel)
                vertex(5, x - dx * back - side * dy * wing, y - dy * back + side * dx * wing, ink, pixel)
                vertex(10, x - dx * 3 * border, y - dy * 3 * border, ink, pixel)
                vertex(15, x + dx * reach, y + dy * reach, ink, pixel)
                batch.draw(pixel.texture, vertices, 0, 20)
            }
        }
    }

    fun minimap(batch: SpriteBatch, pixel: TextureRegion, view: PlayerObservation, map: Minimap) {
        val area = map.area
        val phase = (view.stepIndex % 72) / 72f
        for (m in view.markers) {
            if (m.minimap == "none") continue
            val x = map.x(m.position.x)
            val y = map.y(m.position.y)
            val room = minOf(x - area.left, y - area.bottom, area.left + area.width - x, area.bottom + area.height - y).toFloat()
            if (room < 1f) continue
            if (m.minimap == "pulse" && room >= 6f) {
                val radius = min(room - 2f, 5f + 11f * phase)
                outline(batch, pixel, x, y, radius, radius, true, m.color, 1f - .55f * phase, 1f)
            }
            val size = min(3f, room * .65f)
            batch.packedColor = tint(m.color, 1f)
            batch.draw(pixel, x - size, y - size, size, size, size * 2, size * 2, 1f, 1f, 45f)
        }
    }
}
