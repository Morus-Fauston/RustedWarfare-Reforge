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
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Zero-FBO World Text Display renderer (`ENG-P040-003`).
 *
 * Draws authoritative world-space text labels (from static `objects.json` `kind = "text"` or
 * runtime `text world set`) inside the unobstructed battlefield safe zone with smooth zoom-coupled
 * scale clamped to readable pixel bounds, 4-way (`Up -> Down -> Left -> Right` + pairwise escape)
 * multi-rectangle avoidance against visible HUD chrome and selected units/health bars, short
 * leader lines when displaced, and pre-segmented rich-text spans via [RichTextRenderer].
 */
internal class WorldTextOverlayRenderer {
    private val layoutCache = RichTextRenderer.SlotLayoutCache(maxEntries = 256)
    private val colorScratch = Color()
    private val defaultColorScratch = Color()
    private val activeIdScratch = HashSet<String>(32)

    private val rectPool = ArrayList<Rectangle>(64)
    private var rectPoolUsed = 0
    private val allObstaclesScratch = ArrayList<Rectangle>(48)
    private val hudObstaclesScratch = ArrayList<Rectangle>(24)
    private val unitObstaclesScratch = ArrayList<Rectangle>(24)
    private val nearbyObstaclesScratch = ArrayList<Rectangle>(24)
    private val safeRectScratch = Rectangle()
    private val probeRectScratch = Rectangle()

    val lastDrawnBoundsForTest: LinkedHashMap<String, Rectangle> = LinkedHashMap()
    val lastDrawnScalesForTest: LinkedHashMap<String, Float> = LinkedHashMap()
    val lastDrawnLeaderLinesForTest: LinkedHashMap<String, Boolean> = LinkedHashMap()

    fun clearCache() {
        layoutCache.clear()
        lastDrawnBoundsForTest.clear()
        lastDrawnScalesForTest.clear()
        lastDrawnLeaderLinesForTest.clear()
    }

    private fun obtainScratchRect(x: Float, y: Float, w: Float, h: Float): Rectangle {
        val rect = if (rectPoolUsed < rectPool.size) {
            rectPool[rectPoolUsed]
        } else {
            Rectangle().also(rectPool::add)
        }
        rectPoolUsed++
        return rect.set(x, y, w, h)
    }

