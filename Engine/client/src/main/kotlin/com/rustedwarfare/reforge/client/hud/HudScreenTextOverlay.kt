package com.rustedwarfare.reforge.client.hud

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.assets.DisplaySafeInsets
import com.rustedwarfare.reforge.client.assets.UiTheme
import com.rustedwarfare.reforge.client.assets.UiTokens
import com.rustedwarfare.reforge.core.sim.ObjectiveEntry
import com.rustedwarfare.reforge.core.sim.ObjectiveStatus
import com.rustedwarfare.reforge.core.sim.ScreenTextObservation
import com.rustedwarfare.reforge.core.sim.text.RichTextParser
import com.rustedwarfare.reforge.core.sim.text.ScreenTextAnchor
import com.rustedwarfare.reforge.core.sim.text.StyledTextSpan

/**
 * Zero-FBO unified Screen / HUD Text Display & `top_left` Objective stack (`ENG-P040-003`).
 *
 * Retires the `ENG-P040-002` plain-text objective preview stub:
 * - Renders structured [ObjectiveEntry] cards at the top of the `top_left` anchor stack, seamlessly
 *   followed by custom [ScreenTextAnchor.TOP_LEFT] entries below them with zero overlap.
 * - Renders all 5 semantic screen anchors (`top_center`, `top_left`, `top_right`, `center`,
 *   `bottom_center`) inside the safe playable area, automatically avoiding [DisplaySafeInsets],
 *   top system bar, multi-world switch bar, active tactical banner, and right-hand command sidebar.
 * - Reuses per-slot [RichTextRenderer.SlotLayoutCache] for zero-flicker in-place updates and never
 *   pushes screen text updates into [MatchMessageStreamState].
 */
internal class HudScreenTextOverlay {
    internal data class PlacedSlot(
        val key: String,
        val rect: Rectangle,
        val isObjective: Boolean,
        val objectiveStatus: ObjectiveStatus? = null,
        val accentRgb: Int? = null,
        val layout: RichTextRenderer.BlockLayout,
        val centerLines: Boolean,
    )

    internal data class MeasuredItem(
        val key: String,
        val anchor: ScreenTextAnchor,
        val isObjective: Boolean,
        val objectiveStatus: ObjectiveStatus?,
        val accentRgb: Int?,
        val width: Float,
        val height: Float,
        val layout: RichTextRenderer.BlockLayout,
    )

    private val layoutCache = RichTextRenderer.SlotLayoutCache(maxEntries = 96)
    private val colorScratch = Color()
    private val defaultColorScratch = Color()
    private val activeKeysScratch = HashSet<String>(32)
    private val battlefieldObstaclePool = ArrayList<Rectangle>(16)
    private var battlefieldObstaclePoolUsed = 0
    private val battlefieldObstaclesStage = ArrayList<Rectangle>(16)

    private var currentObjectives: List<ObjectiveEntry> = emptyList()
    private var currentScreenTexts: List<ScreenTextObservation> = emptyList()

    val layoutRecomputeCountForTest: Long get() = layoutCache.recomputeCountForTest
    val lastPlacedRectsForTest: LinkedHashMap<String, Rectangle> = LinkedHashMap()

    fun beginBattlefieldObstacleSync() {
        battlefieldObstaclePoolUsed = 0
        battlefieldObstaclesStage.clear()
    }

    fun addBattlefieldObstacleStage(x: Float, y: Float, w: Float, h: Float) {
        if (w <= 0f || h <= 0f || !x.isFinite() || !y.isFinite() || !w.isFinite() || !h.isFinite()) return
        val rect = if (battlefieldObstaclePoolUsed < battlefieldObstaclePool.size) {
            battlefieldObstaclePool[battlefieldObstaclePoolUsed]
        } else {
            Rectangle().also(battlefieldObstaclePool::add)
        }
        battlefieldObstaclePoolUsed++
        rect.set(x, y, w, h)
        battlefieldObstaclesStage.add(rect)
    }

    fun reset() {
        currentObjectives = emptyList()
        currentScreenTexts = emptyList()
        layoutCache.clear()
        lastPlacedRectsForTest.clear()
        battlefieldObstaclePoolUsed = 0
        battlefieldObstaclesStage.clear()
    }

    fun sync(objectives: List<ObjectiveEntry>, screenTexts: List<ScreenTextObservation>) {
        currentObjectives = objectives
        currentScreenTexts = screenTexts
    }

