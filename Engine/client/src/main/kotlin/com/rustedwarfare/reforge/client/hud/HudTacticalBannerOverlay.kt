package com.rustedwarfare.reforge.client.hud

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.assets.DisplaySafeInsets
import com.rustedwarfare.reforge.client.assets.UiTheme
import com.rustedwarfare.reforge.client.assets.UiTokens
import com.rustedwarfare.reforge.core.sim.AuthoritativeMessageObservation
import com.rustedwarfare.reforge.core.sim.MatchMessageChannel
import com.rustedwarfare.reforge.core.sim.ObjectiveEntry
import com.rustedwarfare.reforge.core.sim.text.RichTextParser
import com.rustedwarfare.reforge.core.sim.text.StyledTextSpan

/**
 * Zero-FBO constructivist transient tactical banner (`msg channel=banner`) rendered via
 * [RichTextRenderer] with pre-segmented [StyledTextSpan]s (`ENG-P040-002` + `ENG-P040-003`).
 *
 * `objective` UI rendering is unified under [HudScreenTextOverlay]'s `top_left` stack.
 */
internal class HudTacticalBannerOverlay {
    internal data class ActiveBanner(
        val messageId: Long,
        val text: String,
        val spans: List<StyledTextSpan>,
        val totalDurationSec: Float,
        var elapsedSec: Float = 0f,
    ) {
        val alpha: Float
            get() {
                if (elapsedSec >= totalDurationSec) return 0f
                val fadeIn = (elapsedSec / FADE_IN_SEC).coerceIn(0f, 1f)
                val remaining = (totalDurationSec - elapsedSec).coerceAtLeast(0f)
                val fadeOut = (remaining / FADE_OUT_SEC).coerceIn(0f, 1f)
                return minOf(fadeIn, fadeOut)
            }
    }

    private var lastSessionIdentity: Int = 0
    private var lastIngestedMessageId: Long = 0L
    private var activeBanner: ActiveBanner? = null
    private var currentObjectives: List<ObjectiveEntry> = emptyList()
    private val colorScratch = Color()
    private val defaultTextColor = Color(0.95f, 0.97f, 0.99f, 1f)
    private val obstaclePool = ArrayList<Rectangle>(24)
    private var obstaclePoolUsed = 0
    internal val activeObstaclesStage = ArrayList<Rectangle>(24)

    val currentBannerForTest: ActiveBanner? get() = activeBanner
    val currentObjectivesForTest: List<ObjectiveEntry> get() = currentObjectives
    val lastPlacedRectForTest: Rectangle = Rectangle()
    var hasPlacedBannerForTest: Boolean = false
        private set

    fun beginObstacleSync() {
        obstaclePoolUsed = 0
        activeObstaclesStage.clear()
    }

    fun addObstacleStage(x: Float, y: Float, w: Float, h: Float) {
        if (w <= 0f || h <= 0f || !x.isFinite() || !y.isFinite() || !w.isFinite() || !h.isFinite()) return
        val rect = if (obstaclePoolUsed < obstaclePool.size) {
            obstaclePool[obstaclePoolUsed]
        } else {
            Rectangle().also(obstaclePool::add)
        }
        obstaclePoolUsed++
        rect.set(x, y, w, h)
        activeObstaclesStage.add(rect)
    }

    fun reset() {
        lastSessionIdentity = 0
        lastIngestedMessageId = 0L
        activeBanner = null
        currentObjectives = emptyList()
        obstaclePoolUsed = 0
        activeObstaclesStage.clear()
        hasPlacedBannerForTest = false
        lastPlacedRectForTest.set(0f, 0f, 0f, 0f)
    }

    /**
     * Ingests authoritative messages monotonically (deduplicating across frames and 8x multi-step
     * windows), routes `FEED` to [messageStreamState], routes `BANNER` to this overlay, and tracks
     * current [objectives]. Automatically resets when [sessionIdentity] changes (match restart).
     */
    fun sync(
        deltaSeconds: Float,
        messages: List<AuthoritativeMessageObservation>,
        objectives: List<ObjectiveEntry>,
        messageStreamState: MatchMessageStreamState? = null,
        sessionIdentity: Int = 0,
    ) {
        if (sessionIdentity != 0 && sessionIdentity != lastSessionIdentity) {
            reset()
            lastSessionIdentity = sessionIdentity
        }
        val dt = deltaSeconds.takeIf { it.isFinite() && it > 0f } ?: 0f
        activeBanner?.let { banner ->
            banner.elapsedSec += dt
            if (banner.elapsedSec >= banner.totalDurationSec) {
                activeBanner = null
            }
        }
        for (msg in messages) {
            if (msg.messageId <= lastIngestedMessageId) continue
            lastIngestedMessageId = msg.messageId
            when (msg.channel) {
                MatchMessageChannel.FEED -> {
                    val spans = if (msg.spans.isNotEmpty()) msg.spans else RichTextParser.parseLenient(msg.text)
                    messageStreamState?.pushEntry(
                        stepIndex = msg.stepIndex,
                        bodyText = msg.text,
                        bodySpans = spans,
                        category = MatchFeedCategory.SEAT_STATUS,
                        isAlert = false,
                    )
                }
                MatchMessageChannel.BANNER -> {
                    val durSec = (msg.durationTicks / 60f).coerceIn(0.5f, 30f)
                    val spans = if (msg.spans.isNotEmpty()) msg.spans else RichTextParser.parseLenient(msg.text)
                    activeBanner = ActiveBanner(
                        messageId = msg.messageId,
                        text = msg.text,
                        spans = spans,
                        totalDurationSec = durSec,
                        elapsedSec = 0f,
                    )
                }
            }
        }
        currentObjectives = objectives
    }

