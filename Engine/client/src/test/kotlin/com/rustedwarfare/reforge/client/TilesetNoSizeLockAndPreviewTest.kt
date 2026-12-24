package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.RealBiomeMapPreviewSynthesizer
import com.rustedwarfare.reforge.client.render.TileAverageColor
import com.rustedwarfare.reforge.core.content.*
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TilesetNoSizeLockAndPreviewTest {

    private fun buildGridPngBytes(
        cols: Int,
        rows: Int,
        tileW: Int,
        tileH: Int,
        margin: Int,
        spacing: Int,
        colors: IntArray,
        extraPadX: Int = 0,
        extraPadY: Int = 0,
    ): ByteArray {
        val imgW = 2 * margin + cols * tileW + (cols - 1).coerceAtLeast(0) * spacing + extraPadX
        val imgH = 2 * margin + rows * tileH + (rows - 1).coerceAtLeast(0) * spacing + extraPadY
        val img = BufferedImage(imgW, imgH, BufferedImage.TYPE_INT_ARGB)
        for (idx in colors.indices) {
            val c = idx % cols
            val r = idx / cols
            val x0 = margin + c * (tileW + spacing)
            val y0 = margin + r * (tileH + spacing)
            val argb = (0xFF shl 24) or (colors[idx] and 0xFFFFFF)
            for (y in y0 until y0 + tileH) {
                for (x in x0 until x0 + tileW) {
                    img.setRGB(x, y, argb)
                }
            }
        }
        return ByteArrayOutputStream().use { baos ->
            ImageIO.write(img, "png", baos)
            baos.toByteArray()
        }
    }

    private fun sampleBufferedImage(
        key: RealBiomeMapPreviewSynthesizer.TilesetPaletteKey,
        img: BufferedImage,
    ): RealBiomeMapPreviewSynthesizer.CachedTilesetColors {
        val stepX = (key.pixelTileWidth + key.spacing).coerceAtLeast(1)
        val stepY = (key.pixelTileHeight + key.spacing).coerceAtLeast(1)
        val availCols = ((img.width - 2 * key.margin + key.spacing) / stepX).coerceAtLeast(1)
        val availRows = ((img.height - 2 * key.margin + key.spacing) / stepY).coerceAtLeast(1)
        val colors = Array(availCols * availRows) { idx ->
            val c = idx % availCols
            val r = idx / availCols
            val rx = (key.margin + c * stepX).coerceIn(0, (img.width - 1).coerceAtLeast(0))
            val ry = (key.margin + r * stepY).coerceIn(0, (img.height - 1).coerceAtLeast(0))
            val rw = key.pixelTileWidth.coerceAtMost(img.width - rx).coerceAtLeast(1)
            val rh = key.pixelTileHeight.coerceAtMost(img.height - ry).coerceAtLeast(1)
            var sumR = 0L
            var sumG = 0L
            var sumB = 0L
            var opaque = 0L
            val total = rw.toLong() * rh.toLong()
            for (py in ry until ry + rh) {
                for (px in rx until rx + rw) {
                    val argb = img.getRGB(px, py)
                    val a = (argb ushr 24) and 0xFF
                    if (a > 0) {
                        sumR += (argb ushr 16) and 0xFF
                        sumG += (argb ushr 8) and 0xFF
                        sumB += argb and 0xFF
                        opaque++
                    }
                }
            }
            if (opaque == 0L) {
                TileAverageColor(0, 0, 0, 0f)
            } else {
                TileAverageColor(
                    r = (sumR / opaque).toInt(),
                    g = (sumG / opaque).toInt(),
                    b = (sumB / opaque).toInt(),
                    alphaRatio = opaque.toFloat() / total.toFloat(),
                )
            }
        }
        return RealBiomeMapPreviewSynthesizer.CachedTilesetColors(availCols, availRows, colors, img.width, img.height)
    }

    @Test
    fun dynamicAtlasGridLayoutHandlesCustomDimensionsMarginsSpacingsAndRepackedColumnsWithoutMisalignment() {
        // Non-original 32x24 tiles with margin=2, spacing=1 on 3x2 sheet (102x53 + 5px remainder)
        val layout = TilesetAtlasResolver.computeAtlasGridLayout(
            textureWidth = 107,
            textureHeight = 58,
            pixelTileWidth = 32,
            pixelTileHeight = 24,
            margin = 2,
            spacing = 1,
            declaredColumns = 0, // omitted columns -> dynamically derived
            tileCount = 6,
            isPlaceholderFallback = false,
        )
        assertEquals(3, layout.availCols)
        assertEquals(2, layout.availRows)
        assertEquals(3, layout.effectiveCols)
        for (i in 0 until 6) {
            val rect = TilesetAtlasResolver.sliceTileRect(layout, i)
            assertEquals(2 + (i % 3) * 33, rect.x)
            assertEquals(2 + (i / 3) * 25, rect.y)
            assertEquals(32, rect.width)
            assertEquals(24, rect.height)
            assertTrue(rect.x + rect.width <= 107 && rect.y + rect.height <= 58)
        }

        // Repacked texture: declared 3 cols x 4 rows (12 tiles), actual texture has 5 cols x 3 rows (15 tiles).
        // Must switch ENTIRE atlas consistently to 5 cols instead of mid-loop jumping at index 9!
        val repacked = TilesetAtlasResolver.computeAtlasGridLayout(
            textureWidth = 160,
            textureHeight = 96,
            pixelTileWidth = 32,
            pixelTileHeight = 32,
            margin = 0,
            spacing = 0,
            declaredColumns = 3,
            tileCount = 12,
            isPlaceholderFallback = false,
        )
        assertEquals(5, repacked.effectiveCols)
        val seenCoords = HashSet<Pair<Int, Int>>()
        for (i in 0 until 12) {
            val rect = TilesetAtlasResolver.sliceTileRect(repacked, i)
            assertTrue(seenCoords.add(rect.x to rect.y), "Every tile 0..11 must map to a unique non-overlapping cell")
            assertTrue(rect.x + rect.width <= 160 && rect.y + rect.height <= 96)
        }
    }

    @Test
    fun customDimensionMapPackagePrivatePngAndResourcePackOverrideUpdatePreviewAndSignature() {
        val temp = Files.createTempDirectory("reforge-tileset-preview-")
        RealBiomeMapPreviewSynthesizer.clearCache()
        try {
            // Build a .map package with a 32x24 custom tileset (margin=2, spacing=1, 2x2 distinct colors)
            val mapDir = Files.createDirectory(temp.resolve("custom_atlas.map"))
            Files.createDirectories(mapDir.resolve("assets"))
            Files.createDirectories(mapDir.resolve("worlds/main"))

            val privateColors = intArrayOf(0xE02020, 0x20D020, 0x2040E0, 0xE0C020) // R, G, B, Y
            val privatePng = buildGridPngBytes(cols = 2, rows = 2, tileW = 32, tileH = 24, margin = 2, spacing = 1, colors = privateColors)
            Files.write(mapDir.resolve("assets/biome_hd.png"), privatePng)

            val ground = intArrayOf(1, 2, 3, 4)
            val layers = listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, ground))
            val sem = ShortArray(4) { 0 }
            Files.write(mapDir.resolve("worlds/main/tiles.bin"), TilesBinCodec.encode(2, 2, layers, sem))
            Files.write(
                mapDir.resolve("map.json"),
                """
                {
                  "formatVersion": 1,
                  "id": "demo:custom_atlas",
                  "title": "Custom Atlas",
                  "defaultWorld": "main",
                  "tilesets": [
                    {
                      "firstGid": 1,
                      "name": "biome_hd",
                      "image": "assets/biome_hd.png",
                      "tileWidth": 32,
                      "tileHeight": 24,
                      "margin": 2,
                      "spacing": 1
                    }
                  ],
                  "worlds": [
                    { "id": "main", "width": 2, "height": 2, "tileSize": 20, "tilesFile": "worlds/main/tiles.bin" }
                  ]
                }
                """.trimIndent().toByteArray(Charsets.UTF_8),
            )

            // Also package as ZIP to confirm embedded private PNG preview works after staging cleanup.
            val mapZip = temp.resolve("custom_atlas_zip.map")
            ZipOutputStream(Files.newOutputStream(mapZip)).use { out ->
                for (rel in listOf("map.json", "assets/biome_hd.png", "worlds/main/tiles.bin")) {
                    out.putNextEntry(ZipEntry(rel))
                    out.write(Files.readAllBytes(mapDir.resolve(rel)))
                    out.closeEntry()
                }
            }
            val loadedMap = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(mapZip)).value
                .defaultSubWorld.map

            val fileSampler: (RealBiomeMapPreviewSynthesizer.TilesetPaletteKey) -> RealBiomeMapPreviewSynthesizer.CachedTilesetColors? = { key ->
                sampleBufferedImage(key, ImageIO.read(key.imagePath.toFile()))
            }
            val embeddedSampler: (RealBiomeMapPreviewSynthesizer.TilesetPaletteKey, ByteArray) -> RealBiomeMapPreviewSynthesizer.CachedTilesetColors? = { key, bytes ->
                sampleBufferedImage(key, ImageIO.read(ByteArrayInputStream(bytes)))
            }

            val basePreview = RealBiomeMapPreviewSynthesizer.synthesizeRgbaBuffer(
                map = loadedMap,
                maxEdgePx = 64,
                theme = UiTheme.DEFAULT,
                visuals = null,
                originalDirectory = null,
                tilesetSampler = fileSampler,
                embeddedTilesetSampler = embeddedSampler,
            )
            assertTrue(basePreview.usedTilesetSampling)
            assertEquals(64, basePreview.width)
            assertEquals(64, basePreview.height)
            // Top-left quadrant -> tile 1 (red 0xE02020), top-right -> tile 2 (green 0x20D020),
            // bottom-left -> tile 3 (blue 0x2040E0), bottom-right -> tile 4 (yellow 0xE0C020).
            val tl = basePreview.pixels[8 * 64 + 8] ushr 8
            val tr = basePreview.pixels[8 * 64 + 56] ushr 8
            val bl = basePreview.pixels[56 * 64 + 8] ushr 8
            val br = basePreview.pixels[56 * 64 + 56] ushr 8
            assertEquals(0xE02020, tl)
            assertEquals(0x20D020, tr)
            assertEquals(0x2040E0, bl)
            assertEquals(0xE0C020, br)

            // Override reforge:tileset/biome_hd via a resource pack with non-original 4x1 (192x48) dimensions!
            val overrideColors = intArrayOf(0x10B0E0, 0xD020D0, 0xF08010, 0x40F090)
            val overridePngPath = temp.resolve("pack/biome_override_4x1.png")
            Files.createDirectories(overridePngPath.parent)
            Files.write(
                overridePngPath,
                buildGridPngBytes(cols = 4, rows = 1, tileW = 48, tileH = 48, margin = 0, spacing = 0, colors = overrideColors),
            )
            val tilesetId = ResourceId.parse("reforge:tileset/biome_hd")
            val baseMeta = BuiltInResourcePacks.forSource(VisualAssetSource.PLACEHOLDER)
            val packMeta = ResourcePackMetadata.read(
                """{"formatVersion":1,"requiresResourceFormat":1,"id":"owned:hd-tiles","name":"HD Tiles","description":"Test","icon":"reforge:tileset/biome_hd"}""".toByteArray(Charsets.UTF_8),
                "pack.json",
            )
            val baseImg = PreparedResourceImage(
                path = mapDir.resolve("assets/biome_hd.png"),
                declaration = ResourceImageDeclaration("biome_hd.png", frameWidth = 69, frameHeight = 53, totalFrames = 1),
                pixelWidth = 69,
                pixelHeight = 53,
            )
            val overrideImg = PreparedResourceImage(
                path = overridePngPath,
                declaration = ResourceImageDeclaration("biome_override_4x1.png", frameWidth = 48, frameHeight = 48, totalFrames = 4),
                pixelWidth = 192,
                pixelHeight = 48,
            )
            // ResourceImageComposer MUST allow custom non-matching dimensions on reforge:tileset/* overrides.
            val composed = ResourceImageComposer.compose(
                base = ResourceImageLayer(baseMeta, mapOf(tilesetId to baseImg)),
                highToLow = listOf(ResourceImageLayer(packMeta, mapOf(tilesetId to overrideImg))),
            )
            val baseVisuals = PreparedVisualAssets(
                selection = VisualAssetSelection(VisualAssetSource.PLACEHOLDER),
                profileId = "test",
                identity = "stable-base-id",
                units = emptyMap(),
                terrain = emptyMap(),
            )
            val overriddenVisuals = baseVisuals.withResourceImages(composed)

            val sigBefore = RealBiomeMapPreviewSynthesizer.visualContextSignature(baseVisuals, null)
            val sigAfter = RealBiomeMapPreviewSynthesizer.visualContextSignature(overriddenVisuals, null)
            assertNotEquals(sigBefore, sigAfter, "Resource pack tileset override must invalidate visualContextSignature")

            val overridePreview = RealBiomeMapPreviewSynthesizer.synthesizeRgbaBuffer(
                map = loadedMap,
                maxEdgePx = 64,
                theme = UiTheme.DEFAULT,
                visuals = overriddenVisuals,
                originalDirectory = null,
                tilesetSampler = fileSampler,
                embeddedTilesetSampler = embeddedSampler,
            )
            assertTrue(overridePreview.usedTilesetSampling)
            assertNotEquals(tl, overridePreview.pixels[8 * 64 + 8] ushr 8, "Overridden tileset must change rendered preview pixels")
            assertEquals(0x10B0E0, overridePreview.pixels[8 * 64 + 8] ushr 8)
            assertEquals(0xD020D0, overridePreview.pixels[8 * 64 + 56] ushr 8)
            assertEquals(0xF08010, overridePreview.pixels[56 * 64 + 8] ushr 8)
            assertEquals(0x40F090, overridePreview.pixels[56 * 64 + 56] ushr 8)
        } finally {
            RealBiomeMapPreviewSynthesizer.clearCache()
            temp.toFile().deleteRecursively()
        }
    }
}
