package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*

internal enum class TouchPreviewControlKind {
    NONE,
    QUANTITY_STEPPER,
    UPGRADE_ACTION,
}

internal data class TouchPreviewCardLayout(
    val cardRect: Rectangle,
    val controlKind: TouchPreviewControlKind,
    val minusRect: Rectangle? = null,
    val plusRect: Rectangle? = null,
    val execUpgradeRect: Rectangle? = null,
    val cancelUpgradeRect: Rectangle? = null,
)

internal data class TouchPreviewCardVisualState(
    val layout: TouchPreviewCardLayout,
    val queueCount: Int,
    val canDecrement: Boolean,
    val canIncrement: Boolean,
    val canExecUpgrade: Boolean,
    val canCancelUpgrade: Boolean,
    val minusPressed: Boolean = false,
    val plusPressed: Boolean = false,
    val execUpgradePressed: Boolean = false,
    val cancelUpgradePressed: Boolean = false,
)

internal data class TargetModeCardLayout(
    val cardRect: Rectangle,
    val tierToggleRect: Rectangle? = null,
    val rebuildViewportRect: Rectangle? = null,
)

internal data class TargetModeCardVisualState(
    val tierPressed: Boolean = false,
    val rebuildViewportPressed: Boolean = false,
)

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
    fun countMonoFont(): BitmapFont = fontsProvider()?.countMono ?: fallbackFontProvider()

    fun measureRequiredCommonButtonWidth(m: HudCommonCommandModel): Float {
        // Measure against compact 3-column metrics so 4-CJK commands (e.g. "攻击移动") fit cleanly in 3+3 grids on both PC & Touch.
        val iconW = if (commandIconProvider(m.iconName) != null) 13f else 0f
        glyphLayout.setText(smallFont(), m.label)
        val labelW = glyphLayout.width
        val hkW = if (m.hotkey.isNotEmpty()) {
            glyphLayout.setText(smallMonoFont(), m.hotkey)
            glyphLayout.width + 3f
        } else 0f
        return iconW + labelW + hkW + 4f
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
        val narrowCell = w <= 76f
        val iconSz = if (narrowCell) 11f else 13f
        val iconGap = if (narrowCell) 2f else 4f
        val sidePad = if (narrowCell) 2f else 4f
        val labelFont = if (narrowCell) smallFont() else commandFont()
        val hkGap = if (narrowCell) 2f else 4f
        val hasHk = m.hotkey.isNotEmpty()
        val hkW = if (hasHk) {
            glyphLayout.setText(smallMonoFont(), m.hotkey)
            glyphLayout.width + hkGap
        } else 0f
        val iconAndGapW = if (iconRegion != null) iconSz + iconGap else 0f
        val maxLabelW = (w - sidePad * 2f - iconAndGapW - hkW).coerceAtLeast(16f)
        val labelDraw = drawPrimitives.ellipsize(labelFont, m.label, maxLabelW)
        glyphLayout.setText(labelFont, labelDraw)
        val labelW = glyphLayout.width
        val totalContentW = iconAndGapW + labelW + hkW
        var cx = x + ((w - totalContentW) * 0.5f).coerceAtLeast(sidePad)

        if (iconRegion != null) {
            batch.setColor(fg.r, fg.g, fg.b, fg.a * alpha)
            batch.draw(iconRegion, cx, cy - iconSz * 0.5f, iconSz, iconSz)
            cx += iconSz + iconGap
        }
        drawPrimitives.drawTextLeft(batch, labelFont, labelDraw, cx, cy, fg, alpha)
        if (hasHk) {
            val hkColor = if (m.active) colors.ink else colors.dim
            drawPrimitives.drawTextLeft(batch, smallMonoFont(), m.hotkey, cx + labelW + hkGap, cy - 0.5f, hkColor, alpha * 0.85f)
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
        compact: Boolean = false,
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

        if (compact) {
            // Compact 2-column card (`ADR-023` §6): left centered icon + right 2-row (title on top, price & queue badge below).
            val iconPadL = 5f
            val iconBox = 26f
            val unitReg = m.unitIconTypeId?.let(unitIconProvider)
            if (unitReg != null) {
                val asp = unitReg.regionWidth.toFloat() / unitReg.regionHeight.coerceAtLeast(1).toFloat()
                val dw = if (asp >= 1f) iconBox else iconBox * asp
                val dh = if (asp >= 1f) iconBox / asp else iconBox
                if (isBone) {
                    batch.setColor(1f, 1f, 1f, alpha)
                } else {
                    batch.setColor(colors.disabledUnitTint.r, colors.disabledUnitTint.g, colors.disabledUnitTint.b, colors.disabledUnitTint.a * alpha)
                }
                batch.draw(unitReg, x + iconPadL + (iconBox - dw) * 0.5f, y + (h - dh) * 0.5f, dw, dh)
            } else {
                val cmdName = m.commandIconName ?: "rw-info"
                val cmdReg = commandIconProvider(cmdName)
                if (cmdReg != null) {
                    val sz = 20f
                    val icColor = if (isBone) colors.ink else colors.disabledIcon
                    batch.setColor(icColor.r, icColor.g, icColor.b, icColor.a * alpha)
                    batch.draw(cmdReg, x + iconPadL + (iconBox - sz) * 0.5f, y + (h - sz) * 0.5f, sz, sz)
                }
            }
            val textX = x + iconPadL + iconBox + 4f
            val rightX = x + w - 5f
            val availTitleW = (rightX - textX).coerceAtLeast(24f)
            val titleDraw = drawPrimitives.ellipsize(keyBoldFont(), m.title, availTitleW)
            drawPrimitives.drawTextLeft(batch, keyBoldFont(), titleDraw, textX, y + h * 0.69f, fg, alpha)

            var bottomRightLimit = rightX
            if (m.queueBadgeCount > 0) {
                val badgeText = m.queueBadgeCount.toString()
                glyphLayout.setText(smallMonoFont(), badgeText)
                val bw = (glyphLayout.width + 6f).coerceAtLeast(15f)
                val bh = 14f
                val bx = rightX - bw
                val by = y + 5f
                drawPrimitives.fillRect(batch, white, bx, by, bw, bh, colors.rust, alpha)
                drawPrimitives.drawTextCenter(batch, smallMonoFont(), badgeText, bx + bw * 0.5f, by + bh * 0.5f, colors.queueCountBadgeText, alpha)
                bottomRightLimit = bx - 3f
            }
            val subY = y + h * 0.27f
            if (m.priceText != null) {
                val priceStr = if (m.state == HudActionKeyState.SHORT_FUNDS) "▲${m.priceText}" else m.priceText
                val priceColor = if (m.state == HudActionKeyState.SHORT_FUNDS) colors.amber else fg
                val pDraw = drawPrimitives.ellipsize(smallMonoFont(), priceStr, (bottomRightLimit - textX).coerceAtLeast(20f))
                drawPrimitives.drawTextLeft(batch, smallMonoFont(), pDraw, textX, subY, priceColor, alpha)
            } else if (m.noteText != null) {
                val noteColor = if (isBone) colors.noteInk else colors.dim
                val nDraw = drawPrimitives.ellipsize(smallFont(), m.noteText, (bottomRightLimit - textX).coerceAtLeast(20f))
                drawPrimitives.drawTextLeft(batch, smallFont(), nDraw, textX, subY, noteColor, alpha)
            }
            m.progress?.let { p ->
                val pw = w * p.coerceIn(0f, 1f)
                if (pw > 0.5f) {
                    drawPrimitives.fillRect(batch, white, x, y, pw, 3f, colors.rust, alpha)
                }
            }
            batch.packedColor = orig
            return
        }

        val iconPadL = 7f
        val iconTopY = y + h - 4f
        val unitReg = m.unitIconTypeId?.let(unitIconProvider)
        if (unitReg != null) {
            val maxSz = 25f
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
            val by = y + 7.5f
            drawPrimitives.fillRect(batch, white, bx, by, bw, bh, colors.rust, alpha)
            drawPrimitives.drawTextCenter(batch, smallMonoFont(), badgeText, bx + bw * 0.5f, by + bh * 0.5f, colors.queueCountBadgeText, alpha)
            bottomRightLimit = bx - 4f
        }
        val bottomTextCenterY = y + 14.5f
        if (m.hotkeyLabel != null) {
            val hkColor = if (isBone) colors.ink else colors.dim
            glyphLayout.setText(smallMonoFont(), m.hotkeyLabel)
            drawPrimitives.drawTextRight(batch, smallMonoFont(), m.hotkeyLabel, bottomRightLimit, bottomTextCenterY, hkColor, alpha * 0.65f)
            bottomRightLimit -= (glyphLayout.width + 4f)
        }

        val availNameW = (bottomRightLimit - (x + 7f)).coerceAtLeast(24f)
        val titleDraw = drawPrimitives.ellipsize(keyBoldFont(), m.title, availNameW)
        drawPrimitives.drawTextLeft(batch, keyBoldFont(), titleDraw, x + 7f, bottomTextCenterY, fg, alpha)

        m.progress?.let { p ->
            val pw = w * p.coerceIn(0f, 1f)
            if (pw > 0.5f) {
                drawPrimitives.fillRect(batch, white, x, y, pw, 4f, colors.rust, alpha)
            }
        }

        batch.packedColor = orig
    }

    fun classifyTouchPreviewControl(key: HudActionKeyModel?): TouchPreviewControlKind {
        if (key == null || key.isTargetAction) return TouchPreviewControlKind.NONE
        return when {
            key.id.startsWith("produce:") || key.supportsTouchStepper -> TouchPreviewControlKind.QUANTITY_STEPPER
            key.id.startsWith("upgrade:") -> TouchPreviewControlKind.UPGRADE_ACTION
            else -> TouchPreviewControlKind.NONE
        }
    }

    fun computeTouchPreviewCardLayout(
        tip: HudActionTooltipModel,
        key: HudActionKeyModel?,
        anchorLeft: Float,
        hoveredKeyTopY: Float,
        stageHeight: Float,
        touchControls: Boolean,
        detachedMinimapBottomY: Float? = null,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
    ): TouchPreviewCardLayout {
        val padH = 12f
        val padV = 10f
        val innerW = UiTokens.TOOLTIP_WIDTH - padH * 2f
        val descLines = if (tip.description.isNotBlank()) drawPrimitives.wrapText(smallFont(), tip.description, innerW, 3) else emptyList()
        val controlKind = if (touchControls) classifyTouchPreviewControl(key) else TouchPreviewControlKind.NONE
        val controlRowH = if (controlKind != TouchPreviewControlKind.NONE) TOUCH_PREVIEW_CONTROL_H else 0f
        val rect = HudActionGridLayout.computeHoverTooltipBounds(
            anchorLeft = anchorLeft,
            hoveredKeyTopY = hoveredKeyTopY,
            stageHeight = stageHeight,
            descLineCount = descLines.size,
            rowCount = tip.rows.size,
            hasFootnote = tip.footnote.isNotBlank(),
            touchControlRowHeight = controlRowH,
            detachedMinimapBottomY = detachedMinimapBottomY,
            safeInsets = safeInsets,
        )
        if (controlKind == TouchPreviewControlKind.NONE || key == null) {
            return TouchPreviewCardLayout(rect, TouchPreviewControlKind.NONE)
        }
        val ctrlY = rect.y + padV
        val ctrlLeft = rect.x + padH
        return when (controlKind) {
            TouchPreviewControlKind.QUANTITY_STEPPER -> {
                val btnW = TOUCH_STEPPER_BTN_W
                TouchPreviewCardLayout(
                    cardRect = rect,
                    controlKind = controlKind,
                    minusRect = Rectangle(ctrlLeft, ctrlY, btnW, TOUCH_PREVIEW_CONTROL_H),
                    plusRect = Rectangle(ctrlLeft + innerW - btnW, ctrlY, btnW, TOUCH_PREVIEW_CONTROL_H),
                )
            }
            TouchPreviewControlKind.UPGRADE_ACTION -> {
                val showCancel = key.cancelEnabled
                val showExec = key.enabled || !showCancel
                when {
                    showCancel && showExec -> {
                        val gap = 8f
                        val halfW = (innerW - gap) * 0.5f
                        TouchPreviewCardLayout(
                            cardRect = rect,
                            controlKind = controlKind,
                            cancelUpgradeRect = Rectangle(ctrlLeft, ctrlY, halfW, TOUCH_PREVIEW_CONTROL_H),
                            execUpgradeRect = Rectangle(ctrlLeft + halfW + gap, ctrlY, halfW, TOUCH_PREVIEW_CONTROL_H),
                        )
                    }
                    showCancel -> TouchPreviewCardLayout(
                        cardRect = rect,
                        controlKind = controlKind,
                        cancelUpgradeRect = Rectangle(ctrlLeft, ctrlY, innerW, TOUCH_PREVIEW_CONTROL_H),
                    )
                    else -> TouchPreviewCardLayout(
                        cardRect = rect,
                        controlKind = controlKind,
                        execUpgradeRect = Rectangle(ctrlLeft, ctrlY, innerW, TOUCH_PREVIEW_CONTROL_H),
                    )
                }
            }
            TouchPreviewControlKind.NONE -> TouchPreviewCardLayout(rect, TouchPreviewControlKind.NONE)
        }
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
        touchControlVisual: TouchPreviewCardVisualState? = null,
        detachedMinimapBottomY: Float? = null,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
    ): Rectangle {
        val padH = 12f
        val padV = 10f
        val innerW = UiTokens.TOOLTIP_WIDTH - padH * 2f
        val descLines = if (tip.description.isNotBlank()) drawPrimitives.wrapText(smallFont(), tip.description, innerW, 3) else emptyList()
        val rect = touchControlVisual?.layout?.cardRect ?: HudActionGridLayout.computeHoverTooltipBounds(
            anchorLeft = anchorLeft,
            hoveredKeyTopY = hoveredKeyTopY,
            stageHeight = stageHeight,
            descLineCount = descLines.size,
            rowCount = tip.rows.size,
            hasFootnote = tip.footnote.isNotBlank(),
            detachedMinimapBottomY = detachedMinimapBottomY,
            safeInsets = safeInsets,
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
            val isTouchHint = touchControls && (
                tip.footnote == UiStrings.get("touchPreviewHint", activeLanguage) ||
                    tip.footnote == UiStrings.get("touch.preview.stepperHint", activeLanguage)
                )
            val footColor = if (isTouchHint) colors.value else colors.dim
            val footFont = if (isTouchHint && touchControlVisual == null) keyBoldFont() else smallFont()
            drawPrimitives.drawTextLeft(batch, footFont, drawPrimitives.ellipsize(footFont, tip.footnote, innerW), tipX + padH, cy, footColor, alpha)
        }

        if (touchControls && touchControlVisual != null && touchControlVisual.layout.controlKind != TouchPreviewControlKind.NONE) {
            val layout = touchControlVisual.layout
            val ctrlTop = tipY + padV + TOUCH_PREVIEW_CONTROL_H
            drawPrimitives.fillRect(batch, white, tipX + padH, ctrlTop + 5f, innerW, 1f, colors.hair, alpha)
            when (layout.controlKind) {
                TouchPreviewControlKind.QUANTITY_STEPPER -> {
                    layout.minusRect?.let { r ->
                        val bg = when {
                            !touchControlVisual.canDecrement -> colors.well
                            touchControlVisual.minusPressed -> theme.outGame.dangerHoverBg
                            else -> colors.cell
                        }
                        val border = if (touchControlVisual.canDecrement) colors.line else colors.hair
                        val fg = when {
                            !touchControlVisual.canDecrement -> colors.dim
                            touchControlVisual.minusPressed -> theme.outGame.dangerHoverFg
                            else -> colors.boneHi
                        }
                        drawPrimitives.fillRect(batch, white, r.x, r.y, r.width, r.height, bg, alpha)
                        drawPrimitives.strokeRect(batch, white, r.x, r.y, r.width, r.height, border, alpha)
                        drawPrimitives.drawTextCenter(batch, tooltipTitleFont(), "−", r.x + r.width * 0.5f, r.y + r.height * 0.5f, fg, alpha)
                    }
                    // Center total queued count readout (`xx`)
                    val countBgX = (layout.minusRect?.let { it.x + it.width + 6f } ?: (tipX + padH))
                    val countBgRight = (layout.plusRect?.x?.minus(6f) ?: (tipX + tipW - padH))
                    val countW = (countBgRight - countBgX).coerceAtLeast(24f)
                    val countY = tipY + padV
                    drawPrimitives.fillRect(batch, white, countBgX, countY, countW, TOUCH_PREVIEW_CONTROL_H, colors.well, alpha)
                    drawPrimitives.strokeRect(batch, white, countBgX, countY, countW, TOUCH_PREVIEW_CONTROL_H, colors.hair, alpha)
                    val countColor = if (touchControlVisual.queueCount > 0) colors.amber else colors.dim
                    drawPrimitives.drawTextCenter(
                        batch,
                        countMonoFont(),
                        touchControlVisual.queueCount.toString(),
                        countBgX + countW * 0.5f,
                        countY + TOUCH_PREVIEW_CONTROL_H * 0.5f,
                        countColor,
                        alpha,
                    )
                    layout.plusRect?.let { r ->
                        val bg = when {
                            !touchControlVisual.canIncrement -> colors.well
                            touchControlVisual.plusPressed -> colors.rust
                            else -> colors.bone
                        }
                        val border = when {
                            !touchControlVisual.canIncrement -> colors.hair
                            touchControlVisual.plusPressed -> colors.amber
                            else -> colors.boneHi
                        }
                        val fg = when {
                            !touchControlVisual.canIncrement -> colors.dim
                            touchControlVisual.plusPressed -> colors.well
                            else -> colors.ink
                        }
                        drawPrimitives.fillRect(batch, white, r.x, r.y, r.width, r.height, bg, alpha)
                        drawPrimitives.strokeRect(batch, white, r.x, r.y, r.width, r.height, border, alpha)
                        drawPrimitives.drawTextCenter(batch, tooltipTitleFont(), "+", r.x + r.width * 0.5f, r.y + r.height * 0.5f, fg, alpha)
                    }
                }
                TouchPreviewControlKind.UPGRADE_ACTION -> {
                    layout.cancelUpgradeRect?.let { r ->
                        val bg = if (touchControlVisual.cancelUpgradePressed) theme.outGame.dangerHoverBg else theme.outGame.dangerBg
                        val fg = if (touchControlVisual.cancelUpgradePressed) theme.outGame.dangerHoverFg else theme.outGame.dangerFg
                        drawPrimitives.fillRect(batch, white, r.x, r.y, r.width, r.height, bg, alpha)
                        drawPrimitives.strokeRect(batch, white, r.x, r.y, r.width, r.height, colors.foe, alpha)
                        drawPrimitives.drawTextCenter(
                            batch,
                            commandFont(),
                            drawPrimitives.ellipsize(commandFont(), UiStrings.get("touch.preview.cancelUpgrade", activeLanguage), r.width - 10f),
                            r.x + r.width * 0.5f,
                            r.y + r.height * 0.5f,
                            fg,
                            alpha,
                        )
                    }
                    layout.execUpgradeRect?.let { r ->
                        val enabled = touchControlVisual.canExecUpgrade
                        val bg = when {
                            !enabled -> colors.well
                            touchControlVisual.execUpgradePressed -> colors.rust
                            else -> colors.bone
                        }
                        val border = when {
                            !enabled -> colors.hair
                            touchControlVisual.execUpgradePressed -> colors.amber
                            else -> colors.boneHi
                        }
                        val fg = when {
                            !enabled -> colors.dim
                            touchControlVisual.execUpgradePressed -> colors.well
                            else -> colors.ink
                        }
                        drawPrimitives.fillRect(batch, white, r.x, r.y, r.width, r.height, bg, alpha)
                        drawPrimitives.strokeRect(batch, white, r.x, r.y, r.width, r.height, border, alpha)
                        drawPrimitives.drawTextCenter(
                            batch,
                            commandFont(),
                            drawPrimitives.ellipsize(commandFont(), UiStrings.get("touch.preview.execUpgrade", activeLanguage), r.width - 10f),
                            r.x + r.width * 0.5f,
                            r.y + r.height * 0.5f,
                            fg,
                            alpha,
                        )
                    }
                }
                TouchPreviewControlKind.NONE -> Unit
            }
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

    fun computeTargetModeCardLayout(
        card: HudTargetModeCardModel,
        stageWidth: Float,
        stageHeight: Float,
        systemBarRightX: Float,
        systemBarBottomY: Float,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
        battlefieldRightX: Float? = null,
    ): TargetModeCardLayout {
        val padH = 12f
        val padV = 9f
        val innerW = UiTokens.PLACEMENT_CARD_WIDTH - padH * 2f
        val descLines = if (card.description.isNotBlank()) drawPrimitives.wrapText(smallFont(), card.description, innerW, 2) else emptyList()
        val stackedFooter = needsStackedTargetCardFooter(card, innerW)
        val interactiveH = if (card.hasInteractiveTouchRow) TARGET_CARD_INTERACTIVE_H else 0f
        val bounds = HudActionGridLayout.computeTargetModeCardBounds(
            stageWidth = stageWidth,
            stageHeight = stageHeight,
            systemBarRightX = systemBarRightX,
            systemBarBottomY = systemBarBottomY,
            descLineCount = descLines.size,
            extraFooterRows = if (stackedFooter) 1 else 0,
            interactiveRowHeight = interactiveH,
            safeInsets = safeInsets,
            battlefieldRightX = battlefieldRightX,
        )
        if (!card.hasInteractiveTouchRow) {
            return TargetModeCardLayout(cardRect = bounds)
        }
        val rowY = bounds.y + padV
        val rowX = bounds.x + padH
        val hasTier = card.blueprintTierActionLabel != null
        val hasRebuild = card.showRebuildViewportAction
        return when {
            hasTier && hasRebuild -> {
                val gap = 8f
                val halfW = (innerW - gap) * 0.5f
                TargetModeCardLayout(
                    cardRect = bounds,
                    tierToggleRect = Rectangle(rowX, rowY, halfW, TARGET_CARD_INTERACTIVE_H),
                    rebuildViewportRect = Rectangle(rowX + halfW + gap, rowY, halfW, TARGET_CARD_INTERACTIVE_H),
                )
            }
            hasTier -> TargetModeCardLayout(
                cardRect = bounds,
                tierToggleRect = Rectangle(rowX, rowY, innerW, TARGET_CARD_INTERACTIVE_H),
            )
            else -> TargetModeCardLayout(
                cardRect = bounds,
                rebuildViewportRect = Rectangle(rowX, rowY, innerW, TARGET_CARD_INTERACTIVE_H),
            )
        }
    }

    fun computeTargetModeCardBounds(
        card: HudTargetModeCardModel,
        stageWidth: Float,
        stageHeight: Float,
        systemBarRightX: Float,
        systemBarBottomY: Float,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
        battlefieldRightX: Float? = null,
    ): Rectangle = computeTargetModeCardLayout(card, stageWidth, stageHeight, systemBarRightX, systemBarBottomY, safeInsets, battlefieldRightX).cardRect

    fun drawTargetModeCard(
        batch: Batch,
        white: TextureRegion,
        card: HudTargetModeCardModel,
        stageWidth: Float,
        stageHeight: Float,
        systemBarRightX: Float,
        systemBarBottomY: Float,
        alpha: Float,
        visualState: TargetModeCardVisualState = TargetModeCardVisualState(),
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
        battlefieldRightX: Float? = null,
    ) {
        val padH = 12f
        val padV = 9f
        val cardW = UiTokens.PLACEMENT_CARD_WIDTH
        val innerW = cardW - padH * 2f
        val descLines = if (card.description.isNotBlank()) drawPrimitives.wrapText(smallFont(), card.description, innerW, 2) else emptyList()
        val stackedFooter = needsStackedTargetCardFooter(card, innerW)
        val layout = computeTargetModeCardLayout(card, stageWidth, stageHeight, systemBarRightX, systemBarBottomY, safeInsets, battlefieldRightX)
        val bounds = layout.cardRect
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

        val interactiveLift = if (card.hasInteractiveTouchRow) TARGET_CARD_INTERACTIVE_H + 8f else 0f
        val statusColor = if (card.statusIsWarning) colors.amber else colors.value
        val footerFont = smallFont()
        if (stackedFooter) {
            val statusY = cardY + padV + interactiveLift + 23f
            val hintY = cardY + padV + interactiveLift + 7f
            drawPrimitives.fillRect(batch, white, cardX + padH, statusY + 11f, innerW, 1f, colors.hair, alpha)
            drawPrimitives.drawTextLeft(batch, footerFont, drawPrimitives.ellipsize(footerFont, card.statusText, innerW), cardX + padH, statusY, statusColor, alpha)
            drawPrimitives.drawTextLeft(batch, footerFont, drawPrimitives.ellipsize(footerFont, card.cancelHint, innerW), cardX + padH, hintY, colors.dim, alpha)
        } else {
            val footerY = cardY + padV + interactiveLift + 7f
            drawPrimitives.fillRect(batch, white, cardX + padH, footerY + 11f, innerW, 1f, colors.hair, alpha)
            drawPrimitives.drawTextLeft(batch, footerFont, card.statusText, cardX + padH, footerY, statusColor, alpha)
            drawPrimitives.drawTextRight(batch, footerFont, card.cancelHint, cardX + cardW - padH, footerY, colors.dim, alpha)
        }

        layout.tierToggleRect?.let { r ->
            val label = card.blueprintTierActionLabel.orEmpty()
            val isBaseOnly = card.blueprintForceBaseTier
            val bg = when {
                visualState.tierPressed -> colors.cellHover
                isBaseOnly -> colors.rust
                else -> colors.cell
            }
            val border = if (isBaseOnly) colors.amber else colors.value
            val fg = if (isBaseOnly) colors.well else colors.boneHi
            drawPrimitives.fillRect(batch, white, r.x, r.y, r.width, r.height, bg, alpha)
            drawPrimitives.strokeRect(batch, white, r.x, r.y, r.width, r.height, border, alpha)
            if (isBaseOnly) {
                drawPrimitives.strokeRect(batch, white, r.x + 1f, r.y + 1f, r.width - 2f, r.height - 2f, border, alpha)
            }
            drawPrimitives.drawTextCenter(
                batch,
                commandFont(),
                drawPrimitives.ellipsize(commandFont(), label, r.width - 10f),
                r.x + r.width * 0.5f,
                r.y + r.height * 0.5f,
                fg,
                alpha,
            )
        }

        layout.rebuildViewportRect?.let { r ->
            val label = card.rebuildViewportLabel.orEmpty()
            val enabled = card.rebuildViewportEnabled
            val bg = when {
                !enabled -> colors.well
                visualState.rebuildViewportPressed -> colors.rust
                else -> colors.bone
            }
            val border = when {
                !enabled -> colors.hair
                visualState.rebuildViewportPressed -> colors.amber
                else -> colors.boneHi
            }
            val fg = when {
                !enabled -> colors.dim
                visualState.rebuildViewportPressed -> colors.well
                else -> colors.ink
            }
            drawPrimitives.fillRect(batch, white, r.x, r.y, r.width, r.height, bg, alpha)
            drawPrimitives.strokeRect(batch, white, r.x, r.y, r.width, r.height, border, alpha)
            drawPrimitives.drawTextCenter(
                batch,
                commandFont(),
                drawPrimitives.ellipsize(commandFont(), label, r.width - 10f),
                r.x + r.width * 0.5f,
                r.y + r.height * 0.5f,
                fg,
                alpha,
            )
        }
    }

    companion object {
        const val TOUCH_PREVIEW_CONTROL_H: Float = 44f
        const val TOUCH_STEPPER_BTN_W: Float = 64f
        const val TARGET_CARD_INTERACTIVE_H: Float = 34f
    }
}
