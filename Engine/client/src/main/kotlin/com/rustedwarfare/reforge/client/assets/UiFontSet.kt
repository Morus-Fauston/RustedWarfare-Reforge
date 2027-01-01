package com.rustedwarfare.reforge.client.assets
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.g2d.PixmapPacker
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator.FreeTypeBitmapFontData
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator
import com.badlogic.gdx.graphics.g2d.freetype.FreeType
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.client.*

// FreeType tries map() before read(). Never resolve a second, unchecked path from the display name.
internal class CheckedFontHandle(name: String, private val bytes: ByteArray) : FileHandle(name) {
    override fun read() = bytes.inputStream()
    override fun length() = bytes.size.toLong()
    override fun map(): java.nio.ByteBuffer = throw com.badlogic.gdx.utils.GdxRuntimeException("In-memory font")
    override fun map(mode: java.nio.channels.FileChannel.MapMode): java.nio.ByteBuffer = map()
}

// The packer releases only unuploaded pixmaps in libGDX 1.13.1. Its uploaded pages
// own their pixmaps through Texture.dispose(), even after incremental page growth.
private class FontPages(size: Int, private val atlas: FontAtlasState) : PixmapPacker(size, size, Pixmap.Format.RGBA8888, 1, false) {
    private var closed = false

    override fun dispose() {
        if (closed) return
        closed = true
        try {
            for (page in pages) {
                val texture = page.texture ?: continue
                atlas.release(texture)
            }
        } finally {
            super.dispose()
        }
    }
}

private class FontAtlasState {
    var pageRevision = 0L
    private val released = java.util.IdentityHashMap<Texture, Boolean>()

    fun release(texture: Texture) {
        if (released.put(texture, true) == null) texture.dispose()
    }
}

private class AtlasData(
    val preferred: FontFace?,
    val fallback: FontFace,
    private val atlas: FontAtlasState,
) : FreeTypeBitmapFontData() {
    override fun getGlyph(ch: Char): BitmapFont.Glyph? {
        val before = regions?.size ?: 0
        val glyph = super.getGlyph(ch)
        if ((regions?.size ?: 0) > before) atlas.pageRevision++
        return glyph
    }
}

// Both warm-up and incremental misses pass through createGlyph. Use the same
// baseline, packer, region array and dirty flag for glyphs from either face.
private class FontFace(handle: FileHandle) : FreeTypeFontGenerator(handle) {
    override fun createGlyph(
        ch: Char,
        data: FreeTypeBitmapFontData,
        parameter: FreeTypeFontParameter,
        stroker: FreeType.Stroker?,
        baseline: Float,
        packer: PixmapPacker,
    ): BitmapFont.Glyph? {
        val atlas = data as AtlasData
        val preferred = atlas.preferred
        if (preferred != null && preferred.hasGlyph(ch.code)) {
            preferred.bake(ch, data, parameter, stroker, baseline, packer)?.let { return it }
        }
        val glyph = super.createGlyph(ch, data, parameter, stroker, baseline, packer)
        val fallback = atlas.fallback
        if (glyph != null || fallback === this || !fallback.hasGlyph(ch.code)) return glyph
        return fallback.bake(ch, data, parameter, stroker, baseline, packer)
    }

    private fun bake(
        ch: Char,
        data: FreeTypeBitmapFontData,
        parameter: FreeTypeFontParameter,
        stroker: FreeType.Stroker?,
        baseline: Float,
        packer: PixmapPacker,
    ): BitmapFont.Glyph? {
        // The shared face may last have served a different size. This public
        // libGDX method selects the requested pixel size before reading metrics.
        try {
            scaleForPixelHeight(parameter.size)
        } catch (_: ArithmeticException) {
            // Some external faces have zero height at a particular pixel size.
            return null
        } catch (_: com.badlogic.gdx.utils.GdxRuntimeException) {
            // A fixed-size face need not support every UI scale.
            return null
        }
        return super.createGlyph(ch, data, parameter, stroker, baseline, packer)
    }
}

/**
 * Pixel-crisp FreeType font bundle for the redesigned HUD (HUD Spec §2.4, §2.6, §3.3).
 *
 * - Uses packaged OFL 1.1 `NotoSansSC-Regular.otf`, `NotoSansSC-Bold.otf` and `JetBrainsMono-Regular.ttf`.
 * - Generates glyphs at actual screen pixel size (`refSize * scale`) with `incremental = true`,
 *   so arbitrary content-pack CJK unit/action names render crisply without pre-baking the full CJK set.
 * - Pre-warms translation-table strings + current content pack strings on construction/rebuild.
 * - Releases all owned `BitmapFont` and `FreeTypeFontGenerator` native resources on [close].
 */
