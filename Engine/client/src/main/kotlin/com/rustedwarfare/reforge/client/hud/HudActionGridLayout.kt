package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*

/**
 * Pure, zero-GL layout engine for [HudActionPanel]: common command adaptive grid,
 * attachment-slot + 2-column exclusive key scroll grid, left-docked hover tooltip bounds,
 * and battlefield top-center target-mode card bounds (`ENG-P024-006`).
 */
internal object HudActionGridLayout {

    data class CommonCommandGridLayout(
        val rowCount: Int,
        val totalHeight: Float,
        val rowSizes: List<Int>,
        val bounds: List<Rectangle>,
    )

    data class ExclusiveGridLayout(
        val gridContentWidth: Float,
        val gridContentHeight: Float,
        val needsScroll: Boolean,
        val scrollHeight: Float,
        val slotBounds: List<Rectangle>,
        val keyBounds: List<Rectangle>,
    )

    /**
     * Pure 1..6+ key adaptive grid layout per Phase VIII Spec §5.4.
     */
    fun computeCommonCommandGrid(
        commands: List<HudCommonCommandModel>,
        availWidth: Float,
        keyHeight: Float,
        gap: Float = UiTokens.KEY_GAP,
        touchControls: Boolean = false,
        measureRequiredWidth: (HudCommonCommandModel) -> Float,
    ): CommonCommandGridLayout {
        if (commands.isEmpty()) {
            return CommonCommandGridLayout(0, 0f, emptyList(), emptyList())
        }
        val col3W = (availWidth - gap * 2f) / 3f
        val minComfort3Col = if (touchControls) 64f else 56f
        fun fitsIn3Col(slice: List<HudCommonCommandModel>): Boolean =
            col3W >= minComfort3Col && slice.all { measureRequiredWidth(it) <= col3W + 0.5f }

        val rows: List<List<Int>> = when (val n = commands.size) {
            1 -> listOf(listOf(0))
            2 -> listOf(listOf(0, 1))
            3 -> if (fitsIn3Col(commands)) {
                listOf(listOf(0, 1, 2))
            } else {
                listOf(listOf(0, 1), listOf(2))
            }
            4 -> listOf(listOf(0, 1), listOf(2, 3))
            5 -> when {
                fitsIn3Col(commands.subList(0, 3)) -> listOf(listOf(0, 1, 2), listOf(3, 4))
                fitsIn3Col(commands.subList(2, 5)) -> listOf(listOf(0, 1), listOf(2, 3, 4))
                else -> listOf(listOf(0, 1), listOf(2, 3), listOf(4))
            }
            6 -> if (fitsIn3Col(commands)) {
                listOf(listOf(0, 1, 2), listOf(3, 4, 5))
            } else {
                listOf(listOf(0, 1), listOf(2, 3), listOf(4, 5))
            }
            else -> (0 until n).chunked(2)
        }

        val rowCount = rows.size
        val totalH = rowCount * keyHeight + (rowCount - 1) * gap
        val bounds = arrayOfNulls<Rectangle>(commands.size)
        rows.forEachIndexed { rowIdx, indices ->
            val cols = indices.size
            val cellW = ((availWidth - (cols - 1) * gap) / cols.toFloat()).coerceAtLeast(36f)
            val cellY = totalH - (rowIdx + 1) * keyHeight - rowIdx * gap
            indices.forEachIndexed { colIdx, cmdIdx ->
                bounds[cmdIdx] = Rectangle(colIdx * (cellW + gap), cellY, cellW, keyHeight)
            }
        }
        return CommonCommandGridLayout(
            rowCount = rowCount,
            totalHeight = totalH,
            rowSizes = rows.map { it.size },
            bounds = bounds.map { checkNotNull(it) },
        )
    }

    fun computeExclusiveGrid(
        slotCount: Int,
        keyCount: Int,
        anchorWidth: Float,
        availForScroll: Float,
        touchControls: Boolean,
        scrollbarWidth: Float = HudActionPanel.SCROLLBAR_W,
        compact: Boolean = false,
    ): ExclusiveGridLayout {
        val slotH = UiTokens.slotKeyHeight(touchControls)
        val keyH = UiTokens.actionKeyHeight(touchControls, compact)
        val gap = UiTokens.KEY_GAP
        val slotRows = if (slotCount > 0) (slotCount + 2) / 3 else 0
        val slotsBlockH = if (slotRows > 0) slotRows * slotH + (slotRows - 1) * gap else 0f
        val sectionGap = if (slotRows > 0 && keyCount > 0) gap + 2f else 0f
        val keyRows = if (keyCount > 0) (keyCount + 1) / 2 else 0
        val keysBlockH = if (keyRows > 0) keyRows * keyH + (keyRows - 1) * gap else 0f
        val rawGridH = slotsBlockH + sectionGap + keysBlockH
        val clampedAvail = availForScroll.coerceAtLeast(0f)
        val needsScroll = rawGridH > clampedAvail + 0.5f
        val scrollH = if (!needsScroll) {
            minOf(rawGridH, clampedAvail)
        } else {
            var bestWholeRowH = 0f
            for (s in 0 until slotRows) {
                val endH = (s + 1) * slotH + s * gap
                if (endH <= clampedAvail + 0.5f) bestWholeRowH = endH
            }
            for (r in 0 until keyRows) {
                val endH = slotsBlockH + sectionGap + (r + 1) * keyH + r * gap
                if (endH <= clampedAvail + 0.5f) bestWholeRowH = endH
            }
            if (bestWholeRowH > 0f) bestWholeRowH else clampedAvail
        }
        val usableW = if (needsScroll) (anchorWidth - scrollbarWidth - 3f).coerceAtLeast(120f) else anchorWidth
        val slotW = ((usableW - gap * 2f) / 3f).coerceAtLeast(42f)
        val colW = ((usableW - gap) * 0.5f).coerceAtLeast(56f)

        val slotBounds = ArrayList<Rectangle>(slotCount)
        for (idx in 0 until slotCount) {
            val col = idx % 3
            val row = idx / 3
            val sx = col * (slotW + gap)
            val sy = rawGridH - (row + 1) * slotH - row * gap
            slotBounds += Rectangle(sx, sy, slotW, slotH)
        }
        val keysTopY = rawGridH - slotsBlockH - sectionGap
        val keyBounds = ArrayList<Rectangle>(keyCount)
        for (idx in 0 until keyCount) {
            val col = idx % 2
            val row = idx / 2
            val kx = col * (colW + gap)
            val ky = keysTopY - (row + 1) * keyH - row * gap
            keyBounds += Rectangle(kx, ky, colW, keyH)
        }
        return ExclusiveGridLayout(
            gridContentWidth = usableW,
            gridContentHeight = rawGridH,
            needsScroll = needsScroll,
            scrollHeight = scrollH,
            slotBounds = slotBounds,
            keyBounds = keyBounds,
        )
    }

