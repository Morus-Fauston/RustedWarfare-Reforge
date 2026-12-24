package com.rustedwarfare.reforge.client.save

import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.assets.VisualAssetSelection
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.client.replay.forReplay
import com.rustedwarfare.reforge.client.session.SandboxConfiguration
import com.rustedwarfare.reforge.client.session.SandboxLoader
import com.rustedwarfare.reforge.client.session.SandboxOptions
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.client.session.saveCameraForActiveWorld
import com.rustedwarfare.reforge.client.session.switchActiveWorld
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.core.content.TilesBinCodec
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.MatchSaveRepository
import com.rustedwarfare.reforge.core.sim.checkpoint.SaveCompatibilityStatus
import com.rustedwarfare.reforge.core.sim.checkpoint.SaveMatchMode
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Client-layer `ENG-P039-006` tests:
 * 1. `MatchSaves` recognizes unpacked `<name>.map/` dev directories, persists `SavedView`
 *    (`activeWorldId`, per-world `worldCameras`, and cross-world `1..0` control groups), and
 *    restores multi-world `.map` saves cleanly via `readWorld`.
 * 2. `SandboxConfiguration.forReplay` resolves `map:<name>` replays from stripped `embeddedMapPackage`
 *    when the local `.map` is absent.
 */
class EngP039006ClientMultiWorldSaveAndReplayTest {
    @TempDir
    lateinit var tempDir: Path

    private fun repoRoot(): Path = sequenceOf(Paths.get(""), Paths.get(".."), Paths.get("../.."))
        .map { it.toAbsolutePath().normalize() }
        .first { Files.isDirectory(it.resolve("SimulationTest/public/inputs/p039-multiworld-and-zones")) }

