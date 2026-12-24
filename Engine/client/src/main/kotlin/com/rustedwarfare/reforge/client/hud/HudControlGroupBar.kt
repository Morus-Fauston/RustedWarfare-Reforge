package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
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
import com.badlogic.gdx.scenes.scene2d.utils.ScissorStack
import kotlin.math.abs
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*

/**
 * Pure control-group slot projection & touch 3-stage hold state machine (HUD Spec §10 & DEC-P011-001).
 *
 * Original Android timings: 50 / 100 frame units at 60 units/sec => 0.83s / 1.67s.
 * - Release < 0.83s: short tap (recall if non-empty, save current selection if empty)
 * - Release in [0.83s, 1.67s]: append current selection to group and recall
 * - Release > 1.67s: replace group with current selection
 */
internal enum class TouchGroupHoldStage {
    NONE,
    SHORT,
    APPEND,
    REPLACE,
}

internal enum class TouchGroupReleaseOutcome {
    RECALL,
    SAVE_EMPTY,
    APPEND_AND_RECALL,
    REPLACE,
    NONE,
}

internal data class HudControlGroupSlotModel(
    val groupIndex: Int,
    val memberCount: Int,
    val empty: Boolean,
    val offWorld: Boolean = false,
)

internal object HudControlGroupLogic {
    /** Canonical display order: 1..9 followed by 0 (matching standard keyboard row and Spec §10). */
    val GROUP_ORDER: List<Int> = listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 0)
    val TOUCH_PINNED_GROUPS: Set<Int> = setOf(1, 2, 3)

    /** DEC-P011-001 exact thresholds: 50/60s = 0.8333s (spec 0.83s), 100/60s = 1.6667s (spec 1.67s). */
    const val APPEND_THRESHOLD_SEC: Float = 0.83f
    const val REPLACE_THRESHOLD_SEC: Float = 1.67f

    fun visibleSlots(touchControls: Boolean, countOf: (Int) -> Int): List<HudControlGroupSlotModel> =
        visibleSlots(touchControls, countOf) { false }

    fun visibleSlots(
        touchControls: Boolean,
        countOf: (Int) -> Int,
        hasOffWorldMembers: (Int) -> Boolean,
    ): List<HudControlGroupSlotModel> {
        val out = ArrayList<HudControlGroupSlotModel>(10)
        for (idx in GROUP_ORDER) {
            val count = countOf(idx).coerceAtLeast(0)
            val offWorld = count > 0 && hasOffWorldMembers(idx)
            if (touchControls) {
                if (idx in TOUCH_PINNED_GROUPS || count > 0) {
                    out += HudControlGroupSlotModel(groupIndex = idx, memberCount = count, empty = count == 0, offWorld = offWorld)
                }
            } else {
                if (count > 0) {
                    out += HudControlGroupSlotModel(groupIndex = idx, memberCount = count, empty = false, offWorld = offWorld)
                }
            }
        }
        // UI-P006-005: when all currently visible touch slots are non-empty, append 1 dashed empty slot on the right up to 10 groups (`4..9, 0`).
        if (touchControls && out.isNotEmpty() && out.all { !it.empty } && out.size < GROUP_ORDER.size) {
            val shown = out.mapTo(HashSet(out.size)) { it.groupIndex }
            val nextEmpty = GROUP_ORDER.firstOrNull { it !in shown }
            if (nextEmpty != null) {
                out += HudControlGroupSlotModel(groupIndex = nextEmpty, memberCount = 0, empty = true)
            }
        }
        return out
    }

    fun holdStage(heldSeconds: Float): TouchGroupHoldStage = when {
        heldSeconds < 0f -> TouchGroupHoldStage.NONE
        heldSeconds < APPEND_THRESHOLD_SEC -> TouchGroupHoldStage.SHORT
        heldSeconds <= REPLACE_THRESHOLD_SEC -> TouchGroupHoldStage.APPEND
        else -> TouchGroupHoldStage.REPLACE
    }

    fun resolveTouchRelease(
        heldSeconds: Float,
        wasEmpty: Boolean,
        hasSelection: Boolean,
    ): TouchGroupReleaseOutcome = when (holdStage(heldSeconds)) {
        TouchGroupHoldStage.NONE -> TouchGroupReleaseOutcome.NONE
        TouchGroupHoldStage.SHORT -> when {
            !wasEmpty -> TouchGroupReleaseOutcome.RECALL
            hasSelection -> TouchGroupReleaseOutcome.SAVE_EMPTY
            else -> TouchGroupReleaseOutcome.NONE
        }
        TouchGroupHoldStage.APPEND -> if (hasSelection) TouchGroupReleaseOutcome.APPEND_AND_RECALL else if (!wasEmpty) TouchGroupReleaseOutcome.RECALL else TouchGroupReleaseOutcome.NONE
        TouchGroupHoldStage.REPLACE -> if (hasSelection) TouchGroupReleaseOutcome.REPLACE else TouchGroupReleaseOutcome.NONE
    }

    fun hintKeyForStage(stage: TouchGroupHoldStage): String = when (stage) {
        TouchGroupHoldStage.NONE -> "holdGroup"
        TouchGroupHoldStage.SHORT -> "groupHintHold"
        TouchGroupHoldStage.APPEND -> "groupHintAppend"
        TouchGroupHoldStage.REPLACE -> "groupHintReplace"
    }
}

