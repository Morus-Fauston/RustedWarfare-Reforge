package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*

/**
 * Scene2D overlay for the left-mid touch-only controls (`ADR-023` §4.2, §6.1, §6.2 / `UI-P006-002`):
 * - Classic preset vertical zoom slider (`8 ref` visual track inside a `44 ref` invisible hit band).
 * - Contextual `队列` (`48×44 ref`) auto-resetting queue modifier capsule (shown only when controllable units are selected).
 * - On-demand `框选` (`48×44 ref`) auto-rebounding box-select capsule (shown only in `MODERN` + single-finger `PAN` idle).
 *
 * Strictly 100% hidden and non-touchable whenever `effectiveTouchControls == false` (desktop / external mouse & keyboard).
 */
internal class TouchHudLeftControls(
    private val skin: Skin,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val themeProvider: UiThemeProvider,
    private val touchOwnership: TouchPointerOwnership,
    private val gesturesProvider: () -> TouchBattlefieldGestureController,
    private val projectionProvider: () -> MapProjection?,
    private val cameraTakeover: (String) -> Unit,
    private val onStateMutated: () -> Unit,
    private val smoothZoomEnabled: Boolean = true,
) : Group() {
    private val colors: UiThemeColors get() = themeProvider.currentTheme().colors
    private val drawPrimitives = HudDrawPrimitives()

    private var activeLanguage: UiLanguage = UiLanguage.ZH
    private var showSlider: Boolean = false
    private var showQueueCapsule: Boolean = false
    private var showBoxCapsule: Boolean = false
    private var sliderPointer: Int = -1

    internal val sliderRect = Rectangle()
    internal val queueRect = Rectangle()
    internal val boxRect = Rectangle()

    private val sliderActor = Actor().apply {
        touchable = Touchable.disabled
        isVisible = false
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (!showSlider || button != Input.Buttons.LEFT || sliderPointer != -1) return false
                if (!touchOwnership.claim(pointer, TouchPointerOwner.ZOOM_SLIDER)) return false
                sliderPointer = pointer
                applySliderY(y)
                onStateMutated()
                return true
            }

            override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                if (pointer == sliderPointer) {
                    applySliderY(y)
                    onStateMutated()
                }
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (pointer != sliderPointer) return
                sliderPointer = -1
                touchOwnership.release(pointer)
                onStateMutated()
            }
        })
    }

    private val queueActor = Actor().apply {
        touchable = Touchable.disabled
        isVisible = false
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (!showQueueCapsule || button != Input.Buttons.LEFT) return false
                val ok = gesturesProvider().onQueueCapsuleDown(pointer)
                if (ok) onStateMutated()
                return ok
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                val inside = x in 0f..width && y in 0f..height
                gesturesProvider().onQueueCapsuleUp(pointer, inside = inside, cancelled = event.isTouchFocusCancel)
                onStateMutated()
            }
        })
    }

    private val boxActor = Actor().apply {
        touchable = Touchable.disabled
        isVisible = false
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (!showBoxCapsule || button != Input.Buttons.LEFT) return false
                val ok = gesturesProvider().onBoxCapsuleDown(pointer)
                if (ok) onStateMutated()
                return ok
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                val inside = x in 0f..width && y in 0f..height
                gesturesProvider().onBoxCapsuleUp(pointer, inside = inside, cancelled = event.isTouchFocusCancel)
                onStateMutated()
            }
        })
    }

    init {
        isTransform = false
        touchable = Touchable.childrenOnly
        isVisible = false
        addActor(sliderActor)
        addActor(boxActor)
        addActor(queueActor)
    }

    private fun bodyFont(): BitmapFont = fontsProvider()?.body ?: fallbackFontProvider()
    private fun smallFont(): BitmapFont = fontsProvider()?.small ?: fallbackFontProvider()

    private fun applySliderY(localY: Float) {
        val map = projectionProvider() ?: return
        val usable = (sliderActor.height - SLIDER_PAD_V * 2f).coerceAtLeast(1f)
        val frac = ((localY - SLIDER_PAD_V) / usable).coerceIn(0f, 1f)
        val targetZoom = map.zoomFromSliderFraction(frac)
        cameraTakeover("touch-zoom-slider")
        if (smoothZoomEnabled && Gdx.graphics != null) {
            map.requestSmoothZoomAbsolute(targetZoom)
        } else {
            val center = map.mainBattlefieldCenterUi
            map.setZoomPreservingAnchor(targetZoom, center.x, center.y, keepCenter = true)
        }
    }

    fun update(
        visible: Boolean,
        touchControls: Boolean,
        stageWidth: Float,
        stageHeight: Float,
        sysBarBottomY: Float,
        debugBottomY: Float?,
        joystickActive: Boolean,
        groupBarVisible: Boolean,
        hasControllableSelection: Boolean,
        hasActiveTargetState: Boolean,
        settings: UserSettings,
        language: UiLanguage,
        capsulesBottomY: Float? = null,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
    ) {
        activeLanguage = language
        setBounds(0f, 0f, stageWidth.coerceAtLeast(1f), stageHeight.coerceAtLeast(1f))
        if (!visible || !touchControls) {
            hideAll()
            return
        }
        val gestures = gesturesProvider()
        val nextShowSlider = settings.touchZoomSliderEnabled
        val nextShowQueue = hasControllableSelection
        val nextShowBox = gestures.shouldShowBoxSelectCapsule(hasActiveTargetState)

        if (!nextShowSlider && sliderPointer != -1) {
            touchOwnership.release(sliderPointer)
            sliderPointer = -1
        }
        if (!nextShowQueue) gestures.cancelHeldQueue()
        if (!nextShowBox) gestures.cancelHeldBox()
        showSlider = nextShowSlider
        showQueueCapsule = nextShowQueue
        showBoxCapsule = nextShowBox

        if (!showSlider && !showQueueCapsule && !showBoxCapsule) {
            isVisible = false
            disableActor(sliderActor, sliderRect)
            disableActor(boxActor, boxRect)
            disableActor(queueActor, queueRect)
            return
        }
        isVisible = true

        val safeLeft = safeInsets.left.coerceAtLeast(0f)
        val safeBottom = safeInsets.bottom.coerceAtLeast(0f)
        val topLimitY = minOf(
            sysBarBottomY - 12f,
            debugBottomY?.minus(12f) ?: Float.MAX_VALUE,
        ).coerceAtLeast(safeBottom + 120f)
        val bottomLimitY = (safeBottom + when {
            joystickActive -> 200f
            groupBarVisible -> 66f
            else -> 14f
        }).coerceAtMost((topLimitY - 96f).coerceAtLeast(safeBottom + 14f))
        val availH = (topLimitY - bottomLimitY).coerceAtLeast(88f)

        val leftX = safeLeft + UiTokens.SCREEN_MARGIN
        if (showSlider) {
            val sliderH = minOf(SLIDER_MAX_HEIGHT, availH).coerceAtLeast(88f)
            val sliderY = (bottomLimitY + (availH - sliderH) * 0.5f)
                .coerceIn(bottomLimitY, (topLimitY - sliderH).coerceAtLeast(bottomLimitY))
            sliderRect.set(leftX, sliderY, SLIDER_HIT_WIDTH, sliderH)
            sliderActor.setBounds(sliderRect.x, sliderRect.y, sliderRect.width, sliderRect.height)
            sliderActor.isVisible = true
            sliderActor.touchable = Touchable.enabled
        } else {
            disableActor(sliderActor, sliderRect)
        }

        // Stack [框选] above [队列] directly at bottom-left above [消息] & control groups (`ADR-023` §6 / Touch Spec §13.5).
        val capsuleX = if (showSlider) leftX + SLIDER_HIT_WIDTH + 6f else leftX
        val capsuleCount = (if (showBoxCapsule) 1 else 0) + (if (showQueueCapsule) 1 else 0)
        if (capsuleCount > 0) {
            val baseStackY = (capsulesBottomY ?: bottomLimitY)
                .coerceIn(bottomLimitY, (topLimitY - capsuleCount * CAPSULE_HEIGHT - (capsuleCount - 1) * CAPSULE_GAP).coerceAtLeast(bottomLimitY))
            var curY = baseStackY
            if (showQueueCapsule) {
                queueRect.set(capsuleX, curY, CAPSULE_WIDTH, CAPSULE_HEIGHT)
                queueActor.setBounds(queueRect.x, queueRect.y, queueRect.width, queueRect.height)
                queueActor.isVisible = true
                queueActor.touchable = Touchable.enabled
                curY += CAPSULE_HEIGHT + CAPSULE_GAP
            } else {
                disableActor(queueActor, queueRect)
            }
            if (showBoxCapsule) {
                boxRect.set(capsuleX, curY, CAPSULE_WIDTH, CAPSULE_HEIGHT)
                boxActor.setBounds(boxRect.x, boxRect.y, boxRect.width, boxRect.height)
                boxActor.isVisible = true
                boxActor.touchable = Touchable.enabled
            } else {
                disableActor(boxActor, boxRect)
            }
        } else {
            disableActor(boxActor, boxRect)
            disableActor(queueActor, queueRect)
        }
    }

    private fun hideAll() {
        if (sliderPointer != -1) {
            touchOwnership.release(sliderPointer)
            sliderPointer = -1
        }
        gesturesProvider().cancelHeldQueue()
        gesturesProvider().cancelHeldBox()
        showSlider = false
        showQueueCapsule = false
        showBoxCapsule = false
        isVisible = false
        disableActor(sliderActor, sliderRect)
        disableActor(boxActor, boxRect)
        disableActor(queueActor, queueRect)
    }

    private fun disableActor(actor: Actor, rect: Rectangle) {
        actor.isVisible = false
        actor.touchable = Touchable.disabled
        actor.setBounds(0f, 0f, 0f, 0f)
        rect.set(0f, 0f, 0f, 0f)
    }

    /** Rightmost occupied Stage X of visible left-mid touch controls, or `null` when hidden (used to offset message feed). */
    val occupiedRightX: Float?
        get() {
            if (!isVisible) return null
            var right = 0f
            if (showSlider) right = maxOf(right, sliderRect.x + sliderRect.width)
            if (showBoxCapsule) right = maxOf(right, boxRect.x + boxRect.width)
            if (showQueueCapsule) right = maxOf(right, queueRect.x + queueRect.width)
            return right.takeIf { it > 0f }
        }

    fun cancelActivePresses() {
        if (sliderPointer != -1) {
            touchOwnership.release(sliderPointer)
            sliderPointer = -1
        }
        gesturesProvider().cancelHeldQueue()
        gesturesProvider().cancelHeldBox()
    }

    fun containsPoint(stageX: Float, stageY: Float): Boolean {
        if (!isVisible) return false
        if (showSlider && sliderRect.contains(stageX, stageY)) return true
        if (showBoxCapsule && boxRect.contains(stageX, stageY)) return true
        if (showQueueCapsule && queueRect.contains(stageX, stageY)) return true
        return false
    }

    fun drawnActions(): List<DrawnAction> {
        if (!isVisible) return emptyList()
        val out = mutableListOf<DrawnAction>()
        if (showSlider) {
            out += DrawnAction("touch-zoom-slider", sliderActor, UiStrings.get("touch.zoomSlider.label", activeLanguage), enabled = true)
        }
        if (showBoxCapsule) {
            out += DrawnAction("touch-capsule-box-select", boxActor, UiStrings.get("touch.capsule.boxSelect", activeLanguage), enabled = true)
        }
        if (showQueueCapsule) {
            out += DrawnAction("touch-capsule-queue", queueActor, UiStrings.get("touch.capsule.queue", activeLanguage), enabled = true)
        }
        return out
    }

    internal fun sliderActorForTest(): Actor = sliderActor
    internal fun queueActorForTest(): Actor = queueActor
    internal fun boxActorForTest(): Actor = boxActor

    override fun draw(batch: Batch, parentAlpha: Float) {
        if (!isVisible) return
        val white = skin.getRegion("white")
        val origColor = batch.packedColor
        val gestures = gesturesProvider()

        if (showSlider) {
            drawZoomSlider(batch, white, parentAlpha)
        }
        if (showBoxCapsule) {
            val active = gestures.boxSelectActive
            val label = UiStrings.get("touch.capsule.boxSelect", activeLanguage)
            drawCapsule(batch, white, boxRect, label, active = active, isQueue = false, alpha = parentAlpha)
        }
        if (showQueueCapsule) {
            val active = gestures.queueActive
            val label = UiStrings.get("touch.capsule.queue", activeLanguage)
            drawCapsule(batch, white, queueRect, label, active = active, isQueue = true, alpha = parentAlpha)
        }

        batch.packedColor = origColor
    }

    private fun drawZoomSlider(batch: Batch, white: com.badlogic.gdx.graphics.g2d.TextureRegion, alpha: Float) {
        val r = sliderRect
        val trackX = r.x + (r.width - SLIDER_VISUAL_TRACK_WIDTH) * 0.5f
        val trackY = r.y + SLIDER_PAD_V
        val trackH = (r.height - SLIDER_PAD_V * 2f).coerceAtLeast(16f)

        // Subtle backing rail around visual track + top '+' and bottom '-' indicators
        drawPrimitives.fillRect(batch, white, trackX - 4f, r.y, SLIDER_VISUAL_TRACK_WIDTH + 8f, r.height, colors.rail, alpha * 0.82f)
        drawPrimitives.strokeRect(batch, white, trackX - 4f, r.y, SLIDER_VISUAL_TRACK_WIDTH + 8f, r.height, colors.line, alpha * 0.9f)
        drawPrimitives.fillRect(batch, white, trackX, trackY, SLIDER_VISUAL_TRACK_WIDTH, trackH, colors.well, alpha)
        drawPrimitives.strokeRect(batch, white, trackX, trackY, SLIDER_VISUAL_TRACK_WIDTH, trackH, colors.line, alpha)

        val frac = (projectionProvider()?.normalizedZoomSliderFraction ?: 0.5).toFloat().coerceIn(0f, 1f)
        val fillH = trackH * frac
        if (fillH > 0.5f) {
            drawPrimitives.fillRect(batch, white, trackX + 1f, trackY + 1f, SLIDER_VISUAL_TRACK_WIDTH - 2f, (fillH - 2f).coerceAtLeast(0f), colors.value, alpha)
        }

        val thumbW = 24f
        val thumbH = 12f
        val thumbX = r.x + (r.width - thumbW) * 0.5f
        val thumbY = trackY + fillH - thumbH * 0.5f
        val thumbBg = if (sliderPointer != -1) colors.rust else colors.bone
        val thumbBorder = if (sliderPointer != -1) colors.amber else colors.line
        drawPrimitives.fillRect(batch, white, thumbX, thumbY, thumbW, thumbH, thumbBg, alpha)
        drawPrimitives.strokeRect(batch, white, thumbX, thumbY, thumbW, thumbH, thumbBorder, alpha)

        drawPrimitives.drawTextCenter(batch, smallFont(), "+", r.x + r.width * 0.5f, r.y + r.height - SLIDER_PAD_V * 0.45f, colors.text, alpha)
        drawPrimitives.drawTextCenter(batch, smallFont(), "−", r.x + r.width * 0.5f, r.y + SLIDER_PAD_V * 0.55f, colors.dim, alpha)
    }

    private fun drawCapsule(
        batch: Batch,
        white: com.badlogic.gdx.graphics.g2d.TextureRegion,
        rect: Rectangle,
        label: String,
        active: Boolean,
        isQueue: Boolean,
        alpha: Float,
    ) {
        val bg = when {
            active && isQueue -> colors.rust
            active -> colors.value
            else -> colors.rail
        }
        val border = when {
            active && isQueue -> colors.amber
            active -> colors.boneHi
            else -> colors.line
        }
        val fg = if (active) colors.well else colors.text
        drawPrimitives.fillRect(batch, white, rect.x, rect.y, rect.width, rect.height, bg, alpha * 0.94f)
        drawPrimitives.strokeRect(batch, white, rect.x, rect.y, rect.width, rect.height, border, alpha)
        if (active) {
            drawPrimitives.strokeRect(batch, white, rect.x + 1f, rect.y + 1f, rect.width - 2f, rect.height - 2f, border, alpha)
        }
        drawPrimitives.drawTextCenter(
            batch,
            bodyFont(),
            label,
            rect.x + rect.width * 0.5f,
            rect.y + rect.height * 0.5f,
            fg,
            alpha,
        )
    }

    companion object {
        const val SLIDER_HIT_WIDTH: Float = 44f
        const val SLIDER_VISUAL_TRACK_WIDTH: Float = 8f
        const val SLIDER_MAX_HEIGHT: Float = 200f
        const val SLIDER_PAD_V: Float = 16f
        const val CAPSULE_WIDTH: Float = 48f
        const val CAPSULE_HEIGHT: Float = 44f
        const val CAPSULE_GAP: Float = 8f
    }
}
