package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.*
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

@Tag("gl-visual")
class ActiveTerrainAtlasTest {
    private val sand = 0xDCA456FF.toInt()
    private val water = 0x2879C8FF
    private val bridge = 0x794020FF
    private val output = System.getenv("RWRE_TILE_OUTPUT")?.let { Path.of(it) }

    private fun capture(name: String, check: (Pixmap) -> Unit = {}) {
        val image = Pixmap.createFromFrameBuffer(0, 0, Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
        try {
            output?.let { PixmapIO.writePNG(FileHandle(it.resolve("$name.png").toFile()), image, 1, true) }
            check(image)
        } finally { image.dispose() }
    }

    private fun fixture(dir: Path): Pair<MapDefinition, PreparedVisualAssets> {
        val root = Files.createDirectories(dir.resolve("assets/tilesets/bitmaps"))
        fun sheet(path: Path, cols: Int, rows: Int, scale: Int, vararg colors: Pair<Int, Int>): PreparedResourceImage {
            val w = 3 + cols * 21
            val h = 3 + rows * 21
            val p = Pixmap(w * scale, h * scale, Pixmap.Format.RGBA8888)
            try {
                p.setColor(0xFF00FFFF.toInt())
                p.fill()
                for ((idx, color) in colors) {
                    val x = (2 + idx % cols * 21) * scale
                    val y = (2 + idx / cols * 21) * scale
                    p.setColor(color)
                    p.fillRectangle(x, y, 20 * scale, 20 * scale)
                    if (color == bridge) {
                        p.setColor(0xFF00FFFF.toInt())
                        p.fillRectangle(x, y, 10 * scale, 20 * scale)
                    }
                }
                val rgb = java.awt.image.BufferedImage(p.width, p.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
                for (y in 0 until p.height) for (x in 0 until p.width) rgb.setRGB(x, y, p.getPixel(x, y) ushr 8)
                javax.imageio.ImageIO.write(rgb, "png", path.toFile())
                return PreparedResourceImage(path, ResourceImageDeclaration(path.fileName.toString(), w, h, 1), p.width, p.height)
            } finally { p.dispose() }
        }
        sheet(root.resolve("sand.png"), 30, 20, 1, 0 to sand, 1 to bridge, 511 to 0xFF0000FF.toInt())
        sheet(root.resolve("shore.png"), 10, 5, 1, 12 to water, 13 to bridge)
        val hd = sheet(dir.resolve("override.png"), 10, 5, 3, 12 to water, 13 to bridge)
        val grid = IntArray(240 * 150) { if (it % 240 in 100..139) 512 else 1 }
        grid[0] = 512
        val path = dir.resolve("overlap.tmx")
        Files.writeString(path, """
            <map orientation="orthogonal" width="240" height="150" tilewidth="20" tileheight="20">
              <tileset firstgid="1" name="terrain" tilewidth="20" tileheight="20" columns="30" tilecount="600" margin="2" spacing="1">
                <image source="sand.png" trans="ff00ff"/>
              </tileset>
              <tileset firstgid="500" name="shore" tilewidth="20" tileheight="20" columns="10" tilecount="50" margin="2" spacing="1">
                <image source="shore.png" trans="ff00ff"/>
              </tileset>
              <tileset firstgid="70000" name="remote" tilewidth="20" tileheight="20" columns="30" tilecount="1" margin="2" spacing="1">
                <image source="sand.png" trans="ff00ff"/>
              </tileset>
              <layer name="Ground" width="240" height="150"><data encoding="csv">${grid.joinToString(",")}</data></layer>
            </map>
        """.trimIndent())
        val map = load(path, dir)
        assertEquals(root.resolve("sand.png"), map.tileSets.first().imagePath)
        val id = ResourceId.parse(VisualTileAtlas.from(map.tileSets[1]).normalizedResourceKey())
        val meta = BuiltInResourcePacks.forSource(VisualAssetSource.PLACEHOLDER)
        val images = mapOf(id to hd)
        val assets = PreparedVisualAssets(selection = VisualAssetSelection(VisualAssetSource.PLACEHOLDER),
            profileId = "coast", identity = "coast", units = emptyMap(), terrain = emptyMap())
            .withResourceImages(ResolvedResourceImages(listOf(ResourceImageLayer(meta, images)), images, mapOf(id to meta.id.value)))
        return map to assets
    }

    private fun load(path: Path, original: Path?): MapDefinition =
        when (val result = ContentLoader.loadMap(path, TmxSkirmishScenarioBuilder.tilesetFallbackRoots(original))) {
            is ContentResult.Success -> result.value
            is ContentResult.Failure -> error(result.error.describe())
        }

    private fun scene(map: MapDefinition) = Scenario(
        "coast", map, emptyMap(), listOf(Player("p1", PlayerControl.LOCAL, "blue"), Player("p2", PlayerControl.NONE, "red")),
        emptyList(), CoordinateModel("screen-plane", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
        TimeModel("fixed-sim-tick", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"), MovementContract(12.0, 12.0),
    )

    private fun battlefield(map: MapDefinition, assets: PreparedVisualAssets?, original: Path?,
                            inspect: (SandboxSession, BattlefieldAtlasStore, MapProjection, () -> Unit) -> Unit) {
        val scene = scene(map)
        val root = TmxSkirmishScenarioBuilder.tilesetFallbackRoots(original).firstOrNull()
        val resources = SandboxRenderResources.from(scene).resolveTileAtlases(assets, root)
        val store = BattlefieldAtlasStore()
        val projection = MapProjection(map.widthTiles * 20.0, map.heightTiles * 20.0, MapArea(0.0, 0.0, 1440.0, 900.0))
        val batch = SpriteBatch()
        fun add(gids: Set<Int>) = BattlefieldAtlasLoader.loadTilesOnly(resources, MenuGlHarness.core, gids, store, TextureRegion())
        val renderer = TerrainCacheRenderer(resources, projection, store, ::add)
        try {
            add(resources.groundTiles + TilesetAtlasResolver.collectActiveVisualGids(resources.visualLayers))
            SandboxSession(scene, options = SandboxOptions(deploymentEnabled = true, developerMode = true)).use { session ->
                inspect(session, store, projection) {
                    clear()
                    batch.begin()
                    renderer.drawTerrain(batch, session.frame)
                    batch.end()
                    assertEquals(GL20.GL_NO_ERROR, Gdx.gl.glGetError())
                }
            }
        } finally {
            batch.dispose()
            renderer.dispose()?.let { throw it }
            val pages = store.tiles.values.map { it.texture }.distinct()
            store.dispose()?.let { throw it }
            assertTrue(pages.all { it.textureObjectHandle == 0 })
        }
    }

    private fun clear() {
        Gdx.gl.glClearColor(0.06f, 0.08f, 0.1f, 1f)
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
    }

    @Test
    fun overlapAtFractionalZoomAndDynamicInsertion(@TempDir dir: Path) = MenuGlHarness.run {
        val (map, hd) = fixture(dir)
        for (pack in listOf(null, hd)) {
            val name = if (pack == null) "native" else "hd"
            val preview = RealBiomeMapPreviewSynthesizer.synthesizeRgbaBuffer(map, 240, UiTheme.DEFAULT, pack, dir)
            assertTrue(preview.usedTilesetSampling)
            assertEquals(water, preview.pixels.first())
            assertEquals(sand, preview.pixels[1])
            assertEquals(water, preview.pixels[120])
            preview(listOf(map), "$name-preview", pack, dir)
            battlefield(map, pack, dir) { session, store, projection, draw ->
                assertEquals(setOf(1, 512), store.tiles.keys)
                val first = assertNotNull(store.tileByGid[1])
                val coast = assertNotNull(store.tileByGid[512])
                assertSame(first.texture, coast.texture)
                assertEquals(2048, coast.texture.width)
                assertEquals(if (pack == null) 20 else 60, coast.regionWidth)
                assertEquals(Texture.TextureFilter.Nearest, first.texture.minFilter)
                assertEquals(TileAverageColor(40, 121, 200, 1f), store.tileAverageColors[512])
                for ((i, scale) in listOf(0.33333334f, 0.55f, 1.125f).withIndex()) {
                    projection.setCamera(Position(2400.37 + i * 0.24, 1500.21), scale.toDouble() / 0.3)
                    assertEquals(scale, projection.scale.toFloat(), 0.000001f)
                    draw()
                    capture("$name-coast-$i") { image ->
                        var bad = 0
                        for (y in 0 until image.height) for (x in 0 until image.width) {
                            val pixel = image.getPixel(x, y)
                            if (pixel != sand && pixel != water) bad++
                        }
                        assertEquals(0, bad, "Seam or foreign pixels at $scale")
                        assertEquals(water, image.getPixel(720, 450))
                        assertEquals(sand, image.getPixel(25, 450))
                    }
                }
                session.submitSandboxCommand("/tile set 120 75 ground=shore:13")
                session.tick()
                assertEquals(1L, session.observation.tileDeltaRevision)
                draw()
                assertSame(coast.texture, assertNotNull(store.tileByGid[513]).texture)
                assertEquals(0.5f, assertNotNull(store.tileAverageColors[513]).alphaRatio, 0.001f)
                capture("$name-dynamic") { image -> assertEquals(bridge, image.getPixel(736, 440)) }
            }
        }
    }

    private fun preview(maps: List<MapDefinition>, name: String, pack: PreparedVisualAssets?, original: Path?) {
        val batch = SpriteBatch()
        clear()
        try {
            for ((index, map) in maps.withIndex()) {
                val p = RealBiomeMapPreviewSynthesizer.renderPreviewPixmap(map, 1200, UiTheme.DEFAULT, pack, original)
                try {
                    val tex = Texture(p)
                    try {
                        val cols = if (maps.size == 1) 1 else 3
                        val w = 1440f / cols
                        val h = if (cols == 1) 900f else 450f
                        val scale = minOf((w - 8f) / p.width, (h - 8f) / p.height)
                        batch.begin()
                        batch.draw(tex, w * (index % cols) + (w - p.width * scale) / 2f,
                            900f - h * (index / cols) - (h + p.height * scale) / 2f, p.width * scale, p.height * scale)
                        batch.end()
                    } finally { tex.dispose() }
                } finally { p.dispose() }
            }
            capture(name)
        } finally { batch.dispose() }
    }

    @Test
    fun sparseGidsDoNotLeaveBehindAStaleDenseIndex(@TempDir dir: Path) = MenuGlHarness.run {
        val (map, _) = fixture(dir)
        battlefield(map, null, dir) { session, store, projection, draw ->
            projection.setCamera(Position(2400.0, 1500.0), 3.75)
            draw()
            for ((x, tile) in listOf(118 to "remote:0", 120 to "terrain:1")) {
                session.submitSandboxCommand("/tile set $x 75 ground=$tile")
                session.tick()
                draw()
            }
            assertTrue(70000 in store.tiles && 2 in store.tiles)
            assertSame(store.tiles[2], if (store.tileByGid.size > 2) store.tileByGid[2] else store.tiles[2])
            capture("sparse") { image ->
                assertEquals(bridge, image.getPixel(736, 440))
                assertEquals(sand, image.getPixel(684, 440))
            }
        }
    }

    @Test
    fun truncatedTileCountDoesNotCropTheSourceGrid(@TempDir dir: Path) = MenuGlHarness.run {
        val (map, pack) = fixture(dir)
        val partial = VisualTileAtlas.from(map.tileSets[1]).copy(tileCount = 2)
        val image = TilesetAtlasResolver.resolveAtlasImage(partial, pack, null)
        assertEquals(listOf(60, 60, 6, 3), listOf(image.pixelTileWidth, image.pixelTileHeight, image.margin, image.spacing))
    }

    @Test
    fun directSheetsMayOverlapWithoutAnOriginalRoot(@TempDir dir: Path) = MenuGlHarness.run {
        fixture(dir)
        for (png in listOf("sand.png", "shore.png")) {
            Files.copy(dir.resolve("assets/tilesets/bitmaps/$png"), dir.resolve(png))
        }
        val map = load(dir.resolve("overlap.tmx"), null)
        assertEquals(dir.resolve("sand.png"), map.tileSets.first().imagePath)
        assertEquals(512, map.groundGids.first())
    }

    @Test
    fun mapResolvedOriginalRetainsItsTier(@TempDir dir: Path) = MenuGlHarness.run {
        val (map, _) = fixture(dir)
        val sandSheet = VisualTileAtlas.from(map.tileSets.first())
        assertEquals(3, TilesetAtlasResolver.resolveAtlasImage(sandSheet, null, dir.resolve("assets/tilesets")).tier)
    }

    @Test
    fun pageGrowthCopiesCornersAndReleasesBothPages() = MenuGlHarness.run {
        val store = BattlefieldAtlasStore()
        val batch = SpriteBatch()
        val source = Pixmap(1024, 1024, Pixmap.Format.RGBA8888)
        try {
            source.setColor(water)
            source.fill()
            source.drawPixel(0, 0, sand)
            source.drawPixel(1023, 1023, bridge)
            repeat(2) { store.terrainPages.add(store, it + 1, source, 0, 0, 1024, 1024) }
            store.trackTiles(0)
            val textures = store.tiles.values.map { it.texture }
            assertNotSame(textures[0], textures[1])
            for (texture in textures) {
                batch.begin()
                batch.draw(TextureRegion(texture, 0, 0, 3, 3), 0f, 0f)
                batch.draw(TextureRegion(texture, 1023, 1023, 3, 3), 3f, 0f)
                batch.end()
                val sample = Pixmap.createFromFrameBuffer(0, 0, 6, 3)
                try {
                    for (y in 0..2) for (x in 0..5) {
                        val expected = when {
                            x < 2 && y > 0 -> sand
                            x > 3 && y < 2 -> bridge
                            else -> water
                        }
                        assertEquals(expected, sample.getPixel(x, y), "at $x,$y")
                    }
                } finally { sample.dispose() }
            }
            assertNull(store.releaseTiles())
            assertTrue(textures.all { it.textureObjectHandle == 0 })
            assertTrue(store.ownedTextures.isEmpty())
        } finally {
            source.dispose()
            batch.dispose()
            assertNull(store.dispose())
        }
    }

    @Test
    fun packagedPalettesAndLocalTransition() = MenuGlHarness.run {
        try {
            val maps = TilesetAtlasResolver.scenarioPackages.map { load(TilesetAtlasResolver.packagedMapsDir().resolve(it), null) }
            assertEquals(6, maps.size)
            for (map in maps) {
                val pixels = RealBiomeMapPreviewSynthesizer.synthesizeRgbaBuffer(map, 256, UiTheme.DEFAULT, null, null)
                assertTrue(pixels.usedTilesetSampling)
                assertTrue(pixels.pixels.toSet().size > 1)
            }
            preview(maps, "palettes", null, null)
            val demo = load(TilesetAtlasResolver.builtInSkirmishMaps().first().path, null)
            battlefield(demo, null, null) { _, _, projection, draw ->
                projection.setCamera(Position(480.4, 360.2), 1.9)
                draw()
                capture("bridge")
            }
            System.getenv("RWRE_TILE_MAP")?.let { path ->
                val original = Path.of(checkNotNull(System.getenv("RWRE_TILE_ORIGINAL")))
                val map = load(Path.of(path), original)
                preview(listOf(map), "original-preview", null, original)
                battlefield(map, null, original) { _, _, projection, draw ->
                    draw()
                    capture("original")
                    projection.setCamera(Position(map.widthTiles * 10.0, map.heightTiles * 10.0), 2.0)
                    draw()
                    capture("original-detail")
                }
            }
        } finally {
            RealBiomeMapPreviewSynthesizer.clearCache()
            TilesetAtlasResolver.clearExtractedCache()
        }
    }
}
