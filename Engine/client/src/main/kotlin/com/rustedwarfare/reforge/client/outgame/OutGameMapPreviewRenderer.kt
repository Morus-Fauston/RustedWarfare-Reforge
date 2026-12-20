package com.rustedwarfare.reforge.client.outgame
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.utils.GdxNativesLoader
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Locale
import java.util.stream.Collectors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*

/**
 * Pure [UiTheme]-token map preview, native thumbnail adapter & HTML Demo `mapSVG` constructivist blueprint renderer.
 */
internal object OutGameMapPreviewRenderer {
    init {
        runCatching { GdxNativesLoader.load() }
    }

    private enum class CellTerrain { DEEP_WATER, SHALLOW_WATER, SAND, LOW_LAND, MID_LAND, HIGH_LAND, RIDGE }

    private fun classifyTile(map: MapDefinition, col: Int, row: Int): CellTerrain {
        val waterPassable = !map.waterBlocking.isBlocked(col, row)
        val landBlocked = map.blocking.isBlocked(col, row)
        if (waterPassable && landBlocked) {
            val nearShore = (-1..1).any { dy ->
                (-1..1).any { dx ->
                    val nc = (col + dx).coerceIn(0, map.widthTiles - 1)
                    val nr = (row + dy).coerceIn(0, map.heightTiles - 1)
                    !map.blocking.isBlocked(nc, nr)
                }
            }
            return if (nearShore) CellTerrain.SHALLOW_WATER else CellTerrain.DEEP_WATER
        }
        if (map.hoverBlocking.isBlocked(col, row) && !map.overCliffWaterBlocking.isBlocked(col, row)) {
            return CellTerrain.RIDGE
        }
        if (landBlocked) {
            return CellTerrain.HIGH_LAND
        }
        val nearWater = (-1..1).any { dy ->
            (-1..1).any { dx ->
                val nc = (col + dx).coerceIn(0, map.widthTiles - 1)
                val nr = (row + dy).coerceIn(0, map.heightTiles - 1)
                !map.waterBlocking.isBlocked(nc, nr) && map.blocking.isBlocked(nc, nr)
            }
        }
        if (nearWater) return CellTerrain.SAND
        val subtle = ((col * 73 + row * 131) xor ((col / 3) * 19 + (row / 3) * 37)) and 7
        return when {
            subtle >= 6 -> CellTerrain.HIGH_LAND
            subtle >= 3 -> CellTerrain.MID_LAND
            else -> CellTerrain.LOW_LAND
        }
    }

    private fun fillBufRect(buf: IntArray, bufW: Int, bufH: Int, rx: Int, ry: Int, rw: Int, rh: Int, rgba: Int) {
        val x0 = rx.coerceAtLeast(0)
        val y0 = ry.coerceAtLeast(0)
        val x1 = (rx + rw).coerceAtMost(bufW)
        val y1 = (ry + rh).coerceAtMost(bufH)
        for (py in y0 until y1) {
            val rowOff = py * bufW
            for (px in x0 until x1) {
                buf[rowOff + px] = rgba
            }
        }
    }

    private fun blendOverRgba(dstRgba: Int, src: Color): Int {
        val a = src.a.coerceIn(0f, 1f)
        if (a <= 0.001f) return dstRgba
        if (a >= 0.999f) return Color.rgba8888(src.r, src.g, src.b, 1f)
        val dr = ((dstRgba ushr 24) and 0xFF) / 255f
        val dg = ((dstRgba ushr 16) and 0xFF) / 255f
        val db = ((dstRgba ushr 8) and 0xFF) / 255f
        val or = (dr * (1f - a) + src.r * a).coerceIn(0f, 1f)
        val og = (dg * (1f - a) + src.g * a).coerceIn(0f, 1f)
        val ob = (db * (1f - a) + src.b * a).coerceIn(0f, 1f)
        return Color.rgba8888(or, og, ob, 1f)
    }

