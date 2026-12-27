package com.rustedwarfare.reforge.client.hud

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.assets.UiThemeColors
import com.rustedwarfare.reforge.core.sim.CustomResourceObservation
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

internal object ResourceTopBar {
    internal fun text(resource: CustomResourceObservation): String {
        val amount = abs(if (resource.roundDown) floor(resource.amount) else resource.amount)
        val value = when {
            amount >= 1e12 -> String.format(Locale.ROOT, "%.1e", amount)
            amount >= 1e9 -> compact(amount / 1e9) + "B"
            amount >= 1e6 -> compact(amount / 1e6) + "M"
            amount >= 1e4 -> compact(amount / 1e3) + "k"
            else -> compact(amount)
        }
        return "${resource.label} ${resource.prefix}$value"
    }

    private fun compact(amount: Double) = String.format(Locale.ROOT, "%.1f", amount).removeSuffix(".0")

    fun draw(snap: HudSnapshot, layout: HudOverlayLayout, score: Rectangle, draw: HudDrawPrimitives,
        batch: Batch, white: TextureRegion, font: BitmapFont, colors: UiThemeColors, alpha: Float): Float {
        val bar = layout.systemBarRect
        if (snap.resources.isEmpty() || snap.menuOpen || snap.simPaused) return bar.y
        val limit = minOf(layout.sidebarLeft, layout.minimapRect.x) - 8f
        val height = maxOf(26f, ceil(font.lineHeight) + 6f)
        val hasPanel = snap.isAllAiSpectator && score.height > 0f
        val beside = hasPanel && limit - score.x - score.width > 170f
        val left = if (beside) score.x + score.width + 6f else bar.x
        val width = limit - left
        if (width < 48f) return bar.y
        var x = left
        var y = (if (hasPanel && !beside) score.y else bar.y) - height - 6f
        for (index in -1 until snap.resources.size) {
            val item = snap.resources.getOrNull(index)
            val label = draw.ellipsize(font, item?.let(::text) ?: snap.creditsText, width - 18f)
            val w = minOf(width, ceil(draw.measureWidth(font, label)) + 18f)
            if (x + w > limit + 0.01f) {
                x = left
                y -= height + 2f
            }
            if (y < 0f) break
            val ink = item?.let { Color((it.color shl 8) or 255) } ?: colors.value
            val panel = if (ink.r * 0.2126f + ink.g * 0.7152f + ink.b * 0.0722f < 0.48f) Color.WHITE else colors.rail
            draw.fillRect(batch, white, x, y, w, height, panel, alpha)
            draw.fillRect(batch, white, x, y, 2f, height, ink, alpha)
            draw.drawTextCenter(batch, font, label, x + w * 0.5f + 1f, y + height * 0.5f, ink, alpha)
            x += w + 2f
        }
        return y - 4f
    }
}
