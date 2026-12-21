package com.rustedwarfare.reforge.client.outgame
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener
import com.badlogic.gdx.scenes.scene2d.utils.Drawable
import com.badlogic.gdx.utils.GdxNativesLoader
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*

/**
 * Single-piece geometric downward triangle rasterizer & GL texture holder (UI Supplement §4.1).
 *
 * Guarantees a continuous, seamless filled triangle chevron with **zero two-segment center crack**
 * and zero JNI requirement during pure-JVM `:client:test` verification.
 */
internal object OutGameChevronSpec {
    const val DEFAULT_WIDTH_PX: Int = 36
    const val DEFAULT_HEIGHT_PX: Int = 24
    const val DEFAULT_SUPERSAMPLE: Int = 4

    /**
     * Builds a pure-white alpha-masked `RGBA8888` pixel buffer of a downward pointing triangle.
     * Top-down pixel coordinates: `y = 0` is top base edge, `y = heightPx - 1` is bottom apex.
     */
    fun buildDownTriangleRgbaBuffer(
        widthPx: Int = DEFAULT_WIDTH_PX,
        heightPx: Int = DEFAULT_HEIGHT_PX,
        supersample: Int = DEFAULT_SUPERSAMPLE,
    ): IntArray {
        val w = widthPx.coerceIn(12, 128)
        val h = heightPx.coerceIn(8, 128)
        val ss = supersample.coerceIn(1, 8)
        val totalSamples = ss * ss
        val buf = IntArray(w * h)

        // Symmetric inverted triangle vertices in pixel space
        val ax = w * 0.08f
        val ay = h * 0.16f
        val bx = w * 0.92f
        val by = h * 0.16f
        val cx = w * 0.50f
        val cy = h * 0.86f

        fun edge(x0: Float, y0: Float, x1: Float, y1: Float, px: Float, py: Float): Float =
            (px - x0) * (y1 - y0) - (py - y0) * (x1 - x0)

        // Clockwise / counter-clockwise consistent sign check
        val orient = edge(ax, ay, bx, by, cx, cy)
        val sign = if (orient >= 0f) 1f else -1f

        for (py in 0 until h) {
            val rowOff = py * w
            for (px in 0 until w) {
                var hits = 0
                for (sy in 0 until ss) {
                    val sampleY = py + (sy + 0.5f) / ss.toFloat()
                    for (sx in 0 until ss) {
                        val sampleX = px + (sx + 0.5f) / ss.toFloat()
                        val e0 = edge(ax, ay, bx, by, sampleX, sampleY) * sign
                        val e1 = edge(bx, by, cx, cy, sampleX, sampleY) * sign
                        val e2 = edge(cx, cy, ax, ay, sampleX, sampleY) * sign
                        if (e0 >= 0f && e1 >= 0f && e2 >= 0f) {
                            hits++
                        }
                    }
                }
                if (hits > 0) {
                    val alpha = ((hits * 255 + totalSamples / 2) / totalSamples).coerceIn(0, 255)
                    buf[rowOff + px] = (0xFFFFFF shl 8) or alpha
                }
            }
        }
        return buf
    }
}

/**
 * Per-presentation-instance GL icon cache so Android `pause()`/`resume()` disposes and recreates cleanly.
 */
internal class OutGameControlIcons : AutoCloseable {
    private var chevronTexture: Texture? = null
    private var chevronRegion: TextureRegion? = null

    fun chevronRegion(): TextureRegion? {
        chevronRegion?.let { return it }
        if (Gdx.gl == null) return null
        runCatching { GdxNativesLoader.load() }
        val w = OutGameChevronSpec.DEFAULT_WIDTH_PX
        val h = OutGameChevronSpec.DEFAULT_HEIGHT_PX
        val buf = OutGameChevronSpec.buildDownTriangleRgbaBuffer(w, h)
        val pm = Pixmap(w, h, Pixmap.Format.RGBA8888)
        pm.blending = Pixmap.Blending.None
        val tex = try {
            for (py in 0 until h) {
                val off = py * w
                for (px in 0 until w) pm.drawPixel(px, py, buf[off + px])
            }
            Texture(pm).also {
                it.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear)
            }
        } finally {
            pm.dispose()
        }
        chevronTexture = tex
        return TextureRegion(tex).also { chevronRegion = it }
    }

    override fun close() {
        chevronTexture?.let { runCatching { it.dispose() } }
        chevronTexture = null
        chevronRegion = null
    }
}

