package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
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
    val minimapDock: MinimapDockPosition = MinimapDockPosition.SIDEBAR_TOP,
    val compact: Boolean = false,
    val safeRightInset: Float = 0f,
) {
    val sidebarTotalWidth: Float
        get() = sidebarWidth + safeRightInset

    val sidebarBodyTop: Float
        get() = if (minimapDock == MinimapDockPosition.SIDEBAR_LEFT) sidebarTop else minimapRect.y

    fun containsSidebarPoint(x: Float, y: Float): Boolean =
        x >= sidebarLeft && x <= sidebarLeft + sidebarTotalWidth && y >= sidebarBottom && y <= sidebarTop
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
    fun onRetainSelectedType(typeId: String) {}
    fun onRemoveSelectedType(typeId: String) {}
    fun onSelectIdleBuilder() {}
    fun onToggleGlobalBuildPanel() {}
    fun onClearSelection() {}
    fun onSelectAllCombatUnits() {}
    fun onFocusBase() {}
    fun onSelectSpectatorPerspective(playerId: String?) {}
    fun onToggleDebug() {}
    fun onToggleConsole() {}
    fun onCancelQueueSlot(kind: HudQueueKind, slot: HudQueueSlot, slotIndex: Int) {}
}

/**
 * Scene2D coordinator for the in-game HUD chrome, delegating pure layout math to [HudOverlayLayoutEngine],
 * right-sidebar drawing to [HudSidebarRenderer], and system-bar/notice/modal drawing to [HudInMatchModalRenderer]
 * (`ENG-P024-006`).
 */
