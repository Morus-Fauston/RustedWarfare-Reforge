package com.rustedwarfare.reforge.client.hud

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.BitmapFontCache
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.rustedwarfare.reforge.core.sim.text.RichTextParser
import com.rustedwarfare.reforge.core.sim.text.StyledTextSpan
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Zero-FBO, markup-disabled (`BitmapFontData.markupEnabled == false`) pre-segmented rich-text
 * measurer and renderer (`ENG-P040-003`).
 *
 * - Colors come strictly from pre-parsed [StyledTextSpan.colorRgb].
 * - Bold (`[b]`) uses [boldFont] when provided (or a crisp `+0.7px` horizontal double-pass).
 * - Italic (`[i]`) applies geometric vertex horizontal shear directly on a reusable
 *   [BitmapFontCache] (zero extra font atlas, zero offscreen FBO).
 */
internal object RichTextRenderer {
    private const val ITALIC_SHEAR_SLOPE: Float = 0.22f
    private const val VERTICES_PER_GLYPH: Int = 20 // 4 vertices * 5 floats (x, y, color, u, v)
    private const val LINE_GAP_PX: Float = 4f

    internal data class MeasuredSpan(
        val text: String,
        val colorRgb: Int?,
        val bold: Boolean,
        val italic: Boolean,
        val width: Float,
        val height: Float,
    )

    internal data class MeasuredLine(
        val spans: List<MeasuredSpan>,
        val width: Float,
        val height: Float,
    )

    internal data class BlockLayout(
        val lines: List<MeasuredLine>,
        val width: Float,
        val height: Float,
    )

    private data class CachedItalicFont(
        val cache: BitmapFontCache,
        val pageCount: Int,
    )

    private val scratchGlyphLayout = GlyphLayout()
    private val scratchColor = Color()
    private val scratchShadow = Color()
    private val italicCacheByFont = java.util.WeakHashMap<BitmapFont, CachedItalicFont>()

    /** Splits pre-segmented [spans] into explicit lines on `\n` and measures widths at [scale]. */
    fun measure(
        spans: List<StyledTextSpan>,
        bodyFont: BitmapFont,
        boldFont: BitmapFont? = null,
        scale: Float = 1f,
    ): BlockLayout {
        if (spans.isEmpty()) return BlockLayout(emptyList(), 0f, 0f)
        val effScale = scale.coerceAtLeast(0.1f)
        val lines = ArrayList<MeasuredLine>(4)
        var currentLine = ArrayList<MeasuredSpan>(4)
        var currentLineW = 0f
        var currentLineH = 0f
        val baseLineH = bodyFont.lineHeight * effScale

        fun commitLine() {
            val h = if (currentLineH > 0f) currentLineH else baseLineH
            lines.add(MeasuredLine(currentLine, currentLineW, h))
            currentLine = ArrayList(4)
            currentLineW = 0f
            currentLineH = 0f
        }

        for (span in spans) {
            val text = span.text
            if (text.isEmpty()) continue
            var start = 0
            while (start <= text.length) {
                val nl = text.indexOf('\n', start)
                val seg = if (nl < 0) text.substring(start) else text.substring(start, nl)
                if (seg.isNotEmpty()) {
                    val font = if (span.bold && boldFont != null) boldFont else bodyFont
                    val (w, h) = measureSegment(font, seg, effScale, syntheticBold = span.bold && boldFont == null)
                    currentLine.add(MeasuredSpan(seg, span.colorRgb, span.bold, span.italic, w, h))
                    currentLineW += w
                    currentLineH = max(currentLineH, h)
                }
                if (nl >= 0) {
                    commitLine()
                    start = nl + 1
                } else {
                    break
                }
            }
        }
        if (currentLine.isNotEmpty() || lines.isEmpty()) {
            commitLine()
        }

        var maxW = 0f
        var totalH = 0f
        for (i in lines.indices) {
            val line = lines[i]
            if (line.width > maxW) maxW = line.width
            totalH += line.height
            if (i + 1 < lines.size) totalH += LINE_GAP_PX * effScale
        }
        return BlockLayout(lines, maxW, totalH)
    }

