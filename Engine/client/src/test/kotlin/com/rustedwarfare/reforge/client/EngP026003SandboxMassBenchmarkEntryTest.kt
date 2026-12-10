package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.sim.MassNavBeachLandingBenchmark
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Client-side verification for `ENG-P026-003`:
 * 1. Self-owned `maps/benchmarks/beach_landing_mirror.tmx` loads cleanly with zero external/original tilesets
 *    and matches [MassNavBeachLandingBenchmark.buildMirrorMap] dimensions & water/land/cliff topology;
 * 2. [OutGameMapCatalog.entries] exposes Bench-A and Bench-B under [MapPickerFilter.FREE_SANDBOX] for
 *    one-click launch in「测试与沙盒」while keeping [MapPickerFilter.SKIRMISH] clean;
 * 3. [SandboxLoader.requestCatalogScenario] + [SandboxSession] auto-drives Bench-A 500-unit orders cleanly.
 */
class EngP026003SandboxMassBenchmarkEntryTest {

    @Test
    fun ownedBeachLandingMirrorTmxMatchesTopologicalMirrorAndZeroOriginalAssets() {
        val tmxStream = assertNotNull(
            javaClass.getResourceAsStream("/maps/benchmarks/beach_landing_mirror.tmx"),
            "Missing packaged self-owned benchmark map /maps/benchmarks/beach_landing_mirror.tmx",
        )
        val tmpDir = Files.createTempDirectory("eng-p026-003-tmx-")
        try {
            val tmxPath = tmpDir.resolve("beach_landing_mirror.tmx")
            tmxStream.use { Files.write(tmxPath, it.readAllBytes()) }
            val rawXml = Files.readString(tmxPath)
            assertTrue("base_terrain.tsx" in rawXml, "Mirror TMX must reference self-owned placeholder base_terrain.tsx")
            assertTrue("rustedWarfare" !in rawXml && "Long Grass" !in rawXml, "Mirror TMX must contain zero original tileset references")

            val loadedRes = ContentLoader.loadMap(tmxPath, listOf(TilesetAtlasResolver.placeholderTilesetDir()))
            assertTrue(loadedRes is ContentResult.Success, "Mirror TMX failed to load: $loadedRes")
            val tmxMap = loadedRes.value
            val codeMap = MassNavBeachLandingBenchmark.buildMirrorMap()

            assertEquals(codeMap.widthTiles, tmxMap.widthTiles)
            assertEquals(codeMap.heightTiles, tmxMap.heightTiles)
            assertEquals(codeMap.tileWidth, tmxMap.tileWidth)
            assertEquals(codeMap.tileHeight, tmxMap.tileHeight)

            // Verify exact tile-by-tile land/water/cliff passability equivalence
            var waterDiff = 0
            var landDiff = 0
            var hoverDiff = 0
            for (r in 0 until codeMap.heightTiles) {
                for (c in 0 until codeMap.widthTiles) {
                    if (tmxMap.waterBlocking.isBlocked(c, r) != codeMap.waterBlocking.isBlocked(c, r)) waterDiff++
                    if (tmxMap.blocking.isBlocked(c, r) != codeMap.blocking.isBlocked(c, r)) landDiff++
                    if (tmxMap.hoverBlocking.isBlocked(c, r) != codeMap.hoverBlocking.isBlocked(c, r)) hoverDiff++
                }
            }
            assertEquals(0, waterDiff, "TMX waterBlocking must match buildMirrorMap()")
            assertEquals(0, landDiff, "TMX land blocking must match buildMirrorMap()")
            assertEquals(0, hoverDiff, "TMX hoverBlocking must match buildMirrorMap()")
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun freeSandboxCatalogExposesBenchAAndBenchBAndAutoDrivesOnLoad() {
        val skirmishEntries = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, originalDirectory = null, userMapsDirectory = null)
        assertTrue(skirmishEntries.none { it.catalogSceneId == MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A })
        assertTrue(skirmishEntries.none { it.catalogSceneId == MassNavBeachLandingBenchmark.SCENE_ID_BENCH_B })

        val freeEntries = OutGameMapCatalog.entries(MapPickerFilter.FREE_SANDBOX, originalDirectory = null, userMapsDirectory = null)
        val benchAEntry = freeEntries.firstOrNull { it.catalogSceneId == MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A }
        val benchBEntry = freeEntries.firstOrNull { it.catalogSceneId == MassNavBeachLandingBenchmark.SCENE_ID_BENCH_B }
        assertNotNull(benchAEntry, "FREE_SANDBOX map picker must expose Bench-A")
        assertNotNull(benchBEntry, "FREE_SANDBOX map picker must expose Bench-B")
        assertEquals(200, benchAEntry.mapDefinition.widthTiles)
        assertEquals(160, benchAEntry.mapDefinition.heightTiles)

        val catalogEntry = assertNotNull(ScenarioCatalog.byId(MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A))
        val coreRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
            .map { it.toAbsolutePath().normalize() }
            .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }
            .resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")

        SandboxLoader().use { loader ->
            loader.requestCatalogScenario(catalogEntry, coreRoot, contentPack = null)
            val deadline = System.nanoTime() + 30_000_000_000L
            var loaded: LoadedSandbox? = null
            while (System.nanoTime() < deadline && loaded == null) {
                loaded = loader.pollPrepared()?.getOrThrow()
                if (loaded == null) Thread.sleep(5)
            }
            val ready = assertNotNull(loaded, "Bench-A catalog load timed out")
            assertEquals(catalogEntry.id, ready.catalogEntry?.id)
            SandboxSession(ready.scenario, options = SandboxOptions(mode = SandboxMode.NO_FOG), catalogAutoDrive = ready.catalogEntry).use { session ->
                assertEquals(500, session.observation.units.size)
                assertTrue(session.observation.units.count { it.tasks.isNotEmpty() } >= 480, "Bench-A live sandbox must auto-issue fleet orders")
                repeat(5) { session.tick() }
                assertEquals(500, session.observation.units.count { it.alive })
            }
        }
    }