internal class InGameHudOverlay(
    private val skin: Skin,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    unitIconProvider: (String) -> TextureRegion?,
    commandIconProvider: (String) -> TextureRegion? = { null },
    private val callbacks: InGameHudCallbacks,
    private val themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
    private val touchControlsProvider: () -> Boolean = { false },
    private val modifierKeyPressed: (Int) -> Boolean = { key -> Gdx.input?.isKeyPressed(key) == true },
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : Group() {
    private val colors: UiThemeColors get() = themeProvider.currentTheme().colors

    private var snapshot: HudSnapshot? = null
    private var notices: List<HudNoticeItem> = emptyList()
    private var cameraFollowing: Boolean = false
    private var stageW: Float = 960f
    private var stageH: Float = 640f
    private var minimapWellH: Float = 148f
    private var externalActionsH: Float = 0f
    private var showDebugButton: Boolean = false
    private var debugActive: Boolean = false
    private var showConsoleButton: Boolean = false
    private var consoleActive: Boolean = false
    private var debugLeftColumnBottomY: Float? = null
    private var noticeTopYOverride: Float? = null
    private var activeSafeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO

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
        var capturedPointer = -1
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                val snap = snapshot
                if (snap?.simPaused == true && !snap.menuOpen && button == Input.Buttons.MIDDLE) {
                    return false
                }
                if (capturedPointer == -1) {
                    capturedPointer = pointer
                }
                return true
            }
            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (pointer != capturedPointer) return
                capturedPointer = -1
                if (!event.isTouchFocusCancel && button == Input.Buttons.LEFT && snapshot?.menuOpen == true) {
                    callbacks.onMenuResume()
                }
            }
            override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float): Boolean {
                val snap = snapshot
                if (snap?.simPaused == true && !snap.menuOpen) return false
                return true
            }
        })
    }

    internal fun isPauseOnlyScrimActor(actor: Actor?): Boolean {
        val snap = snapshot ?: return false
        return actor === scrimActor && snap.simPaused && !snap.menuOpen
    }

    private val btnMenu = HitActor(onClick = { callbacks.onToggleMenu() })
    private val btnPause = HitActor(onClick = { callbacks.onTogglePause() })
    private val btnRate1 = HitActor(onClick = { callbacks.onSelectRate(OfflineRate.NORMAL) })
    private val btnRate2 = HitActor(onClick = { callbacks.onSelectRate(OfflineRate.DOUBLE) })
    private val btnRate4 = HitActor(onClick = { callbacks.onSelectRate(OfflineRate.QUADRUPLE) })
    private val btnRate8 = HitActor(onClick = { callbacks.onSelectRate(OfflineRate.OCTUPLE) })
    private val btnDebug = HitActor(onClick = { callbacks.onToggleDebug() })
    private val btnConsole = HitActor(onClick = { callbacks.onToggleConsole() })
    private val btnIdleBuilders = HitActor(onClick = { callbacks.onSelectIdleBuilder() })
    private val btnTouchAllCombat = HitActor(onClick = { callbacks.onSelectAllCombatUnits() })
    private val btnTouchFocusBase = HitActor(onClick = { callbacks.onFocusBase() })
    private val btnTouchClearSelection = HitActor(onClick = { callbacks.onClearSelection() })
    private val btnGlobalBuild = HitActor(onClick = { callbacks.onToggleGlobalBuildPanel() })

    private var spectatorScoreboardCollapsed: Boolean = false
    private val spectatorPerspectiveBarRect = Rectangle()
    private val spectatorScoreboardRect = Rectangle()
    private var spectatorBarScrollX: Float = 0f
    private var spectatorBarContentW: Float = 0f
    private val spectatorBarMaxScrollX: Float
        get() = (spectatorBarContentW - spectatorPerspectiveBarRect.width).coerceAtLeast(0f)

    internal val spectatorBarScrollXForTest: Float get() = spectatorBarScrollX
    internal val spectatorBarMaxScrollXForTest: Float get() = spectatorBarMaxScrollX
    internal val spectatorPerspectiveBarRectForTest: Rectangle get() = Rectangle(spectatorPerspectiveBarRect)

    private fun handleSpectatorSwipeDelta(deltaStageX: Float) {
        val maxS = spectatorBarMaxScrollX
        if (maxS <= 0.5f) return
        spectatorBarScrollX = (spectatorBarScrollX - deltaStageX).coerceIn(0f, maxS)
        positionSpectatorPerspectiveButtons()
    }

    private val spectatorPerspectiveGroup = object : Group() {
        init {
            isTransform = false
            touchable = Touchable.childrenOnly
        }
        override fun hit(x: Float, y: Float, touchable: Boolean): Actor? {
            if (touchable && this.touchable == Touchable.disabled) return null
            if (!isVisible) return null
            if (spectatorPerspectiveBarRect.width <= 0f || spectatorPerspectiveBarRect.height <= 0f) return null
            if (!spectatorPerspectiveBarRect.contains(x, y)) return null
            return super.hit(x, y, touchable)
        }
    }

    private val btnSpectatorAll = HitActor(
        onClick = { callbacks.onSelectSpectatorPerspective(null) },
        onTouchHorizontalSwipe = { dx -> if (touchControlsProvider()) handleSpectatorSwipeDelta(dx) },
        canTouchHorizontalSwipe = { touchControlsProvider() && spectatorBarMaxScrollX > 0.5f },
    )
    private val btnSpectatorSeats = List(MatchSeatConfig.MAX_SEATS) { idx ->
        HitActor(
            onClick = {
                snapshot?.spectatorSeats?.getOrNull(idx)?.let { seat ->
                    callbacks.onSelectSpectatorPerspective(seat.playerId)
                }
            },
            onTouchHorizontalSwipe = { dx -> if (touchControlsProvider()) handleSpectatorSwipeDelta(dx) },
            canTouchHorizontalSwipe = { touchControlsProvider() && spectatorBarMaxScrollX > 0.5f },
        )
    }
    private val btnScoreboardToggle = HitActor(onClick = {
        spectatorScoreboardCollapsed = !spectatorScoreboardCollapsed
        relayoutSpectatorChrome()
    })
    private val btnScoreboardRows = List(MatchSeatConfig.MAX_SEATS) { idx ->
        HitActor(onClick = {
            snapshot?.spectatorSeats?.getOrNull(idx)?.let { seat ->
                callbacks.onSelectSpectatorPerspective(seat.playerId)
            }
        })
    }

    internal val spectatorScoreboardBottomY: Float?
        get() = if (spectatorScoreboardRect.height > 0f && snapshot?.isAllAiSpectator == true) {
            spectatorScoreboardRect.y
        } else {
            null
        }

    internal var isSpectatorScoreboardCollapsed: Boolean
        get() = spectatorScoreboardCollapsed
        set(value) {
            if (spectatorScoreboardCollapsed != value) {
                spectatorScoreboardCollapsed = value
                relayoutSpectatorChrome()
            }
        }

    private val btnMenuResume = HitActor(onClick = { callbacks.onMenuResume() })
    private val btnMenuRestart = HitActor(onClick = { callbacks.onMenuRestart() })
    private val btnMenuSurrender = HitActor(onClick = { callbacks.onMenuSurrender() })
    private val btnMenuBack = HitActor(onClick = { callbacks.onMenuBackToStart() })
    private val btnMenuSettings = HitActor(onClick = { callbacks.onMenuSettings() })
    private val btnPauseResume = HitActor(onClick = { callbacks.onTogglePause() })

    private var lastTypeChipClickTypeId: String? = null
    private var lastTypeChipClickMs: Long = -1L

    private val typeChipActors = List(HudSidebarProjection.MAX_TYPE_CHIPS) { idx ->
        TypeChipActor(
            touchControlsProvider = touchControlsProvider,
            modifierKeyPressed = modifierKeyPressed,
            onLeftClick = { ctrlDown, shiftDown ->
                val chip = snapshot?.typeChips?.chips?.getOrNull(idx) ?: return@TypeChipActor
                when {
                    ctrlDown -> {
                        lastTypeChipClickTypeId = null
                        lastTypeChipClickMs = -1L
                        callbacks.onRetainSelectedType(chip.typeId)
                    }
                    shiftDown -> {
                        lastTypeChipClickTypeId = null
                        lastTypeChipClickMs = -1L
                        callbacks.onRemoveSelectedType(chip.typeId)
                    }
                    else -> {
                        val now = clockMillis()
                        val isDouble = lastTypeChipClickTypeId == chip.typeId &&
                            lastTypeChipClickMs >= 0L &&
                            (now - lastTypeChipClickMs) in 0L..SandboxInput.DOUBLE_CLICK_WINDOW_MS
                        if (isDouble) {
                            lastTypeChipClickTypeId = null
                            lastTypeChipClickMs = -1L
                            callbacks.onRetainSelectedType(chip.typeId)
                        } else {
                            lastTypeChipClickTypeId = chip.typeId
                            lastTypeChipClickMs = now
                            callbacks.onSelectPrimaryType(chip.typeId)
                        }
                    }
                }
            },
            onRightClickOrLongPress = {
                val chip = snapshot?.typeChips?.chips?.getOrNull(idx) ?: return@TypeChipActor
                lastTypeChipClickTypeId = null
                lastTypeChipClickMs = -1L
                callbacks.onRemoveSelectedType(chip.typeId)
            },
        )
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
    private val sidebarRenderer = HudSidebarRenderer(drawPrimitives, fontsProvider, fallbackFontProvider, unitIconProvider, themeProvider, commandIconProvider)
    private val modalRenderer = HudInMatchModalRenderer(drawPrimitives, fontsProvider, fallbackFontProvider, commandIconProvider, themeProvider)
    private val systemBarActors = HudInMatchModalRenderer.SystemBarActors(btnMenu, btnPause, btnRate1, btnRate2, btnRate4, btnRate8, btnDebug, btnConsole)

    private val cachedTypeChipRects = Array(HudSidebarProjection.MAX_TYPE_CHIPS + 1) { Rectangle() }
    private var cachedTypeChipRectCount = 0
    private val cachedQueueSlotRects = Array(5) { Rectangle() }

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
        addActor(btnRate8)
        addActor(btnDebug)
        addActor(btnConsole)
        addActor(btnIdleBuilders)
        addActor(btnTouchAllCombat)
        addActor(btnTouchFocusBase)
        addActor(btnTouchClearSelection)
        addActor(btnGlobalBuild)
        spectatorPerspectiveGroup.addActor(btnSpectatorAll)
        btnSpectatorSeats.forEach(spectatorPerspectiveGroup::addActor)
        addActor(spectatorPerspectiveGroup)
        addActor(btnScoreboardToggle)
        btnScoreboardRows.forEach(::addActor)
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
    private fun countMonoFont(): BitmapFont = fontsProvider()?.countMono ?: fallbackFontProvider()

    fun syncEventStream(eventStream: HudEventStream, noticesStartBelowY: Float? = noticeTopYOverride) {
        notices = eventStream.visibleNotices()
        cameraFollowing = eventStream.cameraFollowing
        noticeTopYOverride = noticesStartBelowY
    }

    fun syncValues(
        hudSnapshot: HudSnapshot?,
        eventStream: HudEventStream,
        debugLayerEnabled: Boolean = debugActive,
        noticesStartBelowY: Float? = noticeTopYOverride,
        consoleOpen: Boolean = consoleActive,
    ) {
        snapshot = hudSnapshot
        isVisible = hudSnapshot != null
        debugActive = debugLayerEnabled
        consoleActive = consoleOpen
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
        debugOverlayBottomY: Float? = null,
        showTouchConsoleButton: Boolean = false,
        consoleOpen: Boolean = false,
        compactLayout: Boolean = false,
        minimapDock: MinimapDockPosition = MinimapDockPosition.SIDEBAR_TOP,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
    ) {
        layoutRecomputeCountForTest++
        stageW = stageWidth.coerceAtLeast(1f)
        stageH = stageHeight.coerceAtLeast(1f)
        activeSafeInsets = safeInsets
        snapshot = hudSnapshot
        notices = eventStream.visibleNotices()
        cameraFollowing = eventStream.cameraFollowing
        minimapWellH = HudSidebarProjection.minimapHeightRef(worldWidth, worldHeight, UiTokens.SIDEBAR_WIDTH)
        externalActionsH = externalActionsHeight.coerceAtLeast(0f)
        showDebugButton = showTouchDebugButton
        debugActive = debugLayerEnabled
        showConsoleButton = showTouchConsoleButton
        consoleActive = consoleOpen
        debugLeftColumnBottomY = debugOverlayBottomY
        noticeTopYOverride = noticesStartBelowY
        setBounds(0f, 0f, stageW, stageH)
        isVisible = hudSnapshot != null

        val touchMode = touchControlsProvider()
        layout = computeLayout(
            stageW = stageW,
            stageH = stageH,
            minimapWellH = minimapWellH,
            snapshot = hudSnapshot,
            externalActionsH = externalActionsH,
            touchControls = touchMode,
            compact = compactLayout,
            minimapDock = minimapDock,
            safeInsets = safeInsets,
        )

        if (hudSnapshot == null) {
            setAllHitActorsDisabled()
            return
        }

        val sysBarH = UiTokens.systemBarHeight(touchMode)
        val sysLeft = safeInsets.left.coerceAtLeast(0f) + UiTokens.SCREEN_MARGIN
        val sysTop = stageH - safeInsets.top.coerceAtLeast(0f) - UiTokens.SCREEN_MARGIN
        val sysY = sysTop - sysBarH
        val lang = hudSnapshot.language
        val wMenu = measureSystemCellWidth(UiStrings.get("menu", lang), bodyFont())
        val pauseLabel = UiStrings.get(if (hudSnapshot.simPaused) "resume" else "pause", lang)
        val wPause = measureSystemCellWidth(pauseLabel, bodyFont())
        val wRate1 = measureSystemCellWidth("1×", countMonoFont())
        val wRate2 = measureSystemCellWidth("2×", countMonoFont())
        val wRate4 = measureSystemCellWidth("4×", countMonoFont())

        var cx = sysLeft
        btnMenu.setActiveBounds(cx, sysY, wMenu, sysBarH); cx += wMenu
        btnPause.setActiveBounds(cx, sysY, wPause, sysBarH); cx += wPause
        btnRate1.setActiveBounds(cx, sysY, wRate1, sysBarH); cx += wRate1
        btnRate2.setActiveBounds(cx, sysY, wRate2, sysBarH); cx += wRate2
        btnRate4.setActiveBounds(cx, sysY, wRate4, sysBarH); cx += wRate4
        if (hudSnapshot.isAllAiSpectator) {
            val wRate8 = measureSystemCellWidth("8×", countMonoFont())
            btnRate8.setActiveBounds(cx, sysY, wRate8, sysBarH); cx += wRate8
        } else {
            btnRate8.disable()
        }
        if (showDebugButton) {
            val wDebug = measureSystemCellWidth(UiStrings.get("debugBtn", lang), bodyFont())
            btnDebug.setActiveBounds(cx, sysY, wDebug, sysBarH); cx += wDebug
        } else {
            btnDebug.disable()
        }
        if (showConsoleButton) {
            val wConsole = measureSystemCellWidth(UiStrings.get("consoleBtn", lang), bodyFont())
            btnConsole.setActiveBounds(cx, sysY, wConsole, sysBarH); cx += wConsole
        } else {
            btnConsole.disable()
        }
        layout = layout.copy(
            systemBarRect = Rectangle(sysLeft, sysY, cx - sysLeft, sysBarH),
        )
        relayoutSpectatorChrome()
        val maxBadgeRight = if (layout.minimapDock == MinimapDockPosition.SIDEBAR_LEFT) {
            layout.minimapRect.x - 8f
        } else {
            layout.sidebarLeft - 8f
        }
        var topExtraRightX = cx
        if (hudSnapshot.showIdleBuilderBadge && hudSnapshot.idleBuilderCount > 0 && !hudSnapshot.menuOpen && !hudSnapshot.simPaused) {
            val badgeW = measureIdleBuilderBadgeWidth(hudSnapshot.idleBuilderCount, lang)
            val badgeX = topExtraRightX + 8f
            if (badgeX + badgeW <= maxBadgeRight) {
                btnIdleBuilders.setActiveBounds(badgeX, sysY, badgeW, sysBarH)
                topExtraRightX = badgeX + badgeW
            } else {
                btnIdleBuilders.disable()
            }
        } else {
            btnIdleBuilders.disable()
        }

        if (touchMode && !hudSnapshot.isAllAiSpectator && !hudSnapshot.menuOpen && !hudSnapshot.simPaused) {
            val allW = measureSystemCellWidth(UiStrings.get("touch.shortcut.allCombat", lang), bodyFont()).coerceAtLeast(36f)
            val baseW = measureSystemCellWidth(UiStrings.get("touch.shortcut.base", lang), bodyFont()).coerceAtLeast(36f)
            val allX = topExtraRightX + 6f
            if (allX + allW <= maxBadgeRight) {
                btnTouchAllCombat.setActiveBounds(allX, sysY, allW, sysBarH)
                topExtraRightX = allX + allW
            } else {
                btnTouchAllCombat.disable()
            }
            val baseX = topExtraRightX + 6f
            if (baseX + baseW <= maxBadgeRight) {
                btnTouchFocusBase.setActiveBounds(baseX, sysY, baseW, sysBarH)
                topExtraRightX = baseX + baseW
            } else {
                btnTouchFocusBase.disable()
            }
        } else {
            btnTouchAllCombat.disable()
            btnTouchFocusBase.disable()
        }

        val cardRect = layout.cardRect
        if (touchMode && hudSnapshot.selectionCard != null && cardRect != null && !hudSnapshot.menuOpen && !hudSnapshot.simPaused) {
            val clearSz = if (compactLayout) UiTokens.TOUCH_CLEAR_BTN_SIZE_COMPACT else UiTokens.TOUCH_CLEAR_BTN_SIZE
            btnTouchClearSelection.setActiveBounds(
                cardRect.x + cardRect.width - clearSz,
                cardRect.y + cardRect.height - clearSz,
                clearSz,
                clearSz,
            )
        } else {
            btnTouchClearSelection.disable()
        }

        val railBlockerH = (layout.sidebarTop - layout.sidebarBottom).coerceAtLeast(0f)
        if (railBlockerH > 0f) {
            sidebarBlocker.setBounds(layout.sidebarLeft, layout.sidebarBottom, layout.sidebarTotalWidth, railBlockerH)
            sidebarBlocker.touchable = Touchable.enabled
        } else {
            sidebarBlocker.touchable = Touchable.disabled
        }
        if (hudSnapshot.hasAliveBuilder && !hudSnapshot.menuOpen && !hudSnapshot.simPaused) {
            val cr = layout.creditsRect
            val btnSize = UiTokens.globalBuildButtonSize(touchMode, compactLayout)
            // Keep visual PC-crisp (`24×24` in STANDARD, `26×26` in COMPACT) while expanding touch hitboxes to row height.
            val hitW = if (touchMode) maxOf(btnSize, 34f) else btnSize
            val hitH = if (touchMode) cr.height else btnSize
            btnGlobalBuild.setActiveBounds(
                cr.x + cr.width - UiTokens.SIDEBAR_PAD_H - hitW,
                cr.y + (cr.height - hitH) * 0.5f,
                hitW,
                hitH,
            )
        } else {
            btnGlobalBuild.disable()
        }

        val chipsSection = hudSnapshot.typeChips
        val chipsRect = layout.typeChipsRect
        cachedTypeChipRectCount = if (chipsSection != null && chipsRect != null) {
            HudOverlayLayoutEngine.populateTypeChipRects(chipsRect, chipsSection, cachedTypeChipRects, touchMode, compactLayout)
        } else 0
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

        val queueSection = hudSnapshot.queueSection
        val queueRect = layout.queueRect
        if (queueRect != null) {
            HudOverlayLayoutEngine.populateQueueSlotRects(queueRect, lang, cachedQueueSlotRects, touchMode, compactLayout)
        }
        if (queueSection != null && queueRect != null && !hudSnapshot.menuOpen && !hudSnapshot.simPaused && !hudSnapshot.isAllAiSpectator) {
            queueSlotActors.forEachIndexed { idx, actor ->
                val slot = queueSection.slots.getOrNull(idx)
                val r = cachedQueueSlotRects.getOrNull(idx)
                if (slot != null && slot.typeId != null && r != null) {
                    if (touchMode) {
                        actor.setActiveBounds(r.x, queueRect.y, r.width, queueRect.height)
                    } else {
                        actor.setActiveBounds(r.x, r.y, r.width, r.height)
                    }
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
            val rowX = layout.systemBarRect.x + MENU_PAD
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
            val r = HudOverlayLayoutEngine.computePauseResumeButtonRect(stageW, stageH)
            btnPauseResume.setActiveBounds(r.x, r.y, r.width, r.height)
        } else {
            btnPauseResume.disable()
        }
    }

    private fun relayoutSpectatorChrome() {
        val snap = snapshot
        if (snap == null || !snap.isAllAiSpectator || snap.menuOpen || snap.simPaused) {
            spectatorPerspectiveBarRect.set(0f, 0f, 0f, 0f)
            spectatorScoreboardRect.set(0f, 0f, 0f, 0f)
            spectatorBarScrollX = 0f
            spectatorBarContentW = 0f
            btnSpectatorAll.disable()
            btnSpectatorSeats.forEach { it.disable() }
            btnScoreboardToggle.disable()
            btnScoreboardRows.forEach { it.disable() }
            return
        }
        val touchMode = touchControlsProvider()
        val sysRect = layout.systemBarRect
        val sysY = sysRect.y
        val barH = sysRect.height
        val maxRight = (layout.sidebarLeft - 8f).coerceAtLeast(sysRect.x + sysRect.width + 48f)
        val startX = sysRect.x + sysRect.width + 8f
        val availBarW = (maxRight - startX).coerceAtLeast(0f)
        val allLabel = if (touchMode) {
            UiStrings.get("spectator.allMap", snap.language)
        } else {
            "${UiStrings.get("spectator.allMap", snap.language)} (`)"
        }
        val wAll = measureSystemCellWidth(allLabel, bodyFont())
        val seats = snap.spectatorSeats
        if (touchMode && availBarW >= wAll) {
            var totalW = wAll
            for (i in seats.indices) {
                val seat = seats[i]
                totalW += if (seat.slotNumber >= 10) 42f else 38f
            }
            spectatorBarContentW = totalW
            spectatorPerspectiveBarRect.set(startX, sysY, minOf(totalW, availBarW), barH)
            spectatorBarScrollX = spectatorBarScrollX.coerceIn(0f, spectatorBarMaxScrollX)
            positionSpectatorPerspectiveButtons()
        } else if (!touchMode && startX + wAll <= maxRight) {
            spectatorBarScrollX = 0f
            var px = startX
            btnSpectatorAll.setActiveBounds(px, sysY, wAll, barH)
            px += wAll
            for (i in btnSpectatorSeats.indices) {
                val seat = seats.getOrNull(i)
                if (seat != null) {
                    val cellW = if (seat.slotNumber >= 10) 34f else 28f
                    if (px + cellW <= maxRight) {
                        btnSpectatorSeats[i].setActiveBounds(px, sysY, cellW, barH)
                        px += cellW
                    } else {
                        btnSpectatorSeats[i].disable()
                    }
                } else {
                    btnSpectatorSeats[i].disable()
                }
            }
            spectatorBarContentW = px - startX
            spectatorPerspectiveBarRect.set(startX, sysY, px - startX, barH)
        } else {
            spectatorPerspectiveBarRect.set(0f, 0f, 0f, 0f)
            spectatorBarScrollX = 0f
            spectatorBarContentW = 0f
            btnSpectatorAll.disable()
            btnSpectatorSeats.forEach { it.disable() }
        }

        // Collapsible economy & forces comparison panel below the top-left system bar
        val panelX = sysRect.x
        val panelW = 292f.coerceAtMost((layout.sidebarLeft - panelX - UiTokens.SCREEN_MARGIN).coerceAtLeast(220f))
        val headerH = if (touchMode) UiTokens.SPECTATOR_HEADER_H_TOUCH else UiTokens.SPECTATOR_HEADER_H_PC
        val rowH = if (touchMode) UiTokens.SPECTATOR_ROW_H_TOUCH else UiTokens.SPECTATOR_ROW_H_PC
        val bodyRows = if (spectatorScoreboardCollapsed) 0 else seats.size.coerceAtMost(btnScoreboardRows.size)
        val panelH = headerH + bodyRows * rowH + if (bodyRows > 0) 2f else 0f
        val dbgBottom = if (debugActive) debugLeftColumnBottomY else null
        val panelTop = if (dbgBottom != null) minOf(sysY - 6f, dbgBottom - 6f) else (sysY - 6f)
        val panelY = (panelTop - panelH).coerceAtLeast(activeSafeInsets.bottom.coerceAtLeast(0f) + UiTokens.SCREEN_MARGIN)
        spectatorScoreboardRect.set(panelX, panelY, panelW, panelH)
        btnScoreboardToggle.setActiveBounds(panelX, panelY + panelH - headerH, panelW, headerH)
        for (i in btnScoreboardRows.indices) {
            if (!spectatorScoreboardCollapsed && i < bodyRows) {
                val ry = panelY + panelH - headerH - (i + 1) * rowH
                btnScoreboardRows[i].setActiveBounds(panelX, ry, panelW, rowH)
            } else {
                btnScoreboardRows[i].disable()
            }
        }
    }

    private fun positionSpectatorPerspectiveButtons() {
        val snap = snapshot ?: return
        if (!touchControlsProvider() || spectatorPerspectiveBarRect.width <= 0f) return
        val startX = spectatorPerspectiveBarRect.x
        val viewRight = spectatorPerspectiveBarRect.x + spectatorPerspectiveBarRect.width
        val sysY = spectatorPerspectiveBarRect.y
        val barH = spectatorPerspectiveBarRect.height
        val allLabel = UiStrings.get("spectator.allMap", snap.language)
        val wAll = measureSystemCellWidth(allLabel, bodyFont())
        var px = startX - spectatorBarScrollX
        btnSpectatorAll.setActiveBounds(px, sysY, wAll, barH)
        if (px + wAll <= startX + 1f || px >= viewRight - 1f) {
            btnSpectatorAll.touchable = Touchable.disabled
        }
        px += wAll
        val seats = snap.spectatorSeats
        for (i in btnSpectatorSeats.indices) {
            val seat = seats.getOrNull(i)
            if (seat != null) {
                val cellW = if (seat.slotNumber >= 10) 42f else 38f
                btnSpectatorSeats[i].setActiveBounds(px, sysY, cellW, barH)
                if (px + cellW <= startX + 1f || px >= viewRight - 1f) {
                    btnSpectatorSeats[i].touchable = Touchable.disabled
                }
                px += cellW
            } else {
                btnSpectatorSeats[i].disable()
            }
        }
    }

    internal fun setSpectatorBarScrollXForTest(offset: Float) {
        spectatorBarScrollX = offset.coerceIn(0f, spectatorBarMaxScrollX)
        positionSpectatorPerspectiveButtons()
    }

    private fun setAllHitActorsDisabled() {
        sidebarBlocker.touchable = Touchable.disabled
        scrimActor.touchable = Touchable.disabled
        btnMenu.disable(); btnPause.disable()
        btnRate1.disable(); btnRate2.disable(); btnRate4.disable(); btnRate8.disable(); btnDebug.disable(); btnConsole.disable()
        btnIdleBuilders.disable(); btnTouchAllCombat.disable(); btnTouchFocusBase.disable(); btnTouchClearSelection.disable()
        btnGlobalBuild.disable()
        btnSpectatorAll.disable(); btnSpectatorSeats.forEach { it.disable() }
        btnScoreboardToggle.disable(); btnScoreboardRows.forEach { it.disable() }
        spectatorPerspectiveBarRect.set(0f, 0f, 0f, 0f)
        spectatorScoreboardRect.set(0f, 0f, 0f, 0f)
        btnMenuResume.disable(); btnMenuRestart.disable(); btnMenuSurrender.disable(); btnMenuBack.disable(); btnMenuSettings.disable()
        btnPauseResume.disable()
        typeChipActors.forEach { it.disable() }
        queueSlotActors.forEach { it.disable() }
    }

    internal fun measureSystemBarBounds(
        stageHeight: Float,
        hudSnapshot: HudSnapshot?,
        showTouchDebugButton: Boolean,
        out: Rectangle = Rectangle(),
        maxRightX: Float = Float.POSITIVE_INFINITY,
        showTouchConsoleButton: Boolean = false,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
    ): Rectangle {
        val sh = stageHeight.coerceAtLeast(1f)
        val touchMode = touchControlsProvider()
        val sysBarH = UiTokens.systemBarHeight(touchMode)
        val sysLeft = safeInsets.left.coerceAtLeast(0f) + UiTokens.SCREEN_MARGIN
        val sysTop = sh - safeInsets.top.coerceAtLeast(0f) - UiTokens.SCREEN_MARGIN
        val sysY = sysTop - sysBarH
        if (hudSnapshot == null) {
            return out.set(sysLeft, sysY, 0f, sysBarH)
        }
        val lang = hudSnapshot.language
        var cx = sysLeft
        cx += measureSystemCellWidth(UiStrings.get("menu", lang), bodyFont())
        cx += measureSystemCellWidth(UiStrings.get(if (hudSnapshot.simPaused) "resume" else "pause", lang), bodyFont())
        cx += measureSystemCellWidth("1×", countMonoFont())
        cx += measureSystemCellWidth("2×", countMonoFont())
        cx += measureSystemCellWidth("4×", countMonoFont())
        if (hudSnapshot.isAllAiSpectator) {
            cx += measureSystemCellWidth("8×", countMonoFont())
        }
        if (showTouchDebugButton) {
            cx += measureSystemCellWidth(UiStrings.get("debugBtn", lang), bodyFont())
        }
        if (showTouchConsoleButton) {
            cx += measureSystemCellWidth(UiStrings.get("consoleBtn", lang), bodyFont())
        }
        if (hudSnapshot.showIdleBuilderBadge && hudSnapshot.idleBuilderCount > 0 && !hudSnapshot.menuOpen && !hudSnapshot.simPaused) {
            val badgeW = measureIdleBuilderBadgeWidth(hudSnapshot.idleBuilderCount, lang)
            val badgeX = cx + 8f
            if (badgeX + badgeW <= maxRightX) {
                cx = badgeX + badgeW
            }
        }
        if (touchMode && !hudSnapshot.isAllAiSpectator && !hudSnapshot.menuOpen && !hudSnapshot.simPaused) {
            val allW = measureSystemCellWidth(UiStrings.get("touch.shortcut.allCombat", lang), bodyFont()).coerceAtLeast(36f)
            if (cx + 6f + allW <= maxRightX) cx += 6f + allW
            val baseW = measureSystemCellWidth(UiStrings.get("touch.shortcut.base", lang), bodyFont()).coerceAtLeast(36f)
            if (cx + 6f + baseW <= maxRightX) cx += 6f + baseW
        }
        return out.set(sysLeft, sysY, cx - sysLeft, sysBarH)
    }

    fun containsHudPoint(stageX: Float, stageY: Float): Boolean {
        val snap = snapshot ?: return false
        if (snap.menuOpen) return true
        if (snap.simPaused) {
            val stageW = if (scrimActor.width > 0f) scrimActor.width else width
            val stageH = if (scrimActor.height > 0f) scrimActor.height else height
            if (HudOverlayLayoutEngine.computePauseCardRect(stageW, stageH).contains(stageX, stageY)) return true
        }
        if (layout.containsSidebarPoint(stageX, stageY)) return true
        if (layout.minimapRect.contains(stageX, stageY)) return true
        if (layout.systemBarRect.contains(stageX, stageY)) return true
        if (btnIdleBuilders.isVisible &&
            stageX >= btnIdleBuilders.x && stageX <= btnIdleBuilders.x + btnIdleBuilders.width &&
            stageY >= btnIdleBuilders.y && stageY <= btnIdleBuilders.y + btnIdleBuilders.height
        ) {
            return true
        }
        if (btnTouchAllCombat.isVisible &&
            stageX >= btnTouchAllCombat.x && stageX <= btnTouchAllCombat.x + btnTouchAllCombat.width &&
            stageY >= btnTouchAllCombat.y && stageY <= btnTouchAllCombat.y + btnTouchAllCombat.height
        ) {
            return true
        }
        if (btnTouchFocusBase.isVisible &&
            stageX >= btnTouchFocusBase.x && stageX <= btnTouchFocusBase.x + btnTouchFocusBase.width &&
            stageY >= btnTouchFocusBase.y && stageY <= btnTouchFocusBase.y + btnTouchFocusBase.height
        ) {
            return true
        }
        if (snap.isAllAiSpectator) {
            if (spectatorPerspectiveBarRect.width > 0f && spectatorPerspectiveBarRect.contains(stageX, stageY)) return true
            if (spectatorScoreboardRect.width > 0f && spectatorScoreboardRect.contains(stageX, stageY)) return true
        }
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
        if (snap.isAllAiSpectator && btnRate8.isVisible) {
            list += DrawnAction("set-speed:8", btnRate8, "8×", enabled = true)
        }
        if (showDebugButton) {
            val dbgLabel = UiStrings.get("debugBtn", lang)
            list += DrawnAction("debug-layer-toggle", btnDebug, dbgLabel, enabled = true)
            list += DrawnAction("collision-box-view", btnDebug, dbgLabel, enabled = true)
        }
        if (showConsoleButton && btnConsole.isVisible) {
            list += DrawnAction("sandbox-console-toggle", btnConsole, UiStrings.get("consoleBtn", lang), enabled = true)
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
            if (snap.showIdleBuilderBadge && snap.idleBuilderCount > 0 && btnIdleBuilders.isVisible && btnIdleBuilders.touchable == Touchable.enabled) {
                val idleLabel = UiStrings.format("idleBuilders", "N" to snap.idleBuilderCount, language = lang)
                list += DrawnAction("idle-builder-badge", btnIdleBuilders, idleLabel, enabled = true)
            }
            if (btnTouchAllCombat.isVisible && btnTouchAllCombat.touchable == Touchable.enabled) {
                list += DrawnAction("touch-all-combat", btnTouchAllCombat, UiStrings.get("touch.shortcut.allCombat", lang), enabled = true)
            }
            if (btnTouchFocusBase.isVisible && btnTouchFocusBase.touchable == Touchable.enabled) {
                list += DrawnAction("touch-focus-base", btnTouchFocusBase, UiStrings.get("touch.shortcut.base", lang), enabled = true)
            }
            if (btnTouchClearSelection.isVisible && btnTouchClearSelection.touchable == Touchable.enabled) {
                list += DrawnAction("touch-clear-selection", btnTouchClearSelection, UiStrings.get("touch.clearSelection", lang), enabled = true)
            }
            if (snap.hasAliveBuilder && btnGlobalBuild.isVisible && btnGlobalBuild.touchable == Touchable.enabled) {
                list += DrawnAction("toggle-global-build", btnGlobalBuild, UiStrings.get("bp.globalBuildTitle", lang), enabled = true)
            }
            if (snap.isAllAiSpectator) {
                if (btnSpectatorAll.isVisible && btnSpectatorAll.touchable == Touchable.enabled) {
                    list += DrawnAction("spectator-view-all", btnSpectatorAll, UiStrings.get("spectator.allMap", lang), enabled = true)
                }
                snap.spectatorSeats.forEachIndexed { idx, seat ->
                    val actor = btnSpectatorSeats.getOrNull(idx)
                    if (actor != null && actor.isVisible && actor.touchable == Touchable.enabled) {
                        list += DrawnAction("spectator-view-seat:${seat.playerId}", actor, "${seat.slotNumber}", enabled = true)
                    }
                }
                if (btnScoreboardToggle.isVisible && btnScoreboardToggle.touchable == Touchable.enabled) {
                    list += DrawnAction("spectator-scoreboard-toggle", btnScoreboardToggle, UiStrings.get("spectator.scoreboardTitle", lang), enabled = true)
                }
            }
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

    override fun draw(batch: Batch, parentAlpha: Float) {
        val snap = snapshot ?: return
        val white = skin.getRegion("white")
        val origColor = batch.packedColor

        sidebarRenderer.drawSidebar(
            batch = batch,
            white = white,
            layout = layout,
            snap = snap,
            externalActionsH = externalActionsH,
            isChipHovered = { idx -> typeChipActors.getOrNull(idx)?.hovered == true },
            isQueueSlotHovered = { idx -> queueSlotActors.getOrNull(idx)?.hovered == true },
            alpha = parentAlpha,
            globalBuildHovered = btnGlobalBuild.hovered,
            showTouchClearButton = btnTouchClearSelection.isVisible && btnTouchClearSelection.touchable == Touchable.enabled,
            clearButtonHovered = btnTouchClearSelection.hovered,
            touchControls = touchControlsProvider(),
            chipLongPressProgress = { idx -> typeChipActors.getOrNull(idx)?.longPressProgress ?: 0f },
        )
        modalRenderer.drawNotices(
            batch = batch,
            white = white,
            snap = snap,
            stageW = stageW,
            startY = noticeTopYOverride ?: layout.systemBarRect.y,
            cameraFollowing = cameraFollowing,
            notices = notices,
            alpha = parentAlpha,
            leftX = layout.systemBarRect.x,
            maxRightX = layout.sidebarLeft - 8f,
        )
        if (!snap.menuOpen && !snap.simPaused) {
            modalRenderer.drawSystemBar(
                batch = batch,
                white = white,
                barRect = layout.systemBarRect,
                snap = snap,
                actors = systemBarActors,
                showDebugButton = showDebugButton,
                debugActive = debugActive,
                alpha = parentAlpha,
                showConsoleButton = showConsoleButton,
                consoleActive = consoleActive,
            )
            if (snap.showIdleBuilderBadge && snap.idleBuilderCount > 0 && btnIdleBuilders.isVisible) {
                modalRenderer.drawIdleBuilderBadge(
                    batch = batch,
                    white = white,
                    actor = btnIdleBuilders,
                    hovered = btnIdleBuilders.hovered,
                    idleCount = snap.idleBuilderCount,
                    language = snap.language,
                    touchControls = touchControlsProvider(),
                    alpha = parentAlpha,
                )
            }
            if (btnTouchAllCombat.isVisible) {
                modalRenderer.drawTouchShortcutPill(
                    batch = batch,
                    white = white,
                    actor = btnTouchAllCombat,
                    hovered = btnTouchAllCombat.hovered,
                    label = UiStrings.get("touch.shortcut.allCombat", snap.language),
                    alpha = parentAlpha,
                )
            }
            if (btnTouchFocusBase.isVisible) {
                modalRenderer.drawTouchShortcutPill(
                    batch = batch,
                    white = white,
                    actor = btnTouchFocusBase,
                    hovered = btnTouchFocusBase.hovered,
                    label = UiStrings.get("touch.shortcut.base", snap.language),
                    alpha = parentAlpha,
                )
            }
            if (snap.isAllAiSpectator) {
                modalRenderer.drawSpectatorPerspectiveBar(
                    batch = batch,
                    white = white,
                    barRect = spectatorPerspectiveBarRect,
                    snap = snap,
                    allActor = btnSpectatorAll,
                    seatActors = btnSpectatorSeats,
                    touchControls = touchControlsProvider(),
                    alpha = parentAlpha,
                    scrollOffsetX = spectatorBarScrollX,
                    maxScrollX = spectatorBarMaxScrollX,
                    stage = stage,
                )
                modalRenderer.drawSpectatorScoreboard(
                    batch = batch,
                    white = white,
                    panelRect = spectatorScoreboardRect,
                    snap = snap,
                    collapsed = spectatorScoreboardCollapsed,
                    headerActor = btnScoreboardToggle,
                    rowActors = btnScoreboardRows,
                    alpha = parentAlpha,
                )
            }
        }

        batch.packedColor = origColor
    }

    fun drawModalLayer(batch: Batch, parentAlpha: Float) {
        val snap = snapshot ?: return
        if (!snap.menuOpen && !snap.simPaused) return
        val white = skin.getRegion("white")
        val origColor = batch.packedColor

        drawPrimitives.fillRect(batch, white, 0f, 0f, stageW, stageH, colors.scrim, parentAlpha)
        modalRenderer.drawSystemBar(
            batch = batch,
            white = white,
            barRect = layout.systemBarRect,
            snap = snap,
            actors = systemBarActors,
            showDebugButton = showDebugButton,
            debugActive = debugActive,
            alpha = parentAlpha,
            showConsoleButton = showConsoleButton,
            consoleActive = consoleActive,
        )
        if (snap.menuOpen) {
            val lang = snap.language
            val rows = buildList {
                add(HudInMatchModalRenderer.MenuRowItem(btnMenuResume, btnMenuResume.hovered, "▶", UiStrings.get("menu.resume", lang), "Esc", danger = false))
                add(HudInMatchModalRenderer.MenuRowItem(btnMenuRestart, btnMenuRestart.hovered, "↺", UiStrings.get("menu.restart", lang), null, danger = false))
                if (snap.canSurrender) {
                    add(HudInMatchModalRenderer.MenuRowItem(btnMenuSurrender, btnMenuSurrender.hovered, "!", UiStrings.get("menu.surrender", lang), null, danger = true))
                }
                add(HudInMatchModalRenderer.MenuRowItem(btnMenuBack, btnMenuBack.hovered, "←", UiStrings.get("menu.backToStart", lang), null, danger = false))
                add(HudInMatchModalRenderer.MenuRowItem(btnMenuSettings, btnMenuSettings.hovered, "⚙", UiStrings.get("menu.settings", lang), null, danger = false))
            }
            modalRenderer.drawMenuPanel(batch, white, layout.systemBarRect.y, snap.canSurrender, rows, parentAlpha, panelLeftX = layout.systemBarRect.x)
        } else if (snap.simPaused) {
            modalRenderer.drawPauseCard(batch, white, stageW, stageH, snap.language, btnPauseResume, btnPauseResume.hovered, parentAlpha)
        }

        batch.packedColor = origColor
    }

    private fun measureSystemCellWidth(text: String, font: BitmapFont): Float =
        ceil(drawPrimitives.measureWidth(font, text) + 20f).coerceAtLeast(36f)

    private fun measureIdleBuilderBadgeWidth(idleCount: Int, lang: UiLanguage): Float {
        val label = UiStrings.format("idleBuilders", "N" to idleCount, language = lang)
        val text = if (touchControlsProvider()) label else "$label · ."
        return ceil(drawPrimitives.measureWidth(bodyFont(), text) + 8f + 13f + 5f + 10f).coerceAtLeast(64f)
    }

    internal fun typeChipActorForTest(index: Int): Actor = typeChipActors[index]

    internal fun idleBuilderBadgeActorForTest(): Actor = btnIdleBuilders

    internal fun touchAllCombatActorForTest(): Actor = btnTouchAllCombat

    internal fun touchFocusBaseActorForTest(): Actor = btnTouchFocusBase

    internal fun touchClearSelectionActorForTest(): Actor = btnTouchClearSelection

    private class TypeChipActor(
        private val touchControlsProvider: () -> Boolean,
        private val modifierKeyPressed: (Int) -> Boolean,
        private val onLeftClick: (ctrlDown: Boolean, shiftDown: Boolean) -> Unit,
        private val onRightClickOrLongPress: () -> Unit,
    ) : Actor() {
        var hovered: Boolean = false
            private set
        val longPressProgress: Float
            get() = if (pressedDown && pressedButton == Input.Buttons.LEFT && touchControlsProvider() && !longPressTriggered) {
                (pressElapsedSec / LONG_PRESS_REMOVE_SEC).coerceIn(0f, 1f)
            } else {
                0f
            }
        private var pressedDown: Boolean = false
        private var pressedButton: Int = -1
        private var capturedPointer: Int = -1
        private var pressElapsedSec: Float = 0f
        private var longPressTriggered: Boolean = false
        private var ctrlAtPress: Boolean = false
        private var shiftAtPress: Boolean = false

        init {
            touchable = Touchable.disabled
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (capturedPointer != -1 || (button != Input.Buttons.LEFT && button != Input.Buttons.RIGHT)) return false
                    capturedPointer = pointer
                    pressedDown = true
                    pressedButton = button
                    pressElapsedSec = 0f
                    longPressTriggered = false
                    ctrlAtPress = modifierKeyPressed(Input.Keys.CONTROL_LEFT) || modifierKeyPressed(Input.Keys.CONTROL_RIGHT)
                    shiftAtPress = modifierKeyPressed(Input.Keys.SHIFT_LEFT) || modifierKeyPressed(Input.Keys.SHIFT_RIGHT)
                    return true
                }

                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (pointer == capturedPointer && (x < 0f || y < 0f || x > width || y > height)) {
                        pressedDown = false
                    }
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != capturedPointer) return
                    val wasLongPressed = longPressTriggered
                    val wasPressed = pressedDown && pressedButton == button
                    val wasCtrl = ctrlAtPress
                    val wasShift = shiftAtPress
                    pressedDown = false
                    pressedButton = -1
                    capturedPointer = -1
                    pressElapsedSec = 0f
                    longPressTriggered = false
                    ctrlAtPress = false
                    shiftAtPress = false
                    if (event.isTouchFocusCancel || !wasPressed || wasLongPressed) return
                    if (x < 0f || y < 0f || x > width || y > height) return
                    if (button == Input.Buttons.RIGHT) {
                        onRightClickOrLongPress()
                    } else if (button == Input.Buttons.LEFT) {
                        val ctrlDown = wasCtrl || modifierKeyPressed(Input.Keys.CONTROL_LEFT) || modifierKeyPressed(Input.Keys.CONTROL_RIGHT)
                        val shiftDown = wasShift || modifierKeyPressed(Input.Keys.SHIFT_LEFT) || modifierKeyPressed(Input.Keys.SHIFT_RIGHT)
                        onLeftClick(ctrlDown, shiftDown)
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

        override fun act(delta: Float) {
            super.act(delta)
            if (pressedDown && pressedButton == Input.Buttons.LEFT && touchControlsProvider() && !longPressTriggered) {
                pressElapsedSec += delta.coerceAtLeast(0f)
                if (pressElapsedSec >= LONG_PRESS_REMOVE_SEC) {
                    longPressTriggered = true
                    pressedDown = false
                    onRightClickOrLongPress()
                }
            }
        }

        fun setActiveBounds(x: Float, y: Float, w: Float, h: Float) {
            isVisible = true
            setBounds(x, y, w, h)
            touchable = Touchable.enabled
        }

        fun disable() {
            hovered = false
            pressedDown = false
            pressedButton = -1
            capturedPointer = -1
            pressElapsedSec = 0f
            longPressTriggered = false
            ctrlAtPress = false
            shiftAtPress = false
            isVisible = false
            touchable = Touchable.disabled
            setBounds(0f, 0f, 0f, 0f)
        }
    }

    private class HitActor(
        private val onClick: () -> Unit,
        private val acceptRightClick: Boolean = false,
        private val onTouchHorizontalSwipe: ((Float) -> Unit)? = null,
        private val canTouchHorizontalSwipe: () -> Boolean = { false },
    ) : Actor() {
        var hovered: Boolean = false
            private set
        private var capturedPointer: Int = -1
        private var pressStageX: Float = 0f
        private var lastDragStageX: Float = 0f
        private var swiping: Boolean = false

        init {
            touchable = Touchable.disabled
            addListener(object : InputListener() {
                private fun acceptedButton(button: Int): Boolean =
                    button == Input.Buttons.LEFT || (acceptRightClick && button == Input.Buttons.RIGHT)

                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (capturedPointer != -1 || !acceptedButton(button)) return false
                    capturedPointer = pointer
                    pressStageX = event.stageX
                    lastDragStageX = event.stageX
                    swiping = false
                    return true
                }

                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (pointer != capturedPointer || onTouchHorizontalSwipe == null) return
                    val totalDx = kotlin.math.abs(event.stageX - pressStageX)
                    if (!swiping && canTouchHorizontalSwipe() && totalDx > 10f) {
                        swiping = true
                    }
                    if (swiping) {
                        val stepDx = event.stageX - lastDragStageX
                        lastDragStageX = event.stageX
                        onTouchHorizontalSwipe.invoke(stepDx)
                    } else {
                        lastDragStageX = event.stageX
                    }
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != capturedPointer) return
                    val wasSwiping = swiping
                    capturedPointer = -1
                    swiping = false
                    if (!wasSwiping && !event.isTouchFocusCancel && acceptedButton(button) && x >= 0f && y >= 0f && x <= width && y <= height) {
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
            capturedPointer = -1
            swiping = false
            isVisible = false
            touchable = Touchable.disabled
            setBounds(0f, 0f, 0f, 0f)
        }
    }

    companion object {
        const val LONG_PRESS_REMOVE_SEC: Float = 0.45f
        const val SYSTEM_BAR_HEIGHT: Float = HudOverlayLayoutEngine.SYSTEM_BAR_HEIGHT
        const val CREDITS_ROW_HEIGHT: Float = HudOverlayLayoutEngine.CREDITS_ROW_HEIGHT
        const val STAT_ROW_H: Float = HudOverlayLayoutEngine.STAT_ROW_H
        const val STAT_ROW_GAP: Float = HudOverlayLayoutEngine.STAT_ROW_GAP
        const val TYPE_CHIPS_PAD_V: Float = HudOverlayLayoutEngine.TYPE_CHIPS_PAD_V
        const val TYPE_CHIP_H: Float = HudOverlayLayoutEngine.TYPE_CHIP_H
        const val TYPE_CHIP_W: Float = HudOverlayLayoutEngine.TYPE_CHIP_W
        const val TYPE_CHIP_GAP: Float = HudOverlayLayoutEngine.TYPE_CHIP_GAP
        const val CARGO_ROW_HEIGHT: Float = HudOverlayLayoutEngine.CARGO_ROW_HEIGHT
        const val STOCKPILE_ROW_HEIGHT: Float = HudOverlayLayoutEngine.STOCKPILE_ROW_HEIGHT
        const val STOCKPILE_PIP_SIZE: Float = HudOverlayLayoutEngine.STOCKPILE_PIP_SIZE
        const val QUEUE_ROW_HEIGHT: Float = HudOverlayLayoutEngine.QUEUE_ROW_HEIGHT
        const val QUEUE_SLOT_SIZE: Float = HudOverlayLayoutEngine.QUEUE_SLOT_SIZE
        const val NOTICE_H: Float = HudOverlayLayoutEngine.NOTICE_H
        const val NOTICE_GAP: Float = HudOverlayLayoutEngine.NOTICE_GAP
        const val MENU_PAD: Float = HudOverlayLayoutEngine.MENU_PAD
        const val MENU_ROW_H: Float = HudOverlayLayoutEngine.MENU_ROW_H
        const val MENU_ROW_GAP: Float = HudOverlayLayoutEngine.MENU_ROW_GAP
        const val PAUSE_CARD_W: Float = HudOverlayLayoutEngine.PAUSE_CARD_W
        const val PAUSE_CARD_H: Float = HudOverlayLayoutEngine.PAUSE_CARD_H

        fun computeQueueSlotRects(rect: Rectangle, lang: UiLanguage, slotCount: Int = 5, touchControls: Boolean = false): List<Rectangle> =
            HudOverlayLayoutEngine.computeQueueSlotRects(rect, lang, slotCount, touchControls)

        fun computeQueueBadgeRect(
            slotRect: Rectangle,
            textWidth: Float,
            textHeight: Float,
            metrics: UiThemeMetrics = UiTheme.DEFAULT.metrics,
        ): Rectangle = HudOverlayLayoutEngine.computeQueueBadgeRect(slotRect, textWidth, textHeight, metrics)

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
        ): HudOverlayLayout = HudOverlayLayoutEngine.computeLayout(
            stageW, stageH, minimapWellH, snapshot, externalActionsH, touchControls, compact, minimapDock, safeInsets,
        )

        internal fun typeChipRowCount(sidebarWidth: Float, badgeCount: Int): Int =
            HudOverlayLayoutEngine.typeChipRowCount(sidebarWidth, badgeCount)

        internal fun computeTypeChipRects(sectionRect: Rectangle, section: HudTypeChipsSection, touchControls: Boolean = false): List<Rectangle> =
            HudOverlayLayoutEngine.computeTypeChipRects(sectionRect, section, touchControls)
    }
}
