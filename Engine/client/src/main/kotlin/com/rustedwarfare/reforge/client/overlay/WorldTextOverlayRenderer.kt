package com.rustedwarfare.reforge.client.overlay

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.assets.UiTheme
import com.rustedwarfare.reforge.client.hud.RichTextRenderer
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.core.sim.WorldTextObservation

/**
 * Zero-FBO World Text Display renderer (`ENG-P040-003`).
 *
 * Draws authoritative world-space text labels (from static `objects.json` `kind = "text"` or
 * runtime `text world set`) inside the clipped battlefield viewport with smooth zoom-coupled
 * scale clamped to readable pixel bounds, a crisp translucent high-contrast steel plate, and
 * pre-segmented rich-text spans via [RichTextRenderer].
 */
internal class WorldTextOverlayRenderer {
    private val layoutCache = RichTextRenderer.SlotLayoutCache(maxEntries = 256)
    private val colorScratch = Color()
    private val defaultColorScratch = Color()
    private val activeIdScratch = HashSet<String>(32)

    val lastDrawnBoundsForTest: LinkedHashMap<String, Rectangle> = LinkedHashMap()
    val lastDrawnScalesForTest: LinkedHashMap<String, Float> = LinkedHashMap()

    fun clearCache() {
        layoutCache.clear()
        lastDrawnBoundsForTest.clear()
        lastDrawnScalesForTest.clear()
    }

    fun draw(
        batch: Batch,
        white: TextureRegion,
        bodyFont: BitmapFont,
        boldFont: BitmapFont?,
        projection: MapProjection,
        theme: UiTheme,
        worldTexts: List<WorldTextObservation>,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
        reservedHudRect: Rectangle? = null,
    ) {
        lastDrawnBoundsForTest.clear()
        lastDrawnScalesForTest.clear()
        if (worldTexts.isEmpty()) {
            layoutCache.clear()
            return
        }
        activeIdScratch.clear()
        val origColor = batch.packedColor
        for (entry in worldTexts) {
            activeIdScratch.add(entry.id)
            val drawScale = computeClampedScale(projection.scale, entry.scale)
            val layout = layoutCache.getOrMeasure(
                slotId = entry.id,
                rawText = entry.text,
                spans = entry.spans,
                bodyFont = bodyFont,
                boldFont = boldFont,
                scale = drawScale,
            )
            if (layout.lines.isEmpty()) continue
            val padX = (8f * drawScale).coerceIn(6f, 14f)
            val padY = (5f * drawScale).coerceIn(4f, 10f)
            val boxW = layout.width + padX * 2f
            val boxH = layout.height + padY * 2f
            val anchorX = projection.x(entry.position.x)
            val rawAnchorY = projection.y(entry.position.y)
            val offsetUi = (entry.offsetY * projection.scale).toFloat()
            val anchorY = rawAnchorY + offsetUi
            val boxX = anchorX - boxW * 0.5f
            var boxY = anchorY - boxH * 0.5f
            if (reservedHudRect != null && reservedHudRect.width > 0f && reservedHudRect.height > 0f) {
                val rLeft = reservedHudRect.x - 6f
                val rRight = reservedHudRect.x + reservedHudRect.width + 6f
                val rBottom = reservedHudRect.y - 6f
                val rTop = reservedHudRect.y + reservedHudRect.height + 6f
                if (boxX < rRight && boxX + boxW > rLeft && boxY < rTop && boxY + boxH > rBottom) {
                    val minFlipDist = boxH * 0.5f + 6f
                    val flippedCenterY = when {
                        kotlin.math.abs(offsetUi) >= minFlipDist -> rawAnchorY - offsetUi
                        offsetUi >= 0f -> rawAnchorY - minFlipDist
                        else -> rawAnchorY + minFlipDist
                    }
                    val flippedBoxY = flippedCenterY - boxH * 0.5f
                    val topSafeLimit = (battlefieldHeight - 4f).coerceAtLeast(boxH + 4f)
                    boxY = if ((flippedBoxY >= rTop && flippedBoxY + boxH <= topSafeLimit) ||
                        (flippedBoxY + boxH <= rBottom && flippedBoxY >= 4f)
                    ) {
                        flippedBoxY
                    } else if (rBottom - boxH >= 4f) {
                        rBottom - boxH
                    } else {
                        rTop.coerceAtMost(topSafeLimit - boxH)
                    }
                }
            }

            // Frustum cull labels fully outside the battlefield viewport.
            if (boxX + boxW < -16f || boxX > battlefieldWidth + 16f ||
                boxY + boxH < -16f || boxY > battlefieldHeight + 16f
            ) {
                continue
            }

            // High-contrast translucent dark steel backdrop + subtle hairline border
            colorScratch.set(0.06f, 0.09f, 0.13f, 0.80f)
            batch.color = colorScratch
            batch.draw(white, boxX, boxY, boxW, boxH)
            val accentRgb = entry.colorRgb
            if (accentRgb != null) {
                colorScratch.set(
                    ((accentRgb ushr 16) and 0xFF) / 255f,
                    ((accentRgb ushr 8) and 0xFF) / 255f,
                    (accentRgb and 0xFF) / 255f,
                    0.85f,
                )
            } else {
                colorScratch.set(theme.colors.line.r, theme.colors.line.g, theme.colors.line.b, 0.82f)
            }
            batch.color = colorScratch
            batch.draw(white, boxX, boxY + boxH - 1f, boxW, 1f)
            batch.draw(white, boxX, boxY, boxW, 1f)
            batch.draw(white, boxX, boxY, 2f, boxH)

            if (accentRgb != null) {
                defaultColorScratch.set(
                    ((accentRgb ushr 16) and 0xFF) / 255f,
                    ((accentRgb ushr 8) and 0xFF) / 255f,
                    (accentRgb and 0xFF) / 255f,
                    1f,
                )
            } else {
                defaultColorScratch.set(0.95f, 0.97f, 0.99f, 1f)
            }
            RichTextRenderer.drawBlock(
                batch = batch,
                layout = layout,
                bodyFont = bodyFont,
                boldFont = boldFont,
                x = boxX + padX,
                topY = boxY + boxH - padY,
                defaultColor = defaultColorScratch,
                alpha = 1f,
                scale = drawScale,
                centerLines = true,
                blockWidth = layout.width,
                shadow = true,
            )
            lastDrawnBoundsForTest[entry.id] = Rectangle(boxX, boxY, boxW, boxH)
            lastDrawnScalesForTest[entry.id] = drawScale
        }
        layoutCache.retainOnly(activeIdScratch)
        batch.packedColor = origColor
    }

    companion object {
        const val MIN_READABLE_SCALE: Float = 0.72f
        const val MAX_READABLE_SCALE: Float = 1.65f

        /** Pure zoom-coupled scale calculation clamped to readable pixel bounds. */
        fun computeClampedScale(projectionScale: Double, entryScale: Double): Float =
            (projectionScale * entryScale).toFloat().coerceIn(MIN_READABLE_SCALE, MAX_READABLE_SCALE)
    }
}
