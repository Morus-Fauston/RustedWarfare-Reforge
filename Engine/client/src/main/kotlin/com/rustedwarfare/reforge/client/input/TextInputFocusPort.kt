package com.rustedwarfare.reforge.client.input

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input.Keys
import com.badlogic.gdx.InputMultiplexer
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.math.Vector3
import com.badlogic.gdx.scenes.scene2d.utils.Drawable
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.scenes.scene2d.utils.FocusListener
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.UserSettings.DisplayMode
import kotlin.math.roundToInt

/** Stage coordinates are bottom-up. Native IMEs expect client pixels from the top left. */
internal class TextInputFocusPort(private val host: BootstrapScreen) : InputMultiplexer() {
    private val point = Vector2()
    private val bottom = Vector2()
    private val glyph = GlyphLayout()
    private var owner: Any? = null
    private var deleting: Any? = null
    private var nextDelete = 0f
    private var alt = 0
    private var toggleKey: Int? = null
    private var applied: DisplayMode? = null
    private var stage: Stage? = null
    private var suppressEnter = false

    fun install() {
        val chain = Gdx.input?.inputProcessor as? InputMultiplexer ?: return
        if (chain === this) return
        setProcessors(chain.processors)
        stage = host.stage
        host.stage.root.addCaptureListener(object : FocusListener() {
            override fun keyboardFocusChanged(event: FocusEvent, actor: Actor, focused: Boolean) {
                if (actor is TextField) sync(if (focused) actor else null)
            }
        })
        Gdx.input.inputProcessor = this
        sync()
    }

    fun resetKeys() {
        alt = 0
        toggleKey = null
        suppressEnter = false
        deleting = null
    }

    fun suspendEditing() {
        resetKeys()
        host.encyclopedia.focus(false)
        host.replayControls.menu?.renameDialog?.editing = false
        host.inGameScreen.closeCommandConsole(host.launchCoordinator.generation)
        sync(null)
    }

    fun applyDisplay() {
        val window = host.desktopWindow ?: return
        val store = host.effectiveSettingsStore
        val mode = store.effective.displayMode
        if (applied == mode) return
        applied = mode
        resetKeys()
        host.inGameScreen.cancelInput(host.launchCoordinator.generation)
        val actual = window.switchTo(mode)
        applied = actual
        if (actual != mode) store.update { it.withDisplayMode(actual) }
        if (host.outGameShell.screensInitialized) host.settingsScreen.sectionControls.displayMode.setSelectedSilently(actual)
        host.resize(Gdx.graphics.width, Gdx.graphics.height)
    }

    private var cursorStyle: TextField.TextFieldStyle? = null
    private var originalStyle: TextField.TextFieldStyle? = null
    private var measuredAt = -1
    private var measuredText: String? = null

    // Measure the actual scrolled cursor, including the font's kerning and Scene2D transforms.
    // Copy the style so that a shared Skin never retains a reference to the current field.
    private fun observeCursor(field: TextField) {
        val current = field.style
        val cursor = current.cursor ?: return
        if (cursor === cursorStyle?.cursor) {
            // Font rebuilds may copy the previous style, including the existing cursor delegate.
            originalStyle = TextField.TextFieldStyle(current).also { it.cursor = originalStyle?.cursor }
            cursorStyle = current
            measuredAt = -1
            return
        }
        val style = current
        val position = Vector3()
        val tracked = TextField.TextFieldStyle(style)
        tracked.cursor = object : Drawable by cursor {
            override fun draw(batch: Batch, x: Float, y: Float, width: Float, height: Float) {
                cursor.draw(batch, x, y, width, height)
                if (owner !== field) return
                position.set(x, y + height, 0f).mul(batch.transformMatrix)
                report(position.x, position.y, height)
                measuredAt = field.cursorPosition
                measuredText = field.text
            }
        }
        originalStyle = style
        cursorStyle = tracked
        field.style = tracked
        measuredAt = -1
    }

    private fun current(): Any? {
        if (host.paused || stage == null) return null
        if (host.encyclopedia.active) return host.encyclopedia.takeIf { it.search }
        if (host.replayControls.open) return host.replayControls.menu?.renameDialog?.takeIf { it.editing }
        val field = stage?.keyboardFocus as? TextField ?: return null
        var node: Actor? = field
        while (node != null) {
            if (!node.isVisible) return null
            node = node.parent
        }
        return field.takeIf { !it.isDisabled && it.stage === stage }
    }

