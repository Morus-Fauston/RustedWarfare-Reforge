package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator
import com.badlogic.gdx.utils.GdxNativesLoader
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.rustedwarfare.reforge.client.BuiltInUiThemeId
import com.rustedwarfare.reforge.client.UserSettingsStore
import com.rustedwarfare.reforge.client.assets.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Tag
import kotlin.test.*

class UiFontAtlasTest {
    @Test
    fun packagedFacesCoverConsoleTextAndExerciseRealFallback() {
        GdxNativesLoader.load()
        val sample = "0123456789/龘汉字"
        fun coverage(path: String): String {
            val bytes = checkNotNull(javaClass.getResourceAsStream("/$path")).use { it.readBytes() }
            val generator = FreeTypeFontGenerator(CheckedFontHandle(path.substringAfterLast('/'), bytes))
            return try {
                sample.filter { generator.hasGlyph(it.code) }
            } finally {
                generator.dispose()
            }
        }
        assertEquals("0123456789/", coverage(UiFontSet.MONO_FONT_PATH))
        assertEquals(sample, coverage(UiFontSet.REGULAR_FONT_PATH))
        assertEquals(sample, coverage(UiFontSet.BOLD_FONT_PATH))
    }

    @Test
    @Tag("gl-visual")
    fun allMonoSizesKeepDigitsAndRasterizeNewChinese() = MenuGlHarness.run {
        UiFontSet.create(1.5f, preloadChars = " ABC").use { fonts ->
            for (font in fonts.allFonts.takeLast(6)) {
                assertEquals(1, ('0'..'9').map { font.data.getGlyph(it).xadvance }.distinct().size)
                assertGlyph(font, '龘')
                assertFalse(font.ownsTexture())
                assertEquals(2048, font.region.texture.width)
                assertEquals(2048, font.region.texture.height)
            }
        }
    }

    @Test
    @Tag("gl-visual")
    fun liveWidgetsSurviveNewPagesAndReloads(@TempDir dir: Path) = MenuGlHarness.run {
        val store = UserSettingsStore(dir.resolve("settings.json"))
        val controller = ClientThemeAndFontController(null, { store }, null, emptyList(), { null }) { scale, _, resolver, _ ->
            UiFontSet.create(scale, " ABC0123", resolver::resolve, pageSize = 192)
        }
        val companion = dir.resolve("external.ttf")
        Gdx.files.classpath(UiFontSet.MONO_FONT_PATH).read().use { Files.copy(it, companion) }
        val pack = ExternalLanguagePack("pl", "Polski", UiLanguage.EN, emptyMap(), companion)
        UiStrings.activate(pack)
        val stage = Stage()
        val cleanups = mutableListOf<() -> Unit>()
        val original = Gdx.gl
        val deletes = mutableMapOf<Int, Int>()
        val tracer = object : GL20 by original {
            override fun glDeleteTexture(texture: Int) {
                deletes[texture] = (deletes[texture] ?: 0) + 1
                original.glDeleteTexture(texture)
            }
        }
        Gdx.gl = tracer
        Gdx.gl20 = tracer
        try {
            val skin = controller.initializePresentationFontsAndSkin(1.5f, emptyList(), cleanups)
            val fonts = assertNotNull(controller.fontSet)
            assertTrue(fonts.hasCompanion)
            val text = "龘ŁЖ" + (0x4e00..0x4f30).map { it.toChar() }.joinToString("")
            val labels = listOf(fonts.body, fonts.countMono, fonts.smallMono).map { font ->
                ProbeLabel(font).also { label -> stage.addActor(label) }
            }
            val field = TextField("", TextField.TextFieldStyle().apply {
                font = fonts.smallMono
                messageFont = fonts.body
                fontColor = Color.WHITE
            })
            stage.addActor(field)
            field.setSize(360f, 36f)
            stage.keyboardFocus = field
            val before = fonts.atlasPageRevision
            val caches = labels.map { it.currentCache() }
            field.text = text
            field.setSelection(1, 3)
            labels.forEach { it.setText(text) }
            stage.draw()
            assertTrue(fonts.atlasPageRevision > before)
            assertEquals(fonts.body.data.getGlyph('i').xadvance, fonts.body.data.getGlyph('W').xadvance)
            controller.pollFontRebuild(0f, stage, skin) { emptyList() }
            labels.forEachIndexed { index, label ->
                assertNotSame(caches[index], label.currentCache())
                val font = label.style.font
                assertTrue(font.regions.size > 1)
                for (ch in "龘ŁЖ伮") assertGlyph(font, ch)
            }
            assertSame(field, stage.keyboardFocus)
            assertEquals("ŁЖ", field.selection)
            val stable = labels.first().currentCache()
            stage.draw()
            controller.pollFontRebuild(0f, stage, skin) { emptyList() }
            assertSame(stable, labels.first().currentCache())
            for (theme in listOf(BuiltInUiThemeId.WHITE, BuiltInUiThemeId.BONE)) {
                val old = assertNotNull(controller.fontSet)
                val textures = old.allFonts.flatMap { it.regions.map { region -> region.texture } }.distinct()
                val handles = textures.map { it.textureObjectHandle }
                assertTrue(handles.all { it > 0 })
                deletes.clear()
                if (theme == BuiltInUiThemeId.WHITE) UiStrings.currentLanguage = UiLanguage.ZH else UiStrings.activate(pack)
                val packRoot = Files.createDirectory(dir.resolve(theme.code))
                controller.applyLoadedUiTheme(UiTheme.builtIn(theme), UiThemeAssetResolver(listOf(packRoot)), true,
                    if (theme == BuiltInUiThemeId.WHITE) 1f else 1.5f, stage, skin) { emptyList() }
                assertTrue(old.closed)
                old.close()
                assertTrue(textures.all { it.textureObjectHandle == 0 })
                for (handle in handles) assertEquals(1, deletes[handle])
                val next = assertNotNull(controller.fontSet)
                assertSame(next.smallMono, field.style.font)
                assertSame(next.countMono, labels[1].style.font)
                assertEquals(theme == BuiltInUiThemeId.BONE, next.hasCompanion)
                stage.draw()
                assertEquals(GL20.GL_NO_ERROR, Gdx.gl.glGetError())
            }
        } finally {
            Gdx.gl = original
            Gdx.gl20 = original
            stage.dispose()
            cleanups.asReversed().forEach { it() }
            controller.detachPresentationResources().let {
                it.fontSet?.close()
                it.commandIcons?.close()
            }
        }
    }

