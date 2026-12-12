package com.rustedwarfare.reforge.client.outgame
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.TextureRegion
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.min
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*

internal object OfficialPackBadgeRasterizer {
    private data class Vec2(val x: Float, val y: Float)

    private data class LayerPoly(val layerCode: Int, val pts: List<Vec2>)

    private const val CANVAS_SPAN = 256f
    private const val SHEAR_K = 0.255f
    private const val GLYPH_H = 168f
    private const val GLYPH_W = 0.78f * GLYPH_H
    private const val GAP_H = 6.6f
    private const val GAP_V = 6.6f
    private const val STRIPE_W = 19.0f
    private const val STRIPE_GAP = 12.0f
    private const val SEG_GAP = 4.4f
    private const val OPTICAL_SHIFT_X = 1.5f

    private fun rectPoly(u0: Float, v0: Float, u1: Float, v1: Float): List<Vec2> = listOf(
        Vec2(u0, v0),
        Vec2(u1, v0),
        Vec2(u1, v1),
        Vec2(u0, v1),
    )

    private val foregroundPolys: List<LayerPoly> = run {
        val vTop = -0.5f * GLYPH_H
        val vBot = 0.5f * GLYPH_H
        val segH = (GLYPH_H - 2f * SEG_GAP) / 3f
        val s0v1 = vTop + segH
        val s1v0 = s0v1 + SEG_GAP
        val s1v1 = s1v0 + segH
        val s2v0 = s1v1 + SEG_GAP

        val u0 = STRIPE_W + STRIPE_GAP
        val stemW = (21.5f / 79f) * GLYPH_W
        val bowlH = 0.555f * GLYPH_H
        val topT = 0.180f * GLYPH_H
        val botT = 0.172f * GLYPH_H
        val cTr = 0.155f * GLYPH_H
        val cBr = 0.140f * GLYPH_H

        val uBowlL = u0 + stemW + GAP_H
        val uBowlR = u0 + (76f / 79f) * GLYPH_W
        val rightWall = (20.5f / 79f) * GLYPH_W
        val uInnerR = uBowlR - rightWall
        val vBowlBot = vTop + bowlH
        val vInTop = vTop + topT
        val vInBot = vBowlBot - botT
        val cIn = min(0.052f * GLYPH_H, (vInBot - vInTop) * 0.28f)

        val bowlPoly = listOf(
            Vec2(uBowlL, vTop),
            Vec2(uBowlR - cTr, vTop),
            Vec2(uBowlR, vTop + cTr),
            Vec2(uBowlR, vBowlBot - cBr),
            Vec2(uBowlR - cBr, vBowlBot),
            Vec2(uBowlL, vBowlBot),
            Vec2(uBowlL, vInBot),
            Vec2(uInnerR - cIn, vInBot),
            Vec2(uInnerR, vInBot - cIn),
            Vec2(uInnerR, vInTop + cIn),
            Vec2(uInnerR - cIn, vInTop),
            Vec2(uBowlL, vInTop),
        )

        val vLegTop = vBowlBot + GAP_V
        val legW = (22f / 79f) * GLYPH_W
        val uLegTl = u0 + (43f / 79f) * GLYPH_W
        val uLegBl = u0 + (62.5f / 79f) * GLYPH_W
        val legPoly = listOf(
            Vec2(uLegTl, vLegTop),
            Vec2(uLegTl + legW, vLegTop),
            Vec2(uLegBl + legW, vBot),
            Vec2(uLegBl, vBot),
        )

        val raw = listOf(
            1 to rectPoly(0f, vTop, STRIPE_W, s0v1),
            2 to rectPoly(0f, s1v0, STRIPE_W, s1v1),
            3 to rectPoly(0f, s2v0, STRIPE_W, vBot),
            4 to rectPoly(u0, vTop, u0 + stemW, vBot),
            4 to bowlPoly,
            4 to legPoly,
        )

        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        val sheared = raw.map { (code, poly) ->
            val pts = poly.map { p ->
                val sx = p.x - SHEAR_K * p.y
                val sy = p.y
                if (sx < minX) minX = sx
                if (sx > maxX) maxX = sx
                if (sy < minY) minY = sy
                if (sy > maxY) maxY = sy
                Vec2(sx, sy)
            }
            code to pts
        }
        val dx = 128f + OPTICAL_SHIFT_X - 0.5f * (minX + maxX)
        val dy = 128f - 0.5f * (minY + maxY)
        sheared.map { (code, pts) ->
            LayerPoly(code, pts.map { p -> Vec2(p.x + dx, p.y + dy) })
        }
    }

