package com.rustedwarfare.reforge.client.replay

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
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
import com.rustedwarfare.reforge.client.hud.DrawnAction
import com.rustedwarfare.reforge.client.hud.HudDrawPrimitives
import com.rustedwarfare.reforge.client.hud.HudFormatters
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.client.session.pollReplayScrubDebounce

/**
 * Compact constructivist in-game replay playback control bar (`ENG-P041-001` / `ADR-031 §8`):
 * - Sits at the bottom-center of the battlefield avoiding `DisplaySafeInsets`, right sidebar,
 *   message feed, and top sub-world switch bar;
 * - Provides Play/Pause, `-10s / +10s` relative jumps, interactive timeline scrubber (live preview
 *   + release / `120ms` idle debounce commit), `0.5× / 1× / 2× / 4× / 8×` speed selector, and
 *   omniscient / per-seat fog perspective cycling;
 * - Reserves frontier hooks for `ENG-P041-002` (timeline chart) and `ENG-P041-003` (director/cinema).
 */
internal class HudReplayControlBar(
    private val skin: Skin,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
    private val onTogglePause: () -> Unit,
    private val onSelectSpeed: (ReplaySpeed) -> Unit,
    private val onJumpRelativeSeconds: (Int) -> Unit,
    private val onScrubEnded: (Long) -> Unit,
    private val onDebouncedSeekApplied: () -> Unit = {},
    private val onDebouncedSeek: ((Long) -> Unit)? = null,
    private val onCyclePerspective: (reverse: Boolean) -> Unit,
    private val onToggleTimelineChart: (() -> Unit)? = null,
    private val isTimelineChartOpen: () -> Boolean = { false },
    private val onToggleDirectorDrawer: (() -> Unit)? = null,
    private val isDirectorActive: () -> Boolean = { false },
    private val onToggleCinemaMode: (() -> Unit)? = null,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : Group() {
    private val colors: UiThemeColors get() = themeProvider.currentTheme().colors
    private val drawPrimitives = HudDrawPrimitives()

    private var activeSession: SandboxSession? = null
    private var pausedState: Boolean = false
    private var language: UiLanguage = UiLanguage.ZH
    private val barRect = Rectangle()
    private val trackRect = Rectangle()

    private var activeScrubPointer: Int = -1
    private var visibleBar: Boolean = false

    val barTopY: Float get() = if (visibleBar) barRect.y + barRect.height else 0f

    private inner class BarButton(
        val id: String,
        private val onClick: () -> Unit,
        private val onRightClick: (() -> Unit)? = null,
    ) : Actor() {
        var hovered: Boolean = false
            private set
        var label: String = ""
        var active: Boolean = false

        init {
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (pointer != 0 || (button != Input.Buttons.LEFT && button != Input.Buttons.RIGHT)) return false
                    event.stop()
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != 0) return
                    event.stop()
                    if (!event.isTouchFocusCancel && x in 0f..width && y in 0f..height) {
                        if (button == Input.Buttons.RIGHT && onRightClick != null) onRightClick.invoke()
                        else if (button == Input.Buttons.LEFT) onClick()
                    }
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
            val bg = when {
                active -> colors.value
                hovered -> colors.cellHover
                else -> colors.cell
            }
            val fg = if (active) colors.well else colors.text
            val border = if (active) colors.rust else colors.line
            drawPrimitives.fillRect(batch, white, x, y, width, height, bg, parentAlpha)
            drawPrimitives.strokeRect(batch, white, x, y, width, height, border, parentAlpha)
            val font = smallFont()
            val text = drawPrimitives.ellipsize(font, label, (width - 6f).coerceAtLeast(12f))
            drawPrimitives.drawTextCenter(batch, font, text, x + width * 0.5f, y + height * 0.5f, fg, parentAlpha)
        }
    }

    private val scrubberActor = Actor().apply {
        addListener(object : InputListener() {
            private fun stepAt(localX: Float): Long {
                val ctrl = activeSession?.replayController ?: return 0L
                val frac = (localX / width.coerceAtLeast(1f)).coerceIn(0f, 1f)
                return ctrl.stepForFraction(frac)
            }

            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (button != Input.Buttons.LEFT || activeScrubPointer != -1) return false
                val ctrl = activeSession?.replayController ?: return false
                activeScrubPointer = pointer
                ctrl.beginScrub(stepAt(x), clockMillis())
                event.stop()
                return true
            }

            override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                if (pointer != activeScrubPointer) return
                val ctrl = activeSession?.replayController ?: return
                ctrl.updateScrub(stepAt(x), clockMillis())
                event.stop()
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (pointer != activeScrubPointer) return
                activeScrubPointer = -1
                event.stop()
                val ctrl = activeSession?.replayController ?: return
                if (event.isTouchFocusCancel) {
                    ctrl.cancelScrub()
                } else {
                    onScrubEnded(stepAt(x))
                }
            }
        })
    }

    private val btnPlayPause = BarButton("replay-play-pause", onClick = onTogglePause)
    private val btnBack10 = BarButton("replay-back-10s", onClick = { onJumpRelativeSeconds(-ReplayPlaybackController.RELATIVE_JUMP_SECONDS) })
    private val btnFwd10 = BarButton("replay-fwd-10s", onClick = { onJumpRelativeSeconds(ReplayPlaybackController.RELATIVE_JUMP_SECONDS) })
    private val speedButtons = ReplaySpeed.entries.map { spd ->
        BarButton("replay-speed-${spd.name.lowercase()}", onClick = { onSelectSpeed(spd) })
    }
    private val btnPerspective = BarButton(
        "replay-perspective",
        onClick = { onCyclePerspective(false) },
        onRightClick = { onCyclePerspective(true) },
    )
    private val btnChartToggle = BarButton("replay-chart-toggle", onClick = { onToggleTimelineChart?.invoke() })
    private val btnDirectorToggle = BarButton("replay-director-toggle", onClick = { onToggleDirectorDrawer?.invoke() })
    private val btnCinemaToggle = BarButton("replay-cinema-toggle", onClick = { onToggleCinemaMode?.invoke() })

    init {
        isTransform = false
        touchable = Touchable.childrenOnly
        isVisible = false
        addActor(scrubberActor)
        addActor(btnPlayPause)
        addActor(btnBack10)
        addActor(btnFwd10)
        speedButtons.forEach(::addActor)
        addActor(btnPerspective)
        addActor(btnChartToggle)
        addActor(btnDirectorToggle)
        addActor(btnCinemaToggle)
    }

    fun cancelActivePresses() {
        activeScrubPointer = -1
        activeSession?.replayController?.cancelScrub()
    }

    override fun act(delta: Float) {
        super.act(delta)
        if (!visibleBar) return
        val session = activeSession ?: return
        val nowMs = clockMillis()
        if (onDebouncedSeek != null) {
            onDebouncedSeek.invoke(nowMs)
            return
        }
        try {
            val result = session.pollReplayScrubDebounce(nowMs)
            if (result != null) {
                onDebouncedSeekApplied()
            }
        } catch (_: com.rustedwarfare.reforge.core.sim.replay.ReplayFailure) {
            cancelActivePresses()
        }
    }

    fun update(
        visible: Boolean,
        session: SandboxSession?,
        simPaused: Boolean,
        sidebarLeft: Float,
        safeInsets: DisplaySafeInsets,
        lang: UiLanguage,
    ) {
        val ctrl = session?.replayController
        if (!visible || session == null || ctrl == null) {
            visibleBar = false
            isVisible = false
            touchable = Touchable.disabled
            activeSession = null
            barRect.set(0f, 0f, 0f, 0f)
            return
        }
        visibleBar = true
        isVisible = true
        touchable = Touchable.childrenOnly
        activeSession = session
        pausedState = simPaused
        language = lang

        val safeLeft = safeInsets.left.coerceAtLeast(0f)
        val safeBottom = safeInsets.bottom.coerceAtLeast(0f)
        val margin = UiTokens.SCREEN_MARGIN
        val availW = (sidebarLeft - safeLeft - margin * 2f).coerceAtLeast(360f)
        val barW = minOf(730f, availW)
        val barH = BAR_HEIGHT
        val barX = safeLeft + margin + (availW - barW) * 0.5f
        val barY = safeBottom + 10f
        barRect.set(barX, barY, barW, barH)

        // Row 1 (top): Timeline scrubber + right-aligned time/step readout
        val padX = 10f
        val timeColW = 148f
        val trackY = barY + barH - 22f
        val trackW = (barW - padX * 2f - timeColW - 8f).coerceAtLeast(120f)
        trackRect.set(barX + padX, trackY, trackW, 14f)
        scrubberActor.setBounds(trackRect.x - 4f, trackRect.y - 4f, trackRect.width + 8f, trackRect.height + 8f)
        scrubberActor.isVisible = true
        scrubberActor.touchable = Touchable.enabled

        // Row 2 (bottom): Playback buttons + 5 speeds + perspective pill (+ optional stubs)
        val rowY = barY + 6f
        val btnH = 24f
        var cx = barX + padX
        val gap = 4f

        btnPlayPause.label = UiStrings.get(if (simPaused || ctrl.ended) "replay.bar.play" else "replay.bar.pause", lang)
        btnPlayPause.active = simPaused
        btnPlayPause.setBounds(cx, rowY, 52f, btnH)
        cx += 52f + gap

        btnBack10.label = UiStrings.get("replay.bar.back10", lang)
        btnBack10.setBounds(cx, rowY, 40f, btnH)
        cx += 40f + gap

        btnFwd10.label = UiStrings.get("replay.bar.fwd10", lang)
        btnFwd10.setBounds(cx, rowY, 40f, btnH)
        cx += 40f + 10f

        for ((i, spd) in ReplaySpeed.entries.withIndex()) {
            val btn = speedButtons[i]
            btn.label = spd.label
            btn.active = ctrl.speed == spd
            val sw = if (spd == ReplaySpeed.HALF) 38f else 30f
            btn.setBounds(cx, rowY, sw, btnH)
            cx += sw + 3f
        }
        cx += 7f

        val viewPid = session.spectatorViewPlayerId
        btnPerspective.label = if (viewPid == null) {
            UiStrings.get("replay.bar.allView", lang)
        } else {
            session.playerDisplayName(viewPid, lang)
        }
        btnPerspective.active = viewPid != null

        val showChartBtn = onToggleTimelineChart != null
        val showDirectorBtn = onToggleDirectorDrawer != null
        val showCinemaBtn = onToggleCinemaMode != null
        val rightExtrasW = (if (showChartBtn) 48f else 0f) +
            (if (showDirectorBtn) 48f else 0f) +
            (if (showCinemaBtn) 48f else 0f)
        val perspW = (barX + barW - padX - cx - rightExtrasW).coerceIn(58f, 108f)
        btnPerspective.setBounds(cx, rowY, perspW, btnH)

        var rx = barX + barW - padX
        btnCinemaToggle.isVisible = showCinemaBtn
        btnCinemaToggle.touchable = if (showCinemaBtn) Touchable.enabled else Touchable.disabled
        if (showCinemaBtn) {
            rx -= 44f
            btnCinemaToggle.label = UiStrings.get("replay.bar.cinema", lang)
            btnCinemaToggle.active = false
            btnCinemaToggle.setBounds(rx, rowY, 44f, btnH)
            rx -= 4f
        }
        btnDirectorToggle.isVisible = showDirectorBtn
        btnDirectorToggle.touchable = if (showDirectorBtn) Touchable.enabled else Touchable.disabled
        if (showDirectorBtn) {
            rx -= 44f
            btnDirectorToggle.label = UiStrings.get("replay.bar.director", lang)
            btnDirectorToggle.active = isDirectorActive()
            btnDirectorToggle.setBounds(rx, rowY, 44f, btnH)
            rx -= 4f
        }
        btnChartToggle.isVisible = showChartBtn
        btnChartToggle.touchable = if (showChartBtn) Touchable.enabled else Touchable.disabled
        if (showChartBtn) {
            rx -= 44f
            btnChartToggle.label = UiStrings.get("replay.bar.chart", lang)
            btnChartToggle.active = isTimelineChartOpen()
            btnChartToggle.setBounds(rx, rowY, 44f, btnH)
        }
    }

    fun containsPoint(stageX: Float, stageY: Float): Boolean =
        visibleBar && barRect.contains(stageX, stageY)

    fun barBoundsForTest(): Rectangle = Rectangle(barRect)

    fun drawnActions(): List<DrawnAction> {
        if (!visibleBar) return emptyList()
        val out = ArrayList<DrawnAction>(12)
        out += DrawnAction(btnPlayPause.id, btnPlayPause, btnPlayPause.label, enabled = true)
        out += DrawnAction(btnBack10.id, btnBack10, btnBack10.label, enabled = true)
        out += DrawnAction(btnFwd10.id, btnFwd10, btnFwd10.label, enabled = true)
        for (btn in speedButtons) out += DrawnAction(btn.id, btn, btn.label, enabled = true)
        out += DrawnAction(btnPerspective.id, btnPerspective, btnPerspective.label, enabled = true)
        if (btnChartToggle.isVisible) out += DrawnAction(btnChartToggle.id, btnChartToggle, btnChartToggle.label, enabled = true)
        if (btnDirectorToggle.isVisible) out += DrawnAction(btnDirectorToggle.id, btnDirectorToggle, btnDirectorToggle.label, enabled = true)
        if (btnCinemaToggle.isVisible) out += DrawnAction(btnCinemaToggle.id, btnCinemaToggle, btnCinemaToggle.label, enabled = true)
        out += DrawnAction("replay-scrubber", scrubberActor, "Scrubber", enabled = true)
        return out
    }

    override fun hit(x: Float, y: Float, touchable: Boolean): Actor? {
        if (!visibleBar || !barRect.contains(x, y)) return null
        return super.hit(x, y, touchable) ?: this
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        if (!visibleBar) return
        val ctrl = activeSession?.replayController ?: return
        val white = skin.getRegion("white")
        val orig = batch.packedColor
        val alpha = parentAlpha * color.a

        drawPrimitives.fillRect(batch, white, barRect.x, barRect.y, barRect.width, barRect.height, colors.solid, alpha * 0.95f)
        drawPrimitives.strokeRect(batch, white, barRect.x, barRect.y, barRect.width, barRect.height, colors.line, alpha)
        drawPrimitives.fillRect(batch, white, barRect.x, barRect.y + barRect.height - 2f, barRect.width, 2f, colors.rust, alpha)

        // Draw timeline track, hot anchor markers, progress fill, and thumb
        val trackMidY = trackRect.y + trackRect.height * 0.5f
        val railH = 4f
        drawPrimitives.fillRect(batch, white, trackRect.x, trackMidY - railH * 0.5f, trackRect.width, railH, colors.well, alpha)
        val frac = ctrl.progressFraction
        val fillW = trackRect.width * frac
        drawPrimitives.fillRect(batch, white, trackRect.x, trackMidY - railH * 0.5f, fillW, railH, colors.bone, alpha)

        val span = (ctrl.lastStep - ctrl.minSeekStep).coerceAtLeast(1L).toDouble()
        for (anchorStep in ctrl.hotAnchorSteps()) {
            val af = ((anchorStep - ctrl.minSeekStep).toDouble() / span).toFloat().coerceIn(0f, 1f)
            drawPrimitives.fillRect(batch, white, trackRect.x + trackRect.width * af - 1f, trackMidY - 4f, 2f, 8f, colors.amber, alpha * 0.75f)
        }

        val thumbX = (trackRect.x + fillW - 4f).coerceIn(trackRect.x, trackRect.x + trackRect.width - 8f)
        drawPrimitives.fillRect(batch, white, thumbX, trackMidY - 6f, 8f, 12f, if (ctrl.isScrubbing) colors.rust else colors.boneHi, alpha)

        // Time / Step readout right of track
        val curSec = ctrl.displayStep / ReplayPlaybackController.TICKS_PER_SECOND
        val totalSec = ctrl.lastStep / ReplayPlaybackController.TICKS_PER_SECOND
        val timeText = "${HudFormatters.formatClockMmSs(curSec)} / ${HudFormatters.formatClockMmSs(totalSec)}"
        drawPrimitives.drawTextRight(
            batch, monoFont(), timeText,
            barRect.x + barRect.width - 10f, trackMidY,
            if (ctrl.isScrubbing) colors.amber else colors.text, alpha,
        )

        // Floating preview tooltip above thumb while scrubbing
        if (ctrl.isScrubbing) {
            val previewLabel = "${HudFormatters.formatClockMmSs(curSec)} · ${UiStrings.format("replay.bar.stepFormat", "N" to ctrl.scrubPreviewStep, language = language)}"
            val tipFont = smallFont()
            val tipW = drawPrimitives.measureWidth(tipFont, previewLabel) + 14f
            val tipH = 20f
            val tipX = (thumbX + 4f - tipW * 0.5f).coerceIn(barRect.x, barRect.x + barRect.width - tipW)
            val tipY = barRect.y + barRect.height + 4f
            drawPrimitives.fillRect(batch, white, tipX, tipY, tipW, tipH, colors.solid, alpha)
            drawPrimitives.strokeRect(batch, white, tipX, tipY, tipW, tipH, colors.amber, alpha)
            drawPrimitives.drawTextCenter(batch, tipFont, previewLabel, tipX + tipW * 0.5f, tipY + tipH * 0.5f, colors.amber, alpha)
        }

        batch.packedColor = orig
        super.draw(batch, parentAlpha)
    }

    private fun smallFont(): BitmapFont = fontsProvider()?.small ?: fontsProvider()?.body ?: fallbackFontProvider()
    private fun monoFont(): BitmapFont = fontsProvider()?.countMono ?: smallFont()

    companion object {
        const val BAR_HEIGHT: Float = 58f
    }
}
