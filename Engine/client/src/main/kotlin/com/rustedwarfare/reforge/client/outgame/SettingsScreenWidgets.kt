package com.rustedwarfare.reforge.client.outgame
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*

/** Eight top-level settings categories in [SettingsScreen] (`ENG-P041-005`). */
internal enum class SettingsCategory(val labelKey: String, val navActionId: String) {
    GENERAL("settings.nav.general", "settings-nav-general"),
    AUDIO("settings.nav.audio", "settings-nav-audio"),
    VIDEO("settings.nav.video", "settings-nav-video"),
    CONTROLS("settings.nav.controls", "settings-nav-controls"),
    KEYBINDINGS("settings.nav.keybindings", "settings-nav-keybindings"),
    RESOURCE_PACKS("settings.nav.resourcePacks", "resource-tab"),
    CONTENT_PACKS("settings.nav.contentPacks", "content-tab"),
    ABOUT("settings.nav.about", "settings-nav-about"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)
}

/** Theme-driven constructivist horizontal slider (`0%..100%` or `0.25×..3.00×`). */
internal class OutGameSlider(
    private val skin: Skin,
    private val themeProvider: UiThemeProvider,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    val minValue: Float,
    val maxValue: Float,
    val stepSize: Float,
    initialValue: Float,
    private val valueFormatter: (Float) -> String,
    private val soundSink: UiSoundSink = UiSoundSink.NONE,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val previewThrottleMillis: Long = DEFAULT_PREVIEW_THROTTLE_MS,
    private val onValueChanged: (Float) -> Unit,
) : Actor() {
    var value: Float = clampAndSnap(initialValue)
        private set

    var enabled: Boolean = true
    private var dragging = false
    private var capturedPointer = -1
    private var lastPreviewSoundMs: Long = Long.MIN_VALUE
    private val glyphLayout = GlyphLayout()

    init {
        touchable = Touchable.enabled
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (capturedPointer != -1 || !enabled) return false
                capturedPointer = pointer
                dragging = true
                updateFromLocalX(x)
                return true
            }

            override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                if (pointer == capturedPointer && dragging && enabled) {
                    updateFromLocalX(x)
                }
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (pointer == capturedPointer) {
                    val wasDragging = dragging
                    dragging = false
                    capturedPointer = -1
                    if (wasDragging && enabled && !event.isTouchFocusCancel) {
                        tryPlayPreviewSound()
                    }
                }
            }
        })
    }

    fun setValueSilently(next: Float) {
        value = clampAndSnap(next)
    }

    fun setValueAndNotify(next: Float) {
        if (!enabled) return
        val snapped = clampAndSnap(next)
        if (abs(snapped - value) > 1e-4f) {
            value = snapped
            onValueChanged(snapped)
            if (!dragging) {
                tryPlayPreviewSound()
            }
        }
    }

    private fun tryPlayPreviewSound() {
        val now = clockMillis()
        if (lastPreviewSoundMs == Long.MIN_VALUE || now - lastPreviewSoundMs >= previewThrottleMillis) {
            lastPreviewSoundMs = now
            soundSink.play(ClientUiSoundCue.UI_CLICK)
        }
    }

    companion object {
        const val DEFAULT_PREVIEW_THROTTLE_MS: Long = 180L
    }

    private fun clampAndSnap(raw: Float): Float {
        val clamped = raw.takeIf(Float::isFinite)?.coerceIn(minValue, maxValue) ?: minValue
        if (stepSize <= 0f) return clamped
        val steps = ((clamped - minValue) / stepSize).roundToInt()
        return (minValue + steps * stepSize).coerceIn(minValue, maxValue)
    }

    private fun updateFromLocalX(localX: Float) {
        val readoutW = 54f
        val trackW = max(40f, width - readoutW - 12f)
        val frac = (localX / trackW).coerceIn(0f, 1f)
        setValueAndNotify(minValue + frac * (maxValue - minValue))
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        val saved = batch.packedColor
        val theme = themeProvider.currentTheme()
        val white = skin.getRegion("white")

        val readoutW = 54f
        val trackW = max(40f, width - readoutW - 12f)
        val trackH = 6f
        val trackY = y + (height - trackH) * 0.5f

        OutGameDraw.fillRect(batch, white, x, trackY, trackW, trackH, theme.colors.well, parentAlpha)
        val frac = ((value - minValue) / (maxValue - minValue).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
        val fillW = (trackW * frac).roundToInt().toFloat()
        if (fillW > 0f) {
            OutGameDraw.fillRect(batch, white, x, trackY, fillW, trackH, theme.colors.value, parentAlpha)
        }
        OutGameDraw.strokeRect(batch, white, x, trackY, trackW, trackH, 1f, theme.colors.line, parentAlpha)

        val thumbW = 12f
        val thumbH = 20f
        val thumbX = (x + fillW - thumbW * 0.5f).coerceIn(x, x + trackW - thumbW)
        val thumbY = y + (height - thumbH) * 0.5f
        OutGameDraw.fillRect(batch, white, thumbX, thumbY, thumbW, thumbH, theme.outGame.primaryBg, parentAlpha)
        OutGameDraw.fillRect(batch, white, thumbX, thumbY, thumbW, 2f, theme.outGame.primaryBevel, parentAlpha)

        val valFont = fontsProvider()?.countMono ?: fontsProvider()?.smallMono ?: fallbackFontProvider()
        val text = valueFormatter(value)
        glyphLayout.setText(valFont, text)
        val prev = valFont.color.cpy()
        valFont.setColor(theme.colors.text.r, theme.colors.text.g, theme.colors.text.b, theme.colors.text.a * parentAlpha)
        valFont.draw(batch, text, x + width - glyphLayout.width, y + (height + glyphLayout.height) * 0.5f)
        valFont.color = prev

        batch.packedColor = saved
    }
}