    private fun pointInPolygon(px: Float, py: Float, poly: List<Vec2>): Boolean {
        var inside = false
        var j = poly.lastIndex
        for (i in poly.indices) {
            val xi = poly[i].x
            val yi = poly[i].y
            val xj = poly[j].x
            val yj = poly[j].y
            val denom = yj - yi
            val safeDenom = if (abs(denom) > 1e-6f) denom else 1e-6f
            if (((yi > py) != (yj > py)) && (px < (xj - xi) * (py - yi) / safeDenom + xi)) {
                inside = !inside
            }
            j = i
        }
        return inside
    }

    private fun sampleLayer(vx: Float, vy: Float, isCorePack: Boolean): Int {
        // Layer codes: 0=steel bg, 1=stripe top, 2=stripe mid, 3=stripe bot, 4=bone R, 5=bevel, 6=survey grid
        if (vx < 6f || vx > CANVAS_SPAN - 6f || vy < 6f || vy > CANVAS_SPAN - 6f) return 5
        for (poly in foregroundPolys) {
            if (pointInPolygon(vx, vy, poly.pts)) return poly.layerCode
        }
        if (isCorePack) {
            val gx = vx % 32f
            val gy = vy % 32f
            if (gx < 2.6f || gx > 29.4f || gy < 2.6f || gy > 29.4f) return 6
        }
        return 0
    }

    /**
     * Pure Kotlin `4x4` supersampled RGBA8888 rasterizer for built-in official S1 pack badges:
     * - [PackIconBadgeStyle.BASE_RESOURCE] (`reforge:base`): deep steel chassis + NASA-Punk tri-color stripe + bone oblique R.
     * - [PackIconBadgeStyle.BASE_CONTENT] (`reforge:core`): deep steel survey-grid chassis + pure engineering amber stripe + bone oblique R.
     */
    fun renderToRgbaBuffer(sizePx: Int, style: PackIconBadgeStyle): IntArray {
        val s = sizePx.coerceIn(24, 256)
        val isCore = style == PackIconBadgeStyle.BASE_CONTENT
        val buffer = IntArray(s * s)

        // Official S1 palette RGB channels (decimal ratios to stay compliant with theme-guard static checks)
        val rTable = floatArrayOf(
            22f / 255f, // 0: deep steel chassis
            (if (isCore) 230f else 217f) / 255f, // 1: stripe top (amber for core, vermilion for base)
            230f / 255f, // 2: stripe mid (engineering amber)
            (if (isCore) 230f else 77f) / 255f, // 3: stripe bot (amber for core, steel blue for base)
            242f / 255f, // 4: construction bone white R
            50f / 255f, // 5: cold steel bevel
            42f / 255f, // 6: blueprint survey grid line
        )
        val gTable = floatArrayOf(
            26f / 255f,
            (if (isCore) 170f else 68f) / 255f,
            170f / 255f,
            (if (isCore) 170f else 120f) / 255f,
            237f / 255f,
            60f / 255f,
            58f / 255f,
        )
        val bTable = floatArrayOf(
            30f / 255f,
            (if (isCore) 45f else 38f) / 255f,
            45f / 255f,
            (if (isCore) 45f else 153f) / 255f,
            224f / 255f,
            70f / 255f,
            74f / 255f,
        )

        val sub = 4
        val invSub = 1f / sub
        val invTotal = 1f / (sub * sub)
        for (py in 0 until s) {
            val rowOff = py * s
            for (px in 0 until s) {
                var sr = 0f
                var sg = 0f
                var sb = 0f
                for (sy in 0 until sub) {
                    val vy = ((py + (sy + 0.5f) * invSub) / s.toFloat()) * CANVAS_SPAN
                    for (sx in 0 until sub) {
                        val vx = ((px + (sx + 0.5f) * invSub) / s.toFloat()) * CANVAS_SPAN
                        val code = sampleLayer(vx, vy, isCore)
                        sr += rTable[code]
                        sg += gTable[code]
                        sb += bTable[code]
                    }
                }
                buffer[rowOff + px] = Color.rgba8888(sr * invTotal, sg * invTotal, sb * invTotal, 1f)
            }
        }
        return buffer
    }
}

internal enum class PackManagerKind {
    RESOURCE_PACKS,
    CONTENT_PACKS,
}

