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
 * Scene2D coordinator for the HUD action list, delegating pure grid/card geometry to [HudActionGridLayout]
 * and GL keycap/tooltip drawing to [HudActionKeyRenderer] (`ENG-P024-006`).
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
    private val touchOwnership: TouchPointerOwnership? = null,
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

    private val touchControls: Boolean get() = touchControlsProvider()
    private val theme: UiTheme get() = themeProvider.currentTheme()
    private val colors: UiThemeColors get() = theme.colors
    private var appliedScrollTheme: UiTheme? = null
    private var snapshot = HudActionListSnapshot(false, emptyList(), null, emptyList(), emptyList())
    private var targetCard: HudTargetModeCardModel? = null
    private var anchorLeft = 0f
    private var anchorTopY = 0f
    private var anchorWidth = 212f
    private var anchorMaxHeight = 320f
    private var stageW = 960f
    private var stageH = 640f
    private var systemBarRightX = 0f
    private var systemBarBottomY = 0f

    private var hoveredKeyId: String? = null
    private var hoveredKeyTopY: Float = 0f
    private val flashTimers = LinkedHashMap<String, Float>()
    internal val touchPreview = TouchActionPreviewState()
    private var activePrimaryUnitId: String? = null
    private var activeSelectionToken: Any? = null
    private var lastPopupRect: Rectangle? = null
    private var lastTouchPreviewLayout: TouchPreviewCardLayout? = null
    private var lastTargetCardLayout: TargetModeCardLayout? = null
    private var activeLanguage: UiLanguage = UiLanguage.ZH
    private var compactLayout: Boolean = false
    private var detachedMinimapBottomY: Float? = null
    private var targetCardRightLimitX: Float? = null
    private var activeSafeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO

    // Long-press auto-repeat state for touch preview card `-` / `+` buttons (`UI-P006-004`, Spec §8)
    private enum class PreviewRepeatKind { PLUS, MINUS }
    private var repeatKind: PreviewRepeatKind? = null
    private var repeatPointer: Int = -1
    private var repeatKeyId: String? = null
    private var repeatHoldElapsedSec: Float = 0f
    private var repeatAccumSec: Float = 0f

    private var previewUpgradeExecPressed: Boolean = false
    private var previewUpgradeCancelPressed: Boolean = false
    private var targetTierPressed: Boolean = false
    private var targetRebuildPressed: Boolean = false

    private val drawPrimitives = HudDrawPrimitives()
    private val keyRenderer = HudActionKeyRenderer(
        drawPrimitives = drawPrimitives,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        unitIconProvider = unitIconProvider,
        commandIconProvider = commandIconProvider,
        themeProvider = themeProvider,
    )
    private val scratchStagePt = Vector2()

    internal var layoutRecomputeCountForTest: Long = 0L
        private set

    internal fun resetLayoutRecomputeCountForTest() {
        layoutRecomputeCountForTest = 0L
    }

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
            snapshot.ownerSubtitle?.let { owner ->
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

    private fun resolveTouchPreviewModel(): Triple<HudActionKeyModel, HudActionTooltipModel, TouchPreviewCardLayout>? {
        if (!touchControls || !touchPreview.active || !scrollPane.isVisible) return null
        val keyId = touchPreview.previewActionId ?: return null
        val keyModel = snapshot.exclusiveKeys.firstOrNull { it.id == keyId } ?: return null
        val rawTip = snapshot.resolveTooltip(keyId, allowSlot = false) ?: return null
        val controlKind = keyRenderer.classifyTouchPreviewControl(keyModel)
        val touchFoot = when (controlKind) {
            TouchPreviewControlKind.QUANTITY_STEPPER -> ""
            TouchPreviewControlKind.UPGRADE_ACTION -> ""
            TouchPreviewControlKind.NONE -> if (keyModel.enabled) {
                UiStrings.get("touchPreviewHint", activeLanguage)
            } else {
                sanitizeTouchDisabledFootnote(rawTip.footnote, activeLanguage)
            }
        }
        val tipToDraw = rawTip.copy(footnote = touchFoot)
        val anchorKeyTop = keyActors[keyId]?.let { actor ->
            val bottomPt = actor.localToStageCoordinates(scratchStagePt.set(0f, 0f))
            val topY = bottomPt.y + actor.height
            if (topY > scrollPane.y + 1f && bottomPt.y < scrollPane.y + scrollPane.height - 1f) {
                hoveredKeyTopY = topY
                topY
            } else {
                hoveredKeyTopY
            }
        } ?: hoveredKeyTopY
        val layout = keyRenderer.computeTouchPreviewCardLayout(
            tip = tipToDraw,
            key = keyModel,
            anchorLeft = anchorLeft,
            hoveredKeyTopY = anchorKeyTop,
            stageHeight = stageH,
            touchControls = true,
            detachedMinimapBottomY = detachedMinimapBottomY,
            safeInsets = activeSafeInsets,
        )
        return Triple(keyModel, tipToDraw, layout)
    }

    private fun stopPreviewRepeat() {
        val ptr = repeatPointer
        repeatKind = null
        repeatPointer = -1
        repeatKeyId = null
        repeatHoldElapsedSec = 0f
        repeatAccumSec = 0f
        if (ptr != -1) touchOwnership?.release(ptr)
    }

    private fun firePreviewStepOnce(kind: PreviewRepeatKind): Boolean {
        onSyncBeforeRelease()
        if (!activeGuard()) return false
        val keyId = touchPreview.previewActionId ?: return false
        val key = snapshot.exclusiveKeys.firstOrNull { it.id == keyId } ?: return false
        return if (kind == PreviewRepeatKind.PLUS) {
            if (key.enabled) {
                onExclusiveAction(key, false)
                onSyncBeforeRelease()
                true
            } else {
                triggerFlash(key.id)
                onDisabledFlash(key)
                false
            }
        } else {
            if (key.cancelEnabled) {
                onExclusiveAction(key, true)
                onSyncBeforeRelease()
                true
            } else {
                false
            }
        }
    }

    private fun sanitizeTouchDisabledFootnote(footnote: String, language: UiLanguage): String {
        if (footnote.isBlank()) return ""
        val desktopHints = setOf(
            UiStrings.get("leftTarget", language),
            UiStrings.get("leftUse", language),
            UiStrings.get("leftQueue", language),
            UiStrings.get("placeKey", language),
            UiStrings.get("cancelHint", language),
        )
        return if (footnote in desktopHints) "" else footnote
    }

    internal fun activeTouchPreviewFootnoteForTest(): String? =
        resolveTouchPreviewModel()?.second?.footnote

    private inner class TapControlActor(
        private val onPressedChanged: (Boolean) -> Unit,
        private val onTapConfirmed: () -> Unit,
    ) : Actor() {
        private var capturedPtr = -1
        private var pressedInside = false

        fun cancelPress() {
            val ptr = capturedPtr
            capturedPtr = -1
            pressedInside = false
            onPressedChanged(false)
            if (ptr != -1) touchOwnership?.release(ptr)
        }

        init {
            isVisible = false
            touchable = Touchable.disabled
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (!touchControls || button != Input.Buttons.LEFT || capturedPtr != -1) return false
                    if (touchOwnership != null && !touchOwnership.claim(pointer, TouchPointerOwner.HUD_CONTROL)) return false
                    capturedPtr = pointer
                    pressedInside = true
                    onPressedChanged(true)
                    return true
                }

                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (pointer != capturedPtr) return
                    val inside = x >= -10f && x <= width + 10f && y >= -10f && y <= height + 10f
                    if (inside != pressedInside) {
                        pressedInside = inside
                        onPressedChanged(inside)
                    }
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != capturedPtr || button != Input.Buttons.LEFT) return
                    val fire = pressedInside && !event.isTouchFocusCancel &&
                        x >= -10f && x <= width + 10f && y >= -10f && y <= height + 10f
                    capturedPtr = -1
                    pressedInside = false
                    onPressedChanged(false)
                    touchOwnership?.release(pointer)
                    if (fire) onTapConfirmed()
                }
            })
        }
    }

    private fun makeTapControlActor(
        onPressedChanged: (Boolean) -> Unit,
        onTapConfirmed: () -> Unit,
    ): TapControlActor = TapControlActor(onPressedChanged, onTapConfirmed)

    private fun makeStepperActor(kind: PreviewRepeatKind): Actor = object : Actor() {
        init {
            isVisible = false
            touchable = Touchable.disabled
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (!touchControls || button != Input.Buttons.LEFT || repeatPointer != -1) return false
                    if (!touchPreview.active) return false
                    if (touchOwnership != null && !touchOwnership.claim(pointer, TouchPointerOwner.HUD_CONTROL)) return false
                    val keyId = touchPreview.previewActionId
                    val fired = firePreviewStepOnce(kind)
                    if (fired && keyId != null && touchPreview.previewActionId == keyId) {
                        repeatKind = kind
                        repeatPointer = pointer
                        repeatKeyId = keyId
                        repeatHoldElapsedSec = 0f
                        repeatAccumSec = 0f
                    } else {
                        touchOwnership?.release(pointer)
                    }
                    return true
                }

                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (pointer != repeatPointer) return
                    if (x < -10f || x > width + 10f || y < -10f || y > height + 10f) {
                        stopPreviewRepeat()
                    }
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != repeatPointer) return
                    stopPreviewRepeat()
                }
            })
        }
    }

    private val previewBlockerActor = Actor().apply {
        isVisible = false
        touchable = Touchable.disabled
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean = true
        })
    }

    private val previewMinusActor = makeStepperActor(PreviewRepeatKind.MINUS)
    private val previewPlusActor = makeStepperActor(PreviewRepeatKind.PLUS)

    private val previewUpgradeExecActor = makeTapControlActor(
        onPressedChanged = { previewUpgradeExecPressed = it },
        onTapConfirmed = {
            onSyncBeforeRelease()
            if (!activeGuard()) return@makeTapControlActor
            val key = touchPreview.previewActionId?.let { id -> snapshot.exclusiveKeys.firstOrNull { it.id == id } }
                ?: return@makeTapControlActor
            if (key.enabled) {
                onExclusiveAction(key, false)
            } else {
                triggerFlash(key.id)
                onDisabledFlash(key)
            }
        },
    )

    private val previewUpgradeCancelActor = makeTapControlActor(
        onPressedChanged = { previewUpgradeCancelPressed = it },
        onTapConfirmed = {
            onSyncBeforeRelease()
            if (!activeGuard()) return@makeTapControlActor
            val key = touchPreview.previewActionId?.let { id -> snapshot.exclusiveKeys.firstOrNull { it.id == id } }
                ?: return@makeTapControlActor
            if (key.cancelEnabled) {
                onExclusiveAction(key, true)
            }
        },
    )

    private val targetCardBlockerActor = Actor().apply {
        isVisible = false
        touchable = Touchable.disabled
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean = true
        })
    }

    private val targetTierToggleActor = makeTapControlActor(
        onPressedChanged = { targetTierPressed = it },
        onTapConfirmed = {
            if (!activeGuard()) return@makeTapControlActor
            onToggleBlueprintTier()
        },
    )

    private val targetRebuildViewportActor = makeTapControlActor(
        onPressedChanged = { targetRebuildPressed = it },
        onTapConfirmed = {
            if (!activeGuard()) return@makeTapControlActor
            if (targetCard?.rebuildViewportEnabled == true) {
                onRebuildViewportRuins()
            }
        },
    )

    private fun placeControlActor(actor: Actor, rect: Rectangle?) {
        if (rect != null && rect.width > 0f && rect.height > 0f) {
            actor.setBounds(rect.x, rect.y, rect.width, rect.height)
            actor.isVisible = true
            actor.touchable = Touchable.enabled
        } else {
            if (actor is TapControlActor) actor.cancelPress()
            actor.setBounds(0f, 0f, 0f, 0f)
            actor.isVisible = false
            actor.touchable = Touchable.disabled
        }
    }

    private fun syncFloatingInteractiveBounds() {
        val card = targetCard
        if (card != null && touchControls && card.hasInteractiveTouchRow) {
            val layout = keyRenderer.computeTargetModeCardLayout(
                card, stageW, stageH, systemBarRightX, systemBarBottomY,
                safeInsets = activeSafeInsets,
                battlefieldRightX = targetCardRightLimitX,
            )
            lastTargetCardLayout = layout
            placeControlActor(targetCardBlockerActor, layout.cardRect)
            placeControlActor(targetTierToggleActor, layout.tierToggleRect)
            placeControlActor(targetRebuildViewportActor, layout.rebuildViewportRect)
        } else {
            lastTargetCardLayout = if (card != null) {
                keyRenderer.computeTargetModeCardLayout(
                    card, stageW, stageH, systemBarRightX, systemBarBottomY,
                    safeInsets = activeSafeInsets,
                    battlefieldRightX = targetCardRightLimitX,
                )
            } else null
            placeControlActor(targetCardBlockerActor, null)
            placeControlActor(targetTierToggleActor, null)
            placeControlActor(targetRebuildViewportActor, null)
            targetTierPressed = false
            targetRebuildPressed = false
        }

        val resolvedPreview = resolveTouchPreviewModel()
        if (resolvedPreview != null) {
            val (_, _, layout) = resolvedPreview
            lastTouchPreviewLayout = layout
            lastPopupRect = layout.cardRect
            placeControlActor(previewBlockerActor, layout.cardRect)
            placeControlActor(previewMinusActor, layout.minusRect)
            placeControlActor(previewPlusActor, layout.plusRect)
            placeControlActor(previewUpgradeExecActor, layout.execUpgradeRect)
            placeControlActor(previewUpgradeCancelActor, layout.cancelUpgradeRect)
        } else {
            lastTouchPreviewLayout = null
            if (touchControls) lastPopupRect = null
            placeControlActor(previewBlockerActor, null)
            placeControlActor(previewMinusActor, null)
            placeControlActor(previewPlusActor, null)
            placeControlActor(previewUpgradeExecActor, null)
            placeControlActor(previewUpgradeCancelActor, null)
            previewUpgradeExecPressed = false
            previewUpgradeCancelPressed = false
            if (repeatKind != null) stopPreviewRepeat()
        }
    }

    private val floatingVisualActor = object : Actor() {
        init {
            touchable = Touchable.disabled
        }
        override fun draw(batch: Batch, parentAlpha: Float) {
            val white = skin.getRegion("white")
            val orig = batch.packedColor
            targetCard?.let { card ->
                keyRenderer.drawTargetModeCard(
                    batch = batch,
                    white = white,
                    card = card,
                    stageWidth = stageW,
                    stageHeight = stageH,
                    systemBarRightX = systemBarRightX,
                    systemBarBottomY = systemBarBottomY,
                    alpha = parentAlpha,
                    visualState = TargetModeCardVisualState(
                        tierPressed = targetTierPressed,
                        rebuildViewportPressed = targetRebuildPressed,
                    ),
                    safeInsets = activeSafeInsets,
                    battlefieldRightX = targetCardRightLimitX,
                )
            }
            if (touchControls) {
                val resolved = resolveTouchPreviewModel()
                if (resolved != null) {
                    val (keyModel, tipToDraw, layout) = resolved
                    lastTouchPreviewLayout = layout
                    lastPopupRect = layout.cardRect
                    val visual = TouchPreviewCardVisualState(
                        layout = layout,
                        queueCount = keyModel.queueBadgeCount,
                        canDecrement = keyModel.cancelEnabled,
                        canIncrement = keyModel.enabled,
                        canExecUpgrade = keyModel.enabled,
                        canCancelUpgrade = keyModel.cancelEnabled,
                        minusPressed = repeatKind == PreviewRepeatKind.MINUS,
                        plusPressed = repeatKind == PreviewRepeatKind.PLUS,
                        execUpgradePressed = previewUpgradeExecPressed,
                        cancelUpgradePressed = previewUpgradeCancelPressed,
                    )
                    keyRenderer.drawHoverTooltip(
                        batch = batch,
                        white = white,
                        tip = tipToDraw,
                        anchorLeft = anchorLeft,
                        hoveredKeyTopY = hoveredKeyTopY,
                        stageHeight = stageH,
                        touchControls = true,
                        activeLanguage = activeLanguage,
                        alpha = parentAlpha,
                        touchControlVisual = visual,
                    )
                } else {
                    lastPopupRect = null
                }
            } else {
                lastPopupRect = null
                val activeTipKeyId = hoveredKeyId
                if (activeTipKeyId != null && scrollPane.isVisible) {
                    val slotNum = if (activeTipKeyId.startsWith("select-slot:")) {
                        activeTipKeyId.removePrefix("select-slot:").toIntOrNull()
                    } else null
                    val actor: Actor? = if (slotNum != null) slotActors[slotNum] else keyActors[activeTipKeyId]
                    if (actor != null) {
                        val bottomPt = actor.localToStageCoordinates(scratchStagePt.set(0f, 0f))
                        val topY = bottomPt.y + actor.height
                        val visibleInScroll = topY > scrollPane.y + 1f && bottomPt.y < scrollPane.y + scrollPane.height - 1f
                        if (visibleInScroll) {
                            hoveredKeyTopY = topY
                            val rawTip = snapshot.resolveTooltip(activeTipKeyId, allowSlot = true)
                            if (rawTip != null) {
                                lastPopupRect = keyRenderer.drawHoverTooltip(
                                    batch, white, rawTip, anchorLeft, hoveredKeyTopY, stageH, false, activeLanguage, parentAlpha,
                                    detachedMinimapBottomY = detachedMinimapBottomY,
                                    safeInsets = activeSafeInsets,
                                )
                            }
                        }
                    }
                }
            }
            batch.packedColor = orig
        }
    }

    private val floatingOverlay = Group().apply {
        isTransform = false
        touchable = Touchable.childrenOnly
        addActor(targetCardBlockerActor)
        addActor(previewBlockerActor)
        addActor(floatingVisualActor)
        addActor(targetTierToggleActor)
        addActor(targetRebuildViewportActor)
        addActor(previewMinusActor)
        addActor(previewPlusActor)
        addActor(previewUpgradeExecActor)
        addActor(previewUpgradeCancelActor)
        this@HudActionPanel.stage.addActor(this)
    }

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
        val activeRepeat = repeatKind
        if (activeRepeat != null) {
            if (!touchControls || !activeGuard() || !touchPreview.active || touchPreview.previewActionId != repeatKeyId) {
                stopPreviewRepeat()
                return
            }
            val prevElapsed = repeatHoldElapsedSec
            val nextElapsed = prevElapsed + deltaSeconds
            repeatHoldElapsedSec = nextElapsed
            if (nextElapsed >= REPEAT_INITIAL_DELAY_SEC) {
                val advance = if (prevElapsed < REPEAT_INITIAL_DELAY_SEC) {
                    nextElapsed - REPEAT_INITIAL_DELAY_SEC
                } else {
                    deltaSeconds
                }
                repeatAccumSec += advance
                var safetyCap = 0
                while (repeatKind == activeRepeat && safetyCap < 8) {
                    val interval = if (repeatHoldElapsedSec >= REPEAT_FAST_THRESHOLD_SEC) {
                        REPEAT_FAST_INTERVAL_SEC
                    } else {
                        REPEAT_SLOW_INTERVAL_SEC
                    }
                    if (repeatAccumSec + 1e-6f < interval) break
                    repeatAccumSec -= interval
                    safetyCap++
                    if (!firePreviewStepOnce(activeRepeat)) {
                        stopPreviewRepeat()
                        break
                    }
                }
            }
        }
    }

    fun scrollTarget(hit: Actor?): Actor? =
        scrollPane.takeIf { it.isVisible && hit?.isDescendantOf(it) == true }

    internal val commonActor: Actor get() = commonGroup
    internal val scrollActor: Actor get() = scrollPane
    internal val floatingActor: Actor get() = floatingOverlay

    fun toFront(onToFront: (Actor) -> Unit = { it.toFront() }) {
        if (commonGroup.isVisible) onToFront(commonGroup)
        if (scrollPane.isVisible) onToFront(scrollPane)
        onToFront(floatingOverlay)
    }

    fun clearTouchPreview() {
        stopPreviewRepeat()
        touchPreview.clear()
        syncFloatingInteractiveBounds()
    }

    fun cancelActivePresses(clearPreview: Boolean = true) {
        stopPreviewRepeat()
        previewUpgradeExecActor.cancelPress()
        previewUpgradeCancelActor.cancelPress()
        targetTierToggleActor.cancelPress()
        targetRebuildViewportActor.cancelPress()
        previewUpgradeExecPressed = false
        previewUpgradeCancelPressed = false
        targetTierPressed = false
        targetRebuildPressed = false
        for (btn in commonButtons) btn.cancelPress()
        for (slot in slotActors.values) slot.cancelPress()
        for (actor in keyActors.values) actor.cancelPress()
        if (clearPreview) touchPreview.clear()
        syncFloatingInteractiveBounds()
    }

    internal fun exclusiveKeyActorForTest(actionId: String): Actor? = keyActors[actionId]
    internal fun isKeyPressedForTest(actionId: String): Boolean = keyActors[actionId]?.pressed == true
    internal fun slotActorForTest(slotNumber: Int): Actor? = slotActors[slotNumber]
    internal fun commonCommandActorForTest(commandId: String): Actor? =
        commonButtons.firstOrNull { it.isVisible && it.model?.id == commandId }
    internal fun previewMinusActorForTest(): Actor = previewMinusActor
    internal fun previewPlusActorForTest(): Actor = previewPlusActor
    internal fun previewUpgradeExecActorForTest(): Actor = previewUpgradeExecActor
    internal fun previewUpgradeCancelActorForTest(): Actor = previewUpgradeCancelActor
    internal fun targetTierToggleActorForTest(): Actor = targetTierToggleActor
    internal fun targetRebuildViewportActorForTest(): Actor = targetRebuildViewportActor
    internal fun isPreviewRepeatActiveForTest(): Boolean = repeatKind != null
    internal fun commonButtonBoundsForTest(): List<Pair<String, Rectangle>> =
        commonButtons.mapNotNull { btn ->
            val m = btn.model ?: return@mapNotNull null
            if (!btn.isVisible) return@mapNotNull null
            m.id to Rectangle(btn.x, btn.y, btn.width, btn.height)
        }

    val hasTouchPreview: Boolean get() = touchControls && touchPreview.active

    fun isPointInTouchPreviewCard(stageX: Float, stageY: Float): Boolean =
        touchControls && touchPreview.active && lastPopupRect?.contains(stageX, stageY) == true

    fun isPointInTargetModeCard(stageX: Float, stageY: Float): Boolean =
        touchControls && targetCard?.hasInteractiveTouchRow == true && lastTargetCardLayout?.cardRect?.contains(stageX, stageY) == true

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
        if (touchControls) syncFloatingInteractiveBounds()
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
        targetCard = targetModeCard
        if (actionSnapshot == null || actionSnapshot.isEmpty) {
            snapshot = HudActionListSnapshot(false, emptyList(), null, emptyList(), emptyList())
            stopPreviewRepeat()
            touchPreview.clear()
            syncFloatingInteractiveBounds()
            return
        }
        if (!touchControls || targetModeCard != null) {
            touchPreview.clear()
        } else if (touchPreview.active) {
            val idSet = HashSet<String>(actionSnapshot.exclusiveKeys.size * 2)
            for (k in actionSnapshot.exclusiveKeys) idSet.add(k.id)
            touchPreview.reconcile(primaryUnitId, idSet)
        }
        snapshot = actionSnapshot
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
        syncFloatingInteractiveBounds()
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
        targetCard = targetModeCard
        floatingOverlay.setBounds(0f, 0f, stageW, stageH)
        floatingVisualActor.setBounds(0f, 0f, stageW, stageH)

        if (actionSnapshot == null || actionSnapshot.isEmpty) {
            snapshot = HudActionListSnapshot(false, emptyList(), null, emptyList(), emptyList())
            commonGroup.isVisible = false
            scrollPane.isVisible = false
            if (stage.scrollFocus === scrollPane) stage.scrollFocus = null
            hoveredKeyId = null
            totalUsedHeight = 0f
            syncFloatingInteractiveBounds()
            return
        }

        val prevIds = snapshot.exclusiveKeys.map { it.id }
        val nextIds = actionSnapshot.exclusiveKeys.map { it.id }
        val prevSlotNums = snapshot.attachmentSlots.map { it.slotNumber }
        val nextSlotNums = actionSnapshot.attachmentSlots.map { it.slotNumber }
        val structureChanged = prevIds != nextIds || prevSlotNums != nextSlotNums
        snapshot = actionSnapshot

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
        syncFloatingInteractiveBounds()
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
            for (slot in snapshot.attachmentSlots) {
                val actor = slotActors[slot.slotNumber] ?: continue
                actor.localToStageCoordinates(pt.setZero())
                if (pt.y < scrollPane.y - 1f || pt.y + actor.height > scrollPane.y + scrollPane.height + 1f) continue
                result += DrawnAction("select-slot:${slot.slotNumber}", actor, slot.title, enabled = true)
                result += DrawnAction("unit-action:selectSlot${slot.slotNumber}", actor, slot.title, enabled = true)
            }
            for (key in snapshot.exclusiveKeys) {
                val actor = keyActors[key.id] ?: continue
                actor.localToStageCoordinates(pt.setZero())
                if (pt.y < scrollPane.y - 1f || pt.y + actor.height > scrollPane.y + scrollPane.height + 1f) continue
                result += DrawnAction(key.id, actor, key.title, enabled = key.enabled)
                key.cancelId?.let { cid ->
                    result += DrawnAction(cid, actor, key.title, button = "right", enabled = key.cancelEnabled)
                }
            }
        }
        if (touchControls) {
            if (targetTierToggleActor.isVisible && targetTierToggleActor.touchable == Touchable.enabled) {
                result += DrawnAction("touch-card-toggle-tier", targetTierToggleActor, targetCard?.blueprintTierActionLabel.orEmpty(), enabled = true)
            }
            if (targetRebuildViewportActor.isVisible && targetRebuildViewportActor.touchable == Touchable.enabled) {
                result += DrawnAction(
                    "touch-card-rebuild-viewport",
                    targetRebuildViewportActor,
                    targetCard?.rebuildViewportLabel.orEmpty(),
                    enabled = targetCard?.rebuildViewportEnabled == true,
                )
            }
            val previewKey = touchPreview.previewActionId?.let { id -> snapshot.exclusiveKeys.firstOrNull { it.id == id } }
            if (previewMinusActor.isVisible && previewMinusActor.touchable == Touchable.enabled) {
                result += DrawnAction("touch-preview-minus", previewMinusActor, "-", enabled = previewKey?.cancelEnabled == true)
            }
            if (previewPlusActor.isVisible && previewPlusActor.touchable == Touchable.enabled) {
                result += DrawnAction("touch-preview-plus", previewPlusActor, "+", enabled = previewKey?.enabled == true)
            }
            if (previewUpgradeExecActor.isVisible && previewUpgradeExecActor.touchable == Touchable.enabled) {
                result += DrawnAction("touch-preview-upgrade-exec", previewUpgradeExecActor, UiStrings.get("touch.preview.execUpgrade", activeLanguage), enabled = previewKey?.enabled == true)
            }
            if (previewUpgradeCancelActor.isVisible && previewUpgradeCancelActor.touchable == Touchable.enabled) {
                result += DrawnAction("touch-preview-upgrade-cancel", previewUpgradeCancelActor, UiStrings.get("touch.preview.cancelUpgrade", activeLanguage), enabled = previewKey?.cancelEnabled == true)
            }
        }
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
