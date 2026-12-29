package com.rustedwarfare.reforge.client.outgame

import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.core.sim.script.ScriptHazard
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue

/** The file worker retains ownership of the incoming tree. Only a fresh left-button tap may publish it. */
internal class MapHazardConfirmModal(private val screen: BootstrapScreen) : InputAdapter(), AutoCloseable {
    private enum class Mode { IMPORT, SELECT, DETAILS }
    private class Request(val items: List<ScriptHazard>, val mode: Mode, val respond: (Boolean) -> Unit)
    private val queue = ConcurrentLinkedQueue<Request>()
    private var current: Request? = null
    private var closed = false
    private val cancel = Rectangle()
    private val approve = Rectangle()
    private val previous = Rectangle()
    private val next = Rectangle()
    private val point = Vector2()
    private var pressed: Rectangle? = null
    private var page = 0
    private var pages = 1
    private var drawn = false
    private var wrapWidth = -1f
    private val rows = ArrayList<Pair<String, Boolean>>()
    private val background = Color.valueOf("151D23")
    private val well = Color.valueOf("0B1116")
    private val amber = Color.valueOf("FFB652")
    private val accent = Color.valueOf("F46736")
    private val text = Color.valueOf("DAE3EA")
    private val muted = Color.valueOf("94A6B4")
    private val shade = Color(0.01f, 0.025f, 0.045f, .8f)
    private val measure = GlyphLayout()
    internal val active get() = current != null

    @Synchronized private fun offer(request: Request) {
        if (closed) request.respond(false) else queue.offer(request)
    }

    fun awaitImport(items: List<ScriptHazard>): Boolean {
        val decision = CompletableFuture<Boolean>()
        offer(Request(items, Mode.IMPORT) { decision.complete(it) })
        return decision.get()
    }

    fun details(entry: MapPickerEntry) {
        if (entry.hazards.isNotEmpty()) offer(Request(entry.hazards, Mode.DETAILS) {})
    }

    fun select(entry: MapPickerEntry, commit: () -> Unit) {
        if (entry.hazards.isEmpty()) commit()
        else offer(Request(entry.hazards, Mode.SELECT) { if (it) commit() })
    }

    fun poll() {
        if (active) return
        current = queue.poll() ?: return
        screen.cancelStageFocusAndDropdownsInternal()
        pressed = null
        drawn = false
        wrapWidth = -1f
        page = 0
        pages = 1
    }

    private fun finish(accept: Boolean) {
        val request = current ?: return
        current = null
        pressed = null
        rows.clear()
        request.respond(accept)
    }

    @Synchronized override fun close() {
        closed = true
        finish(false)
        while (true) (queue.poll() ?: break).respond(false)
    }

    override fun keyDown(keycode: Int): Boolean {
        if (!active) return false
        when (keycode) {
            Input.Keys.ESCAPE, Input.Keys.BACK, Input.Keys.ENTER, Input.Keys.NUMPAD_ENTER, Input.Keys.SPACE,
            Input.Keys.BUTTON_A, Input.Keys.BUTTON_B, Input.Keys.DPAD_CENTER -> finish(false)
            Input.Keys.PAGE_UP, Input.Keys.DPAD_UP -> advance(-1)
            Input.Keys.PAGE_DOWN, Input.Keys.DPAD_DOWN -> advance(1)
        }
        return true
    }

    private fun advance(delta: Int) { page = (page + delta).coerceIn(0, pages - 1) }

    override fun keyTyped(character: Char) = active
    override fun keyUp(keycode: Int) = active
    override fun mouseMoved(screenX: Int, screenY: Int) = active
    override fun touchDragged(screenX: Int, screenY: Int, pointer: Int) = active
    override fun scrolled(amountX: Float, amountY: Float): Boolean {
        if (!active) return false
        advance(amountY.toInt())
        return true
    }

    private fun hit(x: Int, y: Int): Rectangle? {
        if (!drawn) return null
        screen.viewport.unproject(point.set(x.toFloat(), y.toFloat()))
        return when {
            cancel.contains(point) -> cancel
            current?.mode != Mode.DETAILS && approve.contains(point) -> approve
            pages > 1 && previous.contains(point) -> previous
            pages > 1 && next.contains(point) -> next
            else -> null
        }
    }

