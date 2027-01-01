package com.rustedwarfare.reforge.client.assets
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.CheckBox
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.SelectBox
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextButton
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import java.nio.file.Path
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.outgame.*

/**
 * 深模块：封装客户端 UI 主题合成、FreeType 字体防抖重建、Scene2D Skin 构建与命令图标图集热替换生命周期。
 * 属于 ENG-P024-006 对 [BootstrapScreen] 的深模块拆解产物。
 */
internal class ClientThemeAndFontController(
    private val userSettingsStore: UserSettingsStore?,
    private val effectiveSettingsStoreProvider: () -> UserSettingsStore,
    private val visualState: VisualAssetSettingsSession?,
    private val initialUiThemePacks: List<Path>,
    private val activeVisualsProvider: () -> PreparedVisualAssets?,
    private val createFonts: (Float, UiTheme, UiThemeAssetResolver, String) -> UiFontSet = UiFontSet.Companion::create,
) {
    var activeBuiltInThemeId: BuiltInUiThemeId =
        userSettingsStore?.effective?.themeId ?: BuiltInUiThemeId.DARK
        private set

    var userScaleMultiplier: Float =
        userSettingsStore?.effective?.uiScaleMultiplier ?: 1.0f
        private set

    var activeUiTheme: UiTheme = UiTheme.builtIn(activeBuiltInThemeId)
        private set

    var activeThemeAssetResolver: UiThemeAssetResolver = UiThemeAssetResolver(initialUiThemePacks)
        private set

    val uiThemeProvider: UiThemeProvider = UiThemeProvider { activeUiTheme }

    var commandIcons: HudCommandIconAtlas? = null
        private set

    var fontSet: UiFontSet? = null
        private set

    var fallbackFont: BitmapFont? = null
        private set

    private var syncedPageRevision = 0L
    private val fontDebouncer = FontRebuildDebouncer()

    init {
        userSettingsStore?.effective?.let { effective ->
            userSettingsStore.activateLanguage()
            visualState?.syncPackOptions(effective.allEffectivePackOptions())
        }
        activeUiTheme = composeUiThemeForBuiltIn(activeBuiltInThemeId, null)
    }

    fun initializePresentationFontsAndSkin(
        scale: Float,
        preloadStrings: Iterable<String>,
        createdCleanups: MutableList<() -> Unit>,
    ): Skin {
        val createdFonts = createSafeFontSet(scale, preloadStrings)
        fontSet = createdFonts
        syncedPageRevision = createdFonts?.atlasPageRevision ?: 0L
        fallbackFont = if (createdFonts == null) BitmapFont() else null
        if (createdFonts != null) {
            fontDebouncer.markApplied(scale)
            createdCleanups += {
                createdFonts.close()
                if (fontSet === createdFonts) fontSet = null
            }
        } else {
            val fb = fallbackFont
            createdCleanups += {
                fb?.dispose()
                if (fallbackFont === fb) fallbackFont = null
            }
        }
        return makeSkin(createdFonts?.body ?: checkNotNull(fallbackFont)).also { s ->
            createdCleanups += {
                if (s.has("default-font", BitmapFont::class.java)) {
                    s.remove("default-font", BitmapFont::class.java)
                }
                s.dispose()
            }
        }
    }

    fun loadInitialCommandIcons(createdCleanups: MutableList<() -> Unit>) {
        commandIcons = runCatching { HudCommandIconAtlas.load(activeUiTheme, activeThemeAssetResolver) }.onFailure { err ->
            Gdx.app?.error("ui-p001-icons", "Failed to load HudCommandIconAtlas", err)
        }.getOrNull()
        createdCleanups += {
            commandIcons?.close()
            commandIcons = null
        }
    }

    fun onScaleChanged(scale: Float) {
        fontDebouncer.onScaleChanged(scale)
    }

    fun pollFontRebuild(
        frameDt: Float,
        stage: Stage?,
        skin: Skin?,
        preloadStringsProvider: () -> Iterable<String>,
    ) {
        fontDebouncer.pollReadyScale(frameDt)?.let { readyScale ->
            rebuildFontsForScale(readyScale, stage, skin, preloadStringsProvider())
        }
        val fonts = fontSet ?: return
        val revision = fonts.atlasPageRevision
        if (stage != null && syncedPageRevision != revision) {
            refreshPageCaches(stage.root, fonts)
            syncedPageRevision = revision
        }
    }

    // Label owns a BitmapFontCache. TextField rebuilds its display text and
    // glyph positions on setStyle, preserving its selection and input focus.
    private fun refreshPageCaches(actor: Actor, fonts: UiFontSet) {
        when (actor) {
            is Label -> if (actor.style.font in fonts.allFonts) actor.setStyle(actor.style)
            is TextField -> if (actor.style.font in fonts.allFonts || actor.style.messageFont in fonts.allFonts) {
                actor.setStyle(actor.style)
            }
        }
        if (actor is Group) {
            val children = actor.children
            for (i in 0 until children.size) refreshPageCaches(children[i], fonts)
        }
    }

    fun detachPresentationResources(): DetachedPresentationResources {
        val resources = DetachedPresentationResources(
            commandIcons = commandIcons,
            fontSet = fontSet,
            fallbackFont = fallbackFont,
        )
        commandIcons = null
        fontSet = null
        fallbackFont = null
        return resources
    }

    data class DetachedPresentationResources(
        val commandIcons: HudCommandIconAtlas?,
        val fontSet: UiFontSet?,
        val fallbackFont: BitmapFont?,
    )

    fun composeUiThemeForBuiltIn(
        themeId: BuiltInUiThemeId = activeBuiltInThemeId,
        visuals: PreparedVisualAssets? = activeVisualsProvider() ?: visualState?.latestPreparedAssets,
    ): UiTheme {
        val base = UiTheme.builtIn(themeId)
        if (initialUiThemePacks.isNotEmpty()) {
            return UiThemeComposer.composeFromPackDirectories(initialUiThemePacks, base = base)
        }
        val liveOptions = effectiveSettingsStoreProvider().effective.allEffectivePackOptions()
        if (visuals != null && visuals.selection.packOptions == liveOptions) {
            return visuals.composeUiTheme(base)
        }
        val vs = visualState
        if (vs != null) {
            val (livePatches, _) = vs.resolveLiveUiThemePatches(liveOptions)
            val allEnabledChecked = vs.selection.packs.enabled
                .filter { it != VisualAssetSource.ORIGINAL.resourcePackId }
                .all { id -> vs.rows.any { r -> r.id == id && r.metadata != null } }
            if (livePatches.isNotEmpty() || visuals == null || allEnabledChecked) {
                return if (livePatches.isNotEmpty()) {
                    UiThemeComposer.compose(overridesHighToLow = livePatches, base = base)
                } else {
                    base
                }
            }
        }
        if (visuals != null) {
            return visuals.composeUiTheme(base)
        }
        return base
    }

    fun refreshLiveUiThemeFromSession(
        presentationReady: Boolean,
        currentScale: Float,
        stage: Stage?,
        skin: Skin?,
        preloadStringsProvider: () -> Iterable<String>,
    ) {
        if (initialUiThemePacks.isNotEmpty()) return
        val vs = visualState
        if (vs != null) {
            val (patches, resolver) = vs.resolveLiveUiThemePatches(effectiveSettingsStoreProvider().effective.allEffectivePackOptions())
            val nextTheme = if (patches.isNotEmpty()) {
                UiThemeComposer.compose(overridesHighToLow = patches, base = UiTheme.builtIn(activeBuiltInThemeId))
            } else {
                UiTheme.builtIn(activeBuiltInThemeId)
            }
            applyLoadedUiTheme(nextTheme, resolver, presentationReady, currentScale, stage, skin, preloadStringsProvider)
        } else {
            applyLoadedUiTheme(UiTheme.builtIn(activeBuiltInThemeId), activeThemeAssetResolver, presentationReady, currentScale, stage, skin, preloadStringsProvider)
        }
    }

    fun setBuiltInTheme(
        themeId: BuiltInUiThemeId,
        persist: Boolean = true,
        presentationReady: Boolean,
        currentScale: Float,
        stage: Stage?,
        skin: Skin?,
        preloadStringsProvider: () -> Iterable<String>,
        onSettingsRefresh: () -> Unit,
        onInvalidated: () -> Unit,
    ) {
        activeBuiltInThemeId = themeId
        if (persist) {
            userSettingsStore?.update {
                it.withPackOption(UserSettings.BASE_RESOURCE_PACK_ID, UserSettings.BASE_THEME_OPTION_ID, themeId.code)
            }
        }
        val liveOptions = effectiveSettingsStoreProvider().effective.allEffectivePackOptions()
        visualState?.syncPackOptions(liveOptions)
        onSettingsRefresh()
        val currentVisuals = activeVisualsProvider() ?: visualState?.latestPreparedAssets
        val resolver = when {
            initialUiThemePacks.isNotEmpty() -> UiThemeAssetResolver(initialUiThemePacks)
            currentVisuals != null && currentVisuals.selection.packOptions == liveOptions -> currentVisuals.uiThemeAssetResolver
            visualState != null -> visualState.resolveLiveUiThemePatches(liveOptions).second
            else -> currentVisuals?.uiThemeAssetResolver ?: activeThemeAssetResolver
        }
        applyLoadedUiTheme(
            nextTheme = composeUiThemeForBuiltIn(themeId),
            nextResolver = resolver,
            presentationReady = presentationReady,
            currentScale = currentScale,
            stage = stage,
            skin = skin,
            preloadStringsProvider = preloadStringsProvider,
        )
        onInvalidated()
    }

    fun setUserScaleMultiplier(
        multiplier: Float,
        persist: Boolean = true,
        onResizeNeeded: () -> Unit,
    ) {
        val clamped = multiplier.coerceIn(UserSettings.MIN_UI_SCALE_MULTIPLIER, UserSettings.MAX_UI_SCALE_MULTIPLIER)
        userScaleMultiplier = clamped
        if (persist) {
            userSettingsStore?.update { it.copy(uiScaleMultiplier = clamped) }
        }
        onResizeNeeded()
    }

    fun applyLoadedUiTheme(
        nextTheme: UiTheme,
        nextResolver: UiThemeAssetResolver,
        presentationReady: Boolean,
        currentScale: Float,
        stage: Stage?,
        skin: Skin?,
        preloadStringsProvider: () -> Iterable<String>,
    ) {
        val prevTheme = activeUiTheme
        val iconsChanged = prevTheme.assets.commandIconsJson != nextTheme.assets.commandIconsJson ||
            prevTheme.assets.commandIconsPng != nextTheme.assets.commandIconsPng ||
            activeThemeAssetResolver != nextResolver
        val fontsChanged = prevTheme.assets.fontRegular != nextTheme.assets.fontRegular ||
            prevTheme.assets.fontBold != nextTheme.assets.fontBold ||
            prevTheme.assets.fontMono != nextTheme.assets.fontMono ||
            activeThemeAssetResolver != nextResolver
        activeUiTheme = nextTheme
        activeThemeAssetResolver = nextResolver
        if (iconsChanged && presentationReady) {
            val loadedAtlas = runCatching { HudCommandIconAtlas.load(nextTheme, nextResolver) }.onFailure { err ->
                Gdx.app?.error("ui-theme-icons", "Failed to reload HudCommandIconAtlas for theme ${nextTheme.id}, falling back to default", err)
            }.getOrNull() ?: runCatching {
                HudCommandIconAtlas.load(UiTheme.DEFAULT, UiThemeAssetResolver())
            }.getOrNull()
            if (loadedAtlas != null) {
                val oldAtlas = commandIcons
                commandIcons = loadedAtlas
                oldAtlas?.close()
            }
        }
        if (fontsChanged && presentationReady) {
            rebuildFontsForScale(currentScale, stage, skin, preloadStringsProvider())
        }
    }

    private fun createSafeFontSet(scale: Float, preloadExtras: Iterable<String> = emptyList()): UiFontSet? =
        runCatching {
            createFonts(scale, activeUiTheme, activeThemeAssetResolver, UiStrings.preloadCharacters(preloadExtras))
        }.onFailure { err ->
            Gdx.app?.error("ui-p001-fonts", "Failed to create FreeType UiFontSet, falling back to default BitmapFont", err)
        }.getOrNull()

    fun rebuildFontsForScale(
        targetScale: Float,
        stage: Stage?,
        skin: Skin?,
        preloadStrings: Iterable<String>,
    ) {
        val next = createSafeFontSet(targetScale, preloadStrings) ?: return
        val oldSet = fontSet
        val oldFallback = fallbackFont
        val replacements = mutableMapOf<BitmapFont, BitmapFont>()
        oldSet?.allFonts?.forEachIndexed { index, font -> replacements[font] = next.allFonts[index] }
        if (oldFallback != null) replacements[oldFallback] = next.body
        fontSet = next
        syncedPageRevision = next.atlasPageRevision
        fallbackFont = null
        if (stage != null) refreshActorFonts(stage.root, replacements)
        if (skin != null) applyFontSetToSkin(skin, next, replacements)
        oldSet?.close()
        oldFallback?.dispose()
    }

    private fun applyFontSetToSkin(targetSkin: Skin, fonts: UiFontSet, retired: Map<BitmapFont, BitmapFont>) {
        val body = fonts.body
        targetSkin.add("default-font", body, BitmapFont::class.java)
        targetSkin.getAll(Label.LabelStyle::class.java)?.values()?.forEach { style ->
            if (style.font in retired) style.font = retired.getValue(style.font)
        }
        targetSkin.getAll(TextButton.TextButtonStyle::class.java)?.values()?.forEach { style ->
            if (style.font in retired) style.font = retired.getValue(style.font)
        }
        targetSkin.getAll(TextField.TextFieldStyle::class.java)?.values()?.forEach { style ->
            if (style.font in retired) style.font = retired.getValue(style.font)
            if (style.messageFont in retired) style.messageFont = retired.getValue(style.messageFont)
        }
        targetSkin.getAll(com.badlogic.gdx.scenes.scene2d.ui.List.ListStyle::class.java)?.values()?.forEach { style ->
            if (style.font in retired) style.font = retired.getValue(style.font)
        }
        targetSkin.getAll(SelectBox.SelectBoxStyle::class.java)?.values()?.forEach { style ->
            if (style.font in retired) style.font = retired.getValue(style.font)
            if (style.listStyle?.font in retired) style.listStyle.font = retired.getValue(style.listStyle.font)
        }
        targetSkin.getAll(CheckBox.CheckBoxStyle::class.java)?.values()?.forEach { style ->
            if (style.font in retired) style.font = retired.getValue(style.font)
        }
    }

    private fun refreshActorFonts(actor: Actor, retired: Map<BitmapFont, BitmapFont>) {
        when (actor) {
            is Label -> if (actor.style.font in retired) {
                actor.style = Label.LabelStyle(actor.style).apply { font = retired.getValue(font) }
            }
            is CheckBox -> if (actor.style.font in retired) {
                actor.style = CheckBox.CheckBoxStyle(actor.style).apply { font = retired.getValue(font) }
            }
            is TextButton -> if (actor.style.font in retired) {
                actor.style = TextButton.TextButtonStyle(actor.style).apply { font = retired.getValue(font) }
            }
            is TextField -> if (actor.style.font in retired || actor.style.messageFont in retired) {
                actor.style = TextField.TextFieldStyle(actor.style).apply {
                    if (font in retired) font = retired.getValue(font)
                    if (messageFont in retired) messageFont = retired.getValue(messageFont)
                }
            }
            is com.badlogic.gdx.scenes.scene2d.ui.List<*> -> if (actor.style.font in retired) {
                actor.style = com.badlogic.gdx.scenes.scene2d.ui.List.ListStyle(actor.style).apply { font = retired.getValue(font) }
            }
            is SelectBox<*> -> {
                val styleNeeds = actor.style.font in retired || actor.style.listStyle?.font in retired
                val listNeeds = actor.list.style.font in retired
                if (styleNeeds || listNeeds) {
                    val copy = SelectBox.SelectBoxStyle(actor.style).apply {
                        if (font in retired) font = retired.getValue(font)
                        if (listStyle != null && listStyle.font in retired) {
                            listStyle = com.badlogic.gdx.scenes.scene2d.ui.List.ListStyle(listStyle).apply { font = retired.getValue(font) }
                        }
                    }
                    actor.style = copy
                    if (actor.list.style.font in retired) {
                        actor.list.style = com.badlogic.gdx.scenes.scene2d.ui.List.ListStyle(actor.list.style).apply { font = retired.getValue(font) }
                    }
                }
            }
        }
        if (actor is Group) {
            val children = actor.children
            for (i in 0 until children.size) {
                refreshActorFonts(children[i], retired)
            }
        }
    }

    private fun makeSkin(font: BitmapFont): Skin {
        val result = Skin()
        val pixmap = Pixmap(1, 1, Pixmap.Format.RGBA8888)
        pixmap.setColor(Color.WHITE)
        pixmap.fill()
        val texture = try {
            Texture(pixmap)
        } finally {
            pixmap.dispose()
        }
        result.add("white", texture)
        result.add("default-font", font, BitmapFont::class.java)
        val text = Color(0.9f, 0.92f, 0.9f, 1f)
        result.add("default", Label.LabelStyle(font, text))
        result.add("default", TextButton.TextButtonStyle().apply {
            this.font = font
            fontColor = text
            up = result.newDrawable("white", Color(0.23f, 0.28f, 0.26f, 1f))
            over = result.newDrawable("white", Color(0.31f, 0.38f, 0.34f, 1f))
            down = result.newDrawable("white", Color(0.37f, 0.48f, 0.4f, 1f))
            disabled = result.newDrawable("white", Color(0.16f, 0.19f, 0.18f, 1f))
            disabledFontColor = Color(0.45f, 0.5f, 0.47f, 1f)
            pressedOffsetY = -1f
        })
        result.add("default", TextField.TextFieldStyle().apply {
            this.font = font
            fontColor = text
            background = result.newDrawable("white", Color(0.12f, 0.15f, 0.14f, 1f)).apply {
                leftWidth = 8f
                rightWidth = 8f
            }
            cursor = result.newDrawable("white", text).apply { minWidth = 1f }
            selection = result.newDrawable("white", Color(0.3f, 0.5f, 0.38f, 1f))
        })
        val field = result.newDrawable("white", Color(0.12f, 0.15f, 0.14f, 1f)).apply {
            leftWidth = 8f
            rightWidth = 8f
            topHeight = 8f
            bottomHeight = 8f
        }
        val listStyle = com.badlogic.gdx.scenes.scene2d.ui.List.ListStyle(
            font,
            text,
            text,
            result.newDrawable("white", Color(0.3f, 0.5f, 0.38f, 1f)),
        )
        result.add("default", SelectBox.SelectBoxStyle(
            font,
            text,
            field,
            ScrollPane.ScrollPaneStyle().apply { background = field },
            listStyle,
        ).apply {
            backgroundDisabled = result.newDrawable("white", Color(0.16f, 0.19f, 0.18f, 1f))
            disabledFontColor = Color(0.45f, 0.5f, 0.47f, 1f)
        })
        result.add("default", CheckBox.CheckBoxStyle(
            result.newDrawable("white", Color(0.3f, 0.34f, 0.32f, 1f)).apply { minWidth = 18f; minHeight = 18f },
            result.newDrawable("white", Color(0.45f, 0.91f, 0.65f, 1f)).apply { minWidth = 18f; minHeight = 18f },
            font,
            text,
        ).apply { disabledFontColor = Color(0.45f, 0.5f, 0.47f, 1f) })
        return result
    }
}