    @Test
    fun leavingFreeSandboxBenchmarkClearsCatalogAndPreservesSkirmishAndFreeSandboxSelection() {
        val coreRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
            .map { it.toAbsolutePath().normalize() }
            .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }
            .resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val benchAEntry = assertNotNull(
            OutGameMapCatalog.entries(MapPickerFilter.FREE_SANDBOX, originalDirectory = null, userMapsDirectory = null)
                .firstOrNull { it.catalogSceneId == MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A },
        )
        val screen = BootstrapScreen(
            initialRoot = coreRoot,
            development = false,
            initialContent = false,
            openSetup = true,
        )
        try {
            // Advisory-1 regression: syncing map directories must preserve Bench-A selection in freeSandboxLobbyState
            screen.freeSandboxLobbyState.selectMapEntry(benchAEntry)
            screen.syncOutGameMapCatalogDirectoriesForTest()
            assertEquals(
                benchAEntry.id,
                screen.freeSandboxLobbyState.selectedMap.id,
                "syncOutGameMapCatalogDirectories must preserve FREE_SANDBOX benchmark selection",
            )

            // Blocking-3 regression: launching Bench-A from Free Sandbox and then leaving must not hijack subsequent Skirmish
            screen.launchFromFreeSandboxForTest(screen.freeSandboxLobbyState.buildLaunchConfig())
            assertEquals(MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A, screen.currentSelectedCatalogIdForTest)

            screen.cancelOrLeaveMatchForTest()
            assertNull(
                screen.currentSelectedCatalogIdForTest,
                "Leaving a Free Sandbox catalog benchmark must clear skirmishMapState.selectedCatalog",
            )

            val skirmishConfig = screen.skirmishLobbyState.buildLaunchConfig()
            assertFalse(screen.prepareSkirmishLobbyLaunchOptionsForTest(skirmishConfig))
            assertNull(screen.currentSelectedCatalogIdForTest, "Subsequent skirmish launch must not be hijacked by Bench-A")
            assertNotNull(screen.currentSelectedSkirmishMapPathForTest, "Subsequent skirmish launch must bind its TMX map")
        } finally {
            screen.dispose()
        }
    }
}
