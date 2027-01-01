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

    internal fun precomputePlacements(
        bodyFont: BitmapFont,
        boldFont: BitmapFont?,
        stageWidth: Float,
        stageHeight: Float,
        safeInsets: DisplaySafeInsets,
        isMultiWorld: Boolean,
        activeBannerHeightOffset: Float,
        fullWidthCinema: Boolean = false,
        topLeftMaxTopY: Float? = null,
    ): List<PlacedSlot> {
        lastPlacedRectsForTest.clear()
        if (currentObjectives.isEmpty() && currentScreenTexts.isEmpty()) {
            layoutCache.clear()
            return emptyList()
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
            val tokens = com.rustedwarfare.reforge.client.ConstructivistChrome.theme
            val badgeRgb = Color.rgb888(when (obj.status) {
                ObjectiveStatus.ACTIVE -> tokens.colors.boneHi
                ObjectiveStatus.COMPLETED -> tokens.outGame.ally
                ObjectiveStatus.FAILED -> tokens.outGame.dangerFg
            })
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
        for (slot in placed) {
            lastPlacedRectsForTest[slot.key] = slot.rect
        }
        return placed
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
        if ((currentObjectives.isEmpty() && currentScreenTexts.isEmpty()) || parentAlpha <= 0.01f) {
            lastPlacedRectsForTest.clear()
            if (currentObjectives.isEmpty() && currentScreenTexts.isEmpty()) layoutCache.clear()
            return
        }
        val placed = precomputePlacements(
            bodyFont = bodyFont,
            boldFont = boldFont,
            stageWidth = stageWidth,
            stageHeight = stageHeight,
            safeInsets = safeInsets,
            isMultiWorld = isMultiWorld,
            activeBannerHeightOffset = activeBannerHeightOffset,
            fullWidthCinema = fullWidthCinema,
            topLeftMaxTopY = topLeftMaxTopY,
        )

        val origColor = batch.packedColor
        for (slot in placed) {
            val r = slot.rect
            colorScratch.set(theme.colors.solid).mul(1f, 1f, 1f, parentAlpha)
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

            colorScratch.set(theme.colors.line).mul(1f, 1f, 1f, parentAlpha)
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
                defaultColorScratch.set(theme.colors.text)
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
                shadow = slot.layout.lines.any { line -> line.spans.any { it.colorRgb != null } } && !slot.isObjective,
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

        internal val lastSolverOpsForTest: Int
            get() = HudTacticalBannerOverlay.lastSolverOpsForTest

        private fun tryAvoidBattlefieldObstacles(
            nomX: Float,
            nomY: Float,
            w: Float,
            h: Float,
            leftEdge: Float,
            rightEdge: Float,
            bandBottom: Float,
            bandTop: Float,
            obstacles: List<Rectangle>,
            placed: List<PlacedSlot>,
        ): Rectangle? = HudTacticalBannerOverlay.solveExactObstacleFreePlacement(
            nomX = nomX,
            nomY = nomY,
            w = w,
            h = h,
            leftEdge = leftEdge,
            rightEdge = rightEdge,
            bandBottom = bandBottom,
            bandTop = bandTop,
            obstacles = obstacles,
            obstaclePad = UNIT_OBSTACLE_PAD,
            placed = placed,
            placedPad = STACK_GAP,
            bannerScoring = false,
        )

        private fun placeWithFullBandEscape(
            nomX: Float,
            nomY: Float,
            fullNomY: Float,
            w: Float,
            h: Float,
            leftEdge: Float,
            rightEdge: Float,
            subBottom: Float,
            subTop: Float,
            fullBottom: Float,
            fullTop: Float,
            obstacles: List<Rectangle>,
            placed: List<PlacedSlot>,
        ): Rectangle {
            tryAvoidBattlefieldObstacles(
                nomX = nomX,
                nomY = nomY,
                w = w,
                h = h,
                leftEdge = leftEdge,
                rightEdge = rightEdge,
                bandBottom = subBottom,
                bandTop = subTop,
                obstacles = obstacles,
                placed = placed,
            )?.let { return it }
            if (subBottom > fullBottom || subTop < fullTop) {
                tryAvoidBattlefieldObstacles(
                    nomX = nomX,
                    nomY = fullNomY,
                    w = w,
                    h = h,
                    leftEdge = leftEdge,
                    rightEdge = rightEdge,
                    bandBottom = fullBottom,
                    bandTop = fullTop,
                    obstacles = obstacles,
                    placed = placed,
                )?.let { return it }
            }
            val maxX = (rightEdge - w).coerceAtLeast(leftEdge)
            val maxY = (fullTop - h).coerceAtLeast(fullBottom)
            return Rectangle(nomX.coerceIn(leftEdge, maxX), nomY.coerceIn(fullBottom, maxY), w, h)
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
                    val fullTop = maxOf(bottomStart + it.height, topLeftStart)
                    val subTop = cursorY.coerceIn(bottomStart + it.height, fullTop)
                    val nomY = (subTop - it.height).coerceAtLeast(bottomStart)
                    val fullNomY = (fullTop - it.height).coerceAtLeast(bottomStart)
                    val rect = placeWithFullBandEscape(
                        nomX = leftEdge,
                        nomY = nomY,
                        fullNomY = fullNomY,
                        w = w,
                        h = it.height,
                        leftEdge = leftEdge,
                        rightEdge = rightEdge,
                        subBottom = bottomStart,
                        subTop = subTop,
                        fullBottom = bottomStart,
                        fullTop = fullTop,
                        obstacles = battlefieldObstacles,
                        placed = out,
                    )
                    out.add(PlacedSlot(it.key, rect, it.isObjective, it.objectiveStatus, it.accentRgb, it.layout, centerLines = false))
                    cursorY = minOf(cursorY, rect.y) - STACK_GAP
                }
            }

            // 2. TOP_RIGHT: right-aligned corner slot placed ahead of TOP_CENTER so a shifted TOP_CENTER never collides with TOP_RIGHT.
            byAnchor[ScreenTextAnchor.TOP_RIGHT]?.let { list ->
                var cursorY = topStart
                for (it in list) {
                    val w = it.width.coerceAtMost(usableW * 0.45f)
                    val nomX = (rightEdge - w).coerceAtLeast(leftEdge)
                    val fullTop = maxOf(bottomStart + it.height, topStart)
                    val subTop = cursorY.coerceIn(bottomStart + it.height, fullTop)
                    val nomY = (subTop - it.height).coerceAtLeast(bottomStart)
                    val fullNomY = (fullTop - it.height).coerceAtLeast(bottomStart)
                    val rect = placeWithFullBandEscape(
                        nomX = nomX,
                        nomY = nomY,
                        fullNomY = fullNomY,
                        w = w,
                        h = it.height,
                        leftEdge = leftEdge,
                        rightEdge = rightEdge,
                        subBottom = bottomStart,
                        subTop = subTop,
                        fullBottom = bottomStart,
                        fullTop = fullTop,
                        obstacles = battlefieldObstacles,
                        placed = out,
                    )
                    out.add(PlacedSlot(it.key, rect, false, null, it.accentRgb, it.layout, centerLines = false))
                    cursorY = minOf(cursorY, rect.y) - STACK_GAP
                }
            }

            // 3. TOP_CENTER: centered below active tactical banner, avoiding selected-unit/debug obstacles and TOP_LEFT/TOP_RIGHT slots.
            byAnchor[ScreenTextAnchor.TOP_CENTER]?.let { list ->
                var cursorY = topCenterStart
                for (it in list) {
                    val w = it.width.coerceAtMost(usableW * 0.65f)
                    val nomX = leftEdge + (usableW - w) * 0.5f
                    val fullTop = maxOf(bottomStart + it.height, topCenterStart)
                    val subTop = cursorY.coerceIn(bottomStart + it.height, fullTop)
                    val nomY = (subTop - it.height).coerceAtLeast(bottomStart)
                    val fullNomY = (fullTop - it.height).coerceAtLeast(bottomStart)
                    val rect = placeWithFullBandEscape(
                        nomX = nomX,
                        nomY = nomY,
                        fullNomY = fullNomY,
                        w = w,
                        h = it.height,
                        leftEdge = leftEdge,
                        rightEdge = rightEdge,
                        subBottom = bottomStart,
                        subTop = subTop,
                        fullBottom = bottomStart,
                        fullTop = fullTop,
                        obstacles = battlefieldObstacles,
                        placed = out,
                    )
                    out.add(PlacedSlot(it.key, rect, false, null, it.accentRgb, it.layout, centerLines = true))
                    cursorY = minOf(cursorY, rect.y) - STACK_GAP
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
                    val fullTop = maxOf(bottomStart + it.height, topCenterStart)
                    val nomY = (cursorY - it.height).coerceIn(bottomStart, (fullTop - it.height).coerceAtLeast(bottomStart))
                    val rect = placeWithFullBandEscape(
                        nomX = nomX,
                        nomY = nomY,
                        fullNomY = nomY,
                        w = w,
                        h = it.height,
                        leftEdge = leftEdge,
                        rightEdge = rightEdge,
                        subBottom = bottomStart,
                        subTop = fullTop,
                        fullBottom = bottomStart,
                        fullTop = fullTop,
                        obstacles = battlefieldObstacles,
                        placed = out,
                    )
                    out.add(PlacedSlot(it.key, rect, false, null, it.accentRgb, it.layout, centerLines = true))
                    cursorY = rect.y - STACK_GAP
                }
            }

            // 5. BOTTOM_CENTER: stacked upward cleanly above bottom safe inset without ever crossing topCenterStart.
            byAnchor[ScreenTextAnchor.BOTTOM_CENTER]?.let { list ->
                var cursorY = bottomStart
                for (it in list.asReversed()) {
                    val w = it.width.coerceAtMost(usableW * 0.65f)
                    val nomX = leftEdge + (usableW - w) * 0.5f
                    val fullTop = maxOf(bottomStart + it.height, topCenterStart)
                    val subBottom = cursorY.coerceIn(bottomStart, (fullTop - it.height).coerceAtLeast(bottomStart))
                    val rect = placeWithFullBandEscape(
                        nomX = nomX,
                        nomY = subBottom,
                        fullNomY = bottomStart,
                        w = w,
                        h = it.height,
                        leftEdge = leftEdge,
                        rightEdge = rightEdge,
                        subBottom = subBottom,
                        subTop = fullTop,
                        fullBottom = bottomStart,
                        fullTop = fullTop,
                        obstacles = battlefieldObstacles,
                        placed = out,
                    )
                    out.add(PlacedSlot(it.key, rect, false, null, it.accentRgb, it.layout, centerLines = true))
                    cursorY = maxOf(cursorY, rect.y + rect.height + STACK_GAP)
                }
            }

            return out
        }
    }
}