    fun renderTacticalRgbaBuffer(
        map: MapDefinition,
        targetWidthPx: Int = 256,
        targetHeightPx: Int = 256,
        theme: UiTheme,
    ): IntArray {
        val wPx = targetWidthPx.coerceIn(32, 1024)
        val hPx = targetHeightPx.coerceIn(32, 1024)
        val buf = IntArray(wPx * hPx)

        val c = theme.colors
        val og = theme.outGame
        val darkAnchor = if (c.well.r < c.boneHi.r) c.well else c.boneHi
        val midAnchor = darkAnchor.cpy().lerp(c.line, 0.22f)
        val lightAnchor = if (c.well.r < c.boneHi.r) c.bone else c.well
        val pBlue = theme.palettes.playerColor(2)
        val pCyan = theme.palettes.playerColor(4)

        val deepCol = Color.rgba8888(darkAnchor.cpy().lerp(pBlue, 0.16f).apply { a = 1f })
        val shalCol = Color.rgba8888(darkAnchor.cpy().lerp(pCyan, 0.24f).apply { a = 1f })
        val sandCol = Color.rgba8888(midAnchor.cpy().lerp(c.amber, 0.18f).apply { a = 1f })
        val lowCol = Color.rgba8888(darkAnchor.cpy().lerp(og.ally, 0.18f).apply { a = 1f })
        val midCol = Color.rgba8888(midAnchor.cpy().lerp(og.ally, 0.18f).apply { a = 1f })
        val highCol = Color.rgba8888(midAnchor.cpy().lerp(lightAnchor, 0.20f).apply { a = 1f })
        val ridgeCol = Color.rgba8888(midAnchor.cpy().lerp(lightAnchor, 0.34f).apply { a = 1f })
        val contourCol = Color.rgba8888(midAnchor.cpy().lerp(lightAnchor, 0.26f).apply { a = 1f })
        val gridDark = Color.rgba8888(darkAnchor.cpy().lerp(midAnchor, 0.25f).apply { a = 1f })

        val mapW = map.widthTiles.coerceAtLeast(1)
        val mapH = map.heightTiles.coerceAtLeast(1)
        val classified = Array(mapH) { row -> IntArray(mapW) { col -> classifyTile(map, col, row).ordinal } }

        fun colorForOrdinal(ord: Int): Int = when (CellTerrain.entries[ord]) {
            CellTerrain.DEEP_WATER -> deepCol
            CellTerrain.SHALLOW_WATER -> shalCol
            CellTerrain.SAND -> sandCol
            CellTerrain.LOW_LAND -> lowCol
            CellTerrain.MID_LAND -> midCol
            CellTerrain.HIGH_LAND -> highCol
            CellTerrain.RIDGE -> ridgeCol
        }

        for (py in 0 until hPx) {
            val row = ((py.toLong() * mapH) / hPx).toInt().coerceIn(0, mapH - 1)
            val prevRow = (((py - 1).coerceAtLeast(0).toLong() * mapH) / hPx).toInt().coerceIn(0, mapH - 1)
            val isGridY = py % 16 == 0
            val rowOff = py * wPx
            for (px in 0 until wPx) {
                val col = ((px.toLong() * mapW) / wPx).toInt().coerceIn(0, mapW - 1)
                val prevCol = (((px - 1).coerceAtLeast(0).toLong() * mapW) / wPx).toInt().coerceIn(0, mapW - 1)
                val ord = classified[row][col]
                val isContour = classified[prevRow][col] != ord || classified[row][prevCol] != ord
                val isGridX = px % 16 == 0
                buf[rowOff + px] = when {
                    isContour -> contourCol
                    isGridX || isGridY -> if (ord == CellTerrain.DEEP_WATER.ordinal) gridDark else colorForOrdinal(ord)
                    else -> colorForOrdinal(ord)
                }
            }
        }

        val oreBorder = Color.rgba8888(darkAnchor.cpy().apply { a = 1f })
        val oreFill = Color.rgba8888(darkAnchor.cpy().lerp(lightAnchor, 0.52f).apply { a = 1f })
        val oreShine = Color.rgba8888(lightAnchor.cpy().apply { a = 1f })
        val markerHalf = (minOf(wPx, hPx) / 42).coerceIn(3, 8)

        for (row in 0 until mapH) {
            for (col in 0 until mapW) {
                if (!map.isResourcePool(col, row)) continue
                val cx = (((col + 0.5f) / mapW) * wPx).roundToInt()
                val cy = (((row + 0.5f) / mapH) * hPx).roundToInt()
                val sz = markerHalf * 2
                fillBufRect(buf, wPx, hPx, cx - markerHalf - 1, cy - markerHalf - 1, sz + 2, sz + 2, oreBorder)
                fillBufRect(buf, wPx, hPx, cx - markerHalf + 1, cy - markerHalf + 1, (sz - 2).coerceAtLeast(2), (sz - 2).coerceAtLeast(2), oreFill)
                val shineSz = (sz / 3).coerceAtLeast(2)
                fillBufRect(buf, wPx, hPx, cx - markerHalf + 2, cy - markerHalf + 2, shineSz, shineSz, oreShine)
            }
        }
        return buf
    }

    fun renderTacticalPixmap(
        map: MapDefinition,
        targetWidthPx: Int = 256,
        targetHeightPx: Int = 256,
        theme: UiTheme,
    ): Pixmap {
        val wPx = targetWidthPx.coerceIn(64, 1024)
        val hPx = targetHeightPx.coerceIn(64, 1024)
        val buf = renderTacticalRgbaBuffer(map, wPx, hPx, theme)
        return pixelBuffer(wPx, hPx, buf)
    }