/**
 * Interior pane and About-document modal renderer extracted from [SettingsScreen].
 */
internal object SettingsScreenRenderer {
    fun aboutRowHeight(available: Float) = ((available - 122f) / 6f).coerceIn(26f, 46f)

    fun drawPanelInterior(
        environment: BootstrapScreen.Environment,
        batch: Batch,
        skin: Skin,
        theme: UiTheme,
        fontsProvider: () -> UiFontSet?,
        fallbackFontProvider: () -> BitmapFont,
        glyphLayout: GlyphLayout,
        ox: Float,
        oy: Float,
        shW: Float,
        shH: Float,
        navRailW: Float,
        mainPadX: Float,
        mainInnerW: Float,
        paneHeaderBottomY: Float,
        currentCategory: SettingsCategory,
        currentRowSpecs: List<Pair<String, Actor>>,
        currentRowH: Float,
        parentAlpha: Float,
    ) {
        val saved = batch.packedColor
        val white = skin.getRegion("white")

        // Left navigation rail background & right 1px divider.
        OutGameDraw.fillRect(batch, white, ox + 1f, oy + 1f, navRailW - 1f, shH - 2f, theme.outGame.railSolid, parentAlpha)
        OutGameDraw.fillRect(batch, white, ox + navRailW, oy + 1f, 1f, shH - 2f, theme.colors.line, parentAlpha)

        // Right pane heading + 1px bottom line.
        val rightStartX = ox + navRailW + mainPadX
        val hdFont = fontsProvider()?.sectionTitle ?: fontsProvider()?.title ?: fallbackFontProvider()
        val prevHd = hdFont.color.cpy()
        hdFont.setColor(theme.colors.boneHi.r, theme.colors.boneHi.g, theme.colors.boneHi.b, theme.colors.boneHi.a * parentAlpha)
        hdFont.draw(batch, currentCategory.localizedLabel(), rightStartX, oy + paneHeaderBottomY + 26f)
        hdFont.color = prevHd
        OutGameDraw.fillRect(batch, white, rightStartX, oy + paneHeaderBottomY, mainInnerW, 1f, theme.colors.line, parentAlpha)

        if (currentRowSpecs.isNotEmpty()) {
            val rowFont = fontsProvider()?.title ?: fontsProvider()?.body ?: fallbackFontProvider()
            var rowTopY = oy + paneHeaderBottomY
            currentRowSpecs.forEachIndexed { idx, (labelKey, _) ->
                val rowBottomY = rowTopY - currentRowH
                if (idx < currentRowSpecs.lastIndex) {
                    OutGameDraw.fillRect(batch, white, rightStartX, rowBottomY, mainInnerW, 1f, theme.colors.hair, parentAlpha)
                }
                val label = UiStrings.get(labelKey)
                glyphLayout.setText(rowFont, label)
                val prev = rowFont.color.cpy()
                rowFont.setColor(theme.colors.text.r, theme.colors.text.g, theme.colors.text.b, theme.colors.text.a * parentAlpha)
                rowFont.draw(batch, label, rightStartX, rowBottomY + (currentRowH + glyphLayout.height) * 0.5f)
                rowFont.color = prev
                rowTopY = rowBottomY
            }
        } else if (currentCategory == SettingsCategory.ABOUT) {
            drawAboutPaneContent(
                environment = environment,
                batch = batch,
                white = white,
                theme = theme,
                fontsProvider = fontsProvider,
                fallbackFontProvider = fallbackFontProvider,
                glyphLayout = glyphLayout,
                rightStartX = rightStartX,
                oy = oy,
                paneHeaderBottomY = paneHeaderBottomY,
                mainInnerW = mainInnerW,
                parentAlpha = parentAlpha,
            )
        }

        batch.packedColor = saved
    }

