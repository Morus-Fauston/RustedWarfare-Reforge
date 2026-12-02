package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor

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
        val debug: Actor,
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
    ) {
        drawPrimitives.fillRect(batch, white, barRect.x, barRect.y, barRect.width, barRect.height, colors.rail, alpha)

        val lang = snap.language
        drawSystemCell(batch, white, actors.menu, UiStrings.get("menu", lang), bodyFont(), active = snap.menuOpen, drawRightSep = true, alpha = alpha)
        drawSystemCell(
            batch, white, actors.pause,
            UiStrings.get(if (snap.simPaused) "resume" else "pause", lang),
            bodyFont(), active = snap.simPaused, drawRightSep = true, alpha = alpha,
        )
        drawSystemCell(batch, white, actors.rate1, "1×", countMonoFont(), active = snap.activeRate == OfflineRate.NORMAL, drawRightSep = true, alpha = alpha)
        drawSystemCell(batch, white, actors.rate2, "2×", countMonoFont(), active = snap.activeRate == OfflineRate.DOUBLE, drawRightSep = true, alpha = alpha)
        drawSystemCell(batch, white, actors.rate4, "4×", countMonoFont(), active = snap.activeRate == OfflineRate.QUADRUPLE, drawRightSep = showDebugButton, alpha = alpha)
        if (showDebugButton) {
            drawSystemCell(batch, white, actors.debug, UiStrings.get("debugBtn", lang), bodyFont(), active = debugActive, drawRightSep = false, alpha = alpha)
        }

        drawPrimitives.strokeRect(batch, white, barRect.x, barRect.y, barRect.width, barRect.height, colors.line, alpha)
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
    ) {
        var ny = startY - 8f
        val x = UiTokens.SCREEN_MARGIN
        val font = bodyFont()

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
            val w = (glyphLayout.width + 10f + 7f + 8f + 10f).coerceAtMost(stageW - UiTokens.SIDEBAR_WIDTH - 24f)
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
    ) {
        val panelRect = HudOverlayLayoutEngine.computeMenuPanelRect(systemBarBottomY, canSurrender)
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
    ) {
        val card = HudOverlayLayoutEngine.computePauseCardRect(stageW, stageH)
        drawPrimitives.fillRect(batch, white, card.x, card.y, card.width, card.height, colors.solid, alpha)
        drawPrimitives.strokeRect(batch, white, card.x, card.y, card.width, card.height, colors.popupBorder, alpha)

        drawPrimitives.drawTextCenter(
            batch, titleFont(), UiStrings.get("paused", language),
            card.x + card.width * 0.5f, card.y + card.height - 30f, colors.text, alpha,
        )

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
