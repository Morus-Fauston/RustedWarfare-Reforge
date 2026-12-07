package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle

/**
 * Thin GL rendering adapter for [HudActionPanel]: draws common command keys, attachment slots,
 * 2-column exclusive bone-white/dark keycaps, left-docked hover tooltips, and top-center target-mode
 * hint cards using geometry from [HudActionGridLayout] (`ENG-P024-006`).
 */
internal class HudActionKeyRenderer(
    private val drawPrimitives: HudDrawPrimitives,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val unitIconProvider: (String) -> TextureRegion?,
    private val commandIconProvider: (String) -> TextureRegion?,
    private val themeProvider: UiThemeProvider,
) {
    private val theme: UiTheme get() = themeProvider.currentTheme()
    private val colors: UiThemeColors get() = theme.colors
    private val glyphLayout get() = drawPrimitives.glyphLayout

    fun tooltipTitleFont(): BitmapFont = fontsProvider()?.tooltipTitle ?: fallbackFontProvider()
    fun commandFont(): BitmapFont = fontsProvider()?.command ?: fallbackFontProvider()
    fun keyBoldFont(): BitmapFont = fontsProvider()?.keyBold ?: fallbackFontProvider()
    fun smallFont(): BitmapFont = fontsProvider()?.small ?: fallbackFontProvider()
    fun smallMonoFont(): BitmapFont = fontsProvider()?.smallMono ?: fallbackFontProvider()

    fun measureRequiredCommonButtonWidth(m: HudCommonCommandModel): Float {
        val iconW = if (commandIconProvider(m.iconName) != null) 17f else 0f
        glyphLayout.setText(commandFont(), m.label)
        val labelW = glyphLayout.width
        val hkW = if (m.hotkey.isNotEmpty()) {
            glyphLayout.setText(smallMonoFont(), m.hotkey)
            glyphLayout.width + 4f
        } else 0f
        return iconW + labelW + hkW + 8f
    }

    fun drawCommonKey(
        batch: Batch,
        white: TextureRegion,
        m: HudCommonCommandModel,
        hovered: Boolean,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        alpha: Float,
    ) {
        val bg = when {
            m.active -> colors.boneHi
            hovered -> colors.cellHover
            else -> colors.cell
        }
        val fg = if (m.active) colors.ink else colors.text

        drawPrimitives.fillRect(batch, white, x, y, w, h, bg, alpha)
        drawPrimitives.fillRect(batch, white, x, y, w, theme.metrics.commonKeyShadowHeight, colors.keyShadow, alpha)
        if (m.active) {
            drawPrimitives.strokeRectInset(batch, white, x, y, w, h, 2f, colors.rust, alpha)
        } else {
            drawPrimitives.strokeRect(batch, white, x, y, w, h, colors.line, alpha * 0.55f)
        }

        val cy = y + h * 0.5f + 0.5f
        val iconRegion = commandIconProvider(m.iconName)
        val iconSz = 13f
        val hasHk = m.hotkey.isNotEmpty()
        val hkW = if (hasHk) {
            glyphLayout.setText(smallMonoFont(), m.hotkey)
            glyphLayout.width + 4f
        } else 0f
        val iconAndGapW = if (iconRegion != null) iconSz + 4f else 0f
        val maxLabelW = (w - 8f - iconAndGapW - hkW).coerceAtLeast(16f)
        val labelDraw = drawPrimitives.ellipsize(commandFont(), m.label, maxLabelW)
        glyphLayout.setText(commandFont(), labelDraw)
        val labelW = glyphLayout.width
        val totalContentW = iconAndGapW + labelW + hkW
        var cx = x + ((w - totalContentW) * 0.5f).coerceAtLeast(4f)

        if (iconRegion != null) {
            batch.setColor(fg.r, fg.g, fg.b, fg.a * alpha)
            batch.draw(iconRegion, cx, cy - iconSz * 0.5f, iconSz, iconSz)
            cx += iconSz + 4f
        }
        drawPrimitives.drawTextLeft(batch, commandFont(), labelDraw, cx, cy, fg, alpha)
        if (hasHk) {
            val hkColor = if (m.active) colors.ink else colors.dim
            drawPrimitives.drawTextLeft(batch, smallMonoFont(), m.hotkey, cx + labelW + 4f, cy - 0.5f, hkColor, alpha * 0.85f)
        }
    }

    fun drawSlotKey(
        batch: Batch,
        white: TextureRegion,
        m: HudAttachmentSlotModel,
        hovered: Boolean,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        alpha: Float,
    ) {
        val orig = batch.packedColor
        val bg = when {
            m.selected -> colors.value
            hovered -> colors.cellHover
            else -> colors.cell
        }
        drawPrimitives.fillRect(batch, white, x, y, w, h, bg, alpha)
        if (!m.selected) {
            drawPrimitives.fillRect(batch, white, x, y, w, theme.metrics.commonKeyShadowHeight, colors.keyShadow, alpha)
        }

        val numColor = if (m.selected) colors.well else colors.dim
        drawPrimitives.drawTextLeft(batch, smallMonoFont(), m.slotNumber.toString(), x + 5f, y + h - 8f, numColor, alpha)

        val cx = x + w * 0.5f
        val cy = y + h * 0.5f - 1f
        if (m.empty) {
            val emptyIcon = commandIconProvider("rw-slot-empty")
            if (emptyIcon != null) {
                val sz = 22f
                val ic = if (m.selected) colors.well else colors.value
                batch.setColor(ic.r, ic.g, ic.b, ic.a * alpha * 0.6f)
                batch.draw(emptyIcon, cx - sz * 0.5f, cy - sz * 0.5f, sz, sz)
            }
        } else {
            val unitReg = unitIconProvider(m.typeId)
            if (unitReg != null) {
                val maxSz = 24f
                val asp = unitReg.regionWidth.toFloat() / unitReg.regionHeight.coerceAtLeast(1).toFloat()
                val dw = if (asp >= 1f) maxSz else maxSz * asp
                val dh = if (asp >= 1f) maxSz / asp else maxSz
                batch.setColor(1f, 1f, 1f, alpha)
                batch.draw(unitReg, cx - dw * 0.5f, cy - dh * 0.5f, dw, dh)
            }
            if (m.progress < 0.999f) {
                val pw = w * m.progress.coerceIn(0f, 1f)
                if (pw > 0.5f) drawPrimitives.fillRect(batch, white, x, y, pw, 3f, colors.rust, alpha)
            }
        }
        batch.packedColor = orig
    }

    fun drawExclusiveKey(
        batch: Batch,
        white: TextureRegion,
        m: HudActionKeyModel,
        hovered: Boolean,
        pressed: Boolean,
        flashing: Boolean,
        isTouchPreviewed: Boolean,
        actorX: Float,
        actorY: Float,
        w: Float,
        h: Float,
        alpha: Float,
    ) {
        val orig = batch.packedColor
        val isPressed = pressed && m.enabled
        val x = actorX
        val y = actorY - if (isPressed) 1f else 0f

        val isBone = m.state == HudActionKeyState.READY || m.state == HudActionKeyState.ACTIVE_MODE
        val bg = when {
            flashing && !isBone -> colors.cellFlash
            m.state == HudActionKeyState.ACTIVE_MODE -> colors.boneHi
            m.state == HudActionKeyState.READY && hovered -> colors.boneHi
            m.state == HudActionKeyState.READY -> colors.bone
            else -> colors.cell
        }
        val fg = if (isBone) colors.ink else colors.disabledText

        drawPrimitives.fillRect(batch, white, x, y, w, h, bg, alpha)
        if (!isPressed) {
            drawPrimitives.fillRect(batch, white, x, y, w, theme.metrics.keyShadowHeight, colors.keyShadow, alpha)
        }

        if (m.state == HudActionKeyState.ACTIVE_MODE || isTouchPreviewed) {
            drawPrimitives.strokeRectInset(batch, white, x + 1f, y + 1f, w - 2f, h - 2f, 2f, colors.rust, alpha)
        } else if (m.state == HudActionKeyState.READY && hovered) {
            drawPrimitives.strokeRectInset(batch, white, x + 1f, y + 1f, w - 2f, h - 2f, 2f, colors.ink, alpha)
        }

        val iconPadL = 7f
        val iconTopY = y + h - 5f
        val unitReg = m.unitIconTypeId?.let(unitIconProvider)
        if (unitReg != null) {
            val maxSz = 26f
            val asp = unitReg.regionWidth.toFloat() / unitReg.regionHeight.coerceAtLeast(1).toFloat()
            val dw = if (asp >= 1f) maxSz else maxSz * asp
            val dh = if (asp >= 1f) maxSz / asp else maxSz
            if (isBone) {
                batch.setColor(1f, 1f, 1f, alpha)
            } else {
                batch.setColor(colors.disabledUnitTint.r, colors.disabledUnitTint.g, colors.disabledUnitTint.b, colors.disabledUnitTint.a * alpha)
            }
            batch.draw(unitReg, x + iconPadL + (maxSz - dw) * 0.5f, iconTopY - maxSz + (maxSz - dh) * 0.5f, dw, dh)
        } else {
            val cmdName = m.commandIconName ?: "rw-info"
            val cmdReg = commandIconProvider(cmdName)
            if (cmdReg != null) {
                val sz = 22f
                val icColor = if (isBone) colors.ink else colors.disabledIcon
                batch.setColor(icColor.r, icColor.g, icColor.b, icColor.a * alpha)
                batch.draw(cmdReg, x + iconPadL, iconTopY - sz - 1f, sz, sz)
            }
        }

        val rightX = x + w - 7f
        val topTextY = y + h - 12f
        if (m.priceText != null) {
            if (m.state == HudActionKeyState.SHORT_FUNDS) {
                drawPrimitives.drawTextRight(batch, smallMonoFont(), "▲ ${m.priceText}", rightX, topTextY, colors.amber, alpha)
            } else {
                drawPrimitives.drawTextRight(batch, smallMonoFont(), m.priceText, rightX, topTextY, fg, alpha)
            }
        } else if (m.noteText != null) {
            val noteColor = if (isBone) colors.noteInk else colors.dim
            drawPrimitives.drawTextRight(batch, smallFont(), m.noteText, rightX, topTextY, noteColor, alpha)
        }

        var bottomRightLimit = rightX
        if (m.queueBadgeCount > 0) {
            val badgeText = m.queueBadgeCount.toString()
            glyphLayout.setText(smallMonoFont(), badgeText)
            val bw = (glyphLayout.width + 7f).coerceAtLeast(17f)
            val bh = 16f
            val bx = rightX - bw
            val by = y + 7f
            drawPrimitives.fillRect(batch, white, bx, by, bw, bh, colors.rust, alpha)
            drawPrimitives.drawTextCenter(batch, smallMonoFont(), badgeText, bx + bw * 0.5f, by + bh * 0.5f, colors.queueCountBadgeText, alpha)
            bottomRightLimit = bx - 4f
        }
        if (m.hotkeyLabel != null) {
            val hkColor = if (isBone) colors.ink else colors.dim
            glyphLayout.setText(smallMonoFont(), m.hotkeyLabel)
            drawPrimitives.drawTextRight(batch, smallMonoFont(), m.hotkeyLabel, bottomRightLimit, y + 13f, hkColor, alpha * 0.65f)
            bottomRightLimit -= (glyphLayout.width + 4f)
        }

        val availNameW = (bottomRightLimit - (x + 7f)).coerceAtLeast(24f)
        val titleDraw = drawPrimitives.ellipsize(keyBoldFont(), m.title, availNameW)
        drawPrimitives.drawTextLeft(batch, keyBoldFont(), titleDraw, x + 7f, y + 13f, fg, alpha)

        m.progress?.let { p ->
            val pw = w * p.coerceIn(0f, 1f)
            if (pw > 0.5f) {
                drawPrimitives.fillRect(batch, white, x, y, pw, 4f, colors.rust, alpha)
            }
        }

        batch.packedColor = orig
    }

    fun drawHoverTooltip(
        batch: Batch,
        white: TextureRegion,
        tip: HudActionTooltipModel,
        anchorLeft: Float,
        hoveredKeyTopY: Float,
        stageHeight: Float,
        touchControls: Boolean,
        activeLanguage: UiLanguage,
        alpha: Float,
    ): Rectangle {
        val padH = 12f
        val padV = 10f
        val innerW = UiTokens.TOOLTIP_WIDTH - padH * 2f
        val descLines = if (tip.description.isNotBlank()) drawPrimitives.wrapText(smallFont(), tip.description, innerW, 3) else emptyList()
        val rect = HudActionGridLayout.computeHoverTooltipBounds(
            anchorLeft = anchorLeft,
            hoveredKeyTopY = hoveredKeyTopY,
            stageHeight = stageHeight,
            descLineCount = descLines.size,
            rowCount = tip.rows.size,
            hasFootnote = tip.footnote.isNotBlank(),
        )
        val tipX = rect.x
        val tipY = rect.y
        val tipW = rect.width
        val tipH = rect.height

        drawPrimitives.fillRect(batch, white, tipX, tipY, tipW, tipH, colors.solid, alpha)
        drawPrimitives.strokeRect(batch, white, tipX, tipY, tipW, tipH, colors.popupBorder, alpha)

        var cy = tipY + tipH - padV - 9f
        tip.priceText?.let { p ->
            drawPrimitives.drawTextRight(batch, smallMonoFont(), p, tipX + tipW - padH, cy, colors.text, alpha)
        }
        val titleMaxW = if (tip.priceText != null) innerW - 58f else innerW
        drawPrimitives.drawTextLeft(batch, tooltipTitleFont(), drawPrimitives.ellipsize(tooltipTitleFont(), tip.title, titleMaxW), tipX + padH, cy, colors.text, alpha)
        cy -= 17f

        if (descLines.isNotEmpty()) {
            cy -= 3f
            for (line in descLines) {
                drawPrimitives.drawTextLeft(batch, smallFont(), line, tipX + padH, cy, colors.descText, alpha)
                cy -= 16f
            }
            cy -= 3f
        }

        if (tip.rows.isNotEmpty()) {
            drawPrimitives.fillRect(batch, white, tipX + padH, cy + 4f, innerW, 1f, colors.hair, alpha)
            cy -= 6f
            for (row in tip.rows) {
                drawPrimitives.drawTextLeft(batch, smallFont(), row.label, tipX + padH, cy, colors.dim, alpha)
                val vColor = if (row.isWarning) colors.amber else colors.text
                val vFont = if (row.value.any { it.code > 127 }) smallFont() else smallMonoFont()
                drawPrimitives.drawTextRight(batch, vFont, row.value, tipX + tipW - padH, cy, vColor, alpha)
                cy -= 17f
            }
        }

        if (tip.footnote.isNotBlank()) {
            cy -= 4f
            val isTouchHint = touchControls && tip.footnote == UiStrings.get("touchPreviewHint", activeLanguage)
            val footColor = if (isTouchHint) colors.rust else colors.dim
            val footFont = if (isTouchHint) keyBoldFont() else smallFont()
            drawPrimitives.drawTextLeft(batch, footFont, drawPrimitives.ellipsize(footFont, tip.footnote, innerW), tipX + padH, cy, footColor, alpha)
        }
        return rect
    }

    private fun needsStackedTargetCardFooter(card: HudTargetModeCardModel, innerW: Float): Boolean {
        if (card.statusText.isBlank() || card.cancelHint.isBlank()) return false
        val font = smallFont()
        val statusW = drawPrimitives.measureWidth(font, card.statusText)
        val hintW = drawPrimitives.measureWidth(font, card.cancelHint)
        return statusW + hintW + 12f > innerW
    }

    fun computeTargetModeCardBounds(
        card: HudTargetModeCardModel,
        stageWidth: Float,
        stageHeight: Float,
        systemBarRightX: Float,
        systemBarBottomY: Float,
    ): Rectangle {
        val innerW = UiTokens.PLACEMENT_CARD_WIDTH - 24f
        val descLines = if (card.description.isNotBlank()) drawPrimitives.wrapText(smallFont(), card.description, innerW, 2) else emptyList()
        val stackedFooter = needsStackedTargetCardFooter(card, innerW)
        return HudActionGridLayout.computeTargetModeCardBounds(
            stageWidth = stageWidth,
            stageHeight = stageHeight,
            systemBarRightX = systemBarRightX,
            systemBarBottomY = systemBarBottomY,
            descLineCount = descLines.size,
            extraFooterRows = if (stackedFooter) 1 else 0,
        )
    }

    fun drawTargetModeCard(
        batch: Batch,
        white: TextureRegion,
        card: HudTargetModeCardModel,
        stageWidth: Float,
        stageHeight: Float,
        systemBarRightX: Float,
        systemBarBottomY: Float,
        alpha: Float,
    ) {
        val padH = 12f
        val padV = 9f
        val cardW = UiTokens.PLACEMENT_CARD_WIDTH
        val innerW = cardW - padH * 2f
        val descLines = if (card.description.isNotBlank()) drawPrimitives.wrapText(smallFont(), card.description, innerW, 2) else emptyList()
        val stackedFooter = needsStackedTargetCardFooter(card, innerW)
        val bounds = HudActionGridLayout.computeTargetModeCardBounds(
            stageWidth = stageWidth,
            stageHeight = stageHeight,
            systemBarRightX = systemBarRightX,
            systemBarBottomY = systemBarBottomY,
            descLineCount = descLines.size,
            extraFooterRows = if (stackedFooter) 1 else 0,
        )
        val cardX = bounds.x
        val cardY = bounds.y
        val cardH = bounds.height

        drawPrimitives.fillRect(batch, white, cardX, cardY, cardW, cardH, colors.solid, alpha)
        drawPrimitives.strokeRect(batch, white, cardX, cardY, cardW, cardH, colors.popupBorder, alpha)

        var cy = cardY + cardH - padV - 9f
        card.rightValue?.let { rv ->
            val rvFont = if (rv.any { it.code > 127 }) smallFont() else smallMonoFont()
            drawPrimitives.drawTextRight(batch, rvFont, rv, cardX + cardW - padH, cy, colors.text, alpha)
        }
        val titleMaxW = if (card.rightValue != null) innerW - 72f else innerW
        drawPrimitives.drawTextLeft(batch, tooltipTitleFont(), drawPrimitives.ellipsize(tooltipTitleFont(), card.title, titleMaxW), cardX + padH, cy, colors.text, alpha)
        cy -= 18f

        for (line in descLines) {
            drawPrimitives.drawTextLeft(batch, smallFont(), line, cardX + padH, cy, colors.descText, alpha)
            cy -= 16f
        }

        val statusColor = if (card.statusIsWarning) colors.amber else colors.value
        val footerFont = smallFont()
        if (stackedFooter) {
            val statusY = cardY + padV + 23f
            val hintY = cardY + padV + 7f
            drawPrimitives.fillRect(batch, white, cardX + padH, statusY + 11f, innerW, 1f, colors.hair, alpha)
            drawPrimitives.drawTextLeft(batch, footerFont, drawPrimitives.ellipsize(footerFont, card.statusText, innerW), cardX + padH, statusY, statusColor, alpha)
            drawPrimitives.drawTextLeft(batch, footerFont, drawPrimitives.ellipsize(footerFont, card.cancelHint, innerW), cardX + padH, hintY, colors.dim, alpha)
        } else {
            val footerY = cardY + padV + 7f
            drawPrimitives.fillRect(batch, white, cardX + padH, footerY + 11f, innerW, 1f, colors.hair, alpha)
            drawPrimitives.drawTextLeft(batch, footerFont, card.statusText, cardX + padH, footerY, statusColor, alpha)
            drawPrimitives.drawTextRight(batch, footerFont, card.cancelHint, cardX + cardW - padH, footerY, colors.dim, alpha)
        }
    }
}
