package com.rustedwarfare.reforge.client

import com.badlogic.gdx.math.Rectangle

/**
 * Pure, zero-GL deterministic geometry engine for [InGameHudOverlay]: computes adaptive right-sidebar
 * bounds, multi-type selection chip grids, production/upgrade queue slot rects, protruding count badge
 * rects, and menu/pause modal geometries (`ENG-P024-006`).
 */
internal object HudOverlayLayoutEngine {

    const val SYSTEM_BAR_HEIGHT: Float = 28f
    const val CREDITS_ROW_HEIGHT: Float = 38f
    const val STAT_ROW_H: Float = 14f
    const val STAT_ROW_GAP: Float = 4f
    const val TYPE_CHIPS_PAD_V: Float = 7f
    const val TYPE_CHIP_H: Float = 26f
    const val TYPE_CHIP_W: Float = 46f
    const val TYPE_CHIP_GAP: Float = 4f
    const val CARGO_ROW_HEIGHT: Float = 40f
    const val STOCKPILE_ROW_HEIGHT: Float = 36f
    const val STOCKPILE_PIP_SIZE: Float = 14f
    const val QUEUE_ROW_HEIGHT: Float = 42f
    const val QUEUE_SLOT_SIZE: Float = 24f
    const val NOTICE_H: Float = 26f
    const val NOTICE_GAP: Float = 4f
    const val MENU_PAD: Float = 6f
    const val MENU_ROW_H: Float = 34f
    const val MENU_ROW_GAP: Float = 4f
    const val PAUSE_CARD_W: Float = 196f
    const val PAUSE_CARD_H: Float = 112f

    fun computeLayout(
        stageW: Float,
        stageH: Float,
        minimapWellH: Float,
        snapshot: HudSnapshot?,
        externalActionsH: Float,
        touchControls: Boolean = false,
    ): HudOverlayLayout {
        val sideW = UiTokens.SIDEBAR_WIDTH.coerceAtMost((stageW - UiTokens.SCREEN_MARGIN * 2f).coerceAtLeast(160f))
        val sideLeft = (stageW - sideW).coerceAtLeast(0f)
        val top = stageH

        val mmH = minimapWellH.coerceIn(sideW * 0.5f, sideW).coerceAtMost((stageH * 0.45f).coerceAtLeast(80f))
        val minimapRect = Rectangle(sideLeft, top - mmH, sideW, mmH)

        var cursorY = minimapRect.y
        val creditsRowH = UiTokens.creditsRowHeight(touchControls)
        val creditsRect = Rectangle(sideLeft, cursorY - creditsRowH, sideW, creditsRowH)
        cursorY = creditsRect.y

        var typeChipsRect: Rectangle? = null
        var cardRect: Rectangle? = null
        var cargoRect: Rectangle? = null
        var stockpileRect: Rectangle? = null
        var queueRect: Rectangle? = null

        val chips = snapshot?.typeChips
        if (chips != null && chips.chips.isNotEmpty()) {
            val chipH = UiTokens.typeChipHeight(touchControls)
            val totalBadges = chips.chips.size + if (chips.overflowCount > 0) 1 else 0
            val rows = typeChipRowCount(sideW, totalBadges)
            val chipsH = TYPE_CHIPS_PAD_V * 2f + rows * chipH + (rows - 1).coerceAtLeast(0) * TYPE_CHIP_GAP
            typeChipsRect = Rectangle(sideLeft, cursorY - chipsH, sideW, chipsH)
            cursorY = typeChipsRect.y
        }

        val card = snapshot?.selectionCard
        if (card != null) {
            val statsCount = card.statBars.size
            val statsH = if (statsCount > 0) 8f + statsCount * STAT_ROW_H + (statsCount - 1) * STAT_ROW_GAP else 0f
            val cardH = UiTokens.SIDEBAR_PAD_V * 2f + UiTokens.ICON_BOX_SIZE + statsH
            cardRect = Rectangle(sideLeft, cursorY - cardH, sideW, cardH)
            cursorY = cardRect.y
        }

        val cargo = snapshot?.cargoSection
        if (cargo != null) {
            cargoRect = Rectangle(sideLeft, cursorY - CARGO_ROW_HEIGHT, sideW, CARGO_ROW_HEIGHT)
            cursorY = cargoRect.y
        }

        val stockpile = snapshot?.stockpileSection
        if (stockpile != null) {
            stockpileRect = Rectangle(sideLeft, cursorY - STOCKPILE_ROW_HEIGHT, sideW, STOCKPILE_ROW_HEIGHT)
            cursorY = stockpileRect.y
        }

        val queue = snapshot?.queueSection
        if (queue != null) {
            val qRowH = UiTokens.queueRowHeight(touchControls)
            queueRect = Rectangle(sideLeft, cursorY - qRowH, sideW, qRowH)
            cursorY = queueRect.y
        }

        val actionsTopY = cursorY
        val maxActionsH = (actionsTopY - UiTokens.SCREEN_MARGIN).coerceAtLeast(0f)
        val usedActionsH = if (snapshot?.showActionsSection == true) externalActionsH.coerceIn(0f, maxActionsH) else 0f
        val sidebarBottom = (actionsTopY - usedActionsH).coerceAtLeast(UiTokens.SCREEN_MARGIN)
        val sysBarH = UiTokens.systemBarHeight(touchControls)

        return HudOverlayLayout(
            sidebarLeft = sideLeft,
            sidebarWidth = sideW,
            sidebarTop = top,
            sidebarBottom = sidebarBottom,
            minimapRect = minimapRect,
            creditsRect = creditsRect,
            typeChipsRect = typeChipsRect,
            cardRect = cardRect,
            cargoRect = cargoRect,
            stockpileRect = stockpileRect,
            queueRect = queueRect,
            actionsTopY = actionsTopY,
            actionsMaxHeight = maxActionsH,
            systemBarRect = Rectangle(UiTokens.SCREEN_MARGIN, stageH - UiTokens.SCREEN_MARGIN - sysBarH, 240f, sysBarH),
        )
    }

