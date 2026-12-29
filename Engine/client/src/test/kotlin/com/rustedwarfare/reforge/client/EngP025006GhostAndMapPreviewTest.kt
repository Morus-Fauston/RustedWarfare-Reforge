package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.utils.Array
import com.rustedwarfare.reforge.core.content.BuildingFootprint
import com.rustedwarfare.reforge.core.content.BuildingProfile
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.NuclearSiloKind
import com.rustedwarfare.reforge.core.content.TurretMount
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.InitResult
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

class EngP025006GhostAndMapPreviewTest {

    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setUp() {
        RealBiomeMapPreviewSynthesizer.clearCache()
        RealBiomeMapPreviewSynthesizer.resetMetricsForTest()
        OutGameMapCatalog.configureDirectories(null, null)
    }

    @AfterEach
    fun tearDown() {
        RealBiomeMapPreviewSynthesizer.clearCache()
        RealBiomeMapPreviewSynthesizer.resetMetricsForTest()
        OutGameMapCatalog.configureDirectories(null, null)
    }

    @Test
    fun `building ghost projects complete layers with true drawSize aspect ratio and distinct three-state tints`() {
        val projection = MapProjection(
            1000.0,
            1000.0,
            MapArea(0.0, 0.0, 1000.0, 1000.0),
            fillViewport = false,
        )
        val dummyPath = Path.of("dummy.png")

        // 1. Non-square Land Factory (50x74 back + 50x74 body): must preserve 50:74 aspect ratio, NEVER 60x60 square
        val factoryAppearance = UnitAppearance(
            displayRadius = 30.0,
            imagePath = dummyPath,
            imageScale = 1.0,
            totalFrames = 1,
            backImagePath = dummyPath,
        )
        val factoryLayers = BuildingGhostProjection.projectLayers(
            definition = factoryAppearance,
            worldPos = Position(200.0, 300.0),
            projection = projection,
        ) { slot, _ ->
            when (slot) {
                UnitImageSlot.BACK -> 50 to 74
                UnitImageSlot.BODY -> 50 to 74
                else -> null
            }
        }
        assertEquals(
            listOf(BuildingGhostProjection.GhostLayerKind.BACK, BuildingGhostProjection.GhostLayerKind.BODY),
            factoryLayers.map { it.kind },
            "Factory ghost must project BACK plate before BODY",
        )
        val bodyLayer = factoryLayers[1]
        assertEquals(50f * projection.scale.toFloat(), bodyLayer.drawWidth, 0.05f)
        assertEquals(74f * projection.scale.toFloat(), bodyLayer.drawHeight, 0.05f)
        assertTrue(bodyLayer.drawHeight > bodyLayer.drawWidth * 1.4f, "50x74 factory ghost must not be squashed to square")

        // 2. Turret with named weapon offset: must include BODY + TURRET at exact mount offset
        val turretAppearance = UnitAppearance(
            displayRadius = 16.0,
            imagePath = dummyPath,
            imageScale = 1.0,
            totalFrames = 1,
            turretImagePath = dummyPath,
            turretMount = TurretMount(localX = 0.0, localY = 6.0),
            weaponImages = mapOf(
                "1" to WeaponAppearance(
                    imagePath = dummyPath,
                    imageScale = 1.0,
                    mountX = 0.0,
                    mountY = 6.0,
                ),
            ),
        )
        val turretLayers = BuildingGhostProjection.projectLayers(
            definition = turretAppearance,
            worldPos = Position(400.0, 400.0),
            projection = projection,
        ) { slot, weaponName ->
            when {
                slot == UnitImageSlot.BODY -> 32 to 32
                slot == UnitImageSlot.TURRET && weaponName == "1" -> 18 to 36
                else -> null
            }
        }
        assertEquals(
            listOf(BuildingGhostProjection.GhostLayerKind.BODY, BuildingGhostProjection.GhostLayerKind.TURRET),
            turretLayers.map { it.kind },
            "Turret ghost must project BODY and TURRET layers",
        )
        assertEquals(projection.y(394.0), turretLayers[1].centerY, 0.05f, "Turret mountY=+6 must shift upward (-Y in world)")
        assertEquals(18f * projection.scale.toFloat(), turretLayers[1].drawWidth, 0.05f)
        assertEquals(36f * projection.scale.toFloat(), turretLayers[1].drawHeight, 0.05f)

        // 3. Nuclear silo with closed ARM1/ARM2 doors
        val siloAppearance = UnitAppearance(
            displayRadius = 24.0,
            imagePath = dummyPath,
            imageScale = 1.0,
            totalFrames = 1,
            arm1ImagePath = dummyPath,
            arm2ImagePath = dummyPath,
            nuclearSiloKind = NuclearSiloKind.LAUNCHER,
        )
        val siloLayers = BuildingGhostProjection.projectLayers(
            definition = siloAppearance,
            worldPos = Position(500.0, 500.0),
            projection = projection,
        ) { _, _ -> 40 to 40 }
        assertEquals(
            listOf(
                BuildingGhostProjection.GhostLayerKind.BODY,
                BuildingGhostProjection.GhostLayerKind.ARM,
                BuildingGhostProjection.GhostLayerKind.ARM,
            ),
            siloLayers.map { it.kind },
            "Nuclear silo ghost must project BODY + closed ARM1/ARM2 doors",
        )

        // 4. Three-state visual tint contracts
        assertEquals(0.42f, BuildingGhostProjection.BLUEPRINT_UNSELECTED_TINT.a, 0.02f)
        assertEquals(0.58f, BuildingGhostProjection.BLUEPRINT_SELECTED_TINT.a, 0.02f)
        val clearTint = BuildingGhostProjection.tintForPlacementState(PlacementState.CLEAR)
        val blockedTint = BuildingGhostProjection.tintForPlacementState(PlacementState.BLOCKED)
        val fogTint = BuildingGhostProjection.tintForPlacementState(PlacementState.UNEXPLORED)
        assertTrue(clearTint.g > clearTint.r && clearTint.g > clearTint.b, "CLEAR preview tint must lean light green")
        assertTrue(blockedTint.r > blockedTint.g && blockedTint.r > blockedTint.b, "BLOCKED preview tint must lean light red")
        assertTrue(fogTint.r > fogTint.b && fogTint.g > fogTint.b, "UNEXPLORED preview tint must lean light yellow")
    }