    internal fun computeActiveBannerRect(
        bodyFont: BitmapFont,
        boldFont: BitmapFont?,
        stageWidth: Float,
        stageHeight: Float,
        safeInsets: DisplaySafeInsets,
        isMultiWorld: Boolean,
        fullWidthCinema: Boolean = false,
        obstacles: List<Rectangle> = if (fullWidthCinema) emptyList() else activeObstaclesStage,
        out: Rectangle = Rectangle(),
    ): Rectangle? {
        val banner = activeBanner ?: return null
        if (banner.alpha <= 0.01f) return null
        val safeTop = safeInsets.top.coerceAtLeast(0f)
        val safeLeft = safeInsets.left.coerceAtLeast(0f)
        val safeRight = safeInsets.right.coerceAtLeast(0f)
        val topClearance = if (fullWidthCinema) {
            safeTop + 16f
        } else {
            safeTop + HudOverlayLayoutEngine.SYSTEM_BAR_HEIGHT + (if (isMultiWorld) 44f else 14f)
        }
        val sidebarW = if (fullWidthCinema) 0f else UiTokens.SIDEBAR_WIDTH.coerceAtMost(stageWidth * 0.34f)
        val centerAreaW = (stageWidth - sidebarW - safeLeft - safeRight).coerceAtLeast(220f)
        val maxBannerW = (centerAreaW - 32f).coerceIn(220f, 560f)
        val layout = RichTextRenderer.measure(banner.spans, bodyFont, boldFont, 1f)
        val padX = 18f
        val padY = 10f
        val boxW = (layout.width + padX * 2f + 6f).coerceIn(180f, maxBannerW)
        val boxH = (layout.height + padY * 2f).coerceAtLeast(34f)
        val leftEdge = safeLeft + 14f
        val rightEdge = (stageWidth - sidebarW - safeRight - 14f).coerceAtLeast(leftEdge + boxW)
        val maxX = (rightEdge - boxW).coerceAtLeast(leftEdge)
        val minY = safeInsets.bottom.coerceAtLeast(0f) + 16f
        val nomX = (safeLeft + (centerAreaW - boxW) * 0.5f).coerceIn(leftEdge, maxX)
        val nomY = (stageHeight - topClearance - boxH).coerceAtLeast(minY)
        if (obstacles.isEmpty()) {
            return out.set(nomX, nomY, boxW, boxH)
        }
        val rx0 = leftEdge - OBSTACLE_PAD
        val rx1 = maxX + boxW + OBSTACLE_PAD
        val ry0 = minY - OBSTACLE_PAD
        val ry1 = nomY + boxH + OBSTACLE_PAD
        val relevant = ArrayList<Rectangle>(minOf(obstacles.size, 32))
        for (i in obstacles.indices) {
            val o = obstacles[i]
            if (o.x < rx1 && o.x + o.width > rx0 && o.y < ry1 && o.y + o.height > ry0) {
                relevant.add(o)
            }
        }
        if (relevant.isEmpty() || !overlapsAny(nomX, nomY, boxW, boxH, relevant, OBSTACLE_PAD)) {
            return out.set(nomX, nomY, boxW, boxH)
        }
        val anchors = HudScreenTextOverlay.clusterObstaclesBounded(relevant, OBSTACLE_PAD)
        var bestX = Float.NaN
        var bestY = Float.NaN
        var bestScore = Float.POSITIVE_INFINITY
        fun considerSameRow(rawCx: Float) {
            val cx = rawCx.coerceIn(leftEdge, maxX)
            if (overlapsAny(cx, nomY, boxW, boxH, relevant, OBSTACLE_PAD)) return
            val s = kotlin.math.abs(cx - nomX)
            if (s < bestScore) {
                bestScore = s
                bestX = cx
                bestY = nomY
            }
        }
        for (i in anchors.indices) {
            val o = anchors[i]
            considerSameRow(o.x + o.width + OBSTACLE_PAD + 1f)
            considerSameRow(o.x - OBSTACLE_PAD - 1f - boxW)
        }
        if (bestX.isFinite()) return out.set(bestX, bestY, boxW, boxH)

        fun considerShifted(rawCx: Float, cy: Float) {
            val cx = rawCx.coerceIn(leftEdge, maxX)
            if (overlapsAny(cx, cy, boxW, boxH, relevant, OBSTACLE_PAD)) return
            val s = (nomY - cy) * 2f + kotlin.math.abs(cx - nomX) * 0.25f
            if (s < bestScore) {
                bestScore = s
                bestX = cx
                bestY = cy
            }
        }
        for (i in anchors.indices) {
            val oy = anchors[i]
            val cy = (oy.y - OBSTACLE_PAD - 1f - boxH).coerceIn(minY, nomY)
            considerShifted(nomX, cy)
            considerShifted(leftEdge, cy)
            considerShifted(maxX, cy)
            for (j in anchors.indices) {
                val ox = anchors[j]
                considerShifted(ox.x + ox.width + OBSTACLE_PAD + 1f, cy)
                considerShifted(ox.x - OBSTACLE_PAD - 1f - boxW, cy)
            }
        }
        return if (bestX.isFinite()) out.set(bestX, bestY, boxW, boxH) else out.set(nomX, nomY, boxW, boxH)
    }