    fun typeChipRowCount(sidebarWidth: Float, badgeCount: Int): Int {
        if (badgeCount <= 0) return 0
        val innerW = (sidebarWidth - UiTokens.SIDEBAR_PAD_H * 2f).coerceAtLeast(TYPE_CHIP_W)
        val perRow = ((innerW + TYPE_CHIP_GAP) / (TYPE_CHIP_W + TYPE_CHIP_GAP)).toInt().coerceAtLeast(1)
        return (badgeCount + perRow - 1) / perRow
    }

    fun computeTypeChipRects(sectionRect: Rectangle, section: HudTypeChipsSection, touchControls: Boolean = false): List<Rectangle> {
        val total = section.chips.size + if (section.overflowCount > 0) 1 else 0
        val out = Array(total) { Rectangle() }
        populateTypeChipRects(sectionRect, section, out, touchControls)
        return out.asList()
    }

    fun populateTypeChipRects(
        sectionRect: Rectangle,
        section: HudTypeChipsSection,
        out: Array<Rectangle>,
        touchControls: Boolean = false,
    ): Int {
        val chipH = UiTokens.typeChipHeight(touchControls)
        val total = minOf(out.size, section.chips.size + if (section.overflowCount > 0) 1 else 0)
        val innerLeft = sectionRect.x + UiTokens.SIDEBAR_PAD_H
        val innerRight = sectionRect.x + sectionRect.width - UiTokens.SIDEBAR_PAD_H
        var cx = innerLeft
        var cy = sectionRect.y + sectionRect.height - TYPE_CHIPS_PAD_V - chipH
        for (i in 0 until total) {
            val w = if (i < section.chips.size) TYPE_CHIP_W else 34f
            if (cx > innerLeft && cx + w > innerRight + 0.5f) {
                cx = innerLeft
                cy -= (chipH + TYPE_CHIP_GAP)
            }
            out[i].set(cx, cy, w, chipH)
            cx += w + TYPE_CHIP_GAP
        }
        return total
    }

