package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import kotlin.math.ceil

/**
 * Pure geometry output for the redesigned in-game HUD chrome (UI-P001-004).
 *
 * Uses Stage coordinates (origin bottom-left, units = reference units at short edge 640).
 */
data class HudOverlayLayout(
    val sidebarLeft: Float,
    val sidebarWidth: Float,
    val sidebarTop: Float,
    val sidebarBottom: Float,
    val minimapRect: Rectangle,
    val creditsRect: Rectangle,
    val typeChipsRect: Rectangle?,
    val cardRect: Rectangle?,
    val cargoRect: Rectangle?,
    val stockpileRect: Rectangle?,
    val queueRect: Rectangle?,
    val actionsTopY: Float,
    val actionsMaxHeight: Float,
    val systemBarRect: Rectangle,
) {
    /** True if [x],[y] falls inside the adaptive right sidebar (including minimap & active sections). */
    fun containsSidebarPoint(x: Float, y: Float): Boolean =
        x >= sidebarLeft && x <= sidebarLeft + sidebarWidth && y >= sidebarBottom && y <= sidebarTop
}

/** Callbacks triggered by [InGameHudOverlay] interactive controls. */
interface InGameHudCallbacks {
    fun onToggleMenu()
    fun onTogglePause()
    fun onSelectRate(rate: OfflineRate)
    fun onMenuResume()
    fun onMenuRestart()
    fun onMenuBackToStart()
    fun onMenuSettings()
    fun onMenuSurrender() {}
    fun onSelectPrimaryType(typeId: String) {}
    fun onToggleDebug() {}
    fun onCancelQueueSlot(kind: HudQueueKind, slot: HudQueueSlot, slotIndex: Int) {}
}

/**
 * Redesigned in-game HUD skeleton overlay (HUD Spec §4, §5, §6, §9.1, §12.1–12.2):
 * - Top-left system bar (`≡ 菜单` | `暂停`/`继续` | `1×` | `2×` | `4×`)
 * - Top-left event notice stream (max 3 timed notices + optional persistent follow badge)
 * - Right adaptive-height sidebar (opaque black minimap well, credits row, selection card with
 *   segmented stat bars / enemy left stripe, production/upgrade queue row with 5 slots & +N)
 * - `≡` menu dropdown panel (4 rows + 0.45 scrim)
 * - Centered pause modal card (`已暂停` + bone `▶ 继续` button + 0.45 scrim)
 */
