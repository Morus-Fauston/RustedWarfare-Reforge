package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CampaignPackageTest {
    @Test
    fun invalidRosterOrCategoryNeverFallsBackToEditableSeats(@org.junit.jupiter.api.io.TempDir tmp: Path) {
        val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }.first { Files.isDirectory(it.resolve("SimulationTest")) }
        val file = root.resolve("SimulationTest/public/inputs/p043-official-maps/elevator_extraction.map")
        val folder = Files.createDirectory(tmp.resolve("fixture.map"))
        ZipFile(file.toFile()).use { zip ->
            for (entry in zip.entries()) {
                val out = folder.resolve(entry.name).normalize()
                require(out.startsWith(folder))
                Files.createDirectories(out.parent)
                zip.getInputStream(entry).use { Files.copy(it, out) }
            }
        }
        val manifest = folder.resolve("map.json")
        val json = Files.readString(manifest)
        val teams = Regex(""""teams":\s*\[[^]]+]""")
        for (bad in listOf(json.replace("campaign_demo", "unknown"), json.replace("\"locked\": true", "\"locked\": 1"),
            teams.replace(json, """"teams": [1]"""), teams.replace(json, """"teams": [0,2]"""),
            teams.replace(json, """"teams": [1,11]"""), teams.replace(json, """"teams": [1,1], "shuffle": true"""))) {
            assertTrue(bad != json)
            Files.writeString(manifest, bad)
            assertIs<ContentResult.Failure>(ContentLoader.loadMapPackage(folder))
        }
        Files.writeString(manifest, teams.replace(json, """"teams": [1,1]""").replace("\"locked\": true", "\"locked\": false"))
        val recommended = ContentLoader.loadMapPackage(folder)
        assertTrue(recommended is ContentResult.Success)
        assertTrue(recommended.value.lobby.teams == listOf(1, 1) && !recommended.value.lobby.locked)
    }

    @Test
    fun sixMapsMatchPublishedMirrorsAndCompilerDefinitions() {
        val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }.first { Files.isDirectory(it.resolve("SimulationTest")) }
        val pack = assertIs<ContentResult.Success<*>>(ContentLoader.loadBuiltInCorePack()).value
        val units = RwhExporter.exportModRwh(pack as com.rustedwarfare.reforge.core.content.LoadedContentPack)
        for (name in listOf("dual_front_transfer", "corridor_breakthrough", "elevator_extraction",
            "colossus_awakening", "veteran_bastion_defense", "reforge_feature_gallery")) {
            val file = root.resolve("Engine/client/src/main/resources/maps/skirmish/$name.map")
            val legacy = name == "dual_front_transfer" || name == "corridor_breakthrough"
            val dir = if (legacy) "p040-official-maps" else "p043-official-maps"
            assertContentEquals(Files.readAllBytes(root.resolve("SimulationTest/public/inputs/$dir/$name.map")), Files.readAllBytes(file))
            val loaded = ContentLoader.loadMapPackage(file)
            assertTrue(loaded is ContentResult.Success, "$name: $loaded")
            val pkg = loaded.value
            val script = assertNotNull(pkg.compiledScript)
            assertTrue(script.hazards.isEmpty(), "$name: ${script.hazards}")
            assertNotNull(pkg.previewImage)
            if (!legacy) {
                assertEquals("campaign_demo", pkg.lobby.category)
                assertEquals(listOf(1, 2), pkg.lobby.teams)
                assertTrue(pkg.lobby.locked && pkg.lobby.briefing.isNotBlank())
                assertTrue(script.moduleOrder.size >= 2 && pkg.scripts.keys.any { it.endsWith(".rwh") })
            }
            ZipFile(file.toFile()).use { zip ->
                fun read(path: String) = zip.getInputStream(zip.getEntry(path)).bufferedReader().use { it.readText() }
                assertEquals(RwhExporter.exportStdRwh(), read("defs/std.rwh"))
                assertEquals(units, read("defs/mods/reforge_core.rwh"))
                assertEquals(RwhExporter.exportMapObjectsRwh(pkg), read("defs/map_objects.rwh"))
            }
        }
    }
}
