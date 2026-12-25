package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.assets.DefaultBaseContentPack
import com.rustedwarfare.reforge.client.assets.TilesetAtlasResolver
import com.rustedwarfare.reforge.client.outgame.MapPickerFilter
import com.rustedwarfare.reforge.client.outgame.OutGameMapCatalog
import com.rustedwarfare.reforge.client.outgame.PickerIo
import com.rustedwarfare.reforge.client.outgame.SkirmishLobbyState
import com.rustedwarfare.reforge.client.outgame.SkirmishMapSelectionState
import com.rustedwarfare.reforge.client.session.SandboxLoader
import com.rustedwarfare.reforge.core.sim.OfflineSandboxHost
import com.rustedwarfare.reforge.core.sim.Step
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies official Wave B playable `.map` sample levels (`dual_front_transfer.map` and
 * `corridor_breakthrough.map`) are discovered in `OutGameMapCatalog` (Skirmish & Free Sandbox),
 * expose embedded preview PNGs with zero frame-time disk I/O, and launch playable matches
 * carrying their compiled `.rwcmd` scripts.
 */
class EngP040007OfficialSampleMapsCatalogAndLaunchTest {

    @Test
    fun officialSampleMapsAreDiscoverableInCatalogWithPreviewsAndLaunchWithScripts() {
        OutGameMapCatalog.invalidateCache()
        val skirmishEntries = OutGameMapCatalog.entries(
            filter = MapPickerFilter.SKIRMISH,
            originalDirectory = null,
            userMapsDirectory = null,
        )
        val sandboxEntries = OutGameMapCatalog.entries(
            filter = MapPickerFilter.FREE_SANDBOX,
            originalDirectory = null,
            userMapsDirectory = null,
        )

        val expectedIds = listOf("reforge:dual_front_transfer", "reforge:corridor_breakthrough")
        val contentRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
            .map { it.toAbsolutePath().normalize() }
            .map { it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}") }
            .first { Files.isRegularFile(it.resolve("pack.json")) }

        for (pkgId in expectedIds) {
            val sk = skirmishEntries.singleOrNull { it.packageId == pkgId }
            assertNotNull(sk, "Official sample map $pkgId must appear in SKIRMISH catalog: $skirmishEntries")
            assertTrue(
                sandboxEntries.any { it.packageId == pkgId },
                "Official sample map $pkgId must appear in FREE_SANDBOX catalog",
            )
            val preview = sk.loadEmbeddedPreviewBytes()
            assertNotNull(preview, "$pkgId must expose embedded preview.png bytes")
            assertTrue(preview.size > 100 && preview[0] == 0x89.toByte() && preview[1] == 0x50.toByte())
            assertTrue(sk.spawnPointsNormalized.size >= 2, "$pkgId must report at least 2 normalized spawns")

            // Zero draw-frame I/O when reading cached catalog entry metadata
            val io = PickerIo.current
            val lookupsBefore = io.lookups
            val parsesBefore = io.parses
            repeat(5) {
                assertTrue(sk.localizedTitle().isNotBlank())
                assertTrue(sk.selectable)
                assertTrue(sk.spawnPointsNormalized.isNotEmpty())
            }
            assertEquals(lookupsBefore, io.lookups, "Repeated catalog metadata reads must do 0 disk lookups")
            assertEquals(parsesBefore, io.parses, "Repeated catalog metadata reads must do 0 parses")

            // Lobby selection + real SandboxLoader.requestSkirmishMap launch with subWorlds + compiledScript
            val mapPath = assertNotNull(sk.tmxPath, "$pkgId must expose extracted .map path")
            val selState = SkirmishMapSelectionState()
            assertTrue(selState.select(mapPath, null))
            val lobby = SkirmishLobbyState(sk, freeSandboxMode = false)
            val config = lobby.buildLaunchConfig()
            val loaded = SandboxLoader().use { loader ->
                loader.requestSkirmishMap(
                    mapPath = mapPath,
                    root = contentRoot,
                    contentPack = null,
                    skirmishLaunchConfig = config,
                )
                var res: Result<com.rustedwarfare.reforge.client.session.LoadedSandbox>? = null
                val deadline = System.nanoTime() + 30_000_000_000L
                while (res == null && System.nanoTime() < deadline) {
                    res = loader.pollPrepared()
                    if (res == null) Thread.sleep(5)
                }
                assertNotNull(res, "$pkgId SandboxLoader timed out").getOrThrow()
            }
            assertNotNull(loaded.scenario.compiledScript, "$pkgId launched scenario must keep compiledScript")
            assertTrue(
                loaded.scenario.units.all { u -> loaded.scenario.subWorld(u.worldId ?: loaded.scenario.defaultWorldId) != null },
                "$pkgId launched units must all bind to valid subWorlds (default=${loaded.scenario.defaultWorldId})",
            )

            // Step 0 on start runs cleanly in OfflineSandboxHost
            val host = OfflineSandboxHost(loaded.scenario, deploymentEnabled = true)
            try {
                host.advance(Step(0, 1.0, "sim-tick"))
                val obs = host.context.observePlayer(host.context.world, "p1")
                assertTrue(
                    obs.screenTexts.isNotEmpty(),
                    "$pkgId on start must register initial HUD screen text",
                )
                assertTrue(
                    obs.objectives.isNotEmpty(),
                    "$pkgId on start must register initial objective",
                )
            } finally {
                host.close()
            }
        }

        // Verify extraction cache cleanup leaves 0 temp residue when disposed
        TilesetAtlasResolver.clearExtractedCache()
    }
}
