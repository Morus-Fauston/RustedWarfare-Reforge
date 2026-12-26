package com.rustedwarfare.reforge.client.hud

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.assets.DisplaySafeInsets
import com.rustedwarfare.reforge.client.assets.UiFontSet
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.client.assets.UiTheme
import com.rustedwarfare.reforge.client.assets.UiThemeColors
import com.rustedwarfare.reforge.client.assets.UiThemeProvider
import com.rustedwarfare.reforge.client.assets.UiTokens
import com.rustedwarfare.reforge.client.replay.ReplayPlaybackController
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.client.session.matchTimelineRevision
import com.rustedwarfare.reforge.client.session.observeMatchTimelineSeries
import com.rustedwarfare.reforge.core.sim.MatchTimelineMetric
import com.rustedwarfare.reforge.core.sim.MatchTimelineSample
import com.rustedwarfare.reforge.core.sim.MatchTimelineSeries
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.pow

/**
 * Shared zero-FBO, SpriteBatch-batched multi-line match statistics chart:
 * - Embedded inside [MatchSettlementOverlay] ("Statistics Curve" tab) and hosted as a toggleable
 *   translucent overlay above [com.rustedwarfare.reforge.client.replay.HudReplayControlBar];
 * - Switches between the 4 authoritative 300-step metrics (Total Income, Living Army Value,
 *   Cumulative Kill Value, Living Unit Count), renders seat colors via `renderResources.playerColor`
 *   (auto-adapts to high-contrast colorblind palettes), marks exact elimination anchors, and
 *   shows hover/scrub readout tooltips;
 * - When [onSeekToStep] is bound (replay mode), clicking or dragging along the chart x-axis seeks
 *   [ReplayPlaybackController] directly to the clicked simulation step.
 */
