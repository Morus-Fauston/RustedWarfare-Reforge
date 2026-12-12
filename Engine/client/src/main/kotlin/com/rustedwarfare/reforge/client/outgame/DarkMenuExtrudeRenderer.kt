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

/**
 * CPU FreeType rasterizer for the default Dark theme's selected main-menu item diagonal-hatched prism extrusion.
 *
 * Strictly gated on `theme.features.mainMenuExtrudeText == true` (enabled ONLY on `dark`, disabled on `white` & `bone`).
 * Uses LibGDX `FreeTypeFontGenerator` + `PixmapPacker` (zero `java.awt` dependency — 100% cross-platform PC & Android).
 */
internal object DarkMenuExtrudeRenderer {
    init {
        runCatching { GdxNativesLoader.load() }
    }

    fun isEnabledForTheme(theme: UiTheme): Boolean = theme.features.mainMenuExtrudeText

    data class RenderedExtrudePixmap(
        val pixmap: Pixmap,
        val marginPx: Int,
        val faceWidthPx: Int,
        val faceHeightPx: Int,
    )

    /**
     * Renders [text] with shallow bottom-right prism extrusion (`dx=+6.0, dy=+4.6` logical),
     * `-52°` diagonal hatch fill, outer accent rim, dark stroke separator, and crisp `boneHi` face.
     */
    fun renderToPixmap(
        text: String,
        scale: Float,
        theme: UiTheme,
        boldFontFile: FileHandle,
        refFontSize: Int = 35,
    ): RenderedExtrudePixmap {
        val safeScale = scale.coerceIn(0.65f, 3.0f)
        val pxSize = (refFontSize * safeScale).roundToInt().coerceIn(18, 120)
        val letterSpacingPx = (2.4f * safeScale).roundToInt().coerceAtLeast(1)

        val uniqueChars = buildString {
            val seen = LinkedHashSet<Char>()
            for (c in text) if (!c.isISOControl() && seen.add(c)) append(c)
            if (isEmpty()) append(' ')
        }

        val packer = PixmapPacker(1024, 256, Pixmap.Format.RGBA8888, 2, false)
        val glyphMaskWidth: Int
        val glyphMaskHeight: Int
        val marginPx = ceil(11f * safeScale).toInt().coerceAtLeast(8)
        val extrudeDx = 6.0f * safeScale
        val extrudeDy = 4.6f * safeScale
        val canvasW: Int
        val canvasH: Int
        val baseAlpha: FloatArray

        try {
            val generator = FreeTypeFontGenerator(boldFontFile)
            try {
                val param = FreeTypeFontGenerator.FreeTypeFontParameter().apply {
                    size = pxSize
                    characters = uniqueChars
                    incremental = false
                    kerning = true
                    this.packer = packer
                    hinting = FreeTypeFontGenerator.Hinting.AutoMedium
                }
                val data = generator.generateData(param)
                try {
                    data class PlacedGlyph(val glyph: BitmapFont.Glyph, val penX: Int, val rawTop: Int)
                    val placed = mutableListOf<PlacedGlyph>()
                    var penX = 0
                    var minRawTop = Int.MAX_VALUE
                    var maxRawBottom = Int.MIN_VALUE
                    var maxRight = 0
                    var prevGlyph: BitmapFont.Glyph? = null

                    for (ch in text) {
                        val g = data.getGlyph(ch) ?: continue
                        if (prevGlyph != null) {
                            penX += prevGlyph.getKerning(ch)
                        }
                        if (g.width > 0 && g.height > 0) {
                            val rawTop = -g.yoffset - g.height
                            val rawBottom = rawTop + g.height
                            minRawTop = min(minRawTop, rawTop)
                            maxRawBottom = max(maxRawBottom, rawBottom)
                            maxRight = max(maxRight, penX + g.xoffset + g.width)
                            placed += PlacedGlyph(g, penX, rawTop)
                        }
                        penX += g.xadvance + letterSpacingPx
                        prevGlyph = g
                    }

                    if (placed.isEmpty()) {
                        val empty = Pixmap(16, 16, Pixmap.Format.RGBA8888)
                        return RenderedExtrudePixmap(empty, marginPx, 1, 1)
                    }

                    glyphMaskWidth = max(1, maxRight)
                    glyphMaskHeight = max(1, maxRawBottom - minRawTop)
                    val extraRight = ceil(extrudeDx + 6f * safeScale).toInt()
                    val extraBottom = ceil(extrudeDy + 6f * safeScale).toInt()
                    canvasW = glyphMaskWidth + marginPx * 2 + extraRight
                    canvasH = glyphMaskHeight + marginPx * 2 + extraBottom
                    baseAlpha = FloatArray(canvasW * canvasH)

                    val pages = packer.pages
                    for (item in placed) {
                        val g = item.glyph
                        val pagePm = pages.get(g.page).pixmap
                        val dstStartX = marginPx + (item.penX + g.xoffset)
                        val dstStartY = marginPx + (item.rawTop - minRawTop)
                        for (gy in 0 until g.height) {
                            val dy = dstStartY + gy
                            if (dy !in 0 until canvasH) continue
                            for (gx in 0 until g.width) {
                                val dx = dstStartX + gx
                                if (dx !in 0 until canvasW) continue
                                val pixel: Int = pagePm.getPixel(g.srcX + gx, g.srcY + gy)
                                val a: Float = (pixel and 0xFF).toFloat() / 255f
                                if (a > baseAlpha[dy * canvasW + dx]) {
                                    baseAlpha[dy * canvasW + dx] = a
                                }
                            }
                        }
                    }
                } finally {
                    data.dispose()
                }
            } finally {
                generator.dispose()
            }
        } finally {
            packer.dispose()
        }

        val rgbaBuffer = composeExtrudeRgbaBuffer(baseAlpha, canvasW, canvasH, safeScale, theme)
        val outPm = Pixmap(canvasW, canvasH, Pixmap.Format.RGBA8888)
        outPm.blending = Pixmap.Blending.None
        for (y in 0 until canvasH) {
            val rowOff = y * canvasW
            for (x in 0 until canvasW) {
                val col = rgbaBuffer[rowOff + x]
                if (col != 0) outPm.drawPixel(x, y, col)
            }
        }

        return RenderedExtrudePixmap(
            pixmap = outPm,
            marginPx = marginPx,
            faceWidthPx = glyphMaskWidth,
            faceHeightPx = glyphMaskHeight,
        )
    }