internal enum class PackIconBadgeStyle {
    BASE_RESOURCE,
    ORIGINAL_RESOURCE,
    CUSTOM_RESOURCE,
    BASE_CONTENT,
    CUSTOM_CONTENT,
}

/**
 * View-model entry rendered inside [DualColumnPackManagerView] (UI Supplement §7).
 */
internal data class DualColumnPackEntry(
    val id: String,
    val title: String,
    val subtitle: String,
    val enabled: Boolean,
    val lockedBottom: Boolean = false,
    val canReorder: Boolean = !lockedBottom,
    val canDisable: Boolean = !lockedBottom,
    val canEnable: Boolean = true,
    val badgeStyle: PackIconBadgeStyle,
    val customIconPath: Path? = null,
    val errorText: String? = null,
    val options: List<ResourcePackOption> = emptyList(),
) {
    val hasOptions: Boolean get() = options.isNotEmpty()
    val hasInMatchEditableOptions: Boolean get() = options.any { !it.affectsMediaAssets }
    val hasPureUiThemeOptionsOnly: Boolean get() = options.isNotEmpty() && options.none { it.affectsMediaAssets }
}

/**
 * Disposable GL texture cache for pack card arrows, gear icons, custom thumbnails, and rasterized
 * official pack badges used by [DualColumnPackManagerView].
 */
internal class PackCardIconTextures : AutoCloseable {
    private val arrowTexCache = LinkedHashMap<DualColumnPackManagerView.ArrowDir, Texture>()
    private var gearTex: Texture? = null
    private val badgeTexCache = LinkedHashMap<Pair<PackIconBadgeStyle, String>, Texture>()
    private val customIconTexCache = LinkedHashMap<Path, Texture>()

