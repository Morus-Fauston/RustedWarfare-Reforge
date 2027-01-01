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

    fun rebindAfterSeek(sessionIdentity: Int, messages: List<AuthoritativeMessageObservation>) {
        reset()
        lastSessionIdentity = sessionIdentity
        lastIngestedMessageId = messages.maxOfOrNull { it.messageId } ?: 0L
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
        return solveExactObstacleFreePlacement(
            nomX = nomX,
            nomY = nomY,
            w = boxW,
            h = boxH,
            leftEdge = leftEdge,
            rightEdge = rightEdge,
            bandBottom = minY,
            bandTop = nomY + boxH,
            obstacles = obstacles,
            obstaclePad = OBSTACLE_PAD,
            bannerScoring = true,
            out = out,
        ) ?: out.set(nomX, nomY, boxW, boxH)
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
        private const val DEFAULT_PLACED_GAP: Float = 5f

        internal var lastSolverOpsForTest: Int = 0
            private set

        private class Interval1D(val l: Float, val r: Float)

        private class ForbiddenBox2D(val lx: Float, val rx: Float, val by: Float, val ty: Float)

        private fun canonZero(v: Float): Float = if (v == 0f) 0f else v

        private fun safeBefore(limit: Float, extent: Float): Float {
            if (!limit.isFinite() || !extent.isFinite()) return canonZero(limit - extent)
            val mid = 0.5 * (limit.toDouble() + java.lang.Math.nextUp(limit).toDouble())
            var v = (mid - extent.toDouble()).toFloat()
            var step = 0
            while (v + extent > limit && step < 16) {
                v = java.lang.Math.nextDown(v)
                step++
            }
            step = 0
            while (step < 16) {
                val up = java.lang.Math.nextUp(v)
                if (!up.isFinite() || up + extent > limit) break
                v = up
                step++
            }
            return canonZero(v)
        }

        private fun sortAndDeduplicate(buf: FloatArray, len: Int): Int {
            if (len <= 0) return 0
            java.util.Arrays.sort(buf, 0, len)
            var out = 1
            for (i in 1 until len) {
                if (buf[i] != buf[out - 1]) {
                    buf[out++] = buf[i]
                }
            }
            return out
        }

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

        private fun overlapsAnyPlaced(
            x: Float,
            y: Float,
            w: Float,
            h: Float,
            placed: List<HudScreenTextOverlay.PlacedSlot>,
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

        private fun solveSameRow1D(
            clampedNomX: Float,
            clampedNomY: Float,
            w: Float,
            h: Float,
            xMin: Float,
            xMax: Float,
            relevantObs: List<Rectangle>,
            obstaclePad: Float,
            relevantPlaced: List<HudScreenTextOverlay.PlacedSlot>,
            placedPad: Float,
            extraMargin: Float,
            opsCounter: IntArray,
        ): Float {
            val rowIntervals = ArrayList<Interval1D>(minOf(relevantObs.size + relevantPlaced.size, 32))
            fun collect1D(rx: Float, ry: Float, rw: Float, rh: Float, basePad: Float) {
                val eff = if (extraMargin == 0f) basePad else basePad + extraMargin
                val by = safeBefore(ry - eff, h)
                val ty = canonZero((ry + rh) + eff)
                if (clampedNomY <= by || clampedNomY >= ty) return
                val lx = safeBefore(rx - eff, w)
                val ux = canonZero((rx + rw) + eff)
                if (ux <= xMin || lx >= xMax || lx >= ux) return
                rowIntervals.add(Interval1D(lx, ux))
            }
            for (i in relevantObs.indices) {
                val o = relevantObs[i]
                collect1D(o.x, o.y, o.width, o.height, obstaclePad)
            }
            for (i in relevantPlaced.indices) {
                val r = relevantPlaced[i].rect
                collect1D(r.x, r.y, r.width, r.height, placedPad)
            }
            opsCounter[0] += rowIntervals.size
            if (rowIntervals.isEmpty()) {
                val ok = !overlapsAny(clampedNomX, clampedNomY, w, h, relevantObs, obstaclePad) &&
                    !overlapsAnyPlaced(clampedNomX, clampedNomY, w, h, relevantPlaced, placedPad)
                return if (ok) clampedNomX else Float.NaN
            }
            rowIntervals.sortWith { a, b ->
                opsCounter[0]++
                a.l.compareTo(b.l)
            }
            var bestX = Float.NaN
            var bestDx = Float.POSITIVE_INFINITY
            fun considerGap(gapL: Float, gapR: Float) {
                val lo = maxOf(xMin, gapL)
                val hi = minOf(xMax, gapR)
                if (lo > hi) return
                val candX = canonZero(clampedNomX.coerceIn(lo, hi))
                val dx = kotlin.math.abs(candX - clampedNomX)
                val better = dx < bestDx || (dx == bestDx && candX >= clampedNomX && bestX < clampedNomX)
                if (better &&
                    !overlapsAny(candX, clampedNomY, w, h, relevantObs, obstaclePad) &&
                    !overlapsAnyPlaced(candX, clampedNomY, w, h, relevantPlaced, placedPad)
                ) {
                    bestDx = dx
                    bestX = candX
                }
            }
            val first = rowIntervals[0]
            if (first.l >= xMin) considerGap(xMin, first.l)
            var curR = first.r
            for (i in 1 until rowIntervals.size) {
                val iv = rowIntervals[i]
                if (iv.l < curR) {
                    if (iv.r > curR) curR = iv.r
                } else {
                    considerGap(curR, iv.l)
                    curR = iv.r
                }
            }
            if (curR <= xMax) considerGap(curR, xMax)
            return bestX
        }

        private fun solve2DSegmentTree(
            clampedNomX: Float,
            clampedNomY: Float,
            w: Float,
            h: Float,
            xMin: Float,
            xMax: Float,
            yMin: Float,
            yMax: Float,
            relevantObs: List<Rectangle>,
            obstaclePad: Float,
            relevantPlaced: List<HudScreenTextOverlay.PlacedSlot>,
            placedPad: Float,
            extraMargin: Float,
            bannerScoring: Boolean,
            opsCounter: IntArray,
            out: Rectangle,
        ): Boolean {
            val cap = relevantObs.size + relevantPlaced.size
            val boxes = ArrayList<ForbiddenBox2D>(cap)
            var xsBuf = FloatArray(cap * 2 + 4)
            var ysBuf = FloatArray(cap * 2 + 4)
            var xsLen = 0
            var ysLen = 0
            xsBuf[xsLen++] = xMin
            xsBuf[xsLen++] = xMax
            xsBuf[xsLen++] = clampedNomX
            ysBuf[ysLen++] = yMin
            ysBuf[ysLen++] = yMax
            ysBuf[ysLen++] = clampedNomY

            fun collect2D(rx: Float, ry: Float, rw: Float, rh: Float, basePad: Float) {
                val eff = if (extraMargin == 0f) basePad else basePad + extraMargin
                val lx = safeBefore(rx - eff, w)
                val ux = canonZero((rx + rw) + eff)
                val by = safeBefore(ry - eff, h)
                val ty = canonZero((ry + rh) + eff)
                if (ux <= xMin || lx >= xMax || ty <= yMin || by >= yMax || lx >= ux || by >= ty) return
                boxes.add(ForbiddenBox2D(lx, ux, by, ty))
                if (lx > xMin && lx < xMax) {
                    if (xsLen == xsBuf.size) xsBuf = xsBuf.copyOf(xsBuf.size * 2)
                    xsBuf[xsLen++] = lx
                }
                if (ux > xMin && ux < xMax) {
                    if (xsLen == xsBuf.size) xsBuf = xsBuf.copyOf(xsBuf.size * 2)
                    xsBuf[xsLen++] = ux
                }
                if (by > yMin && by < yMax) {
                    if (ysLen == ysBuf.size) ysBuf = ysBuf.copyOf(ysBuf.size * 2)
                    ysBuf[ysLen++] = by
                }
                if (ty > yMin && ty < yMax) {
                    if (ysLen == ysBuf.size) ysBuf = ysBuf.copyOf(ysBuf.size * 2)
                    ysBuf[ysLen++] = ty
                }
            }
            for (i in relevantObs.indices) {
                val o = relevantObs[i]
                collect2D(o.x, o.y, o.width, o.height, obstaclePad)
            }
            for (i in relevantPlaced.indices) {
                val r = relevantPlaced[i].rect
                collect2D(r.x, r.y, r.width, r.height, placedPad)
            }
            if (boxes.isEmpty()) {
                val ok = !overlapsAny(clampedNomX, clampedNomY, w, h, relevantObs, obstaclePad) &&
                    !overlapsAnyPlaced(clampedNomX, clampedNomY, w, h, relevantPlaced, placedPad)
                if (ok) {
                    out.set(clampedNomX, clampedNomY, w, h)
                    return true
                }
                return false
            }

            val m = sortAndDeduplicate(xsBuf, xsLen)
            val p = sortAndDeduplicate(ysBuf, ysLen)
            opsCounter[0] += m + p
            val numXCells = 2 * m - 1
            val numYSlices = 2 * p - 1

            val leafBestX = FloatArray(numXCells)
            val leafDistX = FloatArray(numXCells)
            for (j in 0 until m) {
                val vx = xsBuf[j]
                leafBestX[2 * j] = vx
                leafDistX[2 * j] = kotlin.math.abs(vx - clampedNomX)
                if (j + 1 < m) {
                    val cx = canonZero(clampedNomX.coerceIn(vx, xsBuf[j + 1]))
                    leafBestX[2 * j + 1] = cx
                    leafDistX[2 * j + 1] = kotlin.math.abs(cx - clampedNomX)
                }
            }
            val sliceBestY = FloatArray(numYSlices)
            for (k in 0 until p) {
                sliceBestY[2 * k] = ysBuf[k]
                if (k + 1 < p) {
                    sliceBestY[2 * k + 1] = canonZero(clampedNomY.coerceIn(ysBuf[k], ysBuf[k + 1]))
                }
            }

            val boxCount = boxes.size
            val addHead = IntArray(numYSlices) { -1 }
            val remHead = IntArray(numYSlices + 1) { -1 }
            val nextAdd = IntArray(boxCount)
            val nextRem = IntArray(boxCount)
            val evXc0 = IntArray(boxCount)
            val evXc1 = IntArray(boxCount)
            for (bIdx in 0 until boxCount) {
                val b = boxes[bIdx]
                val xc0 = if (b.lx < xMin) 0 else 2 * java.util.Arrays.binarySearch(xsBuf, 0, m, b.lx) + 1
                val xc1 = if (b.rx > xMax) numXCells - 1 else 2 * java.util.Arrays.binarySearch(xsBuf, 0, m, b.rx) - 1
                val ys0 = if (b.by < yMin) 0 else 2 * java.util.Arrays.binarySearch(ysBuf, 0, p, b.by) + 1
                val ys1 = if (b.ty > yMax) numYSlices - 1 else 2 * java.util.Arrays.binarySearch(ysBuf, 0, p, b.ty) - 1
                if (xc0 <= xc1 && ys0 <= ys1) {
                    evXc0[bIdx] = xc0
                    evXc1[bIdx] = xc1
                    nextAdd[bIdx] = addHead[ys0]
                    addHead[ys0] = bIdx
                    nextRem[bIdx] = remHead[ys1 + 1]
                    remHead[ys1 + 1] = bIdx
                }
            }

            val treeSize = 4 * numXCells + 4
            val cover = IntArray(treeSize)
            val minDx = FloatArray(treeSize) { Float.POSITIVE_INFINITY }
            val bestXNode = FloatArray(treeSize) { clampedNomX }

            fun pullUp(u: Int, l: Int, r: Int) {
                if (cover[u] > 0) {
                    minDx[u] = Float.POSITIVE_INFINITY
                } else if (l == r) {
                    minDx[u] = leafDistX[l]
                    bestXNode[u] = leafBestX[l]
                } else {
                    val lc = u shl 1
                    val rc = lc or 1
                    if (minDx[lc] < minDx[rc]) {
                        minDx[u] = minDx[lc]
                        bestXNode[u] = bestXNode[lc]
                    } else {
                        minDx[u] = minDx[rc]
                        bestXNode[u] = bestXNode[rc]
                    }
                }
            }

            fun segBuild(u: Int, l: Int, r: Int) {
                opsCounter[0]++
                if (l == r) {
                    minDx[u] = leafDistX[l]
                    bestXNode[u] = leafBestX[l]
                    return
                }
                val mid = (l + r) ushr 1
                segBuild(u shl 1, l, mid)
                segBuild((u shl 1) or 1, mid + 1, r)
                pullUp(u, l, r)
            }

            fun segUpdate(u: Int, l: Int, r: Int, ql: Int, qr: Int, delta: Int) {
                opsCounter[0]++
                if (ql <= l && r <= qr) {
                    cover[u] += delta
                } else {
                    val mid = (l + r) ushr 1
                    if (ql <= mid) segUpdate(u shl 1, l, mid, ql, qr, delta)
                    if (qr > mid) segUpdate((u shl 1) or 1, mid + 1, r, ql, qr, delta)
                }
                pullUp(u, l, r)
            }

            segBuild(1, 0, numXCells - 1)

            var bestX = Float.NaN
            var bestY = Float.NaN
            var bestScore = Float.POSITIVE_INFINITY
            for (ry in 0 until numYSlices) {
                var remIdx = remHead[ry]
                while (remIdx != -1) {
                    segUpdate(1, 0, numXCells - 1, evXc0[remIdx], evXc1[remIdx], -1)
                    remIdx = nextRem[remIdx]
                }
                var addIdx = addHead[ry]
                while (addIdx != -1) {
                    segUpdate(1, 0, numXCells - 1, evXc0[addIdx], evXc1[addIdx], 1)
                    addIdx = nextAdd[addIdx]
                }
                val dx = minDx[1]
                if (dx.isFinite()) {
                    val cx = bestXNode[1]
                    val cy = sliceBestY[ry]
                    val score = if (bannerScoring) {
                        (clampedNomY - cy) * 2f + dx * 0.25f
                    } else {
                        val dy = cy - clampedNomY
                        dx * dx + dy * dy
                    }
                    if (score < bestScore &&
                        !overlapsAny(cx, cy, w, h, relevantObs, obstaclePad) &&
                        !overlapsAnyPlaced(cx, cy, w, h, relevantPlaced, placedPad)
                    ) {
                        bestScore = score
                        bestX = cx
                        bestY = cy
                    }
                }
            }
            if (bestScore.isFinite()) {
                out.set(bestX, bestY, w, h)
                return true
            }
            return false
        }

        internal fun solveExactObstacleFreePlacement(
            nomX: Float,
            nomY: Float,
            w: Float,
            h: Float,
            leftEdge: Float,
            rightEdge: Float,
            bandBottom: Float,
            bandTop: Float,
            obstacles: List<Rectangle>,
            obstaclePad: Float,
            placed: List<HudScreenTextOverlay.PlacedSlot> = emptyList(),
            placedPad: Float = DEFAULT_PLACED_GAP,
            bannerScoring: Boolean = false,
            out: Rectangle = Rectangle(),
        ): Rectangle? {
            val xMin = canonZero(leftEdge)
            val xMax = canonZero((rightEdge - w).coerceAtLeast(leftEdge))
            val yMin = canonZero(bandBottom)
            val yMax = canonZero((bandTop - h).coerceAtLeast(bandBottom))
            val clampedNomX = canonZero(nomX.coerceIn(xMin, xMax))
            val clampedNomY = canonZero(nomY.coerceIn(yMin, yMax))
            val opsCounter = intArrayOf(1)

            val maxRight = xMax + w
            val maxTop = yMax + h
            val relevantObs = if (obstacles.isEmpty()) {
                emptyList()
            } else {
                val filtered = ArrayList<Rectangle>(minOf(obstacles.size, 32))
                for (i in obstacles.indices) {
                    opsCounter[0]++
                    val o = obstacles[i]
                    if (o.width > 0f && o.height > 0f && o.x.isFinite() && o.y.isFinite() &&
                        o.width.isFinite() && o.height.isFinite() &&
                        xMin < o.x + o.width + obstaclePad && maxRight > o.x - obstaclePad &&
                        yMin < o.y + o.height + obstaclePad && maxTop > o.y - obstaclePad
                    ) {
                        filtered.add(o)
                    }
                }
                filtered
            }
            val relevantPlaced = if (placed.isEmpty()) {
                emptyList()
            } else {
                val filtered = ArrayList<HudScreenTextOverlay.PlacedSlot>(placed.size)
                for (i in placed.indices) {
                    opsCounter[0]++
                    val p = placed[i]
                    val r = p.rect
                    if (r.width > 0f && r.height > 0f && r.x.isFinite() && r.y.isFinite() &&
                        r.width.isFinite() && r.height.isFinite() &&
                        xMin < r.x + r.width + placedPad && maxRight > r.x - placedPad &&
                        yMin < r.y + r.height + placedPad && maxTop > r.y - placedPad
                    ) {
                        filtered.add(p)
                    }
                }
                filtered
            }

            val nomClear = !overlapsAny(clampedNomX, clampedNomY, w, h, relevantObs, obstaclePad) &&
                !overlapsAnyPlaced(clampedNomX, clampedNomY, w, h, relevantPlaced, placedPad)
            if ((relevantObs.isEmpty() && relevantPlaced.isEmpty()) || nomClear) {
                lastSolverOpsForTest = opsCounter[0]
                return out.set(clampedNomX, clampedNomY, w, h)
            }

            val row1dPad = solveSameRow1D(clampedNomX, clampedNomY, w, h, xMin, xMax, relevantObs, obstaclePad, relevantPlaced, placedPad, 1f, opsCounter)
            if (row1dPad.isFinite()) {
                lastSolverOpsForTest = opsCounter[0]
                return out.set(row1dPad, clampedNomY, w, h)
            }
            val row1dExact = solveSameRow1D(clampedNomX, clampedNomY, w, h, xMin, xMax, relevantObs, obstaclePad, relevantPlaced, placedPad, 0f, opsCounter)
            if (row1dExact.isFinite()) {
                lastSolverOpsForTest = opsCounter[0]
                return out.set(row1dExact, clampedNomY, w, h)
            }

            if (solve2DSegmentTree(clampedNomX, clampedNomY, w, h, xMin, xMax, yMin, yMax, relevantObs, obstaclePad, relevantPlaced, placedPad, 1f, bannerScoring, opsCounter, out) ||
                solve2DSegmentTree(clampedNomX, clampedNomY, w, h, xMin, xMax, yMin, yMax, relevantObs, obstaclePad, relevantPlaced, placedPad, 0f, bannerScoring, opsCounter, out)
            ) {
                lastSolverOpsForTest = opsCounter[0]
                return out
            }
            lastSolverOpsForTest = opsCounter[0]
            return null
        }
    }
}
