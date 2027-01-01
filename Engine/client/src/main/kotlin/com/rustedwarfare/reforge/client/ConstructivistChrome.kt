package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.rustedwarfare.reforge.client.assets.UiTheme

/** The render thread may draw several clients. Bind tokens for one draw only, never cache a skin. */
internal object ConstructivistChrome {
    private val drawing = ThreadLocal<UiTheme>()
    val theme: UiTheme get() = drawing.get() ?: UiTheme.DEFAULT

    inline fun frame(current: UiTheme, paint: () -> Unit) {
        val saved = drawing.get()
        drawing.set(current)
        try { paint() } finally { drawing.set(saved) }
    }

    fun fill(batch: Batch, white: TextureRegion, x: Float, y: Float, w: Float, h: Float, color: Color) {
        if (w <= 0f || h <= 0f) return
        val previous = batch.packedColor
        batch.color = color
        batch.draw(white, x, y, w, h)
        batch.packedColor = previous
    }

    fun ruler(batch: Batch, white: TextureRegion, x: Float, top: Float, width: Float, theme: UiTheme) {
        fill(batch, white, x, top - 1f, width, 1f, theme.colors.line)
        fill(batch, white, x, top - 4f, minOf(width, 68f), 4f, theme.colors.rust)
        for (tick in 1..((width - 76f) / 12f).toInt()) {
            val size = if (tick % 5 == 0) 6f else 3f
            fill(batch, white, x + width - 12f * tick, top - size, 1f, size, theme.outGame.rulerMajor)
        }
    }
}

/** Input and drawing share a complete-row range and a thumb in stage coordinates. */
internal class RowScrollRail {
    private var center = 0f
    private var top = 0f
    private var height = 0f
    private var thumb = 0f
    private var first = 0
    private var end = 0
    private var grab = 0f
    private val travel get() = height - thumb
    private val position get() = travel * first / end.coerceAtLeast(1)

    fun clear() { end = 0 }

    fun draw(batch: Batch, white: TextureRegion, theme: UiTheme, x: Float, y: Float, h: Float,
             size: Int, rows: Int, offset: Int) {
        end = size - rows
        if (end <= 0) return
        center = x
        top = y
        height = h
        first = offset
        thumb = (h * rows / size).coerceIn(minOf(18f, h), h)
        ConstructivistChrome.fill(batch, white, x - 2f, y - h, 4f, h, theme.colors.line)
        ConstructivistChrome.fill(batch, white, x - 3f, y - position - thumb, 6f, thumb, theme.colors.rust)
    }

    fun begin(x: Float, y: Float): Boolean {
        if (end <= 0 || kotlin.math.abs(x - center) > 11f || y !in top - height..top) return false
        val inside = top - y - position
        grab = if (inside in 0f..thumb) inside else thumb / 2f
        return true
    }

    fun index(y: Float): Int {
        if (end <= 0 || travel <= 0f) return 0
        return ((top - y - grab) * end / travel + .5f).toInt().coerceIn(0, end)
    }
}