    fun draw(
        batch: Batch,
        white: TextureRegion,
        bodyFont: BitmapFont,
        boldFont: BitmapFont?,
        theme: UiTheme,
        stageWidth: Float,
        stageHeight: Float,
        safeInsets: DisplaySafeInsets,
        isMultiWorld: Boolean,
        activeBannerHeightOffset: Float,
        parentAlpha: Float,
        fullWidthCinema: Boolean = false,
        topLeftMaxTopY: Float? = null,
    ) {
        lastPlacedRectsForTest.clear()
        if ((currentObjectives.isEmpty() && currentScreenTexts.isEmpty()) || parentAlpha <= 0.01f) {
            if (currentObjectives.isEmpty() && currentScreenTexts.isEmpty()) layoutCache.clear()
            return
        }
        activeKeysScratch.clear()
        val measured = ArrayList<MeasuredItem>(currentObjectives.size + currentScreenTexts.size)
        for (obj in currentObjectives) {
            val key = "obj:${obj.id}"
            activeKeysScratch.add(key)
            val prefix = when (obj.status) {
                ObjectiveStatus.ACTIVE -> "[ ] "
                ObjectiveStatus.COMPLETED -> "[+] "
                ObjectiveStatus.FAILED -> "[x] "
            }
            val baseSpans = if (obj.spans.isNotEmpty()) obj.spans else RichTextParser.parseLenient(obj.text)
            val badgeRgb = when (obj.status) {
                ObjectiveStatus.ACTIVE -> 0xF2B84B
                ObjectiveStatus.COMPLETED -> 0x5CE08A
                ObjectiveStatus.FAILED -> 0xE85A5A
            }
            val combinedSpans = ArrayList<StyledTextSpan>(baseSpans.size + 1).apply {
                add(StyledTextSpan(prefix, colorRgb = badgeRgb, bold = true, italic = false))
                addAll(baseSpans)
            }
            val rawKey = "${obj.status.name}:${obj.text}"
            val layout = layoutCache.getOrMeasure(key, rawKey, combinedSpans, bodyFont, boldFont, 1f)
            measured.add(
                MeasuredItem(
                    key = key,
                    anchor = ScreenTextAnchor.TOP_LEFT,
                    isObjective = true,
                    objectiveStatus = obj.status,
                    accentRgb = badgeRgb,
                    width = (layout.width + PAD_X * 2f + ACCENT_W).coerceAtLeast(130f),
                    height = (layout.height + PAD_Y * 2f).coerceAtLeast(24f),
                    layout = layout,
                ),
            )
        }
        for (st in currentScreenTexts) {
            val key = "scr:${st.id}"
            activeKeysScratch.add(key)
            val spans = if (st.spans.isNotEmpty()) st.spans else RichTextParser.parseLenient(st.text)
            val layout = layoutCache.getOrMeasure(key, st.text, spans, bodyFont, boldFont, 1f)
            measured.add(
                MeasuredItem(
                    key = key,
                    anchor = st.anchor,
                    isObjective = false,
                    objectiveStatus = null,
                    accentRgb = st.colorRgb,
                    width = (layout.width + PAD_X * 2f + ACCENT_W).coerceAtLeast(108f),
                    height = (layout.height + PAD_Y * 2f).coerceAtLeast(24f),
                    layout = layout,
                ),
            )
        }
        layoutCache.retainOnly(activeKeysScratch)

        val placed = layoutItems(
            items = measured,
            stageWidth = stageWidth,
            stageHeight = stageHeight,
            safeInsets = safeInsets,
            isMultiWorld = isMultiWorld,
            activeBannerHeightOffset = activeBannerHeightOffset,
            fullWidthCinema = fullWidthCinema,
            topLeftMaxTopY = topLeftMaxTopY,
            battlefieldObstacles = if (fullWidthCinema) emptyList() else battlefieldObstaclesStage,
        )

        val origColor = batch.packedColor
        for (slot in placed) {
            lastPlacedRectsForTest[slot.key] = slot.rect
            val r = slot.rect
            // Dark constructivist steel card + left semantic accent bar + hairline border
            colorScratch.set(0.06f, 0.09f, 0.13f, 0.82f * parentAlpha)
            batch.color = colorScratch
            batch.draw(white, r.x, r.y, r.width, r.height)

            val rgb = slot.accentRgb
            if (rgb != null) {
                colorScratch.set(
                    ((rgb ushr 16) and 0xFF) / 255f,
                    ((rgb ushr 8) and 0xFF) / 255f,
                    (rgb and 0xFF) / 255f,
                    0.95f * parentAlpha,
                )
            } else {
                colorScratch.set(theme.colors.amber.r, theme.colors.amber.g, theme.colors.amber.b, 0.90f * parentAlpha)
            }
            batch.color = colorScratch
            batch.draw(white, r.x, r.y, ACCENT_W, r.height)

            colorScratch.set(0.32f, 0.44f, 0.56f, 0.58f * parentAlpha)
            batch.color = colorScratch
            batch.draw(white, r.x, r.y + r.height - 1f, r.width, 1f)
            batch.draw(white, r.x, r.y, r.width, 1f)

            if (!slot.isObjective && rgb != null) {
                defaultColorScratch.set(
                    ((rgb ushr 16) and 0xFF) / 255f,
                    ((rgb ushr 8) and 0xFF) / 255f,
                    (rgb and 0xFF) / 255f,
                    1f,
                )
            } else {
                defaultColorScratch.set(0.94f, 0.96f, 0.99f, 1f)
            }
            RichTextRenderer.drawBlock(
                batch = batch,
                layout = slot.layout,
                bodyFont = bodyFont,
                boldFont = boldFont,
                x = r.x + ACCENT_W + PAD_X,
                topY = r.y + r.height - PAD_Y,
                defaultColor = defaultColorScratch,
                alpha = parentAlpha,
                scale = 1f,
                centerLines = slot.centerLines,
                blockWidth = r.width - ACCENT_W - PAD_X * 2f,
                shadow = true,
            )
        }
        batch.packedColor = origColor
    }