    private fun drawAboutPaneContent(
        environment: BootstrapScreen.Environment,
        batch: Batch,
        white: com.badlogic.gdx.graphics.g2d.TextureRegion,
        theme: UiTheme,
        fontsProvider: () -> UiFontSet?,
        fallbackFontProvider: () -> BitmapFont,
        glyphLayout: GlyphLayout,
        rightStartX: Float,
        oy: Float,
        paneHeaderBottomY: Float,
        mainInnerW: Float,
        parentAlpha: Float,
    ) {
        val kvH = aboutRowHeight(paneHeaderBottomY)
        val bodyFont = fontsProvider()?.body ?: fallbackFontProvider()
        val monoFont = fontsProvider()?.creditsMono ?: fontsProvider()?.countMono ?: bodyFont
        val prevB = bodyFont.color.cpy()
        bodyFont.setColor(theme.colors.text.r, theme.colors.text.g, theme.colors.text.b, theme.colors.text.a * parentAlpha)

        val r1Bottom = oy + paneHeaderBottomY - kvH
        OutGameDraw.fillRect(batch, white, rightStartX, r1Bottom, mainInnerW, 1f, theme.colors.hair, parentAlpha)
        val verLbl = UiStrings.get("settings.about.version")
        glyphLayout.setText(bodyFont, verLbl)
        bodyFont.draw(batch, verLbl, rightStartX, r1Bottom + (kvH + glyphLayout.height) * 0.5f)

        val prevM = monoFont.color.cpy()
        val strong = theme.outGame.textStrong
        monoFont.setColor(strong.r, strong.g, strong.b, strong.a * parentAlpha)
        glyphLayout.setText(monoFont, ReforgeVersion.DISPLAY_VERSION)
        monoFont.draw(batch, ReforgeVersion.DISPLAY_VERSION, rightStartX + mainInnerW - glyphLayout.width, r1Bottom + (kvH + glyphLayout.height) * 0.5f)
        monoFont.color = prevM

        environment.rows().forEachIndexed { index, (label, value) ->
            val y = r1Bottom - (index + 1) * kvH
            OutGameDraw.fillRect(batch, white, rightStartX, y, mainInnerW, 1f, theme.colors.hair, parentAlpha)
            glyphLayout.setText(bodyFont, label)
            bodyFont.draw(batch, label, rightStartX, y + (kvH + glyphLayout.height) * 0.5f)
            val text = OutGameDraw.ellipsizeMiddle(bodyFont, value, mainInnerW - glyphLayout.width - 20f, glyphLayout)
            glyphLayout.setText(bodyFont, text)
            bodyFont.draw(batch, text, rightStartX + mainInnerW - glyphLayout.width, y + (kvH + glyphLayout.height) * 0.5f)
        }
        val r2Bottom = r1Bottom - kvH * 4f
        OutGameDraw.fillRect(batch, white, rightStartX, r2Bottom, mainInnerW, 1f, theme.colors.hair, parentAlpha)
        val licLbl = UiStrings.get("settings.about.license")
        glyphLayout.setText(bodyFont, licLbl)
        bodyFont.draw(batch, licLbl, rightStartX, r2Bottom + (kvH + glyphLayout.height) * 0.5f)

        val r3Bottom = r2Bottom - kvH
        OutGameDraw.fillRect(batch, white, rightStartX, r3Bottom, mainInnerW, 1f, theme.colors.hair, parentAlpha)
        val tpLbl = UiStrings.get("settings.about.thirdParty")
        glyphLayout.setText(bodyFont, tpLbl)
        bodyFont.draw(batch, tpLbl, rightStartX, r3Bottom + (kvH + glyphLayout.height) * 0.5f)
        bodyFont.color = prevB

        val boxTopY = r3Bottom - 16f
        val boxH = 98f
        val boxY = boxTopY - boxH
        OutGameDraw.fillRect(batch, white, rightStartX, boxY, mainInnerW, boxH, theme.colors.well, parentAlpha)
        OutGameDraw.strokeRect(batch, white, rightStartX, boxY, mainInnerW, boxH, 1f, theme.colors.line, parentAlpha)

        val boldFont = fontsProvider()?.command ?: bodyFont
        val prevBold = boldFont.color.cpy()
        boldFont.setColor(theme.colors.text.r, theme.colors.text.g, theme.colors.text.b, theme.colors.text.a * parentAlpha)
        boldFont.draw(batch, UiStrings.get("settings.about.unofficialTitle"), rightStartX + 14f, boxY + boxH - 16f)
        boldFont.color = prevBold

        val prevDim = bodyFont.color.cpy()
        bodyFont.setColor(theme.colors.dim.r, theme.colors.dim.g, theme.colors.dim.b, theme.colors.dim.a * parentAlpha)
        val lines = OutGameDraw.wrapTextCjk(bodyFont, UiStrings.get("settings.about.unofficialBody"), mainInnerW - 28f, glyphLayout)
        lines.take(3).forEachIndexed { idx, line ->
            bodyFont.draw(batch, line, rightStartX + 14f, boxY + boxH - 42f - idx * 21f)
        }
        bodyFont.color = prevDim
    }

