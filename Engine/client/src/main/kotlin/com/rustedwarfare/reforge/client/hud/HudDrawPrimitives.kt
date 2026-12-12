package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.utils.Align
import java.util.Collections
import com.rustedwarfare.reforge.client.*

/**
 * Shared 2D immediate-mode HUD drawing & typography primitives (`ENG-P023-004`).
 *
 * Replaces 6 duplicated copies across `InGameHudOverlay`, `HudActionPanel`, `MatchSettlementOverlay`,
 * `MatchMessageFeedOverlay`, `HudControlGroupBar`, and `HudDebugOverlay` with:
 * - Single-pass `font.draw(batch, glyphLayout, ...)` text rendering (eliminating double glyph layout per draw);
 * - Binary-search `ellipsize` and `wrapText` backed by bounded LRU caches;
 * - Unified rectangle fill, stroke, inset-stroke, and dashed-border primitives.
 */
internal class HudDrawPrimitives(
    val glyphLayout: GlyphLayout = GlyphLayout(),
) {
    private val tempColor = Color(1f, 1f, 1f, 1f)
    private val shadowColor = Color(0f, 0f, 0f, 1f)

    private data class EllipsizeKey(
        val fontIdentity: Int,
        val scaleXBits: Int,
        val text: String,
        val halfPxWidth: Int,
    )

    private data class WrapKey(
        val fontIdentity: Int,
        val scaleXBits: Int,
        val text: String,
        val halfPxWidth: Int,
        val maxLines: Int,
    )

    private val ellipsizeCache = object : LinkedHashMap<EllipsizeKey, String>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<EllipsizeKey, String>?): Boolean =
            size > MAX_ELLIPSIZE_CACHE_ENTRIES
    }

    private val wrapCache = object : LinkedHashMap<WrapKey, List<String>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<WrapKey, List<String>>?): Boolean =
            size > MAX_WRAP_CACHE_ENTRIES
    }

    fun fillRect(
        batch: Batch,
        white: TextureRegion,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        color: Color,
        alpha: Float = 1f,
    ) {
        if (w <= 0f || h <= 0f) return
        batch.setColor(color.r, color.g, color.b, color.a * alpha)
        batch.draw(white, x, y, w, h)
    }

    fun strokeRect(
        batch: Batch,
        white: TextureRegion,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        color: Color,
        alpha: Float = 1f,
    ) {
        if (w <= 0f || h <= 0f) return
        batch.setColor(color.r, color.g, color.b, color.a * alpha)
        batch.draw(white, x, y, w, 1f)
        batch.draw(white, x, y + h - 1f, w, 1f)
        batch.draw(white, x, y, 1f, h)
        batch.draw(white, x + w - 1f, y, 1f, h)
    }

    fun strokeRectInset(
        batch: Batch,
        white: TextureRegion,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        thickness: Float,
        color: Color,
        alpha: Float = 1f,
    ) {
        if (w <= 0f || h <= 0f || thickness <= 0f) return
        batch.setColor(color.r, color.g, color.b, color.a * alpha)
        batch.draw(white, x, y, w, thickness)
        batch.draw(white, x, y + h - thickness, w, thickness)
        batch.draw(white, x, y, thickness, h)
        batch.draw(white, x + w - thickness, y, thickness, h)
    }

    fun drawDashedRect(
        batch: Batch,
        white: TextureRegion,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        color: Color,
        alpha: Float = 1f,
        dash: Float = 4f,
        gap: Float = 3f,
    ) {
        if (w <= 0f || h <= 0f) return
        batch.setColor(color.r, color.g, color.b, color.a * alpha)
        val step = (dash + gap).coerceAtLeast(2f)
        var dx = 0f
        while (dx < w) {
            val seg = minOf(dash, w - dx)
            batch.draw(white, x + dx, y, seg, 1f)
            batch.draw(white, x + dx, y + h - 1f, seg, 1f)
            dx += step
        }
        var dy = 0f
        while (dy < h) {
            val seg = minOf(dash, h - dy)
            batch.draw(white, x, y + dy, 1f, seg)
            batch.draw(white, x + w - 1f, y + dy, 1f, seg)
            dy += step
        }
    }

    fun measureWidth(font: BitmapFont, text: String): Float {
        if (text.isEmpty()) return 0f
        glyphLayout.setText(font, text, 0, text.length, Color.WHITE, 0f, Align.left, false, null)
        return glyphLayout.width
    }

    fun drawTextLeft(
        batch: Batch,
        font: BitmapFont,
        text: String,
        x: Float,
        centerY: Float,
        color: Color,
        alpha: Float = 1f,
    ): Float {
        if (text.isEmpty()) return 0f
        tempColor.set(color.r, color.g, color.b, color.a * alpha)
        glyphLayout.setText(font, text, 0, text.length, tempColor, 0f, Align.left, false, null)
        val w = glyphLayout.width
        font.draw(batch, glyphLayout, x, centerY + glyphLayout.height * 0.5f)
        return w
    }

    fun drawTextRight(
        batch: Batch,
        font: BitmapFont,
        text: String,
        rightX: Float,
        centerY: Float,
        color: Color,
        alpha: Float = 1f,
    ): Float {
        if (text.isEmpty()) return 0f
        tempColor.set(color.r, color.g, color.b, color.a * alpha)
        glyphLayout.setText(font, text, 0, text.length, tempColor, 0f, Align.left, false, null)
        val w = glyphLayout.width
        font.draw(batch, glyphLayout, rightX - w, centerY + glyphLayout.height * 0.5f)
        return w
    }

    fun drawTextCenter(
        batch: Batch,
        font: BitmapFont,
        text: String,
        centerX: Float,
        centerY: Float,
        color: Color,
        alpha: Float = 1f,
    ): Float {
        if (text.isEmpty()) return 0f
        tempColor.set(color.r, color.g, color.b, color.a * alpha)
        glyphLayout.setText(font, text, 0, text.length, tempColor, 0f, Align.left, false, null)
        val w = glyphLayout.width
        font.draw(batch, glyphLayout, centerX - w * 0.5f, centerY + glyphLayout.height * 0.5f)
        return w
    }

    fun drawShadowedTextLeft(
        batch: Batch,
        font: BitmapFont,
        text: String,
        x: Float,
        centerY: Float,
        color: Color,
        alpha: Float = 1f,
        shadowOffsetX: Float = 1.2f,
        shadowOffsetY: Float = -1.2f,
        shadowAlphaScale: Float = 0.94f,
    ): Float {
        if (text.isEmpty()) return 0f
        shadowColor.set(0f, 0f, 0f, shadowAlphaScale * alpha)
        glyphLayout.setText(font, text, 0, text.length, shadowColor, 0f, Align.left, false, null)
        val w = glyphLayout.width
        val drawY = centerY + glyphLayout.height * 0.5f
        font.draw(batch, glyphLayout, x + shadowOffsetX, drawY + shadowOffsetY)

        tempColor.set(color.r, color.g, color.b, color.a * alpha)
        glyphLayout.setText(font, text, 0, text.length, tempColor, 0f, Align.left, false, null)
        font.draw(batch, glyphLayout, x, drawY)
        return w
    }

    fun ellipsize(font: BitmapFont, text: String, maxWidth: Float): String {
        if (text.isEmpty()) return ""
        val firstEnd = firstCodePointEnd(text)
        if (firstEnd >= text.length || text.length <= 2) return text
        if (maxWidth <= 0f) return text.substring(0, firstEnd) + "…"

        val halfPx = (maxWidth * 2f).toInt()
        val key = EllipsizeKey(System.identityHashCode(font), font.data.scaleX.toRawBits(), text, halfPx)
        ellipsizeCache[key]?.let { return it }

        if (measureWidth(font, text) <= maxWidth) {
            ellipsizeCache[key] = text
            return text
        }

        val ends = codePointEndsOrNull(text)
        var best: String? = null
        if (ends == null) {
            var lo = 1
            var hi = text.length - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val candidate = text.substring(0, mid) + "…"
                if (measureWidth(font, candidate) <= maxWidth) {
                    best = candidate
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
        } else {
            var lo = 0
            var hi = ends.size - 2
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cut = ends[mid]
                val candidate = text.substring(0, cut) + "…"
                if (measureWidth(font, candidate) <= maxWidth) {
                    best = candidate
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
        }
        val result = best ?: (text.substring(0, firstEnd) + "…")
        ellipsizeCache[key] = result
        return result
    }

    fun wrapText(font: BitmapFont, text: String, maxWidth: Float, maxLines: Int): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || maxLines <= 0) return emptyList()
        val halfPx = (maxWidth * 2f).toInt()
        val key = WrapKey(System.identityHashCode(font), font.data.scaleX.toRawBits(), trimmed, halfPx, maxLines)
        wrapCache[key]?.let { return it }

        val out = ArrayList<String>(maxLines)
        var remaining = trimmed
        while (remaining.isNotEmpty() && out.size < maxLines) {
            if (measureWidth(font, remaining) <= maxWidth) {
                out += remaining
                break
            }
            if (out.size == maxLines - 1) {
                out += ellipsize(font, remaining, maxWidth)
                break
            }
            val firstEnd = firstCodePointEnd(remaining)
            if (firstEnd >= remaining.length) {
                out += remaining
                break
            }
            val ends = codePointEndsOrNull(remaining)
            var bestCut = firstEnd
            if (ends == null) {
                var lo = 1
                var hi = remaining.length - 1
                while (lo <= hi) {
                    val mid = (lo + hi) ushr 1
                    if (measureSliceWidth(font, remaining, 0, mid) <= maxWidth) {
                        bestCut = mid
                        lo = mid + 1
                    } else {
                        hi = mid - 1
                    }
                }
            } else {
                var lo = 0
                var hi = ends.size - 2
                while (lo <= hi) {
                    val mid = (lo + hi) ushr 1
                    val cut = ends[mid]
                    if (measureSliceWidth(font, remaining, 0, cut) <= maxWidth) {
                        bestCut = cut
                        lo = mid + 1
                    } else {
                        hi = mid - 1
                    }
                }
            }
            out += remaining.substring(0, bestCut).trimEnd()
            remaining = remaining.substring(bestCut).trimStart()
        }
        val frozen = Collections.unmodifiableList(out)
        wrapCache[key] = frozen
        return frozen
    }

    private fun measureSliceWidth(font: BitmapFont, text: String, start: Int, end: Int): Float {
        if (end <= start) return 0f
        glyphLayout.setText(font, text, start, end, Color.WHITE, 0f, Align.left, false, null)
        return glyphLayout.width
    }

    private fun firstCodePointEnd(text: String): Int {
        if (text.isEmpty()) return 0
        return if (text.length >= 2 && Character.isHighSurrogate(text[0]) && Character.isLowSurrogate(text[1])) 2 else 1
    }

    private fun codePointEndsOrNull(text: String): IntArray? {
        var hasSurrogate = false
        for (i in 0 until text.length) {
            if (Character.isSurrogate(text[i])) {
                hasSurrogate = true
                break
            }
        }
        if (!hasSurrogate) return null
        val ends = IntArray(text.length)
        var count = 0
        var idx = 0
        while (idx < text.length) {
            val c = text[idx]
            idx += if (Character.isHighSurrogate(c) && idx + 1 < text.length && Character.isLowSurrogate(text[idx + 1])) 2 else 1
            ends[count++] = idx
        }
        return ends.copyOf(count)
    }

    companion object {
        private const val MAX_ELLIPSIZE_CACHE_ENTRIES = 256
        private const val MAX_WRAP_CACHE_ENTRIES = 128
    }
}