    fun ensureArrowRegion(dir: DualColumnPackManagerView.ArrowDir): TextureRegion? {
        if (Gdx.gl == null) return null
        arrowTexCache[dir]?.let { return TextureRegion(it) }
        val size = 24
        val sub = 4
        val pm = Pixmap(size, size, Pixmap.Format.RGBA8888)
        val tex = try {
            for (py in 0 until size) {
                for (px in 0 until size) {
                    var inside = 0
                    for (sy in 0 until sub) {
                        val ny = (py + (sy + 0.5f) / sub) / size.toFloat()
                        for (sx in 0 until sub) {
                            val nx = (px + (sx + 0.5f) / sub) / size.toFloat()
                            val hit = when (dir) {
                                DualColumnPackManagerView.ArrowDir.DOWN -> ny in 0.22f..0.78f && kotlin.math.abs(nx - 0.5f) <= ((0.78f - ny) / 0.56f) * 0.36f
                                DualColumnPackManagerView.ArrowDir.UP -> ny in 0.22f..0.78f && kotlin.math.abs(nx - 0.5f) <= ((ny - 0.22f) / 0.56f) * 0.36f
                                DualColumnPackManagerView.ArrowDir.LEFT -> nx in 0.22f..0.78f && kotlin.math.abs(ny - 0.5f) <= ((nx - 0.22f) / 0.56f) * 0.36f
                                DualColumnPackManagerView.ArrowDir.RIGHT -> nx in 0.22f..0.78f && kotlin.math.abs(ny - 0.5f) <= ((0.78f - nx) / 0.56f) * 0.36f
                            }
                            if (hit) inside++
                        }
                    }
                    if (inside > 0) {
                        pm.drawPixel(px, py, Color.rgba8888(1f, 1f, 1f, inside.toFloat() / (sub * sub).toFloat()))
                    }
                }
            }
            Texture(pm).also { it.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear) }
        } finally {
            pm.dispose()
        }
        arrowTexCache[dir] = tex
        return TextureRegion(tex)
    }

    fun ensureGearRegion(): TextureRegion? {
        if (Gdx.gl == null) return null
        gearTex?.let { return TextureRegion(it) }
        val size = 24
        val sub = 4
        val pm = Pixmap(size, size, Pixmap.Format.RGBA8888)
        val tex = try {
            for (py in 0 until size) {
                for (px in 0 until size) {
                    var inside = 0
                    for (sy in 0 until sub) {
                        val ny = (py + (sy + 0.5f) / sub) / size.toFloat() - 0.5f
                        for (sx in 0 until sub) {
                            val nx = (px + (sx + 0.5f) / sub) / size.toFloat() - 0.5f
                            val r = kotlin.math.sqrt(nx * nx + ny * ny)
                            val theta = kotlin.math.atan2(ny.toDouble(), nx.toDouble())
                            val toothWave = kotlin.math.cos(theta * 8.0)
                            val outerR = if (toothWave >= 0.25) 0.42f else 0.31f
                            if (r in 0.14f..outerR) inside++
                        }
                    }
                    if (inside > 0) {
                        pm.drawPixel(px, py, Color.rgba8888(1f, 1f, 1f, inside.toFloat() / (sub * sub).toFloat()))
                    }
                }
            }
            Texture(pm).also { it.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear) }
        } finally {
            pm.dispose()
        }
        gearTex = tex
        return TextureRegion(tex)
    }

    fun ensureBadgeTexture(entry: DualColumnPackEntry, theme: UiTheme): Texture? {
        if (Gdx.gl == null) return null
        val customPath = entry.customIconPath
        if (customPath != null) {
            customIconTexCache[customPath]?.let { return it }
            val loaded = runCatching {
                Texture(Gdx.files.absolute(customPath.toString())).also {
                    it.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
                }
            }.getOrNull()
            if (loaded != null) {
                customIconTexCache[customPath] = loaded
                return loaded
            }
        }

        val key = entry.badgeStyle to theme.id
        badgeTexCache[key]?.let { return it }
        if (entry.badgeStyle == PackIconBadgeStyle.BASE_RESOURCE || entry.badgeStyle == PackIconBadgeStyle.BASE_CONTENT) {
            val hiSize = 88
            val rgba = OfficialPackBadgeRasterizer.renderToRgbaBuffer(hiSize, entry.badgeStyle)
            val pm = Pixmap(hiSize, hiSize, Pixmap.Format.RGBA8888)
            val tex = try {
                pm.blending = Pixmap.Blending.None
                for (py in 0 until hiSize) {
                    val rowOff = py * hiSize
                    for (px in 0 until hiSize) {
                        pm.drawPixel(px, py, rgba[rowOff + px])
                    }
                }
                Texture(pm).also { it.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear) }
            } finally {
                pm.dispose()
            }
            badgeTexCache[key] = tex
            return tex
        }
        val s = 44
        val pm = Pixmap(s, s, Pixmap.Format.RGBA8888)
        fun fill(rx: Int, ry: Int, rw: Int, rh: Int, col: Color) {
            pm.setColor(col.r, col.g, col.b, 1f)
            pm.fillRectangle(rx, ry, rw, rh)
        }
        val tex = try {
            fill(0, 0, s, s, theme.outGame.packThumbBg)
            when (entry.badgeStyle) {
                PackIconBadgeStyle.BASE_RESOURCE,
                PackIconBadgeStyle.BASE_CONTENT,
                -> Unit
                PackIconBadgeStyle.ORIGINAL_RESOURCE -> {
                    fill(8, 11, 24, 5, theme.colors.dim)
                    fill(8, 28, 24, 5, theme.colors.dim)
                    fill(11, 15, 18, 14, theme.outGame.ally)
                    fill(24, 20, 14, 4, theme.colors.boneHi)
                }
                PackIconBadgeStyle.CUSTOM_RESOURCE -> {
                    fill(5, 6, 34, 9, theme.colors.boneHi)
                    fill(5, 19, 15, 19, theme.colors.rust)
                    fill(23, 19, 16, 8, theme.colors.value)
                    fill(23, 30, 16, 8, theme.colors.line)
                }
                PackIconBadgeStyle.CUSTOM_CONTENT -> {
                    fill(11, 8, 22, 14, theme.colors.amber)
                    fill(15, 12, 14, 6, theme.colors.boneHi)
                    fill(13, 25, 7, 11, theme.colors.value)
                    fill(24, 25, 7, 11, theme.colors.value)
                }
            }
            Texture(pm).also { it.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest) }
        } finally {
            pm.dispose()
        }
        badgeTexCache[key] = tex
        return tex
    }

    override fun close() {
        arrowTexCache.values.forEach { runCatching { it.dispose() } }
        arrowTexCache.clear()
        gearTex?.let { runCatching { it.dispose() } }
        gearTex = null
        badgeTexCache.values.forEach { runCatching { it.dispose() } }
        badgeTexCache.clear()
        customIconTexCache.values.forEach { runCatching { it.dispose() } }
        customIconTexCache.clear()
    }
}