    fun drawAboutDocModal(
        batch: Batch,
        skin: Skin,
        theme: UiTheme,
        fontsProvider: () -> UiFontSet?,
        fallbackFontProvider: () -> BitmapFont,
        glyphLayout: GlyphLayout,
        titleKey: String,
        bodyKey: String,
        width: Float,
        height: Float,
        parentAlpha: Float,
    ) {
        val saved = batch.packedColor
        val white = skin.getRegion("white")

        OutGameDraw.fillRect(batch, white, 0f, 0f, width, height, theme.outGame.modalScrim, parentAlpha)
        val mw = min(560f, width - 64f)
        val mh = 220f
        val mx = ((width - mw) * 0.5f).roundToInt().toFloat()
        val my = ((height - mh) * 0.5f).roundToInt().toFloat()
        OutGameDraw.fillRect(batch, white, mx, my, mw, mh, theme.colors.solid, parentAlpha)
        OutGameDraw.fillRect(batch, white, mx + 1f, my + mh - 42f, mw - 2f, 41f, theme.outGame.railSolid, parentAlpha)
        OutGameDraw.fillRect(batch, white, mx + 1f, my + mh - 42f, mw - 2f, 1f, theme.colors.line, parentAlpha)
        OutGameDraw.strokeRect(batch, white, mx, my, mw, mh, 1f, theme.colors.line, parentAlpha)

        val hdFont = fontsProvider()?.sectionTitle ?: fallbackFontProvider()
        val prevHd = hdFont.color.cpy()
        hdFont.setColor(theme.colors.boneHi.r, theme.colors.boneHi.g, theme.colors.boneHi.b, theme.colors.boneHi.a * parentAlpha)
        hdFont.draw(batch, UiStrings.get(titleKey), mx + 20f, my + mh - 14f)
        hdFont.color = prevHd

        val bodyFont = fontsProvider()?.body ?: fallbackFontProvider()
        val prevB = bodyFont.color.cpy()
        bodyFont.setColor(theme.colors.text.r, theme.colors.text.g, theme.colors.text.b, theme.colors.text.a * parentAlpha)
        val lines = OutGameDraw.wrapTextCjk(bodyFont, UiStrings.get(bodyKey), mw - 40f, glyphLayout)
        lines.take(4).forEachIndexed { idx, line ->
            bodyFont.draw(batch, line, mx + 20f, my + mh - 64f - idx * 22f)
        }
        bodyFont.color = prevB

        batch.packedColor = saved
    }

