package com.rustedwarfare.reforge.client.outgame

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.UserSettings
import com.rustedwarfare.reforge.client.UserSettingsStore
import com.rustedwarfare.reforge.client.assets.UiFontSet
import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.client.assets.UiThemeProvider
import com.rustedwarfare.reforge.client.audio.ClientUiSoundCue
import com.rustedwarfare.reforge.client.audio.UiSoundSink
import com.rustedwarfare.reforge.client.hud.DrawnAction
import com.rustedwarfare.reforge.client.input.KeyBindAction
import com.rustedwarfare.reforge.client.input.KeyBindingScope
import com.rustedwarfare.reforge.client.input.KeyBindings
import com.rustedwarfare.reforge.client.input.KeyChord
import com.rustedwarfare.reforge.client.input.KeyRebindResult
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Settings tab 8 (`KEYBINDINGS`) panel (`ENG-P041-005` / `ADR-031` Decision 5):
 * - Dual-scope switcher (`IN_MATCH` vs `REPLAY`) allowing cross-scope key reuse with zero conflict;
 * - Scrollable list of actions with keycap rebind capture and per-row + global Reset Defaults;
 * - Immediate same-scope conflict highlight & constructivist "Swap / Cancel" confirmation modal.
 */
internal class KeyBindingsSettingsPanel(
    private val skin: Skin,
    private val settingsStore: UserSettingsStore,
    private val themeProvider: UiThemeProvider,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val soundSink: UiSoundSink,
    private val onBindingsChanged: (UserSettings) -> Unit,
) : Group() {
    data class PendingConflict(
        val targetAction: KeyBindAction,
        val conflictingAction: KeyBindAction,
        val candidate: KeyChord,
    )

    private val glyphLayout = GlyphLayout()

    var activeScope: KeyBindingScope = KeyBindingScope.IN_MATCH
        private set
    var capturingAction: KeyBindAction? = null
        private set
    var pendingConflict: PendingConflict? = null
        private set
    var statusNoticeKey: String? = null
        private set

    private var scrollOffset: Int = 0
    private var hoveredRowIndex: Int = -1
    private var hoveredButtonKind: Int = 0 // 0=none, 1=bind, 2=reset
    private val visibleRowRects = ArrayList<RowLayout>(16)

    private val conflictRect = Rectangle()
    private val btnSwapRect = Rectangle()
    private val btnCancelRect = Rectangle()
    private var conflictHoverBtn: Int = 0 // 0=none, 1=swap, 2=cancel

    private data class RowLayout(
        val action: KeyBindAction,
        val rowRect: Rectangle,
        val bindRect: Rectangle,
        val resetRect: Rectangle,
    )

    val isCapturingOrModalOpen: Boolean
        get() = capturingAction != null || pendingConflict != null

    val scopeSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = KeyBindingScope.entries,
        initialSelected = KeyBindingScope.IN_MATCH,
        labelOf = { it.localizedLabel() },
        soundSink = soundSink,
        onSelected = { scope ->
            selectScope(scope)
        },
    )

    val resetAllButton = OutGameButton(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        labelProvider = { UiStrings.get("settings.keybindings.resetAll") },
        variant = OutGameButton.Variant.SECONDARY,
        soundSink = soundSink,
        onClick = {
            dismissCaptureAndConflict()
            val updated = settingsStore.update { it.copy(keyBindings = KeyBindings.DEFAULT) }
            statusNoticeKey = "settings.keybindings.resetDone"
            onBindingsChanged(updated)
        },
    )

    private val listActor = object : Actor() {
        private var dragPointer: Int = -1
        private var dragStartY: Float = 0f
        private var dragAccum: Float = 0f

        init {
            val selfList = this
            touchable = Touchable.enabled
            addListener(object : InputListener() {
                override fun mouseMoved(event: InputEvent, x: Float, y: Float): Boolean {
                    stage?.scrollFocus = selfList
                    updateHover(x, y)
                    return false
                }

                override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                    if (pointer == -1) {
                        hoveredRowIndex = -1
                        hoveredButtonKind = 0
                        conflictHoverBtn = 0
                    }
                }

                override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float): Boolean {
                    if (pendingConflict != null) return true
                    val delta = if (amountY > 0f) 1 else if (amountY < 0f) -1 else 0
                    if (delta != 0) {
                        scrollBy(delta)
                        return true
                    }
                    return false
                }

                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (button != Input.Buttons.LEFT) return false
                    val conflict = pendingConflict
                    if (conflict != null) {
                        when {
                            btnSwapRect.contains(x, y) -> confirmConflictSwap()
                            btnCancelRect.contains(x, y) -> cancelConflict()
                            !conflictRect.contains(x, y) -> cancelConflict()
                        }
                        return true
                    }
                    dragPointer = pointer
                    dragStartY = y
                    dragAccum = 0f
                    for (row in visibleRowRects) {
                        if (row.bindRect.contains(x, y)) {
                            beginCapture(row.action)
                            soundSink.play(ClientUiSoundCue.UI_CLICK)
                            return true
                        }
                        if (row.resetRect.contains(x, y)) {
                            val cur = settingsStore.effective.keyBindings
                            if (!cur.isDefault(row.action)) {
                                dismissCaptureAndConflict()
                                val updated = settingsStore.update { it.copy(keyBindings = it.keyBindings.resetAction(row.action)) }
                                statusNoticeKey = null
                                soundSink.play(ClientUiSoundCue.UI_CLICK)
                                onBindingsChanged(updated)
                            }
                            return true
                        }
                    }
                    return true
                }

                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (pointer != dragPointer || pendingConflict != null) return
                    val dy = y - dragStartY
                    dragStartY = y
                    dragAccum += dy
                    while (dragAccum >= ROW_HEIGHT) {
                        scrollBy(1)
                        dragAccum -= ROW_HEIGHT
                    }
                    while (dragAccum <= -ROW_HEIGHT) {
                        scrollBy(-1)
                        dragAccum += ROW_HEIGHT
                    }
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer == dragPointer) dragPointer = -1
                }
            })
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            drawListAndConflict(batch, parentAlpha)
        }
    }

    init {
        setTransform(false)
        addActor(scopeSegmented)
        addActor(resetAllButton)
        addActor(listActor)
    }

    fun selectScope(scope: KeyBindingScope) {
        if (activeScope == scope) return
        activeScope = scope
        scrollOffset = 0
        dismissCaptureAndConflict()
        scopeSegmented.setOptionsAndSelection(KeyBindingScope.entries, scope)
        rebuildVisibleRows()
    }

    fun beginCapture(action: KeyBindAction) {
        if (action.scope != activeScope) {
            selectScope(action.scope)
        }
        pendingConflict = null
        statusNoticeKey = null
        capturingAction = action
    }

    fun dismissCaptureAndConflict() {
        capturingAction = null
        pendingConflict = null
        conflictHoverBtn = 0
    }

    fun confirmConflictSwap() {
        val c = pendingConflict ?: return
        val res = settingsStore.effective.keyBindings.rebind(c.targetAction, c.candidate, swapOnConflict = true)
        pendingConflict = null
        capturingAction = null
        if (res is KeyRebindResult.Applied) {
            val updated = settingsStore.update { it.copy(keyBindings = res.bindings) }
            statusNoticeKey = "settings.keybindings.swapped"
            soundSink.play(ClientUiSoundCue.UI_CLICK)
            onBindingsChanged(updated)
        }
    }

    fun cancelConflict() {
        if (pendingConflict == null) return
        pendingConflict = null
        capturingAction = null
        soundSink.play(ClientUiSoundCue.UI_MODAL_CLOSE)
    }

    /**
     * Intercepts key events while capturing a new chord or showing the conflict swap modal.
     * Returns `true` when the key event was consumed.
     */
    fun handleKeyDown(
        keycode: Int,
        ctrlPressed: Boolean = isCtrlPressedNow(),
        shiftPressed: Boolean = isShiftPressedNow(),
        altPressed: Boolean = isAltPressedNow(),
    ): Boolean {
        if (!isVisible) return false
        if (pendingConflict != null) {
            when (keycode) {
                Input.Keys.ESCAPE, Input.Keys.BACK -> {
                    cancelConflict()
                    return true
                }
                Input.Keys.ENTER -> {
                    confirmConflictSwap()
                    return true
                }
                else -> return true
            }
        }
        val target = capturingAction ?: return false
        if (keycode == Input.Keys.ESCAPE || keycode == Input.Keys.BACK) {
            capturingAction = null
            statusNoticeKey = null
            soundSink.play(ClientUiSoundCue.UI_MODAL_CLOSE)
            return true
        }
        if (keycode in KeyChord.RESERVED_NON_PRIMARY_KEYS) {
            // Wait for non-modifier primary key (or reject reserved key)
            return true
        }
        if (keycode == Input.Keys.BACKSPACE && !ctrlPressed && !shiftPressed && !altPressed && target.allowUnbind &&
            target != KeyBindAction.JUMP_RECENT_ALERT
        ) {
            val res = settingsStore.effective.keyBindings.rebind(target, KeyChord.UNBOUND, swapOnConflict = false)
            capturingAction = null
            if (res is KeyRebindResult.Applied) {
                val updated = settingsStore.update { it.copy(keyBindings = res.bindings) }
                statusNoticeKey = null
                soundSink.play(ClientUiSoundCue.UI_CLICK)
                onBindingsChanged(updated)
            }
            return true
        }
        val candidate = KeyChord(keycode = keycode, ctrl = ctrlPressed, shift = shiftPressed, alt = altPressed)
        return applyCandidateChord(target, candidate)
    }

    internal fun applyCandidateChord(target: KeyBindAction, candidate: KeyChord): Boolean {
        val current = settingsStore.effective.keyBindings
        return when (val res = current.rebind(target, candidate, swapOnConflict = false)) {
            is KeyRebindResult.Applied -> {
                capturingAction = null
                pendingConflict = null
                statusNoticeKey = null
                val updated = settingsStore.update { it.copy(keyBindings = res.bindings) }
                soundSink.play(ClientUiSoundCue.UI_CLICK)
                onBindingsChanged(updated)
                true
            }
            is KeyRebindResult.Conflict -> {
                capturingAction = null
                pendingConflict = PendingConflict(target, res.conflictingAction, candidate)
                statusNoticeKey = null
                soundSink.play(ClientUiSoundCue.UI_MODAL_OPEN)
                true
            }
            KeyRebindResult.RejectedReserved -> {
                statusNoticeKey = "settings.keybindings.reserved"
                soundSink.play(ClientUiSoundCue.UI_ERROR)
                true
            }
        }
    }

    fun syncFromStore() {
        scopeSegmented.setOptionsAndSelection(KeyBindingScope.entries, activeScope)
        rebuildVisibleRows()
    }

    fun updatePanelBounds(x: Float, y: Float, w: Float, h: Float) {
        setBounds(x, y, w, h)
        val topBarH = 34f
        val resetW = 128f
        val scopeW = min(280f, (w - resetW - 12f).coerceAtLeast(140f))
        scopeSegmented.setBounds(0f, h - topBarH, scopeW, topBarH)
        resetAllButton.setBounds(w - resetW, h - topBarH, resetW, topBarH)
        val listH = (h - topBarH - 12f).coerceAtLeast(100f)
        listActor.setBounds(0f, 0f, w, listH)
        rebuildVisibleRows()
    }

    fun appendDrawnActions(out: MutableList<DrawnAction>) {
        if (!isVisible) return
        out += DrawnAction("keybind-scope", scopeSegmented, activeScope.localizedLabel(), enabled = true)
        out += DrawnAction("keybind-reset-all", resetAllButton, UiStrings.get("settings.keybindings.resetAll"), enabled = true)
    }

    private fun actionsInActiveScope(): List<KeyBindAction> = KeyBindAction.actionsForScope(activeScope)

    private fun visibleCapacity(): Int = max(1, ((listActor.height - HEADER_HINT_H - 8f) / ROW_HEIGHT).toInt())

    private fun scrollBy(delta: Int) {
        val total = actionsInActiveScope().size
        val maxScroll = (total - visibleCapacity()).coerceAtLeast(0)
        scrollOffset = (scrollOffset + delta).coerceIn(0, maxScroll)
        rebuildVisibleRows()
    }

    private fun rebuildVisibleRows() {
        visibleRowRects.clear()
        val actions = actionsInActiveScope()
        val cap = visibleCapacity()
        val maxScroll = (actions.size - cap).coerceAtLeast(0)
        scrollOffset = scrollOffset.coerceIn(0, maxScroll)
        val listW = listActor.width
        val listTop = listActor.height - HEADER_HINT_H
        val resetW = 64f
        val bindW = min(132f, (listW * 0.28f).coerceAtLeast(92f))
        val rightEdge = listW - 14f

        for (i in 0 until min(cap, actions.size - scrollOffset)) {
            val action = actions[scrollOffset + i]
            val rowTop = listTop - i * ROW_HEIGHT
            val rowY = rowTop - ROW_HEIGHT
            val btnH = 26f
            val btnY = rowY + (ROW_HEIGHT - btnH) * 0.5f
            val resetRect = Rectangle(rightEdge - resetW, btnY, resetW, btnH)
            val bindRect = Rectangle(resetRect.x - 8f - bindW, btnY, bindW, btnH)
            visibleRowRects += RowLayout(action, Rectangle(0f, rowY, listW - 10f, ROW_HEIGHT), bindRect, resetRect)
        }
    }

    private fun updateHover(x: Float, y: Float) {
        if (pendingConflict != null) {
            conflictHoverBtn = when {
                btnSwapRect.contains(x, y) -> 1
                btnCancelRect.contains(x, y) -> 2
                else -> 0
            }
            hoveredRowIndex = -1
            hoveredButtonKind = 0
            return
        }
        conflictHoverBtn = 0
        hoveredRowIndex = -1
        hoveredButtonKind = 0
        for (i in visibleRowRects.indices) {
            val row = visibleRowRects[i]
            if (row.rowRect.contains(x, y)) {
                hoveredRowIndex = i
                hoveredButtonKind = when {
                    row.bindRect.contains(x, y) -> 1
                    row.resetRect.contains(x, y) -> 2
                    else -> 0
                }
                break
            }
        }
    }

    private fun drawListAndConflict(batch: Batch, parentAlpha: Float) {
        val saved = batch.packedColor
        val theme = themeProvider.currentTheme()
        val colors = theme.colors
        val white = skin.getRegion("white")
        val bodyFont = fontsProvider()?.body ?: fallbackFontProvider()
        val smallFont = fontsProvider()?.small ?: bodyFont
        val monoFont = fontsProvider()?.countMono ?: bodyFont
        val bindings = settingsStore.effective.keyBindings

        val lx = listActor.x
        val ly = listActor.y
        val lw = listActor.width
        val lh = listActor.height

        // Panel background & hairline border
        OutGameDraw.fillRect(batch, white, lx, ly, lw, lh, colors.well, parentAlpha)
        OutGameDraw.strokeRect(batch, white, lx, ly, lw, lh, 1f, colors.hair, parentAlpha)

        // Hint / status header strip
        val hintText = when {
            capturingAction != null -> UiStrings.format(
                "settings.keybindings.capturePrompt",
                "ACTION" to capturingAction!!.localizedLabel(),
            )
            statusNoticeKey != null -> UiStrings.get(statusNoticeKey!!)
            else -> UiStrings.get("settings.keybindings.scopeHint")
        }
        val hintColor = if (capturingAction != null) colors.amber else colors.dim
        val ellipsizedHint = OutGameDraw.ellipsizeMiddle(smallFont, hintText, lw - 24f, glyphLayout)
        drawLeftText(batch, smallFont, ellipsizedHint, lx + 12f, ly + lh - HEADER_HINT_H * 0.5f, hintColor, parentAlpha)
        OutGameDraw.fillRect(batch, white, lx + 1f, ly + lh - HEADER_HINT_H, lw - 2f, 1f, colors.hair, parentAlpha)

        // Rows
        val conflictAction = pendingConflict?.conflictingAction
        val conflictTarget = pendingConflict?.targetAction
        for (i in visibleRowRects.indices) {
            val row = visibleRowRects[i]
            val rx = lx + row.rowRect.x
            val ry = ly + row.rowRect.y
            val isCapturing = row.action == capturingAction
            val isConflictHighlighted = row.action == conflictAction || row.action == conflictTarget
            val rowBg = when {
                isConflictHighlighted -> colors.amber
                isCapturing -> colors.solid
                i == hoveredRowIndex -> theme.outGame.hoverSoft
                i % 2 == 1 -> colors.cell
                else -> null
            }
            if (rowBg != null) {
                val bgAlpha = if (isConflictHighlighted) parentAlpha * 0.22f else parentAlpha
                OutGameDraw.fillRect(batch, white, rx + 1f, ry, row.rowRect.width - 1f, row.rowRect.height, rowBg, bgAlpha)
            }
            if (isCapturing || isConflictHighlighted) {
                OutGameDraw.fillRect(batch, white, rx + 1f, ry, 3f, row.rowRect.height, colors.amber, parentAlpha)
            }
            OutGameDraw.fillRect(batch, white, rx + 8f, ry, row.rowRect.width - 16f, 1f, colors.hair, parentAlpha * 0.6f)

            val labelColor = if (isConflictHighlighted || isCapturing) colors.amber else colors.text
            drawLeftText(batch, bodyFont, row.action.localizedLabel(), rx + 12f, ry + row.rowRect.height * 0.5f, labelColor, parentAlpha)

            // Keycap bind button
            val bx = lx + row.bindRect.x
            val by = ly + row.bindRect.y
            val bw = row.bindRect.width
            val bh = row.bindRect.height
            val bindHovered = i == hoveredRowIndex && hoveredButtonKind == 1
            val bindBg = when {
                isCapturing -> colors.rust
                isConflictHighlighted -> colors.amber
                bindHovered -> colors.solid
                else -> colors.cell
            }
            val bindBorder = when {
                isCapturing -> colors.boneHi
                isConflictHighlighted -> colors.amber
                !bindings.isDefault(row.action) -> colors.bone
                else -> colors.line
            }
            OutGameDraw.fillRect(batch, white, bx, by, bw, bh, bindBg, parentAlpha)
            OutGameDraw.strokeRect(batch, white, bx, by, bw, bh, 1f, bindBorder, parentAlpha)
            val isUnbound = bindings.chordOf(row.action).isUnbound
            val keyText = if (isCapturing) UiStrings.get("settings.keybindings.pressKey") else bindings.badgeOf(row.action)
            val keyFont = if (isCapturing || isUnbound) smallFont else monoFont
            val keyFg = if (isCapturing || isConflictHighlighted) colors.boneHi else colors.value
            drawCenteredText(batch, keyFont, keyText, bx + bw * 0.5f, by + bh * 0.5f, keyFg, parentAlpha)

            // Per-row Reset button
            val rstX = lx + row.resetRect.x
            val rstY = ly + row.resetRect.y
            val rstW = row.resetRect.width
            val rstH = row.resetRect.height
            val modified = !bindings.isDefault(row.action)
            val rstHovered = modified && i == hoveredRowIndex && hoveredButtonKind == 2
            OutGameDraw.fillRect(batch, white, rstX, rstY, rstW, rstH, if (rstHovered) colors.solid else colors.well, parentAlpha)
            OutGameDraw.strokeRect(batch, white, rstX, rstY, rstW, rstH, 1f, if (modified) colors.line else colors.hair, parentAlpha)
            drawCenteredText(
                batch, smallFont, UiStrings.get("settings.keybindings.resetOne"),
                rstX + rstW * 0.5f, rstY + rstH * 0.5f, if (modified) colors.text else colors.dim, parentAlpha,
            )
        }

        // Scrollbar thumb when list exceeds viewport
        val total = actionsInActiveScope().size
        val cap = visibleCapacity()
        if (total > cap) {
            val trackH = (lh - HEADER_HINT_H - 12f).coerceAtLeast(24f)
            val thumbH = (trackH * (cap.toFloat() / total.toFloat())).coerceIn(22f, trackH)
            val ratio = scrollOffset.toFloat() / (total - cap).coerceAtLeast(1).toFloat()
            val thumbY = ly + 6f + (trackH - thumbH) * (1f - ratio)
            OutGameDraw.fillRect(batch, white, lx + lw - 7f, ly + 6f, 4f, trackH, colors.hair, parentAlpha)
            OutGameDraw.fillRect(batch, white, lx + lw - 7f, thumbY, 4f, thumbH, colors.bone, parentAlpha)
        }

        // Same-scope conflict modal overlay
        val conflict = pendingConflict
        if (conflict != null) {
            OutGameDraw.fillRect(batch, white, lx, ly, lw, lh, colors.scrim, parentAlpha * 0.85f)
            val mw = min(460f, lw - 28f).roundToInt().toFloat()
            val mh = 168f
            val mx = ((lw - mw) * 0.5f).roundToInt().toFloat()
            val my = ((lh - mh) * 0.5f).roundToInt().toFloat()
            conflictRect.set(mx, my, mw, mh)
            OutGameDraw.fillRect(batch, white, lx + mx, ly + my, mw, mh, colors.solid, parentAlpha)
            OutGameDraw.strokeRect(batch, white, lx + mx, ly + my, mw, mh, 1f, colors.amber, parentAlpha)
            OutGameDraw.fillRect(batch, white, lx + mx, ly + my + mh - 3f, mw, 3f, colors.amber, parentAlpha)

            val title = UiStrings.get("settings.keybindings.conflictTitle")
            drawLeftText(batch, bodyFont, title, lx + mx + 16f, ly + my + mh - 24f, colors.amber, parentAlpha)

            val bodyMsg = UiStrings.format(
                "settings.keybindings.conflictBody",
                "KEY" to conflict.candidate.shortBadgeLabel(),
                "OTHER" to conflict.conflictingAction.localizedLabel(),
            )
            val wrappedLines = OutGameDraw.wrapTextCjk(smallFont, bodyMsg, mw - 32f, glyphLayout)
            wrappedLines.take(3).forEachIndexed { idx, line ->
                drawLeftText(batch, smallFont, line, lx + mx + 16f, ly + my + mh - 56f - idx * 20f, colors.text, parentAlpha)
            }

            val btnH = 32f
            val btnW = 136f
            val btnY = my + 16f
            btnCancelRect.set(mx + mw - 16f - btnW, btnY, btnW, btnH)
            btnSwapRect.set(btnCancelRect.x - 12f - btnW, btnY, btnW, btnH)

            OutGameDraw.fillRect(batch, white, lx + btnSwapRect.x, ly + btnSwapRect.y, btnW, btnH,
                if (conflictHoverBtn == 1) colors.rust else colors.amber, parentAlpha)
            OutGameDraw.strokeRect(batch, white, lx + btnSwapRect.x, ly + btnSwapRect.y, btnW, btnH, 1f, colors.boneHi, parentAlpha)
            drawCenteredText(batch, bodyFont, UiStrings.get("settings.keybindings.swapAction"),
                lx + btnSwapRect.x + btnW * 0.5f, ly + btnSwapRect.y + btnH * 0.5f, colors.ink, parentAlpha)

            OutGameDraw.fillRect(batch, white, lx + btnCancelRect.x, ly + btnCancelRect.y, btnW, btnH,
                if (conflictHoverBtn == 2) colors.cell else colors.well, parentAlpha)
            OutGameDraw.strokeRect(batch, white, lx + btnCancelRect.x, ly + btnCancelRect.y, btnW, btnH, 1f, colors.line, parentAlpha)
            drawCenteredText(batch, bodyFont, UiStrings.get("common.cancel"),
                lx + btnCancelRect.x + btnW * 0.5f, ly + btnCancelRect.y + btnH * 0.5f, colors.text, parentAlpha)
        }

        batch.packedColor = saved
    }

    private fun drawLeftText(
        batch: Batch,
        font: BitmapFont,
        text: String,
        x: Float,
        centerY: Float,
        color: com.badlogic.gdx.graphics.Color,
        alpha: Float,
    ) {
        glyphLayout.setText(font, text)
        val prev = font.color.cpy()
        font.setColor(color.r, color.g, color.b, color.a * alpha)
        font.draw(batch, text, x, centerY + glyphLayout.height * 0.5f)
        font.color = prev
    }

    private fun drawCenteredText(
        batch: Batch,
        font: BitmapFont,
        text: String,
        centerX: Float,
        centerY: Float,
        color: com.badlogic.gdx.graphics.Color,
        alpha: Float,
    ) {
        glyphLayout.setText(font, text)
        val prev = font.color.cpy()
        font.setColor(color.r, color.g, color.b, color.a * alpha)
        font.draw(batch, text, centerX - glyphLayout.width * 0.5f, centerY + glyphLayout.height * 0.5f)
        font.color = prev
    }

    private fun isCtrlPressedNow(): Boolean =
        Gdx.input != null && (Gdx.input.isKeyPressed(Input.Keys.CONTROL_LEFT) || Gdx.input.isKeyPressed(Input.Keys.CONTROL_RIGHT))

    private fun isShiftPressedNow(): Boolean =
        Gdx.input != null && (Gdx.input.isKeyPressed(Input.Keys.SHIFT_LEFT) || Gdx.input.isKeyPressed(Input.Keys.SHIFT_RIGHT))

    private fun isAltPressedNow(): Boolean =
        Gdx.input != null && (Gdx.input.isKeyPressed(Input.Keys.ALT_LEFT) || Gdx.input.isKeyPressed(Input.Keys.ALT_RIGHT))

    companion object {
        private const val HEADER_HINT_H: Float = 28f
        private const val ROW_HEIGHT: Float = 34f
    }
}