    @Test
    fun `blueprint wireframe footprintRect hugs exact building footprint instead of square displayRadius`() {
        val packDir = listOf(
            Path.of("../SimulationTest/public/inputs/phase-seven-sandbox/json/package"),
            Path.of("SimulationTest/public/inputs/phase-seven-sandbox/json/package"),
            Path.of("../../SimulationTest/public/inputs/phase-seven-sandbox/json/package"),
        ).map { it.toAbsolutePath().normalize() }.first { Files.isRegularFile(it.resolve("pack.json")) }
        val loadedPack = ContentLoader.loadContentPack(packDir) as ContentResult.Success
        val defs = loadedPack.value.units
        val map = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, originalDirectory = null, userMapsDirectory = null)
            .single { it.slug == "ring_atoll" }
        val built = TmxSkirmishScenarioBuilder.build(
            requireNotNull(map.tmxPath),
            defs,
            null,
            "Test",
        )
        val session = SandboxSession(built.scenario)
        val obs: PlayerObservation = try {
            session.observation
        } finally {
            session.close()
        }
        val projection = MapProjection(
            (obs.mapWidthTiles * obs.tileWidth).toDouble(),
            (obs.mapHeightTiles * obs.tileHeight).toDouble(),
            MapArea(0.0, 0.0, 1000.0, 1000.0),
            fillViewport = false,
        )
        val scale = projection.scale.toFloat()

        // seaFactory has footprint -1,-1,1,2 -> 3x4 tiles (60x80 world units, non-square!)
        val seaRect = BuildingGhostProjection.footprintRect(
            observation = obs,
            definitions = defs,
            typeId = "seaFactory",
            worldPos = Position(210.0, 210.0),
            projection = projection,
            fallbackRadius = defs.getValue("seaFactory").displayRadius,
        )
        assertEquals(60f * scale, seaRect.width, 0.1f, "seaFactory footprint width must be 3 tiles (60 world)")
        assertEquals(80f * scale, seaRect.height, 0.1f, "seaFactory footprint height must be 4 tiles (80 world)")

        // extractorT1 has footprint 0,0,0,0 -> 1x1 tile (20x20 world units) even though displayRadius=20 (40x40)
        val extRect = BuildingGhostProjection.footprintRect(
            observation = obs,
            definitions = defs,
            typeId = "extractorT1",
            worldPos = Position(210.0, 210.0),
            projection = projection,
            fallbackRadius = defs.getValue("extractorT1").displayRadius,
        )
        assertEquals(20f * scale, extRect.width, 0.1f, "extractorT1 footprint width must be 1 tile (20 world)")
        assertEquals(20f * scale, extRect.height, 0.1f, "extractorT1 footprint height must be 1 tile (20 world)")

