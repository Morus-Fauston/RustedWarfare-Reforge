package com.rustedwarfare.reforge.client.outgame

import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.assets.ModLoadJournal
import com.rustedwarfare.reforge.client.assets.UiStrings

internal class SafeRecoveryModal(private val screen: BootstrapScreen) : InputAdapter() {
    private var items: List<ModLoadJournal.Item>? = null
    val active get() = items != null
    private val measure = GlyphLayout()
    private val savedFont = Color()
    private val point = Vector2()
    private val close = Rectangle()
    internal val review = Rectangle()
    private val prev = Rectangle()
    private val next = Rectangle()
    private var pressed: Rectangle? = null
    private var reviewFocused = true
    private var page = 0
    private var pages = 1

    fun show(packs: List<ModLoadJournal.Item>) {
        screen.cancelStageFocusAndDropdownsInternal()
        reviewFocused = true
        items = packs
        page = 0
    }

    private fun hit(x: Int, y: Int): Rectangle? {
        screen.viewport.unproject(point.set(x.toFloat(), y.toFloat()))
        return when {
            review.contains(point) -> review
            close.contains(point) -> close
            pages > 1 && prev.contains(point) -> prev
            pages > 1 && next.contains(point) -> next
            else -> null
        }
    }

    override fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (active && pointer == 0 && button == Input.Buttons.LEFT) pressed = hit(screenX, screenY)
        return active
    }

    override fun touchUp(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (!active) return false
        if (pointer != 0 || button != Input.Buttons.LEFT) return true
        val target = pressed
        pressed = null
        if (target != null && target === hit(screenX, screenY)) activate(target)
        return true
    }

    private fun activate(target: Rectangle) {
        when (target) {
            prev -> advance(-1)
            next -> advance(1)
            close -> items = null
            review -> {
                items = null
                screen.openSettingsPage(BootstrapScreen.StartupPage.CONTENT)
                screen.settingsScreen.selectCategory(SettingsCategory.CONTENT_PACKS)
                screen.settingsScreen.refreshPackLists()
            }
        }
    }

    private fun advance(delta: Int) { page = (page + delta).coerceIn(0, pages - 1) }
    override fun touchCancelled(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        pressed = null
        return active
    }
    override fun touchDragged(screenX: Int, screenY: Int, pointer: Int) = active
    override fun mouseMoved(screenX: Int, screenY: Int) = active
    override fun keyTyped(character: Char) = active
    override fun keyUp(keycode: Int) = active
    override fun scrolled(amountX: Float, amountY: Float): Boolean {
        if (active) advance(amountY.toInt())
        return active
    }
    override fun keyDown(keycode: Int): Boolean {
        if (!active) return false
        when (keycode) {
            Input.Keys.ESCAPE, Input.Keys.BACK, Input.Keys.BUTTON_B -> items = null
            Input.Keys.TAB, Input.Keys.DPAD_LEFT, Input.Keys.DPAD_RIGHT -> reviewFocused = !reviewFocused
            Input.Keys.ENTER, Input.Keys.NUMPAD_ENTER, Input.Keys.SPACE,
            Input.Keys.DPAD_CENTER, Input.Keys.BUTTON_A -> activate(if (reviewFocused) review else close)
            Input.Keys.PAGE_UP, Input.Keys.DPAD_UP -> advance(-1)
            Input.Keys.PAGE_DOWN, Input.Keys.DPAD_DOWN -> advance(1)
        }
        return true
    }

    private val theme get() = screen.currentUiTheme
    private val amber get() = theme.colors.boneHi
    private val surface get() = theme.colors.solid
    private val ink get() = theme.colors.well
    private val dim get() = theme.colors.dim
    private val shade get() = theme.outGame.modalScrim

    fun draw() {
        val packs = items ?: return
        val viewport = screen.viewport
        val batch = screen.batch
        val white = screen.skin.getRegion("white")
        val fonts = screen.themeController.fontSet
        val body = fonts?.body ?: screen.hostPort.fallbackFont()
        val heading = fonts?.sectionTitle ?: body
        val w = minOf(764f, viewport.worldWidth - 32f)
        val h = minOf(432f, viewport.worldHeight - 24f)
        val x = (viewport.worldWidth - w) / 2f
        val y = (viewport.worldHeight - h) / 2f
        val top = y + h
        val left = x + 28f
        val inner = w - 56f
        val line = maxOf(34f, body.lineHeight + 9f)
        val capacity = ((h - 254f) / line).toInt().coerceAtLeast(1)
        pages = ((packs.size + capacity - 1) / capacity).coerceAtLeast(1)
        advance(0)
        close.set(left, y + 22f, inner * .32f, 48f)
        review.set(left + close.width + 14f, close.y, inner - close.width - 14f, close.height)
        next.set(left + inner - 44f, top - 164f, 44f, 34f)
        prev.set(next.x - 50f, next.y, 44f, 34f)
        fun fill(px: Float, py: Float, pw: Float, ph: Float, color: Color) =
            OutGameDraw.fillRect(batch, white, px, py, pw, ph, color, 1f)
        fun text(font: BitmapFont, value: String, px: Float, cy: Float, width: Float, color: Color, center: Boolean = false) {
            val saved = savedFont.set(font.color)
            font.color = color
            measure.setText(font, OutGameDraw.ellipsizeMiddle(font, value, width, measure))
            font.draw(batch, measure, if (center) px + (width - measure.width) / 2f else px, cy + measure.height / 2)
            font.color = saved
        }
        fun button(r: Rectangle, title: String, primary: Boolean = false) {
            fill(r.x, r.y, r.width, r.height, if (primary) theme.outGame.primaryBg else ink)
            OutGameDraw.strokeRect(batch, white, r.x, r.y, r.width, r.height, 1f, if (primary) theme.colors.rust else theme.colors.line, 1f)
            text(fonts?.tooltipTitle ?: body, title, r.x + 6f, r.y + r.height / 2, r.width - 12f,
                if (primary) theme.outGame.primaryFg else theme.colors.text, true)
        }
        viewport.apply()
        batch.projectionMatrix = viewport.camera.combined
        batch.begin()
        val packed = batch.packedColor
        fill(0f, 0f, viewport.worldWidth, viewport.worldHeight, shade)
        fill(x, y, w, h, surface)
        com.rustedwarfare.reforge.client.ConstructivistChrome.ruler(batch, white, x, top, w, theme)
        fill(left, top - 54f, 30f, 30f, amber)
        text(heading, "!", left, top - 39f, 30f, ink, true)
        text(heading, UiStrings.get("recovery.title"), left + 44f, top - 39f, inner - 44f, theme.colors.text)
        text(body, UiStrings.get("recovery.detail"), left, top - 80f, inner, theme.colors.text)
        text(body, UiStrings.get("recovery.hint"), left, top - 108f, inner, dim)
        val count = if (pages > 1) "    ${page + 1} / $pages" else "    ${packs.size}"
        text(body, UiStrings.get("recovery.list") + count, left, top - 147f, inner - 104f, amber)
        if (pages > 1) {
            button(prev, "<")
            button(next, ">")
        }
        fill(left, y + 88f, inner, h - 258f, ink)
        if (packs.isEmpty()) text(body, UiStrings.get("recovery.empty"), left + 16f, top - 191f, inner - 32f, dim)
        for (i in 0 until capacity) {
            val index = page * capacity + i
            val item = packs.getOrNull(index) ?: break
            val cy = top - 171f - (i + .5f) * line
            val name = if (item.title == item.id) item.id else "${item.title}    /    ${item.id}"
            text(body, (index + 1).toString().padStart(2, '0'), left + 16f, cy, 46f, amber)
            text(body, name.filterNot { it.isISOControl() }, left + 66f, cy, inner - 82f, theme.colors.text)
        }
        button(close, UiStrings.get("recovery.close"), !reviewFocused)
        button(review, UiStrings.get("recovery.open"), reviewFocused)
        batch.packedColor = packed
        batch.end()
    }
}
