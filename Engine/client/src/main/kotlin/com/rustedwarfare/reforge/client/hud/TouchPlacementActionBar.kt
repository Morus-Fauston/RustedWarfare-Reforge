package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*

/**
 * Bottom-right touch placement action bar (`ADR-023` §7.1, §7.2 / `UI-P006-003`):
 * Flush left of the right sidebar (`sidebarLeft - 8 ref`), `8 ref` above bottom, `56×56 ref` buttons
 * with `8 ref` gap:
 * - Optional `[连排]` toggle (single-building Construction / GlobalBlueprintPlacement only).
 * - Optional `[清除]` button (`setRally` when an existing rally point is set).
 * - `[×]` cancel & exit placement mode.
 * - `[✓]` confirm placement & exit mode.
 * - Optional `[+]` confirm & keep placement mode open (Construction / GlobalBlueprint / StampPaste; hidden for skills & rally).
 *
 * Strictly 100% hidden and non-touchable whenever `effectiveTouchControls == false` (desktop / external mouse & keyboard).
 */
internal class TouchPlacementActionBar(
    private val skin: Skin,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val themeProvider: UiThemeProvider,
    private val touchOwnership: TouchPointerOwnership,
    private val onCancel: () -> Unit,
    private val onConfirm: () -> Unit,
    private val onContinue: () -> Unit,
    private val onToggleLine: () -> Unit,
    private val onClearRally: () -> Unit,
    private val onFlip180: () -> Unit = {},
    private val onCycleSpacing: () -> Unit = {},
    private val onCycleRallyTier: () -> Unit = {},
) : Group() {
    private val colors: UiThemeColors get() = themeProvider.currentTheme().colors
    private val outGame get() = themeProvider.currentTheme().outGame
    private val drawPrimitives = HudDrawPrimitives()

    private var activeLanguage: UiLanguage = UiLanguage.ZH
    private var showLine: Boolean = false
    private var lineActive: Boolean = false
    private var showClearRally: Boolean = false
    private var showConfirm: Boolean = true
    private var showContinue: Boolean = false
    private var showFormationControls: Boolean = false
    private var formationSpacingCaption: String = ""
    private var showRallyControls: Boolean = false
    private var rallyTierCaption: String = ""
    private var canConfirmValid: Boolean = false

    internal val barBounds = Rectangle()
    internal val lineRect = Rectangle()
    internal val clearRallyRect = Rectangle()
    internal val spacingRect = Rectangle()
    internal val flipRect = Rectangle()
    internal val rallyTierRect = Rectangle()
    internal val cancelRect = Rectangle()
    internal val confirmRect = Rectangle()
    internal val continueRect = Rectangle()

    private inner class BarButton(
        private val action: () -> Unit,
    ) : Actor() {
        var pressed: Boolean = false
            private set
        private var capturedPointer: Int = -1

        fun cancelPress() {
            if (capturedPointer != -1) {
                touchOwnership.release(capturedPointer)
                capturedPointer = -1
            }
            pressed = false
        }

        init {
            touchable = Touchable.disabled
            isVisible = false
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (!isVisible || button != Input.Buttons.LEFT || capturedPointer != -1) return false
                    if (!touchOwnership.claim(pointer, TouchPointerOwner.HUD_CONTROL)) return false
                    capturedPointer = pointer
                    pressed = true
                    return true
                }

                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (pointer == capturedPointer) {
                        pressed = x in 0f..width && y in 0f..height
                    }
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != capturedPointer) return
                    val fire = pressed && !event.isTouchFocusCancel && x in 0f..width && y in 0f..height
                    capturedPointer = -1
                    pressed = false
                    touchOwnership.release(pointer)
                    if (fire) action()
                }
            })
        }
    }

    private val btnLine = BarButton(onToggleLine)
    private val btnClearRally = BarButton(onClearRally)
    private val btnSpacing = BarButton(onCycleSpacing)
    private val btnFlip180 = BarButton(onFlip180)
    private val btnRallyTier = BarButton(onCycleRallyTier)
    private val btnCancel = BarButton(onCancel)
    private val btnConfirm = BarButton(onConfirm)
    private val btnContinue = BarButton(onContinue)

    init {
        isTransform = false
        touchable = Touchable.childrenOnly
        isVisible = false
        addActor(btnLine)
        addActor(btnClearRally)
        addActor(btnSpacing)
        addActor(btnFlip180)
        addActor(btnRallyTier)
        addActor(btnCancel)
        addActor(btnConfirm)
        addActor(btnContinue)
    }

    private fun titleFont(): BitmapFont = fontsProvider()?.title ?: fallbackFontProvider()
    private fun bodyFont(): BitmapFont = fontsProvider()?.body ?: fallbackFontProvider()
    private fun smallFont(): BitmapFont = fontsProvider()?.small ?: fallbackFontProvider()

    fun update(
        visible: Boolean,
        touchControls: Boolean,
        stageWidth: Float,
        stageHeight: Float,
        sidebarLeftX: Float,
        supportsContinue: Boolean,
        supportsLine: Boolean,
        lineModeActive: Boolean,
        canClearRally: Boolean,
        confirmValid: Boolean,
        language: UiLanguage,
        supportsConfirm: Boolean = true,
        safeBottom: Float = 0f,
        supportsFormationControls: Boolean = false,
        formationSpacingLabel: String = "",
        supportsRallyControls: Boolean = false,
        rallyTierLabel: String = "",
    ) {
        activeLanguage = language
        setBounds(0f, 0f, stageWidth.coerceAtLeast(1f), stageHeight.coerceAtLeast(1f))
        if (!visible || !touchControls) {
            hideAll()
            return
        }
        isVisible = true
        showLine = supportsLine
        lineActive = supportsLine && lineModeActive
        showClearRally = canClearRally
        showFormationControls = supportsFormationControls
        formationSpacingCaption = formationSpacingLabel
        showRallyControls = supportsRallyControls
        rallyTierCaption = rallyTierLabel
        showConfirm = supportsConfirm
        showContinue = supportsContinue && supportsConfirm
        canConfirmValid = confirmValid

        // Place buttons right-to-left flush against `sidebarLeftX - EDGE_MARGIN`, `safeBottom + EDGE_MARGIN` from bottom
        val y = safeBottom.coerceAtLeast(0f) + EDGE_MARGIN
        var rightX = (sidebarLeftX - EDGE_MARGIN).coerceAtLeast(BUTTON_SIZE + EDGE_MARGIN)
        var minLeftX = rightX

        fun placeRightToLeft(btn: BarButton, rect: Rectangle, enabled: Boolean) {
            if (!enabled) {
                disableButton(btn, rect)
                return
            }
            val bx = (rightX - BUTTON_SIZE).coerceAtLeast(EDGE_MARGIN)
            rect.set(bx, y, BUTTON_SIZE, BUTTON_SIZE)
            btn.setBounds(rect.x, rect.y, rect.width, rect.height)
            btn.isVisible = true
            btn.touchable = Touchable.enabled
            minLeftX = minOf(minLeftX, bx)
            rightX = bx - BUTTON_GAP
        }

        // Visual left-to-right order: [连排] [间距] [⇅] [档位] [清除] [×] [✓] [+]
        placeRightToLeft(btnContinue, continueRect, showContinue)
        placeRightToLeft(btnConfirm, confirmRect, showConfirm)
        placeRightToLeft(btnCancel, cancelRect, true)
        placeRightToLeft(btnClearRally, clearRallyRect, showClearRally)
        placeRightToLeft(btnRallyTier, rallyTierRect, showRallyControls)
        placeRightToLeft(btnFlip180, flipRect, showFormationControls)
        placeRightToLeft(btnSpacing, spacingRect, showFormationControls)
        placeRightToLeft(btnLine, lineRect, showLine)

        val rightMost = (sidebarLeftX - EDGE_MARGIN).coerceAtLeast(minLeftX + BUTTON_SIZE)
        barBounds.set(minLeftX, y, (rightMost - minLeftX).coerceAtLeast(BUTTON_SIZE), BUTTON_SIZE)
    }

    private fun hideAll() {
        isVisible = false
        showLine = false
        lineActive = false
        showClearRally = false
        showFormationControls = false
        formationSpacingCaption = ""
        showRallyControls = false
        rallyTierCaption = ""
        showConfirm = false
        showContinue = false
        canConfirmValid = false
        barBounds.set(0f, 0f, 0f, 0f)
        disableButton(btnLine, lineRect)
        disableButton(btnClearRally, clearRallyRect)
        disableButton(btnSpacing, spacingRect)
        disableButton(btnFlip180, flipRect)
        disableButton(btnRallyTier, rallyTierRect)
        disableButton(btnCancel, cancelRect)
        disableButton(btnConfirm, confirmRect)
        disableButton(btnContinue, continueRect)
    }

    private fun disableButton(btn: BarButton, rect: Rectangle) {
        btn.cancelPress()
        btn.isVisible = false
        btn.touchable = Touchable.disabled
        btn.setBounds(0f, 0f, 0f, 0f)
        rect.set(0f, 0f, 0f, 0f)
    }

    fun cancelActivePresses() {
        btnLine.cancelPress()
        btnClearRally.cancelPress()
        btnSpacing.cancelPress()
        btnFlip180.cancelPress()
        btnRallyTier.cancelPress()
        btnCancel.cancelPress()
        btnConfirm.cancelPress()
        btnContinue.cancelPress()
    }

    fun containsPoint(stageX: Float, stageY: Float): Boolean {
        if (!isVisible) return false
        if (showLine && lineRect.contains(stageX, stageY)) return true
        if (showFormationControls && (spacingRect.contains(stageX, stageY) || flipRect.contains(stageX, stageY))) return true
        if (showRallyControls && rallyTierRect.contains(stageX, stageY)) return true
        if (showClearRally && clearRallyRect.contains(stageX, stageY)) return true
        if (cancelRect.contains(stageX, stageY)) return true
        if (showConfirm && confirmRect.contains(stageX, stageY)) return true
        if (showContinue && continueRect.contains(stageX, stageY)) return true
        return false
    }

    fun drawnActions(): List<DrawnAction> {
        if (!isVisible) return emptyList()
        val out = mutableListOf<DrawnAction>()
        if (showLine) {
            out += DrawnAction("touch-place-line", btnLine, UiStrings.get("touch.place.line", activeLanguage), enabled = true)
        }
        if (showFormationControls) {
            val spacingLabel = formationSpacingCaption.ifEmpty { UiStrings.get("hud.formation.spacing.standard", activeLanguage) }
            out += DrawnAction("touch-place-spacing", btnSpacing, spacingLabel, enabled = true)
            out += DrawnAction("touch-place-flip", btnFlip180, UiStrings.get("hud.formation.flip", activeLanguage), enabled = true)
        }
        if (showRallyControls) {
            val tierLabel = rallyTierCaption.ifEmpty { UiStrings.get("hud.rally.tierShort.standard85", activeLanguage) }
            out += DrawnAction("touch-place-rally-tier", btnRallyTier, tierLabel, enabled = true)
        }
        if (showClearRally) {
            out += DrawnAction("touch-place-clear-rally", btnClearRally, UiStrings.get("touch.place.clearRally", activeLanguage), enabled = true)
        }
        out += DrawnAction("touch-place-cancel", btnCancel, UiStrings.get("touch.place.cancel", activeLanguage), enabled = true)
        if (showConfirm) {
            out += DrawnAction("touch-place-confirm", btnConfirm, UiStrings.get("touch.place.confirm", activeLanguage), enabled = true)
        }
        if (showContinue) {
            out += DrawnAction("touch-place-continue", btnContinue, UiStrings.get("touch.place.continue", activeLanguage), enabled = true)
        }
        return out
    }

    internal fun lineActorForTest(): Actor = btnLine
    internal fun clearRallyActorForTest(): Actor = btnClearRally
    internal fun spacingActorForTest(): Actor = btnSpacing
    internal fun flipActorForTest(): Actor = btnFlip180
    internal fun rallyTierActorForTest(): Actor = btnRallyTier
    internal fun cancelActorForTest(): Actor = btnCancel
    internal fun confirmActorForTest(): Actor = btnConfirm
    internal fun continueActorForTest(): Actor = btnContinue

    override fun draw(batch: Batch, parentAlpha: Float) {
        if (!isVisible) return
        val white = skin.getRegion("white")
        val origColor = batch.packedColor

        if (showLine) {
            val bg = when {
                lineActive -> colors.rust
                btnLine.pressed -> colors.cellHover
                else -> colors.solid
            }
            val border = if (lineActive) colors.amber else colors.line
            val fg = if (lineActive) colors.well else colors.text
            drawActionTile(
                batch = batch,
                white = white,
                rect = lineRect,
                symbol = "≡",
                caption = UiStrings.get("touch.place.line", activeLanguage),
                bg = bg,
                border = border,
                fg = fg,
                doubleBorder = lineActive,
                alpha = parentAlpha,
            )
        }

        if (showClearRally) {
            val bg = if (btnClearRally.pressed) outGame.dangerHoverBg else outGame.dangerBg
            val fg = if (btnClearRally.pressed) outGame.dangerHoverFg else outGame.dangerFg
            drawActionTile(
                batch = batch,
                white = white,
                rect = clearRallyRect,
                symbol = "−",
                caption = UiStrings.get("touch.place.clearRally", activeLanguage),
                bg = bg,
                border = colors.foe,
                fg = fg,
                doubleBorder = false,
                alpha = parentAlpha,
            )
        }

        if (showFormationControls) {
            drawActionTile(
                batch = batch,
                white = white,
                rect = spacingRect,
                symbol = "↔",
                caption = formationSpacingCaption.ifEmpty { UiStrings.get("hud.formation.spacing.standard", activeLanguage) },
                bg = if (btnSpacing.pressed) colors.cellHover else colors.solid,
                border = colors.line,
                fg = colors.text,
                doubleBorder = false,
                alpha = parentAlpha,
            )
            drawActionTile(
                batch = batch,
                white = white,
                rect = flipRect,
                symbol = "⇅",
                caption = UiStrings.get("hud.formation.flip", activeLanguage),
                bg = if (btnFlip180.pressed) colors.cellHover else colors.solid,
                border = colors.line,
                fg = colors.text,
                doubleBorder = false,
                alpha = parentAlpha,
            )
        }

        if (showRallyControls) {
            drawActionTile(
                batch = batch,
                white = white,
                rect = rallyTierRect,
                symbol = "%",
                caption = rallyTierCaption.ifEmpty { UiStrings.get("hud.rally.tierShort.standard85", activeLanguage) },
                bg = if (btnRallyTier.pressed) colors.cellHover else colors.solid,
                border = colors.amber,
                fg = colors.text,
                doubleBorder = false,
                alpha = parentAlpha,
            )
        }

        // [×] Cancel
        drawActionTile(
            batch = batch,
            white = white,
            rect = cancelRect,
            symbol = "×",
            caption = UiStrings.get("touch.place.cancel", activeLanguage),
            bg = if (btnCancel.pressed) outGame.dangerHoverBg else colors.solid,
            border = if (btnCancel.pressed) colors.foe else colors.line,
            fg = if (btnCancel.pressed) outGame.dangerHoverFg else colors.foe,
            doubleBorder = false,
            alpha = parentAlpha,
        )

        // [✓] Confirm
        if (showConfirm) {
            val confirmBg = when {
                !canConfirmValid -> colors.cell
                btnConfirm.pressed -> colors.boneHi
                else -> colors.value
            }
            val confirmBorder = if (canConfirmValid) colors.boneHi else colors.amber
            val confirmFg = if (canConfirmValid) colors.well else colors.amber
            drawActionTile(
                batch = batch,
                white = white,
                rect = confirmRect,
                symbol = "✓",
                caption = UiStrings.get("touch.place.confirm", activeLanguage),
                bg = confirmBg,
                border = confirmBorder,
                fg = confirmFg,
                doubleBorder = canConfirmValid,
                alpha = parentAlpha,
            )
        }

        // [+] Continuous place
        if (showContinue) {
            val contBg = when {
                !canConfirmValid -> colors.cell
                btnContinue.pressed -> colors.boneHi
                else -> colors.bone
            }
            val contBorder = if (canConfirmValid) colors.rust else colors.line
            val contFg = if (canConfirmValid) colors.ink else colors.dim
            drawActionTile(
                batch = batch,
                white = white,
                rect = continueRect,
                symbol = "+",
                caption = UiStrings.get("touch.place.continue", activeLanguage),
                bg = contBg,
                border = contBorder,
                fg = contFg,
                doubleBorder = false,
                alpha = parentAlpha,
            )
        }

        batch.packedColor = origColor
    }

    private fun drawActionTile(
        batch: Batch,
        white: com.badlogic.gdx.graphics.g2d.TextureRegion,
        rect: Rectangle,
        symbol: String,
        caption: String,
        bg: com.badlogic.gdx.graphics.Color,
        border: com.badlogic.gdx.graphics.Color,
        fg: com.badlogic.gdx.graphics.Color,
        doubleBorder: Boolean,
        alpha: Float,
    ) {
        drawPrimitives.fillRect(batch, white, rect.x, rect.y, rect.width, rect.height, bg, alpha * 0.96f)
        drawPrimitives.strokeRect(batch, white, rect.x, rect.y, rect.width, rect.height, border, alpha)
        if (doubleBorder) {
            drawPrimitives.strokeRect(batch, white, rect.x + 1f, rect.y + 1f, rect.width - 2f, rect.height - 2f, border, alpha)
        }
        val cx = rect.x + rect.width * 0.5f
        drawPrimitives.drawTextCenter(batch, titleFont(), symbol, cx, rect.y + rect.height * 0.64f, fg, alpha)
        drawPrimitives.drawTextCenter(batch, smallFont(), caption, cx, rect.y + rect.height * 0.24f, fg, alpha)
    }

    companion object {
        const val BUTTON_SIZE: Float = 56f
        const val BUTTON_GAP: Float = 8f
        const val EDGE_MARGIN: Float = 8f
    }
}
