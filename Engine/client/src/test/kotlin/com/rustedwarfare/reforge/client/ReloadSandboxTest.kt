package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

class ReloadSandboxTest {
    @TempDir
    lateinit var temp: Path

    private val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of)
        ?: Path.of("../../SimulationTest/public/inputs")

    @Test
    fun bothLanguagesCoverEveryReloadActionAndDiagnostic() {
        assertEquals(PackReloadStrings.zh.keys, PackReloadStrings.en.keys)
        assertTrue(PackReloadStrings.zh.size >= 8)
        assertTrue(PackReloadStrings.preload.all { it.isNotBlank() })
        assertTrue(PackReloadStrings.preload.containsAll(PackReloadStrings.zh.values + PackReloadStrings.en.values))
    }

    @Test
    fun reloadCreatesNewSandboxAndRejectsConflictsAndInvalidMapsBeforePublication() {
        val root = fixtures.resolve("three-format-tanks/ini")
        val base = copyPack("demo")
        val unit = base.resolve("units/scout.json")
        val template = base.resolve("units/base.ini")
        var editable = true
        var inMatch = false
        ContentPackSelectionSession().use { state ->
            val reload = PackReloadController(state, root) { editable && !inMatch }
            val starts = mutableListOf<ContentPackChoice>()
            fun rebuild(scene: TestScenarioChoice) {
                val choice = scene.content
                starts += choice
                SandboxSession(scene.scenario).use { session ->
                    val first = session.observation.units.single { it.unitId == "a" }
                    assertEquals(choice.content.units.getValue(choice.unitId).maximumHealth, first.maxHealth)
                    session.tick()
                }
            }
            fun finish() {
                val deadline = System.nanoTime() + 20_000_000_000L
                while (state.busy) {
                    state.poll()
                    assertTrue(System.nanoTime() < deadline)
                    Thread.sleep(3)
                }
                reload.finish()
            }
            assertTrue(reload.request(listOf(base), ::rebuild))
            finish()
            assertEquals(1, starts.size, state.reloadError)
            val first = starts.single()
            assertEquals(250.0, first.content.units.getValue("amber_scout").maximumHealth)
            Files.writeString(unit, Files.readString(unit).replace("250", "741"))
            Files.writeString(template, Files.readString(template)
                .replace("radius: 11", "radius: 44").replace("displayRadius: 11", "displayRadius: 44")
                .replace("[projectile_1]", "[turret_side]\nx: 9\ny: 0\ncanShoot: true\nprojectile: 1\nturnSpeedAcceleration: 1\n[projectile_1]"))
            inMatch = true
            assertFalse(reload.request(listOf(base), ::rebuild))
            inMatch = false
            editable = false
            assertFalse(reload.request(listOf(base), ::rebuild))
            editable = true
            assertTrue(reload.request(listOf(base), ::rebuild))
            assertFalse(reload.request(listOf(base), ::rebuild))
            finish()
            assertEquals(2, starts.size, state.lastReport?.issues.toString() + state.reloadError)
            val current = starts.last().content
            assertNotEquals(first.content.fingerprint, current.fingerprint)
            val next = current.units.getValue("amber_scout")
            assertEquals(741.0, next.maximumHealth)
            assertEquals(44.0, next.radius)
            assertEquals(2, next.combat!!.weaponAssembly.slots.size)
            assertTrue(reload.summary().contains(current.fingerprint.take(12)))
            val duplicate = copyPack("extra")
            assertTrue(reload.request(listOf(base, duplicate), ::rebuild))
            finish()
            assertSame(current, state.composition)
            val message = reload.summary()
            assertTrue(message.contains(PackReloadStrings["reason"]) && message.contains(PackReloadStrings["suggest"]))
            assertTrue(message.contains(PackReloadStrings["owner"]) && message.contains(PackReloadStrings["incoming"]))
            assertTrue(listOf("demo", "extra", "scout.json", "name", "7").all(message::contains), message)
            val badMap = PackReloadController(state, temp.resolve("absent")) { true }
            assertTrue(badMap.request(listOf(base), ::rebuild))
            finish()
            badMap.finish()
            assertNotNull(state.reloadError)
            assertSame(current, state.composition)
            assertTrue(badMap.summary().contains(PackReloadStrings["reason"]), badMap.summary())
            assertFalse(badMap.summary().contains(temp.toString()))
            assertEquals(2, starts.size)
        }
    }

    @Test
    fun unarmedSupportCanRebuildFromDiskAndStillHasNoCombatProfile() {
        val source = fixtures.resolve("authored-roles/package")
        val dest = temp.resolve("support")
        Files.walk(source).use { tree ->
            tree.forEach { file -> Files.copy(file, dest.resolve(source.relativize(file))) }
        }
        val unit = dest.resolve("units/support_hover.json")
        ContentPackSelectionSession().use { state ->
            val reload = PackReloadController(state, fixtures.resolve("three-format-tanks/ini")) { true }
            val seen = mutableListOf<Double?>()
            repeat(2) {
                assertTrue(reload.request(listOf(dest)) { scene ->
                    val choice = scene.content
                    assertEquals("support_hover", choice.unitId)
                    assertNull(choice.content.units.getValue(choice.unitId).combat)
                    SandboxSession(scene.scenario).use { session ->
                        seen += session.observation.units.single { it.unitId == "a" }.maxHealth
                    }
                })
                val deadline = System.nanoTime() + 20_000_000_000L
                while (state.busy) {
                    state.poll()
                    assertTrue(System.nanoTime() < deadline)
                    Thread.sleep(3)
                }
                reload.finish()
                assertNull(state.reloadError)
                Files.writeString(unit, Files.readString(unit).replace("3500", "3789"))
            }
            assertEquals(listOf<Double?>(3500.0, 3789.0), seen)
        }
    }

    @Test
    fun cancellationReservedIdentityAndStoreFailureCannotCommitOrLaunch() {
        val base = copyPack("demo")
        val reserved = copyPack(DefaultBaseContentPack.ID.replace(":", "-"))
        val meta = reserved.resolve("pack.json")
        Files.writeString(meta, Files.readString(meta).replace("reforge-core", DefaultBaseContentPack.ID))
        val store = UserSettingsStore(temp.resolve("settings.json"))
        var fail = false
        var commits = 0
        ContentPackSelectionSession().use { state ->
            val reload = PackReloadController(state, fixtures.resolve("three-format-tanks/ini"), save = { packs ->
                if (fail) error("read-only")
                store.update { it.copy(enabledContentPacks = packs.map { pack -> pack.id }) }
                commits++
            }) { true }
            fun finish() {
                val deadline = System.nanoTime() + 20_000_000_000L
                while (!state.poll()) {
                    assertTrue(state.busy && System.nanoTime() < deadline)
                    Thread.sleep(3)
                }
                reload.finish()
            }
            assertTrue(reload.request(listOf(base)))
            finish()
            val current = assertNotNull(state.composition)
            val original = store.effective.enabledContentPacks
            assertTrue(reload.request(listOf(base)) { error("Cancelled launch") })
            assertTrue(reload.cancel())
            reload.finish()
            assertFalse(state.busy)
            assertSame(current, state.composition)
            assertTrue(reload.request(listOf(reserved)))
            finish()
            assertEquals("reserved", state.reloadError)
            assertSame(current, state.composition)
            fail = true
            assertTrue(reload.request(listOf(base)) { error("Unsaved launch") })
            finish()
            assertNotNull(state.reloadError)
            assertSame(current, state.composition)
            assertEquals("saveFailed", state.reloadError)
            assertFalse(reload.clear())
            assertSame(current, state.composition)
            assertEquals(original, store.effective.enabledContentPacks)
            assertEquals(1, commits)
        }
    }

    @Test
    fun packagedDefaultUsesShippedMapAndSceneSeatsInsteadOfLobbySpawns() {
        val inputs = temp.resolve("inputs")
        val core = Files.createDirectories(inputs.resolve("reforge-core"))
        val source = fixtures.resolve("author-naval-chain/json")
        val maps = Files.createDirectories(inputs.resolve("author-naval-chain")).resolve("json")
        Files.walk(source).use { tree ->
            tree.forEach { file -> Files.copy(file, maps.resolve(source.relativize(file))) }
        }
        val lobby = SkirmishLobbyState(freeSandboxMode = true)
        lobby.assignSeatSpawnPoint(0, 2)
        val config = lobby.buildLaunchConfig()
        assertEquals(2, config.seats.first().spawnPoint)
        val opts = config.packSceneOptions(SandboxOptions())
        assertNull(opts.localPlayerId)
        assertTrue(opts.seatDisplayNames.isEmpty())
        ContentPackSelectionSession().use { state ->
            val reload = PackReloadController(state, core) { true }
            var started = false
            assertTrue(reload.request(listOf(copyPack("demo"))) { scene ->
                SandboxSession(scene.scenario, options = opts).use { session ->
                    assertEquals("p1", session.localPlayerId)
                    session.select(session.observation.units.single { it.unitId == "a" }.position)
                    assertTrue("a" in session.selectedIds)
                    started = true
                }
            })
            val deadline = System.nanoTime() + 20_000_000_000L
            while (!state.poll()) {
                assertTrue(state.busy && System.nanoTime() < deadline)
                Thread.sleep(3)
            }
            reload.finish()
            assertTrue(started, state.reloadError)
        }
    }

    private fun copyPack(id: String): Path {
        val path = temp.resolve(id)
        val source = fixtures.resolve("content-packs/amber-scouts-json")
        Files.walk(source).use { tree ->
            tree.forEach { file -> Files.copy(file, path.resolve(source.relativize(file))) }
        }
        val meta = path.resolve("pack.json")
        Files.writeString(meta, Files.readString(meta).replace("amber.scouts.json", id))
        return path
    }
}
