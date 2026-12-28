package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.content.internal.ModActionContentReader
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.replay.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.script.ScriptValue
import org.junit.jupiter.api.io.TempDir
import java.io.*
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.*
import kotlin.test.*

class CampaignContinuityTest {
    @TempDir lateinit var directory: Path

    private enum class Route(val slug: String, val cut: Long, val limit: Long) {
        STORY("stages", 95, 184),
        LIFT("elevator_extraction", 152, 190),
        BOSS("colossus_awakening", 84, 260),
        FORT("veteran_bastion_defense", 12, 1100),
        LAB("reforge_feature_gallery", 27, 84),
    }

    private class Match(val route: Route, folder: Path) {
        val archive = folder.resolve(route.slug + ".map")
        val pkg = ContentLoader.loadMapPackage(archive).let { check(it is ContentResult.Success) { it.toString() }; it.value }
        val identity = ReplayIdentity("test", sha(Files.readAllBytes(archive)).joinToString("") { "%02x".format(it) }, "map:${archive.fileName}")
        val scenario: Scenario
        init {
            val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
            val definitions = pack.units.toMutableMap()
            val units = mutableListOf<UnitSpawn>()
            fun add(id: String, type: String, x: Double, y: Double, owner: String = "p1") {
                units += UnitSpawn(id, owner, type, Position(x, y), if (owner == "p1") 0.0 else 180.0, worldId = pkg.defaultWorldId)
            }
            add("west", "commandCenter", 250.0, 510.0)
            add("east", "commandCenter", 1110.0, 510.0, "p2")
            if (route == Route.STORY) {
                val stock = definitions.getValue("c_tank")
                val schema = CustomUnitSchema()
                val promotion = ModActionContentReader.compile(schema, mapOf("action_promote" to mapOf(
                    "autoTrigger" to "if self.hp < 500", "autoTriggerCheckRate" to "everyFrame", "convertTo" to "guard",
                )))
                for (type in listOf("cadet", "guard")) {
                    definitions[type] = UnitDefinition(type, stock.className, stock.radius, stock.displayRadius,
                        stock.totalFrames, stock.imagePath, stock.imageScale, stock.movement, emptySet(),
                        combat = stock.combat, durability = stock.durability, mass = stock.mass, customSchema = schema,
                        techLevel = if (type == "cadet") 1 else 2, modActions = if (type == "cadet") promotion else null)
                }
                add("hero", "cadet", 630.0, 480.0)
                add("sentry", "c_tank", 720.0, 480.0, "p2")
                add("air", "dropship", 305.0, 310.0)
                add("worker", "builder", 290.0, 310.0)
            }
            scenario = Scenario.fromMapPackage(
                scenarioId = route.slug, mapPackage = pkg, unitDefinitions = definitions,
                players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2")),
                units = units,
                coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down",
                    "top-left", "world-unit", "double", "ieee754-binary64"),
                timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
                movementContract = MovementContract(8.0, 8.0),
                automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, true),
                combatContract = CombatContract(73, -1, units.mapIndexed { i, v -> v.unitId to i + 1L }.toMap(), units.size + 8L),
                economyContract = EconomyContract(mapOf("p1" to 4000L, "p2" to 4000L)),
                matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX, 1f),
            )
        }

        fun step(host: OfflineSandboxHost, tick: Long) {
            val ctx = host.context
            fun issue(action: Action) {
                val receipt = ctx.submit(action)
                check(receipt is ActionResult.Accepted) { "$route $tick $action $receipt" }
            }
            fun press(id: String, world: String = pkg.defaultWorldId) =
                issue(ScriptButtonAction("input-$tick", "p1", id, ctx.world, tick, world))
            when (route) {
                Route.STORY -> when (tick) {
                    1L -> issue(LoadAction("board", "p1", "worker", "air", LoadDirection.INTO, ctx.world, tick))
                    5L -> issue(UnloadAction("exit", "p1", "air", true, ctx.world, tick))
                    8L, 124L -> press("repair")
                    90L -> press("down")
                    104L -> press("recall", "underground_vault")
                    142L -> press("finish")
                }
                Route.LIFT -> when (tick) {
                    145L -> press("descend")
                    167L -> press("ascend", "underground_vault")
                    190L -> press("extract", "extraction_pad")
                }
                Route.BOSS -> when (tick) {
                    2L -> press("repair")
                    5L, 130L, 255L -> press("lance")
                }
                Route.FORT -> when (tick) {
                    3L -> press("speed")
                    4L -> press("strike")
                    5L -> press("supply")
                }
                Route.LAB -> when (tick) {
                    3L -> press("build")
                    8L, 72L -> press("target")
                    13L -> press("service")
                    18L, 55L -> press("toggle")
                }
            }
            host.advance(Step(tick, 1.0, "sim-tick"))
            if (route == Route.STORY && (tick == 123L || tick == 125L)) {
                val vault = checkNotNull(ctx.currentStepState.subWorlds).getValue("underground_vault")
                val relay = vault.state.units.values.single { it.typeId == "c_tank" }
                val missing = checkNotNull(relay.definition.maximumHealth) - checkNotNull(relay.health)
                check(missing == if (tick == 123L) 100.0 else 0.0) { "tick=$tick missing=$missing" }
            }
        }

        fun checkCut(ctx: SimulationContext) {
            if (route != Route.STORY) return
            val state = ctx.currentStepState
            val surface = checkNotNull(state.subWorlds).getValue("surface_drop")
            check(surface.sleeping)
            val unit = surface.state.units.getValue("hero")
            val overlay = checkNotNull(surface.state.slots.overlay(unit))
            val bus = checkNotNull(state.dynamicRules.currentScriptRuntimeStateOrNull())
            check(unit.typeId == "guard" && overlay.variables?.get("score")?.formatForText() == "4") {
                "${unit.typeId} ${overlay.variables} ${bus.stateValues}"
            }
            check(overlay.patches.keys.containsAll(listOf("brief", "long")) && overlay.traits?.delay == 100)
            check(checkNotNull(overlay.hitStep) + 100 > ctx.stepIndex)
            val view = ctx.observePlayer(ctx.world, "p1", "underground_vault")
            check(view.buttons.single { it.id == "repair" }.cooldownUntilStep > ctx.stepIndex)
            check(view.markers.isNotEmpty() && view.unitTexts.isNotEmpty())
            for (key in listOf("seen", "healed", "tier", "board", "exit", "changed")) {
                val slot = checkNotNull(pkg.compiledScript!!.stateByName(key)).slot
                check((bus.stateAt(slot) as ScriptValue.IntVal).value > 0L) { "$key ${bus.stateValues}" }
            }
        }

        fun checkEnd(ctx: SimulationContext) {
            if (route != Route.LAB) check(ctx.observe().matchOutcome?.winningPlayerIds == setOf("p1")) { "$route not won" }
            if (route != Route.STORY) return
            val state = ctx.currentStepState
            val worlds = checkNotNull(state.subWorlds)
            check(worlds.getValue("underground_vault").destroyed)
            val front = worlds.getValue("surface_drop")
            check(!front.sleeping)
            val data = checkNotNull(front.state.slots.overlay(front.state.units.getValue("hero")))
            check("brief" !in data.patches && "long" in data.patches)
            val view = ctx.observePlayer(ctx.world, "p1", "surface_drop")
            check(view.unitTexts.isEmpty() && view.markers.isNotEmpty())
            val healed = checkNotNull(pkg.compiledScript!!.stateByName("healed")).slot
            check(state.dynamicRules.currentScriptRuntimeStateOrNull()!!.stateAt(healed) == ScriptValue.IntVal(1L))
        }
    }

    companion object {
        private const val AUDIO = "assets/sounds/charge.ogg"
        private fun sha(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
        private fun snapshot(host: OfflineSandboxHost) = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use { CheckpointWriter(it).writeWorld(host.context, host = host) }
        }.toByteArray()

        @JvmStatic fun main(args: Array<String>) {
            val folder = Path.of(args[0])
            for (route in Route.entries) {
                val match = Match(route, folder)
                val saves = Files.createDirectory(folder.resolve(route.slug))
                val id = match.identity
                OfflineSandboxHost(match.scenario, false).use { host ->
                    val recording = ReplayRecorder(host, id)
                    DataOutputStream(GZIPOutputStream(Files.newOutputStream(saves.resolve("steps.gz")))).use { reference ->
                        for (tick in 0L..route.limit) {
                            match.step(host, tick)
                            recording.committed()
                            val data = snapshot(host)
                            reference.write(sha(data))
                            reference.writeInt(data.size)
                            reference.write(data)
                            if (tick == route.cut || route == Route.STORY && tick == 150L) {
                                if (tick == route.cut) match.checkCut(host.context)
                                val header = SaveSlotHeader(MatchSaveRepository.QUICK, SaveMatchMode.SKIRMISH,
                                    id.mapId, route.slug, tick, (tick + 1) / 60.0, "2", 100L, id.engineVersion,
                                    id.contentHash, listOf("reforge:core"))
                                MatchSaveRepository(saves.resolve(tick.toString())).save(header) { writeWorld(host.context, host = host) }
                            }
                            if (host.context.observe().matchOutcome?.isFinished == true) break
                        }
                    }
                    match.checkEnd(host.context)
                    Files.write(saves.resolve("run.rwrereplay"), recording.snapshot().withEmbeddedMapPackage(match.pkg).encode())
                }
            }
        }
    }

    private fun makeStory() {
        val script = """
            state seen: int = 0
            state healed: int = 0
            state tier: int = 0
            state board: int = 0
            state exit: int = 0
            state changed: int = 0
            on start {
                rule disableAi p2 on
                stat set hero patch=brief max_hp=550 duration=135t
                stat set hero patch=long armor=2 duration=250t
                trait set hero hold_fire=true regen_hp=6/s combat_delay=100t
                uvar set hero score 3
                marker unit set follow hero arrow
                text unit set call hero "Patrol" ttl=130t
                damage hero 120
                button screen set repair top_center "Repair" cooldown=100t
                button screen set down top_right "Descend"
                spawn c_tank 490 480 p1 tag=relay
                damage @e[tag=relay] 100
            }
            on button repair {
                heal @e[tag=relay] 100
                heal @e[world=underground_vault,tag=relay] 100
                sfx play assets/sounds/charge.ogg
            }
            on button down {
                world select allow underground_vault
                tp @e[tag=relay] @underground_vault:vault
                button screen set recall top_right "Wake"
            }
            on transfer_arrive @underground_vault:vault (u) {
                marker unit set beacon ${'$'}u arrow
                text unit set guide ${'$'}u "Landing" ttl=30t
                world sleep surface_drop fallback=underground_vault
            }
            on button recall {
                world wake surface_drop
                damage @e[world=underground_vault,tag=relay] 100
                button screen set finish top_right "Finish"
            }
            on button finish {
                world select allow extraction_pad
                world destroy underground_vault fallback=surface_drop
            }
            after 180t { outcome victory player:p1 }
            on unit_spotted by=p1 owner=p2 (u, scout) { set state.seen += 1 }
            on unit_healed tag=relay cooldown=150t (u, source) { set state.healed += 1 }
            on unit_upgraded to_tech=2 (u) {
                set u.var.score += 1
                set state.tier += 1
            }
            on unit_loaded (u, ship) { if ship.cargo_count == 1 { set state.board += 1 } }
            on unit_unloaded (u, ship) { set state.exit += 1 }
            on unit_owner_changed (u) { set state.changed += 1 }
            after 65t { owner sentry p1 }
        """.trimIndent()
        ZipOutputStream(Files.newOutputStream(directory.resolve("stages.map"))).use { out ->
            fun entry(name: String, data: ByteArray) {
                out.putNextEntry(ZipEntry(name))
                out.write(data)
                out.closeEntry()
            }
            ZipFile(directory.resolve("elevator_extraction.map").toFile()).use { src ->
                for (f in src.entries()) {
                    if (f.name.startsWith("scripts/") || f.name.startsWith("defs/")) continue
                    entry(f.name, src.getInputStream(f).readBytes())
                }
            }
            entry("scripts/main.rwcmd", script.toByteArray())
            ZipFile(directory.resolve("colossus_awakening.map").toFile()).use { src ->
                entry(AUDIO, src.getInputStream(src.getEntry(AUDIO)).readBytes())
            }
        }
    }

    @Test
    fun savedStagesAndRecordingsAgreeWithEveryCommittedFrame() {
        val inputs = (System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs"))
            .resolve("p043-official-maps").toRealPath()
        for (route in Route.entries.drop(1)) {
            val name = "${route.slug}.map"
            Files.copy(inputs.resolve(name), directory.resolve(name))
        }
        makeStory()
        val java = File(System.getProperty("java.home"), if (File.separatorChar == '/') "bin/java" else "bin/java.exe")
        val classpath = generateSequence(javaClass.classLoader) { it.parent }.filterIsInstance<java.net.URLClassLoader>()
            .flatMap { it.urLs.asSequence() }.filter { it.protocol == "file" }.map { File(it.toURI()).path }
            .distinct().joinToString(File.pathSeparator).ifBlank { System.getProperty("java.class.path") }
        val log = directory.resolve("child.log").toFile()
        val proc = ProcessBuilder(java.absolutePath, "-Xmx768m", "-cp", classpath, javaClass.name, directory.toString())
            .redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue(proc.waitFor(180, TimeUnit.SECONDS))
            assertEquals(0, proc.exitValue(), log.readText().takeLast(3000))
        } finally {
            if (proc.isAlive) proc.destroyForcibly().waitFor()
        }
        for (route in Route.entries) verify(Match(route, directory))
    }

    private fun verify(match: Match) {
        val route = match.route
        val saves = directory.resolve(route.slug)
        val id = match.identity
        val defs = match.scenario.unitDefinitions
        val tape = ReplayTape.decode(Files.readAllBytes(saves.resolve("run.rwrereplay")))
        assertEquals(3, tape.header.formatVersion)
        val embedded = assertNotNull(tape.embeddedMapPackage())
        if (route == Route.STORY || route == Route.BOSS) {
            assertTrue(AUDIO in match.pkg.privateAssets)
            assertFalse(AUDIO in embedded.privateAssets)
        }
        val end = tape.lastStep
        check(end > route.cut)
        val reference = mutableMapOf<Long, Pair<ByteArray, ByteArray>>()
        DataInputStream(GZIPInputStream(Files.newInputStream(saves.resolve("steps.gz")))).use { src ->
            for (tick in 0L..end) reference[tick] = src.readNBytes(32) to src.readNBytes(src.readInt())
            assertEquals(-1, src.read())
        }
        fun compare(host: OfflineSandboxHost, tick: Long, phase: String) {
            val (hash, expected) = reference.getValue(tick)
            val bytes = snapshot(host)
            val label = "$route $phase tick=$tick"
            assertEquals(tick, host.context.stepIndex, label)
            assertContentEquals(expected, bytes, label)
            assertContentEquals(hash, sha(bytes), label)
        }
        val rules = SaveRequirements(id.engineVersion, id.contentHash) { it == id.mapId }
        val cuts = if (route == Route.STORY) listOf(route.cut, 150L) else listOf(route.cut)
        for (cut in cuts) {
            val folder = saves.resolve(cut.toString())
            DataInputStream(Files.newInputStream(folder.resolve("slot-1.sav"))).use {
                assertEquals(0x5257524553415645L, it.readLong())
                assertEquals(4, it.readInt())
            }
            val result = MatchSaveRepository(folder).load(MatchSaveRepository.QUICK, rules) { readWorld(match.pkg, defs) }
            assertNotNull(assertNotNull(result.value, "$route ${result.status}").host).use { host ->
                if (cut == route.cut) match.checkCut(host.context)
                for (tick in cut..end) {
                    if (tick > cut) match.step(host, tick)
                    compare(host, tick, "restore")
                }
                match.checkEnd(host.context)
            }
        }
        ReplayDriver(tape, embedded, defs, -1L).use { driver ->
            val anchors = mutableListOf<ReplayHotAnchor>()
            val marks = listOf(1L, route.cut, end - 2L)
            for (tick in 0L..end) {
                driver.advance()
                compare(driver.host, tick, "play")
                if (tick in marks) anchors += assertNotNull(driver.captureHotAnchor())
            }
            assertTrue(driver.ended)
            driver.reopenAt(route.cut + 1, anchors).use { back ->
                assertEquals(route.cut, back.restoredFromHotAnchorStep)
                compare(back.host, route.cut + 1L, "backward")
                back.reopenAt(end - 1, anchors).use { forward ->
                    assertEquals(end - 2, forward.restoredFromHotAnchorStep)
                    compare(forward.host, end - 1, "forward")
                    forward.advance()
                    compare(forward.host, end, "finish")
                }
                back.reopenAt(2, anchors).use { early ->
                    assertEquals(1L, early.restoredFromHotAnchorStep)
                    for (tick in 2L..end) {
                        if (tick > 2L) early.advance()
                        compare(early.host, tick, "from first anchor")
                    }
                }
            }
            println("$route cut=$cuts ticks=${end + 1} anchors=$marks inputs=${tape.commandCount}")
        }
    }
}