internal class UiFontSet private constructor(
    val scale: Float,
    /** Body regular (14 ref) */
    val body: BitmapFont,
    /** Title bold (16 ref) */
    val title: BitmapFont,
    /** Sub-page top bar centered bold title (22 ref) */
    val subPageTitle: BitmapFont,
    /** Section / modal heading bold (18 ref) */
    val sectionTitle: BitmapFont,
    /** Main menu item large bold (34 ref) */
    val menuItem: BitmapFont,
    /** Tooltip title bold (15 ref) */
    val tooltipTitle: BitmapFont,
    /** Command key / medium bold (13 ref) */
    val command: BitmapFont,
    /** Action key name bold (12 ref) */
    val keyBold: BitmapFont,
    /** Small label regular (12 ref) */
    val small: BitmapFont,
    /** Hero mono title / LOADING word (34 ref) */
    val heroMono: BitmapFont,
    /** Sub-hero mono version / percentage (14 ref) */
    val subHeroMono: BitmapFont,
    /** Credits mono (19 ref) */
    val creditsMono: BitmapFont,
    /** Queue/cargo/reserve count mono (13 ref) */
    val countMono: BitmapFont,
    /** Stat current / price / debug mono (12 ref) */
    val smallMono: BitmapFont,
    /** Stat "/max" and capacity caption mono (11 ref) */
    val captionMono: BitmapFont,
    private val atlas: FontAtlasState,
    val hasCompanion: Boolean,
    private val generators: List<FreeTypeFontGenerator>,
) : AutoCloseable {

    val atlasPageRevision: Long get() = atlas.pageRevision
    var closed = false
        private set

    /** All owned fonts for bulk cleanup or diagnostic inspection. */
    val allFonts: List<BitmapFont> = listOf(
        body, title, subPageTitle, sectionTitle, menuItem, tooltipTitle, command, keyBold, small,
        heroMono, subHeroMono, creditsMono, countMono, smallMono, captionMono,
    )

    override fun close() {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        // Dispose incremental BitmapFonts BEFORE their backing FreeTypeFontGenerators!
        for (font in allFonts) {
            try {
                disposeFont(font)
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        for (gen in generators) {
            try {
                gen.dispose()
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    companion object {
        private fun disposeFont(font: BitmapFont) {
            try {
                font.dispose()
            } finally {
                (font.data as? FreeTypeBitmapFontData)?.dispose()
            }
        }

        private fun companionGenerator(): FontFace? {
            val path = UiStrings.activePack?.font ?: return null
            return runCatching {
                val bytes = ExternalLanguagePackLoader.fontBytes(path)
                val signature = java.nio.ByteBuffer.wrap(bytes).int
                require(signature == 0x00010000 || signature == 0x4F54544F)
                val handle = CheckedFontHandle(path.fileName.toString(), bytes)
                // The generator constructor has no disposal path if opening the face fails.
                val probe = com.badlogic.gdx.graphics.g2d.freetype.FreeType.initFreeType()
                try {
                    val face = probe.newFace(handle, 0)
                    try { require(face.setPixelSizes(0, 15)) } finally { face.dispose() }
                } finally {
                    probe.dispose()
                }
                FontFace(handle)
            }.onFailure { Gdx.app?.error("ui-font", "Cannot open language font, using built-in fonts", it) }.getOrNull()
        }

        private const val PAGE_SIZE = 2048
        const val REGULAR_FONT_PATH: String = "fonts/NotoSansSC-Regular.otf"
        const val BOLD_FONT_PATH: String = "fonts/NotoSansSC-Bold.otf"
        const val MONO_FONT_PATH: String = "fonts/JetBrainsMono-Regular.ttf"

        /**
         * Creates a new pixel-crisp [UiFontSet] for [scale], pre-warming [preloadChars].
         * Call on the GL thread when initializing presentation or after resize debounce settles.
         */
        fun create(
            scale: Float,
            theme: UiTheme,
            assetResolver: UiThemeAssetResolver = UiThemeAssetResolver(),
            preloadChars: String = UiStrings.preloadCharacters(),
        ): UiFontSet = create(
            scale = scale,
            preloadChars = preloadChars,
            fileResolver = assetResolver::resolve,
            regularPath = theme.assets.fontRegular,
            boldPath = theme.assets.fontBold,
            monoPath = theme.assets.fontMono,
        )

        fun create(
            scale: Float,
            preloadChars: String = UiStrings.preloadCharacters(),
            fileResolver: (String) -> FileHandle = { path -> Gdx.files.classpath(path) },
            regularPath: String = REGULAR_FONT_PATH,
            boldPath: String = BOLD_FONT_PATH,
            monoPath: String = MONO_FONT_PATH,
            pageSize: Int = PAGE_SIZE,
        ): UiFontSet {
            FreeTypeFontGenerator.setMaxTextureSize(PAGE_SIZE)
            val atlas = FontAtlasState()
            val safeScale = scale.coerceAtLeast(0.5f)
            val regularHandle = fileResolver(regularPath)
            val regularGen = FontFace(regularHandle)
            val boldGen = try {
                FontFace(fileResolver(boldPath))
            } catch (e: Throwable) {
                regularGen.dispose()
                throw e
            }
            val monoGen = try {
                FontFace(fileResolver(monoPath))
            } catch (e: Throwable) {
                boldGen.dispose()
                regularGen.dispose()
                throw e
            }

            val createdFonts = mutableListOf<BitmapFont>()
            val extra = companionGenerator()
            var bundled: FontFace? = null
            fun genFont(
                generator: FontFace,
                refSize: Int,
                characters: String,
            ): BitmapFont {
                val pxSize = (refSize * safeScale).roundToInt().coerceIn(8, 128)
                val param = FreeTypeFontGenerator.FreeTypeFontParameter().apply {
                    size = pxSize
                    this.characters = characters
                    incremental = true
                    minFilter = Texture.TextureFilter.Linear
                    magFilter = Texture.TextureFilter.Linear
                    hinting = FreeTypeFontGenerator.Hinting.AutoMedium
                    kerning = true
                    padTop = 1
                    padBottom = 1
                    padLeft = 1
                    padRight = 1
                }
                val mono = generator === monoGen
                val pages = FontPages(pageSize, atlas)
                val data = AtlasData(if (mono) null else extra, bundled ?: regularGen, atlas)
                param.packer = pages
                val font = try {
                    generator.generateFont(param, data).also { it.setOwnsTexture(false) }
                } catch (failure: Throwable) {
                    pages.dispose()
                    throw failure
                }
                return font.also {
                    it.data.markupEnabled = false
                    it.data.setScale(1f / safeScale)
                    it.setUseIntegerPositions(false)
                    createdFonts += it
                }
            }

            val monoChars = buildString {
                for (c in 32..126) append(c.toChar())
                append("×·▲▼—…°")
            }

            return try {
                // A theme may replace even the file at the default path.
                if (regularHandle.type() != com.badlogic.gdx.Files.FileType.Classpath || regularHandle.path() != REGULAR_FONT_PATH) {
                    bundled = FontFace(Gdx.files.classpath(REGULAR_FONT_PATH))
                }
                val body = genFont(regularGen, UiTokens.FONT_BODY, preloadChars)
                val title = genFont(boldGen, UiTokens.FONT_TITLE, preloadChars)
                val subPageTitle = genFont(boldGen, 22, preloadChars)
                val sectionTitle = genFont(boldGen, 18, preloadChars)
                val menuItem = genFont(boldGen, 34, preloadChars)
                val tooltipTitle = genFont(boldGen, UiTokens.FONT_TOOLTIP_TITLE, preloadChars)
                val command = genFont(boldGen, UiTokens.FONT_COMMAND, preloadChars)
                val keyBold = genFont(boldGen, UiTokens.FONT_SMALL, preloadChars)
                val small = genFont(regularGen, UiTokens.FONT_SMALL, preloadChars)
                val heroMono = genFont(monoGen, 34, monoChars)
                val subHeroMono = genFont(monoGen, 14, monoChars)
                val creditsMono = genFont(monoGen, UiTokens.FONT_CREDITS, monoChars)
                val countMono = genFont(monoGen, UiTokens.FONT_COMMAND, monoChars)
                val smallMono = genFont(monoGen, UiTokens.FONT_SMALL, monoChars)
                val captionMono = genFont(monoGen, UiTokens.FONT_CAPTION, monoChars)
                UiFontSet(
                    scale = safeScale,
                    body = body,
                    title = title,
                    subPageTitle = subPageTitle,
                    sectionTitle = sectionTitle,
                    menuItem = menuItem,
                    tooltipTitle = tooltipTitle,
                    command = command,
                    keyBold = keyBold,
                    small = small,
                    heroMono = heroMono,
                    subHeroMono = subHeroMono,
                    creditsMono = creditsMono,
                    countMono = countMono,
                    smallMono = smallMono,
                    captionMono = captionMono,
                    atlas = atlas,
                    hasCompanion = extra != null,
                    generators = listOfNotNull(regularGen, boldGen, monoGen, extra, bundled),
                )
            } catch (failure: Throwable) {
                for (font in createdFonts) {
                    runCatching { disposeFont(font) }
                }
                runCatching { bundled?.dispose() }
                runCatching { extra?.dispose() }
                runCatching { monoGen.dispose() }
                runCatching { boldGen.dispose() }
                runCatching { regularGen.dispose() }
                throw failure
            }
        }
    }
}
