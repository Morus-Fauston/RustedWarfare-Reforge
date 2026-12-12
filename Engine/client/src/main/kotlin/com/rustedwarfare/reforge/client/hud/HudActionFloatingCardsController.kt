package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*

/**
 * Floating touch-preview card, target-mode action card, long-press stepper repeat, and desktop
 * hover tooltip overlay controller extracted from [HudActionPanel].
 */
internal class HudActionFloatingCardsController(
    private val panel: HudActionPanel,
) {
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

    internal var lastPopupRect: Rectangle? = null
        private set
    internal var lastTouchPreviewLayout: TouchPreviewCardLayout? = null
        private set
    internal var lastTargetCardLayout: TargetModeCardLayout? = null
        private set

    internal fun isPreviewRepeatActive(): Boolean = repeatKind != null

    internal fun activeTouchPreviewFootnote(): String? =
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
            if (ptr != -1) panel.touchOwnership?.release(ptr)
        }

        init {
            isVisible = false
            touchable = Touchable.disabled
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (!panel.isTouchControls || button != Input.Buttons.LEFT || capturedPtr != -1) return false
                    if (panel.touchOwnership != null && !panel.touchOwnership.claim(pointer, TouchPointerOwner.HUD_CONTROL)) return false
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
                    panel.touchOwnership?.release(pointer)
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
                    if (!panel.isTouchControls || button != Input.Buttons.LEFT || repeatPointer != -1) return false
                    if (!panel.touchPreview.active) return false
                    if (panel.touchOwnership != null && !panel.touchOwnership.claim(pointer, TouchPointerOwner.HUD_CONTROL)) return false
                    val keyId = panel.touchPreview.previewActionId
                    val fired = firePreviewStepOnce(kind)
                    if (fired && keyId != null && panel.touchPreview.previewActionId == keyId) {
                        repeatKind = kind
                        repeatPointer = pointer
                        repeatKeyId = keyId
                        repeatHoldElapsedSec = 0f
                        repeatAccumSec = 0f
                    } else {
                        panel.touchOwnership?.release(pointer)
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

    internal val previewMinusActor: Actor = makeStepperActor(PreviewRepeatKind.MINUS)
    internal val previewPlusActor: Actor = makeStepperActor(PreviewRepeatKind.PLUS)

    internal val previewUpgradeExecActor: Actor = makeTapControlActor(
        onPressedChanged = { previewUpgradeExecPressed = it },
        onTapConfirmed = {
            panel.notifySyncBeforeRelease()
            if (!panel.isActiveGuardOpen()) return@makeTapControlActor
            val key = panel.touchPreview.previewActionId?.let { id -> panel.currentSnapshot.exclusiveKeys.firstOrNull { it.id == id } }
                ?: return@makeTapControlActor
            if (key.enabled) {
                panel.dispatchExclusiveAction(key, false)
            } else {
                panel.triggerFlash(key.id)
                panel.dispatchDisabledFlash(key)
            }
        },
    )

    internal val previewUpgradeCancelActor: Actor = makeTapControlActor(
        onPressedChanged = { previewUpgradeCancelPressed = it },
        onTapConfirmed = {
            panel.notifySyncBeforeRelease()
            if (!panel.isActiveGuardOpen()) return@makeTapControlActor
            val key = panel.touchPreview.previewActionId?.let { id -> panel.currentSnapshot.exclusiveKeys.firstOrNull { it.id == id } }
                ?: return@makeTapControlActor
            if (key.cancelEnabled) {
                panel.dispatchExclusiveAction(key, true)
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

    internal val targetTierToggleActor: Actor = makeTapControlActor(
        onPressedChanged = { targetTierPressed = it },
        onTapConfirmed = {
            if (!panel.isActiveGuardOpen()) return@makeTapControlActor
            panel.dispatchToggleBlueprintTier()
        },
    )

    internal val targetRebuildViewportActor: Actor = makeTapControlActor(
        onPressedChanged = { targetRebuildPressed = it },
        onTapConfirmed = {
            if (!panel.isActiveGuardOpen()) return@makeTapControlActor
            if (panel.currentTargetCard?.rebuildViewportEnabled == true) {
                panel.dispatchRebuildViewportRuins()
            }
        },
    )

    internal val floatingVisualActor: Actor = object : Actor() {
        init {
            touchable = Touchable.disabled
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            val white = panel.panelSkin.getRegion("white")
            val orig = batch.packedColor
            panel.currentTargetCard?.let { card ->
                panel.keyRenderer.drawTargetModeCard(
                    batch = batch,
                    white = white,
                    card = card,
                    stageWidth = panel.stageW,
                    stageHeight = panel.stageH,
                    systemBarRightX = panel.systemBarRightX,
                    systemBarBottomY = panel.systemBarBottomY,
                    alpha = parentAlpha,
                    visualState = TargetModeCardVisualState(
                        tierPressed = targetTierPressed,
                        rebuildViewportPressed = targetRebuildPressed,
                    ),
                    safeInsets = panel.activeSafeInsets,
                    battlefieldRightX = panel.targetCardRightLimitX,
                )
            }
            if (panel.isTouchControls) {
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
                    panel.keyRenderer.drawHoverTooltip(
                        batch = batch,
                        white = white,
                        tip = tipToDraw,
                        anchorLeft = panel.anchorLeft,
                        hoveredKeyTopY = panel.hoveredKeyTopY,
                        stageHeight = panel.stageH,
                        touchControls = true,
                        activeLanguage = panel.activeLanguage,
                        alpha = parentAlpha,
                        touchControlVisual = visual,
                    )
                } else {
                    lastPopupRect = null
                }
            } else {
                lastPopupRect = null
                val activeTipKeyId = panel.hoveredKeyId
                if (activeTipKeyId != null && panel.scrollActor.isVisible) {
                    val slotNum = if (activeTipKeyId.startsWith("select-slot:")) {
                        activeTipKeyId.removePrefix("select-slot:").toIntOrNull()
                    } else null
                    val actor: Actor? = if (slotNum != null) panel.slotActorByNum(slotNum) else panel.keyActorById(activeTipKeyId)
                    if (actor != null) {
                        val bottomPt = actor.localToStageCoordinates(panel.scratchStagePt.set(0f, 0f))
                        val topY = bottomPt.y + actor.height
                        val scrollActor = panel.scrollActor
                        val visibleInScroll = topY > scrollActor.y + 1f && bottomPt.y < scrollActor.y + scrollActor.height - 1f
                        if (visibleInScroll) {
                            panel.hoveredKeyTopY = topY
                            val rawTip = panel.currentSnapshot.resolveTooltip(activeTipKeyId, allowSlot = true)
                            if (rawTip != null) {
                                lastPopupRect = panel.keyRenderer.drawHoverTooltip(
                                    batch, white, rawTip, panel.anchorLeft, panel.hoveredKeyTopY, panel.stageH, false,
                                    panel.activeLanguage, parentAlpha,
                                    detachedMinimapBottomY = panel.detachedMinimapBottomY,
                                    safeInsets = panel.activeSafeInsets,
                                )
                            }
                        }
                    }
                }
            }
            batch.packedColor = orig
        }
    }

    internal val floatingOverlay: Group = Group().apply {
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
        panel.panelStage.addActor(this)
    }

    internal fun stopPreviewRepeat() {
        val ptr = repeatPointer
        repeatKind = null
        repeatPointer = -1
        repeatKeyId = null
        repeatHoldElapsedSec = 0f
        repeatAccumSec = 0f
        if (ptr != -1) panel.touchOwnership?.release(ptr)
    }

    internal fun cancelPresses() {
        stopPreviewRepeat()
        (previewUpgradeExecActor as TapControlActor).cancelPress()
        (previewUpgradeCancelActor as TapControlActor).cancelPress()
        (targetTierToggleActor as TapControlActor).cancelPress()
        (targetRebuildViewportActor as TapControlActor).cancelPress()
        previewUpgradeExecPressed = false
        previewUpgradeCancelPressed = false
        targetTierPressed = false
        targetRebuildPressed = false
    }

    internal fun tickRepeat(deltaSeconds: Float) {
        val activeRepeat = repeatKind ?: return
        if (!panel.isTouchControls || !panel.isActiveGuardOpen() ||
            !panel.touchPreview.active || panel.touchPreview.previewActionId != repeatKeyId
        ) {
            stopPreviewRepeat()
            return
        }
        val prevElapsed = repeatHoldElapsedSec
        val nextElapsed = prevElapsed + deltaSeconds
        repeatHoldElapsedSec = nextElapsed
        if (nextElapsed >= HudActionPanel.REPEAT_INITIAL_DELAY_SEC) {
            val advance = if (prevElapsed < HudActionPanel.REPEAT_INITIAL_DELAY_SEC) {
                nextElapsed - HudActionPanel.REPEAT_INITIAL_DELAY_SEC
            } else {
                deltaSeconds
            }
            repeatAccumSec += advance
            var safetyCap = 0
            while (repeatKind == activeRepeat && safetyCap < 8) {
                val interval = if (repeatHoldElapsedSec >= HudActionPanel.REPEAT_FAST_THRESHOLD_SEC) {
                    HudActionPanel.REPEAT_FAST_INTERVAL_SEC
                } else {
                    HudActionPanel.REPEAT_SLOW_INTERVAL_SEC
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

    internal fun syncInteractiveBounds() {
        val card = panel.currentTargetCard
        if (card != null && panel.isTouchControls && card.hasInteractiveTouchRow) {
            val layout = panel.keyRenderer.computeTargetModeCardLayout(
                card, panel.stageW, panel.stageH, panel.systemBarRightX, panel.systemBarBottomY,
                safeInsets = panel.activeSafeInsets,
                battlefieldRightX = panel.targetCardRightLimitX,
            )
            lastTargetCardLayout = layout
            placeControlActor(targetCardBlockerActor, layout.cardRect)
            placeControlActor(targetTierToggleActor, layout.tierToggleRect)
            placeControlActor(targetRebuildViewportActor, layout.rebuildViewportRect)
        } else {
            lastTargetCardLayout = if (card != null) {
                panel.keyRenderer.computeTargetModeCardLayout(
                    card, panel.stageW, panel.stageH, panel.systemBarRightX, panel.systemBarBottomY,
                    safeInsets = panel.activeSafeInsets,
                    battlefieldRightX = panel.targetCardRightLimitX,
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
            if (panel.isTouchControls) lastPopupRect = null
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

    internal fun collectTouchCardDrawnActions(result: MutableList<DrawnAction>) {
        if (!panel.isTouchControls) return
        val targetCard = panel.currentTargetCard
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
        val previewKey = panel.touchPreview.previewActionId?.let { id -> panel.currentSnapshot.exclusiveKeys.firstOrNull { it.id == id } }
        if (previewMinusActor.isVisible && previewMinusActor.touchable == Touchable.enabled) {
            result += DrawnAction("touch-preview-minus", previewMinusActor, "-", enabled = previewKey?.cancelEnabled == true)
        }
        if (previewPlusActor.isVisible && previewPlusActor.touchable == Touchable.enabled) {
            result += DrawnAction("touch-preview-plus", previewPlusActor, "+", enabled = previewKey?.enabled == true)
        }
        if (previewUpgradeExecActor.isVisible && previewUpgradeExecActor.touchable == Touchable.enabled) {
            result += DrawnAction(
                "touch-preview-upgrade-exec",
                previewUpgradeExecActor,
                UiStrings.get("touch.preview.execUpgrade", panel.activeLanguage),
                enabled = previewKey?.enabled == true,
            )
        }
        if (previewUpgradeCancelActor.isVisible && previewUpgradeCancelActor.touchable == Touchable.enabled) {
            result += DrawnAction(
                "touch-preview-upgrade-cancel",
                previewUpgradeCancelActor,
                UiStrings.get("touch.preview.cancelUpgrade", panel.activeLanguage),
                enabled = previewKey?.cancelEnabled == true,
            )
        }
    }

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

    private fun resolveTouchPreviewModel(): Triple<HudActionKeyModel, HudActionTooltipModel, TouchPreviewCardLayout>? {
        if (!panel.isTouchControls || !panel.touchPreview.active || !panel.scrollActor.isVisible) return null
        val keyId = panel.touchPreview.previewActionId ?: return null
        val keyModel = panel.currentSnapshot.exclusiveKeys.firstOrNull { it.id == keyId } ?: return null
        val rawTip = panel.currentSnapshot.resolveTooltip(keyId, allowSlot = false) ?: return null
        val controlKind = panel.keyRenderer.classifyTouchPreviewControl(keyModel)
        val touchFoot = when (controlKind) {
            TouchPreviewControlKind.QUANTITY_STEPPER -> ""
            TouchPreviewControlKind.UPGRADE_ACTION -> ""
            TouchPreviewControlKind.NONE -> if (keyModel.enabled) {
                UiStrings.get("touchPreviewHint", panel.activeLanguage)
            } else {
                sanitizeTouchDisabledFootnote(rawTip.footnote, panel.activeLanguage)
            }
        }
        val tipToDraw = rawTip.copy(footnote = touchFoot)
        val scrollActor = panel.scrollActor
        val anchorKeyTop = panel.keyActorById(keyId)?.let { actor ->
            val bottomPt = actor.localToStageCoordinates(panel.scratchStagePt.set(0f, 0f))
            val topY = bottomPt.y + actor.height
            if (topY > scrollActor.y + 1f && bottomPt.y < scrollActor.y + scrollActor.height - 1f) {
                panel.hoveredKeyTopY = topY
                topY
            } else {
                panel.hoveredKeyTopY
            }
        } ?: panel.hoveredKeyTopY
        val layout = panel.keyRenderer.computeTouchPreviewCardLayout(
            tip = tipToDraw,
            key = keyModel,
            anchorLeft = panel.anchorLeft,
            hoveredKeyTopY = anchorKeyTop,
            stageHeight = panel.stageH,
            touchControls = true,
            detachedMinimapBottomY = panel.detachedMinimapBottomY,
            safeInsets = panel.activeSafeInsets,
        )
        return Triple(keyModel, tipToDraw, layout)
    }

    private fun firePreviewStepOnce(kind: PreviewRepeatKind): Boolean {
        panel.notifySyncBeforeRelease()
        if (!panel.isActiveGuardOpen()) return false
        val keyId = panel.touchPreview.previewActionId ?: return false
        val key = panel.currentSnapshot.exclusiveKeys.firstOrNull { it.id == keyId } ?: return false
        return if (kind == PreviewRepeatKind.PLUS) {
            if (key.enabled) {
                panel.dispatchExclusiveAction(key, false)
                panel.notifySyncBeforeRelease()
                true
            } else {
                panel.triggerFlash(key.id)
                panel.dispatchDisabledFlash(key)
                false
            }
        } else {
            if (key.cancelEnabled) {
                panel.dispatchExclusiveAction(key, true)
                panel.notifySyncBeforeRelease()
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
}
