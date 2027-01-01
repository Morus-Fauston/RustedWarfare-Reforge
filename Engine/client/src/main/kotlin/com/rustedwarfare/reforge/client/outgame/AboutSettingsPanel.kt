package com.rustedwarfare.reforge.client.outgame

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.ConstructivistChrome
import com.rustedwarfare.reforge.client.RowScrollRail
import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.UiSoundSink
import kotlin.math.abs
import kotlin.math.roundToInt

/** Scroll offsets count complete rows, so text and hit targets share the same viewport. */
internal class AboutSettingsPanel(
    private val skin: Skin,
    private val theme: UiThemeProvider,
    private val fonts: () -> UiFontSet?,
    private val fallback: () -> BitmapFont,
    private val environment: BootstrapScreen.Environment,
    private val mobile: Boolean,
    private val credits: () -> List<ResolvedBgmTrack>,
    private val copySummary: () -> Boolean,
    private val openDirectory: () -> Boolean,
    private val showDocument: (String, String) -> Unit,
    private val clock: () -> Long,
    sound: UiSoundSink,
) : Actor() {
    private val catalog by lazy { ThirdPartyLicenseCatalog.load() }
    private val colors get() = theme.currentTheme().colors
    private val white get() = skin.getRegion("white")
    private val body get() = fonts()?.body ?: fallback()
    private val bold get() = fonts()?.title ?: body
    private val small get() = fonts()?.small ?: body
    private val glyph = GlyphLayout()
    private val savedFont = Color()
    private var feedback = ""
    private var until = 0L
    private val head get() = height
    private val infoHeight get() = (height * .29f).coerceIn(114f, 158f)
    private val foot get() = if (height < 430f) 74f else 90f
    private val middle get() = head - infoHeight - 10f
    val listTop get() = middle - 42f
    private val rowHeight get() = if (mobile) 36f else 30f
    private val capacity get() = ((listTop - foot - 18f) / rowHeight).toInt().coerceAtLeast(1)
    private val musicRows get() = ((infoHeight - 68f) / 22f).toInt().coerceAtLeast(1)
    var offset = 0
        private set
    private var musicOffset = 0
    private var hover = -1
    private val origin = com.badlogic.gdx.math.Vector2()
    private val licenses = RowScrollRail()
    private val music = RowScrollRail()
    private val document = RowScrollRail()

    private fun label(key: String) = UiStrings.get("about.$key")
    private fun feedback(success: Boolean) {
        feedback = if (success) "copied" else "failure"
        until = clock() + 3200L
    }

    val copy = OutGameButton(skin, theme, fonts, fallback, { label("copy") }, OutGameButton.Variant.PRIMARY,
        soundSink = sound, onClick = { feedback(copySummary()) })
    val open = OutGameButton(skin, theme, fonts, fallback, { label("logs") },
        soundSink = sound, onClick = { if (!openDirectory()) feedback(false) })
    val viewer = Viewer()

    fun display(visible: Boolean) {
        isVisible = visible
        copy.isVisible = visible
        open.isVisible = visible && !mobile
        if (!visible && stage?.scrollFocus === this) stage?.scrollFocus = null
    }

    fun arrange(left: Float, top: Float, w: Float, own: Actor, license: Actor) {
        setBounds(left, 12f, w, (top - 22f).coerceAtLeast(300f))
        val right = left + w - 12f
        own.setBounds(right - 148f, y + head - 40f, 148f, 32f)
        license.setBounds(right - 148f, y + middle - 37f, 148f, 32f)
        val base = y + (foot - 34f) / 2
        val copyWidth = if (w < 520f) 142f else 168f
        open.setBounds(right - 126f, base, 126f, 34f)
        copy.setBounds(right - copyWidth - (if (mobile) 0f else 134f), base, copyWidth, 34f)
    }

    fun creditLines() = credits().map { track ->
        listOfNotNull(track.title ?: track.id.value, track.artist).joinToString(" — ")
    }.ifEmpty { listOf(label("ready")) }

    private fun rowAt(y: Float): Int {
        if (y > listTop || y <= listTop - capacity * rowHeight) return -1
        return (offset + ((listTop - y) / rowHeight).toInt()).takeIf { it in catalog.entries.indices } ?: -1
    }

    private fun shift(rows: Int, music: Boolean) {
        if (music) musicOffset = (musicOffset + rows).coerceIn(0, (creditLines().size - musicRows).coerceAtLeast(0))
        else offset = (offset + rows).coerceIn(0, (catalog.entries.size - capacity).coerceAtLeast(0))
        hover = -1
    }

    init {
        addListener(ScrollInput({ px, py ->
            // Non-transforming parent groups translate children only while painting.
            localToStageCoordinates(origin.setZero())
            when {
                licenses.begin(px + origin.x, py + origin.y) -> { v -> offset = licenses.index(v + origin.y) }
                music.begin(px + origin.x, py + origin.y) -> { v -> musicOffset = music.index(v + origin.y) }
                else -> null
            }
        }, { y, rows -> shift(rows, y >= middle) }, { y ->
            val index = rowAt(y)
            if (index >= 0) showDocument("settings.about.thirdParty", index.toString())
        }) { y -> hover = rowAt(y) })
    }

    private fun fill(batch: Batch, left: Float, bottom: Float, w: Float, h: Float, color: Color) =
        OutGameDraw.fillRect(batch, white, left, bottom, w, h, color, 1f)

    private fun text(batch: Batch, value: String, left: Float, center: Float, w: Float,
                     font: BitmapFont = body, ink: Color = colors.text, align: Float = 0f) {
        if (w < 24f) return
        val saved = savedFont.set(font.color)
        font.color = ink
        glyph.setText(font, OutGameDraw.ellipsizeMiddle(font, value, w, glyph))
        font.draw(batch, glyph, left + (w - glyph.width) * align, center + glyph.height / 2)
        font.color = saved
    }

    private fun card(batch: Batch, top: Float, bottom: Float) {
        fill(batch, x, y + bottom, width, top - bottom, colors.well)
        OutGameDraw.strokeRect(batch, white, x, y + bottom, width, top - bottom, 1f, colors.line, 1f)
        ConstructivistChrome.ruler(batch, white, x, y + top, width, theme.currentTheme())
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        val saved = batch.packedColor
        val c = colors
        val left = x + 16f
        val inner = width - 32f
        card(batch, head, head - infoHeight)
        text(batch, "RWRE   " + ReforgeVersion.DISPLAY_VERSION + "    /    " + label("build"),
            left, y + head - 23f, inner - 156f, bold, c.boneHi)
        val build = if (mobile) "Android" else "Desktop"
        text(batch, "${ReforgeVersion.COPYRIGHT_NOTICE}    ·    $build    ·    " + label("local"),
            left, y + head - 49f, inner, small, c.dim)
        val lines = creditLines()
        musicOffset = musicOffset.coerceAtMost((lines.size - musicRows).coerceAtLeast(0))
        text(batch, label("music"), left, y + head - 76f, 80f, body, c.amber)
        lines.drop(musicOffset).take(musicRows).forEachIndexed { i, line ->
            text(batch, line, left + 82f, y + head - 76f - i * 22f, inner - 96f)
        }
        music.draw(batch, white, theme.currentTheme(), x + width - 9f, y + head - 65f, musicRows * 22f, lines.size, musicRows, musicOffset)

        card(batch, middle, foot + 10f)
        val entries = catalog.entries
        offset = offset.coerceAtMost((entries.size - capacity).coerceAtLeast(0))
        text(batch, label("notice") + "    /    ${offset + 1}–${minOf(entries.size, offset + capacity)}   ·   ${entries.size}",
            left, y + middle - 21f, inner - 156f, bold, c.boneHi)
        val version = inner * .51f
        for (i in 0 until capacity) {
            val item = entries.getOrNull(offset + i) ?: break
            val top = y + listTop - i * rowHeight
            if (hover == i + offset) fill(batch, x + 3f, top - rowHeight, width - 14f, rowHeight, c.cellHover)
            fill(batch, left, top, inner, 1f, c.hair)
            val cy = top - rowHeight / 2
            text(batch, item.name, left, cy, version - 6f)
            text(batch, item.version, left + version, cy, inner * .19f, small, c.dim)
            text(batch, item.spdx, left + inner * .70f, cy, inner * .30f - 4f, small, c.value, 1f)
        }
        licenses.draw(batch, white, theme.currentTheme(), x + width - 9f, y + listTop, capacity * rowHeight, entries.size, capacity, offset)

        card(batch, foot, 0f)
        val room = width - copy.width - (if (mobile) 0f else 134f) - 36f
        val notice = if (clock() < until) label(feedback) else label("offline")
        text(batch, label("diagnostics"), left, y + foot / 2 + 12f, room, bold, c.boneHi)
        val detail = if (room > 340f && clock() >= until) "$notice   ·   ${environment.osVersion}" else notice
        text(batch, detail, left, y + foot / 2 - 12f, room, small, if (clock() < until) c.amber else c.dim)
        batch.packedColor = saved
    }

    inner class Viewer : Actor() {
        private var lines = emptyList<String>()
        private var content = ""
        private var title = ""
        private var cachedWidth = 0f
        private var cachedFont: BitmapFont? = null
        private val w get() = minOf(width - 48f, 780f)
        private val h get() = minOf(height - 48f, 640f)
        private val count get() = ((h - 116f) / 21f).toInt().coerceAtLeast(1)
        var offset = 0
            private set

        init {
            addListener(ScrollInput({ px, py ->
                if (document.begin(px, py)) { v -> offset = document.index(v) } else null
            }, { _, delta ->
                offset = (offset + delta).coerceIn(0, (lines.size - count).coerceAtLeast(0))
            }, {}, {}))
        }

        fun prepare(key: String, index: String) {
            val entry = index.toIntOrNull()?.let { catalog.entries.getOrNull(it) }
            title = entry?.let { "${it.name}   ${it.version}   /   ${it.spdx}" } ?: UiStrings.get(key)
            content = if (entry == null) listOf(UiStrings.get("settings.about.unofficialBody"),
                UiStrings.get("settings.about.licenseBody"), catalog.selfLicense).joinToString("\n\n")
            else listOfNotNull(entry.coordinate, entry.copyright, entry.summary, catalog.text(entry)).joinToString("\n\n")
            cachedFont = null
            offset = 0
            stage?.scrollFocus = this
        }

        fun arrange(button: Actor) {
            button.setBounds((width + w) / 2 - 112f, (height - h) / 2 + 12f, 92f, 34f)
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            val saved = batch.packedColor
            val left = (width - w) / 2
            val top = (height + h) / 2
            fill(batch, 0f, 0f, width, height, theme.currentTheme().outGame.modalScrim)
            fill(batch, left, top - h, w, h, colors.solid)
            fill(batch, left, top - 46f, w, 46f, colors.rail)
            text(batch, title, left + 20f, top - 23f, w - 40f, bold, colors.boneHi)
            if (cachedWidth != w || cachedFont !== body) {
                cachedWidth = w
                cachedFont = body
                lines = OutGameDraw.wrapTextCjk(body, content, w - 52f, glyph)
            }
            offset = offset.coerceAtMost((lines.size - count).coerceAtLeast(0))
            for (i in 0 until count) {
                val line = lines.getOrNull(offset + i) ?: break
                text(batch, line, left + 20f, top - 68f - i * 21f, w - 44f)
            }
            document.draw(batch, white, theme.currentTheme(), left + w - 12f, top - 56f, count * 21f, lines.size, count, offset)
            text(batch, "${offset + 1}–${minOf(lines.size, offset + count)} / ${lines.size}",
                left + 20f, top - h + 28f, w - 148f, small, colors.dim)
            batch.packedColor = saved
        }
    }

    private class ScrollInput(
        val track: (Float, Float) -> ((Float) -> Unit)?,
        val shift: (Float, Int) -> Unit, val select: (Float) -> Unit, val hover: (Float) -> Unit,
    ) : InputListener() {
        private var anchor = 0f
        private var moved = 0
        private var drag: ((Float) -> Unit)? = null
        override fun mouseMoved(event: InputEvent, x: Float, y: Float): Boolean {
            event.stage.scrollFocus = event.listenerActor
            hover(y)
            return true
        }
        override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
            if (event.stage.scrollFocus === event.listenerActor) event.stage.scrollFocus = null
            hover(-1f)
        }
        override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float): Boolean {
            shift(y, (amountY * 3f).roundToInt())
            return true
        }
        override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
            drag = track(x, y)
            drag?.invoke(y)
            anchor = y
            moved = 0
            return true
        }
        override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
            drag?.let { it(y); return }
            val rows = ((y - anchor) / 24f).roundToInt()
            shift(anchor, rows - moved)
            moved = rows
        }
        override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
            if (drag != null) { drag = null; return }
            if (!event.isTouchFocusCancel && abs(y - anchor) < 8f && moved == 0) select(y)
        }
    }
}