    /**
     * Pure Kotlin diagonal-hatched prism extrusion compositor (zero JNI dependency for headless `:client:test`).
     */
    fun composeExtrudeRgbaBuffer(
        baseAlpha: FloatArray,
        canvasW: Int,
        canvasH: Int,
        scale: Float,
        theme: UiTheme,
    ): IntArray {
        val safeScale = scale.coerceIn(0.65f, 3.0f)
        val extrudeDx = 6.0f * safeScale
        val extrudeDy = 4.6f * safeScale

        fun sampleBilinear(buf: FloatArray, fx: Float, fy: Float): Float {
            val x0 = floor(fx).toInt()
            val y0 = floor(fy).toInt()
            val tx = fx - x0
            val ty = fy - y0
            fun at(ix: Int, iy: Int): Float =
                if (ix in 0 until canvasW && iy in 0 until canvasH) buf[iy * canvasW + ix] else 0f
            val v00 = at(x0, y0)
            val v10 = at(x0 + 1, y0)
            val v01 = at(x0, y0 + 1)
            val v11 = at(x0 + 1, y0 + 1)
            return v00 * (1f - tx) * (1f - ty) +
                v10 * tx * (1f - ty) +
                v01 * (1f - tx) * ty +
                v11 * tx * ty
        }

        fun dilateCircular(src: FloatArray, radius: Float): FloatArray {
            if (radius <= 0.05f) return src.copyOf()
            val out = FloatArray(canvasW * canvasH)
            val rCeil = ceil(radius + 1f).toInt()
            for (y in 0 until canvasH) {
                val minY = max(0, y - rCeil)
                val maxY = min(canvasH - 1, y + rCeil)
                for (x in 0 until canvasW) {
                    var best = src[y * canvasW + x]
                    if (best >= 0.999f) {
                        out[y * canvasW + x] = 1f
                        continue
                    }
                    val minX = max(0, x - rCeil)
                    val maxX = min(canvasW - 1, x + rCeil)
                    for (ny in minY..maxY) {
                        val dy = (ny - y).toFloat()
                        for (nx in minX..maxX) {
                            val sa = src[ny * canvasW + nx]
                            if (sa <= 0.01f) continue
                            val dist = sqrt(((nx - x) * (nx - x)).toFloat() + dy * dy)
                            val cov = (radius + 0.5f - dist).coerceIn(0f, 1f) * sa
                            if (cov > best) best = cov
                        }
                    }
                    out[y * canvasW + x] = best
                }
            }
            return out
        }

        val extrudeUnion = FloatArray(canvasW * canvasH)
        val steps = 16
        for (i in 1..steps) {
            val t = 0.05f + 0.95f * (i.toFloat() / steps.toFloat())
            val sx = extrudeDx * t
            val sy = extrudeDy * t
            for (y in 0 until canvasH) {
                for (x in 0 until canvasW) {
                    val v = sampleBilinear(baseAlpha, x - sx, y - sy)
                    if (v > extrudeUnion[y * canvasW + x]) {
                        extrudeUnion[y * canvasW + x] = v
                    }
                }
            }
        }

        val frontCutout = dilateCircular(baseAlpha, 1.35f * safeScale)
        val frontStroke = dilateCircular(baseAlpha, 1.45f * safeScale)
        val extrudeOuter = dilateCircular(extrudeUnion, 0.95f * safeScale)

        val outRgba = IntArray(canvasW * canvasH)
        val accent = theme.outGame.menuExtrudeAccent
        val strokeCol = theme.outGame.menuExtrudeStroke
        val faceCol = theme.colors.boneHi

        val angleRad = (52.0 * PI / 180.0).toFloat()
        val cosA = cos(angleRad)
        val sinA = sin(angleRad)
        val period = (5.0f * safeScale).coerceAtLeast(3.0f)
        val halfLine = (0.74f * safeScale).coerceAtLeast(0.55f)

        fun blendOver(dstR: Float, dstG: Float, dstB: Float, dstA: Float, srcCol: Color, srcAlpha: Float): FloatArray {
            val sa = (srcCol.a * srcAlpha).coerceIn(0f, 1f)
            if (sa <= 1e-4f) return floatArrayOf(dstR, dstG, dstB, dstA)
            val outA = sa + dstA * (1f - sa)
            if (outA <= 1e-5f) return floatArrayOf(0f, 0f, 0f, 0f)
            val outR = (srcCol.r * sa + dstR * dstA * (1f - sa)) / outA
            val outG = (srcCol.g * sa + dstG * dstA * (1f - sa)) / outA
            val outB = (srcCol.b * sa + dstB * dstA * (1f - sa)) / outA
            return floatArrayOf(outR, outG, outB, outA)
        }

        for (y in 0 until canvasH) {
            for (x in 0 until canvasW) {
                val idx = y * canvasW + x
                val faceA = baseAlpha[idx]
                val fStrokeA = frontStroke[idx]
                val cutoutA = frontCutout[idx]
                val extInA = (extrudeUnion[idx] * (1f - cutoutA)).coerceIn(0f, 1f)
                val extRingA = (extrudeOuter[idx] * (1f - extrudeUnion[idx]) * (1f - cutoutA)).coerceIn(0f, 1f)

                var r = 0f
                var g = 0f
                var b = 0f
                var a = 0f

                if (extInA > 1e-3f) {
                    val wash = blendOver(r, g, b, a, accent, 0.14f * extInA)
                    r = wash[0]; g = wash[1]; b = wash[2]; a = wash[3]

                    // SVG `patternTransform="rotate(-52)"` vertical line normal in top-down Pixmap coords
                    val rotX = x * cosA - y * sinA
                    val mod = rotX - floor(rotX / period) * period
                    val distToCenter = min(mod, period - mod)
                    val lineCov = (halfLine + 0.5f - distToCenter).coerceIn(0f, 1f)
                    if (lineCov > 1e-3f) {
                        val hatch = blendOver(r, g, b, a, accent, lineCov * extInA)
                        r = hatch[0]; g = hatch[1]; b = hatch[2]; a = hatch[3]
                    }
                }

                if (extRingA > 1e-3f) {
                    val rim = blendOver(r, g, b, a, accent, extRingA)
                    r = rim[0]; g = rim[1]; b = rim[2]; a = rim[3]
                }

                if (fStrokeA > 1e-3f) {
                    val st = blendOver(r, g, b, a, strokeCol, fStrokeA)
                    r = st[0]; g = st[1]; b = st[2]; a = st[3]
                }

                if (faceA > 1e-3f) {
                    val fc = blendOver(r, g, b, a, faceCol, faceA)
                    r = fc[0]; g = fc[1]; b = fc[2]; a = fc[3]
                }

                if (a > 1e-3f) {
                    outRgba[idx] = Color.rgba8888(r.coerceIn(0f, 1f), g.coerceIn(0f, 1f), b.coerceIn(0f, 1f), a.coerceIn(0f, 1f))
                }
            }
        }
        return outRgba
    }
}