    /**
     * Synthesizes a square card preview pixmap by aspect-fitting the self-rendered real-biome map
     * onto `theme.colors.well` (`ENG-P025-006`; never loads official `*_map.png` baked thumbnails).
     */
    fun loadOrRenderSquareCardPixmap(
        entry: MapPickerEntry,
        sizePx: Int,
        theme: UiTheme,
        visuals: PreparedVisualAssets? = null,
        originalDirectory: Path? = OutGameMapCatalog.defaultOriginalDirectory,
    ): Pixmap {
        val raw = RealBiomeMapPreviewSynthesizer.renderPreviewPixmap(
            map = entry.mapDefinition,
            maxEdgePx = sizePx,
            theme = theme,
            visuals = visuals,
            originalDirectory = originalDirectory,
        )
        try {
            val out = Pixmap(sizePx, sizePx, Pixmap.Format.RGBA8888)
            out.blending = Pixmap.Blending.None
            out.filter = Pixmap.Filter.BiLinear
            out.setColor(theme.colors.well.r, theme.colors.well.g, theme.colors.well.b, 1f)
            out.fill()
            val fit = MapPreviewFitRect.forMap(0f, 0f, sizePx.toFloat(), sizePx.toFloat(), entry.mapDefinition)
            out.drawPixmap(
                raw,
                0,
                0,
                raw.width,
                raw.height,
                fit.x.roundToInt().coerceIn(0, sizePx - 1),
                fit.y.roundToInt().coerceIn(0, sizePx - 1),
                fit.width.roundToInt().coerceIn(1, sizePx),
                fit.height.roundToInt().coerceIn(1, sizePx),
            )
            return out
        } finally {
            raw.dispose()
        }
    }

    // Deterministic value-noise procedural map blueprint generator (`{cols:80, rows:45, t:20, seed:3.1, rw:2.2, sc:9, ore:26}`)
    private fun hSvg(x: Int, y: Int, s: Double): Double {
        val v = sin(x * 127.1 + y * 311.7 + s * 74.7) * 43758.5453
        return v - floor(v)
    }

    private fun vnSvg(x: Double, y: Double, s: Double): Double {
        val xi = floor(x).toInt()
        val yi = floor(y).toInt()
        val xf = x - xi
        val yf = y - yi
        val u = xf * xf * (3.0 - 2.0 * xf)
        val v = yf * yf * (3.0 - 2.0 * yf)
        val a = hSvg(xi, yi, s)
        val b = hSvg(xi + 1, yi, s)
        val c = hSvg(xi, yi + 1, s)
        val d = hSvg(xi + 1, yi + 1, s)
        return a + (b - a) * u + (c - a) * v + (a - b - c + d) * u * v
    }