    fun defaultBuiltInResourceEntries(language: UiLanguage = UiStrings.currentLanguage): List<DualColumnPackEntry> {
        val baseMeta = BuiltInResourcePacks.forSource(VisualAssetSource.PLACEHOLDER)
        return listOf(
            DualColumnPackEntry(
                id = UserSettings.BASE_RESOURCE_PACK_ID,
                title = LocalizedMetadata.resourcePackName(baseMeta, language),
                subtitle = LocalizedMetadata.resourcePackDescription(baseMeta, language),
                enabled = true,
                lockedBottom = true,
                canEnable = false,
                badgeStyle = PackIconBadgeStyle.BASE_RESOURCE,
                options = baseMeta.options,
            ),
        )
    }

    fun defaultBuiltInContentEntries(language: UiLanguage = UiStrings.currentLanguage): List<DualColumnPackEntry> {
        val baseId = UserSettings.DEFAULT_BASE_CONTENT_PACK_ID
        val sixAId = "phase-six-a.json"
        val sixARoot = listOf(
            Paths.get("SimulationTest/public/inputs/phase-six-a-sandbox/json/package"),
            Paths.get("test-scenarios/inputs/phase-six-a-sandbox/json/package"),
            Paths.get("../SimulationTest/public/inputs/phase-six-a-sandbox/json/package"),
        ).firstOrNull { Files.isRegularFile(it.resolve("pack.json")) }

        return buildList {
            if (sixARoot != null) {
                add(
                    DualColumnPackEntry(
                        id = sixAId,
                        title = LocalizedMetadata.contentPackName(sixAId, "Phase VI-A Sandbox Pack", sixARoot, language),
                        subtitle = LocalizedMetadata.contentPackDescription(sixAId, sixAId, sixARoot, language),
                        enabled = false,
                        lockedBottom = false,
                        canEnable = true,
                        badgeStyle = PackIconBadgeStyle.CUSTOM_CONTENT,
                    ),
                )
            }
            add(
                DualColumnPackEntry(
                    id = baseId,
                    title = LocalizedMetadata.contentPackName(baseId, "Phase VII Sandbox Pack", null, language),
                    subtitle = LocalizedMetadata.contentPackDescription(baseId, baseId, null, language),
                    enabled = true,
                    lockedBottom = true,
                    canEnable = false,
                    badgeStyle = PackIconBadgeStyle.BASE_CONTENT,
                ),
            )
        }
    }
}