internal class InGameHudOverlay(
    private val skin: Skin,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val unitIconProvider: (String) -> TextureRegion?,
    private val commandIconProvider: (String) -> TextureRegion? = { null },
    private val callbacks: InGameHudCallbacks,
    private val themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
) : Group() {
    private val theme: UiTheme get() = themeProvider.currentTheme()
    private val colors: UiThemeColors get() = theme.colors
    private val metrics: UiThemeMetrics get() = theme.metrics

    private var snapshot: HudSnapshot? = null
    private var notices: List<HudNoticeItem> = emptyList()
    private var cameraFollowing: Boolean = false
    private var stageW: Float = 960f
    private var stageH: Float = 640f
    private var minimapWellH: Float = 148f
    private var externalActionsH: Float = 0f
    private var showDebugButton: Boolean = false
    private var debugActive: Boolean = false
    private var noticeTopYOverride: Float? = null

    var layout: HudOverlayLayout = computeLayout(
        stageW = 960f,
        stageH = 640f,
        minimapWellH = 148f,
        snapshot = null,
        externalActionsH = 0f,
    )
        private set

    private val scrimActor = Actor().apply {
        touchable = Touchable.disabled
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean = true
            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (pointer == 0 && button == Input.Buttons.LEFT && snapshot?.menuOpen == true) {
                    callbacks.onMenuResume()
                }
            }
            override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float): Boolean = true
        })
    }

    private val btnMenu = HitActor(onClick = { callbacks.onToggleMenu() })
    private val btnPause = HitActor(onClick = { callbacks.onTogglePause() })
    private val btnRate1 = HitActor(onClick = { callbacks.onSelectRate(OfflineRate.NORMAL) })
    private val btnRate2 = HitActor(onClick = { callbacks.onSelectRate(OfflineRate.DOUBLE) })
    private val btnRate4 = HitActor(onClick = { callbacks.onSelectRate(OfflineRate.QUADRUPLE) })
    private val btnDebug = HitActor(onClick = { callbacks.onToggleDebug() })

    private val btnMenuResume = HitActor(onClick = { callbacks.onMenuResume() })
    private val btnMenuRestart = HitActor(onClick = { callbacks.onMenuRestart() })
    private val btnMenuSurrender = HitActor(onClick = { callbacks.onMenuSurrender() })
    private val btnMenuBack = HitActor(onClick = { callbacks.onMenuBackToStart() })
    private val btnMenuSettings = HitActor(onClick = { callbacks.onMenuSettings() })

    private val btnPauseResume = HitActor(onClick = { callbacks.onTogglePause() })
    private val typeChipActors = List(HudSidebarProjection.MAX_TYPE_CHIPS) { idx ->
        HitActor(onClick = {
            snapshot?.typeChips?.chips?.getOrNull(idx)?.let { chip -> callbacks.onSelectPrimaryType(chip.typeId) }
        })
    }
    private val queueSlotActors = List(5) { idx ->
        HitActor(
            onClick = {
                val queue = snapshot?.queueSection ?: return@HitActor
                val slot = queue.slots.getOrNull(idx) ?: return@HitActor
                if (slot.typeId != null) {
                    callbacks.onCancelQueueSlot(queue.kind, slot, idx)
                }
            },
            acceptRightClick = true,
        )
    }

    private val sidebarBlocker = Actor().apply {
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) = true
            override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float) = true
        })
    }

    private val drawPrimitives = HudDrawPrimitives()
    private val glyphLayout: GlyphLayout get() = drawPrimitives.glyphLayout
    private val cachedTypeChipRects = Array(HudSidebarProjection.MAX_TYPE_CHIPS + 1) { Rectangle() }
    private var cachedTypeChipRectCount = 0
    private val cachedQueueSlotRects = Array(5) { Rectangle() }
    private val scratchBadgeRect = Rectangle()

    internal var layoutRecomputeCountForTest: Long = 0L
        private set

    internal fun resetLayoutRecomputeCountForTest() {
        layoutRecomputeCountForTest = 0L
    }

    init {
        isTransform = false
        touchable = Touchable.childrenOnly
        isVisible = false
        addActor(sidebarBlocker)
        addActor(scrimActor)
        addActor(btnMenu)
        addActor(btnPause)
        addActor(btnRate1)
        addActor(btnRate2)
        addActor(btnRate4)
        addActor(btnDebug)
        addActor(btnMenuResume)
        addActor(btnMenuRestart)
        addActor(btnMenuSurrender)
        addActor(btnMenuBack)
        addActor(btnMenuSettings)
        addActor(btnPauseResume)
        typeChipActors.forEach(::addActor)
        queueSlotActors.forEach(::addActor)
    }

    private fun bodyFont(): BitmapFont = fontsProvider()?.body ?: fallbackFontProvider()
    private fun titleFont(): BitmapFont = fontsProvider()?.title ?: fallbackFontProvider()
    private fun commandFont(): BitmapFont = fontsProvider()?.command ?: fallbackFontProvider()
    private fun smallFont(): BitmapFont = fontsProvider()?.small ?: fallbackFontProvider()
    private fun creditsMonoFont(): BitmapFont = fontsProvider()?.creditsMono ?: fallbackFontProvider()
    private fun countMonoFont(): BitmapFont = fontsProvider()?.countMono ?: fallbackFontProvider()
    private fun smallMonoFont(): BitmapFont = fontsProvider()?.smallMono ?: fallbackFontProvider()
    private fun captionMonoFont(): BitmapFont = fontsProvider()?.captionMono ?: fallbackFontProvider()

    /** Lightweight per-frame sync for fading notice alphas & camera-follow badge without full relayout. */
    fun syncEventStream(eventStream: HudEventStream, noticesStartBelowY: Float? = noticeTopYOverride) {
        notices = eventStream.visibleNotices()
        cameraFollowing = eventStream.cameraFollowing
        noticeTopYOverride = noticesStartBelowY
    }

    /**
     * Lightweight high-frequency value refresh (`ENG-P023-004` H-07): updates live credits, stat bars,
     * cargo/stockpile/queue values, and notice alphas without recomputing sidebar layout or mutating
     * Scene2D hit-actor geometries when structural layout keys are unchanged.
     */
    fun syncValues(
        hudSnapshot: HudSnapshot?,
        eventStream: HudEventStream,
        debugLayerEnabled: Boolean = debugActive,
        noticesStartBelowY: Float? = noticeTopYOverride,
    ) {
        snapshot = hudSnapshot
        isVisible = hudSnapshot != null
        debugActive = debugLayerEnabled
        notices = eventStream.visibleNotices()
        cameraFollowing = eventStream.cameraFollowing
        noticeTopYOverride = noticesStartBelowY
    }

    fun update(
        stageWidth: Float,
        stageHeight: Float,
        worldWidth: Double,
        worldHeight: Double,
        hudSnapshot: HudSnapshot?,
        eventStream: HudEventStream,
        externalActionsHeight: Float,
        showTouchDebugButton: Boolean = false,
        debugLayerEnabled: Boolean = false,
        noticesStartBelowY: Float? = null,
    ) {
        layoutRecomputeCountForTest++
        stageW = stageWidth.coerceAtLeast(1f)
        stageH = stageHeight.coerceAtLeast(1f)
        snapshot = hudSnapshot
        notices = eventStream.visibleNotices()
        cameraFollowing = eventStream.cameraFollowing
        minimapWellH = HudSidebarProjection.minimapHeightRef(worldWidth, worldHeight, UiTokens.SIDEBAR_WIDTH)
        externalActionsH = externalActionsHeight.coerceAtLeast(0f)
        showDebugButton = showTouchDebugButton
        debugActive = debugLayerEnabled
        noticeTopYOverride = noticesStartBelowY
        setBounds(0f, 0f, stageW, stageH)
        isVisible = hudSnapshot != null

        layout = computeLayout(
            stageW = stageW,
            stageH = stageH,
            minimapWellH = minimapWellH,
            snapshot = hudSnapshot,
            externalActionsH = externalActionsH,
        )

        if (hudSnapshot == null) {
            setAllHitActorsDisabled()
            return
        }

        val sysTop = stageH - UiTokens.SCREEN_MARGIN
        val sysY = sysTop - SYSTEM_BAR_HEIGHT
        val lang = hudSnapshot.language
        val wMenu = measureSystemCellWidth(UiStrings.get("menu", lang), bodyFont())
        val pauseLabel = UiStrings.get(if (hudSnapshot.simPaused) "resume" else "pause", lang)
        val wPause = measureSystemCellWidth(pauseLabel, bodyFont())
        val wRate1 = measureSystemCellWidth("1×", countMonoFont())
        val wRate2 = measureSystemCellWidth("2×", countMonoFont())
        val wRate4 = measureSystemCellWidth("4×", countMonoFont())

        var cx = UiTokens.SCREEN_MARGIN
        btnMenu.setActiveBounds(cx, sysY, wMenu, SYSTEM_BAR_HEIGHT); cx += wMenu
        btnPause.setActiveBounds(cx, sysY, wPause, SYSTEM_BAR_HEIGHT); cx += wPause
        btnRate1.setActiveBounds(cx, sysY, wRate1, SYSTEM_BAR_HEIGHT); cx += wRate1
        btnRate2.setActiveBounds(cx, sysY, wRate2, SYSTEM_BAR_HEIGHT); cx += wRate2
        btnRate4.setActiveBounds(cx, sysY, wRate4, SYSTEM_BAR_HEIGHT); cx += wRate4
        if (showDebugButton) {
            val wDebug = measureSystemCellWidth(UiStrings.get("debugBtn", lang), bodyFont())
            btnDebug.setActiveBounds(cx, sysY, wDebug, SYSTEM_BAR_HEIGHT); cx += wDebug
        } else {
            btnDebug.disable()
        }
        layout = layout.copy(
            systemBarRect = Rectangle(UiTokens.SCREEN_MARGIN, sysY, cx - UiTokens.SCREEN_MARGIN, SYSTEM_BAR_HEIGHT),
        )

        val bodyH = (layout.minimapRect.y - layout.sidebarBottom).coerceAtLeast(0f)
        if (bodyH > 0f) {
            sidebarBlocker.setBounds(layout.sidebarLeft, layout.sidebarBottom, layout.sidebarWidth, bodyH)
            sidebarBlocker.touchable = Touchable.enabled
        } else {
            sidebarBlocker.touchable = Touchable.disabled
        }

        // Position multi-type selection chip hit actors (Spec §5.2)
        val chipsSection = hudSnapshot.typeChips
        val chipsRect = layout.typeChipsRect
        if (chipsSection != null && chipsRect != null) {
            cachedTypeChipRectCount = populateTypeChipRects(chipsRect, chipsSection, cachedTypeChipRects)
        } else {
            cachedTypeChipRectCount = 0
        }
        if (chipsSection != null && chipsRect != null && !hudSnapshot.menuOpen && !hudSnapshot.simPaused) {
            typeChipActors.forEachIndexed { idx, actor ->
                if (idx < chipsSection.chips.size && idx < cachedTypeChipRectCount) {
                    val r = cachedTypeChipRects[idx]
                    actor.setActiveBounds(r.x, r.y, r.width, r.height)
                } else {
                    actor.disable()
                }
            }
        } else {
            typeChipActors.forEach { it.disable() }
        }

        // Position queue slot hit actors (UI-P002 §5.2: click to cancel 1 item in production/upgrade queue)
        val queueSection = hudSnapshot.queueSection
        val queueRect = layout.queueRect
        if (queueRect != null) {
            populateQueueSlotRects(queueRect, lang, cachedQueueSlotRects)
        }
        if (queueSection != null && queueRect != null && !hudSnapshot.menuOpen && !hudSnapshot.simPaused) {
            queueSlotActors.forEachIndexed { idx, actor ->
                val slot = queueSection.slots.getOrNull(idx)
                val r = cachedQueueSlotRects.getOrNull(idx)
                if (slot != null && slot.typeId != null && r != null) {
                    actor.setActiveBounds(r.x, r.y, r.width, r.height)
                } else {
                    actor.disable()
                }
            }
        } else {
            queueSlotActors.forEach { it.disable() }
        }

        val modalOpen = hudSnapshot.menuOpen || hudSnapshot.simPaused
        scrimActor.setBounds(0f, 0f, stageW, stageH)
        scrimActor.touchable = if (modalOpen) Touchable.enabled else Touchable.disabled

        if (hudSnapshot.menuOpen) {
            val menuTop = layout.systemBarRect.y - 6f
            val rowW = UiTokens.MENU_PANEL_WIDTH - MENU_PAD * 2f
            val rowX = UiTokens.SCREEN_MARGIN + MENU_PAD
            var ry = menuTop - MENU_PAD - MENU_ROW_H
            btnMenuResume.setActiveBounds(rowX, ry, rowW, MENU_ROW_H); ry -= (MENU_ROW_H + MENU_ROW_GAP)
            btnMenuRestart.setActiveBounds(rowX, ry, rowW, MENU_ROW_H); ry -= (MENU_ROW_H + MENU_ROW_GAP)
            if (hudSnapshot.canSurrender) {
                btnMenuSurrender.setActiveBounds(rowX, ry, rowW, MENU_ROW_H); ry -= (MENU_ROW_H + MENU_ROW_GAP)
            } else {
                btnMenuSurrender.disable()
            }
            btnMenuBack.setActiveBounds(rowX, ry, rowW, MENU_ROW_H); ry -= (MENU_ROW_H + MENU_ROW_GAP)
            btnMenuSettings.setActiveBounds(rowX, ry, rowW, MENU_ROW_H)
        } else {
            btnMenuResume.disable()
            btnMenuRestart.disable()
            btnMenuSurrender.disable()
            btnMenuBack.disable()
            btnMenuSettings.disable()
        }

        if (hudSnapshot.simPaused && !hudSnapshot.menuOpen) {
            val cardW = PAUSE_CARD_W
            val cardH = PAUSE_CARD_H
            val cardX = (stageW - cardW) * 0.5f
            val cardY = (stageH - cardH) * 0.5f
            val btnW = 116f
            val btnH = 34f
            btnPauseResume.setActiveBounds(cardX + (cardW - btnW) * 0.5f, cardY + 18f, btnW, btnH)
        } else {
            btnPauseResume.disable()
        }
    }

    private fun setAllHitActorsDisabled() {
        sidebarBlocker.touchable = Touchable.disabled
        scrimActor.touchable = Touchable.disabled
        btnMenu.disable(); btnPause.disable()
        btnRate1.disable(); btnRate2.disable(); btnRate4.disable(); btnDebug.disable()
        btnMenuResume.disable(); btnMenuRestart.disable(); btnMenuSurrender.disable(); btnMenuBack.disable(); btnMenuSettings.disable()
        btnPauseResume.disable()
        typeChipActors.forEach { it.disable() }
        queueSlotActors.forEach { it.disable() }
    }

    /**
     * Measures exact top-left system bar width without touching Scene2D hit-actors (`ENG-P023-004` H-07),
     * allowing [InGameMatchScreen] to supply `systemBarRightX`/`systemBarBottomY` to [HudActionPanel]
     * before executing a single [update] pass.
     */
    internal fun measureSystemBarBounds(
        stageHeight: Float,
        hudSnapshot: HudSnapshot?,
        showTouchDebugButton: Boolean,
        out: Rectangle = Rectangle(),
    ): Rectangle {
        val sh = stageHeight.coerceAtLeast(1f)
        val sysTop = sh - UiTokens.SCREEN_MARGIN
        val sysY = sysTop - SYSTEM_BAR_HEIGHT
        if (hudSnapshot == null) {
            return out.set(UiTokens.SCREEN_MARGIN, sysY, 0f, SYSTEM_BAR_HEIGHT)
        }
        val lang = hudSnapshot.language
        var cx = UiTokens.SCREEN_MARGIN
        cx += measureSystemCellWidth(UiStrings.get("menu", lang), bodyFont())
        cx += measureSystemCellWidth(UiStrings.get(if (hudSnapshot.simPaused) "resume" else "pause", lang), bodyFont())
        cx += measureSystemCellWidth("1×", countMonoFont())
        cx += measureSystemCellWidth("2×", countMonoFont())
        cx += measureSystemCellWidth("4×", countMonoFont())
        if (showTouchDebugButton) {
            cx += measureSystemCellWidth(UiStrings.get("debugBtn", lang), bodyFont())
        }
        return out.set(UiTokens.SCREEN_MARGIN, sysY, cx - UiTokens.SCREEN_MARGIN, SYSTEM_BAR_HEIGHT)
    }

    /** True if [stageX],[stageY] should be consumed by HUD chrome instead of passing to battlefield. */
    fun containsHudPoint(stageX: Float, stageY: Float): Boolean {
        val snap = snapshot ?: return false
        if (snap.menuOpen || snap.simPaused) return true
        if (layout.containsSidebarPoint(stageX, stageY)) return true
        if (layout.systemBarRect.contains(stageX, stageY)) return true
        return false
    }

    fun drawnActions(): List<DrawnAction> {
        val snap = snapshot ?: return emptyList()
        val lang = snap.language
        val list = mutableListOf<DrawnAction>()
        list += DrawnAction("open-menu", btnMenu, UiStrings.get("menu", lang), enabled = true)
        list += DrawnAction(
            "pause-simulation",
            btnPause,
            UiStrings.get(if (snap.simPaused) "resume" else "pause", lang),
            enabled = true,
        )
        list += DrawnAction("set-speed:1", btnRate1, "1×", enabled = true)
        list += DrawnAction("set-speed:2", btnRate2, "2×", enabled = true)
        list += DrawnAction("set-speed:4", btnRate4, "4×", enabled = true)
        if (showDebugButton) {
            val dbgLabel = UiStrings.get("debugBtn", lang)
            list += DrawnAction("debug-layer-toggle", btnDebug, dbgLabel, enabled = true)
            list += DrawnAction("collision-box-view", btnDebug, dbgLabel, enabled = true)
        }
        if (snap.menuOpen) {
            list += DrawnAction("menu-resume", btnMenuResume, UiStrings.get("menu.resume", lang), enabled = true)
            list += DrawnAction("menu-restart", btnMenuRestart, UiStrings.get("menu.restart", lang), enabled = true)
            list += DrawnAction("start-match", btnMenuRestart, UiStrings.get("menu.restart", lang), enabled = true)
            if (snap.canSurrender) {
                list += DrawnAction("menu-surrender", btnMenuSurrender, UiStrings.get("menu.surrender", lang), enabled = true)
            }
            list += DrawnAction("menu-exit", btnMenuBack, UiStrings.get("menu.backToStart", lang), enabled = true)
            list += DrawnAction("exit-match", btnMenuBack, UiStrings.get("menu.backToStart", lang), enabled = true)
            list += DrawnAction("menu-settings", btnMenuSettings, UiStrings.get("menu.settings", lang), enabled = true)
        }
        if (snap.simPaused && !snap.menuOpen) {
            list += DrawnAction("pause-resume", btnPauseResume, UiStrings.get("resume", lang), enabled = true)
        }
        if (!snap.menuOpen && !snap.simPaused) {
            snap.typeChips?.chips?.forEachIndexed { idx, chip ->
                val actor = typeChipActors.getOrNull(idx) ?: return@forEachIndexed
                if (actor.touchable == Touchable.enabled) {
                    list += DrawnAction("primary-chip:${chip.typeId}", actor, "${chip.displayName} ${chip.count}", enabled = true)
                }
            }
            snap.queueSection?.slots?.forEachIndexed { idx, slot ->
                val actor = queueSlotActors.getOrNull(idx) ?: return@forEachIndexed
                val typeId = slot.typeId
                if (typeId != null && actor.touchable == Touchable.enabled) {
                    val label = if (slot.count >= 2) "$typeId ×${slot.count}" else typeId
                    list += DrawnAction("queue-slot:$idx", actor, label, enabled = true)
                }
            }
        }
        return list
    }

    /** Draws the sidebar, event notices, and top-left system bar underneath floating action actors. */
    override fun draw(batch: Batch, parentAlpha: Float) {
        val snap = snapshot ?: return
        val white = skin.getRegion("white")
        val origColor = batch.packedColor

        drawSidebar(batch, white, snap, parentAlpha)
        drawNotices(batch, white, snap, parentAlpha)
        if (!snap.menuOpen && !snap.simPaused) {
            drawSystemBar(batch, white, snap, parentAlpha)
        }

        batch.packedColor = origColor
    }

    /**
     * Draws modal scrim, crisp system bar and menu/pause modal ABOVE all other Stage actors
     * (including legacy action list during UI-P001-004).
     */
    fun drawModalLayer(batch: Batch, parentAlpha: Float) {
        val snap = snapshot ?: return
        if (!snap.menuOpen && !snap.simPaused) return
        val white = skin.getRegion("white")
        val origColor = batch.packedColor

        fillRect(batch, white, 0f, 0f, stageW, stageH, colors.scrim, parentAlpha)
        drawSystemBar(batch, white, snap, parentAlpha)
        if (snap.menuOpen) {
            drawMenuPanel(batch, white, snap, parentAlpha)
        } else if (snap.simPaused) {
            drawPauseCard(batch, white, snap, parentAlpha)
        }

        batch.packedColor = origColor
    }

    private fun drawSidebar(batch: Batch, white: TextureRegion, snap: HudSnapshot, alpha: Float) {
        val l = layout
        val railH = (l.sidebarTop - l.sidebarBottom).coerceAtLeast(0f)
        if (railH <= 0f) return

        val bodyH = (l.minimapRect.y - l.sidebarBottom).coerceAtLeast(0f)
        if (bodyH > 0f) {
            fillRect(batch, white, l.sidebarLeft, l.sidebarBottom, l.sidebarWidth, bodyH, colors.rail, alpha)
        }
        fillRect(batch, white, l.sidebarLeft, l.sidebarBottom, 1f, railH, colors.line, alpha)
        fillRect(batch, white, l.sidebarLeft, l.sidebarBottom, l.sidebarWidth, 1f, colors.line, alpha)
        fillRect(batch, white, l.sidebarLeft, l.minimapRect.y, l.sidebarWidth, 1f, colors.line, alpha)

        val cr = l.creditsRect
        val padH = UiTokens.SIDEBAR_PAD_H
        drawTextLeft(
            batch, smallFont(), UiStrings.get("funds", snap.language),
            cr.x + padH, cr.y + cr.height * 0.5f, colors.dim, alpha,
        )
        drawTextRight(
            batch, creditsMonoFont(), snap.creditsText,
            cr.x + cr.width - padH, cr.y + cr.height * 0.5f + 1f, colors.text, alpha,
        )

        val chips = snap.typeChips
        val chipsRect = l.typeChipsRect
        if (chips != null && chipsRect != null) {
            fillRect(batch, white, l.sidebarLeft + 1f, chipsRect.y + chipsRect.height, l.sidebarWidth - 1f, 1f, colors.hair, alpha)
            drawTypeChips(batch, white, chips, chipsRect, alpha)
        }

        val card = snap.selectionCard
        val cardRect = l.cardRect
        if (card != null && cardRect != null) {
            fillRect(batch, white, l.sidebarLeft + 1f, cardRect.y + cardRect.height, l.sidebarWidth - 1f, 1f, colors.hair, alpha)
            drawSelectionCard(batch, white, card, cardRect, snap.language, alpha)
        }

        val cargo = snap.cargoSection
        val cargoRect = l.cargoRect
        if (cargo != null && cargoRect != null) {
            fillRect(batch, white, l.sidebarLeft + 1f, cargoRect.y + cargoRect.height, l.sidebarWidth - 1f, 1f, colors.hair, alpha)
            drawCargoSection(batch, white, cargo, cargoRect, snap.language, alpha)
        }

        val stockpile = snap.stockpileSection
        val stockpileRect = l.stockpileRect
        if (stockpile != null && stockpileRect != null) {
            fillRect(batch, white, l.sidebarLeft + 1f, stockpileRect.y + stockpileRect.height, l.sidebarWidth - 1f, 1f, colors.hair, alpha)
            drawStockpileSection(batch, white, stockpile, stockpileRect, snap.language, alpha)
        }

        val queue = snap.queueSection
        val qRect = l.queueRect
        if (queue != null && qRect != null) {
            fillRect(batch, white, l.sidebarLeft + 1f, qRect.y + qRect.height, l.sidebarWidth - 1f, 1f, colors.hair, alpha)
            drawQueueSection(batch, white, queue, qRect, snap.language, alpha)
        }

        if (externalActionsH > 0f && snap.showActionsSection) {
            fillRect(batch, white, l.sidebarLeft + 1f, l.actionsTopY, l.sidebarWidth - 1f, 1f, colors.hair, alpha)
        }
    }

    private fun drawTypeChips(
        batch: Batch,
        white: TextureRegion,
        section: HudTypeChipsSection,
        rect: Rectangle,
        alpha: Float,
    ) {
        val count = populateTypeChipRects(rect, section, cachedTypeChipRects)
        section.chips.forEachIndexed { idx, chip ->
            if (idx >= count) return@forEachIndexed
            val r = cachedTypeChipRects[idx]
            val actor = typeChipActors.getOrNull(idx)
            val bg = when {
                chip.isPrimary -> colors.value
                actor?.hovered == true -> colors.cellHover
                else -> colors.well
            }
            val border = if (chip.isPrimary) colors.value else colors.line
            val fg = if (chip.isPrimary) colors.well else colors.text
            fillRect(batch, white, r.x, r.y, r.width, r.height, bg, alpha)
            strokeRect(batch, white, r.x, r.y, r.width, r.height, border, alpha)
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
            drawTextRight(batch, countMonoFont(), HudFormatters.formatGroupedInt(chip.count), r.x + r.width - 6f, cy, fg, alpha)
        }
        if (section.overflowCount > 0 && section.chips.size < count) {
            val overflowRect = cachedTypeChipRects[section.chips.size]
            fillRect(batch, white, overflowRect.x, overflowRect.y, overflowRect.width, overflowRect.height, colors.well, alpha)
            strokeRect(batch, white, overflowRect.x, overflowRect.y, overflowRect.width, overflowRect.height, colors.line, alpha)
            drawTextCenter(batch, countMonoFont(), "+${section.overflowCount}", overflowRect.x + overflowRect.width * 0.5f, overflowRect.y + overflowRect.height * 0.5f, colors.dim, alpha)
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
        drawTextLeft(batch, smallFont(), UiStrings.get("cargo", lang), rect.x + padH, cy, colors.dim, alpha)

        // Right-aligned occupied/capacity (occupied 13pt bold text, /capacity 11pt dim per Spec §7.2)
        val rightEdge = rect.x + rect.width - padH
        val capText = "/${cargo.capacity}"
        val occText = cargo.occupiedSlots.toString()
        glyphLayout.setText(captionMonoFont(), capText)
        val capW = glyphLayout.width
        glyphLayout.setText(countMonoFont(), occText)
        val occW = glyphLayout.width
        drawTextRight(batch, captionMonoFont(), capText, rightEdge, cy - 0.5f, colors.dim, alpha)
        drawTextRight(batch, countMonoFont(), occText, rightEdge - capW - 1f, cy + 0.5f, colors.text, alpha)
        val capacityLeft = rightEdge - capW - occW - 8f

        // Merged passenger chips (unit icon 16x16 + count)
        val labelColW = if (lang == UiLanguage.EN) 38f else 32f
        var cx = rect.x + padH + labelColW + 4f
        val chipH = 24f
        val chipY = rect.y + (rect.height - chipH) * 0.5f
        if (cargo.items.isEmpty()) {
            drawTextLeft(batch, smallFont(), UiStrings.get("empty", lang), cx, cy, colors.dim, alpha * 0.85f)
        } else {
            var rendered = 0
            for (item in cargo.items) {
                val cntText = item.count.toString()
                glyphLayout.setText(smallMonoFont(), cntText)
                val chipW = (5f + 16f + 4f + glyphLayout.width + 5f).coerceAtLeast(36f)
                if (cx + chipW > capacityLeft && rendered > 0) {
                    val remain = cargo.items.size - rendered
                    if (cx + 26f <= capacityLeft) {
                        drawTextLeft(batch, smallMonoFont(), "+$remain", cx + 2f, cy, colors.dim, alpha)
                    }
                    break
                }
                fillRect(batch, white, cx, chipY, chipW, chipH, colors.well, alpha)
                strokeRect(batch, white, cx, chipY, chipW, chipH, colors.line, alpha)
                val icon = unitIconProvider(item.typeId)
                if (icon != null) {
                    val iconSz = 16f
                    val asp = icon.regionWidth.toFloat() / icon.regionHeight.coerceAtLeast(1).toFloat()
                    val dw = if (asp >= 1f) iconSz else iconSz * asp
                    val dh = if (asp >= 1f) iconSz / asp else iconSz
                    batch.setColor(1f, 1f, 1f, alpha)
                    batch.draw(icon, cx + 5f + (iconSz - dw) * 0.5f, cy - dh * 0.5f, dw, dh)
                }
                drawTextRight(batch, smallMonoFont(), cntText, cx + chipW - 5f, cy, colors.text, alpha)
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
        drawTextLeft(batch, smallFont(), UiStrings.get("stock", lang), rect.x + padH, cy, colors.dim, alpha)

        // Right-aligned current/capacity (current 13pt bold text, /capacity 11pt dim per Spec §5.4)
        val rightEdge = rect.x + rect.width - padH
        val capText = "/${stock.capacity}"
        val curText = stock.current.toString()
        glyphLayout.setText(captionMonoFont(), capText)
        val capW = glyphLayout.width
        glyphLayout.setText(countMonoFont(), curText)
        val curW = glyphLayout.width
        drawTextRight(batch, captionMonoFont(), capText, rightEdge, cy - 0.5f, colors.dim, alpha)
        drawTextRight(batch, countMonoFont(), curText, rightEdge - capW - 1f, cy + 0.5f, colors.text, alpha)
        val maxPipRight = rightEdge - capW - curW - 8f

        // 14x14 pips (solid VALUE fill for stocked, dashed LINE outline for empty slots per Spec §5.4)
        // If capacity > available single-row width (e.g. 12 interceptors), shrink pip size slightly so every pip fits cleanly.
        val labelColW = if (lang == UiLanguage.EN) 36f else 30f
        val startX = rect.x + padH + labelColW + 4f
        val availW = (maxPipRight - startX).coerceAtLeast(14f)
        val cap = stock.capacity.coerceAtLeast(1)
        val gap = if (cap <= 6) 4f else 2f
        val pipSize = minOf(STOCKPILE_PIP_SIZE, ((availW - (cap - 1) * gap) / cap).coerceAtLeast(4f))
        val pipY = rect.y + (rect.height - pipSize) * 0.5f
        var px = startX
        for (i in 0 until cap) {
            if (i < stock.current) {
                fillRect(batch, white, px, pipY, pipSize, pipSize, colors.value, alpha)
                strokeRect(batch, white, px, pipY, pipSize, pipSize, colors.line, alpha)
            } else {
                drawDashedRect(batch, white, px, pipY, pipSize, pipSize, colors.line, alpha * 0.78f)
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
    ) {
        val leftPad = if (card.isEnemyOrNeutral) 14f else UiTokens.SIDEBAR_PAD_H
        if (card.isEnemyOrNeutral) {
            val stripeColor = card.ownerStripeRgb?.let { MatchPlayerColors.rgbToColor(it) } ?: colors.foe
            fillRect(batch, white, rect.x + 1f, rect.y, 4f, rect.height, stripeColor, alpha)
        }

        val topY = rect.y + rect.height - UiTokens.SIDEBAR_PAD_V
        val iconSize = UiTokens.ICON_BOX_SIZE
        val iconX = rect.x + leftPad
        val iconY = topY - iconSize

        fillRect(batch, white, iconX, iconY, iconSize, iconSize, colors.iconWell, alpha)
        strokeRect(batch, white, iconX, iconY, iconSize, iconSize, colors.line, alpha)

        val iconRegion = unitIconProvider(card.typeId)
        if (iconRegion != null) {
            val maxIcon = 28f
            val aspect = iconRegion.regionWidth.toFloat() / iconRegion.regionHeight.coerceAtLeast(1).toFloat()
            val drawW = if (aspect >= 1f) maxIcon else maxIcon * aspect
            val drawH = if (aspect >= 1f) maxIcon / aspect else maxIcon
            batch.setColor(1f, 1f, 1f, alpha)
            batch.draw(iconRegion, iconX + (iconSize - drawW) * 0.5f, iconY + (iconSize - drawH) * 0.5f, drawW, drawH)
        }

        val rightEdge = rect.x + rect.width - UiTokens.SIDEBAR_PAD_H
        val countFont = if (card.countText.startsWith("×")) countMonoFont() else smallFont()
        glyphLayout.setText(countFont, card.countText)
        val countW = glyphLayout.width
        drawTextRight(batch, countFont, card.countText, rightEdge, topY - 8f, colors.dim, alpha)

        val textX = iconX + iconSize + 9f
        val availNameW = (rightEdge - countW - 6f - textX).coerceAtLeast(40f)
        val nameToDraw = ellipsize(titleFont(), card.displayName, availNameW)
        val nameCenterY = if (card.subtitleText != null) iconY + iconSize * 0.68f else iconY + iconSize * 0.5f
        drawTextLeft(batch, titleFont(), nameToDraw, textX, nameCenterY, colors.text, alpha)

        card.subtitleText?.let { sub ->
            val subColor = when {
                card.subtitleIsWarning -> colors.amber
                card.subtitleIsIncome -> colors.value
                else -> colors.dim
            }
            val availSubW = (rightEdge - textX).coerceAtLeast(40f)
            val subDraw = ellipsize(smallFont(), sub, availSubW)
            drawTextLeft(batch, smallFont(), subDraw, textX, iconY + iconSize * 0.25f, subColor, alpha)
        }

        if (card.statBars.isNotEmpty()) {
            val rowLeft = rect.x + leftPad
            val rowRight = rightEdge
            val labelColW = if (lang == UiLanguage.EN) 40f else 30f
            val colGap = if (lang == UiLanguage.EN) 6f else 8f
            val measuredValW = card.statBars.maxOfOrNull { b ->
                glyphLayout.setText(smallMonoFont(), b.currentText)
                val cw = glyphLayout.width
                val mw = if (b.maxText.isNotEmpty()) { glyphLayout.setText(captionMonoFont(), b.maxText); glyphLayout.width + 2f } else 0f
                cw + mw
            } ?: 0f
            val valColW = maxOf(UiTokens.STAT_VALUE_COL_WIDTH, measuredValW)
            val barX = rowLeft + labelColW + colGap
            val barW = (rowRight - valColW - colGap - barX).coerceAtLeast(36f)
            var rowCenterY = iconY - 8f - STAT_ROW_H * 0.5f

            for (bar in card.statBars) {
                val labelColor = if (bar.style == HudStatStyle.WARNING_AMBER) colors.amber else colors.dim
                val valColor = if (bar.style == HudStatStyle.WARNING_AMBER) colors.amber else colors.text
                val fillColor = when (bar.style) {
                    HudStatStyle.PROGRESS_RUST -> colors.rust
                    HudStatStyle.WARNING_AMBER -> colors.amber
                    HudStatStyle.NORMAL -> colors.value
                }

                drawTextLeft(batch, smallFont(), UiStrings.get(bar.labelKey, lang), rowLeft, rowCenterY, labelColor, alpha)

                val barY = rowCenterY - UiTokens.STAT_BAR_HEIGHT * 0.5f
                fillRect(batch, white, barX, barY, barW, UiTokens.STAT_BAR_HEIGHT, colors.well, alpha)
                val innerW = (barW - 2f).coerceAtLeast(0f)
                val fillW = (innerW * bar.ratio.coerceIn(0f, 1f))
                if (fillW > 0.5f) {
                    fillRect(batch, white, barX + 1f, barY + 1f, fillW, UiTokens.STAT_BAR_HEIGHT - 2f, fillColor, alpha)
                }
                for (q in 1..3) {
                    val tickX = barX + barW * (q * 0.25f)
                    fillRect(batch, white, tickX, barY + 1f, 1f, UiTokens.STAT_BAR_HEIGHT - 2f, colors.well, alpha)
                }
                strokeRect(batch, white, barX, barY, barW, UiTokens.STAT_BAR_HEIGHT, colors.line, alpha)

                if (bar.maxText.isNotEmpty()) {
                    val capFont = captionMonoFont()
                    glyphLayout.setText(capFont, bar.maxText)
                    val maxW = glyphLayout.width
                    drawTextRight(batch, capFont, bar.maxText, rowRight, rowCenterY - 0.5f, colors.dim, alpha)
                    drawTextRight(batch, smallMonoFont(), bar.currentText, rowRight - maxW - 2f, rowCenterY, valColor, alpha)
                } else {
                    drawTextRight(batch, smallMonoFont(), bar.currentText, rowRight, rowCenterY, valColor, alpha)
                }

                rowCenterY -= (STAT_ROW_H + STAT_ROW_GAP)
            }
        }
    }

    private fun drawQueueSection(
        batch: Batch,
        white: TextureRegion,
        queue: HudQueueSection,
        rect: Rectangle,
        lang: UiLanguage,
        alpha: Float,
    ) {
        val padH = UiTokens.SIDEBAR_PAD_H
        val centerY = rect.y + rect.height * 0.5f
        drawTextLeft(batch, smallFont(), UiStrings.get(queue.labelKey, lang), rect.x + padH, centerY, colors.dim, alpha)

        populateQueueSlotRects(rect, lang, cachedQueueSlotRects)
        // Pass 1: draw all 5 queue slot wells, progress fills, borders, and unit icons (UI-P003 §3.2)
        queue.slots.forEachIndexed { idx, slot ->
            val sr = cachedQueueSlotRects.getOrNull(idx) ?: return@forEachIndexed
            val sx = sr.x
            val slotY = sr.y
            val slotSize = sr.width
            val occupied = slot.typeId != null || slot.overflowCount > 0
            if (occupied) {
                val hovered = slot.typeId != null && queueSlotActors.getOrNull(idx)?.hovered == true
                fillRect(batch, white, sx, slotY, slotSize, slotSize, if (hovered) colors.cellHover else colors.iconWell, alpha)
                slot.progress?.let { p ->
                    val fillH = ((slotSize - 2f) * p.coerceIn(0f, 1f))
                    if (fillH > 0.5f) {
                        fillRect(batch, white, sx + 1f, slotY + 1f, slotSize - 2f, fillH, colors.queueProgress, alpha)
                    }
                }
                val borderColor = when {
                    hovered -> colors.foe
                    slot.progress != null -> colors.rust
                    else -> colors.line
                }
                strokeRect(batch, white, sx, slotY, slotSize, slotSize, borderColor, alpha)
                if (slot.overflowCount > 0) {
                    drawTextCenter(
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
                drawDashedRect(batch, white, sx, slotY, slotSize, slotSize, colors.line, alpha * 0.65f)
            }
        }

        // Pass 2: draw all count >= 2 protruding red-background white-text badges on top so neighbor borders never clip them (UI-P003 §3.2)
        val badgeFont = captionMonoFont()
        val strokeW = metrics.queueBadgeStrokeWidth.coerceAtLeast(0f)
        queue.slots.forEachIndexed { idx, slot ->
            if (slot.overflowCount > 0 || slot.typeId == null || slot.count < 2) return@forEachIndexed
            val sr = cachedQueueSlotRects.getOrNull(idx) ?: return@forEachIndexed
            val badgeText = HudFormatters.formatGroupedInt(slot.count)
            val badgeTextW = drawPrimitives.measureWidth(badgeFont, badgeText)
            val badgeTextH = glyphLayout.height
            populateQueueBadgeRect(sr, badgeTextW, badgeTextH, metrics, scratchBadgeRect)
            if (strokeW > 0.01f) {
                fillRect(
                    batch, white,
                    scratchBadgeRect.x - strokeW, scratchBadgeRect.y - strokeW,
                    scratchBadgeRect.width + strokeW * 2f, scratchBadgeRect.height + strokeW * 2f,
                    colors.queueCountBadgeStroke, alpha,
                )
            }
            fillRect(batch, white, scratchBadgeRect.x, scratchBadgeRect.y, scratchBadgeRect.width, scratchBadgeRect.height, colors.queueCountBadgeBg, alpha)
            drawTextCenter(
                batch, badgeFont, badgeText,
                scratchBadgeRect.x + scratchBadgeRect.width * 0.5f, scratchBadgeRect.y + scratchBadgeRect.height * 0.5f + 0.5f,
                colors.queueCountBadgeText, alpha,
            )
        }

        queue.progressPercent?.let { pct ->
            drawTextRight(batch, countMonoFont(), "$pct%", rect.x + rect.width - padH, centerY, colors.text, alpha)
        }
    }

    private fun drawSystemBar(batch: Batch, white: TextureRegion, snap: HudSnapshot, alpha: Float) {
        val bar = layout.systemBarRect
        fillRect(batch, white, bar.x, bar.y, bar.width, bar.height, colors.rail, alpha)

        val lang = snap.language
        drawSystemCell(batch, white, btnMenu, UiStrings.get("menu", lang), bodyFont(), active = snap.menuOpen, drawRightSep = true, alpha = alpha)
        drawSystemCell(
            batch, white, btnPause,
            UiStrings.get(if (snap.simPaused) "resume" else "pause", lang),
            bodyFont(), active = snap.simPaused, drawRightSep = true, alpha = alpha,
        )
        drawSystemCell(batch, white, btnRate1, "1×", countMonoFont(), active = snap.activeRate == OfflineRate.NORMAL, drawRightSep = true, alpha = alpha)
        drawSystemCell(batch, white, btnRate2, "2×", countMonoFont(), active = snap.activeRate == OfflineRate.DOUBLE, drawRightSep = true, alpha = alpha)
        drawSystemCell(batch, white, btnRate4, "4×", countMonoFont(), active = snap.activeRate == OfflineRate.QUADRUPLE, drawRightSep = showDebugButton, alpha = alpha)
        if (showDebugButton) {
            drawSystemCell(batch, white, btnDebug, UiStrings.get("debugBtn", lang), bodyFont(), active = debugActive, drawRightSep = false, alpha = alpha)
        }

        strokeRect(batch, white, bar.x, bar.y, bar.width, bar.height, colors.line, alpha)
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
            fillRect(batch, white, actor.x, actor.y, actor.width, actor.height, colors.value, alpha)
        }
        val textColor = if (active) colors.well else colors.text
        drawTextCenter(batch, font, text, actor.x + actor.width * 0.5f, actor.y + actor.height * 0.5f, textColor, alpha)
        if (drawRightSep) {
            fillRect(batch, white, actor.x + actor.width - 1f, actor.y, 1f, actor.height, colors.line, alpha)
        }
    }

    private fun drawNotices(batch: Batch, white: TextureRegion, snap: HudSnapshot, alpha: Float) {
        var ny = (noticeTopYOverride ?: layout.systemBarRect.y) - 8f
        val x = UiTokens.SCREEN_MARGIN
        val font = bodyFont()

        if (cameraFollowing) {
            val text = UiStrings.get("following", snap.language)
            val followIcon = commandIconProvider("rw-camera-follow")
            val iconSz = 14f
            val iconLead = if (followIcon != null) iconSz + 7f else 0f
            glyphLayout.setText(font, text)
            val w = glyphLayout.width + 20f + iconLead
            val h = NOTICE_H
            ny -= h
            fillRect(batch, white, x, ny, w, h, colors.rail, alpha)
            strokeRect(batch, white, x, ny, w, h, colors.value, alpha)
            if (followIcon != null) {
                batch.setColor(colors.value.r, colors.value.g, colors.value.b, colors.value.a * alpha)
                batch.draw(followIcon, x + 9f, ny + (h - iconSz) * 0.5f, iconSz, iconSz)
            }
            drawTextLeft(batch, font, text, x + 10f + iconLead, ny + h * 0.5f, colors.text, alpha)
            ny -= NOTICE_GAP
        }

        notices.forEachIndexed { idx, item ->
            val stackDim = if (idx == 0) 1f else 0.55f
            val itemAlpha = alpha * item.alpha * stackDim
            if (itemAlpha <= 0.02f) return@forEachIndexed

            val displayText = if (item.kind == HudNoticeKind.WARNING) "▲ ${item.text}" else item.text
            glyphLayout.setText(font, displayText)
            val w = (glyphLayout.width + 10f + 7f + 8f + 10f).coerceAtMost(stageW - UiTokens.SIDEBAR_WIDTH - 24f)
            val h = NOTICE_H
            ny -= h

            fillRect(batch, white, x, ny, w, h, colors.rail, itemAlpha)
            strokeRect(batch, white, x, ny, w, h, colors.line, itemAlpha)

            val pipColor = if (item.kind == HudNoticeKind.WARNING) colors.amber else colors.rust
            fillRect(batch, white, x + 10f, ny + (h - 7f) * 0.5f, 7f, 7f, pipColor, itemAlpha)

            val textColor = if (item.kind == HudNoticeKind.WARNING) colors.amber else colors.text
            val textMaxW = (w - 33f).coerceAtLeast(40f)
            drawTextLeft(batch, font, ellipsize(font, displayText, textMaxW), x + 25f, ny + h * 0.5f, textColor, itemAlpha)
            ny -= NOTICE_GAP
        }
    }

    private fun drawMenuPanel(batch: Batch, white: TextureRegion, snap: HudSnapshot, alpha: Float) {
        val rows = if (snap.canSurrender) 5f else 4f
        val panelW = UiTokens.MENU_PANEL_WIDTH
        val panelH = MENU_PAD * 2f + MENU_ROW_H * rows + MENU_ROW_GAP * (rows - 1f)
        val panelX = UiTokens.SCREEN_MARGIN
        val panelY = layout.systemBarRect.y - 6f - panelH

        fillRect(batch, white, panelX, panelY, panelW, panelH, colors.solid, alpha)
        strokeRect(batch, white, panelX, panelY, panelW, panelH, colors.popupBorder, alpha)

        val lang = snap.language
        drawMenuRow(batch, white, btnMenuResume, "▶", UiStrings.get("menu.resume", lang), "Esc", dimmed = false, danger = false, alpha = alpha)
        drawMenuRow(batch, white, btnMenuRestart, "↺", UiStrings.get("menu.restart", lang), null, dimmed = false, danger = false, alpha = alpha)
        if (snap.canSurrender) {
            drawMenuRow(batch, white, btnMenuSurrender, "!", UiStrings.get("menu.surrender", lang), null, dimmed = false, danger = true, alpha = alpha)
        }
        drawMenuRow(batch, white, btnMenuBack, "←", UiStrings.get("menu.backToStart", lang), null, dimmed = false, danger = false, alpha = alpha)
        drawMenuRow(batch, white, btnMenuSettings, "⚙", UiStrings.get("menu.settings", lang), null, dimmed = false, danger = false, alpha = alpha)
    }

    private fun drawMenuRow(
        batch: Batch,
        white: TextureRegion,
        actor: HitActor,
        glyph: String,
        label: String,
        shortcut: String?,
        dimmed: Boolean,
        danger: Boolean,
        alpha: Float,
    ) {
        val bg = when {
            danger && actor.hovered -> theme.outGame.dangerHoverBg
            danger -> theme.outGame.dangerBg
            actor.hovered && !dimmed -> colors.cellHover
            else -> colors.cell
        }
        fillRect(batch, white, actor.x, actor.y, actor.width, actor.height, bg, alpha)
        val fg = when {
            danger && actor.hovered -> theme.outGame.dangerHoverFg
            danger -> theme.outGame.dangerFg
            dimmed -> colors.dim
            else -> colors.text
        }
        val cy = actor.y + actor.height * 0.5f
        drawMenuIcon(batch, white, glyph, actor.x + 12f, cy, fg, alpha)
        drawTextLeft(batch, bodyFont(), label, actor.x + 30f, cy, fg, alpha)
        if (shortcut != null) {
            drawTextRight(batch, smallFont(), shortcut, actor.x + actor.width - 10f, cy, colors.dim, alpha)
        }
    }

    private fun drawMenuIcon(batch: Batch, white: TextureRegion, kind: String, cx: Float, cy: Float, color: Color, alpha: Float) {
        when (kind) {
            "▶" -> {
                fillRect(batch, white, cx - 3f, cy - 4f, 2f, 8f, color, alpha)
                fillRect(batch, white, cx - 1f, cy - 3f, 2f, 6f, color, alpha)
                fillRect(batch, white, cx + 1f, cy - 2f, 2f, 4f, color, alpha)
                fillRect(batch, white, cx + 3f, cy - 1f, 1.5f, 2f, color, alpha)
            }
            "←", "↺" -> {
                fillRect(batch, white, cx - 4f, cy - 0.75f, 9f, 1.5f, color, alpha)
                fillRect(batch, white, cx - 4f, cy - 2f, 2f, 4f, color, alpha)
                fillRect(batch, white, cx - 2.5f, cy - 3.5f, 1.5f, 2f, color, alpha)
                fillRect(batch, white, cx - 2.5f, cy + 1.5f, 1.5f, 2f, color, alpha)
            }
            "!" -> {
                fillRect(batch, white, cx - 1f, cy - 0.5f, 2f, 5.5f, color, alpha)
                fillRect(batch, white, cx - 1f, cy - 4.5f, 2f, 2f, color, alpha)
            }
            else -> {
                strokeRect(batch, white, cx - 3.5f, cy - 3.5f, 7f, 7f, color, alpha)
                fillRect(batch, white, cx - 1f, cy + 3.5f, 2f, 1.5f, color, alpha)
                fillRect(batch, white, cx - 1f, cy - 5f, 2f, 1.5f, color, alpha)
                fillRect(batch, white, cx - 5f, cy - 1f, 1.5f, 2f, color, alpha)
                fillRect(batch, white, cx + 3.5f, cy - 1f, 1.5f, 2f, color, alpha)
                fillRect(batch, white, cx - 1.2f, cy - 1.2f, 2.4f, 2.4f, color, alpha)
            }
        }
    }

    private fun drawPauseCard(batch: Batch, white: TextureRegion, snap: HudSnapshot, alpha: Float) {
        val cardW = PAUSE_CARD_W
        val cardH = PAUSE_CARD_H
        val cardX = (stageW - cardW) * 0.5f
        val cardY = (stageH - cardH) * 0.5f

        fillRect(batch, white, cardX, cardY, cardW, cardH, colors.solid, alpha)
        strokeRect(batch, white, cardX, cardY, cardW, cardH, colors.popupBorder, alpha)

        drawTextCenter(
            batch, titleFont(), UiStrings.get("paused", snap.language),
            cardX + cardW * 0.5f, cardY + cardH - 30f, colors.text, alpha,
        )

        val btn = btnPauseResume
        val btnBg = if (btn.hovered) colors.boneHi else colors.bone
        fillRect(batch, white, btn.x, btn.y, btn.width, btn.height, btnBg, alpha)
        val btnCy = btn.y + btn.height * 0.5f
        val resumeLabel = UiStrings.get("resume", snap.language)
        glyphLayout.setText(commandFont(), resumeLabel)
        val contentW = 10f + 6f + glyphLayout.width
        val startX = btn.x + (btn.width - contentW) * 0.5f
        drawMenuIcon(batch, white, "▶", startX + 4f, btnCy, colors.ink, alpha)
        drawTextLeft(batch, commandFont(), resumeLabel, startX + 14f, btnCy, colors.ink, alpha)
    }

    private fun measureSystemCellWidth(text: String, font: BitmapFont): Float =
        ceil(drawPrimitives.measureWidth(font, text) + 20f).coerceAtLeast(36f)

    private fun ellipsize(font: BitmapFont, text: String, maxWidth: Float): String =
        drawPrimitives.ellipsize(font, text, maxWidth)

    private fun fillRect(batch: Batch, white: TextureRegion, x: Float, y: Float, w: Float, h: Float, color: Color, alpha: Float) =
        drawPrimitives.fillRect(batch, white, x, y, w, h, color, alpha)

    private fun strokeRect(batch: Batch, white: TextureRegion, x: Float, y: Float, w: Float, h: Float, color: Color, alpha: Float) =
        drawPrimitives.strokeRect(batch, white, x, y, w, h, color, alpha)

    private fun drawDashedRect(batch: Batch, white: TextureRegion, x: Float, y: Float, w: Float, h: Float, color: Color, alpha: Float) =
        drawPrimitives.drawDashedRect(batch, white, x, y, w, h, color, alpha, dash = 4f, gap = 3f)

    private fun drawTextLeft(batch: Batch, font: BitmapFont, text: String, x: Float, centerY: Float, color: Color, alpha: Float) {
        drawPrimitives.drawTextLeft(batch, font, text, x, centerY, color, alpha)
    }

    private fun drawTextRight(batch: Batch, font: BitmapFont, text: String, rightX: Float, centerY: Float, color: Color, alpha: Float) {
        drawPrimitives.drawTextRight(batch, font, text, rightX, centerY, color, alpha)
    }

    private fun drawTextCenter(batch: Batch, font: BitmapFont, text: String, centerX: Float, centerY: Float, color: Color, alpha: Float) {
        drawPrimitives.drawTextCenter(batch, font, text, centerX, centerY, color, alpha)
    }

    private class HitActor(
        private val onClick: () -> Unit,
        private val acceptRightClick: Boolean = false,
    ) : Actor() {
        var hovered: Boolean = false
            private set

        init {
            touchable = Touchable.disabled
            addListener(object : InputListener() {
                private fun acceptedButton(button: Int): Boolean =
                    button == Input.Buttons.LEFT || (acceptRightClick && button == Input.Buttons.RIGHT)

                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (pointer != 0 || !acceptedButton(button)) return false
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer == 0 && acceptedButton(button) && x >= 0f && y >= 0f && x <= width && y <= height) {
                        onClick()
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

        fun setActiveBounds(x: Float, y: Float, w: Float, h: Float) {
            isVisible = true
            setBounds(x, y, w, h)
            touchable = Touchable.enabled
        }

        fun disable() {
            hovered = false
            isVisible = false
            touchable = Touchable.disabled
            setBounds(0f, 0f, 0f, 0f)
        }
    }

    companion object {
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


        /** Deterministic slot bounds for queue rendering and click-to-cancel hit testing (UI-P002 §5.2). */
        fun computeQueueSlotRects(rect: Rectangle, lang: UiLanguage, slotCount: Int = 5): List<Rectangle> {
            val out = Array(slotCount) { Rectangle() }
            populateQueueSlotRects(rect, lang, out)
            return out.asList()
        }

        private fun populateQueueSlotRects(rect: Rectangle, lang: UiLanguage, out: Array<Rectangle>) {
            val padH = UiTokens.SIDEBAR_PAD_H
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

        /**
         * Deterministic protruding count-badge rect relative to a queue slot's top-right corner (UI-P003 §3.2).
         * Keeps the outer badge (including its isolation stroke) cleanly separated while staying inside the queue row top edge.
         */
        fun computeQueueBadgeRect(
            slotRect: Rectangle,
            textWidth: Float,
            textHeight: Float,
            metrics: UiThemeMetrics = UiTheme.DEFAULT.metrics,
        ): Rectangle = Rectangle().also { populateQueueBadgeRect(slotRect, textWidth, textHeight, metrics, it) }

        private fun populateQueueBadgeRect(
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

        /** Pure deterministic layout calculation for unit tests and runtime rendering. */
        fun computeLayout(
            stageW: Float,
            stageH: Float,
            minimapWellH: Float,
            snapshot: HudSnapshot?,
            externalActionsH: Float,
        ): HudOverlayLayout {
            val sideW = UiTokens.SIDEBAR_WIDTH.coerceAtMost((stageW - UiTokens.SCREEN_MARGIN * 2f).coerceAtLeast(160f))
            val sideLeft = (stageW - sideW).coerceAtLeast(0f)
            val top = stageH

            val mmH = minimapWellH.coerceIn(sideW * 0.5f, sideW).coerceAtMost((stageH * 0.45f).coerceAtLeast(80f))
            val minimapRect = Rectangle(sideLeft, top - mmH, sideW, mmH)

            var cursorY = minimapRect.y
            val creditsRect = Rectangle(sideLeft, cursorY - CREDITS_ROW_HEIGHT, sideW, CREDITS_ROW_HEIGHT)
            cursorY = creditsRect.y

            var typeChipsRect: Rectangle? = null
            var cardRect: Rectangle? = null
            var cargoRect: Rectangle? = null
            var stockpileRect: Rectangle? = null
            var queueRect: Rectangle? = null

            val chips = snapshot?.typeChips
            if (chips != null && chips.chips.isNotEmpty()) {
                val totalBadges = chips.chips.size + if (chips.overflowCount > 0) 1 else 0
                val rows = typeChipRowCount(sideW, totalBadges)
                val chipsH = TYPE_CHIPS_PAD_V * 2f + rows * TYPE_CHIP_H + (rows - 1).coerceAtLeast(0) * TYPE_CHIP_GAP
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
                queueRect = Rectangle(sideLeft, cursorY - QUEUE_ROW_HEIGHT, sideW, QUEUE_ROW_HEIGHT)
                cursorY = queueRect.y
            }

            val actionsTopY = cursorY
            val maxActionsH = (actionsTopY - UiTokens.SCREEN_MARGIN).coerceAtLeast(0f)
            val usedActionsH = if (snapshot?.showActionsSection == true) externalActionsH.coerceIn(0f, maxActionsH) else 0f
            val sidebarBottom = (actionsTopY - usedActionsH).coerceAtLeast(UiTokens.SCREEN_MARGIN)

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
                systemBarRect = Rectangle(UiTokens.SCREEN_MARGIN, stageH - UiTokens.SCREEN_MARGIN - SYSTEM_BAR_HEIGHT, 240f, SYSTEM_BAR_HEIGHT),
            )
        }

        internal fun typeChipRowCount(sidebarWidth: Float, badgeCount: Int): Int {
            if (badgeCount <= 0) return 0
            val innerW = (sidebarWidth - UiTokens.SIDEBAR_PAD_H * 2f).coerceAtLeast(TYPE_CHIP_W)
            val perRow = ((innerW + TYPE_CHIP_GAP) / (TYPE_CHIP_W + TYPE_CHIP_GAP)).toInt().coerceAtLeast(1)
            return (badgeCount + perRow - 1) / perRow
        }

        internal fun computeTypeChipRects(sectionRect: Rectangle, section: HudTypeChipsSection): List<Rectangle> {
            val total = section.chips.size + if (section.overflowCount > 0) 1 else 0
            val out = Array(total) { Rectangle() }
            populateTypeChipRects(sectionRect, section, out)
            return out.asList()
        }

        private fun populateTypeChipRects(
            sectionRect: Rectangle,
            section: HudTypeChipsSection,
            out: Array<Rectangle>,
        ): Int {
            val total = minOf(out.size, section.chips.size + if (section.overflowCount > 0) 1 else 0)
            val innerLeft = sectionRect.x + UiTokens.SIDEBAR_PAD_H
            val innerRight = sectionRect.x + sectionRect.width - UiTokens.SIDEBAR_PAD_H
            var cx = innerLeft
            var cy = sectionRect.y + sectionRect.height - TYPE_CHIPS_PAD_V - TYPE_CHIP_H
            for (i in 0 until total) {
                val w = if (i < section.chips.size) TYPE_CHIP_W else 34f
                if (cx > innerLeft && cx + w > innerRight + 0.5f) {
                    cx = innerLeft
                    cy -= (TYPE_CHIP_H + TYPE_CHIP_GAP)
                }
                out[i].set(cx, cy, w, TYPE_CHIP_H)
                cx += w + TYPE_CHIP_GAP
            }
            return total
        }
    }
}