/**
 * Theme-driven out-game button supporting secondary, primary CTA, danger (`踢出`/`移除`), and dashed add-row variants.
 * Zero hardcoded colors: every state derives from [UiTheme].
 */
internal class OutGameButton(
    private val skin: Skin,
    private val themeProvider: UiThemeProvider,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    var labelProvider: () -> String,
    var variant: Variant = Variant.SECONDARY,
    var indicatorDotProvider: (() -> Boolean)? = null,
    private val soundSink: UiSoundSink = UiSoundSink.NONE,
    private val clickSound: ClientUiSoundCue? = ClientUiSoundCue.UI_CLICK,
    private val disabledClickSound: ClientUiSoundCue? = null,
    private val onClick: () -> Unit,
) : Actor() {

    enum class Variant {
        SECONDARY,
        PRIMARY,
        DANGER,
        DASHED_ADD,
    }

    var enabled: Boolean = true
    var hovered: Boolean = false
        private set
    var pressed: Boolean = false
        private set

    private val glyphLayout = GlyphLayout()
    private val savedButtonInk = Color()

    init {
        touchable = Touchable.enabled
        addListener(object : InputListener() {
            override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                if (pointer == -1) hovered = true
            }

            override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                if (pointer == -1) hovered = false
            }

            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (pointer != 0) return false
                if (!enabled) {
                    disabledClickSound?.let(soundSink::play)
                    return false
                }
                pressed = true
                return true
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (pointer != 0) return
                val wasPressed = pressed
                pressed = false
                if (wasPressed && enabled && x in 0f..width && y in 0f..height) {
                    clickSound?.let(soundSink::play)
                    onClick()
                }
            }
        })
    }

    fun triggerClick() {
        if (enabled) {
            clickSound?.let(soundSink::play)
            onClick()
        } else {
            disabledClickSound?.let(soundSink::play)
        }
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        val saved = batch.packedColor
        val theme = themeProvider.currentTheme()
        val white = skin.getRegion("white")
        val activeHover = enabled && (hovered || pressed)
        val pressY = if (enabled && pressed) -1f else 0f
        val drawY = y + pressY

        when (variant) {
            Variant.SECONDARY -> {
                val bg = when {
                    !enabled -> theme.colors.well
                    activeHover -> theme.colors.cellHover
                    else -> theme.colors.cell
                }
                val border = when {
                    !enabled -> theme.colors.hair
                    activeHover -> theme.colors.value
                    else -> theme.colors.line
                }
                OutGameDraw.fillRect(batch, white, x, drawY, width, height, bg, parentAlpha)
                OutGameDraw.strokeRect(batch, white, x, drawY, width, height, 1f, border, parentAlpha)
            }

            Variant.PRIMARY -> {
                val bg = when {
                    !enabled -> theme.colors.well
                    activeHover -> theme.outGame.primaryBgHover
                    else -> theme.outGame.primaryBg
                }
                OutGameDraw.fillRect(batch, white, x, drawY, width, height, bg, parentAlpha)
                if (enabled) {
                    OutGameDraw.fillRect(batch, white, x, drawY, width, 2f, theme.outGame.primaryBevel, parentAlpha)
                    if (theme.id.contains("bone")) {
                        OutGameDraw.fillRect(batch, white, x, drawY, 3f, height, theme.colors.rust, parentAlpha)
                    }
                } else {
                    OutGameDraw.strokeRect(batch, white, x, drawY, width, height, 1f, theme.colors.line, parentAlpha)
                }
            }

            Variant.DANGER -> {
                val bg = when {
                    !enabled -> theme.colors.well
                    activeHover -> theme.outGame.dangerHoverBg
                    else -> theme.outGame.dangerBg
                }
                val border = when {
                    !enabled -> theme.colors.line
                    activeHover -> theme.outGame.dangerHoverBg
                    else -> theme.outGame.dangerBorder
                }
                OutGameDraw.fillRect(batch, white, x, drawY, width, height, bg, parentAlpha)
                OutGameDraw.strokeRect(batch, white, x, drawY, width, height, 1f, border, parentAlpha)
            }

            Variant.DASHED_ADD -> {
                if (activeHover) {
                    OutGameDraw.fillRect(batch, white, x, drawY, width, height, theme.outGame.hoverSoft, parentAlpha)
                }
                val dashCol = if (activeHover) theme.colors.value else theme.colors.line
                drawDashedRect(batch, white, x, drawY, width, height, dashCol, parentAlpha)
            }
        }

        val font = when (variant) {
            Variant.PRIMARY -> fontsProvider()?.sectionTitle ?: fontsProvider()?.title ?: fallbackFontProvider()
            Variant.DANGER -> fontsProvider()?.keyBold ?: fontsProvider()?.command ?: fallbackFontProvider()
            Variant.SECONDARY, Variant.DASHED_ADD -> fontsProvider()?.command ?: fontsProvider()?.body ?: fallbackFontProvider()
        }
        val fg = when {
            !enabled -> theme.colors.disabledText
            variant == Variant.PRIMARY -> theme.outGame.primaryFg
            variant == Variant.DANGER -> if (activeHover) theme.outGame.dangerHoverFg else theme.outGame.dangerFg
            activeHover -> theme.colors.boneHi
            else -> theme.colors.text
        }

        val text = labelProvider()
        glyphLayout.setText(font, text)
        val showDot = indicatorDotProvider?.invoke() == true
        val dotGap = if (showDot) 12f else 0f
        val totalW = glyphLayout.width + dotGap
        val tx = x + (width - totalW) * 0.5f
        val ty = drawY + (height + glyphLayout.height) * 0.5f

        val prevFontCol = savedButtonInk.set(font.color)
        font.setColor(fg.r, fg.g, fg.b, fg.a * parentAlpha)
        font.draw(batch, text, tx, ty)
        font.color = prevFontCol

        if (showDot) {
            val dotSize = 6f
            val dx = tx + glyphLayout.width + 6f
            val dy = drawY + (height - dotSize) * 0.5f
            OutGameDraw.fillRect(batch, white, dx, dy, dotSize, dotSize, theme.colors.rust, parentAlpha)
        }
        batch.packedColor = saved
    }

    companion object {
        internal fun drawDashedRect(
            batch: Batch,
            white: TextureRegion,
            x: Float,
            y: Float,
            w: Float,
            h: Float,
            color: Color,
            parentAlpha: Float,
            dash: Float = 5f,
            gap: Float = 3f,
        ) {
            val step = dash + gap
            var cx = x
            while (cx < x + w) {
                val seg = min(dash, x + w - cx)
                OutGameDraw.fillRect(batch, white, cx, y + h - 1f, seg, 1f, color, parentAlpha)
                OutGameDraw.fillRect(batch, white, cx, y, seg, 1f, color, parentAlpha)
                cx += step
            }
            var cy = y
            while (cy < y + h) {
                val seg = min(dash, y + h - cy)
                OutGameDraw.fillRect(batch, white, x, cy, 1f, seg, color, parentAlpha)
                OutGameDraw.fillRect(batch, white, x + w - 1f, cy, 1f, seg, color, parentAlpha)
                cy += step
            }
        }
    }
}

