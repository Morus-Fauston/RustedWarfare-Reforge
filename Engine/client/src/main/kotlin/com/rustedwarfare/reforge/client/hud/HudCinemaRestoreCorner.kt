package com.rustedwarfare.reforge.client.hud

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.assets.DisplaySafeInsets
import com.rustedwarfare.reforge.client.assets.UiFontSet
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.client.assets.UiTheme
import com.rustedwarfare.reforge.client.assets.UiThemeColors
import com.rustedwarfare.reforge.client.assets.UiThemeProvider
import com.rustedwarfare.reforge.client.input.KeyBindAction
import com.rustedwarfare.reforge.client.input.KeyBindings

/**
 * Unobtrusive top-right hot-zone restore micro-pill active ONLY during Cinema Mode (`ENG-P041-003`):
 * - Invisible (0 pixels drawn) during normal clean capture;
 * - Reveals a subtle translucent "Restore HUD (F10)" pill when the pointer enters the top-right
 *   corner hot-zone or when touched on touch devices; clicking immediately exits Cinema Mode.
 */
internal class HudCinemaRestoreCorner(
    private val skin: Skin,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
    private val onRestoreHud: () -> Unit,
) : Actor() {
    private val colors: UiThemeColors get() = themeProvider.currentTheme().colors
    private val drawPrimitives = HudDrawPrimitives()

    private var cinemaActive: Boolean = false
    private var hovered: Boolean = false
    private var touchRevealTimerSec: Float = 0f
    private var forceRevealedForTest: Boolean = false
    private var language: UiLanguage = UiLanguage.ZH
    private var resolvedRestoreLabel: String = ""

    val isPillRevealed: Boolean
        get() = cinemaActive && (hovered || touchRevealTimerSec > 0f || forceRevealedForTest)

    init {
        isVisible = false
        touchable = Touchable.disabled
        addListener(object : InputListener() {
            override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                if (pointer == -1 && cinemaActive) hovered = true
            }

            override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                if (pointer == -1) hovered = false
            }

            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (!cinemaActive || button != Input.Buttons.LEFT) return false
                if (!isPillRevealed) {
                    touchRevealTimerSec = 3.0f
                    event.stop()
                    return true
                }
                event.stop()
                return true
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (!cinemaActive || event.isTouchFocusCancel) return
                if (x in 0f..width && y in 0f..height) {
                    onRestoreHud()
                }
                event.stop()
            }
        })
    }

    fun setForceRevealedForTest(revealed: Boolean) {
        forceRevealedForTest = revealed
    }

    internal fun resolvedRestoreLabelForTest(): String = resolvedRestoreLabel

    fun update(
        cinemaModeEnabled: Boolean,
        stageWidth: Float,
        stageHeight: Float,
        safeInsets: DisplaySafeInsets,
        lang: UiLanguage,
        keyBindings: KeyBindings = KeyBindings.DEFAULT,
    ) {
        cinemaActive = cinemaModeEnabled
        language = lang
        val cinemaChord = keyBindings.chordOf(KeyBindAction.REPLAY_TOGGLE_CINEMA_MODE)
        val keyHint = if (cinemaChord.isUnbound) "Esc" else cinemaChord.shortBadgeLabel(lang)
        resolvedRestoreLabel = UiStrings.format("director.restoreHud", "KEY" to keyHint, language = lang)
        if (!cinemaModeEnabled) {
            isVisible = false
            touchable = Touchable.disabled
            hovered = false
            touchRevealTimerSec = 0f
            forceRevealedForTest = false
            setBounds(0f, 0f, 0f, 0f)
            return
        }
        isVisible = true
        touchable = Touchable.enabled
        val w = HOTZONE_WIDTH
        val h = HOTZONE_HEIGHT
        val x = (stageWidth - safeInsets.right.coerceAtLeast(0f) - w - 8f).coerceAtLeast(8f)
        val y = (stageHeight - safeInsets.top.coerceAtLeast(0f) - h - 8f).coerceAtLeast(8f)
        setBounds(x, y, w, h)
    }

    override fun act(delta: Float) {
        super.act(delta)
        if (touchRevealTimerSec > 0f) {
            touchRevealTimerSec = (touchRevealTimerSec - delta).coerceAtLeast(0f)
        }
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        if (!isPillRevealed) return
        val white = skin.getRegion("white")
        val orig = batch.packedColor
        val alpha = parentAlpha * 0.78f
        val pillH = 26f
        val pillY = y + height - pillH
        drawPrimitives.fillRect(batch, white, x, pillY, width, pillH, colors.solid, alpha)
        drawPrimitives.strokeRect(batch, white, x, pillY, width, pillH, colors.line, alpha)
        val font = fontsProvider()?.small ?: fontsProvider()?.body ?: fallbackFontProvider()
        val rawLabel = resolvedRestoreLabel.ifEmpty {
            UiStrings.format(
                "director.restoreHud",
                "KEY" to KeyBindings.DEFAULT.badgeOf(KeyBindAction.REPLAY_TOGGLE_CINEMA_MODE, language),
                language = language,
            )
        }
        val label = drawPrimitives.ellipsize(font, rawLabel, width - 10f)
        drawPrimitives.drawTextCenter(batch, font, label, x + width * 0.5f, pillY + pillH * 0.5f, colors.boneHi, parentAlpha * 0.92f)
        batch.packedColor = orig
    }

    companion object {
        const val HOTZONE_WIDTH: Float = 128f
        const val HOTZONE_HEIGHT: Float = 44f
    }
}

/**
 * Renders ONLY map-authored `Text Display` (`HudTacticalBannerOverlay` + `HudScreenTextOverlay`)
 * during Cinema Mode when `cinemaHideMapText == false` (`ENG-P041-003`), keeping all system HUD
 * chrome 100% hidden. Extracted as an extension so [InGameHudOverlay] stays below the 950-line guard.
 */
internal fun InGameHudOverlay.drawCinemaScreenTextOnly(batch: Batch, parentAlpha: Float) {
    val white = skin.getRegion("white")
    val orig = batch.packedColor
    val body = fontsProvider()?.body ?: fallbackFontProvider()
    val bold = fontsProvider()?.keyBold
    val bannerOffset = tacticalBannerOverlay.draw(
        batch, white, body, bold, themeProvider.currentTheme(),
        stageW, stageH, activeSafeInsets, tacticalBannerMultiWorld, parentAlpha,
        fullWidthCinema = true,
    )
    screenTextOverlay.draw(
        batch, white, body, bold, themeProvider.currentTheme(),
        stageW, stageH, activeSafeInsets, tacticalBannerMultiWorld, bannerOffset, parentAlpha,
        fullWidthCinema = true,
    )
    batch.packedColor = orig
}