    companion object {
        private const val PAD_X: Float = 10f
        private const val PAD_Y: Float = 6f
        private const val ACCENT_W: Float = 3f
        private const val STACK_GAP: Float = 5f
        private const val EDGE_MARGIN: Float = 14f
        private const val UNIT_OBSTACLE_PAD: Float = 4f

        private fun overlapsAnyObstacle(
            x: Float,
            y: Float,
            w: Float,
            h: Float,
            obstacles: List<Rectangle>,
            pad: Float,
        ): Boolean {
            for (i in obstacles.indices) {
                val o = obstacles[i]
                if (x < o.x + o.width + pad && x + w > o.x - pad &&
                    y < o.y + o.height + pad && y + h > o.y - pad
                ) {
                    return true
                }
            }
            return false
        }

        private fun overlapsAnyPlaced(
            x: Float,
            y: Float,
            w: Float,
            h: Float,
            placed: List<PlacedSlot>,
            gap: Float,
        ): Boolean {
            for (i in placed.indices) {
                val r = placed[i].rect
                if (x < r.x + r.width + gap && x + w > r.x - gap &&
                    y < r.y + r.height + gap && y + h > r.y - gap
                ) {
                    return true
                }
            }
            return false
        }

        private fun avoidBattlefieldObstacles(
            nomX: Float,
            nomY: Float,
            w: Float,
            h: Float,
            leftEdge: Float,
            rightEdge: Float,
            bottomStart: Float,
            topLimit: Float,
            obstacles: List<Rectangle>,
            placed: List<PlacedSlot>,
        ): Rectangle {
            val maxX = (rightEdge - w).coerceAtLeast(leftEdge)
            val maxY = (topLimit - h).coerceAtLeast(bottomStart)
            val clampedNomX = nomX.coerceIn(leftEdge, maxX)
            val clampedNomY = nomY.coerceIn(bottomStart, maxY)
            if (obstacles.isEmpty() || !overlapsAnyObstacle(clampedNomX, clampedNomY, w, h, obstacles, UNIT_OBSTACLE_PAD)) {
                return Rectangle(clampedNomX, clampedNomY, w, h)
            }
            fun isClear(cx: Float, cy: Float): Boolean =
                !overlapsAnyObstacle(cx, cy, w, h, obstacles, UNIT_OBSTACLE_PAD) &&
                    !overlapsAnyPlaced(cx, cy, w, h, placed, STACK_GAP)

            // 1. Prefer minimal horizontal shift within the exact same vertical clearance band.
            var bestX = Float.NaN
            var bestY = Float.NaN
            var bestScore = Float.POSITIVE_INFINITY
            fun considerSameBandX(rawCx: Float) {
                val cx = rawCx.coerceIn(leftEdge, maxX)
                if (!isClear(cx, clampedNomY)) return
                val score = kotlin.math.abs(cx - clampedNomX)
                if (score < bestScore) {
                    bestScore = score
                    bestX = cx
                    bestY = clampedNomY
                }
            }
            for (i in obstacles.indices) {
                val o = obstacles[i]
                considerSameBandX(o.x + o.width + UNIT_OBSTACLE_PAD + 1f)
                considerSameBandX(o.x - UNIT_OBSTACLE_PAD - 1f - w)
            }
            if (bestX.isFinite()) return Rectangle(bestX, bestY, w, h)

            // 2. Fallback: vertical or pairwise escape inside the unobstructed clearance band.
            fun considerAny(rawCx: Float, rawCy: Float) {
                val cx = rawCx.coerceIn(leftEdge, maxX)
                val cy = rawCy.coerceIn(bottomStart, maxY)
                if (!isClear(cx, cy)) return
                val dx = cx - clampedNomX
                val dy = cy - clampedNomY
                val score = dx * dx + dy * dy
                if (score < bestScore) {
                    bestScore = score
                    bestX = cx
                    bestY = cy
                }
            }
            for (i in obstacles.indices) {
                val o = obstacles[i]
                val yBelow = o.y - UNIT_OBSTACLE_PAD - 1f - h
                val yAbove = o.y + o.height + UNIT_OBSTACLE_PAD + 1f
                considerAny(clampedNomX, yBelow)
                considerAny(clampedNomX, yAbove)
                for (j in obstacles.indices) {
                    val ox = obstacles[j]
                    val xRight = ox.x + ox.width + UNIT_OBSTACLE_PAD + 1f
                    val xLeft = ox.x - UNIT_OBSTACLE_PAD - 1f - w
                    considerAny(xRight, yBelow)
                    considerAny(xLeft, yBelow)
                    considerAny(xRight, yAbove)
                    considerAny(xLeft, yAbove)
                }
            }
            return if (bestX.isFinite()) Rectangle(bestX, bestY, w, h) else Rectangle(clampedNomX, clampedNomY, w, h)
        }

        /**
         * Pure-CPU deterministic layout placement across all 5 screen anchors, respecting
         * [DisplaySafeInsets], top system/multi-world bars, active tactical banner, right sidebar,
         * and optional selected-unit/health-bar battlefield obstacle rectangles in stage coordinates.
         */
        internal fun layoutItems(
            items: List<MeasuredItem>,
            stageWidth: Float,
            stageHeight: Float,
            safeInsets: DisplaySafeInsets,
            isMultiWorld: Boolean,
            activeBannerHeightOffset: Float,
            fullWidthCinema: Boolean = false,
            topLeftMaxTopY: Float? = null,
            battlefieldObstacles: List<Rectangle> = emptyList(),
        ): List<PlacedSlot> {
            if (items.isEmpty()) return emptyList()
            val safeTop = safeInsets.top.coerceAtLeast(0f)
            val safeBottom = safeInsets.bottom.coerceAtLeast(0f)
            val safeLeft = safeInsets.left.coerceAtLeast(0f)
            val safeRight = safeInsets.right.coerceAtLeast(0f)

            val sidebarW = if (fullWidthCinema) 0f else UiTokens.SIDEBAR_WIDTH.coerceAtMost(stageWidth * 0.34f)
            val leftEdge = safeLeft + EDGE_MARGIN
            val rightEdge = (stageWidth - sidebarW - safeRight - EDGE_MARGIN).coerceAtLeast(leftEdge + 160f)
            val usableW = rightEdge - leftEdge
            val topStart = if (fullWidthCinema) {
                stageHeight - safeTop - 16f
            } else {
                stageHeight - (safeTop + HudOverlayLayoutEngine.SYSTEM_BAR_HEIGHT +
                    (if (isMultiWorld) 44f else 14f)) - 4f
            }
            val topLeftStart = if (!fullWidthCinema && topLeftMaxTopY != null) {
                minOf(topStart, topLeftMaxTopY)
            } else {
                topStart
            }
            val topCenterStart = topStart - activeBannerHeightOffset.coerceAtLeast(0f)
            val bottomStart = safeBottom + 16f

            val byAnchor = HashMap<ScreenTextAnchor, MutableList<MeasuredItem>>(5)
            for (item in items) {
                byAnchor.getOrPut(item.anchor) { ArrayList() }.add(item)
            }

            val out = ArrayList<PlacedSlot>(items.size)

            // 1. TOP_LEFT: objectives first, then custom top_left entries directly underneath.
            byAnchor[ScreenTextAnchor.TOP_LEFT]?.let { list ->
                var cursorY = topLeftStart
                for (it in list) {
                    val w = it.width.coerceAtMost(usableW * 0.45f)
                    val y = (cursorY - it.height).coerceAtLeast(bottomStart)
                    out.add(PlacedSlot(it.key, Rectangle(leftEdge, y, w, it.height), it.isObjective, it.objectiveStatus, it.accentRgb, it.layout, centerLines = false))
                    cursorY = y - STACK_GAP
                }
            }

            // 2. TOP_CENTER: centered below active tactical banner, avoiding selected-unit/health-bar obstacles.
            byAnchor[ScreenTextAnchor.TOP_CENTER]?.let { list ->
                var cursorY = topCenterStart
                for (it in list) {
                    val w = it.width.coerceAtMost(usableW * 0.65f)
                    val nomX = leftEdge + (usableW - w) * 0.5f
                    val nomY = (cursorY - it.height).coerceAtLeast(bottomStart)
                    val rect = avoidBattlefieldObstacles(
                        nomX = nomX,
                        nomY = nomY,
                        w = w,
                        h = it.height,
                        leftEdge = leftEdge,
                        rightEdge = rightEdge,
                        bottomStart = bottomStart,
                        topLimit = cursorY,
                        obstacles = battlefieldObstacles,
                        placed = out,
                    )
                    out.add(PlacedSlot(it.key, rect, false, null, it.accentRgb, it.layout, centerLines = true))
                    cursorY = rect.y - STACK_GAP
                }
            }

            // 3. TOP_RIGHT: right-aligned inside battlefield area (left of right sidebar).
            byAnchor[ScreenTextAnchor.TOP_RIGHT]?.let { list ->
                var cursorY = topStart
                for (it in list) {
                    val w = it.width.coerceAtMost(usableW * 0.45f)
                    val nomX = (rightEdge - w).coerceAtLeast(leftEdge)
                    val nomY = (cursorY - it.height).coerceAtLeast(bottomStart)
                    val rect = avoidBattlefieldObstacles(
                        nomX = nomX,
                        nomY = nomY,
                        w = w,
                        h = it.height,
                        leftEdge = leftEdge,
                        rightEdge = rightEdge,
                        bottomStart = bottomStart,
                        topLimit = cursorY,
                        obstacles = battlefieldObstacles,
                        placed = out,
                    )
                    out.add(PlacedSlot(it.key, rect, false, null, it.accentRgb, it.layout, centerLines = false))
                    cursorY = rect.y - STACK_GAP
                }
            }

            // 4. CENTER: vertically & horizontally centered inside battlefield area.
            byAnchor[ScreenTextAnchor.CENTER]?.let { list ->
                val totalH = list.sumOf { it.height.toDouble() }.toFloat() + STACK_GAP * (list.size - 1).coerceAtLeast(0)
                val midY = (bottomStart + topCenterStart) * 0.5f
                var cursorY = midY + totalH * 0.5f
                for (it in list) {
                    val w = it.width.coerceAtMost(usableW * 0.72f)
                    val nomX = leftEdge + (usableW - w) * 0.5f
                    val nomY = (cursorY - it.height).coerceAtLeast(bottomStart)
                    val rect = avoidBattlefieldObstacles(
                        nomX = nomX,
                        nomY = nomY,
                        w = w,
                        h = it.height,
                        leftEdge = leftEdge,
                        rightEdge = rightEdge,
                        bottomStart = bottomStart,
                        topLimit = topCenterStart,
                        obstacles = battlefieldObstacles,
                        placed = out,
                    )
                    out.add(PlacedSlot(it.key, rect, false, null, it.accentRgb, it.layout, centerLines = true))
                    cursorY = rect.y - STACK_GAP
                }
            }

            // 5. BOTTOM_CENTER: stacked upward cleanly above bottom safe inset.
            byAnchor[ScreenTextAnchor.BOTTOM_CENTER]?.let { list ->
                var cursorY = bottomStart
                for (it in list.asReversed()) {
                    val w = it.width.coerceAtMost(usableW * 0.65f)
                    val nomX = leftEdge + (usableW - w) * 0.5f
                    val rect = avoidBattlefieldObstacles(
                        nomX = nomX,
                        nomY = cursorY,
                        w = w,
                        h = it.height,
                        leftEdge = leftEdge,
                        rightEdge = rightEdge,
                        bottomStart = cursorY,
                        topLimit = topCenterStart,
                        obstacles = battlefieldObstacles,
                        placed = out,
                    )
                    out.add(PlacedSlot(it.key, rect, false, null, it.accentRgb, it.layout, centerLines = true))
                    cursorY = rect.y + rect.height + STACK_GAP
                }
            }

            return out
        }
    }
}