/**
 * Bottom-left dual-platform control-group bar (HUD Spec §10):
 * - PC: non-empty groups from 1..9, 0 (44×40 cells, left=8, bottom=8, gap=4)
 * - Touch: pinned 1..3 (empty dashed & dimmed) + non-empty 4..9, 0 (50×50 cells, positioned right of camera joystick at x=160, bottom=8)
 *   with live top hint pill ("按住保存编组" -> "松手调用/存入" -> "松手追加编组" -> "松手替换整组").
 */
internal class HudControlGroupBar(
    private val skin: Skin,
    private val touchControlsProvider: () -> Boolean,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val onPcGroupClick: (Int) -> Unit,
    private val onTouchGroupAction: (Int, TouchGroupReleaseOutcome) -> Unit,
    private val hasSelection: () -> Boolean,
    private val allowTouchHold: () -> Boolean,
    private val themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
    private val touchOwnership: TouchPointerOwnership? = null,
) : Group() {
    internal constructor(
        skin: Skin,
        touchControls: Boolean,
        fontsProvider: () -> UiFontSet?,
        fallbackFontProvider: () -> BitmapFont,
        onPcGroupClick: (Int) -> Unit,
        onTouchGroupAction: (Int, TouchGroupReleaseOutcome) -> Unit,
        hasSelection: () -> Boolean,
        allowTouchHold: () -> Boolean,
        themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
    ) : this(
        skin = skin,
        touchControlsProvider = { touchControls },
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        onPcGroupClick = onPcGroupClick,
        onTouchGroupAction = onTouchGroupAction,
        hasSelection = hasSelection,
        allowTouchHold = allowTouchHold,
        themeProvider = themeProvider,
    )

    private val touchControls: Boolean get() = touchControlsProvider()
    private val colors: UiThemeColors get() = themeProvider.currentTheme().colors

    private val drawPrimitives = HudDrawPrimitives()
    private val slotActors = LinkedHashMap<Int, GroupSlotActor>()
    private var slots: List<HudControlGroupSlotModel> = emptyList()
    private var language: UiLanguage = UiLanguage.ZH
    private var holdingGroupIndex: Int? = null
    private var holdingElapsedSec: Float = 0f
    private var barBounds: Rectangle = Rectangle()
    private var visibleBar: Boolean = false
    private var scrollOffsetX: Float = 0f
    private var contentWidth: Float = 0f
    private var lastLayoutLeftX: Float = UiTokens.SCREEN_MARGIN
    private var lastLayoutMaxRightX: Float = Float.POSITIVE_INFINITY
    private var lastAppliedGroupRevision: Long = -1L
    private var lastAppliedJoystickVisible: Boolean? = null
    private var lastAppliedVisible: Boolean? = null
    private var lastAppliedTouchControls: Boolean? = null
    private var lastAppliedMaxRightX: Float = Float.NaN
    private var lastAppliedSafeLeft: Float = 0f
    private var lastAppliedSafeBottom: Float = 0f
    private var lastAppliedOffWorldMask: Int = 0
    private var battlefieldRightX: Float = 720f
    private val clipAreaScratch = Rectangle()
    private val clipScissorScratch = Rectangle()

    val scrollOffsetXForTest: Float get() = scrollOffsetX
    val maxScrollX: Float get() = (contentWidth - barBounds.width).coerceAtLeast(0f)

    private inner class GroupSlotActor(var model: HudControlGroupSlotModel) : Actor() {
        var hovered: Boolean = false
            private set
        var pressed: Boolean = false
            private set
        private var pressPointer: Int = -1
        private var pressStageX: Float = 0f
        private var pressStageY: Float = 0f
        private var lastDragStageX: Float = 0f
        private var swipingBar: Boolean = false
        private var startedTouchHold: Boolean = false

        fun cancelPress() {
            val ptr = pressPointer
            pressed = false
            pressPointer = -1
            swipingBar = false
            startedTouchHold = false
            if (ptr != -1 && touchControls) {
                touchOwnership?.release(ptr)
            }
        }

        init {
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (pressPointer != -1 || button != Input.Buttons.LEFT) return false
                    if (!touchControls && pointer != 0) return false
                    if (touchControls && (!allowTouchHold() || (holdingGroupIndex != null && holdingGroupIndex != model.groupIndex))) return false
                    if (touchControls && touchOwnership != null && !touchOwnership.claim(pointer, TouchPointerOwner.HUD_CONTROL)) return false
                    pressPointer = pointer
                    pressStageX = event.stageX
                    pressStageY = event.stageY
                    lastDragStageX = event.stageX
                    swipingBar = false
                    pressed = true
                    if (touchControls) {
                        startedTouchHold = true
                        holdingGroupIndex = model.groupIndex
                        holdingElapsedSec = 0f
                    }
                    return true
                }

                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (pointer != pressPointer) return
                    val dx = event.stageX - pressStageX
                    val dy = event.stageY - pressStageY
                    if (touchControls && maxScrollX > 0.5f && (swipingBar || (abs(dx) > 10f && abs(dx) >= abs(dy)))) {
                        if (!swipingBar) {
                            swipingBar = true
                            pressed = false
                            cancelHoldIfOwner()
                        }
                        val stepDx = event.stageX - lastDragStageX
                        lastDragStageX = event.stageX
                        scrollOffsetX = (scrollOffsetX - stepDx).coerceIn(0f, maxScrollX)
                        positionSlotActors()
                        return
                    }
                    lastDragStageX = event.stageX
                    if (!pressed) return
                    if (dx * dx + dy * dy > 256f || x < -8f || y < -8f || x > width + 8f || y > height + 8f) {
                        cancelHoldIfOwner()
                        pressed = false
                    }
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != pressPointer) return
                    val wasSwiping = swipingBar
                    val wasPressed = pressed
                    val hadValidHold = startedTouchHold && holdingGroupIndex == model.groupIndex
                    val elapsed = if (hadValidHold) holdingElapsedSec else -1f
                    cancelHoldIfOwner()
                    cancelPress()
                    if (wasSwiping || !wasPressed || event.isTouchFocusCancel) return
                    if (x < 0f || y < 0f || x > width || y > height) return
                    if (touchControls) {
                        if (!hadValidHold || !allowTouchHold()) return
                        val outcome = HudControlGroupLogic.resolveTouchRelease(
                            heldSeconds = elapsed,
                            wasEmpty = model.empty,
                            hasSelection = hasSelection(),
                        )
                        if (outcome != TouchGroupReleaseOutcome.NONE) {
                            onTouchGroupAction(model.groupIndex, outcome)
                        }
                    } else {
                        onPcGroupClick(model.groupIndex)
                    }
                }

                override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                    if (pointer == -1 && !touchControls) hovered = true
                }

                override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                    if (pointer == -1) hovered = false
                }
            })
        }

        private fun cancelHoldIfOwner() {
            if (holdingGroupIndex == model.groupIndex) {
                holdingGroupIndex = null
                holdingElapsedSec = 0f
            }
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            drawSlot(batch, this, parentAlpha)
        }
    }

    override fun act(delta: Float) {
        super.act(delta)
        if (touchControls && holdingGroupIndex != null) {
            if (!allowTouchHold()) {
                cancelHold()
            } else {
                holdingElapsedSec += delta.coerceAtLeast(0f)
            }
        }
    }

    fun cancelHold() {
        holdingGroupIndex = null
        holdingElapsedSec = 0f
        slotActors.values.forEach { it.cancelPress() }
    }

    fun update(
        visible: Boolean,
        joystickVisible: Boolean,
        countOf: (Int) -> Int,
        lang: UiLanguage = UiStrings.currentLanguage,
        groupCountsRevision: Long = -1L,
        maxRightX: Float = Float.POSITIVE_INFINITY,
        battlefieldRightX: Float = 0f,
        safeLeft: Float = 0f,
        safeBottom: Float = 0f,
        hasOffWorldMembers: (Int) -> Boolean = { false },
    ) {
        if (battlefieldRightX > 0f) {
            this.battlefieldRightX = battlefieldRightX
        } else if (maxRightX.isFinite()) {
            this.battlefieldRightX = maxRightX + 8f
        }
        val curTouch = touchControls
        val cleanSafeLeft = safeLeft.coerceAtLeast(0f)
        val cleanSafeBottom = safeBottom.coerceAtLeast(0f)
        var offWorldMask = 0
        for (idx in 0 until 10) {
            if (hasOffWorldMembers(idx)) offWorldMask = offWorldMask or (1 shl idx)
        }
        if (groupCountsRevision >= 0L &&
            visible == lastAppliedVisible &&
            joystickVisible == lastAppliedJoystickVisible &&
            curTouch == lastAppliedTouchControls &&
            lang == language &&
            groupCountsRevision == lastAppliedGroupRevision &&
            maxRightX == lastAppliedMaxRightX &&
            cleanSafeLeft == lastAppliedSafeLeft &&
            cleanSafeBottom == lastAppliedSafeBottom &&
            offWorldMask == lastAppliedOffWorldMask
        ) {
            return
        }
        val touchModeChanged = lastAppliedTouchControls != null && lastAppliedTouchControls != curTouch
        lastAppliedVisible = visible
        lastAppliedJoystickVisible = joystickVisible
        lastAppliedTouchControls = curTouch
        lastAppliedGroupRevision = groupCountsRevision
        lastAppliedMaxRightX = maxRightX
        lastAppliedSafeLeft = cleanSafeLeft
        lastAppliedSafeBottom = cleanSafeBottom
        lastAppliedOffWorldMask = offWorldMask
        if (touchModeChanged && !curTouch) {
            cancelHold()
            scrollOffsetX = 0f
        }
        visibleBar = visible
        language = lang
        if (!visible) {
            isVisible = false
            cancelHold()
            barBounds.set(0f, 0f, 0f, 0f)
            contentWidth = 0f
            scrollOffsetX = 0f
            return
        }

        val nextSlots = HudControlGroupLogic.visibleSlots(touchControls, countOf, hasOffWorldMembers)
        if (nextSlots.isEmpty()) {
            isVisible = false
            slots = emptyList()
            cancelHold()
            barBounds.set(0f, 0f, 0f, 0f)
            contentWidth = 0f
            scrollOffsetX = 0f
            return
        }

        isVisible = true
        val prevIds = slots.map { it.groupIndex }
        val nextIds = nextSlots.map { it.groupIndex }
        slots = nextSlots

        if (prevIds != nextIds) {
            val nextIdSet = nextIds.toSet()
            val removed = slotActors.keys.filter { it !in nextIdSet }
            for (id in removed) {
                slotActors.remove(id)?.let { actor ->
                    actor.cancelPress()
                    actor.remove()
                }
            }
            val ordered = LinkedHashMap<Int, GroupSlotActor>(nextSlots.size)
            for (slot in nextSlots) {
                val existing = slotActors[slot.groupIndex]
                val actor = if (existing != null) {
                    existing.model = slot
                    existing
                } else {
                    GroupSlotActor(slot).also { addActor(it) }
                }
                ordered[slot.groupIndex] = actor
            }
            slotActors.clear()
            slotActors.putAll(ordered)
            if (holdingGroupIndex != null && holdingGroupIndex !in slotActors) {
                cancelHold()
            }
        } else {
            for (s in nextSlots) {
                slotActors[s.groupIndex]?.model = s
            }
        }

        lastLayoutLeftX = cleanSafeLeft + if (touchControls && joystickVisible) TOUCH_LEFT_WITH_JOYSTICK else UiTokens.SCREEN_MARGIN
        lastLayoutMaxRightX = maxRightX
        val bottomY = cleanSafeBottom + UiTokens.SCREEN_MARGIN
        val cellW = if (touchControls) TOUCH_CELL_SIZE else PC_CELL_W
        val cellH = if (touchControls) TOUCH_CELL_SIZE else PC_CELL_H
        val gap = CELL_GAP
        contentWidth = nextSlots.size * cellW + (nextSlots.size - 1).coerceAtLeast(0) * gap
        val availW = if (touchControls && maxRightX.isFinite()) {
            (maxRightX - lastLayoutLeftX).coerceAtLeast(cellW)
        } else {
            contentWidth
        }
        val viewW = minOf(contentWidth, availW)
        barBounds.set(lastLayoutLeftX, bottomY, viewW, cellH)
        scrollOffsetX = scrollOffsetX.coerceIn(0f, maxScrollX)
        positionSlotActors()
    }

    private fun positionSlotActors() {
        val bottomY = lastAppliedSafeBottom + UiTokens.SCREEN_MARGIN
        val cellW = if (touchControls) TOUCH_CELL_SIZE else PC_CELL_W
        val cellH = if (touchControls) TOUCH_CELL_SIZE else PC_CELL_H
        val gap = CELL_GAP
        val viewLeft = barBounds.x
        val viewRight = barBounds.x + barBounds.width
        slots.forEachIndexed { idx, s ->
            val actor = slotActors[s.groupIndex] ?: return@forEachIndexed
            val ax = lastLayoutLeftX + idx * (cellW + gap) - scrollOffsetX
            actor.setBounds(ax, bottomY, cellW, cellH)
            val inView = ax + cellW > viewLeft + 1f && ax < viewRight - 1f
            actor.touchable = if (inView) Touchable.enabled else Touchable.disabled
        }
    }

    override fun hit(x: Float, y: Float, touchable: Boolean): Actor? {
        if (!isVisible || !visibleBar || slots.isEmpty()) return null
        if (touchControls && !barBounds.contains(x, y)) return null
        return super.hit(x, y, touchable)
    }

    fun barBoundsForTest(): Rectangle = Rectangle(barBounds)

    fun setScrollOffsetForTest(offset: Float) {
        scrollOffsetX = offset.coerceIn(0f, maxScrollX)
        positionSlotActors()
    }

    fun containsPoint(stageX: Float, stageY: Float): Boolean =
        isVisible && visibleBar && barBounds.contains(stageX, stageY)

    fun drawnActions(): List<DrawnAction> {
        if (!isVisible || !visibleBar) return emptyList()
        return slots.mapNotNull { s ->
            val actor = slotActors[s.groupIndex] ?: return@mapNotNull null
            DrawnAction("group:${s.groupIndex}", actor, "${s.groupIndex} (${s.memberCount})", enabled = true)
        }
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        if (!isVisible || !visibleBar || slots.isEmpty()) return
        val needsClip = touchControls && maxScrollX > 0.5f && stage != null
        if (needsClip) {
            batch.flush()
            clipAreaScratch.set(barBounds.x, barBounds.y, barBounds.width, barBounds.height)
            stage.calculateScissors(clipAreaScratch, clipScissorScratch)
            if (ScissorStack.pushScissors(clipScissorScratch)) {
                super.draw(batch, parentAlpha)
                batch.flush()
                ScissorStack.popScissors()
            }
            val white = skin.getRegion("white")
            val orig = batch.packedColor
            val alpha = parentAlpha * color.a
            if (scrollOffsetX > 1f) {
                drawPrimitives.fillRect(batch, white, barBounds.x, barBounds.y + 4f, 3f, barBounds.height - 8f, colors.rust, alpha * 0.85f)
            }
            if (scrollOffsetX < maxScrollX - 1f) {
                drawPrimitives.fillRect(batch, white, barBounds.x + barBounds.width - 3f, barBounds.y + 4f, 3f, barBounds.height - 8f, colors.rust, alpha * 0.85f)
            }
            batch.packedColor = orig
        } else {
            super.draw(batch, parentAlpha)
        }
        if (touchControls) {
            drawTouchHintPill(batch, parentAlpha * color.a)
        }
    }

    private fun drawTouchHintPill(batch: Batch, alpha: Float) {
        val groupIdx = holdingGroupIndex ?: return
        val white = skin.getRegion("white")
        val orig = batch.packedColor
        val holdStage = HudControlGroupLogic.holdStage(holdingElapsedSec)
        val heldSlot = slots.firstOrNull { it.groupIndex == groupIdx }
        val key = when {
            holdStage == TouchGroupHoldStage.SHORT && heldSlot?.empty == true && hasSelection() -> "groupHintSave"
            else -> HudControlGroupLogic.hintKeyForStage(holdStage)
        }
        val text = UiStrings.format(key, "N" to groupIdx, language = language)
        val font = fontsProvider()?.command ?: smallFont()
        val w = drawPrimitives.measureWidth(font, text) + 20f
        val h = BOTTOM_CENTER_HINT_H
        val minX = lastAppliedSafeLeft + UiTokens.SCREEN_MARGIN
        val centerX = ((lastAppliedSafeLeft + battlefieldRightX) * 0.5f).coerceAtLeast(w * 0.5f + minX)
        val x = (centerX - w * 0.5f).coerceIn(
            minX,
            (battlefieldRightX - w - UiTokens.SCREEN_MARGIN).coerceAtLeast(minX),
        )
        val overlapsBar = x < barBounds.x + barBounds.width + 8f
        val y = if (overlapsBar) {
            barBounds.y + barBounds.height + 10f
        } else {
            barBounds.y + (barBounds.height - h) * 0.5f
        }
        val borderColor = when (holdStage) {
            TouchGroupHoldStage.APPEND -> colors.value
            TouchGroupHoldStage.REPLACE -> colors.amber
            else -> colors.rust
        }
        val textColor = when (holdStage) {
            TouchGroupHoldStage.REPLACE -> colors.amber
            TouchGroupHoldStage.APPEND -> colors.value
            else -> colors.text
        }
        drawPrimitives.fillRect(batch, white, x, y, w, h, colors.solid, alpha * 0.95f)
        drawPrimitives.strokeRectInset(batch, white, x, y, w, h, 1.5f, borderColor, alpha)
        drawPrimitives.drawTextCenter(batch, font, text, x + w * 0.5f, y + h * 0.5f, textColor, alpha)
        batch.packedColor = orig
    }

    private fun drawSlot(batch: Batch, actor: GroupSlotActor, parentAlpha: Float) {
        val m = actor.model
        val white = skin.getRegion("white")
        val orig = batch.packedColor
        val alpha = parentAlpha * color.a
        val x = actor.x
        val y = actor.y
        val w = actor.width
        val h = actor.height

        val isHoldingThis = touchControls && holdingGroupIndex == m.groupIndex
        val holdStage = if (isHoldingThis) HudControlGroupLogic.holdStage(holdingElapsedSec) else TouchGroupHoldStage.NONE

        val bg = when {
            m.empty && !isHoldingThis -> colors.groupEmptyBg
            actor.pressed -> colors.cell
            actor.hovered -> colors.groupHoverBg
            else -> colors.rail
        }
        drawPrimitives.fillRect(batch, white, x, y, w, h, bg, alpha)

        // Hold progress bar along bottom edge when touch-holding a group slot
        if (isHoldingThis) {
            val ratio = (holdingElapsedSec / HudControlGroupLogic.REPLACE_THRESHOLD_SEC).coerceIn(0f, 1f)
            val fillColor = when (holdStage) {
                TouchGroupHoldStage.REPLACE -> colors.amber
                TouchGroupHoldStage.APPEND -> colors.value
                else -> colors.rust
            }
            if (ratio > 0.01f) {
                drawPrimitives.fillRect(batch, white, x + 1f, y + 1f, (w - 2f) * ratio, 3f, fillColor, alpha)
            }
        }

        val borderColor = when {
            holdStage == TouchGroupHoldStage.REPLACE -> colors.amber
            holdStage == TouchGroupHoldStage.APPEND -> colors.value
            isHoldingThis -> colors.rust
            else -> colors.line
        }
        if (m.empty && !isHoldingThis) {
            drawPrimitives.drawDashedRect(batch, white, x, y, w, h, colors.line, alpha * 0.85f, dash = 5f, gap = 3f)
        } else {
            drawPrimitives.strokeRect(batch, white, x, y, w, h, borderColor, alpha)
        }

        // Large group number centered (20pt mono bold)
        val numColor = if (m.empty && !isHoldingThis) colors.dim else colors.text
        drawPrimitives.drawTextCenter(batch, numberFont(), m.groupIndex.toString(), x + w * 0.5f, y + h * 0.5f, numColor, alpha)

        // Small unit count top-right when non-empty
        if (!m.empty) {
            drawPrimitives.drawTextRight(batch, countFont(), HudFormatters.formatGroupedInt(m.memberCount), x + w - 4f, y + h - 8f, colors.dim, alpha)
            if (m.offWorld) {
                // Subtle top-left amber marker indicating cross-world members in this control group (`ENG-P039-004`).
                drawPrimitives.fillRect(batch, white, x + 4f, y + h - 9f, 5f, 5f, colors.amber, alpha)
            }
        }

        batch.packedColor = orig
    }

    private fun numberFont(): BitmapFont = fontsProvider()?.creditsMono ?: fallbackFontProvider()
    private fun countFont(): BitmapFont = fontsProvider()?.smallMono ?: fallbackFontProvider()
    private fun smallFont(): BitmapFont = fontsProvider()?.small ?: fallbackFontProvider()

    companion object {
        val PC_CELL_W: Float = UiTokens.GROUP_CELL_W_PC
        val PC_CELL_H: Float = UiTokens.GROUP_CELL_H_PC
        val TOUCH_CELL_SIZE: Float = UiTokens.GROUP_CELL_W_TOUCH
        const val CELL_GAP: Float = 4f
        const val TOUCH_LEFT_WITH_JOYSTICK: Float = 160f
        const val HINT_H: Float = 20f
        const val BOTTOM_CENTER_HINT_H: Float = 28f

    }
}