    private fun addInflatedObstacle(target: MutableList<Rectangle>, src: Rectangle?, pad: Float) {
        if (src == null || src.width <= 0f || src.height <= 0f) return
        val inflated = obtainScratchRect(
            src.x - pad,
            src.y - pad,
            src.width + pad * 2f,
            src.height + pad * 2f,
        )
        target.add(inflated)
        allObstaclesScratch.add(inflated)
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
        safeBattlefieldBounds: Rectangle? = null,
        hudObstacleRects: List<Rectangle> = emptyList(),
        unitObstacleRects: List<Rectangle> = emptyList(),
    ) {
        lastDrawnBoundsForTest.clear()
        lastDrawnScalesForTest.clear()
        lastDrawnLeaderLinesForTest.clear()
        if (worldTexts.isEmpty()) {
            layoutCache.clear()
            return
        }

        rectPoolUsed = 0
        allObstaclesScratch.clear()
        hudObstaclesScratch.clear()
        unitObstaclesScratch.clear()

        val safeRect = if (safeBattlefieldBounds != null &&
            safeBattlefieldBounds.width > 0f &&
            safeBattlefieldBounds.height > 0f
        ) {
            safeRectScratch.set(safeBattlefieldBounds)
        } else {
            val mapLeft = projection.mapArea.left.toFloat().coerceAtLeast(0f)
            val mapBottom = projection.mapArea.bottom.toFloat().coerceAtLeast(0f)
            val projRight = (projection.mapArea.left + projection.mapArea.width - projection.sidebarRightInset.coerceAtLeast(0.0)).toFloat()
            val safeLeft = mapLeft + EDGE_MARGIN
            val safeBottom = mapBottom + EDGE_MARGIN
            val safeRight = minOf(battlefieldWidth, projRight) - EDGE_MARGIN
            val safeTop = battlefieldHeight - EDGE_MARGIN
            safeRectScratch.set(
                safeLeft,
                safeBottom,
                (safeRight - safeLeft).coerceAtLeast(0f),
                (safeTop - safeBottom).coerceAtLeast(0f),
            )
        }
        if (safeRect.width <= 8f || safeRect.height <= 8f) return
        val safeRight = safeRect.x + safeRect.width
        val safeTop = safeRect.y + safeRect.height

        addInflatedObstacle(hudObstaclesScratch, reservedHudRect, HUD_OBSTACLE_PAD)
        for (i in hudObstacleRects.indices) {
            addInflatedObstacle(hudObstaclesScratch, hudObstacleRects[i], HUD_OBSTACLE_PAD)
        }
        for (i in unitObstacleRects.indices) {
            addInflatedObstacle(unitObstaclesScratch, unitObstacleRects[i], UNIT_OBSTACLE_PAD)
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
            if (boxW > safeRect.width || boxH > safeRect.height) continue

            val anchorX = projection.x(entry.position.x)
            val rawAnchorY = projection.y(entry.position.y)
            if (!anchorX.isFinite() || !rawAnchorY.isFinite()) continue

            // Cull anchors outside the readable battlefield safe zone (+ narrow border margin so
            // edge-adjacent landmarks like east portals pull cleanly inside safeRect while anchors
            // deep behind the right sidebar or off-screen do not pile up along the border).
            if (anchorX < safeRect.x - ANCHOR_CULL_MARGIN ||
                anchorX > safeRight + ANCHOR_CULL_MARGIN ||
                rawAnchorY < safeRect.y - ANCHOR_CULL_MARGIN ||
                rawAnchorY > safeTop + ANCHOR_CULL_MARGIN
            ) {
                continue
            }

            val offsetUi = (entry.offsetY * projection.scale).toFloat()
            val placed = resolveCandidatePlacement(
                anchorX = anchorX,
                rawAnchorY = rawAnchorY,
                offsetUi = offsetUi,
                boxW = boxW,
                boxH = boxH,
                minX = safeRect.x,
                maxX = safeRight - boxW,
                minY = safeRect.y,
                maxY = safeTop - boxH,
            ) ?: continue
            val boxX = placed.x
            val boxY = placed.y

            val accentRgb = entry.colorRgb
            val drewLeader = maybeDrawShortLeaderLine(
                batch = batch,
                white = white,
                theme = theme,
                accentRgb = accentRgb,
                anchorX = anchorX,
                anchorY = rawAnchorY,
                boxX = boxX,
                boxY = boxY,
                boxW = boxW,
                boxH = boxH,
                safeRect = safeRect,
            )

            // High-contrast translucent dark steel backdrop + subtle hairline border
            colorScratch.set(theme.colors.solid)
            batch.color = colorScratch
            batch.draw(white, boxX, boxY, boxW, boxH)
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
                defaultColorScratch.set(theme.colors.text)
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
                shadow = accentRgb != null || layout.lines.any { line -> line.spans.any { it.colorRgb != null } },
            )

            val committedRect = Rectangle(boxX, boxY, boxW, boxH)
            lastDrawnBoundsForTest[entry.id] = committedRect
            lastDrawnScalesForTest[entry.id] = drawScale
            lastDrawnLeaderLinesForTest[entry.id] = drewLeader
            // Register placed label as an obstacle for subsequent labels in the same frame.
            allObstaclesScratch.add(
                obtainScratchRect(
                    boxX - LABEL_TO_LABEL_PAD,
                    boxY - LABEL_TO_LABEL_PAD,
                    boxW + LABEL_TO_LABEL_PAD * 2f,
                    boxH + LABEL_TO_LABEL_PAD * 2f,
                ),
            )
        }
        layoutCache.retainOnly(activeIdScratch)
        batch.packedColor = origColor
    }

    private fun overlapsAny(x: Float, y: Float, w: Float, h: Float, list: List<Rectangle>): Boolean {
        for (i in list.indices) {
            val o = list[i]
            if (x < o.x + o.width && x + w > o.x && y < o.y + o.height && y + h > o.y) {
                return true
            }
        }
        return false
    }

    private fun totalOverlapArea(x: Float, y: Float, w: Float, h: Float, list: List<Rectangle>): Float {
        var sum = 0f
        val r = x + w
        val t = y + h
        for (i in list.indices) {
            val o = list[i]
            val ix = minOf(r, o.x + o.width) - maxOf(x, o.x)
            if (ix <= 0f) continue
            val iy = minOf(t, o.y + o.height) - maxOf(y, o.y)
            if (iy > 0f) sum += ix * iy
        }
        return sum
    }

    private fun containsPointAny(px: Float, py: Float, list: List<Rectangle>): Boolean {
        for (i in list.indices) {
            val o = list[i]
            if (px >= o.x && px <= o.x + o.width && py >= o.y && py <= o.y + o.height) {
                return true
            }
        }
        return false
    }

    private fun resolveCandidatePlacement(
        anchorX: Float,
        rawAnchorY: Float,
        offsetUi: Float,
        boxW: Float,
        boxH: Float,
        minX: Float,
        maxX: Float,
        minY: Float,
        maxY: Float,
    ): Rectangle? {
        val nomX = (anchorX - boxW * 0.5f).coerceIn(minX, maxX)
        val nomY = (rawAnchorY + offsetUi - boxH * 0.5f).coerceIn(minY, maxY)
        if (!overlapsAny(nomX, nomY, boxW, boxH, allObstaclesScratch)) {
            return probeRectScratch.set(nomX, nomY, boxW, boxH)
        }

        nearbyObstaclesScratch.clear()
        val searchR = maxOf(boxW, boxH) + 240f
        for (i in allObstaclesScratch.indices) {
            val o = allObstaclesScratch[i]
            val nearX = anchorX.coerceIn(o.x, o.x + o.width)
            val nearY = rawAnchorY.coerceIn(o.y, o.y + o.height)
            if (abs(anchorX - nearX) <= searchR && abs(rawAnchorY - nearY) <= searchR) {
                nearbyObstaclesScratch.add(o)
            }
        }
        val anchorGap = maxOf(10f, abs(offsetUi))
        val anchorMidY = (rawAnchorY - boxH * 0.5f).coerceIn(minY, maxY)

        fun edgeDistanceToAnchor(cx: Float, cy: Float): Float {
            val nearX = anchorX.coerceIn(cx, cx + boxW)
            val nearY = rawAnchorY.coerceIn(cy, cy + boxH)
            return hypot(anchorX - nearX, rawAnchorY - nearY)
        }

        // Evaluate directional candidates (UP -> DOWN -> LEFT -> RIGHT) with strict half-plane
        // constraints so distant obstacles on the opposite side (e.g. bottom replay bar) can never
        // hijack an UP slot, and pick anchor-proximate local candidates within each priority.
        var bestX = Float.NaN
        var bestY = Float.NaN
        var bestEdgeDist = Float.POSITIVE_INFINITY
        var bestCenterDistSq = Float.POSITIVE_INFINITY

        fun considerCandidate(cxRaw: Float, cyRaw: Float, dirMask: Int) {
            val cx = cxRaw.coerceIn(minX, maxX)
            val cy = cyRaw.coerceIn(minY, maxY)
            when (dirMask) {
                1 -> if (cy < rawAnchorY - 2f) return // UP
                2 -> if (cy + boxH > rawAnchorY + 2f) return // DOWN
                3 -> if (cx + boxW > anchorX + 2f) return // LEFT
                4 -> if (cx < anchorX - 2f) return // RIGHT
            }
            if (overlapsAny(cx, cy, boxW, boxH, allObstaclesScratch)) return
            val edgeDist = edgeDistanceToAnchor(cx, cy)
            val dx = (cx + boxW * 0.5f) - anchorX
            val dy = (cy + boxH * 0.5f) - rawAnchorY
            val centerD2 = dx * dx + dy * dy
            if (edgeDist < bestEdgeDist - 0.5f || (abs(edgeDist - bestEdgeDist) <= 0.5f && centerD2 < bestCenterDistSq)) {
                bestEdgeDist = edgeDist
                bestCenterDistSq = centerD2
                bestX = cx
                bestY = cy
            }
        }

        var chosenX = Float.NaN
        var chosenY = Float.NaN
        var chosenEdgeDist = Float.POSITIVE_INFINITY
        fun commitDirectionChoice() {
            if (!bestX.isFinite()) return
            // Prefer earlier directional priority when already close to the anchor (<= 48px),
            // or allow a much closer candidate from another direction to keep labels tightly paired.
            if (!chosenX.isFinite() || (chosenEdgeDist > 48f && bestEdgeDist + 8f < chosenEdgeDist)) {
                chosenX = bestX
                chosenY = bestY
                chosenEdgeDist = bestEdgeDist
            }
            bestX = Float.NaN
            bestY = Float.NaN
            bestEdgeDist = Float.POSITIVE_INFINITY
            bestCenterDistSq = Float.POSITIVE_INFINITY
        }

        // Priority 1: UP (上)
        val upY = rawAnchorY + anchorGap
        considerCandidate(nomX, upY, 1)
        for (i in nearbyObstaclesScratch.indices) {
            val o = nearbyObstaclesScratch[i]
            considerCandidate(nomX, o.y + o.height + 1.5f, 1)
            considerCandidate(o.x - 1.5f - boxW, upY, 1)
            considerCandidate(o.x + o.width + 1.5f, upY, 1)
        }
        commitDirectionChoice()
        if (chosenX.isFinite() && chosenEdgeDist <= 48f) return probeRectScratch.set(chosenX, chosenY, boxW, boxH)

        // Priority 2: DOWN (下)
        val downY = rawAnchorY - anchorGap - boxH
        considerCandidate(nomX, downY, 2)
        for (i in nearbyObstaclesScratch.indices) {
            val o = nearbyObstaclesScratch[i]
            considerCandidate(nomX, o.y - 1.5f - boxH, 2)
            considerCandidate(o.x - 1.5f - boxW, downY, 2)
            considerCandidate(o.x + o.width + 1.5f, downY, 2)
        }
        commitDirectionChoice()
        if (chosenX.isFinite() && chosenEdgeDist <= 48f) return probeRectScratch.set(chosenX, chosenY, boxW, boxH)

        // Priority 3: LEFT (左)
        val leftX = anchorX - anchorGap - boxW
        considerCandidate(leftX, anchorMidY, 3)
        for (i in nearbyObstaclesScratch.indices) {
            val o = nearbyObstaclesScratch[i]
            considerCandidate(o.x - 1.5f - boxW, anchorMidY, 3)
            considerCandidate(leftX, o.y + o.height + 1.5f, 3)
            considerCandidate(leftX, o.y - 1.5f - boxH, 3)
        }
        commitDirectionChoice()
        if (chosenX.isFinite() && chosenEdgeDist <= 48f) return probeRectScratch.set(chosenX, chosenY, boxW, boxH)

        // Priority 4: RIGHT (右)
        val rightX = anchorX + anchorGap
        considerCandidate(rightX, anchorMidY, 4)
        for (i in nearbyObstaclesScratch.indices) {
            val o = nearbyObstaclesScratch[i]
            considerCandidate(o.x + o.width + 1.5f, anchorMidY, 4)
            considerCandidate(rightX, o.y + o.height + 1.5f, 4)
            considerCandidate(rightX, o.y - 1.5f - boxH, 4)
        }
        commitDirectionChoice()
        if (chosenX.isFinite()) return probeRectScratch.set(chosenX, chosenY, boxW, boxH)

        // Priority 5: Multi-obstacle pairwise escape (e.g. below top banner AND left/right of selected unit)
        for (i in nearbyObstaclesScratch.indices) {
            val oy = nearbyObstaclesScratch[i]
            val yBelow = oy.y - 1.5f - boxH
            val yAbove = oy.y + oy.height + 1.5f
            for (j in nearbyObstaclesScratch.indices) {
                val ox = nearbyObstaclesScratch[j]
                val xLeft = ox.x - 1.5f - boxW
                val xRight = ox.x + ox.width + 1.5f
                considerCandidate(xLeft, yBelow, 0)
                considerCandidate(xRight, yBelow, 0)
                considerCandidate(xLeft, yAbove, 0)
                considerCandidate(xRight, yAbove, 0)
            }
        }
        if (bestX.isFinite()) return probeRectScratch.set(bestX, bestY, boxW, boxH)

        // Final fallback: pick minimum-overlap candidate inside safeRect that NEVER overlaps HUD chrome.
        var fallbackX = Float.NaN
        var fallbackY = Float.NaN
        var minOverlap = Float.POSITIVE_INFINITY
        fun considerHudSafeFallback(cxRaw: Float, cyRaw: Float) {
            val cx = cxRaw.coerceIn(minX, maxX)
            val cy = cyRaw.coerceIn(minY, maxY)
            if (overlapsAny(cx, cy, boxW, boxH, hudObstaclesScratch)) return
            val area = totalOverlapArea(cx, cy, boxW, boxH, allObstaclesScratch)
            if (area < minOverlap) {
                minOverlap = area
                fallbackX = cx
                fallbackY = cy
            }
        }
        considerHudSafeFallback(nomX, nomY)
        considerHudSafeFallback(minX, minY)
        considerHudSafeFallback(maxX, minY)
        considerHudSafeFallback(minX, maxY)
        considerHudSafeFallback(maxX, maxY)
        for (i in nearbyObstaclesScratch.indices) {
            val o = nearbyObstaclesScratch[i]
            considerHudSafeFallback(nomX, o.y - 1.5f - boxH)
            considerHudSafeFallback(nomX, o.y + o.height + 1.5f)
            considerHudSafeFallback(o.x - 1.5f - boxW, anchorMidY)
            considerHudSafeFallback(o.x + o.width + 1.5f, anchorMidY)
        }
        return if (fallbackX.isFinite()) probeRectScratch.set(fallbackX, fallbackY, boxW, boxH) else null
    }

    private fun maybeDrawShortLeaderLine(
        batch: Batch,
        white: TextureRegion,
        theme: UiTheme,
        accentRgb: Int?,
        anchorX: Float,
        anchorY: Float,
        boxX: Float,
        boxY: Float,
        boxW: Float,
        boxH: Float,
        safeRect: Rectangle,
    ): Boolean {
        val nearX = anchorX.coerceIn(boxX, boxX + boxW)
        val nearY = anchorY.coerceIn(boxY, boxY + boxH)
        val dx = anchorX - nearX
        val dy = anchorY - nearY
        val dist = hypot(dx, dy)
        if (dist < LEADER_MIN_GAP_PX) return false
        if (anchorX < safeRect.x || anchorX > safeRect.x + safeRect.width ||
            anchorY < safeRect.y || anchorY > safeRect.y + safeRect.height
        ) {
            return false
        }
        if (containsPointAny(anchorX, anchorY, hudObstaclesScratch)) return false

        val ux = dx / dist
        val uy = dy / dist
        val maxSegLen = minOf(dist - 2.5f, LEADER_MAX_LEN_PX)
        if (maxSegLen < 5f) return false

        // Trim segment so it never crosses into any HUD obstacle or selected-unit health bar box.
        var usableLen = maxSegLen
        val steps = 6
        for (s in 1..steps) {
            val probeLen = maxSegLen * (s.toFloat() / steps.toFloat())
            val px = nearX + ux * probeLen
            val py = nearY + uy * probeLen
            if (containsPointAny(px, py, hudObstaclesScratch) || containsPointAny(px, py, unitObstaclesScratch)) {
                usableLen = maxSegLen * ((s - 1).toFloat() / steps.toFloat())
                break
            }
        }
        if (usableLen < 5f) return false

        if (accentRgb != null) {
            colorScratch.set(
                ((accentRgb ushr 16) and 0xFF) / 255f,
                ((accentRgb ushr 8) and 0xFF) / 255f,
                (accentRgb and 0xFF) / 255f,
                0.72f,
            )
        } else {
            colorScratch.set(theme.colors.line.r, theme.colors.line.g, theme.colors.line.b, 0.72f)
        }
        batch.color = colorScratch
        val angleDeg = Math.toDegrees(atan2(uy.toDouble(), ux.toDouble())).toFloat()
        batch.draw(
            white,
            nearX,
            nearY - 0.6f,
            0f,
            0.6f,
            usableLen,
            1.2f,
            1f,
            1f,
            angleDeg,
        )
        val tipX = nearX + ux * usableLen
        val tipY = nearY + uy * usableLen
        batch.draw(white, tipX - 1.25f, tipY - 1.25f, 2.5f, 2.5f)
        return true
    }

    companion object {
        const val MIN_READABLE_SCALE: Float = 0.72f
        const val MAX_READABLE_SCALE: Float = 1.65f
        private const val EDGE_MARGIN: Float = 6f
        private const val ANCHOR_CULL_MARGIN: Float = 32f
        private const val HUD_OBSTACLE_PAD: Float = 5f
        private const val UNIT_OBSTACLE_PAD: Float = 4f
        private const val LABEL_TO_LABEL_PAD: Float = 3f
        private const val LEADER_MIN_GAP_PX: Float = 10f
        private const val LEADER_MAX_LEN_PX: Float = 28f

        /** Pure zoom-coupled scale calculation clamped to readable pixel bounds. */
        fun computeClampedScale(projectionScale: Double, entryScale: Double): Float =
            (projectionScale * entryScale).toFloat().coerceIn(MIN_READABLE_SCALE, MAX_READABLE_SCALE)
    }
}
