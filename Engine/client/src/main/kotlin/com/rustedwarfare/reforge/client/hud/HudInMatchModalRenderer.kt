package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Thin GL rendering adapter for [InGameHudOverlay]'s top-left system bar, timed event notice stream,
 * dropdown menu panel, and centered pause modal card (`ENG-P024-006`).
 */
internal class HudInMatchModalRenderer(
    private val drawPrimitives: HudDrawPrimitives,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val commandIconProvider: (String) -> TextureRegion?,
    private val themeProvider: UiThemeProvider,
) {
    private val theme: UiTheme get() = themeProvider.currentTheme()
    private val colors: UiThemeColors get() = theme.colors
    private val glyphLayout get() = drawPrimitives.glyphLayout
    private val scratchColor = Color()

    private fun bodyFont(): BitmapFont = fontsProvider()?.body ?: fallbackFontProvider()
    private fun titleFont(): BitmapFont = fontsProvider()?.title ?: fallbackFontProvider()
    private fun commandFont(): BitmapFont = fontsProvider()?.command ?: fallbackFontProvider()
    private fun smallFont(): BitmapFont = fontsProvider()?.small ?: fallbackFontProvider()
    private fun countMonoFont(): BitmapFont = fontsProvider()?.countMono ?: fallbackFontProvider()

    data class SystemBarActors(
        val menu: Actor,
        val pause: Actor,
        val rate1: Actor,
        val rate2: Actor,
        val rate4: Actor,
        val rate8: Actor,
        val debug: Actor,
        val console: Actor? = null,
    )

    data class MenuRowItem(
        val actor: Actor,
        val hovered: Boolean,
        val glyph: String,
        val label: String,
        val shortcut: String?,
        val danger: Boolean,
    )

    fun drawSystemBar(
        batch: Batch,
        white: TextureRegion,
        barRect: Rectangle,
        snap: HudSnapshot,
        actors: SystemBarActors,
        showDebugButton: Boolean,
        debugActive: Boolean,
        alpha: Float,
        showConsoleButton: Boolean = false,
        consoleActive: Boolean = false,
    ) {
        drawPrimitives.fillRect(batch, white, barRect.x, barRect.y, barRect.width, barRect.height, colors.rail, alpha)

        val lang = snap.language
        val showRate8 = actors.rate8.isVisible && actors.rate8.width > 0f
        val console = actors.console
        val hasConsole = showConsoleButton && console != null && console.isVisible && console.width > 0f
        fun plate(actor: Actor, active: Boolean, separator: Boolean) {
            if (active) drawPrimitives.fillRect(batch, white, actor.x, actor.y, actor.width, actor.height, colors.value, alpha)
            if (separator) drawPrimitives.fillRect(batch, white, actor.x + actor.width - 1f, actor.y, 1f, actor.height, colors.line, alpha)
        }
        fun label(actor: Actor, text: String, active: Boolean, font: BitmapFont = bodyFont()) {
            drawPrimitives.drawTextCenter(batch, font, text, actor.x + actor.width * 0.5f, actor.y + actor.height * 0.5f,
                if (active) colors.well else colors.text, alpha)
        }
        val rate = snap.activeRate
        plate(actors.menu, snap.menuOpen, true)
        plate(actors.pause, snap.simPaused, true)
        plate(actors.rate1, rate == OfflineRate.NORMAL, true)
        plate(actors.rate2, rate == OfflineRate.DOUBLE, true)
        plate(actors.rate4, rate == OfflineRate.QUADRUPLE, showRate8 || showDebugButton || hasConsole)
        if (showRate8) plate(actors.rate8, rate == OfflineRate.OCTUPLE, showDebugButton || hasConsole)
        if (showDebugButton) plate(actors.debug, debugActive, hasConsole)
        if (hasConsole) plate(console, consoleActive, false)
        drawPrimitives.strokeRect(batch, white, barRect.x, barRect.y, barRect.width, barRect.height, colors.line, alpha)

        label(actors.menu, UiStrings.get("menu", lang), snap.menuOpen)
        label(actors.pause, UiStrings.get(if (snap.simPaused) "resume" else "pause", lang), snap.simPaused)
        if (showDebugButton) label(actors.debug, UiStrings.get("debugBtn", lang), debugActive)
        if (hasConsole) label(console, UiStrings.get("consoleBtn", lang), consoleActive)
        val mono = countMonoFont()
        label(actors.rate1, "1×", rate == OfflineRate.NORMAL, mono)
        label(actors.rate2, "2×", rate == OfflineRate.DOUBLE, mono)
        label(actors.rate4, "4×", rate == OfflineRate.QUADRUPLE, mono)
        if (showRate8) label(actors.rate8, "8×", rate == OfflineRate.OCTUPLE, mono)
    }

    /** Draws the top-left spectator perspective switcher bar (`全图` + `1..N` colored seat chips, `ENG-P024-009`). */
    fun drawSpectatorPerspectiveBar(
        batch: Batch,
        white: TextureRegion,
        barRect: Rectangle,
        snap: HudSnapshot,
        allActor: Actor,
        seatActors: List<Actor>,
        touchControls: Boolean,
        alpha: Float,
        scrollOffsetX: Float = 0f,
        maxScrollX: Float = 0f,
        stage: com.badlogic.gdx.scenes.scene2d.Stage? = null,
    ) {
        if (!snap.isAllAiSpectator || barRect.width <= 0f || barRect.height <= 0f) return
        drawPrimitives.fillRect(batch, white, barRect.x, barRect.y, barRect.width, barRect.height, colors.rail, alpha)

        val clipNeeded = touchControls && maxScrollX > 0.5f && stage != null
        val pushed = if (clipNeeded) {
            batch.flush()
            val sc = Rectangle()
            stage.calculateScissors(barRect, sc)
            com.badlogic.gdx.scenes.scene2d.utils.ScissorStack.pushScissors(sc)
        } else {
            false
        }
        try {
            val allLabel = if (touchControls) {
                UiStrings.get("spectator.allMap", snap.language)
            } else {
                "${UiStrings.get("spectator.allMap", snap.language)} (`)"
            }
            if (allActor.x + allActor.width > barRect.x && allActor.x < barRect.x + barRect.width) {
                drawSystemCell(
                    batch = batch,
                    white = white,
                    actor = allActor,
                    text = allLabel,
                    font = bodyFont(),
                    active = snap.spectatorViewPlayerId == null,
                    drawRightSep = snap.spectatorSeats.isNotEmpty(),
                    alpha = alpha,
                )
            }

            val seats = snap.spectatorSeats
            for (i in seats.indices) {
                if (i >= seatActors.size) break
                val seat = seats[i]
                val actor = seatActors[i]
                if (!actor.isVisible || actor.width <= 0f) continue
                if (actor.x + actor.width <= barRect.x || actor.x >= barRect.x + barRect.width) continue
                if (seat.activePerspective) {
                    drawPrimitives.fillRect(batch, white, actor.x, actor.y, actor.width, actor.height, colors.solid, alpha)
                    drawPrimitives.fillRect(batch, white, actor.x, actor.y, actor.width, 2f, colors.rust, alpha)
                }
                scratchColor.set(
                    ((seat.colorRgb ushr 16) and 0xFF) / 255f,
                    ((seat.colorRgb ushr 8) and 0xFF) / 255f,
                    (seat.colorRgb and 0xFF) / 255f,
                    if (seat.eliminated) 0.40f else 1f,
                )
                val sw = 8f
                val sx = actor.x + 6f
                val sy = actor.y + (actor.height - sw) * 0.5f
                drawPrimitives.fillRect(batch, white, sx, sy, sw, sw, scratchColor, alpha)
                val fg = when {
                    seat.eliminated -> colors.dim
                    seat.activePerspective -> colors.boneHi
                    else -> colors.value
                }
                drawPrimitives.drawTextLeft(
                    batch,
                    countMonoFont(),
                    seat.slotNumber.toString(),
                    sx + sw + 4f,
                    actor.y + actor.height * 0.5f,
                    fg,
                    alpha,
                )
                if (i < seats.lastIndex) {
                    drawPrimitives.fillRect(batch, white, actor.x + actor.width - 1f, actor.y + 4f, 1f, actor.height - 8f, colors.hair, alpha)
                }
            }
            if (pushed) batch.flush()
        } finally {
            if (pushed) com.badlogic.gdx.scenes.scene2d.utils.ScissorStack.popScissors()
        }
        if (touchControls && maxScrollX > 0.5f) {
            if (scrollOffsetX > 1f) {
                drawPrimitives.fillRect(batch, white, barRect.x + 1f, barRect.y + 3f, 3f, barRect.height - 6f, colors.rust, alpha * 0.9f)
            }
            if (scrollOffsetX < maxScrollX - 1f) {
                drawPrimitives.fillRect(batch, white, barRect.x + barRect.width - 4f, barRect.y + 3f, 3f, barRect.height - 6f, colors.rust, alpha * 0.9f)
            }
        }
        drawPrimitives.strokeRect(batch, white, barRect.x, barRect.y, barRect.width, barRect.height, colors.line, alpha)
    }

    /** Draws the collapsible per-seat economy & force comparison bar in spectator mode (`ENG-P024-009`). */
    fun drawSpectatorScoreboard(
        batch: Batch,
        white: TextureRegion,
        panelRect: Rectangle,
        snap: HudSnapshot,
        collapsed: Boolean,
        headerActor: Actor,
        rowActors: List<Actor>,
        alpha: Float,
    ) {
        if (!snap.isAllAiSpectator || panelRect.width <= 0f || panelRect.height <= 0f) return
        scratchColor.set(colors.rail.r, colors.rail.g, colors.rail.b, 0.90f)
        drawPrimitives.fillRect(batch, white, panelRect.x, panelRect.y, panelRect.width, panelRect.height, scratchColor, alpha)
        drawPrimitives.fillRect(batch, white, headerActor.x, headerActor.y, headerActor.width, headerActor.height, colors.solid, alpha * 0.85f)

        val title = UiStrings.get("spectator.scoreboardTitle", snap.language)
        drawPrimitives.drawTextLeft(batch, bodyFont(), title, headerActor.x + 8f, headerActor.y + headerActor.height * 0.5f, colors.boneHi, alpha)
        val chevron = if (collapsed) "▼" else "▲"
        drawPrimitives.drawTextRight(batch, smallFont(), chevron, headerActor.x + headerActor.width - 8f, headerActor.y + headerActor.height * 0.5f, colors.value, alpha)

        if (!collapsed) {
            drawPrimitives.fillRect(batch, white, panelRect.x + 1f, headerActor.y, panelRect.width - 2f, 1f, colors.hair, alpha)
            val seats = snap.spectatorSeats
            for (i in seats.indices) {
                if (i >= rowActors.size) break
                val seat = seats[i]
                val row = rowActors[i]
                if (!row.isVisible || row.width <= 0f) continue
                if (seat.activePerspective) {
                    drawPrimitives.fillRect(batch, white, row.x + 1f, row.y, row.width - 2f, row.height, colors.solid, alpha * 0.72f)
                }
                scratchColor.set(
                    ((seat.colorRgb ushr 16) and 0xFF) / 255f,
                    ((seat.colorRgb ushr 8) and 0xFF) / 255f,
                    (seat.colorRgb and 0xFF) / 255f,
                    if (seat.eliminated) 0.35f else 1f,
                )
                drawPrimitives.fillRect(batch, white, row.x + 4f, row.y + 3f, 4f, row.height - 6f, scratchColor, alpha)
                val cy = row.y + row.height * 0.5f
                val nameCol = when {
                    seat.eliminated -> colors.dim
                    seat.activePerspective -> colors.boneHi
                    else -> colors.text
                }
                val teamTag = seat.teamLabel?.let { " [$it]" }.orEmpty()
                val label = "${seat.slotNumber}. ${seat.displayName}$teamTag"
                drawPrimitives.drawTextLeft(batch, smallFont(), label, row.x + 13f, cy, nameCol, alpha)

                val econText = "${seat.creditsText} ${seat.incomeText}"
                val econCol = if (seat.eliminated) colors.dim else colors.amber
                drawPrimitives.drawTextRight(batch, countMonoFont(), econText, row.x + row.width - 86f, cy, econCol, alpha)

                val forcesCol = if (seat.eliminated) colors.dim else colors.value
                drawPrimitives.drawTextRight(batch, smallFont(), seat.forcesText, row.x + row.width - 8f, cy, forcesCol, alpha)

                if (i < seats.lastIndex) {
                    drawPrimitives.fillRect(batch, white, row.x + 6f, row.y, row.width - 12f, 1f, colors.hair, alpha * 0.6f)
                }
            }
        }
        drawPrimitives.strokeRect(batch, white, panelRect.x, panelRect.y, panelRect.width, panelRect.height, colors.line, alpha)
    }

    /** Draws the lightweight idle-builder pill next to the top-left system bar (`ENG-P024-007`). */
    fun drawIdleBuilderBadge(
        batch: Batch,
        white: TextureRegion,
        actor: Actor,
        hovered: Boolean,
        idleCount: Int,
        language: UiLanguage,
        touchControls: Boolean,
        alpha: Float,
    ) {
        if (idleCount <= 0 || !actor.isVisible || actor.width <= 0f) return
        val bg = if (hovered) colors.solid else colors.rail
        val border = if (hovered) colors.amber else colors.line
        drawPrimitives.fillRect(batch, white, actor.x, actor.y, actor.width, actor.height, bg, alpha)
        drawPrimitives.strokeRect(batch, white, actor.x, actor.y, actor.width, actor.height, border, alpha)

        val icon = commandIconProvider("rw-build")
        val iconSz = 13f
        var tx = actor.x + 8f
        if (icon != null) {
            batch.setColor(colors.amber.r, colors.amber.g, colors.amber.b, colors.amber.a * alpha)
            batch.draw(icon, tx, actor.y + (actor.height - iconSz) * 0.5f, iconSz, iconSz)
            tx += iconSz + 5f
        }
        val label = UiStrings.format("idleBuilders", "N" to idleCount, language = language)
        val text = if (touchControls) label else "$label · ."
        drawPrimitives.drawTextLeft(batch, bodyFont(), text, tx, actor.y + actor.height * 0.5f, colors.amber, alpha)
    }

    /** Draws a compact touch-only top-bar quick action button (`全军(F2)` / `基地(H)`, `UI-P006-002`). */
    fun drawTouchShortcutPill(
        batch: Batch,
        white: TextureRegion,
        actor: Actor,
        hovered: Boolean,
        label: String,
        alpha: Float,
    ) {
        if (!actor.isVisible || actor.width <= 0f) return
        val bg = if (hovered) colors.solid else colors.rail
        val border = if (hovered) colors.value else colors.line
        drawPrimitives.fillRect(batch, white, actor.x, actor.y, actor.width, actor.height, bg, alpha)
        drawPrimitives.strokeRect(batch, white, actor.x, actor.y, actor.width, actor.height, border, alpha)
        drawPrimitives.drawTextCenter(batch, bodyFont(), label, actor.x + actor.width * 0.5f, actor.y + actor.height * 0.5f, colors.text, alpha)
    }

    private fun drawSystemCell(
        batch: Batch,
        white: TextureRegion,
        actor: Actor,
        text: String,
        font: BitmapFont,
        active: Boolean,
        drawRightSep: Boolean,
        alpha: Float,
    ) {
        if (active) {
            drawPrimitives.fillRect(batch, white, actor.x, actor.y, actor.width, actor.height, colors.value, alpha)
        }
        val textColor = if (active) colors.well else colors.text
        drawPrimitives.drawTextCenter(batch, font, text, actor.x + actor.width * 0.5f, actor.y + actor.height * 0.5f, textColor, alpha)
        if (drawRightSep) {
            drawPrimitives.fillRect(batch, white, actor.x + actor.width - 1f, actor.y, 1f, actor.height, colors.line, alpha)
        }
    }

    fun drawNotices(
        batch: Batch,
        white: TextureRegion,
        snap: HudSnapshot,
        stageW: Float,
        startY: Float,
        cameraFollowing: Boolean,
        notices: List<HudNoticeItem>,
        alpha: Float,
        leftX: Float = UiTokens.SCREEN_MARGIN,
        maxRightX: Float = stageW - UiTokens.SIDEBAR_WIDTH - 16f,
    ) {
        var ny = startY - 8f
        val x = leftX
        val font = bodyFont()
        val maxNoticeW = (maxRightX - x).coerceAtLeast(120f)

        if (cameraFollowing) {
            val text = UiStrings.get("following", snap.language)
            val followIcon = commandIconProvider("rw-camera-follow")
            val iconSz = 14f
            val iconLead = if (followIcon != null) iconSz + 7f else 0f
            glyphLayout.setText(font, text)
            val w = glyphLayout.width + 20f + iconLead
            val h = HudOverlayLayoutEngine.NOTICE_H
            ny -= h
            drawPrimitives.fillRect(batch, white, x, ny, w, h, colors.rail, alpha)
            drawPrimitives.strokeRect(batch, white, x, ny, w, h, colors.value, alpha)
            if (followIcon != null) {
                batch.setColor(colors.value.r, colors.value.g, colors.value.b, colors.value.a * alpha)
                batch.draw(followIcon, x + 9f, ny + (h - iconSz) * 0.5f, iconSz, iconSz)
            }
            drawPrimitives.drawTextLeft(batch, font, text, x + 10f + iconLead, ny + h * 0.5f, colors.text, alpha)
            ny -= HudOverlayLayoutEngine.NOTICE_GAP
        }

        notices.forEachIndexed { idx, item ->
            val stackDim = if (idx == 0) 1f else 0.55f
            val itemAlpha = alpha * item.alpha * stackDim
            if (itemAlpha <= 0.02f) return@forEachIndexed

            val displayText = if (item.kind == HudNoticeKind.WARNING) "▲ ${item.text}" else item.text
            glyphLayout.setText(font, displayText)
            val w = (glyphLayout.width + 10f + 7f + 8f + 10f).coerceAtMost(maxNoticeW)
            val h = HudOverlayLayoutEngine.NOTICE_H
            ny -= h

            drawPrimitives.fillRect(batch, white, x, ny, w, h, colors.rail, itemAlpha)
            drawPrimitives.strokeRect(batch, white, x, ny, w, h, colors.line, itemAlpha)

            val pipColor = if (item.kind == HudNoticeKind.WARNING) colors.amber else colors.rust
            drawPrimitives.fillRect(batch, white, x + 10f, ny + (h - 7f) * 0.5f, 7f, 7f, pipColor, itemAlpha)

            val textColor = if (item.kind == HudNoticeKind.WARNING) colors.amber else colors.text
            val textMaxW = (w - 33f).coerceAtLeast(40f)
            drawPrimitives.drawTextLeft(batch, font, drawPrimitives.ellipsize(font, displayText, textMaxW), x + 25f, ny + h * 0.5f, textColor, itemAlpha)
            ny -= HudOverlayLayoutEngine.NOTICE_GAP
        }
    }

    fun drawMenuPanel(
        batch: Batch,
        white: TextureRegion,
        systemBarBottomY: Float,
        canSurrender: Boolean,
        rows: List<MenuRowItem>,
        alpha: Float,
        panelLeftX: Float = UiTokens.SCREEN_MARGIN,
    ) {
        val panelRect = HudOverlayLayoutEngine.computeMenuPanelRect(systemBarBottomY, canSurrender, panelLeftX, rows.any { it.glyph == "save" })
        drawPrimitives.fillRect(batch, white, panelRect.x, panelRect.y, panelRect.width, panelRect.height, colors.solid, alpha)
        drawPrimitives.strokeRect(batch, white, panelRect.x, panelRect.y, panelRect.width, panelRect.height, colors.popupBorder, alpha)

        for (row in rows) {
            drawMenuRow(batch, white, row, alpha)
        }
    }

    private fun drawMenuRow(
        batch: Batch,
        white: TextureRegion,
        row: MenuRowItem,
        alpha: Float,
    ) {
        val actor = row.actor
        val bg = when {
            row.danger && row.hovered -> theme.outGame.dangerHoverBg
            row.danger -> theme.outGame.dangerBg
            row.hovered -> colors.cellHover
            else -> colors.cell
        }
        drawPrimitives.fillRect(batch, white, actor.x, actor.y, actor.width, actor.height, bg, alpha)
        val fg = when {
            row.danger && row.hovered -> theme.outGame.dangerHoverFg
            row.danger -> theme.outGame.dangerFg
            else -> colors.text
        }
        val cy = actor.y + actor.height * 0.5f
        drawMenuIcon(batch, white, row.glyph, actor.x + 12f, cy, fg, alpha)
        drawPrimitives.drawTextLeft(batch, bodyFont(), row.label, actor.x + 30f, cy, fg, alpha)
        if (row.shortcut != null) {
            drawPrimitives.drawTextRight(batch, smallFont(), row.shortcut, actor.x + actor.width - 10f, cy, colors.dim, alpha)
        }
    }

    fun drawPauseCard(
        batch: Batch,
        white: TextureRegion,
        stageW: Float,
        stageH: Float,
        language: UiLanguage,
        resumeActor: Actor,
        resumeHovered: Boolean,
        alpha: Float,
        rows: List<MenuRowItem> = emptyList(),
    ) {
        val card = HudOverlayLayoutEngine.computePauseCardRect(stageW, stageH, rows.isNotEmpty())
        drawPrimitives.fillRect(batch, white, card.x, card.y, card.width, card.height, colors.solid, alpha)
        drawPrimitives.strokeRect(batch, white, card.x, card.y, card.width, card.height, colors.popupBorder, alpha)

        drawPrimitives.drawTextCenter(
            batch, titleFont(), UiStrings.get("paused", language),
            card.x + card.width * 0.5f, card.y + card.height - 30f, colors.text, alpha,
        )

        for (row in rows) drawMenuRow(batch, white, row, alpha)
        val btnBg = if (resumeHovered) colors.boneHi else colors.bone
        drawPrimitives.fillRect(batch, white, resumeActor.x, resumeActor.y, resumeActor.width, resumeActor.height, btnBg, alpha)
        val btnCy = resumeActor.y + resumeActor.height * 0.5f
        val resumeLabel = UiStrings.get("resume", language)
        glyphLayout.setText(commandFont(), resumeLabel)
        val contentW = 10f + 6f + glyphLayout.width
        val startX = resumeActor.x + (resumeActor.width - contentW) * 0.5f
        drawMenuIcon(batch, white, "▶", startX + 4f, btnCy, colors.ink, alpha)
        drawPrimitives.drawTextLeft(batch, commandFont(), resumeLabel, startX + 14f, btnCy, colors.ink, alpha)
    }

    private fun drawMenuIcon(batch: Batch, white: TextureRegion, kind: String, cx: Float, cy: Float, color: Color, alpha: Float) {
        when (kind) {
            "save", "load" -> {
                val direction = if (kind == "save") -1f else 1f
                drawPrimitives.fillRect(batch, white, cx - 5f, cy - 6f, 10f, 1.5f, color, alpha)
                drawPrimitives.fillRect(batch, white, cx - 0.75f, cy - 3f, 1.5f, 9f, color, alpha)
                for (i in 1..3) for (side in listOf(-1, 1)) {
                    drawPrimitives.fillRect(batch, white, cx + side * i - 0.75f, cy + 1f + direction * (4 - i), 1.5f, 1.5f, color, alpha)
                }
            }
            "▶" -> {
                drawPrimitives.fillRect(batch, white, cx - 3f, cy - 4f, 2f, 8f, color, alpha)
                drawPrimitives.fillRect(batch, white, cx - 1f, cy - 3f, 2f, 6f, color, alpha)
                drawPrimitives.fillRect(batch, white, cx + 1f, cy - 2f, 2f, 4f, color, alpha)
                drawPrimitives.fillRect(batch, white, cx + 3f, cy - 1f, 1.5f, 2f, color, alpha)
            }
            "←", "↺" -> {
                drawPrimitives.fillRect(batch, white, cx - 4f, cy - 0.75f, 9f, 1.5f, color, alpha)
                drawPrimitives.fillRect(batch, white, cx - 4f, cy - 2f, 2f, 4f, color, alpha)
                drawPrimitives.fillRect(batch, white, cx - 2.5f, cy - 3.5f, 1.5f, 2f, color, alpha)
                drawPrimitives.fillRect(batch, white, cx - 2.5f, cy + 1.5f, 1.5f, 2f, color, alpha)
            }
            "!" -> {
                drawPrimitives.fillRect(batch, white, cx - 1f, cy - 0.5f, 2f, 5.5f, color, alpha)
                drawPrimitives.fillRect(batch, white, cx - 1f, cy - 4.5f, 2f, 2f, color, alpha)
            }
            else -> {
                drawPrimitives.strokeRect(batch, white, cx - 3.5f, cy - 3.5f, 7f, 7f, color, alpha)
                drawPrimitives.fillRect(batch, white, cx - 1f, cy + 3.5f, 2f, 1.5f, color, alpha)
                drawPrimitives.fillRect(batch, white, cx - 1f, cy - 5f, 2f, 1.5f, color, alpha)
                drawPrimitives.fillRect(batch, white, cx - 5f, cy - 1f, 1.5f, 2f, color, alpha)
                drawPrimitives.fillRect(batch, white, cx + 3.5f, cy - 1f, 1.5f, 2f, color, alpha)
                drawPrimitives.fillRect(batch, white, cx - 1.2f, cy - 1.2f, 2.4f, 2.4f, color, alpha)
            }
        }
    }
}