    fun sync(target: Any? = current()) {
        if (owner !== target) {
            deleting = null
            val previous = owner as? TextField
            if (previous != null && previous.style === cursorStyle) previous.style = originalStyle
            cursorStyle = null
            originalStyle = null
            measuredText = null
            owner = target
            if (host.isAndroidPlatform) Gdx.input?.setOnscreenKeyboardVisible(target != null)
        }
        val window = host.desktopWindow ?: return
        when (target) {
            null -> window.focus(false, 0, 0, 0)
            is TextField -> {
                if (target.style !== cursorStyle) observeCursor(target)
                if (measuredAt == target.cursorPosition && measuredText == target.text) return
                val style = target.style
                val font = style.font
                val bg = style.focusedBackground ?: style.background
                val start = bg?.leftWidth ?: 0f
                val end = (target.width - (bg?.rightWidth ?: 0f)).coerceAtLeast(start)
                glyph.setText(font, target.text, 0, target.cursorPosition, font.color, 0f, 0, false, null)
                val height = font.lineHeight.coerceAtMost(target.height)
                target.localToStageCoordinates(point.set((start + glyph.width).coerceAtMost(end), (target.height + height) / 2))
                report(point.x, point.y, height)
            }
            else -> window.focus(true, 0, 0, 0)
        }
    }

    /** Tail scrolling and the visible cursor share the same measurement. */
    fun editLine(text: String, x: Float, center: Float, width: Float, font: BitmapFont, scale: Float = 1f): String {
        var start = 0
        glyph.setText(font, text)
        while (glyph.width > width - 12f && start < text.length) {
            glyph.setText(font, text, ++start, text.length, font.color, 0f, 0, false, null)
        }
        report((x + glyph.width) * scale, (center + font.lineHeight / 2) * scale, font.lineHeight * scale)
        return text.substring(start) + "|"
    }

    private fun report(x: Float, y: Float, h: Float) {
        val window = host.desktopWindow ?: return
        val view = stage ?: return
        view.stageToScreenCoordinates(point.set(x, y))
        view.stageToScreenCoordinates(bottom.set(x, y - h))
        window.focus(true, point.x.roundToInt(), point.y.roundToInt(), (bottom.y - point.y).roundToInt())
    }

    fun tick(dt: Float) {
        if (stage?.keyboardFocus is TextField && current() !is TextField) stage?.keyboardFocus = null
        sync()
        if (deleting != null && owner === deleting) {
            nextDelete -= dt.coerceIn(0f, 0.25f)
            while (nextDelete <= 0f && deleting != null) {
                super.keyTyped('\b')
                nextDelete += 0.05f
                sync()
            }
        }
    }

    private fun blur() {
        host.encyclopedia.focus(false)
        host.replayControls.menu?.renameDialog?.editing = false
        stage?.keyboardFocus = null
        sync()
    }

    override fun keyDown(keycode: Int): Boolean {
        if (keycode == Keys.ALT_LEFT) alt = alt or 1
        if (keycode == Keys.ALT_RIGHT) alt = alt or 2
        val enter = keycode == Keys.ENTER || keycode == Keys.NUMPAD_ENTER
        if (host.desktopWindow != null && (keycode == Keys.F11 || enter && alt != 0 || keycode == toggleKey)) {
            if (toggleKey == null) {
                host.effectiveSettingsStore.update { it.toggleDisplay() }
                applyDisplay()
                toggleKey = keycode
                suppressEnter = enter
            }
            return true
        }
        sync()
        if (owner != null) {
            if (keycode == Keys.ESCAPE || keycode == Keys.BACK) {
                blur()
                return true
            }
            if (keycode == Keys.BACKSPACE) {
                if (deleting == null) {
                    deleting = owner
                    nextDelete = 0.38f
                    super.keyTyped('\b')
                    sync()
                }
                return true
            }
        }
        val handled = super.keyDown(keycode)
        sync()
        return handled
    }

    override fun keyUp(keycode: Int): Boolean {
        when (keycode) {
            Keys.ALT_LEFT -> alt = alt and 2
            Keys.ALT_RIGHT -> alt = alt and 1
            Keys.BACKSPACE -> deleting = null
        }
        if (keycode == toggleKey) {
            toggleKey = null
            suppressEnter = false
            return true
        }
        return super.keyUp(keycode)
    }

    override fun keyTyped(character: Char): Boolean {
        val enter = character == '\r' || character == '\n'
        if (enter && suppressEnter || character == '\b' && deleting != null) return true
        val field = current() as? TextField
        val handled = super.keyTyped(character)
        if (enter && field != null && current() === field) blur() else sync()
        return handled
    }

    override fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        val view = stage
        val field = current() as? TextField
        if (view != null && field != null && pointer == 0) {
            view.screenToStageCoordinates(point.set(screenX.toFloat(), screenY.toFloat()))
            if (view.hit(point.x, point.y, true) !== field) blur()
        }
        return super.touchDown(screenX, screenY, pointer, button).also { sync() }
    }

    override fun touchUp(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean =
        super.touchUp(screenX, screenY, pointer, button).also { sync() }
}
