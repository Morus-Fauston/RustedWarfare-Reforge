package com.rustedwarfare.reforge.client.hud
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
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import kotlin.math.ceil
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*

/**
 * Redesigned development-mode sandbox console docked bottom-center of the battlefield (HUD Spec §12).
 *
 * - Width: 460 ref units, centered over the battlefield (`(stageW - SIDEBAR_WIDTH) / 2 - 230`), bottom = 8.
 * - Top row: pick mode buttons (`生成` / `摧毁` / `调整生命` + repeat spawn).
 * - Middle row: dark well 30-tall monospace command TextField (keeps `sandbox-command-input` action ID).
 * - Bottom row: compact feedback/hint caption (`Esc 取消焦点，再按关闭 · 回车提交`).
 */
internal class HudSandboxConsole(
    private val skin: Skin,
    val field: TextField,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val onPickSpawnOnce: () -> Unit,
    private val onPickSpawnRepeat: () -> Unit,
    private val onPickDestroy: () -> Unit,
    private val onPickHealth: () -> Unit,
    private val themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
    private val touchControlsProvider: () -> Boolean = { false },
    private val onSubmitCommand: () -> Unit = {},
    private val onCloseConsole: () -> Unit = {},
) : Group() {
    private val colors: UiThemeColors get() = themeProvider.currentTheme().colors
    private val touchControls: Boolean get() = touchControlsProvider()
    private var appliedFieldTheme: UiTheme? = null

    private val glyphLayout = GlyphLayout()
    private val panelRect = Rectangle()
    private var language: UiLanguage = UiLanguage.ZH
    private var feedbackLines: List<String> = emptyList()

    private class PickChipActor(
        val actionId: String,
        val labelKey: String,
        private val onClick: () -> Unit,
    ) : Actor() {
        var hovered: Boolean = false
            private set
        private var capturedPtr: Int = -1

        init {
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (capturedPtr != -1 || button != Input.Buttons.LEFT) return false
                    capturedPtr = pointer
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != capturedPtr) return
                    capturedPtr = -1
                    if (button == Input.Buttons.LEFT && x in 0f..width && y in 0f..height && !event.isTouchFocusCancel) {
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

        fun resetPointer() {
            capturedPtr = -1
            hovered = false
        }
    }

    private val bgBlocker = Actor().apply {
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) = true
            override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float) = true
        })
    }

    private val pickButtons = listOf(
        PickChipActor("sandbox-pick-spawn", "pick.spawn", onPickSpawnOnce),
        PickChipActor("sandbox-pick-destroy", "pick.destroy", onPickDestroy),
        PickChipActor("sandbox-pick-health", "pick.health", onPickHealth),
        PickChipActor("sandbox-pick-repeat", "pick.repeat", onPickSpawnRepeat),
    )
    private val btnTouchRun = PickChipActor("sandbox-command-run", "touch.consoleRun", onSubmitCommand)
    private val btnTouchClose = PickChipActor("sandbox-command-close", "close", onCloseConsole)

    init {
        isVisible = false
        isTransform = false
        touchable = Touchable.childrenOnly
        addActor(bgBlocker)
        pickButtons.forEach(::addActor)
        addActor(btnTouchRun)
        addActor(btnTouchClose)
        addActor(field)
    }

    fun update(
        open: Boolean,
        stageWidth: Float,
        stageHeight: Float,
        feedback: String,
        lang: UiLanguage,
    ) {
        language = lang
        feedbackLines = parseFeedbackLines(feedback)
        isVisible = open
        if (!open) {
            panelRect.set(0f, 0f, 0f, 0f)
            pickButtons.forEach { it.resetPointer() }
            btnTouchRun.resetPointer()
            btnTouchClose.resetPointer()
            btnTouchRun.isVisible = false
            btnTouchRun.touchable = Touchable.disabled
            btnTouchClose.isVisible = false
            btnTouchClose.touchable = Touchable.disabled
            return
        }

        relayout(stageWidth, stageHeight)
    }

    fun relayout(stageWidth: Float, stageHeight: Float) {
        if (!isVisible) return
        val curTouch = touchControls
        val pickH = if (curTouch) TOUCH_PICK_H else PICK_H
        val inputH = if (curTouch) TOUCH_INPUT_H else INPUT_H
        val rect = computePanelRect(stageWidth, feedbackLineCount = feedbackLines.size, touchControls = curTouch)
        val x = rect.x
        val y = rect.y
        val w = rect.width
        val h = rect.height
        panelRect.set(rect)
        setBounds(0f, 0f, stageWidth, stageHeight)

        bgBlocker.setBounds(x, y, w, h)

        val innerX = x + PAD
        val innerW = w - PAD * 2f
        val topY = y + h - PAD

        // Top pick chips row
        val chipFont = bodyFont()
        var px = innerX
        val pickY = topY - pickH
        val closeW = if (curTouch) 36f else 0f
        val chipsMaxRight = if (curTouch) (innerX + innerW - closeW - 6f) else (innerX + innerW)
        for (btn in pickButtons) {
            val label = labelFor(btn.labelKey, language)
            glyphLayout.setText(chipFont, label)
            val bw = ceil(glyphLayout.width + 20f).coerceAtLeast(52f)
            val clampedW = bw.coerceAtMost((chipsMaxRight - px).coerceAtLeast(36f))
            btn.setBounds(px, pickY, clampedW, pickH)
            px += clampedW + 5f
        }
        if (curTouch) {
            btnTouchClose.setBounds(innerX + innerW - closeW, pickY, closeW, pickH)
            btnTouchClose.isVisible = true
            btnTouchClose.touchable = Touchable.enabled
        } else {
            btnTouchClose.isVisible = false
            btnTouchClose.touchable = Touchable.disabled
            btnTouchClose.setBounds(0f, 0f, 0f, 0f)
        }

        // Middle command TextField (styled with dark well background + monospace font)
        val inputY = pickY - GAP - inputH
        syncFieldStyle()
        if (curTouch) {
            val runW = 60f
            field.setBounds(innerX, inputY, (innerW - runW - 6f).coerceAtLeast(120f), inputH)
            btnTouchRun.setBounds(innerX + innerW - runW, inputY, runW, inputH)
            btnTouchRun.isVisible = true
            btnTouchRun.touchable = Touchable.enabled
        } else {
            field.setBounds(innerX, inputY, innerW, inputH)
            btnTouchRun.isVisible = false
            btnTouchRun.touchable = Touchable.disabled
            btnTouchRun.setBounds(0f, 0f, 0f, 0f)
        }
    }

    fun containsPoint(stageX: Float, stageY: Float): Boolean =
        isVisible && panelRect.contains(stageX, stageY)

    fun drawnActions(): List<DrawnAction> {
        if (!isVisible) return emptyList()
        val list = mutableListOf<DrawnAction>()
        list += DrawnAction("sandbox-command-input", field, field.text, enabled = true)
        for (btn in pickButtons) {
            list += DrawnAction(btn.actionId, btn, labelFor(btn.labelKey, language), enabled = true)
        }
        if (touchControls && btnTouchRun.isVisible) {
            list += DrawnAction(btnTouchRun.actionId, btnTouchRun, labelFor(btnTouchRun.labelKey, language), enabled = true)
        }
        if (touchControls && btnTouchClose.isVisible) {
            list += DrawnAction(btnTouchClose.actionId, btnTouchClose, "×", enabled = true)
        }
        return list
    }

    private fun syncFieldStyle() {
        val mono = monoFont()
        val currentStyle = field.style
        val activeTheme = themeProvider.currentTheme()
        if (currentStyle.font !== mono || appliedFieldTheme != activeTheme) {
            appliedFieldTheme = activeTheme
            val style = TextField.TextFieldStyle(currentStyle).apply {
                font = mono
                fontColor = colors.text
                focusedFontColor = colors.text
                messageFont = mono
                messageFontColor = colors.dim
                background = skin.newDrawable("white", colors.well)
                focusedBackground = skin.newDrawable("white", colors.well)
                cursor = skin.newDrawable("white", colors.value)
                selection = skin.newDrawable("white", colors.cell)
            }
            style.background?.leftWidth = 8f
            style.background?.rightWidth = 8f
            style.focusedBackground?.leftWidth = 8f
            style.focusedBackground?.rightWidth = 8f
            field.style = style
        }
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        if (!isVisible) return
        val white = skin.getRegion("white")
        val orig = batch.packedColor
        val alpha = parentAlpha * color.a

        // Outer panel box (#252A2E solid + #727B81 border)
        fillRect(batch, white, panelRect.x, panelRect.y, panelRect.width, panelRect.height, colors.solid, alpha)
        strokeRect(batch, white, panelRect.x, panelRect.y, panelRect.width, panelRect.height, colors.popupBorder, alpha)

        // Pick mode chips
        val chipFont = bodyFont()
        for (btn in pickButtons) {
            val bg = if (btn.hovered) colors.consoleCellHover else colors.cell
            fillRect(batch, white, btn.x, btn.y, btn.width, btn.height, bg, alpha)
            drawTextCenter(batch, chipFont, labelFor(btn.labelKey, language), btn.x + btn.width * 0.5f, btn.y + btn.height * 0.5f, colors.text, alpha)
        }
        if (touchControls && btnTouchClose.isVisible) {
            fillRect(batch, white, btnTouchClose.x, btnTouchClose.y, btnTouchClose.width, btnTouchClose.height, colors.cell, alpha)
            strokeRect(batch, white, btnTouchClose.x, btnTouchClose.y, btnTouchClose.width, btnTouchClose.height, colors.line, alpha)
            drawTextCenter(batch, chipFont, "×", btnTouchClose.x + btnTouchClose.width * 0.5f, btnTouchClose.y + btnTouchClose.height * 0.5f, colors.text, alpha)
        }
        if (touchControls && btnTouchRun.isVisible) {
            fillRect(batch, white, btnTouchRun.x, btnTouchRun.y, btnTouchRun.width, btnTouchRun.height, colors.bone, alpha)
            strokeRect(batch, white, btnTouchRun.x, btnTouchRun.y, btnTouchRun.width, btnTouchRun.height, colors.line, alpha)
            drawTextCenter(batch, chipFont, labelFor(btnTouchRun.labelKey, language), btnTouchRun.x + btnTouchRun.width * 0.5f, btnTouchRun.y + btnTouchRun.height * 0.5f, colors.ink, alpha)
        }

        // Draw TextField (via super.draw) and stroke its well border
        super.draw(batch, parentAlpha)
        strokeRect(batch, white, field.x, field.y, field.width, field.height, colors.line, alpha)

        // Feedback lines (optional, multiline-safe) & footnote
        val innerX = panelRect.x + PAD
        if (feedbackLines.isNotEmpty()) {
            val fbFont = smallFont()
            var lineTopCenterY = panelRect.y + PAD + FOOT_H + 4f + feedbackLines.size * FEEDBACK_H - FEEDBACK_H * 0.5f
            for (line in feedbackLines) {
                drawTextLeft(batch, fbFont, line, innerX, lineTopCenterY, colors.value, alpha)
                lineTopCenterY -= FEEDBACK_H
            }
        }
        val footKey = if (touchControls) "touch.consoleHint" else "escClose"
        drawTextLeft(batch, smallFont(), UiStrings.get(footKey, language), innerX, panelRect.y + PAD + FOOT_H * 0.5f, colors.dim, alpha)

        batch.packedColor = orig
    }

    private fun labelFor(key: String, lang: UiLanguage): String = UiStrings.get(key, lang)

    private fun bodyFont(): BitmapFont = fontsProvider()?.command ?: fallbackFontProvider()
    private fun monoFont(): BitmapFont = fontsProvider()?.countMono ?: fallbackFontProvider()
    private fun smallFont(): BitmapFont = fontsProvider()?.small ?: fallbackFontProvider()

    private fun fillRect(batch: Batch, white: TextureRegion, x: Float, y: Float, w: Float, h: Float, c: Color, alpha: Float) {
        if (w <= 0f || h <= 0f) return
        batch.setColor(c.r, c.g, c.b, c.a * alpha)
        batch.draw(white, x, y, w, h)
    }

    private fun strokeRect(batch: Batch, white: TextureRegion, x: Float, y: Float, w: Float, h: Float, c: Color, alpha: Float) {
        fillRect(batch, white, x, y + h - 1f, w, 1f, c, alpha)
        fillRect(batch, white, x, y, w, 1f, c, alpha)
        fillRect(batch, white, x, y, 1f, h, c, alpha)
        fillRect(batch, white, x + w - 1f, y, 1f, h, c, alpha)
    }

    private fun drawTextLeft(batch: Batch, font: BitmapFont, text: String, x: Float, centerY: Float, c: Color, alpha: Float) {
        if (text.isEmpty()) return
        font.setColor(c.r, c.g, c.b, c.a * alpha)
        glyphLayout.setText(font, text, 0, text.length, font.color, panelRect.width - PAD * 2, com.badlogic.gdx.utils.Align.left, false, "...")
        font.draw(batch, glyphLayout, x, centerY + glyphLayout.height * 0.5f)
        font.setColor(1f, 1f, 1f, 1f)
    }

    private fun drawTextCenter(batch: Batch, font: BitmapFont, text: String, centerX: Float, centerY: Float, c: Color, alpha: Float) {
        if (text.isEmpty()) return
        glyphLayout.setText(font, text)
        font.setColor(c.r, c.g, c.b, c.a * alpha)
        font.draw(batch, text, centerX - glyphLayout.width * 0.5f, centerY + glyphLayout.height * 0.5f)
        font.setColor(1f, 1f, 1f, 1f)
    }

    companion object {
        const val CONSOLE_WIDTH: Float = 460f
        val PICK_ACTION_IDS: List<String> = listOf(
            "sandbox-pick-spawn",
            "sandbox-pick-destroy",
            "sandbox-pick-health",
            "sandbox-pick-repeat",
        )
        const val COMMAND_INPUT_ACTION_ID: String = "sandbox-command-input"

        /** True when the given keycode opens the sandbox console on desktop (`/` or numpad `/`). */
        fun isConsoleOpenKey(keycode: Int): Boolean =
            keycode == Input.Keys.SLASH || keycode == Input.Keys.NUMPAD_DIVIDE

        /** True when a typed character opens the sandbox console (`/` or Chinese IME `、`). */
        fun isConsoleOpenChar(character: Char): Boolean =
            character == '/' || character == '、'

        /** Shared eligibility check for opening the sandbox console (allowed while match is paused; touch unlocked in `UI-P006-005`). */
        fun canOpenConsole(
            development: Boolean,
            commandConsoleOpen: Boolean,
            appPaused: Boolean,
            loading: Boolean,
            hudMenuOpen: Boolean,
            @Suppress("UNUSED_PARAMETER") touchControls: Boolean,
            canDeploy: Boolean,
            textFieldFocused: Boolean,
            matchDeveloperMode: Boolean = false,
            claimedByExplicitBinding: Boolean = false,
        ): Boolean = (development || matchDeveloperMode) && !commandConsoleOpen && !appPaused && !loading &&
            !hudMenuOpen && canDeploy && !textFieldFocused && !claimedByExplicitBinding

        fun parseFeedbackLines(feedback: String): List<String> =
            feedback.lineSequence().map { it.trimEnd() }.filter { it.isNotEmpty() }.take(MAX_FEEDBACK_LINES).toList()

        fun computePanelRect(stageWidth: Float, hasFeedback: Boolean, touchControls: Boolean = false): Rectangle =
            computePanelRect(stageWidth, feedbackLineCount = if (hasFeedback) 1 else 0, touchControls = touchControls)

        fun computePanelRect(stageWidth: Float, feedbackLineCount: Int, touchControls: Boolean = false): Rectangle {
            val lines = feedbackLineCount.coerceIn(0, MAX_FEEDBACK_LINES)
            val bfWidth = (stageWidth - UiTokens.SIDEBAR_WIDTH).coerceAtLeast(320f)
            val w = CONSOLE_WIDTH.coerceAtMost(bfWidth - 16f)
            val pickH = if (touchControls) TOUCH_PICK_H else PICK_H
            val inputH = if (touchControls) TOUCH_INPUT_H else INPUT_H
            val feedbackBlockH = if (lines > 0) (lines * FEEDBACK_H + 4f) else 0f
            val h = PAD * 2f + pickH + GAP + inputH + GAP + FOOT_H + feedbackBlockH
            val x = ((bfWidth - w) * 0.5f).coerceAtLeast(UiTokens.SCREEN_MARGIN)
            val y = if (touchControls) 94f else UiTokens.SCREEN_MARGIN
            return Rectangle(x, y, w, h)
        }
        private const val PAD: Float = 8f
        private const val GAP: Float = 6f
        private const val PICK_H: Float = 26f
        private const val TOUCH_PICK_H: Float = 34f
        private const val INPUT_H: Float = 30f
        private const val TOUCH_INPUT_H: Float = 36f
        private const val FOOT_H: Float = 15f
        private const val FEEDBACK_H: Float = 15f
        private const val MAX_FEEDBACK_LINES: Int = 8
    }
}
