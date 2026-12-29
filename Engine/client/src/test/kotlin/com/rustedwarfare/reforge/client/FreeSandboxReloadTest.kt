package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

class FreeSandboxReloadTest {
    @TempDir
    lateinit var temp: Path

    private val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of)
        ?: Path.of("../../SimulationTest/public/inputs")

    @Test
    fun freeReloadKeepsCatalogRosterRulesAndRefreshesDefinitionsEvenWithOnlyCore() {
        val bench = OutGameMapCatalog.entries(MapPickerFilter.FREE_SANDBOX).first {
            it.catalogSceneId == com.rustedwarfare.reforge.core.sim.ScenarioCatalog.massBenchmarkEntries().first().id
        }
        val lobby = SkirmishLobbyState(bench, freeSandboxMode = true)
        lobby.fogMode = SkirmishFogMode.MEMORY
        val config = lobby.buildLaunchConfig()
        val base = temp.resolve("fleet")
        val source = fixtures.resolve("author-water/json/package")
        Files.walk(source).use { tree ->
            tree.forEach { file -> Files.copy(file, base.resolve(source.relativize(file))) }
        }
        val unit = base.resolve("units/spcruiser.json")
        Files.writeString(unit, Files.readString(unit).replace("adius\": 40", "adius\": 8"))
        var saves = 0
        var visible = true
        val seen = mutableListOf<ContentPackChoice>()
        ContentPackSelectionSession().use { state ->
            val reload = PackReloadController(state, base, { saves++ }) { true }
            fun launch(paths: List<Path>) {
                assertTrue(reload.requestFree(paths, config, null, { visible && lobby.buildLaunchConfig() == config }) { choice, snapshot ->
                    assertSame(config, snapshot)
                    val entry = com.rustedwarfare.reforge.core.sim.ScenarioCatalog.byId(snapshot.catalogSceneId!!)!!
                    val loaded = catalogLaunch(entry, choice.content.units, snapshot)
                    assertEquals(config.catalogSceneId, loaded.scenario.scenarioId)
                    assertNotNull(loaded.scenario.automaticVision)
                    assertTrue(loaded.scenario.economyContract!!.initialBalances.values.all { it == 999_999_999L })
                    for (seat in config.seats) {
                        val pid = "p${seat.spawnPoint}"
                        assertEquals("team-${seat.teamLabel}", loaded.scenario.players.single { it.playerId == pid }.teamId)
                        assertEquals(MatchPlayerColors.PALETTE_RGB[seat.colorIndex], loaded.colors[pid])
                        if (seat.kind == MatchSeatKind.AI) assertEquals(seat.aiDifficulty, loaded.difficulties[pid])
                    }
                    assertEquals(500, loaded.scenario.units.size)
                    if (paths.isNotEmpty()) assertSame(choice.content.units["spcruiser"], loaded.scenario.unitDefinitions["spcruiser"])
                    seen += choice
                })
            }
            fun finish() {
                val deadline = System.nanoTime() + 45_000_000_000L
                while (!state.poll()) {
                    assertTrue(state.busy && System.nanoTime() < deadline)
                    Thread.sleep(4)
                }
                reload.finish()
                assertNull(state.reloadError, state.reloadError)
            }
            launch(emptyList())
            finish()
            assertTrue(state.enabledPackages.isEmpty())
            assertEquals(0, saves)
            launch(listOf(base))
            finish()
            Files.writeString(unit, Files.readString(unit).replace("4000", "741"))
            launch(listOf(base))
            finish()
            assertNotEquals(seen[1].content.fingerprint, seen[2].content.fingerprint)
            assertEquals(741.0, seen.last().content.units.getValue("spcruiser").maximumHealth)
            launch(listOf(base))
            lobby.startingCredits = SkirmishStartingCredits.CREDITS_4000
            lobby.assignSeatSpawnPoint(0, 2)
            reload.cancelIfLeft()
            assertFalse(state.busy || reload.pending)
            assertFalse(state.poll())
            reload.finish()
            assertEquals(3, seen.size)
            assertEquals(2, saves)
            lobby.startingCredits = SkirmishStartingCredits.INFINITE
            lobby.assignSeatSpawnPoint(0, 1)
            assertEquals(config, lobby.buildLaunchConfig())
            launch(listOf(base))
            visible = false
            reload.cancelIfLeft()
            assertFalse(state.busy || reload.pending)
            assertEquals(3, seen.size)
            assertEquals(2, saves)
            assertSame(seen.last().content, state.composition)
        }
    }

    @Test
    fun preflightFailureShowsSafeReasonWithoutHomeOrControlCharacters() {
        ContentPackSelectionSession().use { state ->
            state.rejectReload("Map unavailable ${temp.toAbsolutePath()}\\private name\\secret.tmx\n /home/user/file")
            val message = PackReloadController(state, temp) { true }.summary()
            assertTrue("Map unavailable" in message)
            assertFalse(listOf("private", "home", "secret", "Users").any(message::contains))
        }
    }

    @Test
    fun tmxUsesTheSameSnapshotWithSwappedSpawnsAndInfiniteFunds() {
        val map = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, null, null)
            .single { it.slug == "river_crossing" }
        assertFalse(map.mapDefinition.lobby.locked)
        val lobby = SkirmishLobbyState(map, freeSandboxMode = true)
        lobby.assignSeatSpawnPoint(0, 2)
        lobby.assignSeatTeam(0, 2)
        val snapshot = lobby.buildLaunchConfig()
        assertEquals(2, snapshot.seats.first().spawnPoint)
        val pack = fixtures.resolve("phase-seven-sandbox/json/package")
        ContentPackSelectionSession().use { state ->
            val reload = PackReloadController(state, temp) { true }
            var started = false
            assertTrue(reload.requestFree(listOf(pack), snapshot, null, { true }) { choice, config ->
                assertSame(snapshot, config)
                val loaded = TmxSkirmishScenarioBuilder.build(config.tmxPath!!, choice.content.units, null, config.mapDisplayName, config)
                assertEquals("p2", loaded.localPlayerId)
                assertEquals("team-${config.seats.first().teamLabel}", loaded.scenario.players.single { it.playerId == "p2" }.teamId)
                assertEquals(999_999_999L, loaded.scenario.economyContract!!.initialBalances["p2"])
                assertEquals(map.mapDefinition.widthTiles, loaded.scenario.map.widthTiles)
                started = true
            })
            val deadline = System.nanoTime() + 45_000_000_000L
            while (!state.poll()) {
                assertTrue(state.busy && System.nanoTime() < deadline)
                Thread.sleep(4)
            }
            reload.finish()
            assertTrue(started, state.reloadError)
        }
    }
}
