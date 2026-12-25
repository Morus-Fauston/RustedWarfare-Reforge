package com.rustedwarfare.reforge.client.hud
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
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Scene2D coordinator for the in-game HUD chrome, delegating pure layout math to [HudOverlayLayoutEngine],
 * right-sidebar drawing to [HudSidebarRenderer], and system-bar/notice/modal drawing to [HudInMatchModalRenderer]
 * (`ENG-P024-006`).
 */
internal class InGameHudOverlay(
    internal val skin: Skin,
    internal val fontsProvider: () -> UiFontSet?,
    internal val fallbackFontProvider: () -> BitmapFont,
    unitIconProvider: (String) -> TextureRegion?,
    commandIconProvider: (String) -> TextureRegion? = { null },
    private val callbacks: InGameHudCallbacks,
    internal val themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
    private val touchControlsProvider: () -> Boolean = { false },
    private val modifierKeyPressed: (Int) -> Boolean = { key -> Gdx.input?.isKeyPressed(key) == true },
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : Group() {
    private val colors: UiThemeColors get() = themeProvider.currentTheme().colors

    private var snapshot: HudSnapshot? = null
    private var notices: List<HudNoticeItem> = emptyList()
    private var cameraFollowing: Boolean = false
    internal val tacticalBannerOverlay: HudTacticalBannerOverlay = HudTacticalBannerOverlay()
    internal val screenTextOverlay: HudScreenTextOverlay = HudScreenTextOverlay()
    internal var tacticalBannerMultiWorld: Boolean = false
    internal var stageW: Float = 960f
    internal var stageH: Float = 640f
    private var minimapWellH: Float = 148f
    private var externalActionsH: Float = 0f
    private var showDebugButton: Boolean = false
    private var debugActive: Boolean = false
    private var showConsoleButton: Boolean = false
    private var consoleActive: Boolean = false
    private var debugLeftColumnBottomY: Float? = null
    private var noticeTopYOverride: Float? = null
    internal var activeSafeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO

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

    private val btnMenu = HudHitActor(onClick = { callbacks.onToggleMenu() })
    private val btnPause = HudHitActor(onClick = { callbacks.onTogglePause() })
    private val btnRate1 = HudHitActor(onClick = { callbacks.onSelectRate(OfflineRate.NORMAL) })
    private val btnRate2 = HudHitActor(onClick = { callbacks.onSelectRate(OfflineRate.DOUBLE) })
    private val btnRate4 = HudHitActor(onClick = { callbacks.onSelectRate(OfflineRate.QUADRUPLE) })
    private val btnRate8 = HudHitActor(onClick = { callbacks.onSelectRate(OfflineRate.OCTUPLE) })
    private val btnDebug = HudHitActor(onClick = { callbacks.onToggleDebug() })
    private val btnConsole = HudHitActor(onClick = { callbacks.onToggleConsole() })
    private val btnIdleBuilders = HudHitActor(onClick = { callbacks.onSelectIdleBuilder() })
    private val btnTouchAllCombat = HudHitActor(onClick = { callbacks.onSelectAllCombatUnits() })
    private val btnTouchFocusBase = HudHitActor(onClick = { callbacks.onFocusBase() })
    private val btnTouchClearSelection = HudHitActor(onClick = { callbacks.onClearSelection() })
    private val btnGlobalBuild = HudHitActor(onClick = { callbacks.onToggleGlobalBuildPanel() })

    private val spectatorChrome = HudSpectatorChromeController(
        callbacks = callbacks,
        touchControlsProvider = touchControlsProvider,
        snapshotProvider = { snapshot },
        bodyFontProvider = ::bodyFont,
        measureCellWidth = ::measureSystemCellWidth,
        onRelayoutRequested = ::relayoutSpectatorChrome,
    )

    internal val spectatorBarScrollXForTest: Float get() = spectatorChrome.barScrollX
    internal val spectatorBarMaxScrollXForTest: Float get() = spectatorChrome.barMaxScrollX
    internal val spectatorPerspectiveBarRectForTest: Rectangle get() = Rectangle(spectatorChrome.perspectiveBarRect)

    internal val spectatorScoreboardBottomY: Float?
        get() = spectatorChrome.scoreboardBottomY(snapshot)

    internal var isSpectatorScoreboardCollapsed: Boolean
        get() = spectatorChrome.scoreboardCollapsed
        set(value) {
            spectatorChrome.setScoreboardCollapsed(value)
        }

    private val saveButton = HudHitActor(onClick = { callbacks.onSaveMenu(true) })
    private val loadButton = HudHitActor(onClick = { callbacks.onSaveMenu(false) })
    private val btnMenuResume = HudHitActor(onClick = { callbacks.onMenuResume() })
    private val btnMenuRestart = HudHitActor(onClick = { callbacks.onMenuRestart() })
    private val btnMenuSurrender = HudHitActor(onClick = { callbacks.onMenuSurrender() })
    private val btnMenuBack = HudHitActor(onClick = { callbacks.onMenuBackToStart() })
    private val btnMenuSettings = HudHitActor(onClick = { callbacks.onMenuSettings() })
    private val btnPauseResume = HudHitActor(onClick = { callbacks.onTogglePause() })

    private var lastTypeChipClickTypeId: String? = null
    private var lastTypeChipClickMs: Long = -1L

    private val typeChipActors = List(HudSidebarProjection.MAX_TYPE_CHIPS) { idx ->
        HudTypeChipActor(
            touchControlsProvider = touchControlsProvider,
            modifierKeyPressed = modifierKeyPressed,
            onLeftClick = { ctrlDown, shiftDown ->
                val chip = snapshot?.typeChips?.chips?.getOrNull(idx) ?: return@HudTypeChipActor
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
                val chip = snapshot?.typeChips?.chips?.getOrNull(idx) ?: return@HudTypeChipActor
                lastTypeChipClickTypeId = null
                lastTypeChipClickMs = -1L
                callbacks.onRemoveSelectedType(chip.typeId)
            },
        )
    }
    private val queueSlotActors = List(5) { idx ->
        HudHitActor(
            onClick = {
                val queue = snapshot?.queueSection ?: return@HudHitActor
                val slot = queue.slots.getOrNull(idx) ?: return@HudHitActor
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
    internal var suppressPauseModal: Boolean = false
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
        spectatorChrome.attachTo(this)
        addActor(btnMenuResume)
        addActor(saveButton)
        addActor(loadButton)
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
        val wRate8 = measureSystemCellWidth("8×", countMonoFont())
        btnRate8.setActiveBounds(cx, sysY, wRate8, sysBarH); cx += wRate8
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

        val showPauseModal = hudSnapshot.simPaused && !suppressPauseModal
        val modalOpen = hudSnapshot.menuOpen || showPauseModal
        scrimActor.setBounds(0f, 0f, stageW, stageH)
        scrimActor.touchable = if (modalOpen) Touchable.enabled else Touchable.disabled

        saveButton.disable()
        loadButton.disable()
        if (hudSnapshot.menuOpen) {
            val menuTop = layout.systemBarRect.y - 6f
            val rowW = UiTokens.MENU_PANEL_WIDTH - MENU_PAD * 2f
            val rowX = layout.systemBarRect.x + MENU_PAD
            var ry = menuTop - MENU_PAD - MENU_ROW_H
            btnMenuResume.setActiveBounds(rowX, ry, rowW, MENU_ROW_H); ry -= (MENU_ROW_H + MENU_ROW_GAP)
            if (callbacks.hasSaveMenu()) {
                saveButton.setActiveBounds(rowX, ry, rowW, MENU_ROW_H)
                ry -= MENU_ROW_H + MENU_ROW_GAP
                loadButton.setActiveBounds(rowX, ry, rowW, MENU_ROW_H)
                ry -= MENU_ROW_H + MENU_ROW_GAP
            }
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

        if (showPauseModal && !hudSnapshot.menuOpen) {
            val r = HudOverlayLayoutEngine.computePauseResumeButtonRect(stageW, stageH, callbacks.hasSaveMenu())
            if (callbacks.hasSaveMenu()) {
                saveButton.setActiveBounds(stageW / 2 - 99f, r.y + 86f, 198f, MENU_ROW_H)
                loadButton.setActiveBounds(stageW / 2 - 99f, r.y + 46f, 198f, MENU_ROW_H)
            }
            btnPauseResume.setActiveBounds(r.x, r.y, r.width, r.height)
        } else {
            btnPauseResume.disable()
        }
    }

    private fun relayoutSpectatorChrome() {
        spectatorChrome.relayout(snapshot, layout, debugActive, debugLeftColumnBottomY, activeSafeInsets)
    }

    internal fun setSpectatorBarScrollXForTest(offset: Float) {
        spectatorChrome.setScrollXForTest(offset)
    }

    private fun setAllHitActorsDisabled() {
        sidebarBlocker.touchable = Touchable.disabled
        scrimActor.touchable = Touchable.disabled
        saveButton.disable()
        loadButton.disable()
        btnMenu.disable(); btnPause.disable()
        btnRate1.disable(); btnRate2.disable(); btnRate4.disable(); btnRate8.disable(); btnDebug.disable(); btnConsole.disable()
        btnIdleBuilders.disable(); btnTouchAllCombat.disable(); btnTouchFocusBase.disable(); btnTouchClearSelection.disable()
        btnGlobalBuild.disable()
        spectatorChrome.disable()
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
        cx += measureSystemCellWidth("8×", countMonoFont())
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
            if (HudOverlayLayoutEngine.computePauseCardRect(stageW, stageH, callbacks.hasSaveMenu()).contains(stageX, stageY)) return true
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
        if (snap.isAllAiSpectator && spectatorChrome.containsPoint(stageX, stageY)) return true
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
        if (btnRate8.isVisible) {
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
        if (callbacks.hasSaveMenu() && (snap.menuOpen || snap.simPaused)) {
            list += DrawnAction("match-save", saveButton, UiStrings.get("save.write", lang), enabled = true)
            list += DrawnAction("match-load", loadButton, UiStrings.get("save.read", lang), enabled = true)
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
                spectatorChrome.appendDrawnActions(snap, list)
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
                spectatorChrome.draw(modalRenderer, batch, white, snap, parentAlpha, stage)
            }
            val bold = fontsProvider()?.keyBold
            val bannerOffset = tacticalBannerOverlay.draw(
                batch, white, bodyFont(), bold, themeProvider.currentTheme(),
                stageW, stageH, activeSafeInsets, tacticalBannerMultiWorld, parentAlpha,
            )
            screenTextOverlay.draw(
                batch, white, bodyFont(), bold, themeProvider.currentTheme(),
                stageW, stageH, activeSafeInsets, tacticalBannerMultiWorld, bannerOffset, parentAlpha,
            )
        }

        batch.packedColor = origColor
    }

    internal fun syncTacticalBanner(
        deltaSeconds: Float,
        messages: List<com.rustedwarfare.reforge.core.sim.AuthoritativeMessageObservation>,
        objectives: List<com.rustedwarfare.reforge.core.sim.ObjectiveEntry>,
        messageStreamState: MatchMessageStreamState,
        isMultiWorld: Boolean,
        sessionIdentity: Int = 0,
        screenTexts: List<com.rustedwarfare.reforge.core.sim.ScreenTextObservation> = emptyList(),
    ) {
        tacticalBannerMultiWorld = isMultiWorld
        tacticalBannerOverlay.sync(deltaSeconds, messages, objectives, messageStreamState, sessionIdentity)
        screenTextOverlay.sync(objectives, screenTexts)
    }

    fun drawModalLayer(batch: Batch, parentAlpha: Float) {
        val snap = snapshot ?: return
        val showPauseModal = snap.simPaused && !suppressPauseModal
        if (!snap.menuOpen && !showPauseModal) return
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
        val saveRows = if (callbacks.hasSaveMenu()) listOf(
            HudInMatchModalRenderer.MenuRowItem(saveButton, saveButton.hovered, "save", UiStrings.get("save.write", snap.language), null, false),
            HudInMatchModalRenderer.MenuRowItem(loadButton, loadButton.hovered, "load", UiStrings.get("save.read", snap.language), null, false),
        ) else emptyList()
        if (snap.menuOpen) {
            val lang = snap.language
            val rows = buildList {
                add(HudInMatchModalRenderer.MenuRowItem(btnMenuResume, btnMenuResume.hovered, "▶", UiStrings.get("menu.resume", lang), "Esc", danger = false))
                addAll(saveRows)
                add(HudInMatchModalRenderer.MenuRowItem(btnMenuRestart, btnMenuRestart.hovered, "↺", UiStrings.get("menu.restart", lang), null, danger = false))
                if (snap.canSurrender) {
                    add(HudInMatchModalRenderer.MenuRowItem(btnMenuSurrender, btnMenuSurrender.hovered, "!", UiStrings.get("menu.surrender", lang), null, danger = true))
                }
                add(HudInMatchModalRenderer.MenuRowItem(btnMenuBack, btnMenuBack.hovered, "←", UiStrings.get("menu.backToStart", lang), null, danger = false))
                add(HudInMatchModalRenderer.MenuRowItem(btnMenuSettings, btnMenuSettings.hovered, "⚙", UiStrings.get("menu.settings", lang), null, danger = false))
            }
            modalRenderer.drawMenuPanel(batch, white, layout.systemBarRect.y, snap.canSurrender, rows, parentAlpha, panelLeftX = layout.systemBarRect.x)
        } else if (showPauseModal) {
            modalRenderer.drawPauseCard(batch, white, stageW, stageH, snap.language, btnPauseResume, btnPauseResume.hovered, parentAlpha, saveRows)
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