internal class MatchTimelineChartPanel(
    private val skin: Skin,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
    private val embedded: Boolean = false,
    private val onSeekToStep: ((Long) -> Unit)? = null,
    private val onScrubEnded: ((Long) -> Unit)? = null,
    private val onCloseRequested: (() -> Unit)? = null,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : Group() {
    private val colors: UiThemeColors get() = themeProvider.currentTheme().colors
    private val drawPrimitives = HudDrawPrimitives()

    var selectedMetric: MatchTimelineMetric = MatchTimelineMetric.TOTAL_INCOME
        private set

    private var activeSession: SandboxSession? = null
    private var lastLoadedSession: SandboxSession? = null
    private var lastLoadedReplayDriver: com.rustedwarfare.reforge.core.sim.replay.ReplayDriver? = null
    private var lastLoadedViewerFlags: Int = Int.MIN_VALUE
    private var lastLoadedViewerId: String? = null
    private var lastLoadedRevision: Long = Long.MIN_VALUE
    internal var seriesReloadCountForTest: Long = 0L
        private set
    private var highWaterSeries: MatchTimelineSeries = MatchTimelineSeries.EMPTY
    private var activeSeries: MatchTimelineSeries = MatchTimelineSeries.EMPTY
    private var language: UiLanguage = UiLanguage.ZH
    private var visiblePanel: Boolean = false

    private val panelRect = Rectangle()
    private val plotRect = Rectangle()
    private val legendRect = Rectangle()
    private var hoveredSampleIndex: Int = -1
    private var activeDragPointer: Int = -1

    private inner class TabButton(
        val id: String,
        val metric: MatchTimelineMetric? = null,
        private val onClick: () -> Unit,
    ) : Actor() {
        var hovered: Boolean = false
            private set
        var label: String = ""
        var active: Boolean = false

        init {
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (pointer != 0 || button != Input.Buttons.LEFT) return false
                    event.stop()
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != 0) return
                    event.stop()
                    if (!event.isTouchFocusCancel && x in 0f..width && y in 0f..height) onClick()
                }

                override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                    if (pointer == -1) hovered = true
                }

                override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                    if (pointer == -1) hovered = false
                }
            })
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            if (!isVisible || width <= 0f || height <= 0f) return
            val white = skin.getRegion("white")
            val isActive = if (metric != null) selectedMetric == metric else active
            val bg = when {
                isActive -> colors.value
                hovered -> colors.cellHover
                else -> colors.cell
            }
            val fg = if (isActive) colors.well else colors.text
            val border = if (isActive) colors.rust else colors.line
            drawPrimitives.fillRect(batch, white, x, y, width, height, bg, parentAlpha)
            drawPrimitives.strokeRect(batch, white, x, y, width, height, border, parentAlpha)
            val font = smallFont()
            val text = drawPrimitives.ellipsize(font, label, (width - 8f).coerceAtLeast(16f))
            drawPrimitives.drawTextCenter(batch, font, text, x + width * 0.5f, y + height * 0.5f, fg, parentAlpha)
        }
    }

    private val metricButtons = MatchTimelineMetric.entries.map { metric ->
        TabButton("chart-metric-${metric.name.lowercase()}", metric) {
            selectMetric(metric)
        }
    }

    private val btnClose = TabButton("chart-close") {
        onCloseRequested?.invoke()
    }

    private val plotHitActor = Actor().apply {
        addListener(object : InputListener() {
            override fun mouseMoved(event: InputEvent, x: Float, y: Float): Boolean {
                updateHoverFromLocalX(x)
                return false
            }

            override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                if (pointer == -1 && activeDragPointer == -1) {
                    hoveredSampleIndex = -1
                }
            }

            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (button != Input.Buttons.LEFT || activeDragPointer != -1) return false
                activeDragPointer = pointer
                updateHoverFromLocalX(x)
                val targetStep = stepForLocalX(x)
                val ctrl = activeSession?.replayController
                if (targetStep != null && ctrl != null && (onScrubEnded != null || onSeekToStep != null)) {
                    ctrl.beginScrub(targetStep, clockMillis())
                }
                event.stop()
                return true
            }

            override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                if (pointer != activeDragPointer) return
                updateHoverFromLocalX(x)
                val targetStep = stepForLocalX(x)
                val ctrl = activeSession?.replayController
                if (targetStep != null && ctrl != null && (onScrubEnded != null || onSeekToStep != null)) {
                    ctrl.updateScrub(targetStep, clockMillis())
                }
                event.stop()
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (pointer != activeDragPointer) return
                activeDragPointer = -1
                val ctrl = activeSession?.replayController
                if (event.isTouchFocusCancel) {
                    ctrl?.cancelScrub()
                } else {
                    updateHoverFromLocalX(x)
                    val targetStep = stepForLocalX(x)
                    if (targetStep != null) {
                        if (onScrubEnded != null) onScrubEnded.invoke(targetStep)
                        else onSeekToStep?.invoke(targetStep)
                    }
                }
                event.stop()
            }
        })
    }

    init {
        isTransform = false
        touchable = Touchable.childrenOnly
        isVisible = false
        addActor(plotHitActor)
        metricButtons.forEach(::addActor)
        addActor(btnClose)
    }

    fun selectMetric(metric: MatchTimelineMetric) {
        selectedMetric = metric
        for (btn in metricButtons) {
            btn.active = btn.metric == metric
        }
    }

    internal fun metricButtonActiveForTest(metric: MatchTimelineMetric): Boolean =
        metricButtons.first { it.metric == metric }.active

    internal fun activeSeriesMaxStepForTest(): Long =
        activeSeries.samples.lastOrNull()?.stepIndex ?: -1L

    fun setHoverSampleForTest(sampleIndex: Int) {
        hoveredSampleIndex = sampleIndex
    }

    fun cancelActivePresses() {
        activeDragPointer = -1
        activeSession?.replayController?.cancelScrub()
    }

    fun containsPoint(stageX: Float, stageY: Float): Boolean =
        visiblePanel && panelRect.contains(stageX, stageY)

    fun panelBoundsForTest(): Rectangle = Rectangle(panelRect)
    fun plotRectForTest(): Rectangle = Rectangle(plotRect)

    fun refreshSeries(session: SandboxSession?) {
        activeSession = session
        if (session == null) {
            lastLoadedSession = null
            lastLoadedReplayDriver = null
            lastLoadedViewerFlags = Int.MIN_VALUE
            lastLoadedViewerId = null
            lastLoadedRevision = Long.MIN_VALUE
            highWaterSeries = MatchTimelineSeries.EMPTY
            activeSeries = MatchTimelineSeries.EMPTY
            hoveredSampleIndex = -1
            return
        }
        val sessionChanged = session !== lastLoadedSession
        if (sessionChanged) {
            lastLoadedSession = session
            lastLoadedReplayDriver = null
            lastLoadedViewerFlags = Int.MIN_VALUE
            lastLoadedViewerId = null
            lastLoadedRevision = Long.MIN_VALUE
            highWaterSeries = MatchTimelineSeries.EMPTY
            activeSeries = MatchTimelineSeries.EMPTY
        }
        val curDriver = session.replayController?.driver
        val vFlags = packViewerScopeFlags(session)
        val vId = session.spectatorViewPlayerId ?: session.localPlayerId
        val rev = session.matchTimelineRevision()
        if (!sessionChanged &&
            curDriver === lastLoadedReplayDriver &&
            vFlags == lastLoadedViewerFlags &&
            vId == lastLoadedViewerId &&
            rev == lastLoadedRevision
        ) {
            return
        }
        lastLoadedReplayDriver = curDriver
        lastLoadedViewerFlags = vFlags
        lastLoadedViewerId = vId
        lastLoadedRevision = rev
        seriesReloadCountForTest++
        val fresh = session.observeMatchTimelineSeries()
        if (session.isReplaySession) {
            val freshMax = fresh.samples.lastOrNull()?.stepIndex ?: -1L
            val highMax = highWaterSeries.samples.lastOrNull()?.stepIndex ?: -1L
            if (fresh.samples.isNotEmpty() && freshMax >= highMax) {
                highWaterSeries = fresh
            }
            activeSeries = if (highWaterSeries.samples.isNotEmpty()) highWaterSeries else fresh
        } else {
            activeSeries = fresh
        }
        if (hoveredSampleIndex >= activeSeries.samples.size) {
            hoveredSampleIndex = activeSeries.samples.lastIndex
        }
    }

    private fun packViewerScopeFlags(session: SandboxSession): Int {
        var bits = 0
        if (session.isReplaySession) bits = bits or 1
        if (session.isAllAiSpectator) bits = bits or 2
        if (session.isMatchFinished) bits = bits or 4
        if (session.isPostMatchFullMapReplay) bits = bits or 8
        return bits
    }

    fun updateEmbedded(
        visible: Boolean,
        bounds: Rectangle,
        session: SandboxSession?,
        lang: UiLanguage,
    ) {
        if (!visible || session == null) {
            hide()
            return
        }
        visiblePanel = true
        isVisible = true
        touchable = Touchable.childrenOnly
        language = lang
        refreshSeries(session)
        panelRect.set(bounds)
        layoutChildren()
    }

    fun updateFloatingOverlay(
        visible: Boolean,
        session: SandboxSession?,
        sidebarLeft: Float,
        replayBarTopY: Float,
        stageHeight: Float,
        safeInsets: DisplaySafeInsets,
        lang: UiLanguage,
    ) {
        if (!visible || session == null || !session.isReplaySession) {
            hide()
            return
        }
        visiblePanel = true
        isVisible = true
        touchable = Touchable.childrenOnly
        language = lang
        refreshSeries(session)

        val safeLeft = safeInsets.left.coerceAtLeast(0f)
        val safeTop = safeInsets.top.coerceAtLeast(0f)
        val margin = UiTokens.SCREEN_MARGIN
        val availW = (sidebarLeft - safeLeft - margin * 2f).coerceAtLeast(380f)
        val w = minOf(720f, availW)
        val maxH = (stageHeight - safeTop - replayBarTopY - 82f).coerceAtLeast(190f)
        val h = minOf(272f, maxH)
        val x = safeLeft + margin + (availW - w) * 0.5f
        val y = (replayBarTopY + 8f).coerceAtLeast(safeInsets.bottom + 72f)
        panelRect.set(x, y, w, h)
        layoutChildren()
    }

    internal val floatingTopY: Float
        get() = if (visiblePanel && !embedded && panelRect.height > 0f) panelRect.y + panelRect.height else 0f

    internal fun projectPlotPointForTest(
        step: Long,
        minStep: Long,
        maxStep: Long,
        value: Long,
        yMax: Long,
    ): Pair<Float, Float> {
        val innerLeft = plotRect.x + PLOT_INSET_X
        val innerW = (plotRect.width - PLOT_INSET_X * 2f).coerceAtLeast(1f)
        val innerBottom = plotRect.y + PLOT_INSET_Y
        val innerH = (plotRect.height - PLOT_INSET_Y * 2f).coerceAtLeast(1f)
        val fx = if (maxStep <= minStep) 0f else ((step - minStep).toDouble() / (maxStep - minStep).toDouble()).toFloat().coerceIn(0f, 1f)
        val fy = if (yMax <= 0L) 0f else (value.toDouble() / yMax.toDouble()).toFloat().coerceIn(0f, 1f)
        return (innerLeft + fx * innerW) to (innerBottom + fy * innerH)
    }

    private fun hide() {
        visiblePanel = false
        isVisible = false
        touchable = Touchable.disabled
        activeDragPointer = -1
        hoveredSampleIndex = -1
        lastLoadedSession = null
        lastLoadedReplayDriver = null
        lastLoadedViewerFlags = Int.MIN_VALUE
        lastLoadedViewerId = null
        lastLoadedRevision = Long.MIN_VALUE
        highWaterSeries = MatchTimelineSeries.EMPTY
        panelRect.set(0f, 0f, 0f, 0f)
        plotRect.set(0f, 0f, 0f, 0f)
    }

    private fun layoutChildren() {
        val padX = if (embedded) 6f else 12f
        val topHeaderH = if (embedded) 0f else 28f
        val topY = panelRect.y + panelRect.height - topHeaderH

        btnClose.isVisible = !embedded && onCloseRequested != null
        btnClose.touchable = if (btnClose.isVisible) Touchable.enabled else Touchable.disabled
        if (btnClose.isVisible) {
            btnClose.label = UiStrings.get("timeline.chart.close", language)
            btnClose.setBounds(panelRect.x + panelRect.width - padX - 48f, topY + 4f, 48f, 20f)
        }

        // Metric selector tabs row
        val tabH = 24f
        val tabY = topY - 6f - tabH
        val tabGap = 6f
        val availTabW = (panelRect.width - padX * 2f).coerceAtLeast(200f)
        val tabW = ((availTabW - tabGap * (metricButtons.size - 1)) / metricButtons.size.toFloat()).coerceIn(64f, 150f)
        var tx = panelRect.x + padX
        for (btn in metricButtons) {
            val m = checkNotNull(btn.metric)
            btn.label = metricLabel(m, language)
            btn.active = selectedMetric == m
            btn.isVisible = true
            btn.touchable = Touchable.enabled
            btn.setBounds(tx, tabY, tabW, tabH)
            tx += tabW + tabGap
        }

        // Legend strip below metric tabs
        val legendH = 20f
        val legendY = tabY - 4f - legendH
        legendRect.set(panelRect.x + padX, legendY, availTabW, legendH)

        // Plot rectangle below legend with room for Y axis labels (left) and X axis timestamps (bottom)
        val yAxisW = 60f
        val xAxisH = 20f
        val plotLeft = panelRect.x + padX + yAxisW
        val plotBottom = panelRect.y + (if (embedded) 4f else 8f) + xAxisH
        val plotTop = legendY - 6f
        val plotW = (panelRect.x + panelRect.width - padX - 10f - plotLeft).coerceAtLeast(100f)
        val plotH = (plotTop - plotBottom).coerceAtLeast(60f)
        plotRect.set(plotLeft, plotBottom, plotW, plotH)
        plotHitActor.setBounds(plotRect.x, plotRect.y, plotRect.width, plotRect.height)
        plotHitActor.isVisible = true
        plotHitActor.touchable = Touchable.enabled
    }

    private fun updateHoverFromLocalX(localX: Float) {
        val samples = activeSeries.samples
        if (samples.isEmpty()) {
            hoveredSampleIndex = -1
            return
        }
        val innerW = (plotRect.width - PLOT_INSET_X * 2f).coerceAtLeast(1f)
        val frac = ((localX - PLOT_INSET_X) / innerW).coerceIn(0f, 1f)
        val minStep = samples.first().stepIndex
        val maxStep = samples.last().stepIndex
        val span = (maxStep - minStep).coerceAtLeast(1L)
        val targetStep = minStep + (span * frac.toDouble()).toLong()
        var bestIdx = 0
        var bestDist = Long.MAX_VALUE
        for (i in samples.indices) {
            val dist = kotlin.math.abs(samples[i].stepIndex - targetStep)
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = i
            }
        }
        hoveredSampleIndex = bestIdx
    }

    internal fun stepForLocalX(localX: Float): Long? {
        val samples = activeSeries.samples
        if (samples.isEmpty()) return null
        val innerW = (plotRect.width - PLOT_INSET_X * 2f).coerceAtLeast(1f)
        val frac = ((localX - PLOT_INSET_X) / innerW).coerceIn(0f, 1f)
        val minStep = samples.first().stepIndex
        val maxStep = samples.last().stepIndex
        val span = (maxStep - minStep).coerceAtLeast(0L)
        return minStep + (span * frac.toDouble()).toLong()
    }

    fun drawnActions(): List<DrawnAction> {
        if (!visiblePanel) return emptyList()
        val out = ArrayList<DrawnAction>(6)
        for (btn in metricButtons) out += DrawnAction(btn.id, btn, btn.label, enabled = true)
        if (btnClose.isVisible) out += DrawnAction(btnClose.id, btnClose, btnClose.label, enabled = true)
        out += DrawnAction("chart-plot-area", plotHitActor, "Timeline Chart", enabled = true)
        return out
    }

    override fun hit(x: Float, y: Float, touchable: Boolean): Actor? {
        if (!visiblePanel || !panelRect.contains(x, y)) return null
        return super.hit(x, y, touchable) ?: this
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        if (!visiblePanel) return
        val white = skin.getRegion("white")
        val orig = batch.packedColor
        val alpha = parentAlpha * color.a

        if (!embedded) {
            drawPrimitives.fillRect(batch, white, panelRect.x, panelRect.y, panelRect.width, panelRect.height, colors.solid, alpha * 0.94f)
            drawPrimitives.strokeRect(batch, white, panelRect.x, panelRect.y, panelRect.width, panelRect.height, colors.line, alpha)
            drawPrimitives.fillRect(batch, white, panelRect.x, panelRect.y + panelRect.height - 2f, panelRect.width, 2f, colors.rust, alpha)

            val titleY = panelRect.y + panelRect.height - 14f
            drawPrimitives.drawTextLeft(
                batch, commandFont(), UiStrings.get("timeline.chart.title", language),
                panelRect.x + 12f, titleY, colors.boneHi, alpha,
            )
            if (onScrubEnded != null || onSeekToStep != null) {
                val hintRight = if (btnClose.isVisible) btnClose.x - 10f else panelRect.x + panelRect.width - 12f
                drawPrimitives.drawTextRight(
                    batch, smallFont(), UiStrings.get("timeline.chart.clickSeekHint", language),
                    hintRight, titleY, colors.dim, alpha,
                )
            }
        }

        drawLegend(batch, white, alpha)
        drawPlot(batch, white, alpha)

        batch.packedColor = orig
        super.draw(batch, parentAlpha)
    }

    private fun drawLegend(batch: Batch, white: TextureRegion, alpha: Float) {
        val session = activeSession ?: return
        val ids = activeSeries.participantIds
        if (ids.isEmpty()) return
        val font = smallFont()
        val cy = legendRect.y + legendRect.height * 0.5f
        val maxSlotW = (legendRect.width / ids.size.coerceAtLeast(1).toFloat()).coerceIn(66f, 150f)
        var lx = legendRect.x
        for (pid in ids) {
            if (lx + 24f > legendRect.x + legendRect.width) break
            val col = session.renderResources.playerColor(pid)
            drawPrimitives.fillRect(batch, white, lx, cy - 4f, 9f, 9f, col, alpha)
            drawPrimitives.strokeRect(batch, white, lx, cy - 4f, 9f, 9f, colors.line, alpha * 0.7f)
            val elimMark = if (activeSeries.eliminatedAtSteps.containsKey(pid)) " ×" else ""
            val name = drawPrimitives.ellipsize(font, session.playerDisplayName(pid, language) + elimMark, (maxSlotW - 18f).coerceAtLeast(24f))
            drawPrimitives.drawTextLeft(batch, font, name, lx + 12f, cy, colors.text, alpha)
            lx += maxSlotW
        }
    }

    private fun drawPlot(batch: Batch, white: TextureRegion, alpha: Float) {
        // Background well & border
        drawPrimitives.fillRect(batch, white, plotRect.x, plotRect.y, plotRect.width, plotRect.height, colors.well, alpha * 0.92f)
        drawPrimitives.strokeRect(batch, white, plotRect.x, plotRect.y, plotRect.width, plotRect.height, colors.line, alpha)

        val samples = activeSeries.samples
        val session = activeSession
        if (samples.isEmpty() || session == null) {
            drawPrimitives.drawTextCenter(
                batch, smallFont(), UiStrings.get("timeline.chart.empty", language),
                plotRect.x + plotRect.width * 0.5f, plotRect.y + plotRect.height * 0.5f, colors.dim, alpha,
            )
            return
        }

        val metric = selectedMetric
        var rawMax = 0L
        for (s in samples) {
            for (p in s.players) {
                val v = p.valueFor(metric)
                if (v > rawMax) rawMax = v
            }
        }
        val yMax = niceAxisCeil(rawMax)
        val minStep = samples.first().stepIndex
        val maxStep = samples.last().stepIndex
        val stepSpan = (maxStep - minStep).coerceAtLeast(1L).toDouble()

        val plotInnerLeft = plotRect.x + PLOT_INSET_X
        val plotInnerW = (plotRect.width - PLOT_INSET_X * 2f).coerceAtLeast(1f)
        val plotInnerBottom = plotRect.y + PLOT_INSET_Y
        val plotInnerH = (plotRect.height - PLOT_INSET_Y * 2f).coerceAtLeast(1f)

        // Horizontal reference grid lines + Y-axis labels aligned to the inset data-point vertical span
        val sFont = monoFont()
        for (tick in 0..3) {
            val frac = tick / 3.0f
            val gy = plotInnerBottom + plotInnerH * frac
            if (tick in 1..2) {
                drawPrimitives.fillRect(batch, white, plotRect.x + 1f, gy, plotRect.width - 2f, 1f, colors.hair, alpha * 0.75f)
            }
            val valAtTick = (yMax * frac.toDouble()).toLong()
            drawPrimitives.drawTextRight(
                batch, sFont, formatMetricAxisValue(metric, valAtTick),
                plotRect.x - 6f, gy, colors.dim, alpha,
            )
        }

        // X-axis timestamp ticks (start, mid, end)
        val xLabelY = plotRect.y - 10f
        val startSec = minStep / ReplayPlaybackController.TICKS_PER_SECOND
        val endSec = maxStep / ReplayPlaybackController.TICKS_PER_SECOND
        val midSec = ((minStep + maxStep) / 2L) / ReplayPlaybackController.TICKS_PER_SECOND
        drawPrimitives.drawTextLeft(batch, sFont, HudFormatters.formatClockMmSs(startSec), plotRect.x, xLabelY, colors.dim, alpha)
        if (maxStep > minStep) {
            drawPrimitives.drawTextCenter(batch, sFont, HudFormatters.formatClockMmSs(midSec), plotRect.x + plotRect.width * 0.5f, xLabelY, colors.dim, alpha)
            drawPrimitives.drawTextRight(batch, sFont, HudFormatters.formatClockMmSs(endSec), plotRect.x + plotRect.width, xLabelY, colors.dim, alpha)
        }

        fun xForStep(step: Long): Float {
            if (samples.size == 1 || maxStep <= minStep) return plotInnerLeft
            val f = ((step - minStep).toDouble() / stepSpan).toFloat().coerceIn(0f, 1f)
            return plotInnerLeft + f * plotInnerW
        }

        fun yForVal(value: Long): Float {
            val f = (value.toDouble() / yMax.toDouble()).toFloat().coerceIn(0f, 1f)
            return plotInnerBottom + f * plotInnerH
        }

        // Replay playhead indicator line
        val replayCtrl = session.replayController
        if (replayCtrl != null && maxStep > minStep) {
            val px = xForStep(replayCtrl.displayStep.coerceIn(minStep, maxStep))
            drawPrimitives.fillRect(batch, white, px - 0.5f, plotRect.y + 1f, 1.5f, plotRect.height - 2f, colors.amber, alpha * 0.65f)
        }

        // Draw each participant series via SpriteBatch rotated white-pixel segments (zero FBO / zero ShapeRenderer)
        val ids = activeSeries.participantIds
        for ((pIdx, pid) in ids.withIndex()) {
            val seatCol = session.renderResources.playerColor(pid)
            val plotPoints = buildPlayerPlotPoints(activeSeries, pIdx, metric)
            var prevX = 0f
            var prevY = 0f
            for (ptIdx in plotPoints.indices) {
                val (ptStep, ptVal) = plotPoints[ptIdx]
                val cx = xForStep(ptStep)
                val cy = yForVal(ptVal)
                if (ptIdx > 0) {
                    drawBatchedSegment(batch, white, prevX, prevY, cx, cy, LINE_THICKNESS, seatCol, alpha)
                }
                if (samples.size <= 32) {
                    drawPrimitives.fillRect(batch, white, cx - 1.5f, cy - 1.5f, 3f, 3f, seatCol, alpha)
                }
                prevX = cx
                prevY = cy
            }

            // Exact elimination step-function breakpoint marker ("×" cross)
            val markerPt = resolveEliminationMarkerPoint(activeSeries, pIdx, metric)
            if (markerPt != null) {
                val ex = xForStep(markerPt.first)
                val ey = yForVal(markerPt.second)
                drawCrossMarker(batch, white, ex, ey, ELIMINATION_CROSS_RADIUS, colors.foe, alpha)
                drawCrossMarker(batch, white, ex, ey, 3.0f, seatCol, alpha)
            }
        }

        // Interactive cursor line + bounded readout tooltip
        val hIdx = hoveredSampleIndex
        if (hIdx in samples.indices) {
            val sample = samples[hIdx]
            val hx = xForStep(sample.stepIndex)
            drawPrimitives.fillRect(batch, white, hx - 0.5f, plotRect.y + 1f, 1.5f, plotRect.height - 2f, colors.boneHi, alpha * 0.85f)
            for ((pIdx, pid) in ids.withIndex()) {
                val pt = sample.players.getOrNull(pIdx) ?: continue
                val py = yForVal(pt.valueFor(metric))
                val seatCol = session.renderResources.playerColor(pid)
                drawPrimitives.fillRect(batch, white, hx - 3f, py - 3f, 6f, 6f, colors.solid, alpha)
                drawPrimitives.fillRect(batch, white, hx - 2f, py - 2f, 4f, 4f, seatCol, alpha)
            }
            drawHoverTooltip(batch, white, session, sample, hx, alpha)
        }
    }

    private fun drawHoverTooltip(
        batch: Batch,
        white: TextureRegion,
        session: SandboxSession,
        sample: MatchTimelineSample,
        cursorX: Float,
        alpha: Float,
    ) {
        val metric = selectedMetric
        val sorted = sample.players.sortedByDescending { it.valueFor(metric) }
        val rowH = 15f
        val headH = 17f
        val pad = 6f
        val tipW = 166f.coerceAtMost(plotRect.width - 8f)
        val maxRows = ((plotRect.height - headH - pad * 2f) / rowH).toInt().coerceIn(1, sorted.size.coerceAtLeast(1))
        val tipH = headH + maxRows * rowH + pad * 2f
        val preferRight = cursorX + 10f + tipW <= plotRect.x + plotRect.width - 2f
        val tipX = (if (preferRight) cursorX + 8f else cursorX - tipW - 8f)
            .coerceIn(plotRect.x + 2f, plotRect.x + plotRect.width - tipW - 2f)
        val tipY = (plotRect.y + plotRect.height - tipH - 4f).coerceAtLeast(plotRect.y + 2f)

        drawPrimitives.fillRect(batch, white, tipX, tipY, tipW, tipH, colors.solid, alpha * 0.96f)
        drawPrimitives.strokeRect(batch, white, tipX, tipY, tipW, tipH, colors.amber, alpha)

        val sec = sample.stepIndex / ReplayPlaybackController.TICKS_PER_SECOND
        val header = "${HudFormatters.formatClockMmSs(sec)} · ${metricLabel(metric, language)}"
        val sFont = smallFont()
        val mFont = monoFont()
        val headCy = tipY + tipH - pad - headH * 0.5f
        drawPrimitives.drawTextLeft(batch, sFont, drawPrimitives.ellipsize(sFont, header, tipW - pad * 2f), tipX + pad, headCy, colors.amber, alpha)
        drawPrimitives.fillRect(batch, white, tipX + pad, tipY + tipH - pad - headH, tipW - pad * 2f, 1f, colors.hair, alpha)

        var ry = tipY + tipH - pad - headH - rowH * 0.5f
        for (i in 0 until maxRows) {
            val pt = sorted[i]
            val col = session.renderResources.playerColor(pt.playerId)
            drawPrimitives.fillRect(batch, white, tipX + pad, ry - 3.5f, 7f, 7f, col, alpha)
            val valText = formatMetricExactValue(metric, pt.valueFor(metric))
            val valW = drawPrimitives.measureWidth(mFont, valText)
            val nameMaxW = (tipW - pad * 2f - 12f - valW - 6f).coerceAtLeast(24f)
            val name = drawPrimitives.ellipsize(sFont, session.playerDisplayName(pt.playerId, language), nameMaxW)
            drawPrimitives.drawTextLeft(batch, sFont, name, tipX + pad + 10f, ry, colors.text, alpha)
            drawPrimitives.drawTextRight(batch, mFont, valText, tipX + tipW - pad, ry, colors.boneHi, alpha)
            ry -= rowH
        }
    }

    private fun drawBatchedSegment(
        batch: Batch,
        white: TextureRegion,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        thickness: Float,
        color: Color,
        alpha: Float,
    ) {
        val dx = x2 - x1
        val dy = y2 - y1
        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (len < 0.25f) return
        val angleDeg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
        batch.setColor(color.r, color.g, color.b, color.a * alpha)
        batch.draw(white, x1, y1 - thickness * 0.5f, 0f, thickness * 0.5f, len, thickness, 1f, 1f, angleDeg)
    }

    private fun drawCrossMarker(
        batch: Batch,
        white: TextureRegion,
        cx: Float,
        cy: Float,
        halfLen: Float,
        color: Color,
        alpha: Float,
    ) {
        drawBatchedSegment(batch, white, cx - halfLen, cy - halfLen, cx + halfLen, cy + halfLen, 1.8f, color, alpha)
        drawBatchedSegment(batch, white, cx - halfLen, cy + halfLen, cx + halfLen, cy - halfLen, 1.8f, color, alpha)
    }

    private fun commandFont(): BitmapFont = fontsProvider()?.command ?: fontsProvider()?.body ?: fallbackFontProvider()
    private fun smallFont(): BitmapFont = fontsProvider()?.small ?: fontsProvider()?.body ?: fallbackFontProvider()
    private fun monoFont(): BitmapFont = fontsProvider()?.countMono ?: smallFont()

    companion object {
        private const val LINE_THICKNESS: Float = 2.2f
        internal const val PLOT_INSET_X: Float = 7.0f
        internal const val PLOT_INSET_Y: Float = 7.0f
        internal const val ELIMINATION_CROSS_RADIUS: Float = 4.5f

        internal fun resolveEliminationValue(
            series: MatchTimelineSeries,
            playerIndex: Int,
            playerId: String,
            metric: MatchTimelineMetric,
        ): Long? {
            val elimStep = series.eliminatedAtSteps[playerId] ?: return null
            val bp = series.eliminationBreakpoints[playerId]
            if (bp != null) return bp.valueFor(metric)
            if (metric == MatchTimelineMetric.ARMY_VALUE || metric == MatchTimelineMetric.UNIT_COUNT) return 0L
            val postSample = series.samples.firstOrNull { it.stepIndex >= elimStep } ?: series.samples.lastOrNull()
            return postSample?.players?.getOrNull(playerIndex)?.valueFor(metric)
        }

        internal fun resolveEliminationMarkerPoint(
            series: MatchTimelineSeries,
            playerIndex: Int,
            metric: MatchTimelineMetric,
        ): Pair<Long, Long>? {
            val samples = series.samples
            if (samples.isEmpty()) return null
            val pid = series.participantIds.getOrNull(playerIndex) ?: return null
            val elimStep = series.eliminatedAtSteps[pid] ?: return null
            val minStep = samples.first().stepIndex
            val maxStep = samples.last().stepIndex
            if (elimStep !in minStep..maxStep) return null
            val elimVal = resolveEliminationValue(series, playerIndex, pid, metric) ?: return null
            return elimStep to elimVal
        }

        internal fun buildPlayerPlotPoints(
            series: MatchTimelineSeries,
            playerIndex: Int,
            metric: MatchTimelineMetric,
        ): List<Pair<Long, Long>> {
            val samples = series.samples
            if (samples.isEmpty()) return emptyList()
            val pid = series.participantIds.getOrNull(playerIndex) ?: return emptyList()
            val elimStep = series.eliminatedAtSteps[pid]
            val elimVal = if (elimStep != null) resolveEliminationValue(series, playerIndex, pid, metric) else null
            val out = ArrayList<Pair<Long, Long>>(samples.size + 2)
            var breakpointInserted = false
            var lastPreElimVal: Long? = null
            for (s in samples) {
                val pt = s.players.getOrNull(playerIndex) ?: continue
                val rawVal = pt.valueFor(metric)
                if (elimStep == null || elimVal == null || s.stepIndex < elimStep) {
                    out.add(s.stepIndex to rawVal)
                    lastPreElimVal = rawVal
                } else {
                    if (!breakpointInserted) {
                        val preVal = lastPreElimVal
                        if (preVal != null && preVal != elimVal) {
                            out.add(elimStep to preVal)
                        }
                        out.add(elimStep to elimVal)
                        breakpointInserted = true
                    }
                    if (s.stepIndex > elimStep) {
                        out.add(s.stepIndex to elimVal)
                    }
                }
            }
            if (elimStep != null && elimVal != null && !breakpointInserted) {
                val minStep = samples.first().stepIndex
                val maxStep = samples.last().stepIndex
                if (elimStep in minStep..maxStep) {
                    val preVal = lastPreElimVal
                    if (preVal != null && preVal != elimVal) {
                        out.add(elimStep to preVal)
                    }
                    out.add(elimStep to elimVal)
                }
            }
            return out
        }

        internal fun metricLabel(metric: MatchTimelineMetric, lang: UiLanguage): String = when (metric) {
            MatchTimelineMetric.TOTAL_INCOME -> UiStrings.get("timeline.metric.income", lang)
            MatchTimelineMetric.ARMY_VALUE -> UiStrings.get("timeline.metric.armyValue", lang)
            MatchTimelineMetric.KILL_VALUE -> UiStrings.get("timeline.metric.killValue", lang)
            MatchTimelineMetric.UNIT_COUNT -> UiStrings.get("timeline.metric.unitCount", lang)
        }

        internal fun niceAxisCeil(rawMax: Long): Long {
            if (rawMax <= 10L) return 10L
            val exp = kotlin.math.floor(kotlin.math.log10(rawMax.toDouble())).toInt()
            val pow10 = 10.0.pow(exp.toDouble())
            val norm = rawMax.toDouble() / pow10
            val nice = when {
                norm <= 1.0 -> 1.0
                norm <= 2.0 -> 2.0
                norm <= 5.0 -> 5.0
                else -> 10.0
            }
            return (nice * pow10).toLong().coerceAtLeast(10L)
        }

        internal fun formatMetricAxisValue(metric: MatchTimelineMetric, value: Long): String {
            val prefix = if (metric == MatchTimelineMetric.UNIT_COUNT) "" else "$"
            return when {
                value >= 1_000_000L -> "$prefix${"%.1f".format(java.util.Locale.ROOT, value / 1_000_000.0)}M"
                value >= 10_000L -> "$prefix${value / 1_000L}K"
                value >= 1_000L -> "$prefix${"%.1f".format(java.util.Locale.ROOT, value / 1_000.0)}K"
                else -> "$prefix$value"
            }
        }

        internal fun formatMetricExactValue(metric: MatchTimelineMetric, value: Long): String {
            val formatted = HudFormatters.formatGroupedLong(value)
            return if (metric == MatchTimelineMetric.UNIT_COUNT) formatted else "$$formatted"
        }
    }
}
