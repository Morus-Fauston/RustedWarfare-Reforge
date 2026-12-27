package com.rustedwarfare.reforge.client.replay
import com.rustedwarfare.reforge.client.BootstrapScreen.ExternalDocument

import com.rustedwarfare.reforge.client.save.*
import com.rustedwarfare.reforge.core.sim.replay.*
import com.rustedwarfare.reforge.client.diagnostics.LiveHotspotProfiler
import java.util.zip.ZipFile

import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Paths
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

class ReplaySessionTest {
    @TempDir lateinit var temp: Path

    @Test fun publishedUnloadIsRecordedOnceAndReplaysAtDifferentCadence() {
        val fixtures = Paths.get(System.getProperty("public.fixtures.dir"))
        val base = ControlledScenario.load(fixtures.resolve("platform-basics/maintenance"))
        val loaded = assertIs<ContentResult.Success<LoadedContentPack>>(
            ContentLoader.loadContentPack(fixtures.resolve("authored-roles/package"))).value
        val defs = loaded.units
        val choice = ContentPackChoice(loaded, "support_hover")
        val scene = base.copy(
            unitDefinitions = defs, maintenanceContract = null,
            units = listOf(
                UnitSpawn("carrier", "p1", "support_hover", Position(210.0, 230.0), 90.0),
                UnitSpawn("cargo", "p1", "scout_hull", Position(224.0, 230.0), 90.0),
                UnitSpawn("watch", "p2", "scout_hull", Position(260.0, 230.0), 270.0),
            ),
            combatContract = CombatContract(12345, -1, mapOf("carrier" to 8L, "cargo" to 9L, "watch" to 10L), 11L),
            economyContract = EconomyContract(base.players.associate { it.playerId to 4000L }),
        )
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, choice.content.fingerprint, "pack")
        val profile = BootstrapScreen.Environment("Android 16 (API 36)", "Xiaomi   Pad 8 Pro", "Chip \"Q\"\nX")
        val archive = ReplayArchive(temp.resolve("diagnostics"), profile)
        val expected = mutableListOf<List<Pair<Position, Int?>>>()
        fun sample(game: SandboxSession) = game.observation.units.map { it.position to it.transport?.passengerCount }
        SandboxSession(scene, recording = RecordingPlan(id, null, interval = 64)).use { live ->
            live.select(Position(224.0, 230.0))
            assertIs<ActionResult.Accepted>(live.command(Position(210.0, 230.0)))
            repeat(40) { live.tick() }
            live.select(live.observation.units.single { it.unitId == "carrier" }.position)
            assertIs<ActionResult.Accepted>(live.unloadAt(Position(310.25, 230.5)))
            live.tick()
            assertTrue(live.hasPendingUnload("carrier"))
            repeat(180) {
                live.tick()
                if (it % 4 == 3) expected += sample(live)
            }
            assertEquals(0, live.observation.units.single { it.unitId == "carrier" }.transport?.passengerCount)
            val tape = assertNotNull(live.recorder?.snapshot())
            assertEquals(5, tape.commandCount)
            assertEquals(2, tape.commandSteps("select").size)
            assertTrue(tape.commandSteps("unload").single() in 41L..219L)
            repeat(22) {
                val profiler = LiveHotspotProfiler()
                profiler.resetMatch("private", 10, 10, null, null, null)
                archive.store(profiler, tape)
            }
        }
        val file = archive.latest()
        repeat(11) { archive.store(LiveHotspotProfiler(), null) }
        assertEquals(file, archive.latest())
        assertEquals(ReplayArchive.DEFAULT_AUTO_RETENTION, Files.newDirectoryStream(file.parent, "*.rwrereplay").use { it.count() })
        val folder = temp.resolve("diagnostics")
        val foreign = Files.createFile(folder.resolve("personal.zip"))
        repeat(12) {
            Files.createFile(folder.resolve("0.8.0 Old Model 2025.01.01 00.00.%02d.zip".format(java.util.Locale.ROOT, it)))
        }
        val exported = archive.exportLatest()
        assertTrue(Files.exists(foreign))
        assertEquals(10, Files.newDirectoryStream(folder, "0.*.zip").use { it.count() })
        assertTrue(exported.fileName.toString().startsWith(
            ReforgeVersion.DISPLAY_VERSION.removePrefix("v") + " Xiaomi Pad 8 Pro "))
        val bytes = ZipFile(exported.toFile()).use { zip ->
            val info = zip.getInputStream(zip.getEntry("environment.json")).bufferedReader().use { it.readText() }
            val env = com.badlogic.gdx.utils.JsonReader().parse(info)
            assertEquals("Android 16 (API 36)", env.getString("osVersion"))
            assertEquals("Xiaomi Pad 8 Pro", env.getString("deviceModel"))
            assertEquals("Chip \"Q\" X", env.getString("socModel"))
            assertTrue(env.getInt("processors") > 0)
            assertTrue(env.getString("os").isNotEmpty())
            assertEquals(3, zip.size())
            for (name in listOf("environment.json", "hotspot-summary.json")) {
                val text = zip.getInputStream(zip.getEntry(name)).bufferedReader().use { it.readText() }
                assertFalse(text.contains(System.getProperty("user.name")))
                assertFalse(text.contains(System.getProperty("user.home")))
                assertFalse(Regex("[A-Za-z]:[/\\\\]").containsMatchIn(text))
            }
            zip.getInputStream(zip.getEntry("match.rwrereplay")).use { it.readBytes() }
        }
        val imported = ManagedFileImport(temp, null, ::readManagedResources).receive(
            ExternalDocument("match.rwrereplay", { bytes.inputStream() }),
        )
        assertEquals("replays", imported.kind.folder)
        assertEquals(imported.file, archive.latestPlayable())
        assertEquals(file, archive.latest())
        val tape = ReplayArchive.load(archive.latestPlayable())
        assertEquals(id, tape.identity)
        val routed = SandboxConfiguration(loaded.root, SandboxOptions()).forReplay(tape, choice, emptyList(), VisualAssetSelection())
        assertSame(tape, routed.replay)
        SandboxSession(scene, playback = ReplayDriver(tape, scene.map, defs)).use { copy ->
            assertTrue(copy.isAllAiSpectator)
            assertTrue(copy.setSpectatorPerspective("p1"))
            assertNull(copy.command(Position(310.0, 230.0)))
            assertFalse(copy.canDeploy)
            repeat(41) { copy.tick() }
            repeat(180) {
                copy.tick(it % 4 == 3)
                if (it % 4 == 3) assertEquals(expected[it / 4], sample(copy))
                assertFalse(copy.hasPendingUnload("carrier"))
            }
            assertTrue(copy.isMatchFinished)
            assertTrue(copy.setSpectatorPerspective(null))
            assertTrue(copy.observation.units.isNotEmpty())
        }
    }

    @Test fun pendingSeedIsStableAndDistinguishesGames() {
        val lobby = SkirmishLobbyState()
        val launch = lobby.buildLaunchConfig()
        assertEquals(launch.randomSeed, lobby.buildLaunchConfig().randomSeed)
        assertNotEquals(launch, launch.copy(randomSeed = launch.randomSeed + 1))
        assertEquals(42L, lobby.buildLaunchConfig(42).randomSeed)
        lobby.beginNextGame()
        assertNotEquals(launch.randomSeed, lobby.buildLaunchConfig().randomSeed)
    }
}
