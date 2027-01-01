package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.OutGameMapCatalog
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

class StandalonePackTest {
    @Test fun standaloneSkirmish(@TempDir home: Path) {
        val content = load(home)
        System.getenv("RWRE_STANDALONE_FIXTURE")?.let { directory ->
            val output = Files.createDirectories(Path.of(directory))
            Files.newDirectoryStream(home).use { files ->
                for (file in files) Files.copy(file, output.resolve(file.fileName))
            }
        }
        val defs = content.units
        assertEquals(setOf("citadel", "welder", "foundry", "striker", "beacon"), defs.keys)
        assertEquals(listOf("citadel"), defs.values.filter { it.isCommandBase }.map { it.id })
        assertTrue(defs.getValue("beacon").movement.unselectable)
        val mine = defs.getValue("foundry")
        assertEquals(setOf("plasma"), mine.customSchema.local.keys)
        assertEquals(setOf("ore"), mine.customSchema.global.keys)
        assertTrue(mine.isEconomicBuilding)
        val manifest = BundledVisualPipeline.parsePlaceholderManifest(
            """{"schemaVersion":1,"profileId":"test","files":[],"unitBindings":{},"terrain":{}}""".toByteArray())
        val blank = BundledVisualPipeline.buildPreparedPlaceholderVisuals(VisualAssetSelection(), manifest, emptyMap())
        val metadata = """{"id":"${UserSettings.BASE_RESOURCE_PACK_ID}","name":"Test","description":"Test",
            "formatVersion":1,"requiresResourceFormat":1}""".toByteArray()
        assertFailsWith<IllegalArgumentException> { ResourcePackMetadata.read(metadata, "pack.json") }
        val fallback = ResourcePackMetadata.bundled(metadata, "pack.json")
        val composed = BundledVisualPipeline.composeBaseLayer(blank, null, fallback, content)
        composed.base.verifyForPublication()
        assertEquals(defs.keys, composed.base.units.keys)
        assertEquals(defs.values.map { it.imagePath }.toSet(), composed.baseImages.images.values.map { it.path }.toSet())
        val map = MapDefinition(48, 32, 20, 20, emptyList(), IntArray(48 * 32),
            BlockingGrid(48, 32, BooleanArray(48 * 32)))
        val preview = MapDefinition(48, 32, 20, 20, emptyList(), IntArray(48 * 32),
            BlockingGrid(48, 32, BooleanArray(48 * 32)), startingUnits = listOf(
                MapStartingUnit("welder", "0", 6, 8, 120.0, 160.0),
                MapStartingUnit("homefort", "0", 12, 8, 240.0, 160.0),
                MapStartingUnit("citadel", "1", 36, 24, 720.0, 480.0),
            ))
        OutGameMapCatalog.mountContent(content)
        try {
            assertEquals(listOf(0.25f to 0.25f, 0.75f to 0.75f), OutGameMapCatalog.extractNormalizedSpawns(preview))
        } finally {
            OutGameMapCatalog.mountContent(null)
        }
        val match = TmxSkirmishScenarioBuilder.buildFromMap(home.resolve("test.tmx"), map, defs).scenario
        assertEquals(listOf("citadel", "welder", "citadel", "welder"), match.units.map { it.typeId })
        assertEquals(200L, match.maintenanceContract?.basePrices?.get("foundry"))
        val options = SandboxOptions(deploymentEnabled = true, matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD))
        SandboxSession(match, options = options).use { game ->
            assertTrue(game.hasEconomicConstruction)
            assertEquals(match.units.first().position, game.findHomeFocusPosition())
            game.select(match.units.first { it.typeId == "welder" }.position)
            assertTrue(game.hasMaintainerInSelection())
            val worker = match.units.first { it.typeId == "welder" }.position
            val site = Position(worker.x, worker.y + 60.0)
            assertIs<ActionResult.Accepted>(game.build("foundry", site, clearSelectionOnSingle = false))
            repeat(180) { game.tick() }
            fun mineUnit() = game.observation.units.single { it.typeId == "foundry" }
            val structure = mineUnit()
            assertEquals(1f, structure.constructionProgress)
            assertTrue(game.observation.customResources.single { it.name == "ore" }.amount > 0.0)
            val bases = match.units.filter { it.typeId == "citadel" }.map { it.unitId }.toSet()
            fun command(line: String): SandboxCommandReceipt {
                val ticket = game.submitSandboxCommand(line)
                game.tick()
                val result = game.sandboxReceipt(ticket.sequence) ?: ticket
                assertEquals(SandboxCommandStatus.APPLIED, result.status, "$line $result")
                return result
            }
            for (filter in listOf("command", "base")) {
                command("/damage @e[filter=$filter] 1")
                assertEquals(200.0, mineUnit().health)
                assertEquals(bases, game.observation.units.filter { it.health!! < 200.0 }.map { it.unitId }.toSet())
            }
            command("/damage ${structure.unitId} 60")
            assertEquals(140.0, mineUnit().health)
            game.select(match.units.first { it.typeId == "welder" }.position)
            assertIs<ActionResult.Accepted>(game.repair(structure.unitId))
            repeat(500) { game.tick() }
            assertEquals(200.0, mineUnit().health)
            val before = assertNotNull(game.observation.credits)
            assertIs<ActionResult.Accepted>(game.reclaim(structure.unitId))
            repeat(480) { game.tick() }
            assertFalse(game.observation.units.any { it.unitId == structure.unitId && it.alive })
            // Twelve generation periods plus the normal terminal reclaim fraction.
            assertEquals(before + 12 + 200 * .8f.toDouble(), game.observation.credits)
            val enemy = match.units.single { it.ownerPlayerId == "p2" && it.typeId == "citadel" }
            command("/destroy " + match.units.single { it.ownerPlayerId == "p2" && it.typeId == "welder" }.unitId)
            val remaining = assertNotNull(game.observation.units.single { it.unitId == enemy.unitId }.health)
            command("/spawn striker ${enemy.position.x - 100.0} ${enemy.position.y} p1 heading=90")
            fun target() = game.observation.units.singleOrNull { it.unitId == enemy.unitId }?.health
            repeat(120) { if (target() == remaining) game.tick() }
            assertEquals(remaining - 40.0, target())
            repeat(240) { if (game.observation.matchOutcome?.isFinished != true) game.tick() }
            assertEquals(setOf("p1"), game.observation.matchOutcome?.winningPlayerIds)
        }
    }

    @Test fun globalsCanBeDeclaredAfterConsumersButLocalNamesStayPrivate(@TempDir home: Path) {
        load(home)
        val source = home.resolve("foundry.hjson")
        val declarations = ""","global_resource_ore":{"displayName":"Ore"}"""
        val owner = home.resolve("beacon.json")
        val original = Files.readString(owner)
        fun declare(s: String) = Files.writeString(owner, original.substringBeforeLast('}') + s + "}")
        declare(declarations.replace("Ore", "Other"))
        val conflict = assertIs<ContentResult.Failure>(ContentLoader.loadContentPacks(listOf(home)))
        assertEquals(ContentErrorCode.IDENTITY_CONFLICT, conflict.error.code)
        declare(declarations)
        Files.writeString(source, Files.readString(source).replace(declarations, ""))
        val worker = home.resolve("welder.json")
        Files.writeString(worker, Files.readString(worker).replace(""","constructionTypes":"foundry"""", "").substringBeforeLast('}') +
            ""","canBuild_1":{"name":"foundry","price":"ore=1"}}""")
        val shared = ContentLoader.loadContentPacks(listOf(home))
        val defs = assertIs<ContentResult.Success<LoadedContentSet>>(shared, shared.toString()).value.units
        assertEquals("Ore", defs.getValue("foundry").customSchema.global.getValue("ore").displayName)
        assertTrue(defs.getValue("beacon").customSchema.local.isEmpty())
        assertEquals(mapOf("ore" to 1.0), defs.getValue("welder").buildOptions.getValue("foundry").price)
        Files.writeString(owner, Files.readString(owner).replace("\"isUnselectable\":true",
            """ "isUnselectable":true,"generation_resources":"plasma=1" """))
        assertIs<ContentResult.Failure>(ContentLoader.loadContentPacks(listOf(home)))
    }

    @Test fun mixedGenerationCountsIncomeButConsumptionAndFlagsDoNot(@TempDir home: Path) {
        load(home)
        val base = home.resolve("citadel.json")
        Files.writeString(base, Files.readString(base).replace(""""generation_credits":1""",
            """"generation_resources":"credits=1,ore=2""""))
        val mine = home.resolve("foundry.hjson")
        Files.writeString(mine, Files.readString(mine).replace("ore=2,plasma=1", "ore=-1,setFlag=2"))
        val loaded = ContentLoader.loadContentPacks(listOf(home))
        val defs = assertIs<ContentResult.Success<LoadedContentSet>>(loaded, loaded.toString()).value.units
        assertTrue(defs.getValue("citadel").isCommandBase)
        assertFalse(defs.getValue("foundry").isEconomicBuilding)
    }

    @Test fun explicitRepairOnlyWorkerCannotReclaim(@TempDir home: Path) {
        load(home)
        val worker = home.resolve("welder.json")
        Files.writeString(worker, Files.readString(worker).replace(""""canReclaimResources":true""",
            """"canReclaimResources":false"""))
        val loaded = ContentLoader.loadContentPacks(listOf(home))
        val defs = assertIs<ContentResult.Success<LoadedContentSet>>(loaded, loaded.toString()).value.units
        assertEquals(false, defs.getValue("welder").authoredMaintenance?.canReclaim)
        val map = MapDefinition(48, 32, 20, 20, emptyList(), IntArray(48 * 32),
            BlockingGrid(48, 32, BooleanArray(48 * 32)))
        val match = TmxSkirmishScenarioBuilder.buildFromMap(home.resolve("test.tmx"), map, defs).scenario
        SandboxSession(match).use { game ->
            game.select(match.units.first { it.typeId == "welder" }.position)
            assertTrue(game.canRepair)
            assertFalse(game.canMaintain)
        }
    }

    @Test fun defaultContentAndSuppliedScenarios(@TempDir home: Path) {
        val core = assertIs<ContentResult.Success<LoadedContentSet>>(ContentLoader.loadBuiltInCoreContentSet()).value
        assertEquals(115, core.units.size)
        assertEquals(1, core.units.values.count { it.isCommandBase })
        System.getenv("RWRE_TRIAL_ARCHIVE")?.let { file ->
            exerciseMountedContent(Path.of(file), home, core)
        }
    }

    private fun exerciseMountedContent(archive: Path, home: Path, core: LoadedContentSet) {
        val stage = Files.createDirectory(home.resolve("mount")).toRealPath()
        val root = ManagedArchive.extract(archive, stage)
        val original = Path.of(requireNotNull(System.getenv("RWRE_TRIAL_ORIGINAL")))
        val result = ContentLoader.loadContentPacks(listOf(core.packages.single().manifest, root))
        val pack = assertIs<ContentResult.Success<LoadedContentSet>>(result, result.toString()).value
        val mounted = pack.packages.single { it.modInfo != null }
        val unit = mounted.units.keys.first { it !in core.units && it.matches(Regex("[A-Za-z][A-Za-z0-9_]*")) &&
            it in pack.units && pack.units.getValue(it).building == null &&
            !pack.units.getValue(it).movement.unselectable }
        val tmx = Path.of(requireNotNull(System.getenv("RWRE_TRIAL_MISSION")))
        val scene = TmxSkirmishScenarioBuilder.build(tmx, core.units, original).scenario
        assertNotNull(scene.compiledScript)
        assertTrue(scene.scriptSources.getValue(requireNotNull(scene.scriptEntry)).contains("every 15t id=victory"))
        SandboxSession(scene).use { game ->
            repeat(180) { game.tick() }
            assertEquals(179L, game.observation.stepIndex)
            assertTrue(game.observation.units.isNotEmpty())
        }
        val map = MapDefinition(48, 32, 20, 20, emptyList(), IntArray(48 * 32),
            BlockingGrid(48, 32, BooleanArray(48 * 32)))
        val match = TmxSkirmishScenarioBuilder.buildFromMap(home.resolve("plain.tmx"), map, pack.units).scenario
        SandboxSession(match, options = SandboxOptions(deploymentEnabled = true)).use { game ->
            val request = game.submitSandboxCommand("/spawn $unit 300 300 p1")
            game.tick()
            val response = game.sandboxReceipt(request.sequence) ?: request
            assertEquals(SandboxCommandStatus.APPLIED, response.status, response.toString())
            repeat(120) { game.tick() }
            assertTrue(game.observation.units.any { it.typeId == unit && it.alive })
            Files.writeString(Path.of(requireNotNull(System.getenv("RWRE_TRIAL_REPORT"))), "mission=180 script=${scene.scriptEntry} " +
                "pack=${mounted.id} definitions=${mounted.units.size} unit=$unit step=${game.observation.stepIndex}")
        }
    }

    private fun load(home: Path): LoadedContentSet {
        val files = mutableListOf<String>()
        fun unit(id: String, fields: String, extra: String = "", fixed: Boolean = false) {
            val file = id + if (id == "foundry") ".hjson" else ".json"
            files += """{"type":"unit","file":"$file"}"""
            val image = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
            for (y in 1..14) for (x in 1..14) {
                val edge = minOf(x, 15 - x, y, 15 - y)
                val paint = when {
                    !fixed && edge < 3 && x !in 6..9 -> continue
                    edge == 1 || !fixed && edge == 3 -> 0x192331
                    x in 6..9 && y < 7 -> 0xe0f0ed
                    x in 4..11 && y in 5..11 -> if (id == "foundry") 0xffb847 else 0x53d8db
                    else -> 0x40546a
                }
                image.setRGB(x, y, paint or (0xff shl 24))
            }
            ImageIO.write(image, "png", home.resolve("$id.png").toFile())
            val mode = if (fixed) """"movementType":"NONE"""" else
                """"movementType":"LAND","moveSpeed":1,"moveAccelerationSpeed":0.1,"moveDecelerationSpeed":0.1,"maxTurnSpeed":20,"turnAcceleration":2"""
            val body = if (fixed) """"isBuilding":true,"footprint":"0,0,0,0","constructionFootprint":"0,0,0,0",""" else ""
            val source = """{
                "format":"rw-reforge.unit.v2",
                "core":{"name":"$id","class":"CustomUnitMetadata","displayText":"$id","maxHp":200,
                    "mass":1000,"radius":8,"displayRadius":9,"fogOfWarSightRange":20,$body$fields},
                "graphics":{"total_frames":1,"image":"$id.png"},
                "movement":{$mode}$extra
            }"""
            Files.writeString(home.resolve(file), if (file.endsWith(".hjson")) "// mine\n$source" else source)
        }
        unit("citadel", """"overrideAndReplace":"homefort","productionUnits":"welder,striker","generation_credits":1,"generation_delay":40,"tags":"fortified"""", fixed = true)
        unit("welder", """"price":100,"buildSpeed":0.05,"isBuilder":true,"nanoRange":140,"nanoRepairSpeed":2,
            "canRepairBuildings":true,"canReclaimResources":true,"constructionTypes":"foundry"""")
        unit("foundry", """"price":200,"buildSpeed":0.05,"generation_resources":"ore=2,plasma=1","generation_delay":4""",
            ""","global_resource_ore":{"displayName":"Ore"},"resource_plasma":{"displayName":"Plasma"}""", true)
        unit("striker", """"price":100,"buildSpeed":0.05""", """,
            "attack":{"canAttack":true,"canAttackLandUnits":true,"maxAttackRange":180,"shootDelay":30},
            "weapons":[{"name":"gun","x":0,"y":0,"projectile":"bolt","turnSpeed":999,"canAttackLandUnits":true}],
            "projectiles":[{"name":"bolt","directDamage":20,"life":80,"speed":10,
                "mutatorPierce_ifUnitWithTags":"fortified","mutatorPierce_directDamageMultiplier":2}]""")
        unit("beacon", """"isUnselectable":true""")
        Files.writeString(home.resolve("pack.json"), """{"format":"rw-reforge.content-pack.v2",
            "id":"test:harbour","name":"Harbour","units":[${files.joinToString()}]}""")
        return when (val result = ContentLoader.loadContentPacks(listOf(home))) {
            is ContentResult.Success -> result.value
            is ContentResult.Failure -> fail(result.error.toString())
        }
    }
}