/**
 * Compact horizontal segmented control (`标准 | 全歼 | 无胜负`, `无迷雾 | 地形全明 | 记忆 | 硬核`, etc.).
 */
internal class SegmentedControl<T>(
    private val skin: Skin,
    private val themeProvider: UiThemeProvider,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    options: List<T>,
    initialSelected: T,
    private val labelOf: (T) -> String,
    private val soundSink: UiSoundSink = UiSoundSink.NONE,
    private val selectSound: ClientUiSoundCue? = ClientUiSoundCue.UI_TAB_SWITCH,
    private val onSelected: (T) -> Unit,
) : Group() {

    var options: List<T> = options.toList()
        private set

    var selected: T = initialSelected
        private set

    var enabled: Boolean = true

    private val segmentActorsList = ArrayList<SegmentActor>()
    val segmentActors: List<Actor> get() = segmentActorsList

    init {
        setTransform(false)
        rebuildSegments()
    }

    fun setOptionsAndSelection(newOptions: List<T>, newSelected: T) {
        options = newOptions.toList()
        selected = newSelected
        rebuildSegments()
        layoutSegments()
    }

    fun setSelectedSilently(value: T) {
        selected = value
    }

    fun select(value: T) {
        if (!enabled || value !in options) return
        if (selected != value) {
            selected = value
            onSelected(value)
            selectSound?.let(soundSink::play)
        }
    }

    fun cycleNext() {
        if (!enabled || options.isEmpty()) return
        val idx = options.indexOf(selected)
        val next = options[(idx + 1).coerceAtLeast(0) % options.size]
        select(next)
    }

    override fun setBounds(x: Float, y: Float, width: Float, height: Float) {
        super.setBounds(x, y, width, height)
        layoutSegments()
    }

    override fun setSize(width: Float, height: Float) {
        super.setSize(width, height)
        layoutSegments()
    }

    private fun rebuildSegments() {
        clearChildren()
        segmentActorsList.clear()
        for (opt in options) {
            val seg = SegmentActor(opt)
            segmentActorsList += seg
            addActor(seg)
        }
    }

    private fun layoutSegments() {
        if (segmentActorsList.isEmpty() || width <= 0f || height <= 0f) return
        val font = fontsProvider()?.keyBold ?: fontsProvider()?.command ?: fallbackFontProvider()
        val layout = GlyphLayout()
        val naturalWidths = FloatArray(segmentActorsList.size) { idx ->
            layout.setText(font, labelOf(segmentActorsList[idx].item))
            layout.width + 18f
        }
        val sumNatural = naturalWidths.sum().coerceAtLeast(1f)
        val even = naturalWidths.any { width * it / sumNatural < 32f }
        var cursorX = 0f
        for (i in segmentActorsList.indices) {
            val segW = if (i == segmentActorsList.lastIndex) {
                max(0f, width - cursorX)
            } else {
                val share = if (even) 1f / naturalWidths.size else naturalWidths[i] / sumNatural
                (width * share).roundToInt().toFloat()
            }
            segmentActorsList[i].setBounds(cursorX, 0f, segW, height)
            cursorX += segW
        }
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        val saved = batch.packedColor
        val theme = themeProvider.currentTheme()
        val white = skin.getRegion("white")
        OutGameDraw.fillRect(batch, white, x, y, width, height, theme.colors.well, parentAlpha)
        batch.packedColor = saved
        super.draw(batch, parentAlpha)
        // Crisp 1px dividers and outer frame
        var accumX = x
        for (i in 0 until segmentActorsList.size - 1) {
            accumX += segmentActorsList[i].width
            OutGameDraw.fillRect(batch, white, accumX, y + 1f, 1f, height - 2f, theme.colors.line, parentAlpha)
        }
        OutGameDraw.strokeRect(batch, white, x, y, width, height, 1f, theme.colors.line, parentAlpha)
        batch.packedColor = saved
    }

    private inner class SegmentActor(val item: T) : Actor() {
        private val glyphLayout = GlyphLayout()
        private var hovered = false

        init {
            touchable = Touchable.enabled
            addListener(object : InputListener() {
                override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                    if (pointer == -1) hovered = true
                }

                override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                    if (pointer == -1) hovered = false
                }

                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (pointer != 0 || !enabled) return false
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != 0 || !enabled) return
                    if (x in 0f..width && y in 0f..height) {
                        select(item)
                    }
                }
            })
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            val saved = batch.packedColor
            val theme = themeProvider.currentTheme()
            val white = skin.getRegion("white")
            val isActive = item == selected
            if (isActive) {
                OutGameDraw.fillRect(batch, white, x, y, width, height, theme.outGame.segActiveBg, parentAlpha)
            } else if (enabled && hovered) {
                OutGameDraw.fillRect(batch, white, x, y, width, height, theme.outGame.hoverSoft, parentAlpha)
            }

            val font = if (isActive) {
                fontsProvider()?.keyBold ?: fontsProvider()?.command ?: fallbackFontProvider()
            } else {
                fontsProvider()?.command ?: fontsProvider()?.body ?: fallbackFontProvider()
            }
            val fg = when {
                !enabled -> theme.colors.disabledText
                isActive -> theme.outGame.segActiveFg
                hovered -> theme.colors.boneHi
                else -> theme.colors.text
            }
            val text = OutGameDraw.ellipsizeMiddle(font, labelOf(item), width - 4f, glyphLayout)
            glyphLayout.setText(font, text)
            val prev = font.color.cpy()
            font.setColor(fg.r, fg.g, fg.b, fg.a * parentAlpha)
            font.draw(batch, text, x + (width - glyphLayout.width) * 0.5f, y + (height + glyphLayout.height) * 0.5f)
            font.color = prev
            batch.packedColor = saved
        }
    }
}

