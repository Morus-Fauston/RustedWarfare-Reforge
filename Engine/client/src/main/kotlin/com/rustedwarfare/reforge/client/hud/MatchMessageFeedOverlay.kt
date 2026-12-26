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
import com.rustedwarfare.reforge.core.sim.MatchEliminationReason
import com.rustedwarfare.reforge.core.sim.MatchPlayerStatus
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProjectileAppearance
import kotlin.math.hypot
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*

/**
 * Bottom-left borderless MC-style message overlay (`ENG-P018-007` & UI Supplement §11, Demo §7).
 *
 * Floats directly over battlefield terrain with crisp dark drop-shadow text (zero background card in
 * normal play) and clickable underlined `[col, row]` coordinate links that jump the camera.
 */
internal class MatchMessageFeedOverlay(
    private val skin: Skin,
    private val state: MatchMessageStreamState,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val tileSizeProvider: () -> Pair<Int, Int>,
    private val onJumpToWorld: (Position) -> Unit,
    private val themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
    private val touchControlsProvider: () -> Boolean = { false },
    private val touchOwnership: TouchPointerOwnership? = null,
    private val onHistoryToggled: () -> Unit = {},
) : Group() {
    private val colors: UiThemeColors get() = themeProvider.currentTheme().colors
    private val outGame: UiThemeOutGameColors get() = themeProvider.currentTheme().outGame
    private val drawPrimitives = HudDrawPrimitives()
    private val touchControls: Boolean get() = touchControlsProvider()
    internal val streamState: MatchMessageStreamState get() = state

    private data class RenderedLinkHit(val rect: Rectangle, val entryId: Long, val worldTarget: Position)
    private val linkHits = ArrayList<RenderedLinkHit>(12)
    private var hoveredEntryId: Long? = null
    private var feedLeft: Float = 12f
    private var textLeft: Float = 12f
    private var feedBottom: Float = 12f
    private var feedMaxTopY: Float = Float.POSITIVE_INFINITY
    private var feedWidth: Float = 440f
    private var textWidth: Float = 440f
    private var language: UiLanguage = UiLanguage.ZH
    private val historyBtnRect = Rectangle()

    private val historyToggleBtn = object : Actor() {
        var pressed: Boolean = false
            private set
        private var capturedPtr: Int = -1

        fun cancelPress() {
            val ptr = capturedPtr
            capturedPtr = -1
            pressed = false
            if (ptr != -1 && touchControls) touchOwnership?.release(ptr)
        }

        init {
            touchable = Touchable.disabled
            isVisible = false
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (!touchControls || capturedPtr != -1 || button != Input.Buttons.LEFT) return false
                    if (touchOwnership != null && !touchOwnership.claim(pointer, TouchPointerOwner.HUD_CONTROL)) return false
                    capturedPtr = pointer
                    pressed = true
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != capturedPtr) return
                    val wasPressed = pressed
                    cancelPress()
                    if (!wasPressed || event.isTouchFocusCancel) return
                    if (x in 0f..width && y in 0f..height) {
                        if (state.historyOpen) state.closeHistory() else state.openHistory()
                        lastLayoutKey = null
                        onHistoryToggled()
                    }
                }
            })
        }
    }

    private var hitDragPointer: Int = -1
    private var hitPressStageX: Float = 0f
    private var hitPressStageY: Float = 0f
    private var hitLastDragY: Float = 0f
    private var hitDragAccumY: Float = 0f
    private var hitDragged: Boolean = false

    private fun cancelHitOverlayDrag() {
        val ptr = hitDragPointer
        hitDragPointer = -1
        hitDragAccumY = 0f
        hitDragged = false
        if (ptr != -1) {
            touchOwnership?.release(ptr)
        }
    }

    private val hitOverlay = Actor().apply {
        touchable = Touchable.disabled
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (button != Input.Buttons.LEFT) return false
                if (!touchControls && pointer != 0) return false
                val stagePtX = this@MatchMessageFeedOverlay.x + x
                val stagePtY = this@MatchMessageFeedOverlay.y + y
                val link = findLinkAtStage(stagePtX, stagePtY)
                if (!touchControls) {
                    if (link != null) {
                        onJumpToWorld(link.worldTarget)
                        return true
                    }
                    return state.historyOpen && containsHistoryPanelPoint(stagePtX, stagePtY)
                }
                val inPanel = state.historyOpen && containsHistoryPanelPoint(stagePtX, stagePtY)
                if (link == null && !inPanel) return false
                if (hitDragPointer != -1) return false
                if (touchOwnership != null && !touchOwnership.claim(pointer, TouchPointerOwner.HUD_CONTROL)) return false
                hitDragPointer = pointer
                hitPressStageX = stagePtX
                hitPressStageY = stagePtY
                hitLastDragY = stagePtY
                hitDragAccumY = 0f
                hitDragged = false
                return true
            }

            override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                if (!touchControls || pointer != hitDragPointer) return
                val stagePtX = this@MatchMessageFeedOverlay.x + x
                val stagePtY = this@MatchMessageFeedOverlay.y + y
                if (!hitDragged && hypot((stagePtX - hitPressStageX).toDouble(), (stagePtY - hitPressStageY).toDouble()) > 8.0) {
                    hitDragged = true
                }
                if (state.historyOpen && hitDragged) {
                    val dy = stagePtY - hitLastDragY
                    hitLastDragY = stagePtY
                    hitDragAccumY += dy
                    // Dragging down reveals older entries (higher scrollOffset); dragging up moves toward newest.
                    while (hitDragAccumY <= -ROW_HEIGHT) {
                        state.scrollHistory(1)
                        hitDragAccumY += ROW_HEIGHT
                        lastLayoutKey = null
                    }
                    while (hitDragAccumY >= ROW_HEIGHT) {
                        state.scrollHistory(-1)
                        hitDragAccumY -= ROW_HEIGHT
                        lastLayoutKey = null
                    }
                } else {
                    hitLastDragY = stagePtY
                }
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (!touchControls || pointer != hitDragPointer) return
                val wasDragged = hitDragged
                cancelHitOverlayDrag()
                if (event.isTouchFocusCancel || wasDragged) return
                val stagePtX = this@MatchMessageFeedOverlay.x + x
                val stagePtY = this@MatchMessageFeedOverlay.y + y
                findLinkAtStage(stagePtX, stagePtY)?.let { link ->
                    onJumpToWorld(link.worldTarget)
                }
            }

            override fun mouseMoved(event: InputEvent, x: Float, y: Float): Boolean {
                val stagePtX = this@MatchMessageFeedOverlay.x + x
                val stagePtY = this@MatchMessageFeedOverlay.y + y
                hoveredEntryId = findLinkAtStage(stagePtX, stagePtY)?.entryId
                return false
            }

            override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float): Boolean {
                if (!state.historyOpen) return false
                val delta = if (amountY > 0f) -1 else if (amountY < 0f) 1 else 0
                if (delta != 0) state.scrollHistory(delta)
                return true
            }
        })
    }

    init {
        isTransform = false
        touchable = Touchable.childrenOnly
        addActor(hitOverlay)
        addActor(historyToggleBtn)
    }

    fun cancelActivePresses() {
        historyToggleBtn.cancelPress()
        cancelHitOverlayDrag()
    }

    fun drawnActions(): List<DrawnAction> {
        if (!isVisible || !touchControls || !historyToggleBtn.isVisible || historyToggleBtn.touchable != Touchable.enabled) {
            return emptyList()
        }
        val label = UiStrings.get(if (state.historyOpen) "touch.feedClose" else "touch.feedHistory", language)
        return listOf(DrawnAction("message-feed-history-toggle", historyToggleBtn, label, enabled = true))
    }

    internal fun historyToggleActorForTest(): Actor = historyToggleBtn
    internal val bottomClearanceYForTest: Float get() = feedBottom
    internal val maxTopYForTest: Float get() = feedMaxTopY

    internal val isHistoryButtonVisible: Boolean
        get() = isVisible && historyToggleBtn.isVisible && historyToggleBtn.touchable == Touchable.enabled

    internal fun willShowHistoryButton(curTouch: Boolean, overlayVisible: Boolean): Boolean =
        overlayVisible && curTouch && (state.allEntries.isNotEmpty() || state.historyOpen)

    private fun bodyFont(): BitmapFont = fontsProvider()?.body ?: fallbackFontProvider()
    private fun monoFont(): BitmapFont = fontsProvider()?.smallMono ?: fallbackFontProvider()

    private data class FeedLayoutKey(
        val stageWidth: Float,
        val stageHeight: Float,
        val leftClearanceX: Float,
        val bottomClearanceY: Float,
        val maxTopY: Float,
        val sidebarLeftX: Float,
        val visible: Boolean,
        val touchControls: Boolean,
        val hasAnyEntries: Boolean,
        val lang: UiLanguage,
        val visibleSig: Long,
    )
    private var lastLayoutKey: FeedLayoutKey? = null

    fun updateLayout(
        stageWidth: Float,
        stageHeight: Float,
        bottomClearanceY: Float,
        sidebarLeftX: Float,
        visible: Boolean,
        lang: UiLanguage = UiStrings.currentLanguage,
        leftClearanceX: Float = 12f,
        maxTopY: Float = Float.POSITIVE_INFINITY,
    ) {
        val curTouch = touchControls
        val hasEntries = state.allEntries.isNotEmpty()
        val sig = if (visible) state.visibleLayoutSignature() else 0L
        val key = FeedLayoutKey(stageWidth, stageHeight, leftClearanceX, bottomClearanceY, maxTopY, sidebarLeftX, visible, curTouch, hasEntries, lang, sig)
        if (key == lastLayoutKey) return
        lastLayoutKey = key

        language = lang
        isVisible = visible
        if (!visible) {
            cancelHitOverlayDrag()
            hitOverlay.touchable = Touchable.disabled
            historyToggleBtn.cancelPress()
            historyToggleBtn.isVisible = false
            historyToggleBtn.touchable = Touchable.disabled
            historyBtnRect.set(0f, 0f, 0f, 0f)
            linkHits.clear()
            return
        }
        if (!curTouch && hitDragPointer != -1) {
            cancelHitOverlayDrag()
        }
        setBounds(0f, 0f, stageWidth, stageHeight)
        feedLeft = if (curTouch) leftClearanceX.coerceAtLeast(UiTokens.SCREEN_MARGIN) else leftClearanceX.coerceAtLeast(12f)
        feedBottom = bottomClearanceY.coerceAtLeast(12f)
        feedMaxTopY = maxTopY
        feedWidth = 440f.coerceAtMost((sidebarLeftX - feedLeft - 12f).coerceAtLeast(180f))

        val showToggleBtn = curTouch && (hasEntries || state.historyOpen)
        if (showToggleBtn) {
            val btnW = TouchHudLeftControls.CAPSULE_WIDTH
            val btnH = TouchHudLeftControls.CAPSULE_HEIGHT
            historyBtnRect.set(feedLeft, feedBottom, btnW, btnH)
            historyToggleBtn.setBounds(historyBtnRect.x, historyBtnRect.y, historyBtnRect.width, historyBtnRect.height)
            historyToggleBtn.isVisible = true
            historyToggleBtn.touchable = Touchable.enabled
            textLeft = feedLeft + btnW + 8f
            textWidth = (feedWidth - btnW - 8f).coerceAtLeast(140f)
        } else {
            historyToggleBtn.cancelPress()
            historyToggleBtn.isVisible = false
            historyToggleBtn.touchable = Touchable.disabled
            historyBtnRect.set(0f, 0f, 0f, 0f)
            textLeft = feedLeft
            textWidth = feedWidth
        }

        rebuildLinkGeometries()

        val hasInteractive = state.historyOpen || linkHits.isNotEmpty()
        if (hasInteractive) {
            hitOverlay.setBounds(0f, 0f, stageWidth, stageHeight)
            hitOverlay.touchable = Touchable.enabled
        } else {
            hitOverlay.touchable = Touchable.disabled
        }
    }

    override fun hit(x: Float, y: Float, touchable: Boolean): Actor? {
        if (!isVisible) return null
        if (historyToggleBtn.isVisible && historyToggleBtn.touchable == Touchable.enabled && historyBtnRect.contains(x, y)) {
            return historyToggleBtn
        }
        if (findLinkAtStage(x, y) != null) return hitOverlay
        if (state.historyOpen && containsHistoryPanelPoint(x, y)) return hitOverlay
        return null
    }

    val defaultScrollActor: Actor get() = hitOverlay

    fun scrollTarget(hit: Actor?): Actor? =
        if (isVisible && state.historyOpen && hit === hitOverlay) hitOverlay else null

    /** Programmatic coordinate-link click helper for deterministic unit testing. */
    fun clickCoordinateLinkForTest(stageX: Float, stageY: Float): Boolean {
        val hit = findLinkAtStage(stageX, stageY) ?: return false
        onJumpToWorld(hit.worldTarget)
        return true
    }

    fun latestLinkCenterForTest(): Pair<Float, Float>? {
        rebuildLinkGeometries()
        val last = linkHits.lastOrNull() ?: return null
        return (last.rect.x + last.rect.width * 0.5f) to (last.rect.y + last.rect.height * 0.5f)
    }

    private fun findLinkAtStage(stageX: Float, stageY: Float): RenderedLinkHit? =
        linkHits.firstOrNull { it.rect.contains(stageX, stageY) }

    private fun displayedRows(): List<MatchFeedEntry> {
        val all = state.visibleEntries()
        if (all.isEmpty() || !feedMaxTopY.isFinite()) return all
        val availH = (feedMaxTopY - feedBottom - 8f).coerceAtLeast(ROW_HEIGHT)
        val maxRows = (availH / ROW_HEIGHT).toInt().coerceAtLeast(1)
        return if (all.size <= maxRows) all else all.takeLast(maxRows)
    }

    private fun containsHistoryPanelPoint(stageX: Float, stageY: Float): Boolean {
        if (!state.historyOpen) return false
        val rows = displayedRows().size.coerceAtLeast(1)
        val totalH = rows * ROW_HEIGHT + 8f
        return stageX in textLeft..(textLeft + textWidth) && stageY in feedBottom..(feedBottom + totalH)
    }

    private fun rebuildLinkGeometries() {
        linkHits.clear()
        val visibleRows = displayedRows()
        if (visibleRows.isEmpty() && !state.historyOpen) return
        val font = bodyFont()
        val mFont = monoFont()
        val (tw, th) = tileSizeProvider()
        val nowSec = state.elapsedSeconds
        var rowY = feedBottom
        // Render oldest at top, newest at bottom (classic MC chat/feed flow)
        for (idx in visibleRows.indices.reversed()) {
            val item = visibleRows[idx]
            val alpha = MatchMessageStreamState.alphaForAge(item.ageSecondsAt(nowSec), state.historyOpen)
            if (alpha > 0.05f && item.worldJump != null) {
                val prefix = "<${item.senderLabel}> "
                val prefixW = drawPrimitives.measureWidth(font, prefix)
                val coordStr = item.coordinateLabel(tw, th).orEmpty()
                val linkW = drawPrimitives.measureWidth(mFont, coordStr)
                val maxBodyW = (textWidth - prefixW - linkW - 14f).coerceAtLeast(40f)
                val body = drawPrimitives.ellipsize(font, item.bodyText, maxBodyW)
                val bodyW = drawPrimitives.measureWidth(font, body)
                val linkX = textLeft + prefixW + bodyW + 6f
                linkHits += RenderedLinkHit(
                    rect = Rectangle(linkX - 2f, rowY, linkW + 6f, ROW_HEIGHT),
                    entryId = item.id,
                    worldTarget = item.worldJump,
                )
            }
            rowY += ROW_HEIGHT
        }
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        val visibleRows = displayedRows()
        val showBtn = historyToggleBtn.isVisible && touchControls
        if (visibleRows.isEmpty() && !showBtn) return
        rebuildLinkGeometries()
        val white = skin.getRegion("white")
        val origColor = batch.packedColor
        val font = bodyFont()
        val mFont = monoFont()
        val (tw, th) = tileSizeProvider()
        val nowSec = state.elapsedSeconds

        if (showBtn) {
            val r = historyBtnRect
            val active = state.historyOpen
            val bg = when {
                active -> colors.rust
                historyToggleBtn.pressed -> colors.cell
                else -> colors.rail
            }
            val border = if (active) colors.rust else colors.line
            val fg = if (active) colors.well else colors.text
            drawPrimitives.fillRect(batch, white, r.x, r.y, r.width, r.height, bg, parentAlpha)
            drawPrimitives.strokeRect(batch, white, r.x, r.y, r.width, r.height, border, parentAlpha)
            val btnLabel = if (active) "×" else UiStrings.get("touch.feedHistory", language)
            drawPrimitives.drawTextCenter(batch, fontsProvider()?.small ?: fallbackFontProvider(), btnLabel, r.x + r.width * 0.5f, r.y + r.height * 0.5f, fg, parentAlpha)
        }

        if (state.historyOpen && visibleRows.isNotEmpty() && touchControls) {
            val totalH = visibleRows.size * ROW_HEIGHT + 8f
            drawPrimitives.fillRect(batch, white, textLeft - 4f, feedBottom - 2f, textWidth + 8f, totalH, colors.rail, parentAlpha * 0.72f)
            drawPrimitives.strokeRect(batch, white, textLeft - 4f, feedBottom - 2f, textWidth + 8f, totalH, colors.line, parentAlpha * 0.8f)
        }

        var rowY = feedBottom
        // Pure borderless shadowed lines in BOTH live pop-up and T history view (UI Supplement §10.2 & §11)
        for (idx in visibleRows.indices.reversed()) {
            val item = visibleRows[idx]
            val itemAlpha = parentAlpha * MatchMessageStreamState.alphaForAge(item.ageSecondsAt(nowSec), state.historyOpen)
            if (itemAlpha <= 0.02f) {
                rowY += ROW_HEIGHT
                continue
            }
            val cy = rowY + ROW_HEIGHT * 0.5f
            val prefix = "<${item.senderLabel}> "
            val tagColor = when {
                item.isAlert -> colors.debugLegendHard
                item.source == MatchMessageSource.CHAT -> outGame.ally
                else -> colors.disabledText
            }
            val prefixW = drawPrimitives.drawShadowedTextLeft(batch, font, prefix, textLeft, cy, tagColor, itemAlpha)

            val coordStr = item.coordinateLabel(tw, th)
            val linkW = if (coordStr != null) drawPrimitives.measureWidth(mFont, coordStr) else 0f
            val maxBodyW = (textWidth - prefixW - (if (coordStr != null) linkW + 10f else 0f)).coerceAtLeast(40f)
            val bodyColor = if (item.isAlert) colors.debugLegendHard else colors.debugText
            val bodySpans = item.bodySpans
            val bodyW = if (bodySpans != null) {
                RichTextRenderer.drawSingleLine(
                    batch = batch,
                    spans = bodySpans,
                    bodyFont = font,
                    boldFont = fontsProvider()?.keyBold,
                    x = textLeft + prefixW,
                    centerY = cy,
                    defaultColor = bodyColor,
                    alpha = itemAlpha,
                    maxWidth = maxBodyW,
                )
            } else {
                val bodyDraw = drawPrimitives.ellipsize(font, item.bodyText, maxBodyW)
                drawPrimitives.drawShadowedTextLeft(batch, font, bodyDraw, textLeft + prefixW, cy, bodyColor, itemAlpha)
            }

            if (coordStr != null) {
                val lx = textLeft + prefixW + bodyW + 6f
                val isHovered = hoveredEntryId == item.id
                // Theme-bound engineering amber gold for coordinate hyperlinks, debugText on hover (UI Supplement §2.1)
                val linkColor = if (isHovered) colors.debugText else colors.debugLegendHard
                val drawnLinkW = drawPrimitives.drawShadowedTextLeft(batch, mFont, coordStr, lx, cy, linkColor, itemAlpha)
                // Crisp 1px underline with dark shadow
                batch.setColor(0f, 0f, 0f, 0.85f * itemAlpha)
                batch.draw(white, lx + 1f, rowY + 2f, drawnLinkW, 1f)
                batch.setColor(linkColor.r, linkColor.g, linkColor.b, itemAlpha)
                batch.draw(white, lx, rowY + 3f, drawnLinkW, 1f)
            }
            rowY += ROW_HEIGHT
        }

        batch.packedColor = origColor
    }

    companion object {
        const val ROW_HEIGHT: Float = 22f
        const val HINT_BAR_HEIGHT: Float = 26f
    }
}