    /**
     * Draws a pre-measured [layout] with top-left at `(x, topY)` (or horizontally centered within
     * `blockWidth` when [centerLines] is `true`). Never enables `markupEnabled` on any font.
     */
    fun drawBlock(
        batch: Batch,
        layout: BlockLayout,
        bodyFont: BitmapFont,
        boldFont: BitmapFont? = null,
        x: Float,
        topY: Float,
        defaultColor: Color,
        alpha: Float,
        scale: Float = 1f,
        centerLines: Boolean = false,
        blockWidth: Float = layout.width,
        shadow: Boolean = true,
    ) {
        if (layout.lines.isEmpty() || alpha <= 0.01f) return
        val effScale = scale.coerceAtLeast(0.1f)
        val maxLineW = if (blockWidth.isFinite() && blockWidth > 0f) blockWidth else Float.POSITIVE_INFINITY
        var cursorTopY = topY
        for (i in layout.lines.indices) {
            val line = layout.lines[i]
            val clampedLineW = if (maxLineW.isFinite()) minOf(line.width, maxLineW) else line.width
            var cursorX = if (centerLines) x + (blockWidth - clampedLineW) * 0.5f else x
            var drawnW = 0f
            val baselineY = cursorTopY
            for (seg in line.spans) {
                val font = if (seg.bold && boldFont != null) boldFont else bodyFont
                val syntheticBold = seg.bold && boldFont == null
                val drawText: String
                val advanceW: Float
                var truncated = false
                if (maxLineW.isFinite() && drawnW + seg.width > maxLineW + 0.5f) {
                    val remaining = (maxLineW - drawnW).coerceAtLeast(0f)
                    if (remaining < 10f) break
                    drawText = clipTextToWidth(font, seg.text, remaining, effScale)
                    if (drawText.isEmpty()) break
                    advanceW = measureSegment(font, drawText, effScale, syntheticBold).first
                    truncated = true
                } else {
                    drawText = seg.text
                    advanceW = seg.width
                }
                resolveColor(seg.colorRgb, defaultColor, alpha, scratchColor)
                if (shadow) {
                    scratchShadow.set(0f, 0f, 0f, 0.78f * alpha)
                    drawSegment(
                        batch = batch,
                        font = font,
                        text = drawText,
                        x = cursorX + 1f,
                        y = baselineY - 1f,
                        color = scratchShadow,
                        scale = effScale,
                        syntheticBold = syntheticBold,
                        italic = seg.italic,
                    )
                }
                drawSegment(
                    batch = batch,
                    font = font,
                    text = drawText,
                    x = cursorX,
                    y = baselineY,
                    color = scratchColor,
                    scale = effScale,
                    syntheticBold = syntheticBold,
                    italic = seg.italic,
                )
                cursorX += advanceW
                drawnW += advanceW
                if (truncated) break
            }
            cursorTopY -= line.height + if (i + 1 < layout.lines.size) LINE_GAP_PX * effScale else 0f
        }
    }

    /** Convenience helper for single-line rich text (e.g. `msg` feed rows). Returns drawn width. */
    fun drawSingleLine(
        batch: Batch,
        spans: List<StyledTextSpan>,
        bodyFont: BitmapFont,
        boldFont: BitmapFont? = null,
        x: Float,
        centerY: Float,
        defaultColor: Color,
        alpha: Float,
        maxWidth: Float = Float.POSITIVE_INFINITY,
    ): Float {
        if (spans.isEmpty() || alpha <= 0.01f) return 0f
        val layout = measure(spans, bodyFont, boldFont, 1f)
        val line = layout.lines.firstOrNull() ?: return 0f
        val topY = centerY + bodyFont.capHeight * 0.5f
        var cursorX = x
        var drawn = 0f
        for (seg in line.spans) {
            if (drawn + seg.width > maxWidth && maxWidth.isFinite()) {
                val remaining = (maxWidth - drawn).coerceAtLeast(0f)
                if (remaining < 12f) break
                val clipped = clipTextToWidth(if (seg.bold && boldFont != null) boldFont else bodyFont, seg.text, remaining)
                if (clipped.isNotEmpty()) {
                    val font = if (seg.bold && boldFont != null) boldFont else bodyFont
                    resolveColor(seg.colorRgb, defaultColor, alpha, scratchColor)
                    scratchShadow.set(0f, 0f, 0f, 0.80f * alpha)
                    drawSegment(batch, font, clipped, cursorX + 1f, topY - 1f, scratchShadow, 1f, seg.bold && boldFont == null, seg.italic)
                    drawSegment(batch, font, clipped, cursorX, topY, scratchColor, 1f, seg.bold && boldFont == null, seg.italic)
                    drawn += measureSegment(font, clipped, 1f, seg.bold && boldFont == null).first
                }
                break
            }
            val font = if (seg.bold && boldFont != null) boldFont else bodyFont
            val syntheticBold = seg.bold && boldFont == null
            resolveColor(seg.colorRgb, defaultColor, alpha, scratchColor)
            scratchShadow.set(0f, 0f, 0f, 0.80f * alpha)
            drawSegment(batch, font, seg.text, cursorX + 1f, topY - 1f, scratchShadow, 1f, syntheticBold, seg.italic)
            drawSegment(batch, font, seg.text, cursorX, topY, scratchColor, 1f, syntheticBold, seg.italic)
            cursorX += seg.width
            drawn += seg.width
        }
        return drawn
    }