/**
 * Theme-synchronized text input field for `.tmx` / `.json` / pack directory path loading.
 */
internal class OutGameTextInput(
    private val skin: Skin,
    private val themeProvider: UiThemeProvider,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private var placeholderKey: String,
    initialText: String = "",
    private val onChanged: (String) -> Unit = {},
    private val onEnterPressed: () -> Unit = {},
) : Group() {

    private var lastTheme: UiTheme? = null
    private var lastFont: BitmapFont? = null
    private var lastLang: UiLanguage? = null
    private var headlessText: String = initialText

    val textField: TextField? = if (Gdx.app != null) {
        TextField(initialText, buildStyle(themeProvider.currentTheme())).apply {
            setOnlyFontChars(false)
            messageText = UiStrings.get(placeholderKey)
            addListener(object : ChangeListener() {
                override fun changed(event: ChangeEvent, actor: Actor) {
                    headlessText = text
                    onChanged(text)
                }
            })
            setTextFieldListener { _, c ->
                if (c == '\r' || c == '\n') {
                    onEnterPressed()
                }
            }
        }
    } else {
        null
    }

    var text: String
        get() = textField?.text ?: headlessText
        set(value) {
            headlessText = value
            if (textField != null && textField.text != value) {
                textField.text = value
            }
        }

    var enabled: Boolean = true
        set(value) {
            field = value
            textField?.isDisabled = !value
        }

    init {
        setTransform(false)
        if (textField != null) addActor(textField)
    }

    fun setPlaceholderKey(key: String) {
        placeholderKey = key
        textField?.messageText = UiStrings.get(key)
    }

    override fun setBounds(x: Float, y: Float, width: Float, height: Float) {
        super.setBounds(x, y, width, height)
        textField?.setBounds(0f, 0f, width, height)
    }

    private fun safeDrawable(color: Color, minW: Float = 0f, padLeft: Float = 0f, padRight: Float = 0f): Drawable {
        val d = runCatching { skin.newDrawable("white", color) }.getOrElse { BaseDrawable() }
        if (minW > 0f) d.minWidth = minW
        if (padLeft > 0f) d.leftWidth = padLeft
        if (padRight > 0f) d.rightWidth = padRight
        return d
    }

    private fun buildStyle(theme: UiTheme): TextField.TextFieldStyle {
        val font = fontsProvider()?.body ?: fallbackFontProvider()
        return TextField.TextFieldStyle().apply {
            this.font = font
            fontColor = theme.outGame.textStrong.cpy()
            disabledFontColor = theme.colors.disabledText.cpy()
            messageFont = fontsProvider()?.body ?: font
            messageFontColor = theme.colors.dim.cpy()
            background = safeDrawable(Color.CLEAR, padLeft = 10f, padRight = 10f)
            focusedBackground = safeDrawable(Color.CLEAR, padLeft = 10f, padRight = 10f)
            disabledBackground = safeDrawable(Color.CLEAR, padLeft = 10f, padRight = 10f)
            cursor = safeDrawable(theme.colors.rust, minW = 2f)
            selection = safeDrawable(theme.colors.queueProgress)
        }
    }

    override fun act(delta: Float) {
        super.act(delta)
        if (!isVisible) return
        val theme = themeProvider.currentTheme()
        val font = fontsProvider()?.body ?: fallbackFontProvider()
        if (textField != null && (lastTheme !== theme || lastFont !== font || lastLang != UiStrings.currentLanguage)) {
            lastTheme = theme
            lastFont = font
            lastLang = UiStrings.currentLanguage
            textField.style = buildStyle(theme)
            textField.messageText = UiStrings.get(placeholderKey)
        }
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        val saved = batch.packedColor
        val theme = themeProvider.currentTheme()
        val white = skin.getRegion("white")
        val focused = textField != null && stage?.keyboardFocus === textField
        val bg = if (!enabled) theme.colors.solid else theme.colors.well
        val border = when {
            !enabled -> theme.colors.hair
            focused -> theme.colors.rust
            else -> theme.colors.line
        }
        OutGameDraw.fillRect(batch, white, x, y, width, height, bg, parentAlpha)
        OutGameDraw.strokeRect(batch, white, x, y, width, height, 1f, border, parentAlpha)
        batch.packedColor = saved
        super.draw(batch, parentAlpha)
    }
}
