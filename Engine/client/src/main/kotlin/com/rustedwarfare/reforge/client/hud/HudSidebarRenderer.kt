package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Thin GL rendering adapter for the right adaptive sidebar sections of [InGameHudOverlay]:
 * rail chrome, credits row, multi-type selection chips, unit selection card with segmented stat bars,
 * cargo section, ordnance stockpile pips, and production/upgrade queue slots (`ENG-P024-006`).
 */
internal class HudSidebarRenderer(
    private val drawPrimitives: HudDrawPrimitives,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val unitIconProvider: (String) -> TextureRegion?,
    private val themeProvider: UiThemeProvider,
    private val commandIconProvider: (String) -> TextureRegion? = { null },
) {
    private val theme: UiTheme get() = themeProvider.currentTheme()
    private val colors: UiThemeColors get() = theme.colors
    private val metrics: UiThemeMetrics get() = theme.metrics
    private val glyphLayout get() = drawPrimitives.glyphLayout

    private val cachedTypeChipRects = Array(HudSidebarProjection.MAX_TYPE_CHIPS + 1) { Rectangle() }
    private val cachedQueueSlotRects = Array(5) { Rectangle() }
    private val scratchBadgeRect = Rectangle()

    private fun titleFont(): BitmapFont = fontsProvider()?.title ?: fallbackFontProvider()
    private fun smallFont(): BitmapFont = fontsProvider()?.small ?: fallbackFontProvider()
    private fun creditsMonoFont(): BitmapFont = fontsProvider()?.creditsMono ?: fallbackFontProvider()
    private fun countMonoFont(): BitmapFont = fontsProvider()?.countMono ?: fallbackFontProvider()
    private fun smallMonoFont(): BitmapFont = fontsProvider()?.smallMono ?: fallbackFontProvider()
    private fun captionMonoFont(): BitmapFont = fontsProvider()?.captionMono ?: fallbackFontProvider()

    fun drawSidebar(
        batch: Batch,
        white: TextureRegion,
        layout: HudOverlayLayout,
        snap: HudSnapshot,
        externalActionsH: Float,
        isChipHovered: (Int) -> Boolean,
        isQueueSlotHovered: (Int) -> Boolean,
        alpha: Float,
        globalBuildHovered: Boolean = false,
        showTouchClearButton: Boolean = false,
        clearButtonHovered: Boolean = false,
        touchControls: Boolean = false,
        chipLongPressProgress: (Int) -> Float = { 0f },
    ) {
        val railH = (layout.sidebarTop - layout.sidebarBottom).coerceAtLeast(0f)
        if (railH <= 0f) return
        val compact = layout.compact
        val totalRailW = layout.sidebarTotalWidth

        val bodyTop = layout.sidebarBodyTop
        val bodyH = (bodyTop - layout.sidebarBottom).coerceAtLeast(0f)
        if (bodyH > 0f) {
            drawPrimitives.fillRect(batch, white, layout.sidebarLeft, layout.sidebarBottom, totalRailW, bodyH, colors.rail, alpha)
        }
        // Fill safe-top / safe-right gutter around the top minimap so the rail background stays flush to physical screen edges.
        if (layout.minimapDock == MinimapDockPosition.SIDEBAR_TOP) {
            val mm = layout.minimapRect
            val topStripH = (layout.sidebarTop - (mm.y + mm.height)).coerceAtLeast(0f)
            if (topStripH > 0.25f) {
                drawPrimitives.fillRect(batch, white, layout.sidebarLeft, mm.y + mm.height, totalRailW, topStripH, colors.rail, alpha)
            }
            if (layout.safeRightInset > 0.25f) {
                drawPrimitives.fillRect(batch, white, layout.sidebarLeft + layout.sidebarWidth, mm.y, layout.safeRightInset, mm.height, colors.rail, alpha)
            }
        }
        drawPrimitives.fillRect(batch, white, layout.sidebarLeft, layout.sidebarBottom, 1f, railH, colors.line, alpha)
        drawPrimitives.fillRect(batch, white, layout.sidebarLeft, layout.sidebarBottom, totalRailW, 1f, colors.line, alpha)
        if (layout.minimapDock == MinimapDockPosition.SIDEBAR_LEFT) {
            val mm = layout.minimapRect
            drawPrimitives.fillRect(batch, white, mm.x, mm.y, 1f, mm.height, colors.line, alpha)
            drawPrimitives.fillRect(batch, white, mm.x, mm.y, mm.width, 1f, colors.line, alpha)
        } else {
            drawPrimitives.fillRect(batch, white, layout.sidebarLeft, layout.minimapRect.y, totalRailW, 1f, colors.line, alpha)
        }

        val cr = layout.creditsRect
        val padH = UiTokens.SIDEBAR_PAD_H
        val fundsLabelRightX = if (compact) {
            cr.x + padH - 6f
        } else {
            val fundsLabel = UiStrings.get("funds", snap.language)
            drawPrimitives.drawTextLeft(
                batch, smallFont(), fundsLabel,
                cr.x + padH, cr.y + cr.height * 0.5f, colors.dim, alpha,
            )
            glyphLayout.setText(smallFont(), fundsLabel)
            cr.x + padH + glyphLayout.width
        }
        val creditsRightX = if (snap.hasAliveBuilder) {
            val btnSize = UiTokens.globalBuildButtonSize(touchControls, compact)
            val bx = cr.x + cr.width - padH - btnSize
            val by = cr.y + (cr.height - btnSize) * 0.5f
            val bg = when {
                snap.globalBuildPanelOpen -> colors.rust
                globalBuildHovered -> colors.cellHover
                else -> colors.well
            }
            val border = if (snap.globalBuildPanelOpen) colors.rust else colors.line
            drawPrimitives.fillRect(batch, white, bx, by, btnSize, btnSize, bg, alpha)
            drawPrimitives.strokeRect(batch, white, bx, by, btnSize, btnSize, border, alpha)
            val icon = commandIconProvider("rw-build")
            if (icon != null) {
                val iconSz = if (compact) 16f else 15f
                val tint = if (snap.globalBuildPanelOpen) colors.well else colors.dim
                batch.setColor(tint.r, tint.g, tint.b, alpha)
                batch.draw(icon, bx + (btnSize - iconSz) * 0.5f, by + (btnSize - iconSz) * 0.5f, iconSz, iconSz)
            } else {
                val fg = if (snap.globalBuildPanelOpen) colors.well else colors.dim
                drawPrimitives.drawTextCenter(batch, countMonoFont(), "B", bx + btnSize * 0.5f, by + btnSize * 0.5f, fg, alpha)
            }
            bx - 6f
        } else {
            cr.x + cr.width - padH
        }
        val isNumericCredits = snap.creditsText.startsWith("$") ||
            snap.creditsText.startsWith("-") ||
            snap.creditsText.firstOrNull()?.isDigit() == true
        val creditsFont = when {
            compact && isNumericCredits -> countMonoFont()
            isNumericCredits -> creditsMonoFont()
            else -> titleFont()
        }
        val creditsColor = if (isNumericCredits) colors.text else colors.amber
        val cy = cr.y + cr.height * 0.5f + 1f
        val incRate = snap.incomePerSecond
        val fullIncText = if (isNumericCredits) snap.incomeText?.takeIf { it.isNotBlank() } else null
        if (compact) {
            // Compact credits row: left-aligned $amount, right-aligned +income/s before build button.
            if (fullIncText != null && incRate != null) {
                val incFont = smallMonoFont()
                val roundedInc = kotlin.math.round(incRate).toInt()
                val incColor = when {
                    roundedInc > 0 -> colors.value
                    roundedInc < 0 -> colors.amber
                    else -> colors.dim
                }
                glyphLayout.setText(creditsFont, snap.creditsText)
                val creditsW = glyphLayout.width
                val leftX = cr.x + padH
                val gap = 4f
                glyphLayout.setText(incFont, fullIncText)
                val fullIncW = glyphLayout.width
                val chosenIncText = when {
                    leftX + creditsW + gap + fullIncW <= creditsRightX -> fullIncText
                    else -> {
                        val compactInc = HudSidebarProjection.formatIncomePerSecond(incRate, compact = true)
                        glyphLayout.setText(incFont, compactInc)
                        if (leftX + creditsW + gap + glyphLayout.width <= creditsRightX) compactInc else null
                    }
                }
                drawPrimitives.drawTextLeft(batch, creditsFont, snap.creditsText, leftX, cy, creditsColor, alpha)
                if (chosenIncText != null) {
                    drawPrimitives.drawTextRight(batch, incFont, chosenIncText, creditsRightX, cy, incColor, alpha)
                }
            } else {
                drawPrimitives.drawTextLeft(batch, creditsFont, snap.creditsText, cr.x + padH, cy, creditsColor, alpha)
            }
        } else if (fullIncText != null && incRate != null) {
            val incFont = smallMonoFont()
            val roundedInc = kotlin.math.round(incRate).toInt()
            val incColor = when {
                roundedInc > 0 -> colors.value
                roundedInc < 0 -> colors.amber
                else -> colors.dim
            }
            glyphLayout.setText(creditsFont, snap.creditsText)
            val creditsW = glyphLayout.width
            val minLeftX = fundsLabelRightX + 6f
            val gap = 4f
            glyphLayout.setText(incFont, fullIncText)
            val fullIncW = glyphLayout.width
            val chosenIncText: String?
            val chosenIncW: Float
            if (creditsRightX - fullIncW - gap - creditsW >= minLeftX) {
                chosenIncText = fullIncText
                chosenIncW = fullIncW
            } else {
                val compactInc = HudSidebarProjection.formatIncomePerSecond(incRate, compact = true)
                glyphLayout.setText(incFont, compactInc)
                val compactW = glyphLayout.width
                if (creditsRightX - compactW - gap - creditsW >= minLeftX) {
                    chosenIncText = compactInc
                    chosenIncW = compactW
                } else {
                    chosenIncText = null
                    chosenIncW = 0f
                }
            }
            if (chosenIncText != null) {
                drawPrimitives.drawTextRight(batch, incFont, chosenIncText, creditsRightX, cy, incColor, alpha)
                drawPrimitives.drawTextRight(batch, creditsFont, snap.creditsText, creditsRightX - chosenIncW - gap, cy, creditsColor, alpha)
            } else {
                drawPrimitives.drawTextRight(batch, creditsFont, snap.creditsText, creditsRightX, cy, creditsColor, alpha)
            }
        } else {
            drawPrimitives.drawTextRight(batch, creditsFont, snap.creditsText, creditsRightX, cy, creditsColor, alpha)
        }

        val chips = snap.typeChips
        val chipsRect = layout.typeChipsRect
        if (chips != null && chipsRect != null) {
            drawPrimitives.fillRect(batch, white, layout.sidebarLeft + 1f, chipsRect.y + chipsRect.height, totalRailW - 1f, 1f, colors.hair, alpha)
            drawTypeChips(batch, white, chips, chipsRect, isChipHovered, alpha, touchControls, compact, chipLongPressProgress)
        }

        val card = snap.selectionCard
        val cardRect = layout.cardRect
        if (card != null && cardRect != null) {
            drawPrimitives.fillRect(batch, white, layout.sidebarLeft + 1f, cardRect.y + cardRect.height, totalRailW - 1f, 1f, colors.hair, alpha)
            drawSelectionCard(batch, white, card, cardRect, snap.language, alpha, showTouchClearButton, clearButtonHovered, compact)
        }

        val cargo = snap.cargoSection
        val cargoRect = layout.cargoRect
        if (cargo != null && cargoRect != null) {
            drawPrimitives.fillRect(batch, white, layout.sidebarLeft + 1f, cargoRect.y + cargoRect.height, totalRailW - 1f, 1f, colors.hair, alpha)
            drawCargoSection(batch, white, cargo, cargoRect, snap.language, alpha)
        }

        val stockpile = snap.stockpileSection
        val stockpileRect = layout.stockpileRect
        if (stockpile != null && stockpileRect != null) {
            drawPrimitives.fillRect(batch, white, layout.sidebarLeft + 1f, stockpileRect.y + stockpileRect.height, totalRailW - 1f, 1f, colors.hair, alpha)
            drawStockpileSection(batch, white, stockpile, stockpileRect, snap.language, alpha)
        }

        val queue = snap.queueSection
        val qRect = layout.queueRect
        if (queue != null && qRect != null) {
            drawPrimitives.fillRect(batch, white, layout.sidebarLeft + 1f, qRect.y + qRect.height, totalRailW - 1f, 1f, colors.hair, alpha)
            drawQueueSection(batch, white, queue, qRect, snap.language, isQueueSlotHovered, alpha, touchControls, compact)
        }

        if (externalActionsH > 0f && snap.showActionsSection) {
            drawPrimitives.fillRect(batch, white, layout.sidebarLeft + 1f, layout.actionsTopY, totalRailW - 1f, 1f, colors.hair, alpha)
        }
    }

    private fun drawTypeChips(
        batch: Batch,
        white: TextureRegion,
        section: HudTypeChipsSection,
        rect: Rectangle,
        isChipHovered: (Int) -> Boolean,
        alpha: Float,
        touchControls: Boolean = false,
        compact: Boolean = false,
        chipLongPressProgress: (Int) -> Float = { 0f },
    ) {
        val count = HudOverlayLayoutEngine.populateTypeChipRects(rect, section, cachedTypeChipRects, touchControls, compact)
        section.chips.forEachIndexed { idx, chip ->
            if (idx >= count) return@forEachIndexed
            val r = cachedTypeChipRects[idx]
            val holdRatio = if (touchControls) chipLongPressProgress(idx).coerceIn(0f, 1f) else 0f
            val bg = when {
                chip.isPrimary -> colors.value
                isChipHovered(idx) -> colors.cellHover
                else -> colors.well
            }
            val border = when {
                holdRatio > 0.01f -> colors.amber
                chip.isPrimary -> colors.value
                else -> colors.line
            }
            val fg = if (chip.isPrimary) colors.well else colors.text
            drawPrimitives.fillRect(batch, white, r.x, r.y, r.width, r.height, bg, alpha)
            if (holdRatio > 0.01f) {
                drawPrimitives.fillRect(batch, white, r.x + 1f, r.y + 1f, (r.width - 2f) * holdRatio, 3f, colors.amber, alpha)
            }
            drawPrimitives.strokeRect(batch, white, r.x, r.y, r.width, r.height, border, alpha)
            val icon = unitIconProvider(chip.typeId)
            val iconSz = 16f
            val cy = r.y + r.height * 0.5f
            if (icon != null) {
                val asp = icon.regionWidth.toFloat() / icon.regionHeight.coerceAtLeast(1).toFloat()
                val dw = if (asp >= 1f) iconSz else iconSz * asp
                val dh = if (asp >= 1f) iconSz / asp else iconSz
                batch.setColor(1f, 1f, 1f, alpha)
                batch.draw(icon, r.x + 6f + (iconSz - dw) * 0.5f, cy - dh * 0.5f, dw, dh)
            }
            drawPrimitives.drawTextRight(batch, countMonoFont(), HudFormatters.formatGroupedInt(chip.count), r.x + r.width - 6f, cy, fg, alpha)
        }
        if (section.overflowCount > 0 && section.chips.size < count) {
            val overflowRect = cachedTypeChipRects[section.chips.size]
            drawPrimitives.fillRect(batch, white, overflowRect.x, overflowRect.y, overflowRect.width, overflowRect.height, colors.well, alpha)
            drawPrimitives.strokeRect(batch, white, overflowRect.x, overflowRect.y, overflowRect.width, overflowRect.height, colors.line, alpha)
            drawPrimitives.drawTextCenter(
                batch, countMonoFont(), "+${section.overflowCount}",
                overflowRect.x + overflowRect.width * 0.5f, overflowRect.y + overflowRect.height * 0.5f, colors.dim, alpha,
            )
        }
    }

    private fun drawCargoSection(
        batch: Batch,
        white: TextureRegion,
        cargo: HudCargoSection,
        rect: Rectangle,
        lang: UiLanguage,
        alpha: Float,
    ) {
        val padH = UiTokens.SIDEBAR_PAD_H
        val cy = rect.y + rect.height * 0.5f
        drawPrimitives.drawTextLeft(batch, smallFont(), UiStrings.get("cargo", lang), rect.x + padH, cy, colors.dim, alpha)

        val rightEdge = rect.x + rect.width - padH
        val capText = "/${cargo.capacity}"
        val occText = cargo.occupiedSlots.toString()
        glyphLayout.setText(captionMonoFont(), capText)
        val capW = glyphLayout.width
        glyphLayout.setText(countMonoFont(), occText)
        val occW = glyphLayout.width
        drawPrimitives.drawTextRight(batch, captionMonoFont(), capText, rightEdge, cy - 0.5f, colors.dim, alpha)
        drawPrimitives.drawTextRight(batch, countMonoFont(), occText, rightEdge - capW - 1f, cy + 0.5f, colors.text, alpha)
        val capacityLeft = rightEdge - capW - occW - 8f

        val labelColW = if (lang == UiLanguage.EN) 38f else 32f
        var cx = rect.x + padH + labelColW + 4f
        val chipH = 24f
        val chipY = rect.y + (rect.height - chipH) * 0.5f
        if (cargo.items.isEmpty()) {
            drawPrimitives.drawTextLeft(batch, smallFont(), UiStrings.get("empty", lang), cx, cy, colors.dim, alpha * 0.85f)
        } else {
            var rendered = 0
            for (item in cargo.items) {
                val cntText = item.count.toString()
                glyphLayout.setText(smallMonoFont(), cntText)
                val chipW = (5f + 16f + 4f + glyphLayout.width + 5f).coerceAtLeast(36f)
                if (cx + chipW > capacityLeft && rendered > 0) {
                    val remain = cargo.items.size - rendered
                    if (cx + 26f <= capacityLeft) {
                        drawPrimitives.drawTextLeft(batch, smallMonoFont(), "+$remain", cx + 2f, cy, colors.dim, alpha)
                    }
                    break
                }
                drawPrimitives.fillRect(batch, white, cx, chipY, chipW, chipH, colors.well, alpha)
                drawPrimitives.strokeRect(batch, white, cx, chipY, chipW, chipH, colors.line, alpha)
                val icon = unitIconProvider(item.typeId)
                if (icon != null) {
                    val iconSz = 16f
                    val asp = icon.regionWidth.toFloat() / icon.regionHeight.coerceAtLeast(1).toFloat()
                    val dw = if (asp >= 1f) iconSz else iconSz * asp
                    val dh = if (asp >= 1f) iconSz / asp else iconSz
                    batch.setColor(1f, 1f, 1f, alpha)
                    batch.draw(icon, cx + 5f + (iconSz - dw) * 0.5f, cy - dh * 0.5f, dw, dh)
                }
                drawPrimitives.drawTextRight(batch, smallMonoFont(), cntText, cx + chipW - 5f, cy, colors.text, alpha)
                cx += chipW + 4f
                rendered++
            }
        }
    }

    private fun drawStockpileSection(
        batch: Batch,
        white: TextureRegion,
        stock: HudStockpileSection,
        rect: Rectangle,
        lang: UiLanguage,
        alpha: Float,
    ) {
        val padH = UiTokens.SIDEBAR_PAD_H
        val cy = rect.y + rect.height * 0.5f
        drawPrimitives.drawTextLeft(batch, smallFont(), UiStrings.get("stock", lang), rect.x + padH, cy, colors.dim, alpha)

        val rightEdge = rect.x + rect.width - padH
        val capText = "/${stock.capacity}"
        val curText = stock.current.toString()
        glyphLayout.setText(captionMonoFont(), capText)
        val capW = glyphLayout.width
        glyphLayout.setText(countMonoFont(), curText)
        val curW = glyphLayout.width
        drawPrimitives.drawTextRight(batch, captionMonoFont(), capText, rightEdge, cy - 0.5f, colors.dim, alpha)
        drawPrimitives.drawTextRight(batch, countMonoFont(), curText, rightEdge - capW - 1f, cy + 0.5f, colors.text, alpha)
        val maxPipRight = rightEdge - capW - curW - 8f

        val labelColW = if (lang == UiLanguage.EN) 36f else 30f
        val startX = rect.x + padH + labelColW + 4f
        val availW = (maxPipRight - startX).coerceAtLeast(14f)
        val cap = stock.capacity.coerceAtLeast(1)
        val gap = if (cap <= 6) 4f else 2f
        val pipSize = minOf(HudOverlayLayoutEngine.STOCKPILE_PIP_SIZE, ((availW - (cap - 1) * gap) / cap).coerceAtLeast(4f))
        val pipY = rect.y + (rect.height - pipSize) * 0.5f
        var px = startX
        for (i in 0 until cap) {
            if (i < stock.current) {
                drawPrimitives.fillRect(batch, white, px, pipY, pipSize, pipSize, colors.value, alpha)
                drawPrimitives.strokeRect(batch, white, px, pipY, pipSize, pipSize, colors.line, alpha)
            } else {
                drawPrimitives.drawDashedRect(batch, white, px, pipY, pipSize, pipSize, colors.line, alpha * 0.78f, dash = 4f, gap = 3f)
            }
            px += pipSize + gap
        }
    }

    private fun drawSelectionCard(
        batch: Batch,
        white: TextureRegion,
        card: HudSelectionCardModel,
        rect: Rectangle,
        lang: UiLanguage,
        alpha: Float,
        showTouchClearButton: Boolean = false,
        clearButtonHovered: Boolean = false,
        compact: Boolean = false,
    ) {
        val leftPad = if (card.isEnemyOrNeutral) 14f else UiTokens.SIDEBAR_PAD_H
        if (card.isEnemyOrNeutral) {
            val stripeColor = card.ownerStripeRgb?.let { MatchPlayerColors.rgbToColor(it) } ?: colors.foe
            drawPrimitives.fillRect(batch, white, rect.x + 1f, rect.y, 4f, rect.height, stripeColor, alpha)
        }

        val padV = if (compact) UiTokens.SIDEBAR_PAD_V_COMPACT else UiTokens.SIDEBAR_PAD_V
        val topY = rect.y + rect.height - padV
        val iconSize = if (compact) UiTokens.ICON_BOX_SIZE_COMPACT else UiTokens.ICON_BOX_SIZE
        val iconX = rect.x + leftPad
        val iconY = topY - iconSize

        drawPrimitives.fillRect(batch, white, iconX, iconY, iconSize, iconSize, colors.iconWell, alpha)
        drawPrimitives.strokeRect(batch, white, iconX, iconY, iconSize, iconSize, colors.line, alpha)

        val iconRegion = unitIconProvider(card.typeId)
        if (iconRegion != null) {
            val maxIcon = if (compact) 24f else 28f
            val aspect = iconRegion.regionWidth.toFloat() / iconRegion.regionHeight.coerceAtLeast(1).toFloat()
            val drawW = if (aspect >= 1f) maxIcon else maxIcon * aspect
            val drawH = if (aspect >= 1f) maxIcon / aspect else maxIcon
            batch.setColor(1f, 1f, 1f, alpha)
            batch.draw(iconRegion, iconX + (iconSize - drawW) * 0.5f, iconY + (iconSize - drawH) * 0.5f, drawW, drawH)
        }

        val rightEdge = rect.x + rect.width - UiTokens.SIDEBAR_PAD_H
        val headerRightEdge = if (showTouchClearButton) {
            val btnSz = if (compact) UiTokens.TOUCH_CLEAR_BTN_SIZE_COMPACT else UiTokens.TOUCH_CLEAR_BTN_SIZE
            val bx = rect.x + rect.width - btnSz
            val by = rect.y + rect.height - btnSz
            val visSz = if (compact) 22f else 26f
            val vx = bx + (btnSz - visSz) * 0.5f
            val vy = by + (btnSz - visSz) * 0.5f
            val bg = if (clearButtonHovered) colors.cellHover else colors.well
            drawPrimitives.fillRect(batch, white, vx, vy, visSz, visSz, bg, alpha)
            drawPrimitives.strokeRect(batch, white, vx, vy, visSz, visSz, colors.line, alpha)
            drawPrimitives.drawTextCenter(batch, titleFont(), "×", vx + visSz * 0.5f, vy + visSz * 0.5f + 0.5f, colors.text, alpha)
            bx - 3f
        } else {
            rightEdge
        }
        val countFont = if (card.countText.startsWith("×")) countMonoFont() else smallFont()
        glyphLayout.setText(countFont, card.countText)
        val countW = glyphLayout.width
        val textX = iconX + iconSize + (if (compact) 7f else 9f)

        if (compact) {
            // Compact card (`ADR-023` §6): Row 1 = Name + inline income + ×N + ×; Row 2 = HP bar + value under name; extra bars below.
            val nameY = iconY + iconSize * 0.74f
            drawPrimitives.drawTextRight(batch, countFont, card.countText, headerRightEdge, nameY, colors.dim, alpha)
            val rightLimit = headerRightEdge - countW - 4f
            val sub = card.subtitleText?.takeIf { it.isNotBlank() }
            if (sub != null) {
                val subFont = smallFont()
                val subColor = when {
                    card.subtitleIsWarning -> colors.amber
                    card.subtitleIsIncome -> colors.value
                    else -> colors.dim
                }
                glyphLayout.setText(subFont, sub)
                val subW = glyphLayout.width
                val maxNameW = (rightLimit - textX - subW - 5f).coerceAtLeast(36f)
                val nameToDraw = drawPrimitives.ellipsize(titleFont(), card.displayName, maxNameW)
                drawPrimitives.drawTextLeft(batch, titleFont(), nameToDraw, textX, nameY, colors.text, alpha)
                glyphLayout.setText(titleFont(), nameToDraw)
                val subX = textX + glyphLayout.width + 5f
                if (subX + 12f < rightLimit) {
                    val subDraw = drawPrimitives.ellipsize(subFont, sub, (rightLimit - subX).coerceAtLeast(12f))
                    drawPrimitives.drawTextLeft(batch, subFont, subDraw, subX, nameY - 0.5f, subColor, alpha)
                }
            } else {
                val availNameW = (rightLimit - textX).coerceAtLeast(40f)
                val nameToDraw = drawPrimitives.ellipsize(titleFont(), card.displayName, availNameW)
                drawPrimitives.drawTextLeft(batch, titleFont(), nameToDraw, textX, nameY, colors.text, alpha)
            }

            val primaryBar = card.statBars.firstOrNull()
            if (primaryBar != null) {
                val hpY = iconY + iconSize * 0.22f
                val valColor = if (primaryBar.style == HudStatStyle.WARNING_AMBER) colors.amber else colors.text
                val fillColor = when (primaryBar.style) {
                    HudStatStyle.PROGRESS_RUST -> colors.rust
                    HudStatStyle.WARNING_AMBER -> colors.amber
                    HudStatStyle.NORMAL -> colors.value
                }
                val capFont = captionMonoFont()
                val maxW = if (primaryBar.maxText.isNotEmpty()) {
                    glyphLayout.setText(capFont, primaryBar.maxText)
                    glyphLayout.width
                } else 0f
                glyphLayout.setText(smallMonoFont(), primaryBar.currentText)
                val curW = glyphLayout.width
                val totalValW = curW + (if (maxW > 0f) maxW + 1f else 0f)
                val barW = (rightEdge - totalValW - 5f - textX).coerceAtLeast(28f)
                val barH = UiTokens.COMPACT_STAT_BAR_HEIGHT
                val barY = hpY - barH * 0.5f
                drawPrimitives.fillRect(batch, white, textX, barY, barW, barH, colors.well, alpha)
                val innerW = (barW - 2f).coerceAtLeast(0f)
                val fillW = innerW * primaryBar.ratio.coerceIn(0f, 1f)
                if (fillW > 0.5f) {
                    drawPrimitives.fillRect(batch, white, textX + 1f, barY + 1f, fillW, barH - 2f, fillColor, alpha)
                }
                for (q in 1..3) {
                    val tickX = textX + barW * (q * 0.25f)
                    drawPrimitives.fillRect(batch, white, tickX, barY + 1f, 1f, barH - 2f, colors.well, alpha)
                }
                drawPrimitives.strokeRect(batch, white, textX, barY, barW, barH, colors.line, alpha)
                if (primaryBar.maxText.isNotEmpty()) {
                    drawPrimitives.drawTextRight(batch, capFont, primaryBar.maxText, rightEdge, hpY - 0.5f, colors.dim, alpha)
                    drawPrimitives.drawTextRight(batch, smallMonoFont(), primaryBar.currentText, rightEdge - maxW - 1f, hpY, valColor, alpha)
                } else {
                    drawPrimitives.drawTextRight(batch, smallMonoFont(), primaryBar.currentText, rightEdge, hpY, valColor, alpha)
                }
            }

            if (card.statBars.size > 1) {
                val extraBars = card.statBars.drop(1)
                val rowLeft = rect.x + leftPad
                val rowRight = rightEdge
                val labelColW = if (lang == UiLanguage.EN) 38f else 28f
                val colGap = 5f
                val measuredValW = extraBars.maxOfOrNull { b ->
                    glyphLayout.setText(smallMonoFont(), b.currentText)
                    val cw = glyphLayout.width
                    val mw = if (b.maxText.isNotEmpty()) {
                        glyphLayout.setText(captionMonoFont(), b.maxText)
                        glyphLayout.width + 1f
                    } else 0f
                    cw + mw
                } ?: 0f
                val valColW = maxOf(56f, measuredValW)
                val barX = rowLeft + labelColW + colGap
                val barW = (rowRight - valColW - colGap - barX).coerceAtLeast(32f)
                val barH = UiTokens.COMPACT_STAT_BAR_HEIGHT
                var rowCenterY = iconY - 5f - HudOverlayLayoutEngine.COMPACT_STAT_ROW_H * 0.5f
                for (bar in extraBars) {
                    val labelColor = if (bar.style == HudStatStyle.WARNING_AMBER) colors.amber else colors.dim
                    val valColor = if (bar.style == HudStatStyle.WARNING_AMBER) colors.amber else colors.text
                    val fillColor = when (bar.style) {
                        HudStatStyle.PROGRESS_RUST -> colors.rust
                        HudStatStyle.WARNING_AMBER -> colors.amber
                        HudStatStyle.NORMAL -> colors.value
                    }
                    drawPrimitives.drawTextLeft(batch, smallFont(), UiStrings.get(bar.labelKey, lang), rowLeft, rowCenterY, labelColor, alpha)
                    val barY = rowCenterY - barH * 0.5f
                    drawPrimitives.fillRect(batch, white, barX, barY, barW, barH, colors.well, alpha)
                    val innerW = (barW - 2f).coerceAtLeast(0f)
                    val fillW = innerW * bar.ratio.coerceIn(0f, 1f)
                    if (fillW > 0.5f) {
                        drawPrimitives.fillRect(batch, white, barX + 1f, barY + 1f, fillW, barH - 2f, fillColor, alpha)
                    }
                    for (q in 1..3) {
                        val tickX = barX + barW * (q * 0.25f)
                        drawPrimitives.fillRect(batch, white, tickX, barY + 1f, 1f, barH - 2f, colors.well, alpha)
                    }
                    drawPrimitives.strokeRect(batch, white, barX, barY, barW, barH, colors.line, alpha)
                    if (bar.maxText.isNotEmpty()) {
                        val capFont = captionMonoFont()
                        glyphLayout.setText(capFont, bar.maxText)
                        val maxW = glyphLayout.width
                        drawPrimitives.drawTextRight(batch, capFont, bar.maxText, rowRight, rowCenterY - 0.5f, colors.dim, alpha)
                        drawPrimitives.drawTextRight(batch, smallMonoFont(), bar.currentText, rowRight - maxW - 1f, rowCenterY, valColor, alpha)
                    } else {
                        drawPrimitives.drawTextRight(batch, smallMonoFont(), bar.currentText, rowRight, rowCenterY, valColor, alpha)
                    }
                    rowCenterY -= (HudOverlayLayoutEngine.COMPACT_STAT_ROW_H + HudOverlayLayoutEngine.COMPACT_STAT_ROW_GAP)
                }
            }
            return
        }

        drawPrimitives.drawTextRight(batch, countFont, card.countText, headerRightEdge, topY - 8f, colors.dim, alpha)

        val availNameW = (headerRightEdge - countW - 6f - textX).coerceAtLeast(40f)
        val nameToDraw = drawPrimitives.ellipsize(titleFont(), card.displayName, availNameW)
        val nameCenterY = if (card.subtitleText != null) iconY + iconSize * 0.68f else iconY + iconSize * 0.5f
        drawPrimitives.drawTextLeft(batch, titleFont(), nameToDraw, textX, nameCenterY, colors.text, alpha)

        card.subtitleText?.let { sub ->
            val subColor = when {
                card.subtitleIsWarning -> colors.amber
                card.subtitleIsIncome -> colors.value
                else -> colors.dim
            }
            val availSubW = (headerRightEdge - textX).coerceAtLeast(40f)
            val subDraw = drawPrimitives.ellipsize(smallFont(), sub, availSubW)
            drawPrimitives.drawTextLeft(batch, smallFont(), subDraw, textX, iconY + iconSize * 0.25f, subColor, alpha)
        }

        if (card.statBars.isNotEmpty()) {
            val rowLeft = rect.x + leftPad
            val rowRight = rightEdge - 4f
            val labelColW = if (lang == UiLanguage.EN) 40f else 30f
            val colGap = if (lang == UiLanguage.EN) 6f else 8f
            val measuredValW = card.statBars.maxOfOrNull { b ->
                glyphLayout.setText(smallMonoFont(), b.currentText)
                val cw = glyphLayout.width
                val mw = if (b.maxText.isNotEmpty()) {
                    glyphLayout.setText(captionMonoFont(), b.maxText)
                    glyphLayout.width + 2f
                } else 0f
                cw + mw
            } ?: 0f
            val valColW = maxOf(UiTokens.STAT_VALUE_COL_WIDTH, measuredValW)
            val barX = rowLeft + labelColW + colGap
            val barW = (rowRight - valColW - colGap - barX).coerceAtLeast(36f)
            var rowCenterY = iconY - 8f - HudOverlayLayoutEngine.STAT_ROW_H * 0.5f

            for (bar in card.statBars) {
                val labelColor = if (bar.style == HudStatStyle.WARNING_AMBER) colors.amber else colors.dim
                val valColor = if (bar.style == HudStatStyle.WARNING_AMBER) colors.amber else colors.text
                val fillColor = when (bar.style) {
                    HudStatStyle.PROGRESS_RUST -> colors.rust
                    HudStatStyle.WARNING_AMBER -> colors.amber
                    HudStatStyle.NORMAL -> colors.value
                }

                drawPrimitives.drawTextLeft(batch, smallFont(), UiStrings.get(bar.labelKey, lang), rowLeft, rowCenterY, labelColor, alpha)

                val barY = rowCenterY - UiTokens.STAT_BAR_HEIGHT * 0.5f
                drawPrimitives.fillRect(batch, white, barX, barY, barW, UiTokens.STAT_BAR_HEIGHT, colors.well, alpha)
                val innerW = (barW - 2f).coerceAtLeast(0f)
                val fillW = innerW * bar.ratio.coerceIn(0f, 1f)
                if (fillW > 0.5f) {
                    drawPrimitives.fillRect(batch, white, barX + 1f, barY + 1f, fillW, UiTokens.STAT_BAR_HEIGHT - 2f, fillColor, alpha)
                }
                for (q in 1..3) {
                    val tickX = barX + barW * (q * 0.25f)
                    drawPrimitives.fillRect(batch, white, tickX, barY + 1f, 1f, UiTokens.STAT_BAR_HEIGHT - 2f, colors.well, alpha)
                }
                drawPrimitives.strokeRect(batch, white, barX, barY, barW, UiTokens.STAT_BAR_HEIGHT, colors.line, alpha)

                if (bar.maxText.isNotEmpty()) {
                    val capFont = captionMonoFont()
                    glyphLayout.setText(capFont, bar.maxText)
                    val maxW = glyphLayout.width
                    drawPrimitives.drawTextRight(batch, capFont, bar.maxText, rowRight, rowCenterY - 0.5f, colors.dim, alpha)
                    drawPrimitives.drawTextRight(batch, smallMonoFont(), bar.currentText, rowRight - maxW - 2f, rowCenterY, valColor, alpha)
                } else {
                    drawPrimitives.drawTextRight(batch, smallMonoFont(), bar.currentText, rowRight, rowCenterY, valColor, alpha)
                }

                rowCenterY -= (HudOverlayLayoutEngine.STAT_ROW_H + HudOverlayLayoutEngine.STAT_ROW_GAP)
            }
        }
    }

    private fun drawQueueSection(
        batch: Batch,
        white: TextureRegion,
        queue: HudQueueSection,
        rect: Rectangle,
        lang: UiLanguage,
        isQueueSlotHovered: (Int) -> Boolean,
        alpha: Float,
        touchControls: Boolean = false,
        compact: Boolean = false,
    ) {
        val padH = UiTokens.SIDEBAR_PAD_H
        val headerY = rect.y + rect.height * 0.5f
        drawPrimitives.drawTextLeft(batch, smallFont(), UiStrings.get(queue.labelKey, lang), rect.x + padH, headerY, colors.dim, alpha)

        HudOverlayLayoutEngine.populateQueueSlotRects(rect, lang, cachedQueueSlotRects, touchControls, compact)
        queue.slots.forEachIndexed { idx, slot ->
            val sr = cachedQueueSlotRects.getOrNull(idx) ?: return@forEachIndexed
            val sx = sr.x
            val slotY = sr.y
            val slotSize = sr.width
            val occupied = slot.typeId != null || slot.overflowCount > 0
            if (occupied) {
                val hovered = slot.typeId != null && isQueueSlotHovered(idx)
                drawPrimitives.fillRect(batch, white, sx, slotY, slotSize, slotSize, if (hovered) colors.cellHover else colors.iconWell, alpha)
                slot.progress?.let { p ->
                    val fillH = (slotSize - 2f) * p.coerceIn(0f, 1f)
                    if (fillH > 0.5f) {
                        drawPrimitives.fillRect(batch, white, sx + 1f, slotY + 1f, slotSize - 2f, fillH, colors.queueProgress, alpha)
                    }
                }
                val borderColor = when {
                    hovered -> colors.foe
                    slot.progress != null -> colors.rust
                    else -> colors.line
                }
                drawPrimitives.strokeRect(batch, white, sx, slotY, slotSize, slotSize, borderColor, alpha)
                if (slot.overflowCount > 0) {
                    drawPrimitives.drawTextCenter(
                        batch, captionMonoFont(), "+${slot.overflowCount}",
                        sx + slotSize * 0.5f, slotY + slotSize * 0.5f, colors.dim, alpha,
                    )
                } else if (slot.typeId != null) {
                    val region = unitIconProvider(slot.typeId)
                    if (region != null) {
                        val maxI = slotSize - 4f
                        val asp = region.regionWidth.toFloat() / region.regionHeight.coerceAtLeast(1).toFloat()
                        val dw = if (asp >= 1f) maxI else maxI * asp
                        val dh = if (asp >= 1f) maxI / asp else maxI
                        batch.setColor(1f, 1f, 1f, alpha)
                        batch.draw(region, sx + (slotSize - dw) * 0.5f, slotY + (slotSize - dh) * 0.5f, dw, dh)
                    }
                }
            } else {
                drawPrimitives.drawDashedRect(batch, white, sx, slotY, slotSize, slotSize, colors.line, alpha * 0.65f, dash = 4f, gap = 3f)
            }
        }

        val badgeFont = captionMonoFont()
        val strokeW = metrics.queueBadgeStrokeWidth.coerceAtLeast(0f)
        queue.slots.forEachIndexed { idx, slot ->
            if (slot.overflowCount > 0 || slot.typeId == null || slot.count < 2) return@forEachIndexed
            val sr = cachedQueueSlotRects.getOrNull(idx) ?: return@forEachIndexed
            val badgeText = HudFormatters.formatGroupedInt(slot.count)
            val badgeTextW = drawPrimitives.measureWidth(badgeFont, badgeText)
            val badgeTextH = glyphLayout.height
            HudOverlayLayoutEngine.populateQueueBadgeRect(sr, badgeTextW, badgeTextH, metrics, scratchBadgeRect)
            if (strokeW > 0.01f) {
                drawPrimitives.fillRect(
                    batch, white,
                    scratchBadgeRect.x - strokeW, scratchBadgeRect.y - strokeW,
                    scratchBadgeRect.width + strokeW * 2f, scratchBadgeRect.height + strokeW * 2f,
                    colors.queueCountBadgeStroke, alpha,
                )
            }
            drawPrimitives.fillRect(batch, white, scratchBadgeRect.x, scratchBadgeRect.y, scratchBadgeRect.width, scratchBadgeRect.height, colors.queueCountBadgeBg, alpha)
            drawPrimitives.drawTextCenter(
                batch, badgeFont, badgeText,
                scratchBadgeRect.x + scratchBadgeRect.width * 0.5f, scratchBadgeRect.y + scratchBadgeRect.height * 0.5f + 0.5f,
                colors.queueCountBadgeText, alpha,
            )
        }

        queue.progressPercent?.let { pct ->
            drawPrimitives.drawTextRight(batch, countMonoFont(), "$pct%", rect.x + rect.width - padH, headerY, colors.text, alpha)
        }
    }
}