    /** Convenience helper parsing raw text leniently and measuring its single-line width. */
    fun measurePlainOrRichWidth(raw: String, bodyFont: BitmapFont, boldFont: BitmapFont? = null): Float {
        if (raw.isEmpty()) return 0f
        val spans = RichTextParser.parseLenient(raw)
        return measure(spans, bodyFont, boldFont, 1f).width
    }

    private fun resolveColor(rgb: Int?, defaultColor: Color, alpha: Float, out: Color) {
        if (rgb != null) {
            val r = ((rgb ushr 16) and 0xFF) / 255f
            val g = ((rgb ushr 8) and 0xFF) / 255f
            val b = (rgb and 0xFF) / 255f
            out.set(r, g, b, alpha)
        } else {
            out.set(defaultColor.r, defaultColor.g, defaultColor.b, defaultColor.a * alpha)
        }
    }

    private fun measureSegment(font: BitmapFont, text: String, scale: Float, syntheticBold: Boolean): Pair<Float, Float> {
        val data = font.data
        val prevSx = data.scaleX
        val prevSy = data.scaleY
        val changed = scale != 1f
        if (changed) data.setScale(prevSx * scale, prevSy * scale)
        return try {
            scratchGlyphLayout.setText(font, text)
            val extraW = if (syntheticBold) 0.7f * scale else 0f
            (scratchGlyphLayout.width + extraW) to max(scratchGlyphLayout.height, font.capHeight)
        } finally {
            if (changed) data.setScale(prevSx, prevSy)
        }
    }

    private fun drawSegment(
        batch: Batch,
        font: BitmapFont,
        text: String,
        x: Float,
        y: Float,
        color: Color,
        scale: Float,
        syntheticBold: Boolean,
        italic: Boolean,
    ) {
        val data = font.data
        val prevSx = data.scaleX
        val prevSy = data.scaleY
        val previous = font.color
        val red = previous.r
        val green = previous.g
        val blue = previous.b
        val opacity = previous.a
        val changed = scale != 1f
        if (changed) data.setScale(prevSx * scale, prevSy * scale)
        try {
            if (italic) {
                drawItalicSheared(batch, font, text, x, y, color)
                if (syntheticBold) {
                    drawItalicSheared(batch, font, text, x + 0.7f * scale, y, color)
                }
            } else {
                font.color = color
                font.draw(batch, text, x, y)
                if (syntheticBold) {
                    font.draw(batch, text, x + 0.7f * scale, y)
                }
            }
        } finally {
            font.setColor(red, green, blue, opacity)
            if (changed) data.setScale(prevSx, prevSy)
        }
    }