    /**
     * Draws the active top-center transient tactical banner below the top system / multi-world bar
     * using pure `SpriteBatch` + [RichTextRenderer] (zero FBO). Returns the vertical clearance
     * height occupied by the banner so [HudScreenTextOverlay] places `top_center` slots cleanly
     * underneath with zero overlap.
     */
    internal fun computeEffectiveHeightOffset(rect: Rectangle, stageHeight: Float, safeInsets: DisplaySafeInsets, isMultiWorld: Boolean, fullWidthCinema: Boolean): Float {
        val safeTop = safeInsets.top.coerceAtLeast(0f)
        val topClearance = if (fullWidthCinema) {
            safeTop + 16f
        } else {
            safeTop + HudOverlayLayoutEngine.SYSTEM_BAR_HEIGHT + (if (isMultiWorld) 44f else 14f)
        }
        val nominalTopY = stageHeight - topClearance
        return ((nominalTopY - rect.y) + 8f).coerceAtLeast(rect.height + 8f)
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
        parentAlpha: Float,
        fullWidthCinema: Boolean = false,
    ): Float {
        val banner = activeBanner ?: run {
            hasPlacedBannerForTest = false
            return 0f
        }
        val a = (banner.alpha * parentAlpha).coerceIn(0f, 1f)
        if (a <= 0.01f) {
            hasPlacedBannerForTest = false
            return 0f
        }

        val rect = computeActiveBannerRect(
            bodyFont = bodyFont,
            boldFont = boldFont,
            stageWidth = stageWidth,
            stageHeight = stageHeight,
            safeInsets = safeInsets,
            isMultiWorld = isMultiWorld,
            fullWidthCinema = fullWidthCinema,
        ) ?: run {
            hasPlacedBannerForTest = false
            return 0f
        }
        lastPlacedRectForTest.set(rect)
        hasPlacedBannerForTest = true
        val layout = RichTextRenderer.measure(banner.spans, bodyFont, boldFont, 1f)
        val padX = 18f
        val padY = 10f
        val boxX = rect.x
        val boxY = rect.y
        val boxW = rect.width
        val boxH = rect.height

        val origColor = batch.packedColor
        colorScratch.set(0.07f, 0.10f, 0.14f, 0.90f * a)
        batch.color = colorScratch
        batch.draw(white, boxX, boxY, boxW, boxH)
        colorScratch.set(theme.colors.amber.r, theme.colors.amber.g, theme.colors.amber.b, 0.96f * a)
        batch.color = colorScratch
        batch.draw(white, boxX, boxY, 4f, boxH)
        colorScratch.set(0.32f, 0.44f, 0.56f, 0.72f * a)
        batch.color = colorScratch
        batch.draw(white, boxX, boxY + boxH - 1f, boxW, 1f)
        batch.draw(white, boxX, boxY, boxW, 1f)

        RichTextRenderer.drawBlock(
            batch = batch,
            layout = layout,
            bodyFont = bodyFont,
            boldFont = boldFont,
            x = boxX + 4f + padX,
            topY = boxY + boxH - padY,
            defaultColor = defaultTextColor,
            alpha = a,
            scale = 1f,
            centerLines = true,
            blockWidth = boxW - 4f - padX * 2f,
            shadow = true,
        )
        batch.packedColor = origColor
        return computeEffectiveHeightOffset(rect, stageHeight, safeInsets, isMultiWorld, fullWidthCinema)
    }

    companion object {
        private const val FADE_IN_SEC: Float = 0.20f
        private const val FADE_OUT_SEC: Float = 0.45f
        private const val OBSTACLE_PAD: Float = 4f

        private fun overlapsAny(x: Float, y: Float, w: Float, h: Float, obstacles: List<Rectangle>, pad: Float): Boolean {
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
    }
}