    /**
     * Renders the procedural constructivist blueprint tile (`80×45` cells of `20px`
     * = `1600×900` repeatable unit, or arbitrary `cols × rows` at `cellPx`), driven strictly by [UiTheme.outGame]
     * blueprint tokens (`backdropWater / backdropLow / backdropMid / backdropHigh / backdropOre / backdropGrid`).
     */
    fun renderDemoMapSvgBlueprintRgbaBuffer(
        theme: UiTheme,
        cols: Int = 80,
        rows: Int = 45,
        cellPx: Int = 20,
        seed: Double = 3.1,
        riverWidth: Double = 2.2,
        scale: Double = 9.0,
        oreCount: Int = 26,
    ): IntArray {
        val safeCols = cols.coerceIn(16, 200)
        val safeRows = rows.coerceIn(9, 120)
        val t = cellPx.coerceIn(4, 32)
        val wPx = safeCols * t
        val hPx = safeRows * t
        val buf = IntArray(wPx * hPx)

        val og = theme.outGame
        val waterRgba = Color.rgba8888(og.backdropWater.r, og.backdropWater.g, og.backdropWater.b, 1f)
        val lowRgba = Color.rgba8888(og.backdropLow.r, og.backdropLow.g, og.backdropLow.b, 1f)
        val midRgba = Color.rgba8888(og.backdropMid.r, og.backdropMid.g, og.backdropMid.b, 1f)
        val highRgba = Color.rgba8888(og.backdropHigh.r, og.backdropHigh.g, og.backdropHigh.b, 1f)
        val oreRgba = Color.rgba8888(og.backdropOre.r, og.backdropOre.g, og.backdropOre.b, 1f)
        val gridColor = og.backdropGrid

        // 0 = water, 1 = low, 2 = mid, 3 = high
        val grid = Array(safeRows) { y ->
            IntArray(safeCols) { x ->
                val n = vnSvg(x / scale, y / scale, seed) * 0.65 +
                    vnSvg(x / (scale * 0.4), y / (scale * 0.4), seed + 9.0) * 0.35
                // Periodic meandering river across 80x45 reference tiles so larger viewports stay naturally proportioned
                val localX = (x % 80).toDouble()
                val localY = (y % 45).toDouble()
                val riverCenterY = 45.0 * 0.5 + sin((localX / 80.0) * PI * 3.0 + seed) * (45.0 * 0.22)
                val d = abs(localY - riverCenterY)
                when {
                    d < riverWidth || n < 0.20 -> 0
                    n > 0.70 -> 3
                    n > 0.42 -> 2
                    else -> 1
                }
            }
        }

        for (gy in 0 until safeRows) {
            for (gx in 0 until safeCols) {
                val fill = when (grid[gy][gx]) {
                    0 -> waterRgba
                    3 -> highRgba
                    2 -> midRgba
                    else -> lowRgba
                }
                fillBufRect(buf, wPx, hPx, gx * t, gy * t, t, t, fill)
            }
        }

        // 2x2 quad ore clusters (`x*t + t*0.28`, `t*0.44`) tiled per 80x45 sector
        val dotOff = (t * 0.28f).roundToInt().coerceAtLeast(1)
        val dotSz = (t * 0.44f).roundToInt().coerceAtLeast(2)
        val sectorCols = ceil(safeCols / 80.0).toInt().coerceAtLeast(1)
        val sectorRows = ceil(safeRows / 45.0).toInt().coerceAtLeast(1)
        for (sy in 0 until sectorRows) {
            for (sx in 0 until sectorCols) {
                val secSeed = seed + sx * 5.3 + sy * 11.7
                for (k in 0 until oreCount) {
                    val cx = sx * 80 + floor(hSvg(k, 1, secSeed) * 80.0).toInt()
                    val cy = sy * 45 + floor(hSvg(k, 2, secSeed) * 45.0).toInt()
                    for (j in 0 until 4) {
                        val ox = cx + (j and 1)
                        val oy = cy + (j shr 1)
                        if (oy in 0 until safeRows && ox in 0 until safeCols && grid[oy][ox] != 0) {
                            fillBufRect(buf, wPx, hPx, ox * t + dotOff, oy * t + dotOff, dotSz, dotSz, oreRgba)
                        }
                    }
                }
            }
        }

        // Crisp 1px blueprint grid lines (`stroke-width="1"`, `shape-rendering="crispEdges"`)
        for (py in 0 until hPx) {
            val rowOff = py * wPx
            if (py % t == 0) {
                for (px in 0 until wPx) {
                    buf[rowOff + px] = blendOverRgba(buf[rowOff + px], gridColor)
                }
            } else {
                var px = 0
                while (px < wPx) {
                    buf[rowOff + px] = blendOverRgba(buf[rowOff + px], gridColor)
                    px += t
                }
            }
        }
        return buf
    }

    /** Retains compatible overload signature for tests while delegating to HTML Demo `mapSVG` blueprint generator. */
    fun renderBackdropBlueprintRgbaBuffer(
        @Suppress("UNUSED_PARAMETER") map: MapDefinition? = null,
        theme: UiTheme,
        widthPx: Int = 1600,
        heightPx: Int = 900,
    ): IntArray {
        val cellPx = 20
        val cols = ((widthPx.coerceIn(160, 3200) + cellPx - 1) / cellPx).coerceAtLeast(8)
        val rows = ((heightPx.coerceIn(90, 2000) + cellPx - 1) / cellPx).coerceAtLeast(5)
        return renderDemoMapSvgBlueprintRgbaBuffer(theme = theme, cols = cols, rows = rows, cellPx = cellPx)
    }

    fun renderBackdropBlueprintPixmap(
        theme: UiTheme,
        cols: Int = 96,
        rows: Int = 56,
        cellPx: Int = 20,
    ): Pixmap {
        val safeCols = cols.coerceIn(16, 200)
        val safeRows = rows.coerceIn(9, 120)
        val t = cellPx.coerceIn(4, 32)
        val wPx = safeCols * t
        val hPx = safeRows * t
        val buf = renderDemoMapSvgBlueprintRgbaBuffer(theme = theme, cols = safeCols, rows = safeRows, cellPx = t)
        return pixelBuffer(wPx, hPx, buf)
    }

    internal fun pixelBuffer(width: Int, height: Int, buf: IntArray): Pixmap {
        require(buf.size == width * height)
        val pm = Pixmap(width, height, Pixmap.Format.RGBA8888)
        try {
            pm.blending = Pixmap.Blending.None
            pm.pixels.duplicate().order(java.nio.ByteOrder.BIG_ENDIAN).asIntBuffer().put(buf)
            return pm
        } catch (failure: Throwable) {
            pm.dispose()
            throw failure
        }
    }
}