    override fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (!active) return false
        if (pointer == 0 && button == Input.Buttons.LEFT) pressed = hit(screenX, screenY)
        return true
    }

    override fun touchCancelled(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        pressed = null
        return active
    }

    override fun touchUp(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (!active) return false
        if (pointer != 0 || button != Input.Buttons.LEFT) return true
        val down = pressed
        pressed = null
        if (down != null && down === hit(screenX, screenY)) {
            when (down) {
                cancel -> finish(false)
                approve -> finish(true)
                previous -> advance(-1)
                next -> advance(1)
            }
        }
        return true
    }

    fun draw(): Boolean {
        val request = current ?: return false
        val viewport = screen.viewport
        val batch = screen.batch
        val white = screen.skin.getRegion("white")
        val fonts = screen.themeController.fontSet
        val body = fonts?.body ?: screen.hostPort.fallbackFont()
        val heading = fonts?.sectionTitle ?: body
        val label = fonts?.tooltipTitle ?: body
        val w = minOf(760f, viewport.worldWidth - 32f)
        val h = minOf(460f, viewport.worldHeight - 24f)
        val x = (viewport.worldWidth - w) / 2f
        val y = (viewport.worldHeight - h) / 2f
        val top = y + h
        val left = x + 24f
        val inner = w - 48f
        val line = maxOf(23f, body.lineHeight + 3f)
        val capacity = ((h - 194f) / line).toInt().coerceAtLeast(1)
        val rowWidth = inner - 32f
        if (wrapWidth != rowWidth) {
            rows.clear()
            for ((index, item) in request.items.withIndex()) {
                rows.add("${index + 1}   /   " + UiStrings.get("hazard.${item.kind.name}") to true)
                var row = ""
                var last = ""
                for (pos in item.chain) {
                    val location = "${pos.file}:${pos.line}"
                    if (location == last && (item.chain.last() != pos || item.chain.first() != pos)) continue
                    last = location
                    if (row.isNotEmpty()) {
                        measure.setText(body, "$row  >  $location")
                        if (measure.width > rowWidth) {
                            rows.add(row to false)
                            row = ">  "
                        } else row += "  >  "
                    }
                    for (ch in location) {
                        val candidate = row + ch
                        measure.setText(body, candidate)
                        if (measure.width > rowWidth && row.isNotEmpty()) {
                            rows.add(row to false)
                            row = ""
                        }
                        row += ch
                    }
                }
                rows.add(row to false)
            }
            wrapWidth = rowWidth
        }
        pages = ((rows.size + capacity - 1) / capacity).coerceAtLeast(1)
        advance(0)
        val bw = (inner - 14f) / 2f
        cancel.set(left, y + 20f, if (request.mode == Mode.DETAILS) inner else bw, 46f)
        approve.set(left + bw + 14f, cancel.y, bw, cancel.height)
        previous.set(left + inner - 98f, y + 71f, 46f, 36f)
        next.set(left + inner - 46f, previous.y, 46f, 36f)
        fun fill(px: Float, py: Float, pw: Float, ph: Float, color: Color) {
            OutGameDraw.fillRect(batch, white, px, py, pw, ph, color, 1f)
        }
        fun write(font: com.badlogic.gdx.graphics.g2d.BitmapFont, str: String, px: Float, cy: Float,
                  width: Float, color: Color, center: Boolean = false) {
            val old = font.color.cpy()
            font.color = color
            val value = OutGameDraw.ellipsizeMiddle(font, str, width, measure)
            measure.setText(font, value)
            font.draw(batch, measure, if (center) px + (width - measure.width) / 2f else px, cy + measure.height / 2f)
            font.color = old
        }
        fun button(rect: Rectangle, title: String, focused: Boolean = false) {
            fill(rect.x, rect.y, rect.width, rect.height, if (focused) amber else well)
            OutGameDraw.strokeRect(batch, white, rect.x, rect.y, rect.width, rect.height, 1f, if (focused) Color.WHITE else muted, 1f)
            write(label, title, rect.x + 6f, rect.y + rect.height / 2, rect.width - 12f, if (focused) well else text, true)
        }
        viewport.apply()
        batch.projectionMatrix = viewport.camera.combined
        batch.begin()
        val old = batch.packedColor
        fill(0f, 0f, viewport.worldWidth, viewport.worldHeight, shade)
        fill(x, y, w, h, background)
        fill(x, top - 6f, w, 6f, accent)
        fill(left, top - 52f, 6f, 26f, amber)
        write(heading, UiStrings.get("hazard.severe") + "   /   " + UiStrings.get("hazard.badge"),
            left + 16f, top - 39f, inner - 16f, amber)
        write(body, UiStrings.get("hazard.message"), left, top - 73f, inner, text)
        fill(left, y + 108f, inner, h - 196f, well)
        for (i in 0 until capacity) {
            val (value, category) = rows.getOrNull(page * capacity + i) ?: break
            write(body, value, left + 16f, top - 91f - line * (i + .5f), rowWidth, if (category) amber else text)
        }
        write(body, "${page + 1}  /  $pages", left, y + 88f, inner - 100f, muted)
        if (pages > 1) {
            button(previous, "<")
            button(next, ">")
        }
        button(cancel, UiStrings.get(when (request.mode) {
            Mode.IMPORT -> "hazard.cancel"
            Mode.SELECT -> "hazard.decline"
            Mode.DETAILS -> "hazard.close"
        }), true)
        if (request.mode != Mode.DETAILS) {
            button(approve, UiStrings.get(if (request.mode == Mode.IMPORT) "hazard.accept" else "hazard.select"))
        }
        batch.packedColor = old
        batch.end()
        drawn = true
        return true
    }
}

internal fun drawHazardBadge(
    batch: com.badlogic.gdx.graphics.g2d.Batch,
    white: com.badlogic.gdx.graphics.g2d.TextureRegion,
    font: com.badlogic.gdx.graphics.g2d.BitmapFont,
    x: Float, y: Float, width: Float, alpha: Float,
) {
    val saved = batch.packedColor
    val ink = font.color.cpy()
    OutGameDraw.fillRect(batch, white, x, y, width, 28f, Color.valueOf("752417"), alpha)
    OutGameDraw.fillRect(batch, white, x, y, 5f, 28f, Color.valueOf("FFAD32"), alpha)
    font.setColor(1f, .91f, .68f, alpha)
    val caption = OutGameDraw.ellipsizeMiddle(font, "!   " + UiStrings.get("hazard.badge"), width - 16f)
    font.draw(batch, caption, x + 8f, y + 14f + font.capHeight / 2f, width - 16f, com.badlogic.gdx.utils.Align.center, false)
    font.color = ink
    batch.packedColor = saved
}