    @Test
    @Tag("gl-visual")
    fun productionAtlasWithFullPreloadAndTwoThousandNewHanGlyphs() = MenuGlHarness.run {
        val preload = UiStrings.preloadCharacters().toSet()
        val extra = ('一'..'龥').asSequence().filterNot { it in preload }.take(2000).joinToString("")
        assertEquals(2000, extra.length)
        for (scale in listOf(1f, 1.1f, 1.25f, 1.5f)) {
            UiFontSet.create(scale).use { fonts ->
                assertEquals(15, fonts.allFonts.size)
                val initialRevision = fonts.atlasPageRevision
                var growth = 0
                for ((index, font) in fonts.allFonts.withIndex()) {
                    val initial = font.regions.size
                    assertEquals(1, initial, "Full preload, scale=$scale font=$index")
                    val layout = com.badlogic.gdx.graphics.g2d.GlyphLayout(font, extra)
                    assertEquals(extra.length, layout.glyphCount)
                    var inkBounds = 0L
                    for (ch in extra) {
                        assertGlyph(font, ch)
                        val glyph = font.data.getGlyph(ch)
                        inkBounds += glyph.width.toLong() * glyph.height
                    }
                    val display = font === fonts.menuItem || font === fonts.heroMono
                    val pageLimit = if (display) 2 else 1
                    assertTrue(font.regions.size in 1..pageLimit, "scale=$scale font=$index pages=${font.regions.size}")
                    growth += font.regions.size - initial
                    println("scale=$scale font=$index preload=${preload.size} pages=$initial->${font.regions.size} extraPixels=$inkBounds")
                    assertFalse(font.ownsTexture())
                    for (region in font.regions) {
                        assertEquals(2048, region.texture.width)
                        assertEquals(2048, region.texture.height)
                    }
                }
                assertEquals(growth.toLong(), fonts.atlasPageRevision - initialRevision)
                assertEquals(GL20.GL_NO_ERROR, Gdx.gl.glGetError())
            }
        }
    }

    @Test
    @Tag("gl-visual")
    fun themeAndCompanionCannotMaskBundledChineseFallback(@TempDir dir: Path) = MenuGlHarness.run {
        val root = listOf(dir)
        val patch = dir.resolve(UiThemeComposer.PACK_THEME_FILE)
        Files.createDirectories(patch.parent)
        val mono = UiFontSet.MONO_FONT_PATH
        Files.writeString(patch, """{"schemaVersion":1,"assets":{"fontRegular":"$mono","fontBold":"$mono"}}""")
        val replacement = dir.resolve("external.ttf")
        Gdx.files.classpath(UiFontSet.MONO_FONT_PATH).read().use { Files.copy(it, replacement) }
        val theme = UiThemeComposer.composeFromPackDirectories(root)
        val resolver = UiThemeAssetResolver(root)
        for (withPack in listOf(false, true)) {
            if (withPack) UiStrings.activate(ExternalLanguagePack("pl", "Polski", UiLanguage.EN, emptyMap(), replacement))
            UiFontSet.create(1.5f, theme, resolver, " ABC预").use { fonts ->
                assertEquals(withPack, fonts.hasCompanion)
                for (font in listOf(fonts.countMono, fonts.body, fonts.title)) {
                    assertGlyph(font, '预')
                    assertGlyph(font, '龘')
                    assertEquals(font.data.getGlyph('i').xadvance, font.data.getGlyph('W').xadvance)
                }
            }
        }
    }

    private class ProbeLabel(font: BitmapFont) : Label("A", LabelStyle(font, Color.WHITE)) {
        fun currentCache() = bitmapFontCache
    }

    private fun assertGlyph(font: BitmapFont, ch: Char) {
        val glyph = assertNotNull(font.data.getGlyph(ch), "Missing $ch")
        assertEquals(ch.code, glyph.id)
        assertTrue(glyph.width > 0 && glyph.height > 0 && glyph.u != glyph.u2 && glyph.v != glyph.v2)
        assertTrue(glyph.page in 0 until font.regions.size)
        // Read the managed page's backing pixmap without taking ownership.
        val pixels = font.regions[glyph.page].texture.textureData.consumePixmap()
        val hasInk = (glyph.srcY until glyph.srcY + glyph.height).any { y ->
            (glyph.srcX until glyph.srcX + glyph.width).any { x -> pixels.getPixel(x, y) and 255 != 0 }
        }
        assertTrue(hasInk, "Empty glyph $ch on page ${glyph.page}")
    }
}