        // landFactory has footprint -1,-1,1,1 -> 3x3 tiles (60x60 world units)
        val landRect = BuildingGhostProjection.footprintRect(
            observation = obs,
            definitions = defs,
            typeId = "landFactory",
            worldPos = Position(210.0, 210.0),
            projection = projection,
            fallbackRadius = defs.getValue("landFactory").displayRadius,
        )
        assertEquals(60f * scale, landRect.width, 0.1f)
        assertEquals(60f * scale, landRect.height, 0.1f)
    }

    @Test
    fun `RealBiomeMapPreviewSynthesizer caches shared tilesets, highlights gold ore, ignores _map_png, and switches visual context`() {
        val entries = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, originalDirectory = null, userMapsDirectory = null)
        assertTrue(entries.size >= 2)

        // Deterministic pure-Kotlin tileset sampler so headless :client:test (no JNI desktop natives) verifies
        // real tileset lookup, shared CPU cache hits, golden ore compositing, and context invalidation.
        val deterministicSampler: (RealBiomeMapPreviewSynthesizer.TilesetPaletteKey) -> RealBiomeMapPreviewSynthesizer.CachedTilesetColors = { key ->
            val h = key.imagePath.fileName.toString().hashCode()
            val colors = Array(256) { idx ->
                TileAverageColor(
                    r = (48 + ((h + idx * 17) and 0x7F)).coerceIn(0, 255),
                    g = (72 + ((h * 3 + idx * 29) and 0x7F)).coerceIn(0, 255),
                    b = (64 + ((h * 5 + idx * 13) and 0x7F)).coerceIn(0, 255),
                    alphaRatio = 1f,
                )
            }
            RealBiomeMapPreviewSynthesizer.CachedTilesetColors(availCols = 16, availRows = 16, tileColors = colors)
        }

        val first = RealBiomeMapPreviewSynthesizer.synthesizeRgbaBuffer(
            map = entries[0].mapDefinition,
            maxEdgePx = 256,
            theme = UiTheme.DEFAULT,
            visuals = null,
            originalDirectory = null,
            tilesetSampler = deterministicSampler,
        )
        assertTrue(first.usedTilesetSampling, "Packaged skirmish map with tilesets must sample real tileset colors")
        assertTrue(first.pixels.toSet().size >= 3, "Self-rendered biome preview must contain multiple distinct terrain/ore colors")
        val decodesAfterFirst = RealBiomeMapPreviewSynthesizer.decodeCountForTest
        assertTrue(decodesAfterFirst > 0, "First synthesis must decode tileset(s)")

        // Second synthesis of the same map MUST hit the CPU cache with ZERO additional PNG decodes
        val repeat = RealBiomeMapPreviewSynthesizer.synthesizeRgbaBuffer(
            map = entries[0].mapDefinition,
            maxEdgePx = 256,
            theme = UiTheme.DEFAULT,
            visuals = null,
            originalDirectory = null,
            tilesetSampler = deterministicSampler,
        )
        assertEquals(decodesAfterFirst, RealBiomeMapPreviewSynthesizer.decodeCountForTest, "Repeat render must not re-decode cached tilesets")
        assertTrue(RealBiomeMapPreviewSynthesizer.cacheHitCountForTest > 0, "Repeat render must hit shared CPU tileset cache")
        assertEquals(first.pixels.contentHashCode(), repeat.pixels.contentHashCode(), "Cached synthesis must be bit-identical")

        // Verify golden ore marker is painted if the map has resource pools
        val hasOre = (0 until entries[0].mapDefinition.heightTiles).any { r ->
            (0 until entries[0].mapDefinition.widthTiles).any { c -> entries[0].mapDefinition.isResourcePool(c, r) }
        }
        if (hasOre) {
            assertTrue(first.pixels.any { it == 0xF4C842FF.toInt() }, "Synthesized preview must render high-readability gold ore pools")
        }

        // Verify a sibling `*_map.png` thumbnail path on MapPickerEntry never leaks into synthesized terrain pixels
        val fakeThumb = tempDir.resolve("fake_map.png")
        val bi = java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until 64) for (x in 0 until 64) bi.setRGB(x, y, 0xFFFF00FF.toInt())
        javax.imageio.ImageIO.write(bi, "png", fakeThumb.toFile())
        val entryWithFakeThumb = entries[0].copy(thumbnailPath = fakeThumb)
        assertEquals(fakeThumb, entryWithFakeThumb.thumbnailPath, "Catalog metadata compatibility must remain intact")
        val synthWithThumb = RealBiomeMapPreviewSynthesizer.synthesizeRgbaBuffer(
            map = entryWithFakeThumb.mapDefinition,
            maxEdgePx = 128,
            theme = UiTheme.DEFAULT,
            tilesetSampler = deterministicSampler,
        )
        assertFalse(synthWithThumb.pixels.any { it == 0xFF00FFFF.toInt() }, "Synthesized preview must NEVER read official *_map.png thumbnails")

        // Verify visualContextSignature changes when originalDirectory switches
        val sigNull = RealBiomeMapPreviewSynthesizer.visualContextSignature(null, null)
        val sigDirA = RealBiomeMapPreviewSynthesizer.visualContextSignature(null, tempDir.resolve("origA"))
        val sigDirB = RealBiomeMapPreviewSynthesizer.visualContextSignature(null, tempDir.resolve("origB"))
        assertNotEquals(sigNull, sigDirA)
        assertNotEquals(sigDirA, sigDirB)

        // Verify fallback to tactical blueprint when a map has no tilesets
        val emptyTilesetMap = MapDefinition(
            widthTiles = 20,
            heightTiles = 10,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(200),
            blocking = com.rustedwarfare.reforge.core.content.BlockingGrid(20, 10, BooleanArray(200)),
        )
        val fallbackBuf = RealBiomeMapPreviewSynthesizer.synthesizeRgbaBuffer(emptyTilesetMap, 200, UiTheme.DEFAULT)
        assertFalse(fallbackBuf.usedTilesetSampling, "Map without tilesets must fall back cleanly to tactical blueprint")
        assertEquals(200, fallbackBuf.width)
        assertEquals(100, fallbackBuf.height)
    }

    @Test
    fun `MapPreviewFitRect preserves aspect ratio and aligns spawn points on wide and square maps`() {
        // Wide 2:1 map (like Shore to Shore 200x100) inside 256x256 square picker card
        val wideMap = MapDefinition(
            widthTiles = 200,
            heightTiles = 100,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(200 * 100),
            blocking = com.rustedwarfare.reforge.core.content.BlockingGrid(200, 100, BooleanArray(200 * 100)),
        )
        val cardFit = MapPreviewFitRect.forMap(10f, 20f, 256f, 256f, wideMap)
        assertEquals(256f, cardFit.width, 0.5f)
        assertEquals(128f, cardFit.height, 0.5f)
        assertEquals(10f, cardFit.x, 0.5f)
        assertEquals(20f + 64f, cardFit.y, 0.5f)
        // Top-left spawn (0.1, 0.2) -> screen Y = fit.y + 0.8 * fit.height (never above fitRect!)
        assertEquals(10f + 25.6f, cardFit.spawnCenterX(0.1f), 0.1f)
        assertEquals(84f + 0.8f * 128f, cardFit.spawnCenterY(0.2f), 0.1f)

        // Square map (100x100 like Two cold sides) inside 400x300 lobby preview well
        val squareMap = MapDefinition(
            widthTiles = 100,
            heightTiles = 100,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(100 * 100),
            blocking = com.rustedwarfare.reforge.core.content.BlockingGrid(100, 100, BooleanArray(100 * 100)),
        )
        val lobbyFit = MapPreviewFitRect.forMap(0f, 0f, 400f, 300f, squareMap)
        assertEquals(300f, lobbyFit.width, 0.5f)
        assertEquals(300f, lobbyFit.height, 0.5f)
        assertEquals(50f, lobbyFit.x, 0.5f)
        assertEquals(0f, lobbyFit.y, 0.5f)

        // Verify TacticalBattlefieldPreviewActor places spawn pins strictly inside fitRect on wide maps
        val dummyFont = BitmapFont(BitmapFont.BitmapFontData(), Array.with(TextureRegion()), true)
        val wideEntry = MapPickerEntry(
            id = "test:wide",
            slug = "wide",
            titleKeyOrRaw = "Wide Sea",
            isTranslationKey = false,
            tmxPath = null,
            mapDefinition = wideMap,
            spawnPointsNormalized = listOf(0.15f to 0.25f, 0.85f to 0.75f),
            explicitMaxPlayers = 2,
        )
        val actor = TacticalBattlefieldPreviewActor(
            skin = Skin(),
            themeProvider = UiThemeProvider { UiTheme.DEFAULT },
            fontsProvider = { null },
            fallbackFontProvider = { dummyFont },
            mapEntryProvider = { wideEntry },
            seatsProvider = { emptyList() },
            maxSpawnsProvider = { 2 },
        )
        actor.setBounds(0f, 0f, 360f, 360f)
        val fit = actor.computeFitRect()
        assertEquals(360f, fit.width, 0.5f)
        assertEquals(180f, fit.height, 0.5f)
        assertEquals(90f, fit.y, 0.5f)
        val pins = actor.computeSpawnPinRects()
        assertEquals(2, pins.size)
        for (pin in pins) {
            val centerX = pin.localX + pin.size * 0.5f
            val centerY = pin.localY + pin.size * 0.5f
            assertTrue(centerX in fit.x..(fit.x + fit.width), "Pin centerX $centerX must stay inside fitRect X")
            assertTrue(centerY in fit.y..(fit.y + fit.height), "Pin centerY $centerY must stay inside fitRect Y")
        }
        actor.close()
    }
}
