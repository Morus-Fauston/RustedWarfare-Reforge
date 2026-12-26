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
import com.rustedwarfare.reforge.client.input.KeyBindAction
import com.rustedwarfare.reforge.client.input.KeyBindings
import java.util.Locale

/**
 * Compact expandable director keyframe drawer above [HudReplayControlBar]:
 * - Houses independent "Director Follow" toggle, "Cinema Mode (F10)" toggle, and "Hide Map Text"
 *   checkbox;
 * - Provides `+ Record Keyframe`, `Prev / Next Keyframe`, `spline | cut | hold` transition mode
 *   selection, `Delete Keyframe`, `Export .cam.json`, and clickable keyframe list rows.
 */
internal class HudReplayDirectorDrawer(
    private val skin: Skin,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
    private val onAddKeyframe: () -> Unit,
    private val onPrevKeyframe: () -> Unit,
    private val onNextKeyframe: () -> Unit,
    private val onSelectMode: (DirectorTransitionMode) -> Unit,
    private val onDeleteKeyframe: () -> Unit,
    private val onToggleFollow: () -> Unit,
    private val onToggleCinema: () -> Unit,
    private val onToggleHideMapText: () -> Unit,
    private val onExportCam: () -> Unit,
    private val onJumpToKeyframe: (DirectorKeyframe) -> Unit,
    private val onCloseRequested: () -> Unit,
    private val isSidecarOverwriteProtected: () -> Boolean = { false },
    private val onResetProtectedSidecar: () -> Unit = {},
) : Group() {
    private val colors: UiThemeColors get() = themeProvider.currentTheme().colors
    private val drawPrimitives = HudDrawPrimitives()

    private var visibleDrawer: Boolean = false
    private var language: UiLanguage = UiLanguage.ZH
    private var currentStep: Long = 0L
    private var track: ReplayDirectorTrack = ReplayDirectorTrack.EMPTY
    private var followEnabled: Boolean = false
    private var hideMapText: Boolean = false
    private var statusNotice: String? = null
    private var scrollOffset: Int = 0
    private var resolvedEmptyHint: String = ""

    private val panelRect = Rectangle()
    private val listRect = Rectangle()

    private inner class DrawerButton(
        val id: String,
        private val onClick: () -> Unit,
    ) : Actor() {
        var hovered: Boolean = false
            private set
        var label: String = ""
        var active: Boolean = false
        var enabledState: Boolean = true

        init {
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (!enabledState || pointer != 0 || button != Input.Buttons.LEFT) return false
                    event.stop()
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != 0) return
                    event.stop()
                    if (enabledState && !event.isTouchFocusCancel && x in 0f..width && y in 0f..height) onClick()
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
                !enabledState -> colors.well
                active -> colors.value
                hovered -> colors.cellHover
                else -> colors.cell
            }
            val fg = when {
                !enabledState -> colors.dim
                active -> colors.well
                else -> colors.text
            }
            val border = if (active && enabledState) colors.rust else colors.line
            drawPrimitives.fillRect(batch, white, x, y, width, height, bg, parentAlpha)
            drawPrimitives.strokeRect(batch, white, x, y, width, height, border, parentAlpha)
            val font = smallFont()
            val text = drawPrimitives.ellipsize(font, label, (width - 8f).coerceAtLeast(16f))
            drawPrimitives.drawTextCenter(batch, font, text, x + width * 0.5f, y + height * 0.5f, fg, parentAlpha)
        }
    }

    private val btnFollow = DrawerButton("director-follow-toggle", onToggleFollow)
    private val btnCinema = DrawerButton("director-cinema-toggle", onToggleCinema)
    private val btnHideMapText = DrawerButton("director-hide-maptext-toggle", onToggleHideMapText)
    private val btnResetProtectedCam = DrawerButton("director-reset-protected-cam", onResetProtectedSidecar)
    private val btnExportCam = DrawerButton("director-export-cam", onExportCam)
    private val btnClose = DrawerButton("director-close", onCloseRequested)

    private val btnAddKf = DrawerButton("director-add-kf", onAddKeyframe)
    private val btnPrevKf = DrawerButton("director-prev-kf", onPrevKeyframe)
    private val btnNextKf = DrawerButton("director-next-kf", onNextKeyframe)
    private val btnModeSpline = DrawerButton("director-mode-spline") { onSelectMode(DirectorTransitionMode.SPLINE) }
    private val btnModeCut = DrawerButton("director-mode-cut") { onSelectMode(DirectorTransitionMode.CUT) }
    private val btnModeHold = DrawerButton("director-mode-hold") { onSelectMode(DirectorTransitionMode.HOLD) }
    private val btnDeleteKf = DrawerButton("director-delete-kf", onDeleteKeyframe)

    private val listHitActor = Actor().apply {
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (button != Input.Buttons.LEFT) return false
                val rowIdx = ((height - y) / ROW_HEIGHT).toInt()
                val kf = track.keyframes.getOrNull(scrollOffset + rowIdx)
                if (kf != null) onJumpToKeyframe(kf)
                event.stop()
                return true
            }

            override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float): Boolean {
                val maxScroll = (track.keyframes.size - VISIBLE_ROWS).coerceAtLeast(0)
                val delta = if (amountY > 0f) 1 else if (amountY < 0f) -1 else 0
                scrollOffset = (scrollOffset + delta).coerceIn(0, maxScroll)
                return true
            }
        })
    }

    init {
        isTransform = false
        touchable = Touchable.childrenOnly
        isVisible = false
        addActor(listHitActor)
        listOf(
            btnFollow, btnCinema, btnHideMapText, btnResetProtectedCam, btnExportCam, btnClose,
            btnAddKf, btnPrevKf, btnNextKf, btnModeSpline, btnModeCut, btnModeHold, btnDeleteKf,
        ).forEach(::addActor)
    }

    fun setStatusNotice(text: String?) {
        statusNotice = text
    }

    fun containsPoint(stageX: Float, stageY: Float): Boolean =
        visibleDrawer && panelRect.contains(stageX, stageY)

    fun panelBoundsForTest(): Rectangle = Rectangle(panelRect)

    internal fun resolvedEmptyHintForTest(): String = resolvedEmptyHint

    fun update(
        visible: Boolean,
        track: ReplayDirectorTrack,
        currentStep: Long,
        followEnabled: Boolean,
        hideMapText: Boolean,
        sidebarLeft: Float,
        replayBarTopY: Float,
        stageHeight: Float,
        safeInsets: DisplaySafeInsets,
        lang: UiLanguage,
        keyBindings: KeyBindings = KeyBindings.DEFAULT,
    ) {
        if (!visible) {
            visibleDrawer = false
            isVisible = false
            touchable = Touchable.disabled
            panelRect.set(0f, 0f, 0f, 0f)
            return
        }
        visibleDrawer = true
        isVisible = true
        touchable = Touchable.childrenOnly
        this.track = track
        this.currentStep = currentStep
        this.followEnabled = followEnabled
        this.hideMapText = hideMapText
        this.language = lang

        val safeLeft = safeInsets.left.coerceAtLeast(0f)
        val safeTop = safeInsets.top.coerceAtLeast(0f)
        val margin = UiTokens.SCREEN_MARGIN
        val availW = (sidebarLeft - safeLeft - margin * 2f).coerceAtLeast(460f)
        val w = minOf(720f, availW)
        val maxH = (stageHeight - safeTop - replayBarTopY - 72f).coerceAtLeast(180f)
        val h = minOf(222f, maxH)
        val x = safeLeft + margin + (availW - w) * 0.5f
        val y = (replayBarTopY + 8f).coerceAtLeast(safeInsets.bottom + 72f)
        panelRect.set(x, y, w, h)

        val padX = 12f
        val headerY = y + h - 28f
        val btnH = 22f

        // Header right buttons (right to left)
        var rx = x + w - padX
        btnClose.label = UiStrings.get("timeline.chart.close", lang)
        btnClose.setBounds(rx - 44f, headerY + 3f, 44f, btnH); rx -= 48f

        btnExportCam.label = UiStrings.get("director.exportCam", lang)
        btnExportCam.enabledState = !track.isEmpty
        btnExportCam.setBounds(rx - 72f, headerY + 3f, 72f, btnH); rx -= 76f

        val overwriteProtected = isSidecarOverwriteProtected()
        btnResetProtectedCam.isVisible = overwriteProtected
        btnResetProtectedCam.enabledState = overwriteProtected
        if (overwriteProtected) {
            btnResetProtectedCam.label = UiStrings.get("director.resetProtectedCam", lang)
            btnResetProtectedCam.setBounds(rx - 72f, headerY + 3f, 72f, btnH); rx -= 76f
        } else {
            btnResetProtectedCam.setBounds(0f, 0f, 0f, 0f)
        }

        btnHideMapText.label = UiStrings.get(if (hideMapText) "director.hideMapText.on" else "director.hideMapText.off", lang)
        btnHideMapText.active = hideMapText
        btnHideMapText.setBounds(rx - 96f, headerY + 3f, 96f, btnH); rx -= 100f

        val cinemaChord = keyBindings.chordOf(KeyBindAction.REPLAY_TOGGLE_CINEMA_MODE)
        btnCinema.label = if (cinemaChord.isUnbound) {
            UiStrings.get("replay.bar.cinema", lang)
        } else {
            UiStrings.format("director.cinemaMode", "KEY" to cinemaChord.shortBadgeLabel(lang), language = lang)
        }
        btnCinema.setBounds(rx - 86f, headerY + 3f, 86f, btnH); rx -= 90f

        val addKfBadge = keyBindings.badgeOf(KeyBindAction.REPLAY_DIRECTOR_ADD_KEYFRAME, lang)
        resolvedEmptyHint = UiStrings.format("director.emptyHint", "KEY" to addKfBadge, language = lang)

        btnFollow.label = UiStrings.get(if (followEnabled) "director.follow.on" else "director.follow.off", lang)
        btnFollow.active = followEnabled
        btnFollow.enabledState = !track.isEmpty
        btnFollow.setBounds(rx - 84f, headerY + 3f, 84f, btnH)

        // Row 2: Keyframe editing controls
        val toolY = headerY - 28f
        var tx = x + padX
        val gap = 5f
        val kfAtCur = track.keyframeAt(currentStep)
        btnAddKf.label = UiStrings.get(if (kfAtCur != null) "director.updateKf" else "director.addKf", lang)
        btnAddKf.setBounds(tx, toolY, 108f, btnH); tx += 108f + gap

        btnPrevKf.label = UiStrings.get("director.prevKf", lang)
        btnPrevKf.enabledState = track.previousKeyframeBefore(currentStep) != null
        btnPrevKf.setBounds(tx, toolY, 64f, btnH); tx += 64f + gap

        btnNextKf.label = UiStrings.get("director.nextKf", lang)
        btnNextKf.enabledState = track.nextKeyframeAfter(currentStep) != null
        btnNextKf.setBounds(tx, toolY, 64f, btnH); tx += 64f + 12f

        val activeMode = kfAtCur?.transitionMode
        btnModeSpline.label = UiStrings.get("director.mode.spline", lang)
        btnModeSpline.active = activeMode == DirectorTransitionMode.SPLINE
        btnModeSpline.enabledState = kfAtCur != null
        btnModeSpline.setBounds(tx, toolY, 62f, btnH); tx += 62f + 4f

        btnModeCut.label = UiStrings.get("director.mode.cut", lang)
        btnModeCut.active = activeMode == DirectorTransitionMode.CUT
        btnModeCut.enabledState = kfAtCur != null
        btnModeCut.setBounds(tx, toolY, 56f, btnH); tx += 56f + 4f

        btnModeHold.label = UiStrings.get("director.mode.hold", lang)
        btnModeHold.active = activeMode == DirectorTransitionMode.HOLD
        btnModeHold.enabledState = kfAtCur != null
        btnModeHold.setBounds(tx, toolY, 56f, btnH); tx += 56f + 10f

        btnDeleteKf.label = UiStrings.get("director.deleteKf", lang)
        btnDeleteKf.enabledState = kfAtCur != null
        val delW = (x + w - padX - tx).coerceIn(52f, 76f)
        btnDeleteKf.setBounds(x + w - padX - delW, toolY, delW, btnH)

        // Keyframe list region
        val listTop = toolY - 8f
        val listBottom = y + 8f
        listRect.set(x + padX, listBottom, w - padX * 2f, (listTop - listBottom).coerceAtLeast(48f))
        listHitActor.setBounds(listRect.x, listRect.y, listRect.width, listRect.height)
        val maxScroll = (track.keyframes.size - VISIBLE_ROWS).coerceAtLeast(0)
        scrollOffset = scrollOffset.coerceIn(0, maxScroll)
    }

    fun drawnActions(): List<DrawnAction> {
        if (!visibleDrawer) return emptyList()
        val buttons = buildList {
            add(btnFollow)
            add(btnCinema)
            add(btnHideMapText)
            if (btnResetProtectedCam.isVisible) add(btnResetProtectedCam)
            add(btnExportCam)
            add(btnClose)
            add(btnAddKf)
            add(btnPrevKf)
            add(btnNextKf)
            add(btnModeSpline)
            add(btnModeCut)
            add(btnModeHold)
            add(btnDeleteKf)
        }
        return buttons.map { DrawnAction(it.id, it, it.label, enabled = it.enabledState) }
    }

    override fun hit(x: Float, y: Float, touchable: Boolean): Actor? {
        if (!visibleDrawer || !panelRect.contains(x, y)) return null
        return super.hit(x, y, touchable) ?: this
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        if (!visibleDrawer) return
        val white = skin.getRegion("white")
        val orig = batch.packedColor
        val alpha = parentAlpha * color.a

        drawPrimitives.fillRect(batch, white, panelRect.x, panelRect.y, panelRect.width, panelRect.height, colors.solid, alpha * 0.95f)
        drawPrimitives.strokeRect(batch, white, panelRect.x, panelRect.y, panelRect.width, panelRect.height, colors.line, alpha)
        drawPrimitives.fillRect(batch, white, panelRect.x, panelRect.y + panelRect.height - 2f, panelRect.width, 2f, colors.rust, alpha)

        val titleY = panelRect.y + panelRect.height - 14f
        val titleMaxW = (btnFollow.x - panelRect.x - 18f).coerceAtLeast(80f)
        val titleText = drawPrimitives.ellipsize(
            commandFont(),
            statusNotice ?: UiStrings.get("director.title", language),
            titleMaxW,
        )
        drawPrimitives.drawTextLeft(batch, commandFont(), titleText, panelRect.x + 12f, titleY, if (statusNotice != null) colors.amber else colors.boneHi, alpha)

        // Keyframe table background
        drawPrimitives.fillRect(batch, white, listRect.x, listRect.y, listRect.width, listRect.height, colors.well, alpha * 0.9f)
        drawPrimitives.strokeRect(batch, white, listRect.x, listRect.y, listRect.width, listRect.height, colors.line, alpha)

        val sFont = smallFont()
        val mFont = monoFont()
        if (track.isEmpty) {
            val hintText = resolvedEmptyHint.ifEmpty {
                UiStrings.format(
                    "director.emptyHint",
                    "KEY" to KeyBindings.DEFAULT.badgeOf(KeyBindAction.REPLAY_DIRECTOR_ADD_KEYFRAME, language),
                    language = language,
                )
            }
            drawPrimitives.drawTextCenter(
                batch, sFont, hintText,
                listRect.x + listRect.width * 0.5f, listRect.y + listRect.height * 0.5f, colors.dim, alpha,
            )
        } else {
            val end = minOf(track.keyframes.size, scrollOffset + VISIBLE_ROWS)
            var rowTop = listRect.y + listRect.height
            for (i in scrollOffset until end) {
                val kf = track.keyframes[i]
                val rowY = rowTop - ROW_HEIGHT
                if (rowY < listRect.y - 1f) break
                val isCurrent = kf.stepIndex == currentStep
                if (isCurrent) {
                    drawPrimitives.fillRect(batch, white, listRect.x + 1f, rowY, listRect.width - 2f, ROW_HEIGHT, colors.cellHover, alpha)
                    drawPrimitives.fillRect(batch, white, listRect.x + 1f, rowY, 3f, ROW_HEIGHT, colors.rust, alpha)
                }
                drawPrimitives.fillRect(batch, white, listRect.x + 1f, rowY, listRect.width - 2f, 1f, colors.hair, alpha)
                val cy = rowY + ROW_HEIGHT * 0.5f
                val sec = kf.stepIndex / ReplayPlaybackController.TICKS_PER_SECOND
                val idxStr = "#${i + 1}"
                val timeStr = "${HudFormatters.formatClockMmSs(sec)} (S${kf.stepIndex})"
                val posStr = "${kf.worldId} · (${kf.x.toInt()}, ${kf.y.toInt()}) · ${"%.2f".format(Locale.ROOT, kf.zoom)}x"
                val modeStr = when (kf.transitionMode) {
                    DirectorTransitionMode.SPLINE -> UiStrings.get("director.mode.spline", language)
                    DirectorTransitionMode.CUT -> UiStrings.get("director.mode.cut", language)
                    DirectorTransitionMode.HOLD -> UiStrings.get("director.mode.hold", language)
                }
                val modeCol = when (kf.transitionMode) {
                    DirectorTransitionMode.SPLINE -> colors.bone
                    DirectorTransitionMode.CUT -> colors.rust
                    DirectorTransitionMode.HOLD -> colors.amber
                }
                drawPrimitives.drawTextLeft(batch, mFont, idxStr, listRect.x + 10f, cy, colors.dim, alpha)
                drawPrimitives.drawTextLeft(batch, mFont, timeStr, listRect.x + 42f, cy, if (isCurrent) colors.boneHi else colors.text, alpha)
                val posMaxW = (listRect.width - 245f).coerceAtLeast(100f)
                drawPrimitives.drawTextLeft(batch, sFont, drawPrimitives.ellipsize(sFont, posStr, posMaxW), listRect.x + 165f, cy, colors.dim, alpha)
                drawPrimitives.drawTextRight(batch, sFont, modeStr, listRect.x + listRect.width - 10f, cy, modeCol, alpha)
                rowTop = rowY
            }
        }

        batch.packedColor = orig
        super.draw(batch, parentAlpha)
    }

    private fun commandFont(): BitmapFont = fontsProvider()?.command ?: fontsProvider()?.body ?: fallbackFontProvider()
    private fun smallFont(): BitmapFont = fontsProvider()?.small ?: fontsProvider()?.body ?: fallbackFontProvider()
    private fun monoFont(): BitmapFont = fontsProvider()?.countMono ?: smallFont()

    companion object {
        const val ROW_HEIGHT: Float = 26f
        const val VISIBLE_ROWS: Int = 4
    }
}