    fun computeHoverTooltipBounds(
        anchorLeft: Float,
        hoveredKeyTopY: Float,
        stageHeight: Float,
        descLineCount: Int,
        rowCount: Int,
        hasFootnote: Boolean,
        touchControlRowHeight: Float = 0f,
        detachedMinimapBottomY: Float? = null,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
    ): Rectangle {
        val tipW = UiTokens.TOOLTIP_WIDTH
        val padV = 10f
        val titleH = 20f
        val descH = if (descLineCount > 0) 6f + descLineCount * 16f + 6f else 4f
        val rowsH = if (rowCount > 0) 8f + rowCount * 17f else 0f
        val footH = if (hasFootnote) 10f + 15f else 0f
        val controlH = if (touchControlRowHeight > 0f) 10f + touchControlRowHeight else 0f
        val tipH = padV * 2f + titleH + descH + rowsH + footH + controlH

        val minLeft = safeInsets.left.coerceAtLeast(0f) + UiTokens.SCREEN_MARGIN
        val minBottom = safeInsets.bottom.coerceAtLeast(0f) + UiTokens.SCREEN_MARGIN
        val tipX = (anchorLeft - UiTokens.SIDEBAR_PAD_H - 8f - tipW).coerceAtLeast(minLeft)
        val screenMaxTop = stageHeight - safeInsets.top.coerceAtLeast(0f) - UiTokens.SCREEN_MARGIN
        val preferredMaxTop = if (detachedMinimapBottomY != null &&
            detachedMinimapBottomY - 6f - minBottom >= tipH
        ) {
            minOf(screenMaxTop, detachedMinimapBottomY - 6f)
        } else {
            screenMaxTop
        }
        val desiredBottom = hoveredKeyTopY - tipH
        val tipY = desiredBottom.coerceIn(
            minBottom,
            (preferredMaxTop - tipH).coerceAtLeast(minBottom),
        )
        return Rectangle(tipX, tipY, tipW, tipH)
    }

    fun computeTargetModeCardBounds(
        stageWidth: Float,
        stageHeight: Float,
        systemBarRightX: Float,
        systemBarBottomY: Float,
        descLineCount: Int,
        extraFooterRows: Int = 0,
        interactiveRowHeight: Float = 0f,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
        battlefieldRightX: Float? = null,
    ): Rectangle {
        val cardW = UiTokens.PLACEMENT_CARD_WIDTH
        val padV = 9f
        val footerH = 22f + extraFooterRows.coerceAtLeast(0) * 16f
        val interactiveH = if (interactiveRowHeight > 0f) 8f + interactiveRowHeight else 0f
        val cardH = padV * 2f + 20f + (if (descLineCount > 0) 4f + descLineCount * 16f + 6f else 6f) + footerH + interactiveH

        val safeLeft = safeInsets.left.coerceAtLeast(0f)
        val safeRight = safeInsets.right.coerceAtLeast(0f)
        val safeTop = safeInsets.top.coerceAtLeast(0f)
        val safeBottom = safeInsets.bottom.coerceAtLeast(0f)
        val minMarginX = safeLeft + UiTokens.SCREEN_MARGIN
        val bfRight = battlefieldRightX ?: (stageWidth - safeRight - UiTokens.SIDEBAR_WIDTH)
        val effectiveRight = bfRight.coerceAtLeast(minMarginX + cardW + UiTokens.SCREEN_MARGIN)
        val centeredX = (safeLeft + effectiveRight - cardW) * 0.5f
        val minSafeX = if (systemBarRightX > 0f) maxOf(minMarginX, systemBarRightX + 12f) else minMarginX
        val maxSafeX = (effectiveRight - cardW - UiTokens.SCREEN_MARGIN).coerceAtLeast(minMarginX)
        val fitsBesideSystemBar = minSafeX <= maxSafeX
        val cardX = if (fitsBesideSystemBar) {
            centeredX.coerceIn(minSafeX, maxSafeX)
        } else {
            centeredX.coerceIn(minMarginX, maxSafeX)
        }
        val topLimitY = stageHeight - safeTop - UiTokens.SCREEN_MARGIN
        val bottomLimitY = safeBottom + UiTokens.SCREEN_MARGIN
        val cardY = if (fitsBesideSystemBar || systemBarBottomY <= 0f) {
            (topLimitY - cardH).coerceAtLeast(bottomLimitY)
        } else {
            (systemBarBottomY - 8f - cardH).coerceAtLeast(bottomLimitY)
        }
        return Rectangle(cardX, cardY, cardW, cardH)
    }
}
