package com.rustedwarfare.reforge.client.outgame
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.g2d.PixmapPacker
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator
import com.badlogic.gdx.utils.GdxNativesLoader
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.hud.*

/**
 * Out-game Main Menu screen (`OutGameRoute.MAIN_MENU`, UI Supplement §3 & `RWRE-logo.svg` / `主菜单字效版.html`):
 * - Frameless floating `RWRE` ordnance stencil vector logo aligned with the left menu column;
 * - Frameless 5-row menu (`遭遇战 / 单位图鉴 / 测试与沙盒 / 设置 / 退出`) with `12×12` solid `rust` marker on active row;
 * - Dark-theme-only diagonal hatched extruded selected text (`theme.features.mainMenuExtrudeText`);
 * - Frameless top-right `RustedWarfare-Reforge` + right-aligned version;
 * - Frameless bottom-right `© Fauston Morus & Rust Tech`;
 * - Centered two-step exit confirmation modal when `appShell.exitConfirmVisible` is active.
 */
internal class MainMenuScreen(
    private val skin: Skin,
    private val appShell: AppShell,
    private val themeProvider: UiThemeProvider,
    private val assetResolverProvider: () -> UiThemeAssetResolver,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val scaleProvider: () -> Float,
    private val touchControlsProvider: () -> Boolean = { false },
    private val touchPresetChosenProvider: () -> Boolean = { true },
    private val onChooseTouchPreset: (TouchControlPreset) -> Unit = {},
    private val onSelectSkirmish: () -> Unit,
    private val onSelectEncyclopedia: () -> Unit = {},
    private val onSelectSandbox: () -> Unit,
    private val onSelectSettings: () -> Unit,
    private val onSelectQuit: () -> Unit,
    private val soundSink: UiSoundSink = UiSoundSink.NONE,
) : Group(), AutoCloseable {
    constructor(
        skin: Skin,
        appShell: AppShell,
        themeProvider: UiThemeProvider,
        assetResolverProvider: () -> UiThemeAssetResolver,
        fontsProvider: () -> UiFontSet?,
        fallbackFontProvider: () -> BitmapFont,
        scaleProvider: () -> Float,
        touchControls: Boolean,
        onSelectSkirmish: () -> Unit,
        onSelectSandbox: () -> Unit,
        onSelectSettings: () -> Unit,
        onSelectQuit: () -> Unit,
        soundSink: UiSoundSink = UiSoundSink.NONE,
    ) : this(
        skin = skin,
        appShell = appShell,
        themeProvider = themeProvider,
        assetResolverProvider = assetResolverProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        scaleProvider = scaleProvider,
        touchControlsProvider = { touchControls },
        touchPresetChosenProvider = { true },
        onChooseTouchPreset = {},
        onSelectSkirmish = onSelectSkirmish,
        onSelectSandbox = onSelectSandbox,
        onSelectSettings = onSelectSettings,
        onSelectQuit = onSelectQuit,
        soundSink = soundSink,
    )

    val touchPresetOnboardingVisible: Boolean
        get() = touchControlsProvider() && !touchPresetChosenProvider() && !appShell.exitConfirmVisible

    enum class MenuItemKind(val labelKey: String, val actionId: String) {
        SKIRMISH("mainMenu.skirmish", "skirmish-setup"),
        ENCYCLOPEDIA("encyclopedia.title", "main-menu-encyclopedia"),
        SANDBOX("mainMenu.sandbox", "main-menu-sandbox"),
        SETTINGS("mainMenu.settings", "main-menu-settings"),
        QUIT("mainMenu.quit", "main-menu-quit"),
    }

    private data class ExtrudeCacheKey(
        val text: String,
        val scaleBits: Int,
        val accentBits: Int,
        val strokeBits: Int,
        val faceBits: Int,
        val fontBoldPath: String,
        val packRootsHash: Int,
    )

    private data class CachedExtrudeEntry(
        val texture: Texture,
        val marginStage: Float,
        val logicalWidth: Float,
        val logicalHeight: Float,
        val faceHeightStage: Float,
    )

    var selectedIndex: Int = 0
        private set

    private val glyphLayout = GlyphLayout()
    internal var projectTitleLeft = 0f
        private set
    internal val logoActor = RwreLogoActor(themeProvider, scaleProvider)
    private val rowActors = ArrayList<MenuRowActor>(MenuItemKind.entries.size)
    private val extrudeCache = LinkedHashMap<ExtrudeCacheKey, CachedExtrudeEntry>()

    // Exit confirmation modal buttons (`appShell.exitConfirmVisible`)
    private var confirmCancelHovered = false
    private var confirmOkHovered = false

    val confirmCancelActor: Actor = ModalButtonActor(isPrimary = false, labelKey = "mainMenu.quitConfirmCancel") {
        soundSink.play(ClientUiSoundCue.UI_MODAL_CLOSE)
        appShell.closeModal(AppShell.MODAL_EXIT_CONFIRM)
        syncModalInteractiveState()
    }

    val confirmOkActor: Actor = ModalButtonActor(isPrimary = true, labelKey = "mainMenu.quitConfirmOk") {
        soundSink.play(ClientUiSoundCue.UI_CLICK)
        appShell.confirmExit()
        syncModalInteractiveState()
    }

    // First-launch touch preset onboarding cards (`ADR-023` §4.4 / `UI-P006-001`)
    val onboardingModernCardActor: Actor = TouchPresetCardActor(
        preset = TouchControlPreset.MODERN,
        recommended = true,
        titleKey = "touchOnboarding.modernTitle",
        descKey = "touchOnboarding.modernDesc",
    ) {
        chooseTouchPreset(TouchControlPreset.MODERN)
    }

    val onboardingClassicCardActor: Actor = TouchPresetCardActor(
        preset = TouchControlPreset.CLASSIC,
        recommended = false,
        titleKey = "touchOnboarding.classicTitle",
        descKey = "touchOnboarding.classicDesc",
    ) {
        chooseTouchPreset(TouchControlPreset.CLASSIC)
    }

    private var modalCardX = 0f
    private var modalCardY = 0f
    private var modalCardW = 380f
    private var modalCardH = 152f
    private var onboardingModalX = 0f
    private var onboardingModalY = 0f
    private var onboardingModalW = 620f
    private var onboardingModalH = 312f
    private var lastSyncedModalOpen: Boolean? = null
    private var lastSyncedOnboardingOpen: Boolean? = null

    fun rowActorForTest(index: Int): Actor = rowActors[index]

    fun chooseTouchPreset(preset: TouchControlPreset) {
        soundSink.play(ClientUiSoundCue.UI_CLICK)
        onChooseTouchPreset(preset)
        syncModalInteractiveState()
    }

    init {
        setTransform(false)
        addActor(logoActor)
        MenuItemKind.entries.forEachIndexed { idx, kind ->
            val actor = MenuRowActor(idx, kind)
            rowActors += actor
            addActor(actor)
        }
        addActor(confirmCancelActor)
        addActor(confirmOkActor)
        addActor(onboardingModernCardActor)
        addActor(onboardingClassicCardActor)
        updateLayout(960f, 640f)
    }

    fun syncModalInteractiveState() {
        val stageW = width.takeIf { it > 0f } ?: 960f
        val stageH = height.takeIf { it > 0f } ?: 640f
        val exitOpen = appShell.exitConfirmVisible
        val onboardingOpen = touchPresetOnboardingVisible
        val anyModalOpen = exitOpen || onboardingOpen
        lastSyncedModalOpen = exitOpen
        lastSyncedOnboardingOpen = onboardingOpen
        for (row in rowActors) {
            row.touchable = if (anyModalOpen) Touchable.disabled else Touchable.enabled
        }
        modalCardW = min(400f, stageW - 48f)
        modalCardH = 152f
        modalCardX = (stageW - modalCardW) * 0.5f
        modalCardY = (stageH - modalCardH) * 0.5f
        confirmCancelActor.isVisible = exitOpen
        confirmOkActor.isVisible = exitOpen
        confirmCancelActor.touchable = if (exitOpen) Touchable.enabled else Touchable.disabled
        confirmOkActor.touchable = if (exitOpen) Touchable.enabled else Touchable.disabled
        if (exitOpen) {
            val btnW = 104f
            val btnH = 36f
            val footY = modalCardY + 18f
            confirmOkActor.setBounds(modalCardX + modalCardW - 22f - btnW, footY, btnW, btnH)
            confirmCancelActor.setBounds(confirmOkActor.x - 10f - btnW, footY, btnW, btnH)
            confirmCancelActor.toFront()
            confirmOkActor.toFront()
        }

        onboardingModalW = min(640f, stageW - 48f)
        onboardingModalH = min(312f, stageH - 48f)
        onboardingModalX = (stageW - onboardingModalW) * 0.5f
        onboardingModalY = (stageH - onboardingModalH) * 0.5f
        onboardingModernCardActor.isVisible = onboardingOpen
        onboardingClassicCardActor.isVisible = onboardingOpen
        onboardingModernCardActor.touchable = if (onboardingOpen) Touchable.enabled else Touchable.disabled
        onboardingClassicCardActor.touchable = if (onboardingOpen) Touchable.enabled else Touchable.disabled
        if (onboardingOpen) {
            val padX = 24f
            val cardGap = 16f
            val cardW = ((onboardingModalW - padX * 2f - cardGap) * 0.5f).coerceAtLeast(120f)
            val cardY = onboardingModalY + 68f
            val cardH = (onboardingModalH - 138f).coerceAtLeast(112f)
            onboardingModernCardActor.setBounds(onboardingModalX + padX, cardY, cardW, cardH)
            onboardingClassicCardActor.setBounds(onboardingModalX + padX + cardW + cardGap, cardY, cardW, cardH)
            onboardingModernCardActor.toFront()
            onboardingClassicCardActor.toFront()
        }
    }

    fun selectMenuIndex(index: Int) {
        selectedIndex = Math.floorMod(index, MenuItemKind.entries.size)
    }

    fun triggerItem(kind: MenuItemKind) {
        selectedIndex = kind.ordinal
        soundSink.play(
            if (kind == MenuItemKind.QUIT && touchControlsProvider()) ClientUiSoundCue.UI_MODAL_OPEN else ClientUiSoundCue.UI_CLICK,
        )
        when (kind) {
            MenuItemKind.SKIRMISH -> onSelectSkirmish()
            MenuItemKind.ENCYCLOPEDIA -> onSelectEncyclopedia()
            MenuItemKind.SANDBOX -> onSelectSandbox()
            MenuItemKind.SETTINGS -> onSelectSettings()
            MenuItemKind.QUIT -> onSelectQuit()
        }
        syncModalInteractiveState()
    }

    fun handleKeyDown(keycode: Int): Boolean {
        if (!isVisible) return false
        if (touchPresetOnboardingVisible) {
            return false
        }
        if (appShell.exitConfirmVisible) {
            return when (keycode) {
                Input.Keys.ENTER -> {
                    soundSink.play(ClientUiSoundCue.UI_CLICK)
                    appShell.confirmExit()
                    true
                }
                else -> false
            }
        }
        return when (keycode) {
            Input.Keys.UP, Input.Keys.W -> {
                selectMenuIndex(selectedIndex - 1)
                soundSink.play(ClientUiSoundCue.UI_TAB_SWITCH)
                true
            }
            Input.Keys.DOWN, Input.Keys.S -> {
                selectMenuIndex(selectedIndex + 1)
                soundSink.play(ClientUiSoundCue.UI_TAB_SWITCH)
                true
            }
            Input.Keys.ENTER, Input.Keys.SPACE -> {
                triggerItem(MenuItemKind.entries[selectedIndex])
                true
            }
            else -> false
        }
    }

    fun updateLayout(stageWidth: Float, stageHeight: Float) {
        setBounds(0f, 0f, stageWidth, stageHeight)
        val compact = (stageHeight / 720f).coerceIn(0.80f, 1f)
        val leftX = if (stageWidth < 1020f) 34f else 44f
        val colWidth = if (stageWidth < 1020f) 332f else 360f
        val menuBottom = (46f * compact).roundToInt().toFloat().coerceAtLeast(32f)

        val count = rowActors.size
        val logoGap = (22f * compact).roundToInt().toFloat().coerceAtLeast(16f)
        val available = stageHeight - menuBottom - logoGap - 14f
        val rowHeight = minOf((66f * compact).roundToInt().toFloat(),
            ((available - colWidth / RwreLogoVectorSpec.ASPECT_RATIO) / count).coerceAtLeast(44f))

        for (i in 0 until count) {
            // Item 0 (`遭遇战`) at top, Item 4 (`退出`) at bottom
            val rowBottom = menuBottom + (count - 1 - i) * rowHeight
            rowActors[i].setBounds(leftX, rowBottom, colWidth, rowHeight)
        }

        val menuTop = menuBottom + count * rowHeight
        val logoW = minOf(colWidth, (available - count * rowHeight).coerceAtLeast(1f) * RwreLogoVectorSpec.ASPECT_RATIO)
        val logoH = logoW / RwreLogoVectorSpec.ASPECT_RATIO
        logoActor.setBounds(leftX, menuTop + logoGap, logoW, logoH)

        syncModalInteractiveState()
    }

    override fun act(delta: Float) {
        if (lastSyncedModalOpen != appShell.exitConfirmVisible || lastSyncedOnboardingOpen != touchPresetOnboardingVisible) {
            syncModalInteractiveState()
        }
        super.act(delta)
    }

    private fun getOrCreateExtrudeEntry(text: String, theme: UiTheme): CachedExtrudeEntry? {
        if (!DarkMenuExtrudeRenderer.isEnabledForTheme(theme)) return null
        val scale = scaleProvider().coerceIn(0.65f, 3.0f)
        val resolver = assetResolverProvider()
        val key = ExtrudeCacheKey(
            text = text,
            scaleBits = (scale * 100f).roundToInt(),
            accentBits = Color.rgba8888(theme.outGame.menuExtrudeAccent),
            strokeBits = Color.rgba8888(theme.outGame.menuExtrudeStroke),
            faceBits = Color.rgba8888(theme.colors.boneHi),
            fontBoldPath = theme.assets.fontBold,
            packRootsHash = resolver.hashCode(),
        )
        extrudeCache[key]?.let { return it }
        if (extrudeCache.size >= 8) {
            val oldest = extrudeCache.entries.first()
            oldest.value.texture.dispose()
            extrudeCache.remove(oldest.key)
        }
        val boldHandle = runCatching {
            resolver.resolve(theme.assets.fontBold)
        }.getOrElse {
            Gdx.files?.classpath(UiFontSet.BOLD_FONT_PATH) ?: return null
        }
        val rendered = runCatching {
            DarkMenuExtrudeRenderer.renderToPixmap(text, scale, theme, boldHandle, refFontSize = 35)
        }.getOrNull() ?: return null
        val tex = try {
            Texture(rendered.pixmap).also { it.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear) }
        } finally {
            rendered.pixmap.dispose()
        }
        val entry = CachedExtrudeEntry(
            texture = tex,
            marginStage = rendered.marginPx / scale,
            logicalWidth = tex.width / scale,
            logicalHeight = tex.height / scale,
            faceHeightStage = rendered.faceHeightPx / scale,
        )
        extrudeCache[key] = entry
        return entry
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        if (lastSyncedModalOpen != appShell.exitConfirmVisible || lastSyncedOnboardingOpen != touchPresetOnboardingVisible) {
            syncModalInteractiveState()
        }
        val savedColor = batch.packedColor
        val theme = themeProvider.currentTheme()
        val white = skin.getRegion("white")
        val compact = (height / 720f).coerceIn(0.80f, 1f)
        val rightEdge = width - (if (width < 1020f) 34f else 44f)

        // 1. Top-right frameless project title + right-aligned version
        var heroFont = fontsProvider()?.heroMono ?: fontsProvider()?.subPageTitle ?: fallbackFontProvider()
        val verFont = fontsProvider()?.subHeroMono ?: fontsProvider()?.smallMono ?: fallbackFontProvider()
        val titleText = ReforgeVersion.PROJECT_TITLE
        glyphLayout.setText(heroFont, titleText)
        val available = rightEdge - logoActor.right - 16f
        if (glyphLayout.width > available) {
            heroFont = verFont
            glyphLayout.setText(heroFont, titleText)
        }
        projectTitleLeft = rightEdge - glyphLayout.width
        val titleTopY = height - (38f * compact).roundToInt().toFloat()
        val prevHeroCol = heroFont.color.cpy()
        heroFont.setColor(theme.colors.boneHi.r, theme.colors.boneHi.g, theme.colors.boneHi.b, theme.colors.boneHi.a * parentAlpha)
        heroFont.draw(batch, titleText, projectTitleLeft, titleTopY)
        heroFont.color = prevHeroCol

        val verTopY = titleTopY - glyphLayout.height - 10f
        val verText = ReforgeVersion.DISPLAY_VERSION
        glyphLayout.setText(verFont, verText)
        val prevVerCol = verFont.color.cpy()
        verFont.setColor(theme.colors.dim.r, theme.colors.dim.g, theme.colors.dim.b, theme.colors.dim.a * parentAlpha)
        verFont.draw(batch, verText, rightEdge - glyphLayout.width, verTopY)
        verFont.color = prevVerCol

        // 2. Bottom-right frameless copyright notice
        val copyFont = fontsProvider()?.small ?: fallbackFontProvider()
        val copyText = ReforgeVersion.COPYRIGHT_NOTICE
        glyphLayout.setText(copyFont, copyText)
        val copyBottomY = (30f * compact).roundToInt().toFloat() + glyphLayout.height
        val copyX = rightEdge - glyphLayout.width
        val prevCopyCol = copyFont.color.cpy()
        if (theme.outGame.panelShadow.a > 0.25f) {
            copyFont.setColor(theme.colors.ink.r, theme.colors.ink.g, theme.colors.ink.b, 0.72f * parentAlpha)
            copyFont.draw(batch, copyText, copyX + 1f, copyBottomY - 1f)
        }
        val cfg = theme.outGame.copyrightFg
        copyFont.setColor(cfg.r, cfg.g, cfg.b, cfg.a * parentAlpha)
        copyFont.draw(batch, copyText, copyX, copyBottomY)
        copyFont.color = prevCopyCol

        // 3. Draw logo & menu rows
        if (!appShell.exitConfirmVisible && !touchPresetOnboardingVisible) {
            batch.packedColor = savedColor
            super.draw(batch, parentAlpha)
            return
        }

        // When exit confirmation or first-launch touch preset modal is active, draw menu underneath then modal scrim + dialog card on top
        logoActor.draw(batch, parentAlpha)
        for (row in rowActors) row.draw(batch, parentAlpha)

        if (appShell.exitConfirmVisible) {
            OutGameDraw.fillRect(batch, white, 0f, 0f, width, height, theme.outGame.modalScrim, parentAlpha)
            OutGameDraw.fillRect(batch, white, modalCardX, modalCardY, modalCardW, modalCardH, theme.colors.solid, parentAlpha)
            OutGameDraw.strokeRect(batch, white, modalCardX, modalCardY, modalCardW, modalCardH, 1f, theme.colors.line, parentAlpha)
            OutGameDraw.fillRect(batch, white, modalCardX, modalCardY + modalCardH - 3f, modalCardW, 3f, theme.colors.rust, parentAlpha)

            val modalFont = fontsProvider()?.sectionTitle ?: fontsProvider()?.title ?: fallbackFontProvider()
            val prompt = UiStrings.get("mainMenu.quitConfirmTitle")
            glyphLayout.setText(modalFont, prompt)
            val prevModalCol = modalFont.color.cpy()
            modalFont.setColor(theme.colors.boneHi.r, theme.colors.boneHi.g, theme.colors.boneHi.b, theme.colors.boneHi.a * parentAlpha)
            modalFont.draw(batch, prompt, modalCardX + 24f, modalCardY + modalCardH - 36f)
            modalFont.color = prevModalCol

            confirmCancelActor.draw(batch, parentAlpha)
            confirmOkActor.draw(batch, parentAlpha)
        } else if (touchPresetOnboardingVisible) {
            OutGameDraw.fillRect(batch, white, 0f, 0f, width, height, theme.outGame.modalScrim, parentAlpha)
            OutGameDraw.fillRect(batch, white, onboardingModalX, onboardingModalY, onboardingModalW, onboardingModalH, theme.colors.solid, parentAlpha)
            OutGameDraw.strokeRect(batch, white, onboardingModalX, onboardingModalY, onboardingModalW, onboardingModalH, 1f, theme.colors.line, parentAlpha)
            OutGameDraw.fillRect(batch, white, onboardingModalX, onboardingModalY + onboardingModalH - 3f, onboardingModalW, 3f, theme.colors.rust, parentAlpha)

            val modalFont = fontsProvider()?.sectionTitle ?: fontsProvider()?.title ?: fallbackFontProvider()
            val titleText = UiStrings.get("touchOnboarding.title")
            glyphLayout.setText(modalFont, titleText)
            val prevModalCol = modalFont.color.cpy()
            modalFont.setColor(theme.colors.boneHi.r, theme.colors.boneHi.g, theme.colors.boneHi.b, theme.colors.boneHi.a * parentAlpha)
            modalFont.draw(batch, titleText, onboardingModalX + 24f, onboardingModalY + onboardingModalH - 22f)
            modalFont.color = prevModalCol

            onboardingModernCardActor.draw(batch, parentAlpha)
            onboardingClassicCardActor.draw(batch, parentAlpha)

            val hintFont = fontsProvider()?.small ?: fallbackFontProvider()
            val hintText = UiStrings.get("touchOnboarding.footerHint")
            val compactHudHintText = UiStrings.get("touchOnboarding.compactHudHint")
            val prevHintCol = hintFont.color.cpy()
            hintFont.setColor(theme.colors.dim.r, theme.colors.dim.g, theme.colors.dim.b, theme.colors.dim.a * parentAlpha)
            glyphLayout.setText(hintFont, hintText)
            hintFont.draw(
                batch,
                hintText,
                onboardingModalX + (onboardingModalW - glyphLayout.width) * 0.5f,
                onboardingModalY + 48f,
            )
            glyphLayout.setText(hintFont, compactHudHintText)
            hintFont.draw(
                batch,
                compactHudHintText,
                onboardingModalX + (onboardingModalW - glyphLayout.width) * 0.5f,
                onboardingModalY + 26f,
            )
            hintFont.color = prevHintCol
        }
        batch.packedColor = savedColor
    }

    internal fun drawnActions(): List<DrawnAction> {
        if (!isVisible) return emptyList()
        if (lastSyncedModalOpen != appShell.exitConfirmVisible || lastSyncedOnboardingOpen != touchPresetOnboardingVisible) {
            syncModalInteractiveState()
        }
        if (appShell.exitConfirmVisible) {
            return listOf(
                DrawnAction("exit-confirm-cancel", confirmCancelActor, UiStrings.get("mainMenu.quitConfirmCancel"), enabled = true),
                DrawnAction("exit-confirm-ok", confirmOkActor, UiStrings.get("mainMenu.quitConfirmOk"), enabled = true),
            )
        }
        if (touchPresetOnboardingVisible) {
            return listOf(
                DrawnAction("touch-onboarding-modern", onboardingModernCardActor, UiStrings.get("touchOnboarding.modernTitle"), enabled = true),
                DrawnAction("touch-onboarding-classic", onboardingClassicCardActor, UiStrings.get("touchOnboarding.classicTitle"), enabled = true),
            )
        }
        return rowActors.map { row ->
            DrawnAction(row.kind.actionId, row, UiStrings.get(row.kind.labelKey), enabled = true)
        }
    }

    override fun close() {
        logoActor.close()
        for (entry in extrudeCache.values) {
            runCatching { entry.texture.dispose() }
        }
        extrudeCache.clear()
    }

    private inner class MenuRowActor(
        private val index: Int,
        val kind: MenuItemKind,
    ) : Actor() {
        private var pressed = false
        private var capturedPointer = -1

        init {
            touchable = Touchable.enabled
            addListener(object : InputListener() {
                override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                    if (pointer == -1 && !appShell.exitConfirmVisible && !touchPresetOnboardingVisible) {
                        selectedIndex = index
                    }
                }

                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (capturedPointer != -1 || appShell.exitConfirmVisible || touchPresetOnboardingVisible) return false
                    capturedPointer = pointer
                    selectedIndex = index
                    pressed = true
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != capturedPointer) return
                    val wasPressed = pressed
                    pressed = false
                    capturedPointer = -1
                    if (wasPressed && !event.isTouchFocusCancel && !appShell.exitConfirmVisible && !touchPresetOnboardingVisible &&
                        x in 0f..width && y in 0f..height
                    ) {
                        triggerItem(kind)
                    }
                }
            })
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            val saved = batch.packedColor
            val theme = themeProvider.currentTheme()
            val white = skin.getRegion("white")
            val isActive = index == selectedIndex
            val isLast = index == MenuItemKind.entries.lastIndex

            // Active row translucent fill + subtle light-theme hairline inset (mockup lines 417, 671, 681)
            if (isActive) {
                OutGameDraw.fillRect(batch, white, x, y, width, height, theme.colors.rail, parentAlpha)
                if (!theme.features.mainMenuExtrudeText) {
                    OutGameDraw.strokeRect(batch, white, x, y, width, height, 1f, theme.colors.line, parentAlpha)
                } else if (!isLast) {
                    OutGameDraw.fillRect(batch, white, x, y, width, 1f, theme.colors.hair, parentAlpha)
                }
            } else if (!isLast) {
                OutGameDraw.fillRect(batch, white, x, y, width, 1f, theme.colors.hair, parentAlpha)
            }

            // Left 12x12 solid `rust` marker when active; blank space when unselected so text aligns identically
            val markerSize = 12f
            val markerX = x + 12f
            val markerY = y + (height - markerSize) * 0.5f
            if (isActive) {
                OutGameDraw.fillRect(batch, white, markerX, markerY, markerSize, markerSize, theme.colors.rust, parentAlpha)
            }

            val textStartX = markerX + markerSize + 16f
            val labelText = UiStrings.get(kind.labelKey)

            // Dark-theme-only diagonal hatched extruded selected text
            val extrudeEntry = if (isActive && DarkMenuExtrudeRenderer.isEnabledForTheme(theme)) {
                getOrCreateExtrudeEntry(labelText, theme)
            } else {
                null
            }

            if (extrudeEntry != null) {
                val drawX = textStartX - extrudeEntry.marginStage
                val faceBottomY = y + (height - extrudeEntry.faceHeightStage) * 0.5f
                val drawY = faceBottomY - (extrudeEntry.logicalHeight - extrudeEntry.marginStage - extrudeEntry.faceHeightStage)
                batch.setColor(1f, 1f, 1f, parentAlpha)
                batch.draw(extrudeEntry.texture, drawX, drawY, extrudeEntry.logicalWidth, extrudeEntry.logicalHeight)
            } else {
                val font = fontsProvider()?.menuItem ?: fontsProvider()?.subPageTitle ?: fallbackFontProvider()
                glyphLayout.setText(font, labelText)
                val fg = if (isActive) theme.colors.boneHi else theme.colors.text
                val prev = font.color.cpy()
                font.setColor(fg.r, fg.g, fg.b, fg.a * parentAlpha)
                font.draw(batch, labelText, textStartX, y + (height + glyphLayout.height) * 0.5f)
                font.color = prev
            }
            batch.packedColor = saved
        }
    }

    private inner class ModalButtonActor(
        private val isPrimary: Boolean,
        private val labelKey: String,
        private val onClick: () -> Unit,
    ) : Actor() {
        private var hovered = false
        private var pressed = false
        private var capturedPointer = -1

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
                    if (capturedPointer != -1) return false
                    capturedPointer = pointer
                    pressed = true
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != capturedPointer) return
                    val wasPressed = pressed
                    pressed = false
                    capturedPointer = -1
                    if (wasPressed && !event.isTouchFocusCancel && x in 0f..width && y in 0f..height) onClick()
                }
            })
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            val saved = batch.packedColor
            val theme = themeProvider.currentTheme()
            val white = skin.getRegion("white")
            val bg = when {
                isPrimary && hovered -> theme.outGame.primaryBgHover
                isPrimary -> theme.outGame.primaryBg
                hovered -> theme.colors.cellHover
                else -> theme.colors.cell
            }
            val border = if (isPrimary) bg else if (hovered) theme.colors.value else theme.colors.line
            val fg = if (isPrimary) theme.outGame.primaryFg else theme.colors.text
            OutGameDraw.fillRect(batch, white, x, y, width, height, bg, parentAlpha)
            if (isPrimary) {
                OutGameDraw.fillRect(batch, white, x, y, width, 3f, theme.outGame.primaryBevel, parentAlpha)
            } else {
                OutGameDraw.strokeRect(batch, white, x, y, width, height, 1f, border, parentAlpha)
            }
            val font = fontsProvider()?.command ?: fallbackFontProvider()
            val text = UiStrings.get(labelKey)
            glyphLayout.setText(font, text)
            val prev = font.color.cpy()
            font.setColor(fg.r, fg.g, fg.b, fg.a * parentAlpha)
            font.draw(batch, text, x + (width - glyphLayout.width) * 0.5f, y + (height + glyphLayout.height) * 0.5f)
            font.color = prev
            batch.packedColor = saved
        }
    }

    private inner class TouchPresetCardActor(
        val preset: TouchControlPreset,
        private val recommended: Boolean,
        private val titleKey: String,
        private val descKey: String,
        private val onClick: () -> Unit,
    ) : Actor() {
        private var hovered = false
        private var pressed = false
        private var capturedPointer = -1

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
                    if (capturedPointer != -1) return false
                    capturedPointer = pointer
                    pressed = true
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != capturedPointer) return
                    val wasPressed = pressed
                    pressed = false
                    capturedPointer = -1
                    if (wasPressed && !event.isTouchFocusCancel && x in 0f..width && y in 0f..height) {
                        onClick()
                    }
                }
            })
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            val saved = batch.packedColor
            val theme = themeProvider.currentTheme()
            val white = skin.getRegion("white")
            val bg = when {
                pressed || hovered -> theme.colors.cellHover
                else -> theme.colors.cell
            }
            val border = if (recommended || hovered) theme.colors.rust else theme.colors.line
            OutGameDraw.fillRect(batch, white, x, y, width, height, bg, parentAlpha)
            OutGameDraw.strokeRect(batch, white, x, y, width, height, if (recommended) 2f else 1f, border, parentAlpha)
            if (recommended) {
                OutGameDraw.fillRect(batch, white, x, y + height - 3f, width, 3f, theme.colors.rust, parentAlpha)
            }

            val pad = 16f
            val titleFont = fontsProvider()?.sectionTitle ?: fontsProvider()?.title ?: fallbackFontProvider()
            val titleText = UiStrings.get(titleKey)
            glyphLayout.setText(titleFont, titleText)
            val prevTitleCol = titleFont.color.cpy()
            titleFont.setColor(theme.colors.boneHi.r, theme.colors.boneHi.g, theme.colors.boneHi.b, theme.colors.boneHi.a * parentAlpha)
            titleFont.draw(batch, titleText, x + pad, y + height - 22f)
            titleFont.color = prevTitleCol

            if (recommended) {
                val badgeFont = fontsProvider()?.small ?: fallbackFontProvider()
                val badgeText = UiStrings.get("touchOnboarding.recommended")
                glyphLayout.setText(badgeFont, badgeText)
                val bw = glyphLayout.width + 14f
                val bh = 20f
                val bx = x + width - pad - bw
                val by = y + height - 38f
                OutGameDraw.fillRect(batch, white, bx, by, bw, bh, theme.colors.rust, parentAlpha)
                val prevBadgeCol = badgeFont.color.cpy()
                badgeFont.setColor(theme.outGame.primaryFg.r, theme.outGame.primaryFg.g, theme.outGame.primaryFg.b, theme.outGame.primaryFg.a * parentAlpha)
                badgeFont.draw(batch, badgeText, bx + 7f, by + (bh + glyphLayout.height) * 0.5f)
                badgeFont.color = prevBadgeCol
            }

            val descFont = fontsProvider()?.body ?: fallbackFontProvider()
            val lines = OutGameDraw.wrapTextCjk(descFont, UiStrings.get(descKey), (width - pad * 2f).coerceAtLeast(80f), glyphLayout)
            val prevDescCol = descFont.color.cpy()
            descFont.setColor(theme.colors.text.r, theme.colors.text.g, theme.colors.text.b, theme.colors.text.a * parentAlpha)
            lines.take(4).forEachIndexed { idx, line ->
                descFont.draw(batch, line, x + pad, y + height - 58f - idx * 22f)
            }
            descFont.color = prevDescCol
            batch.packedColor = saved
        }
    }
}