    private fun unpackDualWorldDir(): Path {
        val srcZip = repoRoot().resolve("SimulationTest/public/inputs/p039-multiworld-and-zones/dual_world_strip_tp.map")
        val targetDir = tempDir.resolve("dual_world_strip_tp.map")
        Files.createDirectories(targetDir)
        ZipInputStream(Files.newInputStream(srcZip)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                val dest = targetDir.resolve(entry.name).normalize()
                Files.createDirectories(dest.parent)
                Files.write(dest, zis.readAllBytes())
            }
        }
        return targetDir
    }

    @Test
    fun matchSavesAcceptsMapDirectoryAndRestoresActiveWorldCamerasAndCrossWorldGroups() {
        val pack = builtInSavePack()
        val mapDir = unpackDualWorldDir()
        val pkg = (ContentLoader.loadMapPackage(mapDir) as ContentResult.Success).value

        val entry = MapPickerEntry(
            "map:dual_world_strip_tp.map",
            "dual_world_strip_tp",
            "Dual World Strip Transfer",
            false,
            mapDir,
            mapDefinition = pkg.defaultSubWorld.map,
            spawnPointsNormalized = emptyList(),
            explicitMaxPlayers = 2,
        )
        val launchConfig = SkirmishLobbyState(entry, true).buildLaunchConfig()

        val built = com.rustedwarfare.reforge.client.assets.TmxSkirmishScenarioBuilder.build(
            mapDir, pack.content.units, null, entry.localizedTitle(), launchConfig,
        ).scenario
        val multiScenario = built.copy(
            subWorlds = pkg.worlds.map { sw ->
                ScenarioSubWorld(sw.id, if (sw.id == pkg.defaultWorldId) built.map else sw.map, sw.wakeOnEnter, sw.rulesOverride["title"])
            },
            defaultWorldId = pkg.defaultWorldId,
        )

        val saves = MatchSaves(MatchSaveRepository(tempDir.resolve("saves")), pack, listOf(entry))
        val session = SandboxSession(
            multiScenario,
            options = launchConfig.applyToSandboxOptions(SandboxOptions(), allowSandboxDeployment = true),
        )
        try {
            // Advance 1 step, assign control group #1 to own unit, switch active world to beta with custom camera!
            session.tick()
            val ownUnitId = session.observation.units.first { it.ownerPlayerId == session.localPlayerId }.unitId
            val groups = List(10) { idx -> if (idx == 0) listOf(ownUnitId) else emptyList() }
            session.selectionController.restoreGroups(groups)
            val alphaCam = MapCamera(Position(180.0, 220.0), 1.25)
            val betaCam = MapCamera(Position(320.0, 260.0), 1.50)
            session.saveCameraForActiveWorld(alphaCam)
            session.switchActiveWorld("beta")
            assertEquals("beta", session.activeWorldId)

            saves.write("slot-1", session, betaCam, launchConfig)
        } finally {
            session.close()
        }

        // Verify .map/ directory passes MatchSaves availability scan as COMPATIBLE (not MAP_MISSING)!
        val scanned = saves.scan().first { it.slotId == "slot-1" }
        assertEquals(SaveCompatibilityStatus.COMPATIBLE, scanned.status)

        val loaded = saves.read("slot-1")
        assertEquals(SaveCompatibilityStatus.COMPATIBLE, loaded.status)
        val savedGame = assertNotNull(loaded.value)
        try {
            assertEquals("beta", savedGame.view.activeWorldId)
            assertEquals(Position(320.0, 260.0), savedGame.view.camera.center)
            assertEquals(1.50, savedGame.view.camera.zoom, 1e-6)
            assertEquals(Position(180.0, 220.0), savedGame.view.worldCameras["alpha"]?.center)
            assertTrue(savedGame.view.groups[0].isNotEmpty(), "Control group #1 must survive RWRESAVE v3 round-trip")
            assertTrue(savedGame.match.scenario.isMultiWorld)
        } finally {
            savedGame.close()
        }
    }

    @Test
    fun replayRoutesResolvesCustomMapFromStrippedEmbeddedPackageWithoutLocalFile() {
        val pack = builtInSavePack()
        val zipPath = repoRoot().resolve("SimulationTest/public/inputs/p039-multiworld-and-zones/dual_world_strip_tp.map")
        val pkg = (ContentLoader.loadMapPackage(zipPath) as ContentResult.Success).value
        val players = listOf(Player("p1", PlayerControl.LOCAL, teamId = "a"))
        val spawns = listOf(UnitSpawn("u1", "p1", "c_tank", Position(120.0, 240.0), 0.0, worldId = "alpha"))
        val scenario = Scenario(
            scenarioId = "replay-route-map",
            map = pkg.defaultSubWorld.map,
            unitDefinitions = pack.content.units,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(10.0, 10.0),
            automaticVision = null,
            combatContract = CombatContract(1, 0, mapOf("u1" to 1L), 2L),
            economyContract = EconomyContract(mapOf("p1" to 500L)),
            matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX),
            subWorlds = pkg.worlds.map { ScenarioSubWorld(it.id, it.map, it.wakeOnEnter, it.id) },
            defaultWorldId = pkg.defaultWorldId,
        )
        val host = OfflineSandboxHost(scenario, deploymentEnabled = true)
        val identity = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, pack.content.fingerprint, "map:nonexistent_remote.map")
        val recorder = ReplayRecorder(host, identity, seed = 1L)
        val tape = try {
            host.advance(Step(0L, 1.0, "sim-tick"))
            recorder.committed()
            recorder.snapshot().withEmbeddedMapPackage(pkg)
        } finally {
            host.close()
        }

        val baseConfig = SandboxConfiguration(pack.pack.root, SandboxOptions())
        val resolved = baseConfig.forReplay(tape, pack, maps = emptyList(), selection = VisualAssetSelection())
        val embeddedPkg = assertNotNull(resolved.embeddedMapPackage, "forReplay must recover stripped embeddedMapPackage without local file")
        assertEquals(2, embeddedPkg.worlds.size)
        assertEquals("alpha", embeddedPkg.defaultWorldId)
    }

    @Test
    fun singleSubWorldWithCustomDefaultWorldIdLoadsThroughClientSaveAndReplayPaths() {
        val mapDir = tempDir.resolve("surface_arena.map")
        Files.createDirectories(mapDir.resolve("worlds/surface"))
        val w = 24
        val h = 16
        Files.write(
            mapDir.resolve("worlds/surface/tiles.bin"),
            TilesBinCodec.encode(w, h, listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, IntArray(w * h) { 1 })), ShortArray(w * h)),
        )
        Files.writeString(
            mapDir.resolve("worlds/surface/objects.json"),
            """
            {
              "formatVersion": 1,
              "objects": [
                {"uid": 1, "name": "p1_hq", "kind": "spawn", "shape": {"type": "point", "x": 100.0, "y": 140.0}, "props": {"unitType": "commandCenter", "team": "0"}},
                {"uid": 2, "name": "p2_hq", "kind": "spawn", "shape": {"type": "point", "x": 360.0, "y": 180.0}, "props": {"unitType": "commandCenter", "team": "1"}}
              ]
            }
            """.trimIndent(),
            Charsets.UTF_8,
        )
        Files.writeString(
            mapDir.resolve("map.json"),
            """
            {
              "formatVersion": 1,
              "id": "surface_arena",
              "title": "Surface Arena",
              "dependencies": [],
              "defaultWorld": "surface",
              "tilesets": [{"firstGid": 1, "name": "grass", "image": "reforge:base/grass.png", "tileWidth": 20, "tileHeight": 20, "columns": 4, "tileCount": 4}],
              "worlds": [{"id": "surface", "width": $w, "height": $h, "tileSize": 20, "tilesFile": "worlds/surface/tiles.bin", "objectsFile": "worlds/surface/objects.json", "wakeOnEnter": false}]
            }
            """.trimIndent(),
            Charsets.UTF_8,
        )
        val pkg = (ContentLoader.loadMapPackage(mapDir) as ContentResult.Success).value
        val pack = builtInSavePack()
        val entry = MapPickerEntry(
            "map:surface_arena.map",
            "surface_arena",
            "Surface Arena",
            false,
            mapDir,
            mapDefinition = pkg.defaultSubWorld.map,
            spawnPointsNormalized = emptyList(),
            explicitMaxPlayers = 2,
        )
        val launchConfig = SkirmishLobbyState(entry, true).buildLaunchConfig()

        fun loadViaSandboxLoader(
            path: Path,
            embeddedPkg: com.rustedwarfare.reforge.core.content.LoadedMapPackage? = null,
        ): com.rustedwarfare.reforge.client.session.LoadedSandbox {
            val loader = SandboxLoader()
            try {
                loader.requestSkirmishMap(
                    mapPath = path,
                    root = pack.pack.root,
                    contentPack = pack,
                    displayName = entry.localizedTitle(),
                    skirmishLaunchConfig = launchConfig,
                    embeddedMapPackage = embeddedPkg,
                )
                val deadline = System.nanoTime() + 15_000_000_000L
                while (System.nanoTime() < deadline) {
                    val res = loader.pollPrepared()
                    if (res != null) return res.getOrThrow()
                    Thread.sleep(10)
                }
                error("SandboxLoader timed out")
            } finally {
                loader.close()
            }
        }

        val loaded = loadViaSandboxLoader(mapDir)
        assertEquals("surface", loaded.scenario.defaultWorldId)
        assertEquals(1, loaded.scenario.subWorlds.size)

        val saves = MatchSaves(MatchSaveRepository(tempDir.resolve("custom-default-world-saves")), pack, listOf(entry))
        val session = SandboxSession(
            loaded.scenario,
            ClientEvidence.NONE,
            launchConfig.applyToSandboxOptions(SandboxOptions(), allowSandboxDeployment = true),
        )
        try {
            session.tick()
            saves.write("slot-1", session, MapCamera(Position(140.0, 140.0), 1.1), launchConfig)
        } finally {
            session.close()
        }

        val hostForReplay = OfflineSandboxHost(loaded.scenario, deploymentEnabled = true)
        val tape = try {
            val rec = ReplayRecorder(hostForReplay, ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, pack.content.fingerprint, "map:surface_arena.map"), seed = 1L)
            hostForReplay.advance(Step(0L, 1.0, "sim-tick"))
            rec.committed()
            rec.snapshot().withEmbeddedMapPackage(pkg)
        } finally {
            hostForReplay.close()
        }

        val restored = saves.read("slot-1")
        assertEquals(SaveCompatibilityStatus.COMPATIBLE, restored.status)
        assertNotNull(restored.value).use { game ->
            assertEquals("surface", game.view.activeWorldId)
            assertEquals("surface", game.match.scenario.defaultWorldId)
        }

        val replayConfig = SandboxConfiguration(pack.pack.root, SandboxOptions()).forReplay(tape, pack, maps = emptyList(), selection = VisualAssetSelection())
        val replayEmbedded = assertNotNull(replayConfig.embeddedMapPackage)
        val replayLoaded = loadViaSandboxLoader(assertNotNull(replayConfig.skirmishMapPath), replayEmbedded)
        assertEquals("surface", replayLoaded.scenario.defaultWorldId)
        assertEquals(1, replayLoaded.scenario.subWorlds.size)
        ReplayDriver(
            tape = tape,
            subWorldMaps = replayLoaded.scenario.subWorlds.associate { it.worldId to it.map },
            defaultWorldId = replayLoaded.scenario.defaultWorldId,
            definitions = replayLoaded.scenario.unitDefinitions,
            wakeOnEnterByWorld = replayLoaded.scenario.subWorlds.associate { it.worldId to it.wakeOnEnter },
        ).use { driver ->
            driver.advance()
            val obs = driver.host.context.observe()
            assertEquals(0L, obs.stepIndex)
            assertTrue(obs.units.isNotEmpty())
        }
    }
}
