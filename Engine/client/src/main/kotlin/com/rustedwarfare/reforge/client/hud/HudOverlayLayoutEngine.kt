package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*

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
    const val COMPACT_STAT_ROW_H: Float = 12f
    const val COMPACT_STAT_ROW_GAP: Float = 3f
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

    fun computeMinimapRect(
        stageW: Float,
        stageH: Float,
        sideW: Float,
        minimapWellH: Float,
        minimapDock: MinimapDockPosition = MinimapDockPosition.SIDEBAR_TOP,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
    ): Rectangle {
        val safeLeft = safeInsets.left.coerceAtLeast(0f)
        val safeRight = safeInsets.right.coerceAtLeast(0f)
        val safeTop = safeInsets.top.coerceAtLeast(0f)
        val sideLeft = (stageW - safeRight - sideW).coerceAtLeast(0f)
        val topAnchor = (stageH - safeTop).coerceAtLeast(80f)
        if (minimapDock == MinimapDockPosition.SIDEBAR_LEFT) {
            val detachedW = minOf(
                UiTokens.DETACHED_MINIMAP_WIDTH,
                (sideLeft - safeLeft - UiTokens.SCREEN_MARGIN * 2f).coerceAtLeast(96f),
            )
            val scaledH = if (sideW > 1f) minimapWellH * (detachedW / sideW) else detachedW
            val mmH = scaledH.coerceIn(detachedW * 0.5f, detachedW).coerceAtMost((topAnchor * 0.38f).coerceAtLeast(76f))
            val mmLeft = (sideLeft - detachedW).coerceAtLeast(safeLeft + UiTokens.SCREEN_MARGIN)
            return Rectangle(mmLeft, topAnchor - mmH, detachedW, mmH)
        }
        val mmH = minimapWellH.coerceIn(sideW * 0.5f, sideW).coerceAtMost((topAnchor * 0.45f).coerceAtLeast(80f))
        return Rectangle(sideLeft, topAnchor - mmH, sideW, mmH)
    }

    fun computeLayout(
        stageW: Float,
        stageH: Float,
        minimapWellH: Float,
        snapshot: HudSnapshot?,
        externalActionsH: Float,
        touchControls: Boolean = false,
        compact: Boolean = false,
        minimapDock: MinimapDockPosition = MinimapDockPosition.SIDEBAR_TOP,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
    ): HudOverlayLayout {
        val safeLeft = safeInsets.left.coerceAtLeast(0f)
        val safeRight = safeInsets.right.coerceAtLeast(0f)
        val safeTop = safeInsets.top.coerceAtLeast(0f)
        val safeBottom = safeInsets.bottom.coerceAtLeast(0f)
        val sideW = UiTokens.SIDEBAR_WIDTH.coerceAtMost((stageW - safeLeft - safeRight - UiTokens.SCREEN_MARGIN * 2f).coerceAtLeast(160f))
        val sideLeft = (stageW - safeRight - sideW).coerceAtLeast(0f)
        val top = stageH
        val contentTop = (stageH - safeTop).coerceAtLeast(80f)
        val bottomFloor = UiTokens.SCREEN_MARGIN + safeBottom

        val minimapRect = computeMinimapRect(stageW, stageH, sideW, minimapWellH, minimapDock, safeInsets)

        var cursorY = if (minimapDock == MinimapDockPosition.SIDEBAR_LEFT) contentTop else minimapRect.y
        val creditsRowH = UiTokens.creditsRowHeight(touchControls, compact)
        val creditsRect = Rectangle(sideLeft, cursorY - creditsRowH, sideW, creditsRowH)
        cursorY = creditsRect.y

        var typeChipsRect: Rectangle? = null
        var cardRect: Rectangle? = null
        var cargoRect: Rectangle? = null
        var stockpileRect: Rectangle? = null
        var queueRect: Rectangle? = null

        val chips = snapshot?.typeChips
        if (chips != null && chips.chips.isNotEmpty()) {
            val chipH = UiTokens.typeChipHeight(touchControls, compact)
            val padV = if (compact) 5f else TYPE_CHIPS_PAD_V
            val totalBadges = chips.chips.size + if (chips.overflowCount > 0) 1 else 0
            val rows = typeChipRowCount(sideW, totalBadges)
            val chipsH = padV * 2f + rows * chipH + (rows - 1).coerceAtLeast(0) * TYPE_CHIP_GAP
            typeChipsRect = Rectangle(sideLeft, cursorY - chipsH, sideW, chipsH)
            cursorY = typeChipsRect.y
        }

        val card = snapshot?.selectionCard
        if (card != null) {
            val cardH = if (compact) {
                // Primary HP bar is merged under unit name alongside the 34x34 icon; only extra bars (shield/energy/build) stack below.
                val extraStats = (card.statBars.size - 1).coerceAtLeast(0)
                val extraH = if (extraStats > 0) {
                    5f + extraStats * COMPACT_STAT_ROW_H + (extraStats - 1) * COMPACT_STAT_ROW_GAP
                } else 0f
                UiTokens.SIDEBAR_PAD_V_COMPACT * 2f + UiTokens.ICON_BOX_SIZE_COMPACT + extraH
            } else {
                val statsCount = card.statBars.size
                val statsH = if (statsCount > 0) 8f + statsCount * STAT_ROW_H + (statsCount - 1) * STAT_ROW_GAP else 0f
                UiTokens.SIDEBAR_PAD_V * 2f + UiTokens.ICON_BOX_SIZE + statsH
            }
            cardRect = Rectangle(sideLeft, cursorY - cardH, sideW, cardH)
            cursorY = cardRect.y
        }

        val cargo = snapshot?.cargoSection
        if (cargo != null) {
            val cargoH = if (compact) 32f else CARGO_ROW_HEIGHT
            cargoRect = Rectangle(sideLeft, cursorY - cargoH, sideW, cargoH)
            cursorY = cargoRect.y
        }

        val stockpile = snapshot?.stockpileSection
        if (stockpile != null) {
            val stockH = if (compact) 30f else STOCKPILE_ROW_HEIGHT
            stockpileRect = Rectangle(sideLeft, cursorY - stockH, sideW, stockH)
            cursorY = stockpileRect.y
        }

        val queue = snapshot?.queueSection
        if (queue != null) {
            val qRowH = UiTokens.queueRowHeight(touchControls, compact)
            queueRect = Rectangle(sideLeft, cursorY - qRowH, sideW, qRowH)
            cursorY = queueRect.y
        }

        val actionsTopY = cursorY
        val maxActionsH = (actionsTopY - bottomFloor).coerceAtLeast(0f)
        val usedActionsH = if (snapshot?.showActionsSection == true) externalActionsH.coerceIn(0f, maxActionsH) else 0f
        val sidebarBottom = (actionsTopY - usedActionsH).coerceAtLeast(bottomFloor)
        val sysBarH = UiTokens.systemBarHeight(touchControls)
        val sysLeft = safeLeft + UiTokens.SCREEN_MARGIN
        val sysY = stageH - safeTop - UiTokens.SCREEN_MARGIN - sysBarH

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
            systemBarRect = Rectangle(sysLeft, sysY, 240f, sysBarH),
            minimapDock = minimapDock,
            compact = compact,
            safeRightInset = (stageW - (sideLeft + sideW)).coerceAtLeast(0f),
        )
    }

    fun typeChipRowCount(sidebarWidth: Float, badgeCount: Int): Int {
        if (badgeCount <= 0) return 0
        val innerW = (sidebarWidth - UiTokens.SIDEBAR_PAD_H * 2f).coerceAtLeast(TYPE_CHIP_W)
        val perRow = ((innerW + TYPE_CHIP_GAP) / (TYPE_CHIP_W + TYPE_CHIP_GAP)).toInt().coerceAtLeast(1)
        return (badgeCount + perRow - 1) / perRow
    }

    fun computeTypeChipRects(
        sectionRect: Rectangle,
        section: HudTypeChipsSection,
        touchControls: Boolean = false,
        compact: Boolean = false,
    ): List<Rectangle> {
        val total = section.chips.size + if (section.overflowCount > 0) 1 else 0
        val out = Array(total) { Rectangle() }
        populateTypeChipRects(sectionRect, section, out, touchControls, compact)
        return out.asList()
    }

    fun populateTypeChipRects(
        sectionRect: Rectangle,
        section: HudTypeChipsSection,
        out: Array<Rectangle>,
        touchControls: Boolean = false,
        compact: Boolean = false,
    ): Int {
        val chipH = UiTokens.typeChipHeight(touchControls, compact)
        val padV = if (compact) 5f else TYPE_CHIPS_PAD_V
        val total = minOf(out.size, section.chips.size + if (section.overflowCount > 0) 1 else 0)
        val innerLeft = sectionRect.x + UiTokens.SIDEBAR_PAD_H
        val innerRight = sectionRect.x + sectionRect.width - UiTokens.SIDEBAR_PAD_H
        var cx = innerLeft
        var cy = sectionRect.y + sectionRect.height - padV - chipH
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

    fun computeQueueSlotRects(
        rect: Rectangle,
        lang: UiLanguage,
        slotCount: Int = 5,
        touchControls: Boolean = false,
        compact: Boolean = false,
    ): List<Rectangle> {
        val out = Array(slotCount) { Rectangle() }
        populateQueueSlotRects(rect, lang, out, touchControls, compact)
        return out.asList()
    }

    fun populateQueueSlotRects(
        rect: Rectangle,
        lang: UiLanguage,
        out: Array<Rectangle>,
        touchControls: Boolean = false,
        compact: Boolean = false,
    ) {
        val padH = UiTokens.SIDEBAR_PAD_H
        // Unified single-row layout: `STANDARD` matches PC (`42 ref` row, `24×24` slots) across PC/Tablet/Phone;
        // `COMPACT` uses `34 ref` row (`24×24` slots). Touch expands invisible slot hitboxes vertically in `InGameHudOverlay`.
        val centerY = rect.y + rect.height * 0.5f
        val labelColW = when {
            compact && lang == UiLanguage.EN -> 36f
            lang == UiLanguage.EN -> 44f
            compact -> 26f
            else -> 30f
        }
        val slotSize = when {
            compact -> UiTokens.QUEUE_SLOT_SIZE_COMPACT
            lang == UiLanguage.EN -> 22f
            else -> QUEUE_SLOT_SIZE
        }
        val slotGap = if (compact || lang == UiLanguage.EN) 3f else 4f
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

    fun computeMenuPanelRect(
        systemBarBottomY: Float,
        canSurrender: Boolean,
        panelLeftX: Float = UiTokens.SCREEN_MARGIN,
        saves: Boolean = false,
    ): Rectangle {
        val rows = (if (canSurrender) 5f else 4f) + if (saves) 2f else 0f
        val panelW = UiTokens.MENU_PANEL_WIDTH
        val panelH = MENU_PAD * 2f + MENU_ROW_H * rows + MENU_ROW_GAP * (rows - 1f)
        val panelX = panelLeftX
        val panelY = systemBarBottomY - 6f - panelH
        return Rectangle(panelX, panelY, panelW, panelH)
    }

    fun computePauseCardRect(stageW: Float, stageH: Float, saves: Boolean = false): Rectangle {
        val height = PAUSE_CARD_H + if (saves) 88f else 0f
        val width = if (saves) 236f else PAUSE_CARD_W
        return Rectangle((stageW - width) * 0.5f, (stageH - height) * 0.5f, width, height)
    }

    fun computePauseResumeButtonRect(stageW: Float, stageH: Float, saves: Boolean = false): Rectangle {
        val card = computePauseCardRect(stageW, stageH, saves)
        val btnW = 116f
        val btnH = 34f
        return Rectangle(card.x + (card.width - btnW) * 0.5f, card.y + 18f, btnW, btnH)
    }
}