    /**
     * Geometric vertex horizontal shear on [BitmapFontCache] vertices for `[i]` italic rendering
     * without generating extra italic font atlases or offscreen FBOs.
     */
    private fun drawItalicSheared(
        batch: Batch,
        font: BitmapFont,
        text: String,
        x: Float,
        y: Float,
        color: Color,
    ) {
        if (text.isBlank()) return
        val currentPages = font.regions.size
        var entry = italicCacheByFont[font]
        if (entry == null || entry.pageCount != currentPages) {
            entry = CachedItalicFont(BitmapFontCache(font, font.usesIntegerPositions()), currentPages)
            italicCacheByFont[font] = entry
        }
        val cache = entry.cache
        cache.clear()
        cache.color = color
        cache.setText(text, x, y)
        if (cache.layouts.isEmpty) return
        val afterPages = font.regions.size
        if (afterPages != entry.pageCount) {
            entry = CachedItalicFont(BitmapFontCache(font, font.usesIntegerPositions()), afterPages)
            italicCacheByFont[font] = entry
            entry.cache.color = color
            entry.cache.setText(text, x, y)
            if (entry.cache.layouts.isEmpty) return
        }
        val activeCache = entry.cache
        val baseline = y - font.capHeight
        val pageCount = minOf(font.regions.size, entry.pageCount)
        for (page in 0 until pageCount) {
            val count = activeCache.getVertexCount(page)
            if (count <= 0) continue
            val verts = activeCache.getVertices(page)
            var idx = 0
            while (idx + VERTICES_PER_GLYPH <= count) {
                for (v in 0 until 4) {
                    val base = idx + v * 5
                    val vy = verts[base + 1]
                    verts[base] = verts[base] + (vy - baseline) * ITALIC_SHEAR_SLOPE
                }
                idx += VERTICES_PER_GLYPH
            }
        }
        activeCache.draw(batch)
    }

    private fun clipTextToWidth(font: BitmapFont, text: String, maxWidth: Float, scale: Float = 1f): String {
        val data = font.data
        val prevSx = data.scaleX
        val prevSy = data.scaleY
        val changed = scale != 1f
        if (changed) data.setScale(prevSx * scale, prevSy * scale)
        return try {
            val ellipsis = "…"
            scratchGlyphLayout.setText(font, ellipsis)
            val ellW = scratchGlyphLayout.width
            if (maxWidth <= ellW) return ""
            var hi = text.length
            while (hi > 0) {
                val sub = text.substring(0, hi)
                scratchGlyphLayout.setText(font, sub)
                if (scratchGlyphLayout.width + ellW <= maxWidth) return sub + ellipsis
                hi--
            }
            ""
        } finally {
            if (changed) data.setScale(prevSx, prevSy)
        }
    }

    /** Bounded per-slot layout cache for zero-flicker in-place updates on World & Screen Text Display. */
    internal class SlotLayoutCache(private val maxEntries: Int = 128) {
        private data class CacheKey(
            val rawText: String,
            val spans: List<StyledTextSpan>,
            val bodyFontId: Int,
            val boldFontId: Int,
            val scaleBucket: Int,
        )

        private val entries = LinkedHashMap<String, Pair<CacheKey, BlockLayout>>(32)
        var recomputeCountForTest: Long = 0L
            private set

        fun getOrMeasure(
            slotId: String,
            rawText: String,
            spans: List<StyledTextSpan>,
            bodyFont: BitmapFont,
            boldFont: BitmapFont?,
            scale: Float = 1f,
        ): BlockLayout {
            val key = CacheKey(
                rawText = rawText,
                spans = spans,
                bodyFontId = System.identityHashCode(bodyFont),
                boldFontId = if (boldFont != null) System.identityHashCode(boldFont) else 0,
                scaleBucket = (scale * 100f).roundToInt(),
            )
            val existing = entries[slotId]
            if (existing != null && existing.first == key) {
                return existing.second
            }
            if (entries.size >= maxEntries && slotId !in entries) {
                val firstKey = entries.keys.firstOrNull()
                if (firstKey != null) entries.remove(firstKey)
            }
            val measured = measure(spans, bodyFont, boldFont, scale)
            entries[slotId] = key.copy(spans = spans.toList()) to measured
            recomputeCountForTest++
            return measured
        }

        fun retainOnly(activeIds: Set<String>) {
            if (entries.isEmpty()) return
            entries.keys.retainAll(activeIds)
        }

        fun clear() {
            entries.clear()
        }
    }
}
