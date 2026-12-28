package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.core.content.*
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MapPackageCatalogAndZeroDrawIoTest {

    private fun writeSolidPng(path: Path, width: Int, height: Int, rgb: Int): Path {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val argb = (0xFF shl 24) or (rgb and 0xFFFFFF)
        for (y in 0 until height) for (x in 0 until width) img.setRGB(x, y, argb)
        Files.createDirectories(path.parent)
        ImageIO.write(img, "png", path.toFile())
        return path
    }

    @Test
    fun catalogDiscoversTmxMapZipAndMapDirWithEmbeddedPreviewAndLaunchesSkirmish() {
        val temp = Files.createTempDirectory("reforge-map-catalog-")
        OutGameMapCatalog.invalidateCache()
        try {
            val userMaps = Files.createDirectories(temp.resolve("user_maps"))
            val builtIn = TilesetAtlasResolver.builtInSkirmishMaps().first()
            val fallbackRoots = listOf(TilesetAtlasResolver.placeholderTilesetDir())

            // 1. Classic .tmx in userMaps
            Files.copy(builtIn.path, userMaps.resolve("classic_river.tmx"))

            // 2. Transpiled .map ZIP WITH embedded preview.png
            val previewPng = writeSolidPng(temp.resolve("preview.png"), 128, 96, 0x2288CC)
            val mapZip = userMaps.resolve("packaged_with_preview.map")
            MapPackageTranspiler.transpile(
                sourcePath = builtIn.path,
                outputPath = mapZip,
                format = MapPackageOutputFormat.ZIP,
                options = MapTranspileOptions(
                    packageId = "owned:with_preview",
                    title = "River Package Preview",
                    tilesetFallbackRoots = fallbackRoots,
                    previewPngPath = previewPng,
                ),
            )

            // 3. Transpiled .map/ development directory WITHOUT preview.png (synthesizes real biome preview)
            val mapDir = userMaps.resolve("dev_folder.map")
            MapPackageTranspiler.transpile(
                sourcePath = builtIn.path,
                outputPath = mapDir,
                format = MapPackageOutputFormat.DIRECTORY,
                options = MapTranspileOptions(
                    packageId = "owned:dev_folder",
                    title = "Dev Folder Map",
                    tilesetFallbackRoots = fallbackRoots,
                ),
            )

            val entries = OutGameMapCatalog.entries(
                filter = MapPickerFilter.SKIRMISH,
                originalDirectory = null,
                userMapsDirectory = userMaps,
            )
            val userEntries = entries.filter { !it.id.startsWith("official:") }
            val officialEntries = entries.filter { it.id.startsWith("official:") }
            assertEquals(3, userEntries.size, "Expected .tmx, .map ZIP, and .map/ directory: $userEntries")
            assertEquals(2, officialEntries.size, "Expected both official sample .map levels to remain visible alongside user maps: $officialEntries")

            assertTrue(officialEntries.all { it.selectable && it.hazards.isEmpty() })
            val zipEntry = entries.single { it.packageId == "owned:with_preview" }
            val dirEntry = entries.single { it.packageId == "owned:dev_folder" }
            val tmxEntry = entries.single { it.tmxPath?.fileName?.toString() == "classic_river.tmx" }

            assertEquals("River Package Preview", zipEntry.localizedTitle())
            assertEquals("Dev Folder Map", dirEntry.localizedTitle())
            assertNotNull(zipEntry.loadEmbeddedPreviewBytes(), "ZIP .map with preview.png must expose embedded preview bytes")
            assertNull(dirEntry.loadEmbeddedPreviewBytes(), ".map without preview.png must fall back to real biome synthesis")
            assertTrue(zipEntry.spawnPointsNormalized.size >= 2)
            assertTrue(dirEntry.spawnPointsNormalized.size >= 2)
            assertTrue(tmxEntry.spawnPointsNormalized.size >= 2)

            // Verify zero disk lookups/parses after catalog entries are bound (simulating MapPickerScreen.draw() frame)
            val io = PickerIo.current
            val lookupsBefore = io.lookups
            val parsesBefore = io.parses
            repeat(5) {
                assertEquals("River Package Preview", zipEntry.localizedTitle())
                assertEquals("Dev Folder Map", dirEntry.localizedTitle())
                assertTrue(zipEntry.selectable && dirEntry.selectable)
                assertTrue(zipEntry.spawnPointsNormalized.isNotEmpty())
                assertTrue(dirEntry.spawnPointsNormalized.isNotEmpty())
            }
            assertEquals(lookupsBefore, io.lookups, "Render-frame metadata reads must perform 0 disk lookups")
            assertEquals(parsesBefore, io.parses, "Render-frame metadata reads must perform 0 synchronous parses")

            // Verify SkirmishMapSelectionState & TmxSkirmishScenarioBuilder launch cleanly from both .map ZIP and .map/ dir
            val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
            val selState = SkirmishMapSelectionState()
            assertTrue(selState.select(mapZip, null))
            assertTrue(selState.select(mapDir, null))
            val zipScenario = TmxSkirmishScenarioBuilder.build(mapZip, pack.units)
            val dirScenario = TmxSkirmishScenarioBuilder.build(mapDir, pack.units)
            assertTrue(zipScenario.scenario.units.size >= 4)
            assertTrue(dirScenario.scenario.units.size >= 4)
            assertEquals(zipScenario.scenario.map.widthTiles, dirScenario.scenario.map.widthTiles)

            // Adding a preview.png into an existing .map/ development directory must invalidate OutGameMapCatalog cache!
            writeSolidPng(mapDir.resolve("preview.png"), 64, 64, 0x33AA66)
            val refreshed = OutGameMapCatalog.entries(
                filter = MapPickerFilter.SKIRMISH,
                originalDirectory = null,
                userMapsDirectory = userMaps,
            )
            val refreshedDirEntry = refreshed.single { it.packageId == "owned:dev_folder" }
            assertNotNull(refreshedDirEntry.loadEmbeddedPreviewBytes(), "Adding preview.png to .map/ dir must invalidate catalog cache")
        } finally {
            OutGameMapCatalog.invalidateCache()
            temp.toFile().deleteRecursively()
        }
    }
}
