package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.Skin

enum class TouchActionTapOutcome {
    PREVIEW,
    EXECUTE,
}

class TouchActionPreviewState {
    var previewUnitId: String? = null
        private set
    var previewActionId: String? = null
        private set

    val active: Boolean get() = previewActionId != null

    fun isPreviewing(unitId: String?, actionId: String): Boolean =
        unitId != null && previewUnitId == unitId && previewActionId == actionId

    fun reconcile(currentPrimaryUnitId: String?, availableActionIds: Set<String>) {
        if (previewUnitId == null || previewActionId == null) return
        if (currentPrimaryUnitId == null || previewUnitId != currentPrimaryUnitId || previewActionId !in availableActionIds) {
            clear()
        }
    }

    fun onActionTap(primaryUnitId: String?, key: HudActionKeyModel): TouchActionTapOutcome {
        if (key.isTargetAction) {
            clear()
            return TouchActionTapOutcome.EXECUTE
        }
        if (primaryUnitId != null && previewUnitId == primaryUnitId && previewActionId == key.id) {
            return TouchActionTapOutcome.EXECUTE
        }
        previewUnitId = primaryUnitId
        previewActionId = key.id
        return TouchActionTapOutcome.PREVIEW
    }

    fun clear() {
        previewUnitId = null
        previewActionId = null
    }
}

/**
 * Scene2D coordinator for the HUD action list, delegating pure grid/card geometry to [HudActionGridLayout],
 * GL keycap/tooltip drawing to [HudActionKeyRenderer], and floating touch/tooltip cards to
 * [HudActionFloatingCardsController].
 */
