package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2
import com.rustedwarfare.reforge.client.assets.UiStrings
import java.nio.file.Path
import com.rustedwarfare.reforge.client.outgame.OutGameDraw

internal class BenchmarkOverlay(private val screen: BootstrapScreen) : InputAdapter() {
    internal val share = Rectangle()
    internal val panel = Rectangle()
    private val dismiss = Rectangle()
    private var pressed: Rectangle? = null
    private var bundle: Path? = null
    private var rows: List<Pair<String, String>> = emptyList()
    private var status: String? = null
    var open = false
        private set
    private val modal get() = open || screen.benchmark.active != null

    fun show(lines: List<Pair<String, String>>, file: Path?) {
        bundle = file
        rows = if (file == null) lines else lines + screen.environment.rows()
        status = null
        pressed = null
        open = true
    }

    fun close() {
        open = false
        bundle = null
        pressed = null
    }

    fun draw() {
        if (!open) return
        val view = screen.viewport
        val inset = screen.activeDisplaySafeInsets
        val width = view.worldWidth - inset.left - inset.right
        val height = view.worldHeight - inset.top - inset.bottom
        val w = minOf(590f, width - 24f)
        val h = minOf(if (bundle == null) 220f else 376f, height - 16f)
        val x = inset.left + (width - w) / 2
        val y = inset.bottom + (height - h) / 2
        panel.set(x, y, w, h)
        val half = (w - 52f) / 2
        dismiss.set(x + 20, y + 16, if (bundle == null) w - 40 else half, 40f)
        share.set(x + 32 + half, y + 16, half, 40f)
        view.apply()
        Gdx.gl.glEnable(com.badlogic.gdx.graphics.GL20.GL_BLEND)
        Gdx.gl.glBlendFunc(com.badlogic.gdx.graphics.GL20.GL_SRC_ALPHA, com.badlogic.gdx.graphics.GL20.GL_ONE_MINUS_SRC_ALPHA)
        screen.shapes.apply {
            projectionMatrix = view.camera.combined
            begin(ShapeRenderer.ShapeType.Filled)
            setColor(.01f, .03f, .05f, .78f)
            rect(0f, 0f, view.worldWidth, view.worldHeight)
            setColor(.065f, .11f, .14f, 1f)
            rect(panel.x, panel.y, panel.width, panel.height)
            setColor(.26f, .86f, .69f, 1f)
            rect(x, y + h - 3, w, 3f)
            setColor(.18f, .26f, .3f, 1f)
            rect(dismiss.x, dismiss.y, dismiss.width, dismiss.height)
            if (bundle != null) {
                setColor(.04f, .41f, .34f, 1f)
                rect(share.x, share.y, share.width, share.height)
            }
            end()
        }
        Gdx.gl.glDisable(com.badlogic.gdx.graphics.GL20.GL_BLEND)
        val font = screen.themeController.fontSet?.body ?: screen.hostPort.fallbackFont()
        screen.batch.apply {
            projectionMatrix = view.camera.combined
            begin()
            fun text(value: String, left: Float, center: Float, align: Float = 0f, color: Color = Color.WHITE) {
                val layout = GlyphLayout(font, value, color, 0f, com.badlogic.gdx.utils.Align.left, false)
                font.draw(this, layout, left - align * layout.width, center + layout.height / 2)
            }
            val title = if (bundle != null) "bench.title" else "bench.failed"
            text(UiStrings.get(title), x + w / 2, y + h - 34, .5f, Color(.45f, 1f, .8f, 1f))
            rows.forEachIndexed { index, (key, value) ->
                val baseline = y + h - 74 - index * (h - 154) / (rows.size - 1).coerceAtLeast(1)
                text(key, x + 24, baseline, color = Color(.68f, .78f, .84f, 1f))
                val room = w - 68f - GlyphLayout(font, key).width
                text(OutGameDraw.ellipsizeMiddle(font, value, room), x + w - 24, baseline, 1f)
            }
            text(UiStrings.get("common.confirm"), dismiss.x + dismiss.width / 2, dismiss.y + 20, .5f)
            if (bundle != null) {
                val label = status ?: if (screen.isAndroidPlatform) "bench.share" else "bench.copy"
                text(UiStrings.get(label), share.x + share.width / 2, share.y + 20, .5f)
            }
            end()
        }
    }

    private fun hit(x: Int, y: Int): Rectangle? {
        val point = screen.viewport.unproject(Vector2(x.toFloat(), y.toFloat()))
        return when {
            dismiss.contains(point) -> dismiss
            bundle != null && share.contains(point) -> share
            else -> null
        }
    }

    override fun keyDown(keycode: Int): Boolean {
        if (!modal) return false
        if (keycode == Input.Keys.ESCAPE || keycode == Input.Keys.BACK) {
            if (open) close() else screen.benchmark.cancel()
        }
        return true
    }

    override fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (open && pointer == 0) pressed = hit(screenX, screenY)
        return modal
    }

    override fun touchUp(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (!open || pointer != 0) return modal
        if (pressed === hit(screenX, screenY)) when (pressed) {
            dismiss -> close()
            share -> status = runCatching {
                screen.hostPort.shareDiagnostics(requireNotNull(bundle))
                if (screen.isAndroidPlatform) "bench.share" else "replay.done"
            }.getOrDefault("replay.failed")
            else -> Unit
        }
        pressed = null
        return true
    }

    override fun touchCancelled(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        pressed = null
        return modal
    }

    override fun keyTyped(character: Char) = modal
    override fun keyUp(keycode: Int) = modal
    override fun touchDragged(screenX: Int, screenY: Int, pointer: Int) = modal
    override fun scrolled(amountX: Float, amountY: Float) = modal
    override fun mouseMoved(screenX: Int, screenY: Int) = modal
}
