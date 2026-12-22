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
 * Compact unified dropdown with a **single-piece geometric downward triangle** and optional
 * semantic tinting for Team and Spawn Point columns (UI Supplement §4.1).
 *
 * Keep ordinary labels intact. Bound external pack names to the available cell.
 */
internal class UnifiedDropdown<T>(
    private val skin: Skin,
    private val themeProvider: UiThemeProvider,
    private val iconsProvider: () -> OutGameControlIcons?,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    options: List<T>,
    initialSelected: T,
    private val labelOf: (T) -> String,
    var tintColorProvider: (() -> Color?)? = null,
    private val useMonoFont: Boolean = false,
    private val soundSink: UiSoundSink = UiSoundSink.NONE,
    private val onSelected: (T) -> Unit,
) : Actor() {

    var options: List<T> = options.toList()
        private set

    var selected: T = initialSelected
        private set

    var enabled: Boolean = true

    private val glyphLayout = GlyphLayout()
    private val stageCoordTmp = Vector2()
    private var hovered = false
    private var popupOverlay: Group? = null

    val isPopupOpen: Boolean
        get() = popupOverlay?.stage != null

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
                    togglePopup()
                }
            }
        })
    }

    fun setOptionsAndSelection(newOptions: List<T>, newSelected: T) {
        closePopup()
        options = newOptions.toList()
        selected = newSelected
    }

    fun setSelectedSilently(value: T) {
        selected = value
    }

    fun select(value: T) {
        closePopup()
        if (!enabled || value !in options) return
        if (selected != value) {
            selected = value
            onSelected(value)
            soundSink.play(ClientUiSoundCue.UI_TAB_SWITCH)
        }
    }

    fun cycleNext() {
        closePopup()
        if (!enabled || options.isEmpty()) return
        val idx = options.indexOf(selected)
        val next = options[(idx + 1).coerceAtLeast(0) % options.size]
        select(next)
    }

    fun togglePopup() {
        if (isPopupOpen) {
            closePopup()
        } else {
            openPopup()
        }
    }

    fun closePopup() {
        val existing = popupOverlay ?: return
        popupOverlay = null
        existing.remove()
    }

    private fun openPopup() {
        val currentStage: Stage = stage ?: run {
            // In pure headless tests without a Stage, cycling gives deterministic direct selection
            cycleNext()
            return
        }
        closeAllOpenDropdowns(currentStage)

        val overlay = Group().apply {
            name = POPUP_OVERLAY_ACTOR_NAME
            userObject = this@UnifiedDropdown
            setTransform(false)
            setBounds(0f, 0f, currentStage.width, currentStage.height)
        }

        // Fullscreen transparent click-catcher so clicking anywhere outside dismisses cleanly
        val backdropCatcher = Actor().apply {
            setBounds(0f, 0f, currentStage.width, currentStage.height)
            touchable = Touchable.enabled
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    closePopup()
                    return true
                }

                override fun keyDown(event: InputEvent, keycode: Int): Boolean {
                    if (keycode == Input.Keys.ESCAPE || keycode == Input.Keys.BACK) {
                        closePopup()
                        return true
                    }
                    return false
                }
            })
        }
        overlay.addActor(backdropCatcher)

        localToStageCoordinates(stageCoordTmp.set(0f, 0f))
        val layer = firstAscendant(SafePageLayer::class.java)
        layer?.stageToLocalCoordinates(stageCoordTmp)
        val viewWidth = layer?.width ?: currentStage.width
        val viewHeight = layer?.height ?: currentStage.height
        val anchorX = stageCoordTmp.x
        val anchorY = stageCoordTmp.y

        val font = resolveFont(bold = false, sampleText = options.joinToString("") { labelOf(it) })
        var maxTextW = 0f
        for (opt in options) {
            glyphLayout.setText(font, labelOf(opt))
            maxTextW = max(maxTextW, glyphLayout.width)
        }
        val rowH = min(max(28f, height), (viewHeight - 20f) / options.size.coerceAtLeast(1))
        val popupW = popupWidth(width, maxTextW, viewWidth)
        val popupH = options.size * rowH + 4f

        val placeBelowY = anchorY - popupH - 2f
        val popupY = if (placeBelowY >= 8f) {
            placeBelowY
        } else {
            min(viewHeight - popupH - 8f, anchorY + height + 2f).coerceAtLeast(8f)
        }
        val popupX = anchorX.coerceIn(8f, max(8f, viewWidth - popupW - 8f))

        val listBox = object : Group() {
            init {
                setTransform(false)
                setBounds(popupX, popupY, popupW, popupH)
            }

            override fun draw(batch: Batch, parentAlpha: Float) {
                val saved = batch.packedColor
                val theme = themeProvider.currentTheme()
                val white = skin.getRegion("white")
                val shadow = theme.outGame.panelShadow
                if (shadow.a > 0f) {
                    OutGameDraw.fillRect(batch, white, x + 2f, y - 4f, width, height, shadow, parentAlpha)
                }
                OutGameDraw.fillRect(batch, white, x, y, width, height, theme.colors.solid, parentAlpha)
                batch.packedColor = saved
                super.draw(batch, parentAlpha)
                OutGameDraw.strokeRect(batch, white, x, y, width, height, 1f, theme.colors.popupBorder, parentAlpha)
                batch.packedColor = saved
            }
        }

        options.forEachIndexed { idx, opt ->
            val ry = popupH - 2f - (idx + 1) * rowH
            val optionActor = object : Actor() {
                private var optHover = false

                init {
                    setBounds(2f, ry, popupW - 4f, rowH)
                    touchable = Touchable.enabled
                    addListener(object : InputListener() {
                        override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                            if (pointer == -1) optHover = true
                        }

                        override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                            if (pointer == -1) optHover = false
                        }

                        override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean =
                            pointer == 0

                        override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                            if (pointer == 0 && x in 0f..width && y in 0f..height) {
                                select(opt)
                            }
                        }
                    })
                }

                override fun draw(batch: Batch, parentAlpha: Float) {
                    val saved = batch.packedColor
                    val theme = themeProvider.currentTheme()
                    val white = skin.getRegion("white")
                    val isSel = opt == selected
                    when {
                        optHover -> OutGameDraw.fillRect(batch, white, x, y, width, height, theme.colors.cellHover, parentAlpha)
                        isSel -> OutGameDraw.fillRect(batch, white, x, y, width, height, theme.outGame.hoverSoft, parentAlpha)
                    }
                    if (isSel) {
                        OutGameDraw.fillRect(batch, white, x, y + 3f, 2f, height - 6f, theme.colors.rust, parentAlpha)
                    }
                    val raw = labelOf(opt)
                    val f = resolveFont(bold = isSel, sampleText = raw)
                    val text = OutGameDraw.ellipsizeMiddle(f, raw, width - 18f, glyphLayout)
                    glyphLayout.setText(f, text)
                    val fg = if (isSel || optHover) theme.outGame.textStrong else theme.colors.text
                    val prev = f.color.cpy()
                    f.setColor(fg.r, fg.g, fg.b, fg.a * parentAlpha)
                    f.draw(batch, text, x + 9f, y + (height + glyphLayout.height) * 0.5f)
                    f.color = prev
                    batch.packedColor = saved
                }
            }
            listBox.addActor(optionActor)
        }

        if (layer == null) overlay.addActor(listBox) else {
            overlay.addActor(Group().apply {
                touchable = Touchable.childrenOnly
                setBounds(layer.x, layer.y, viewWidth, viewHeight)
                setScale(layer.scaleX)
                addActor(listBox)
            })
        }
        currentStage.addActor(overlay)
        overlay.toFront()
        currentStage.keyboardFocus = backdropCatcher
        popupOverlay = overlay
        soundSink.play(ClientUiSoundCue.UI_TAB_SWITCH)
    }

    private fun resolveFont(bold: Boolean, sampleText: String = ""): BitmapFont {
        val fs = fontsProvider()
        val pureAscii = sampleText.all { it.code in 32..126 }
        return when {
            useMonoFont && pureAscii -> fs?.countMono ?: fs?.smallMono ?: fs?.keyBold ?: fallbackFontProvider()
            bold -> fs?.keyBold ?: fs?.command ?: fallbackFontProvider()
            else -> fs?.command ?: fs?.body ?: fallbackFontProvider()
        }
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        val saved = batch.packedColor
        val theme = themeProvider.currentTheme()
        val white = skin.getRegion("white")
        val tint = tintColorProvider?.invoke()
        val activeHover = enabled && (hovered || isPopupOpen)

        val bg: Color
        val border: Color
        val textFg: Color
        val chevronFg: Color

        if (tint != null) {
            val fillAlpha = (theme.metrics.tintedDropdownFillAlpha + if (activeHover) 0.10f else 0f).coerceIn(0f, 0.90f)
            val borderAlpha = (theme.metrics.tintedDropdownBorderAlpha + if (activeHover) 0.12f else 0f).coerceIn(0f, 1f)
            bg = theme.colors.cell.cpy().lerp(tint, fillAlpha).apply { a = 1f }
            border = theme.colors.line.cpy().lerp(tint, borderAlpha).apply { a = 1f }
            val candidateFg = if (enabled) theme.outGame.tintedDropdownFg else theme.colors.disabledText
            // Ensure readable contrast if a bright player swatch (e.g. P10 silver) produces a high-luminance fill on dark theme
            val fillLuma = 0.2126f * bg.r + 0.7152f * bg.g + 0.0722f * bg.b
            val fgLuma = 0.2126f * candidateFg.r + 0.7152f * candidateFg.g + 0.0722f * candidateFg.b
            textFg = if (enabled && fillLuma > 0.56f && fgLuma > 0.56f) theme.colors.ink else candidateFg
            chevronFg = textFg.cpy().apply { a *= 0.86f }
        } else {
            bg = when {
                !enabled -> theme.colors.well
                activeHover -> theme.colors.cellHover
                else -> theme.colors.cell
            }
            border = when {
                !enabled -> theme.colors.hair
                isPopupOpen -> theme.colors.rust
                activeHover -> theme.colors.value
                else -> theme.colors.line
            }
            textFg = if (!enabled) theme.colors.disabledText else theme.outGame.textStrong
            chevronFg = if (!enabled) theme.colors.disabledText else if (activeHover) theme.outGame.textStrong else theme.colors.dim
        }

        OutGameDraw.fillRect(batch, white, x, y, width, height, bg, parentAlpha)
        OutGameDraw.strokeRect(batch, white, x, y, width, height, 1f, border, parentAlpha)

        val raw = labelOf(selected)
        val font = resolveFont(bold = tint != null, sampleText = raw)
        val text = OutGameDraw.ellipsizeMiddle(font, raw, width - 28f, glyphLayout)
        glyphLayout.setText(font, text)
        val prev = font.color.cpy()
        font.setColor(textFg.r, textFg.g, textFg.b, textFg.a * parentAlpha)
        val padLeft = if (width <= 62f) 8f else 10f
        font.draw(batch, text, x + padLeft, y + (height + glyphLayout.height) * 0.5f)
        font.color = prev

        // Single-piece downward triangle chevron (zero seam crack)
        val chevW = 8.5f
        val chevH = 5.5f
        val chevX = x + width - (if (width <= 62f) 7f else 9f) - chevW
        val chevY = y + (height - chevH) * 0.5f
        val region = iconsProvider()?.chevronRegion()
        if (region != null) {
            batch.setColor(chevronFg.r, chevronFg.g, chevronFg.b, chevronFg.a * parentAlpha)
            batch.draw(region, chevX, chevY, chevW, chevH)
        } else {
            // Pure integer scanline triangle fallback when Gdx.gl == null
            val rows = 5
            for (r in 0 until rows) {
                val frac = r.toFloat() / (rows - 1).toFloat()
                val span = chevW * (1f - frac)
                if (span >= 1f) {
                    OutGameDraw.fillRect(
                        batch,
                        white,
                        chevX + (chevW - span) * 0.5f,
                        chevY + chevH - 1f - r,
                        span,
                        1f,
                        chevronFg,
                        parentAlpha,
                    )
                }
            }
        }
        batch.packedColor = saved
    }

    companion object {
        internal fun popupWidth(anchor: Float, text: Float, view: Float): Float =
            min(max(anchor, text + 26f), view - 16f)

        const val POPUP_OVERLAY_ACTOR_NAME: String = "outgame-dropdown-popup"

        fun closeAllOpenDropdowns(stage: Stage?): Boolean {
            val s = stage ?: return false
            var closedAny = false
            val snapshot = s.actors.toArray()
            for (actor in snapshot) {
                if (actor != null && actor.name == POPUP_OVERLAY_ACTOR_NAME) {
                    val owner = actor.userObject as? UnifiedDropdown<*>
                    if (owner != null) {
                        owner.closePopup()
                    } else {
                        actor.remove()
                    }
                    closedAny = true
                }
            }
            return closedAny
        }

        fun bringOpenDropdownsToFront(stage: Stage?) {
            val s = stage ?: return
            val snapshot = s.actors.toArray()
            for (actor in snapshot) {
                if (actor != null && actor.name == POPUP_OVERLAY_ACTOR_NAME) {
                    actor.toFront()
                }
            }
        }
    }
}