    fun computeQueueSlotRects(rect: Rectangle, lang: UiLanguage, slotCount: Int = 5, touchControls: Boolean = false): List<Rectangle> {
        val out = Array(slotCount) { Rectangle() }
        populateQueueSlotRects(rect, lang, out, touchControls)
        return out.asList()
    }

    fun populateQueueSlotRects(rect: Rectangle, lang: UiLanguage, out: Array<Rectangle>, touchControls: Boolean = false) {
        val padH = UiTokens.SIDEBAR_PAD_H
        if (touchControls) {
            // Spec §12.1: 5× 40×40 ref slots placed below compact header row (`5*40 + 4*3 = 212` fits 232 sidebar).
            val slotGap = 3f
            val innerW = (rect.width - padH * 2f).coerceAtLeast(100f)
            val count = out.size.coerceAtLeast(1)
            val slotSize = minOf(UiTokens.QUEUE_SLOT_SIZE_TOUCH, (innerW - (count - 1) * slotGap) / count)
            val totalW = count * slotSize + (count - 1) * slotGap
            val startX = rect.x + (rect.width - totalW) * 0.5f
            val slotY = rect.y + 5f
            var sx = startX
            for (i in out.indices) {
                out[i].set(sx, slotY, slotSize, slotSize)
                sx += slotSize + slotGap
            }
            return
        }
        val centerY = rect.y + rect.height * 0.5f
        val labelColW = if (lang == UiLanguage.EN) 44f else 30f
        val slotSize = if (lang == UiLanguage.EN) 22f else QUEUE_SLOT_SIZE
        val slotGap = if (lang == UiLanguage.EN) 3f else 4f
        val slotY = centerY - slotSize * 0.5f
        var sx = rect.x + padH + labelColW + slotGap
        for (i in out.indices) {
            out[i].set(sx, slotY, slotSize, slotSize)
            sx += slotSize + slotGap
        }
    }

    fun computeQueueBadgeRect(
        slotRect: Rectangle,
        textWidth: Float,
        textHeight: Float,
        metrics: UiThemeMetrics = UiTheme.DEFAULT.metrics,
    ): Rectangle = Rectangle().also { populateQueueBadgeRect(slotRect, textWidth, textHeight, metrics, it) }

    fun populateQueueBadgeRect(
        slotRect: Rectangle,
        textWidth: Float,
        textHeight: Float,
        metrics: UiThemeMetrics,
        out: Rectangle,
    ) {
        val padX = 2f
        val badgeW = (textWidth + padX * 2f).coerceAtLeast(9.5f).coerceAtMost(slotRect.width)
        val badgeH = (textHeight + 2.5f).coerceAtLeast(9.5f).coerceAtMost(11.5f)
        val bx = slotRect.x + slotRect.width + metrics.queueBadgeOffsetX - badgeW
        val by = slotRect.y + slotRect.height + metrics.queueBadgeOffsetY - badgeH
        out.set(bx, by, badgeW, badgeH)
    }

    fun computeMenuPanelRect(systemBarBottomY: Float, canSurrender: Boolean): Rectangle {
        val rows = if (canSurrender) 5f else 4f
        val panelW = UiTokens.MENU_PANEL_WIDTH
        val panelH = MENU_PAD * 2f + MENU_ROW_H * rows + MENU_ROW_GAP * (rows - 1f)
        val panelX = UiTokens.SCREEN_MARGIN
        val panelY = systemBarBottomY - 6f - panelH
        return Rectangle(panelX, panelY, panelW, panelH)
    }

    fun computePauseCardRect(stageW: Float, stageH: Float): Rectangle =
        Rectangle((stageW - PAUSE_CARD_W) * 0.5f, (stageH - PAUSE_CARD_H) * 0.5f, PAUSE_CARD_W, PAUSE_CARD_H)

    fun computePauseResumeButtonRect(stageW: Float, stageH: Float): Rectangle {
        val card = computePauseCardRect(stageW, stageH)
        val btnW = 116f
        val btnH = 34f
        return Rectangle(card.x + (card.width - btnW) * 0.5f, card.y + 18f, btnW, btnH)
    }
}