internal class HudActionPanel(
    private val skin: Skin,
    private val stage: Stage,
    private val touchControlsProvider: () -> Boolean,
    fontsProvider: () -> UiFontSet?,
    fallbackFontProvider: () -> BitmapFont,
    unitIconProvider: (String) -> TextureRegion?,
    commandIconProvider: (String) -> TextureRegion?,
    private val onCommonCommand: (String) -> Unit,
    private val onExclusiveAction: (HudActionKeyModel, Boolean) -> Unit,
    private val onDisabledFlash: (HudActionKeyModel) -> Unit,
    private val onSelectSlot: (Int) -> Unit = {},
    private val themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
    private val activeGuard: () -> Boolean = { true },
    private val onSyncBeforeRelease: () -> Unit = {},
    internal val touchOwnership: TouchPointerOwnership? = null,
    private val onToggleBlueprintTier: () -> Unit = {},
    private val onRebuildViewportRuins: () -> Unit = {},
) {
    internal constructor(
        skin: Skin,
        stage: Stage,
        touchControls: Boolean,
        fontsProvider: () -> UiFontSet?,
        fallbackFontProvider: () -> BitmapFont,
        unitIconProvider: (String) -> TextureRegion?,
        commandIconProvider: (String) -> TextureRegion?,
        onCommonCommand: (String) -> Unit,
        onExclusiveAction: (HudActionKeyModel, Boolean) -> Unit,
        onDisabledFlash: (HudActionKeyModel) -> Unit,
        onSelectSlot: (Int) -> Unit = {},
        themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
        activeGuard: () -> Boolean = { true },
        onSyncBeforeRelease: () -> Unit = {},
        touchOwnership: TouchPointerOwnership? = null,
        onToggleBlueprintTier: () -> Unit = {},
        onRebuildViewportRuins: () -> Unit = {},
    ) : this(
        skin = skin,
        stage = stage,
        touchControlsProvider = { touchControls },
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        unitIconProvider = unitIconProvider,
        commandIconProvider = commandIconProvider,
        onCommonCommand = onCommonCommand,
        onExclusiveAction = onExclusiveAction,
        onDisabledFlash = onDisabledFlash,
        onSelectSlot = onSelectSlot,
        themeProvider = themeProvider,
        activeGuard = activeGuard,
        onSyncBeforeRelease = onSyncBeforeRelease,
        touchOwnership = touchOwnership,
        onToggleBlueprintTier = onToggleBlueprintTier,
        onRebuildViewportRuins = onRebuildViewportRuins,
    )

    internal val panelSkin: Skin get() = skin
    internal val panelStage: Stage get() = stage
    internal val isTouchControls: Boolean get() = touchControlsProvider()
    private val touchControls: Boolean get() = touchControlsProvider()
    private val theme: UiTheme get() = themeProvider.currentTheme()
    private val colors: UiThemeColors get() = theme.colors
    private var appliedScrollTheme: UiTheme? = null
    internal var currentSnapshot = HudActionListSnapshot(false, emptyList(), null, emptyList(), emptyList())
        private set
    internal var currentTargetCard: HudTargetModeCardModel? = null
        private set
    internal var anchorLeft = 0f
        private set
    private var anchorTopY = 0f
    private var anchorWidth = 212f
    private var anchorMaxHeight = 320f
    internal var stageW = 960f
        private set
    internal var stageH = 640f
        private set
    internal var systemBarRightX = 0f
        private set
    internal var systemBarBottomY = 0f
        private set

    internal var hoveredKeyId: String? = null
        private set
    internal var hoveredKeyTopY: Float = 0f
    private val flashTimers = LinkedHashMap<String, Float>()
    internal val touchPreview = TouchActionPreviewState()
    private var activePrimaryUnitId: String? = null
    private var activeSelectionToken: Any? = null
    internal var activeLanguage: UiLanguage = UiLanguage.ZH
        private set
    private var compactLayout: Boolean = false
    internal var detachedMinimapBottomY: Float? = null
        private set
    internal var targetCardRightLimitX: Float? = null
        private set
    internal var activeSafeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO
        private set

    private val drawPrimitives = HudDrawPrimitives()
    internal val keyRenderer = HudActionKeyRenderer(
        drawPrimitives = drawPrimitives,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        unitIconProvider = unitIconProvider,
        commandIconProvider = commandIconProvider,
        themeProvider = themeProvider,
    )
    internal val scratchStagePt = Vector2()

    internal var layoutRecomputeCountForTest: Long = 0L
        private set

    internal fun resetLayoutRecomputeCountForTest() {
        layoutRecomputeCountForTest = 0L
    }

    internal fun notifySyncBeforeRelease() = onSyncBeforeRelease()
    internal fun isActiveGuardOpen(): Boolean = activeGuard()
    internal fun dispatchExclusiveAction(key: HudActionKeyModel, cancel: Boolean) = onExclusiveAction(key, cancel)
    internal fun dispatchDisabledFlash(key: HudActionKeyModel) = onDisabledFlash(key)
    internal fun dispatchToggleBlueprintTier() = onToggleBlueprintTier()
    internal fun dispatchRebuildViewportRuins() = onRebuildViewportRuins()

    private val commonGroup: Group = object : Group() {
        override fun draw(batch: Batch, parentAlpha: Float) {
            if (!isVisible) return
            val white = skin.getRegion("white")
            val orig = batch.packedColor
            for (btn in commonButtons) {
                val m = btn.model ?: continue
                if (btn.isVisible) {
                    keyRenderer.drawCommonKey(batch, white, m, btn.hovered, x + btn.x, y + btn.y, btn.width, btn.height, parentAlpha)
                }
            }
            currentSnapshot.ownerSubtitle?.let { owner ->
                drawPrimitives.drawTextLeft(batch, keyRenderer.smallFont(), owner, x, y + ownerTextY, colors.dim, parentAlpha)
            }
            batch.packedColor = orig
        }
    }.apply {
        isTransform = false
        touchable = Touchable.childrenOnly
        isVisible = false
        this@HudActionPanel.stage.addActor(this)
    }

    private var ownerTextY: Float = 0f

    private class CommonButtonActor(
        val index: Int,
        private val panel: HudActionPanel,
        private val onClick: (String) -> Unit,
    ) : Actor() {
        var model: HudCommonCommandModel? = null
        var hovered: Boolean = false
            private set
        private var pressActive = false
        private var capturedPointer = -1
        private var pressOwnerToken: Any? = null

        fun cancelPress() {
            pressActive = false
            capturedPointer = -1
            pressOwnerToken = null
        }
        fun clearHover() { hovered = false }

        init {
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if ((!panel.touchControls && pointer != 0) || capturedPointer != -1 || button != Input.Buttons.LEFT || model == null) return false
                    panel.onSyncBeforeRelease()
                    if (!panel.activeGuard() || model == null) return false
                    capturedPointer = pointer
                    pressActive = true
                    pressOwnerToken = panel.activeSelectionToken
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != capturedPointer || button != Input.Buttons.LEFT) return
                    val wasPressed = pressActive
                    val ownerToken = pressOwnerToken
                    cancelPress()
                    if (!wasPressed || event.isTouchFocusCancel) return
                    if (x !in 0f..width || y !in 0f..height) return
                    panel.onSyncBeforeRelease()
                    val m = model ?: return
                    if (!panel.activeGuard() || panel.activeSelectionToken != ownerToken) return
                    onClick(m.id)
                }

                override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                    if (pointer == -1) hovered = true
                }

                override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                    if (pointer == -1) hovered = false
                }
            })
        }
    }

    private val commonButtons = ArrayList<CommonButtonActor>(6)

    private fun ensureCommonButtonPool(size: Int) {
        while (commonButtons.size < size) {
            val idx = commonButtons.size
            val actor = CommonButtonActor(idx, this) { id ->
                touchPreview.clear()
                onCommonCommand(id)
            }
            commonGroup.addActor(actor)
            commonButtons.add(actor)
        }
    }

    private class KeyActor(
        var model: HudActionKeyModel,
        private val panel: HudActionPanel,
    ) : Actor() {
        var hovered: Boolean = false
            private set
        var pressed: Boolean = false
            private set
        private var pressStageX = 0f
        private var pressStageY = 0f
        private var pressButton = -1
        private var capturedPointer = -1
        private var pressOwnerToken: Any? = null
        private var pressModelId: String? = null

        fun cancelPress() {
            pressed = false
            pressButton = -1
            capturedPointer = -1
            pressOwnerToken = null
            pressModelId = null
        }
        fun clearHover() { hovered = false }

        init {
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if ((!panel.touchControls && pointer != 0) || capturedPointer != -1) return false
                    if (button != Input.Buttons.LEFT && button != Input.Buttons.RIGHT) return false
                    panel.onSyncBeforeRelease()
                    if (!panel.activeGuard()) return false
                    if (!panel.hitsInsideScroll(event.stageX, event.stageY)) return false
                    if (button == Input.Buttons.RIGHT && !model.cancelEnabled) return false
                    if (button == Input.Buttons.LEFT && !panel.touchControls && !model.enabled &&
                        model.state != HudActionKeyState.SHORT_FUNDS && model.state != HudActionKeyState.DISABLED
                    ) {
                        return false
                    }
                    capturedPointer = pointer
                    pressStageX = event.stageX
                    pressStageY = event.stageY
                    pressButton = button
                    pressOwnerToken = panel.activeSelectionToken
                    pressModelId = model.id
                    pressed = true
                    return true
                }

                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (pointer != capturedPointer || !pressed) return
                    val dx = event.stageX - pressStageX
                    val dy = event.stageY - pressStageY
                    if (dx * dx + dy * dy > 144f) cancelPress()
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != capturedPointer || button != pressButton) return
                    val wasPressed = pressed
                    val ownerToken = pressOwnerToken
                    val modelId = pressModelId
                    cancelPress()
                    if (!wasPressed || event.isTouchFocusCancel) return
                    val dx = event.stageX - pressStageX
                    val dy = event.stageY - pressStageY
                    if (dx * dx + dy * dy > 144f) return
                    if (!panel.hitsInsideScroll(event.stageX, event.stageY)) return
                    if (x < 0f || y < 0f || x > width || y > height) return
                    panel.onSyncBeforeRelease()
                    if (!panel.activeGuard()) return
                    if (panel.activeSelectionToken != ownerToken || model.id != modelId) return
                    val cancel = button == Input.Buttons.RIGHT
                    if (cancel) {
                        if (model.cancelEnabled) panel.onExclusiveAction(model, true)
                    } else if (panel.touchControls) {
                        val outcome = panel.touchPreview.onActionTap(panel.activePrimaryUnitId, model)
                        if (outcome == TouchActionTapOutcome.EXECUTE) {
                            if (model.enabled) {
                                panel.onExclusiveAction(model, false)
                            } else {
                                panel.triggerFlash(model.id)
                                panel.onDisabledFlash(model)
                            }
                        } else {
                            panel.setHoveredKey(model.id, this@KeyActor)
                        }
                    } else {
                        if (model.enabled) {
                            panel.onExclusiveAction(model, false)
                        } else {
                            panel.triggerFlash(model.id)
                            panel.onDisabledFlash(model)
                        }
                    }
                }

                override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                    if (pointer == -1 && !panel.touchControls) {
                        hovered = true
                        panel.setHoveredKey(model.id, this@KeyActor)
                    }
                }

                override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                    if (pointer == -1) {
                        hovered = false
                        panel.clearHoveredKey(model.id)
                    }
                }
            })
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            panel.keyRenderer.drawExclusiveKey(
                batch = batch,
                white = panel.skin.getRegion("white"),
                m = model,
                hovered = hovered,
                pressed = pressed,
                flashing = (panel.flashTimers[model.id] ?: 0f) > 0f,
                isTouchPreviewed = panel.touchControls && panel.touchPreview.isPreviewing(panel.activePrimaryUnitId, model.id),
                actorX = x,
                actorY = y,
                w = width,
                h = height,
                alpha = parentAlpha,
                compact = panel.compactLayout,
            )
        }
    }

    private class SlotActor(
        var model: HudAttachmentSlotModel,
        private val panel: HudActionPanel,
    ) : Actor() {
        var hovered: Boolean = false
            private set
        private var pressStageX = 0f
        private var pressStageY = 0f
        private var pressActive = false
        private var capturedPointer = -1
        private var pressOwnerToken: Any? = null

        fun cancelPress() {
            pressActive = false
            capturedPointer = -1
            pressOwnerToken = null
        }
        fun clearHover() { hovered = false }

        init {
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if ((!panel.touchControls && pointer != 0) || capturedPointer != -1 || button != Input.Buttons.LEFT) return false
                    panel.onSyncBeforeRelease()
                    if (!panel.activeGuard()) return false
                    if (!panel.hitsInsideScroll(event.stageX, event.stageY)) return false
                    capturedPointer = pointer
                    pressStageX = event.stageX
                    pressStageY = event.stageY
                    pressOwnerToken = panel.activeSelectionToken
                    pressActive = true
                    return true
                }

                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (pointer != capturedPointer || !pressActive) return
                    val dx = event.stageX - pressStageX
                    val dy = event.stageY - pressStageY
                    if (dx * dx + dy * dy > 144f) cancelPress()
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != capturedPointer || button != Input.Buttons.LEFT || !pressActive) return
                    val ownerToken = pressOwnerToken
                    cancelPress()
                    if (event.isTouchFocusCancel) return
                    val dx = event.stageX - pressStageX
                    val dy = event.stageY - pressStageY
                    if (dx * dx + dy * dy > 144f) return
                    if (!panel.hitsInsideScroll(event.stageX, event.stageY)) return
                    if (x < 0f || y < 0f || x > width || y > height) return
                    panel.onSyncBeforeRelease()
                    if (!panel.activeGuard() || panel.activeSelectionToken != ownerToken) return
                    panel.touchPreview.clear()
                    panel.onSelectSlot(model.slotNumber)
                }

                override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                    if (pointer == -1 && !panel.touchControls) {
                        hovered = true
                        panel.setHoveredKey("select-slot:${model.slotNumber}", this@SlotActor)
                    }
                }

                override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                    if (pointer == -1) {
                        hovered = false
                        panel.clearHoveredKey("select-slot:${model.slotNumber}")
                    }
                }
            })
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            panel.keyRenderer.drawSlotKey(batch, panel.skin.getRegion("white"), model, hovered, x, y, width, height, parentAlpha)
        }
    }

    private val keyContainer = Group().apply { isTransform = false }
    private val slotActors = LinkedHashMap<Int, SlotActor>()
    private val keyActors = LinkedHashMap<String, KeyActor>()
    private var gridContentW = 212f
    private var gridContentH = 0f

    internal fun keyActorById(id: String): Actor? = keyActors[id]
    internal fun slotActorByNum(slotNum: Int): Actor? = slotActors[slotNum]

    private val scrollContent = object : Group() {
        init {
            isTransform = false
            addActor(keyContainer)
        }
        override fun getWidth(): Float = gridContentW
        override fun getHeight(): Float = gridContentH
    }

    private val scrollPane = object : ScrollPane(
        scrollContent,
        ScrollPaneStyle().apply {
            val initColors = themeProvider.currentTheme().colors
            vScroll = skin.newDrawable("white", initColors.scrollTrack).apply { minWidth = SCROLLBAR_W }
            vScrollKnob = skin.newDrawable("white", initColors.line).apply { minWidth = SCROLLBAR_W; minHeight = 24f }
        },
    ) {
        override fun getMouseWheelY(): Float = 40f
    }.apply {
        setScrollingDisabled(true, false)
        setFadeScrollBars(false)
        setOverscroll(false, false)
        setSmoothScrolling(true)
        setFlickScroll(touchControls)
        setCancelTouchFocus(true)
        setVariableSizeKnobs(true)
        isVisible = false
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                this@HudActionPanel.stage.scrollFocus = this@apply
                return true
            }
        })
        this@HudActionPanel.stage.addActor(this)
    }

    private val floatingCards = HudActionFloatingCardsController(this)

    internal fun activeTouchPreviewFootnoteForTest(): String? = floatingCards.activeTouchPreviewFootnote()

    val occupiedHeight: Float
        get() = if (!commonGroup.isVisible && !scrollPane.isVisible) 0f else totalUsedHeight

    private var totalUsedHeight: Float = 0f

    fun triggerFlash(keyId: String) {
        flashTimers[keyId] = 0.25f
    }

    fun tickEffects(deltaSeconds: Float) {
        if (deltaSeconds <= 0f) return
        if (flashTimers.isNotEmpty()) {
            val iter = flashTimers.entries.iterator()
            while (iter.hasNext()) {
                val e = iter.next()
                val rem = e.value - deltaSeconds
                if (rem <= 0f) iter.remove() else e.setValue(rem)
            }
        }
        floatingCards.tickRepeat(deltaSeconds)
    }

    fun scrollTarget(hit: Actor?): Actor? =
        scrollPane.takeIf { it.isVisible && hit?.isDescendantOf(it) == true }

    internal val commonActor: Actor get() = commonGroup
    internal val scrollActor: Actor get() = scrollPane
    internal val floatingActor: Actor get() = floatingCards.floatingOverlay

    fun toFront(onToFront: (Actor) -> Unit = { it.toFront() }) {
        if (commonGroup.isVisible) onToFront(commonGroup)
        if (scrollPane.isVisible) onToFront(scrollPane)
        onToFront(floatingCards.floatingOverlay)
    }

    fun clearTouchPreview() {
        floatingCards.stopPreviewRepeat()
        touchPreview.clear()
        floatingCards.syncInteractiveBounds()
    }

    fun cancelActivePresses(clearPreview: Boolean = true) {
        floatingCards.cancelPresses()
        for (btn in commonButtons) btn.cancelPress()
        for (slot in slotActors.values) slot.cancelPress()
        for (actor in keyActors.values) actor.cancelPress()
        if (clearPreview) {
            floatingCards.stopPreviewRepeat()
            hoveredKeyId = null
            for (btn in commonButtons) btn.clearHover()
            for (slot in slotActors.values) slot.clearHover()
            for (actor in keyActors.values) actor.clearHover()
            touchPreview.clear()
        }
        floatingCards.syncInteractiveBounds()
    }

    internal fun exclusiveKeyActorForTest(actionId: String): Actor? = keyActors[actionId]
    internal fun isKeyPressedForTest(actionId: String): Boolean = keyActors[actionId]?.pressed == true
    internal fun slotActorForTest(slotNumber: Int): Actor? = slotActors[slotNumber]
    internal fun commonCommandActorForTest(commandId: String): Actor? =
        commonButtons.firstOrNull { it.isVisible && it.model?.id == commandId }
    internal fun previewMinusActorForTest(): Actor = floatingCards.previewMinusActor
    internal fun previewPlusActorForTest(): Actor = floatingCards.previewPlusActor
    internal fun previewUpgradeExecActorForTest(): Actor = floatingCards.previewUpgradeExecActor
    internal fun previewUpgradeCancelActorForTest(): Actor = floatingCards.previewUpgradeCancelActor
    internal fun targetTierToggleActorForTest(): Actor = floatingCards.targetTierToggleActor
    internal fun targetRebuildViewportActorForTest(): Actor = floatingCards.targetRebuildViewportActor
    internal fun isPreviewRepeatActiveForTest(): Boolean = floatingCards.isPreviewRepeatActive()
    internal fun commonButtonBoundsForTest(): List<Pair<String, Rectangle>> =
        commonButtons.mapNotNull { btn ->
            val m = btn.model ?: return@mapNotNull null
            if (!btn.isVisible) return@mapNotNull null
            m.id to Rectangle(btn.x, btn.y, btn.width, btn.height)
        }

    val hasTouchPreview: Boolean get() = touchControls && touchPreview.active

    fun isPointInTouchPreviewCard(stageX: Float, stageY: Float): Boolean =
        touchControls && touchPreview.active && floatingCards.lastPopupRect?.contains(stageX, stageY) == true

    fun isPointInTargetModeCard(stageX: Float, stageY: Float): Boolean =
        touchControls && currentTargetCard?.hasInteractiveTouchRow == true &&
            floatingCards.lastTargetCardLayout?.cardRect?.contains(stageX, stageY) == true

    fun isPointOnExclusiveKey(stageX: Float, stageY: Float): Boolean {
        if (!scrollPane.isVisible || !hitsInsideScroll(stageX, stageY)) return false
        val pt = Vector2()
        for (actor in keyActors.values) {
            actor.stageToLocalCoordinates(pt.set(stageX, stageY))
            if (pt.x in 0f..actor.width && pt.y in 0f..actor.height) return true
        }
        return false
    }

    fun containsPoint(x: Float, y: Float): Boolean {
        if (commonGroup.isVisible && x >= commonGroup.x && x <= commonGroup.x + commonGroup.width &&
            y >= commonGroup.y && y <= commonGroup.y + commonGroup.height
        ) return true
        if (scrollPane.isVisible && x >= scrollPane.x && x <= scrollPane.x + scrollPane.width &&
            y >= scrollPane.y && y <= scrollPane.y + scrollPane.height
        ) return true
        return false
    }

    private fun hitsInsideScroll(stageX: Float, stageY: Float): Boolean {
        if (!scrollPane.isVisible) return false
        val rightLimit = scrollPane.x + scrollPane.width - (if (scrollPane.isScrollY) SCROLLBAR_W else 0f)
        return stageX >= scrollPane.x && stageX <= rightLimit &&
            stageY >= scrollPane.y && stageY <= scrollPane.y + scrollPane.height
    }

    private fun setHoveredKey(keyId: String, actor: Actor) {
        hoveredKeyId = keyId
        val pt = actor.localToStageCoordinates(Vector2(0f, actor.height))
        hoveredKeyTopY = pt.y
        if (touchControls) floatingCards.syncInteractiveBounds()
    }

    private fun clearHoveredKey(keyId: String) {
        if (hoveredKeyId == keyId) hoveredKeyId = null
    }

    fun syncModels(
        actionSnapshot: HudActionListSnapshot?,
        targetModeCard: HudTargetModeCardModel?,
        primaryUnitId: String? = null,
        language: UiLanguage = UiStrings.currentLanguage,
        selectionToken: Any? = primaryUnitId,
    ) {
        if (activeSelectionToken != selectionToken) {
            activeSelectionToken = selectionToken
            cancelActivePresses(clearPreview = false)
        }
        activePrimaryUnitId = primaryUnitId
        activeLanguage = language
        currentTargetCard = targetModeCard
        if (actionSnapshot == null || actionSnapshot.isEmpty) {
            currentSnapshot = HudActionListSnapshot(false, emptyList(), null, emptyList(), emptyList())
            floatingCards.stopPreviewRepeat()
            touchPreview.clear()
            floatingCards.syncInteractiveBounds()
            return
        }
        if (!touchControls || targetModeCard != null) {
            touchPreview.clear()
        } else if (touchPreview.active) {
            val idSet = HashSet<String>(actionSnapshot.exclusiveKeys.size * 2)
            for (k in actionSnapshot.exclusiveKeys) idSet.add(k.id)
            touchPreview.reconcile(primaryUnitId, idSet)
        }
        currentSnapshot = actionSnapshot
        val commonCmds = if (actionSnapshot.showCommonBar) actionSnapshot.commonCommands else emptyList()
        for (i in commonCmds.indices) {
            commonButtons.getOrNull(i)?.model = commonCmds[i]
        }
        for (s in actionSnapshot.attachmentSlots) {
            slotActors[s.slotNumber]?.model = s
        }
        for (k in actionSnapshot.exclusiveKeys) {
            keyActors[k.id]?.model = k
        }
        floatingCards.syncInteractiveBounds()
    }

    fun update(
        stageWidth: Float,
        stageHeight: Float,
        sidebarLeft: Float,
        actionsTopY: Float,
        sidebarWidth: Float,
        actionsMaxHeight: Float,
        actionSnapshot: HudActionListSnapshot?,
        targetModeCard: HudTargetModeCardModel?,
        primaryUnitId: String? = null,
        language: UiLanguage = UiStrings.currentLanguage,
        selectionToken: Any? = primaryUnitId,
        systemBarRightX: Float = 0f,
        systemBarBottomY: Float = 0f,
        compactLayout: Boolean = false,
        detachedMinimapBottomY: Float? = null,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
        targetCardRightLimitX: Float? = null,
    ) {
        layoutRecomputeCountForTest++
        this.compactLayout = compactLayout
        this.detachedMinimapBottomY = detachedMinimapBottomY
        this.activeSafeInsets = safeInsets
        this.targetCardRightLimitX = targetCardRightLimitX ?: sidebarLeft
        if (activeSelectionToken != selectionToken) {
            activeSelectionToken = selectionToken
            cancelActivePresses(clearPreview = false)
        }
        activePrimaryUnitId = primaryUnitId
        activeLanguage = language
        this.systemBarRightX = systemBarRightX.coerceAtLeast(0f)
        this.systemBarBottomY = systemBarBottomY.coerceAtLeast(0f)
        val activeTheme = theme
        if (appliedScrollTheme != activeTheme) {
            appliedScrollTheme = activeTheme
            scrollPane.style = ScrollPane.ScrollPaneStyle(scrollPane.style).apply {
                vScroll = skin.newDrawable("white", activeTheme.colors.scrollTrack).apply { minWidth = SCROLLBAR_W }
                vScrollKnob = skin.newDrawable("white", activeTheme.colors.line).apply { minWidth = SCROLLBAR_W; minHeight = 24f }
            }
        }
        if (actionSnapshot == null || targetModeCard != null) {
            touchPreview.clear()
        } else {
            touchPreview.reconcile(primaryUnitId, actionSnapshot.exclusiveKeys.map { it.id }.toSet())
        }
        stageW = stageWidth.coerceAtLeast(1f)
        stageH = stageHeight.coerceAtLeast(1f)
        currentTargetCard = targetModeCard
        floatingCards.floatingOverlay.setBounds(0f, 0f, stageW, stageH)
        floatingCards.floatingVisualActor.setBounds(0f, 0f, stageW, stageH)

        if (actionSnapshot == null || actionSnapshot.isEmpty) {
            currentSnapshot = HudActionListSnapshot(false, emptyList(), null, emptyList(), emptyList())
            commonGroup.isVisible = false
            scrollPane.isVisible = false
            if (stage.scrollFocus === scrollPane) stage.scrollFocus = null
            hoveredKeyId = null
            totalUsedHeight = 0f
            floatingCards.syncInteractiveBounds()
            return
        }

        val prevIds = currentSnapshot.exclusiveKeys.map { it.id }
        val nextIds = actionSnapshot.exclusiveKeys.map { it.id }
        val prevSlotNums = currentSnapshot.attachmentSlots.map { it.slotNumber }
        val nextSlotNums = actionSnapshot.attachmentSlots.map { it.slotNumber }
        val structureChanged = prevIds != nextIds || prevSlotNums != nextSlotNums
        currentSnapshot = actionSnapshot

        anchorLeft = sidebarLeft + UiTokens.SIDEBAR_PAD_H
        anchorTopY = actionsTopY
        anchorWidth = (sidebarWidth - UiTokens.SIDEBAR_PAD_H * 2f).coerceAtLeast(140f)
        anchorMaxHeight = actionsMaxHeight.coerceAtLeast(0f)

        val padV = if (compactLayout) UiTokens.SIDEBAR_PAD_V_COMPACT else UiTokens.SIDEBAR_PAD_V
        var cursorY = anchorTopY - padV

        val commonCmds = if (actionSnapshot.showCommonBar) actionSnapshot.commonCommands else emptyList()
        val commonGrid = if (commonCmds.isNotEmpty()) {
            HudActionGridLayout.computeCommonCommandGrid(
                commands = commonCmds,
                availWidth = anchorWidth,
                keyHeight = UiTokens.commonKeyHeight(touchControls, compactLayout),
                gap = UiTokens.KEY_GAP,
                touchControls = touchControls,
                measureRequiredWidth = keyRenderer::measureRequiredCommonButtonWidth,
            )
        } else null
        val commonH = commonGrid?.totalHeight ?: 0f
        val ownerH = if (actionSnapshot.ownerSubtitle != null) OWNER_LINE_H else 0f
        val pinnedH = commonH + (if (commonH > 0f && ownerH > 0f) 4f else 0f) + ownerH

        if (pinnedH > 0f) {
            val groupY = cursorY - pinnedH
            commonGroup.setBounds(anchorLeft, groupY, anchorWidth, pinnedH)
            commonGroup.isVisible = true
            if (commonGrid != null && commonCmds.isNotEmpty()) {
                ensureCommonButtonPool(commonCmds.size)
                val gridBottomY = pinnedH - commonH
                for (i in commonButtons.indices) {
                    val btn = commonButtons[i]
                    val m = commonCmds.getOrNull(i)
                    val cell = commonGrid.bounds.getOrNull(i)
                    btn.model = m
                    btn.isVisible = m != null && cell != null
                    if (m != null && cell != null) {
                        btn.setBounds(cell.x, gridBottomY + cell.y, cell.width, cell.height)
                    }
                }
            } else {
                commonButtons.forEach { it.isVisible = false; it.model = null }
            }
            ownerTextY = ownerH * 0.5f
            cursorY = groupY - (if (actionSnapshot.exclusiveKeys.isNotEmpty() || actionSnapshot.attachmentSlots.isNotEmpty()) 6f else 0f)
        } else {
            commonGroup.isVisible = false
            commonButtons.forEach { it.isVisible = false; it.model = null }
        }

        val slots = actionSnapshot.attachmentSlots
        val keys = actionSnapshot.exclusiveKeys
        if (slots.isNotEmpty() || keys.isNotEmpty()) {
            val grid = HudActionGridLayout.computeExclusiveGrid(
                slotCount = slots.size,
                keyCount = keys.size,
                anchorWidth = anchorWidth,
                availForScroll = cursorY - UiTokens.SCREEN_MARGIN - activeSafeInsets.bottom.coerceAtLeast(0f) - padV,
                touchControls = touchControls,
                scrollbarWidth = SCROLLBAR_W,
                compact = compactLayout,
            )
            gridContentW = grid.gridContentWidth
            gridContentH = grid.gridContentHeight
            scrollContent.setSize(gridContentW, gridContentH)
            keyContainer.setSize(gridContentW, gridContentH)

            if (structureChanged) {
                hoveredKeyId = null
                keyContainer.clearChildren()
                slotActors.clear()
                keyActors.clear()
                for (s in slots) {
                    val actor = SlotActor(s, this)
                    slotActors[s.slotNumber] = actor
                    keyContainer.addActor(actor)
                }
                for (k in keys) {
                    val actor = KeyActor(k, this)
                    keyActors[k.id] = actor
                    keyContainer.addActor(actor)
                }
            } else {
                for (s in slots) slotActors[s.slotNumber]?.model = s
                for (k in keys) keyActors[k.id]?.model = k
            }

            slots.forEachIndexed { idx, s ->
                val b = grid.slotBounds[idx]
                slotActors[s.slotNumber]?.setBounds(b.x, b.y, b.width, b.height)
            }
            keys.forEachIndexed { idx, k ->
                val b = grid.keyBounds[idx]
                keyActors[k.id]?.setBounds(b.x, b.y, b.width, b.height)
            }

            scrollPane.setBounds(anchorLeft, cursorY - grid.scrollHeight, anchorWidth, grid.scrollHeight)
            scrollPane.isVisible = grid.scrollHeight > 4f
            scrollPane.setFlickScroll(touchControls)
            if (structureChanged) {
                scrollPane.scrollY = 0f
                scrollPane.updateVisualScroll()
            }
            scrollPane.layout()
            cursorY -= grid.scrollHeight
        } else {
            scrollPane.isVisible = false
            if (stage.scrollFocus === scrollPane) stage.scrollFocus = null
            hoveredKeyId = null
        }

        totalUsedHeight = (anchorTopY - cursorY + padV).coerceAtMost(anchorMaxHeight)
        floatingCards.syncInteractiveBounds()
    }

    fun drawnActions(): List<DrawnAction> {
        val result = mutableListOf<DrawnAction>()
        if (commonGroup.isVisible) {
            for (btn in commonButtons) {
                val m = btn.model ?: continue
                if (btn.isVisible) result += DrawnAction(m.id, btn, m.label, enabled = m.enabled)
            }
        }
        if (scrollPane.isVisible) {
            result += DrawnAction("action-list", scrollPane, "Actions", enabled = true)
            if (scrollPane.isScrollY) {
                result += DrawnAction(
                    "action-list-scrollbar",
                    scrollPane,
                    when {
                        scrollPane.visualScrollPercentY >= 0.99f -> "at-bottom"
                        scrollPane.visualScrollPercentY <= 0.01f -> "at-top"
                        else -> "scrollable"
                    },
                    localBounds = Rectangle(scrollPane.width - SCROLLBAR_W, 0f, SCROLLBAR_W, scrollPane.height),
                )
            }
            val pt = Vector2()
            for (slot in currentSnapshot.attachmentSlots) {
                val actor = slotActors[slot.slotNumber] ?: continue
                actor.localToStageCoordinates(pt.setZero())
                if (pt.y < scrollPane.y - 1f || pt.y + actor.height > scrollPane.y + scrollPane.height + 1f) continue
                result += DrawnAction("select-slot:${slot.slotNumber}", actor, slot.title, enabled = true)
                result += DrawnAction("unit-action:selectSlot${slot.slotNumber}", actor, slot.title, enabled = true)
            }
            for (key in currentSnapshot.exclusiveKeys) {
                val actor = keyActors[key.id] ?: continue
                actor.localToStageCoordinates(pt.setZero())
                if (pt.y < scrollPane.y - 1f || pt.y + actor.height > scrollPane.y + scrollPane.height + 1f) continue
                result += DrawnAction(key.id, actor, key.title, enabled = key.enabled)
                key.cancelId?.let { cid ->
                    result += DrawnAction(cid, actor, key.title, button = "right", enabled = key.cancelEnabled)
                }
            }
        }
        floatingCards.collectTouchCardDrawnActions(result)
        return result
    }

    internal fun computeTargetModeCardBounds(card: HudTargetModeCardModel): Rectangle =
        keyRenderer.computeTargetModeCardBounds(
            card, stageW, stageH, systemBarRightX, systemBarBottomY,
            safeInsets = activeSafeInsets,
            battlefieldRightX = targetCardRightLimitX,
        )

    companion object {
        const val SCROLLBAR_W: Float = 6f
        const val OWNER_LINE_H: Float = 16f
        const val REPEAT_INITIAL_DELAY_SEC: Float = 0.35f
        const val REPEAT_SLOW_INTERVAL_SEC: Float = 0.14f
        const val REPEAT_FAST_THRESHOLD_SEC: Float = 1.20f
        const val REPEAT_FAST_INTERVAL_SEC: Float = 0.08f

        internal typealias CommonCommandGridLayout = HudActionGridLayout.CommonCommandGridLayout

        internal fun computeCommonCommandGrid(
            commands: List<HudCommonCommandModel>,
            availWidth: Float,
            keyHeight: Float,
            gap: Float = UiTokens.KEY_GAP,
            touchControls: Boolean = false,
            measureRequiredWidth: (HudCommonCommandModel) -> Float,
        ): CommonCommandGridLayout = HudActionGridLayout.computeCommonCommandGrid(
            commands = commands,
            availWidth = availWidth,
            keyHeight = keyHeight,
            gap = gap,
            touchControls = touchControls,
            measureRequiredWidth = measureRequiredWidth,
        )
    }
}
