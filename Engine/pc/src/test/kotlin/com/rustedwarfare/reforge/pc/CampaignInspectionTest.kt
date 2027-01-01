// White-box checks only. Keep pool ownership and the raw checkpoint stream out of the product API.
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.math.Vector2
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.sim.replay.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.pc.MenuGlHarness.click
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.io.*
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.*
import kotlin.test.*

@Tag("gl-visual")
class CampaignInspectionTest {
    @Test fun inspectedPackSurvivesDormancyAndProcessRestart(@TempDir root: Path) {
        val source = Files.createDirectory(root.resolve("source"))
        ModMechScene.writeSpritesAndUnits(source)
        val body = Files.readString(source.resolve("one.ini"))
        Files.writeString(source.resolve("one.ini"),body.replace("[graphics]", """
            altNames: rangerX
            [global_resource_ore]
            displayName: Ore
            [resource_fuel]
            displayName: Fuel
            [action_fold]
            convertTo: shield
            [graphics]
        """.trimIndent()))
        Files.writeString(source.resolve("two.ini"),body.replace("sentinel","shield")
            .replace("[graphics]","showInEditor: false\n[graphics]"))
        repeat(40) { i ->
            Files.writeString(source.resolve("rover$i.ini"),"""
                [core]
                name: rover$i
                mass: 100
                maxHp: 150
                radius: 9
                [graphics]
                image: pod.png
                total_frames: 2
                [movement]
                movementType: LAND
                moveSpeed: 2
                moveAccelerationSpeed: 0.24
                moveDecelerationSpeed: 0.3
                maxTurnSpeed: 4.1
                turnAcceleration: 0.25
            """.trimIndent())
        }
        Files.writeString(source.resolve("one.ini"), """
            [hiddenAction_prime]
            autoTrigger: if self.resource.fuel < 1
            autoTriggerCheckRate: everyFrame
            addResources: fuel=2
            alsoTriggerAction: reward
            [hiddenAction_reward]
            addResources: ore=17
        """.trimIndent().let { "\n$it\n" }, java.nio.file.StandardOpenOption.APPEND)
        ZipOutputStream(Files.newOutputStream(root.resolve("fleet.rwmod"))).use { zip ->
            Files.list(source).use { files -> files.sorted().forEach { file ->
                zip.putNextEntry(ZipEntry(file.fileName.toString()))
                Files.copy(file,zip)
                zip.closeEntry()
            } }
        }
        makeMap(root)
        val mod = extract(root,"installed")
        val id = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(mod)).value.id
        lateinit var mounted: LoadedContentSet
        MenuGlHarness.run {
            ResourceImagePackApplicationFixture().use { fixture ->
                val store = UserSettingsStore(fixture.root.resolve("settings.json"))
                store.update { it.copy(enabledContentPacks = listOf(id,DefaultBaseContentPack.ID),
                    knownContentPackPaths = mapOf(id to mod.toString())) }
                MenuGlHarness.menu(fixture,store) {
                    MenuGlHarness.settle(this)
                    mounted = assertNotNull(packState.composition,packState.reloadError)
                    inspect()
                    assertSame(mounted,packState.composition)
                }
            }
        }
        Session(root,mounted).record()
        val java = File(System.getProperty("java.home"), if (File.separatorChar == '/') "bin/java" else "bin/java.exe")
        val classpath = generateSequence(javaClass.classLoader) { it.parent }.filterIsInstance<java.net.URLClassLoader>()
            .flatMap { it.urLs.asSequence() }.filter { it.protocol == "file" }.map { File(it.toURI()).path }
            .distinct().joinToString(File.pathSeparator).ifBlank { System.getProperty("java.class.path") }
        val log = root.resolve("child.log").toFile()
        val proc = ProcessBuilder(java.absolutePath,"-Xmx1g","-cp",classpath,javaClass.name,root.toString())
            .redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue(proc.waitFor(180,TimeUnit.SECONDS))
            assertEquals(0,proc.exitValue(),log.readText().takeLast(3000))
            assertContains(log.readText(),"verified through $END")
        } finally {
            if (proc.isAlive) proc.destroyForcibly().waitFor()
        }
    }

    private fun BootstrapScreen.inspect() {
        fun frames() = repeat(5) { render() }
        fun choose(key: String) {
            click(this,encyclopedia.boxes.getValue(key))
            frames()
        }
        click(this,"skirmish-setup")
        frames()
        val lobby = skirmishLobbyState
        lobby.assignSeatTeam(1,3)
        lobby.assignSeatColor(1,6)
        lobby.moreRules = lobby.moreRules.copy(noNukes = true)
        fun snapshot() = listOf(lobby.selectedMap.id,lobby.seats.toList(),lobby.moreRules,lobby.fogMode,
            lobby.startingCredits,lobby.winMode,lobby.buildLaunchConfig().randomSeed)
        val saved = snapshot()
        assertFalse("lobby-encyclopedia" in (automationStatus()["uiButtons"] as Map<*, *>))
        click(this,"startup-back")
        frames()
        click(this,"main-menu-encyclopedia")
        val start = System.nanoTime()
        while (encyclopedia.renderer == null) {
            check(System.nanoTime()-start < 30_000_000_000L)
            render()
            Thread.sleep(3)
        }
        frames()
        val book = encyclopedia
        assertTrue(book.count >= 40)
        assertTrue(book.boxes.keys.count { it.startsWith("unit:") } in 1..24)
        choose("search")
        val input = Gdx.input.inputProcessor
        "rangerX".forEach { input.keyTyped(it) }
        frames()
        choose("unit:sentinel")
        for (state in listOf("idle","move","attack")) {
            choose(state)
            assertEquals(state,book.pose.name.lowercase())
        }
        val right = viewport.project(book.boxes.getValue("model").getCenter(Vector2()))
        input.mouseMoved(right.x.toInt(),Gdx.graphics.height-1-right.y.toInt())
        input.scrolled(0f,100f)
        frames()
        choose("link:shield")
        assertTrue(book.current!!.hidden)
        assertEquals("shield",book.current!!.id)
        choose("history")
        assertEquals("sentinel",book.current!!.id)
        choose("exit")
        assertFalse(book.active)
        assertTrue(mainMenuScreen.isVisible)
        click(this,"skirmish-setup")
        frames()
        assertTrue(skirmishLobbyScreen.isVisible)
        assertEquals(saved,snapshot())
    }

    private fun makeMap(root: Path) {
        val source = MenuGlHarness.repo.resolve("SimulationTest/public/inputs/p043-official-maps/elevator_extraction.map")
        val script = """
            on start {
                marker unit set scout hero arrow
                stat set hero patch=armorplate armor=2 duration=200t
                trait set hero regen_hp=6/s combat_delay=90t
                button world set unlock hero "Unlock"
                button screen set down top_right "Descend"
            }
            on button unlock { world select allow underground_vault }
            on button down {
                world sleep surface_drop fallback=underground_vault
                button screen set returnhome top_right "Return"
            }
            on button returnhome {
                world wake surface_drop
                world select allow extraction_pad
                world destroy underground_vault fallback=surface_drop
            }
        """.trimIndent()
        ZipOutputStream(Files.newOutputStream(root.resolve("front.map"))).use { out ->
            fun entry(name: String, bytes: ByteArray) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
            ZipFile(source.toFile()).use { zip ->
                for (file in zip.entries()) {
                    val key = file.name
                    if (key.startsWith("scripts/") || key.startsWith("defs/")) continue
                    val bytes = zip.getInputStream(file).use { it.readBytes() }
                    entry(key,when (key) {
                        "map.json" -> bytes.decodeToString().replaceFirst("\"width\": 64","\"width\": 1024")
                            .replaceFirst("\"height\": 48","\"height\": 1024").encodeToByteArray()
                        "worlds/surface_drop/tiles.bin" -> {
                            val gids = IntArray(1024*1024) { if (it/1024 < 64 || it%1024 < 32) 1 else 0 }
                            TilesBinCodec.encode(1024,1024,listOf(MapVisualLayer("Ground",MapVisualLayerKind.GROUND,gids)),
                                ShortArray(gids.size) { if (gids[it] == 0) TilesBinCodec.VOID_CELL_SEMANTICS else 2 })
                        }
                        else -> bytes
                    })
                }
            }
            entry("scripts/main.rwcmd",script.encodeToByteArray())
        }
    }

    companion object {
        private const val FRONT = "surface_drop"
        private const val VAULT = "underground_vault"
        private const val CUT = 14L
        private const val END = 56L
        private fun extract(root: Path,name: String) = ManagedArchive.extract(root.resolve("fleet.rwmod"),
            Files.createDirectories(root.resolve(name)).toRealPath())

        @JvmStatic fun main(args: Array<String>) {
            val root = Path.of(args.single())
                val report = ContentLoader.diagnoseContentPacks(listOf(extract(root,"restart/installed")))
            Session(root,assertNotNull(report.content,report.issues.toString())).verify()
            println("verified through $END")
        }
    }

    private class Session(val root: Path,val content: LoadedContentSet) {
        val archive = root.resolve("front.map")
        val pkg = when (val loaded = ContentLoader.loadMapPackage(archive)) {
            is ContentResult.Success -> loaded.value
            is ContentResult.Failure -> error(loaded.error.describe())
        }
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION,content.fingerprint,"map:front.map")
        val index = root.resolve("frames.bin")
        val tape = root.resolve("front.rwrereplay")
        val slots = MatchSaveRepository(root.resolve("slots"))

        private fun scenario(): Scenario {
            assertEquals(1024,pkg.defaultSubWorld.map.widthTiles)
            assertEquals(1024,pkg.defaultSubWorld.map.heightTiles)
            val units = mutableListOf(UnitSpawn("hero","p1","sentinel",Position(650.0,460.0),0.0,worldId = FRONT),
                UnitSpawn("rival","p2","shield",Position(770.0,460.0),180.0,worldId = FRONT))
            for (lane in 0..1) for (i in 0..7) {
                units += UnitSpawn("lane$lane-$i","p1","rover0",Position(120.0+i*42,180.0+lane*620),0.0,worldId = FRONT)
            }
            return Scenario.fromMapPackage("front",pkg,content.units,
                listOf(Player("p1",PlayerControl.LOCAL,"a"),Player("p2",PlayerControl.NONE,"b")),units,
                CoordinateModel("screen-plane","2d","x-right","y-down","top-left","world-unit","double","ieee754-binary64"),
                TimeModel("fixed-sim-tick","sim-tick","ieee754-binary64","fixed-explicit-delta"),
                MovementContract(6.0,6.0),
                combatContract = CombatContract(73,-1,units.mapIndexed { i,u -> u.unitId to i+1L }.toMap(),units.size+2L),
                economyContract = EconomyContract(mapOf("p1" to 4000L,"p2" to 4000L)),
                matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX))
        }

        private fun step(host: OfflineSandboxHost,tick: Long) {
            val ctx = host.context
            fun press(key: String,world: String) {
                assertIs<ActionResult.Accepted>(ctx.submit(ScriptButtonAction("press$tick","p1",key,ctx.world,tick,world)))
            }
            when (tick) {
                1L -> for (lane in 0..1) {
                    val ids = (0..7).map { "lane$lane-$it" }
                    val goal = Position(1900.0+lane*500,180.0+lane*620)
                    val group = assertNotNull(ctx.requestGroupMove("p1",ids,goal))
                    for (unit in ids) assertIs<ActionResult.Accepted>(ctx.submitGroupMove(
                        MoveAction("go-$unit","p1",unit,goal,ctx.world,tick,worldId = FRONT),group))
                }
                6L -> press("unlock",FRONT)
                28L -> press("down",FRONT)
                40L -> press("returnhome",VAULT)
            }
            host.advance(Step(tick,1.0,"sim-tick"))
        }

        private fun digest(host: OfflineSandboxHost,tick: Long): ByteArray {
            val ctx = host.context
            assertEquals(tick,ctx.stepIndex)
            val state = ctx.currentStepState
            val worlds = assertNotNull(state.subWorlds)
            val front = worlds.getValue(FRONT)
            val flow = front.state.flowFields
            val pool = flow.pagePool
            assertTrue(pool.size in 0..512)
            when (tick) {
                CUT -> {
                    assertTrue(flow.fields.values.count { it.cost.count in 1..1023 } >= 2,"fields="+flow.fields.keys)
                    val view = ctx.observePlayer(ctx.world,"p1",FRONT)
                    assertTrue(view.markers.isNotEmpty())
                    assertTrue(view.buttons.map { it.id }.containsAll(listOf("unlock","down")))
                    val hero = front.state.units.getValue("hero")
                    val overlay = assertNotNull(front.state.slots.overlay(hero))
                    assertTrue("armorplate" in overlay.patches)
                    assertEquals(90,overlay.traits?.delay)
                    assertEquals(2.0,overlay.resources["fuel"])
                    assertEquals(17.0,state.global("p1","ore"))
                }
                29L -> {
                    assertTrue(front.sleeping)
                    assertTrue(flow.fields.isEmpty())
                    assertTrue(pool.size > 0)
                }
                41L -> {
                    assertFalse(front.sleeping)
                    assertTrue(worlds.getValue(VAULT).destroyed)
                }
                END -> {
                    val units = front.state.units
                    assertTrue(units.getValue("hero").health!! < 900.0)
                    for (lane in 0..1) assertTrue(units.getValue("lane$lane-0").position.x > 120.0)
                }
            }
            val sha = MessageDigest.getInstance("SHA-256")
            DataOutputStream(java.security.DigestOutputStream(OutputStream.nullOutputStream(),sha)).use {
                CheckpointWriter(it).writeWorld(ctx,host = host)
            }
            return sha.digest()
        }

        fun record() {
            OfflineSandboxHost(scenario(),false).use { host ->
                val recorder = ReplayRecorder(host,id)
                Files.newOutputStream(index).use { out ->
                    for (tick in 0L..END) {
                        step(host,tick)
                        recorder.committed()
                        out.write(digest(host,tick))
                        if (tick == CUT) {
                            val header = SaveSlotHeader(MatchSaveRepository.QUICK,SaveMatchMode.SKIRMISH,id.mapId,"Front",
                                CUT,(CUT+1)/60.0,"2",100L,id.engineVersion,id.contentHash,content.packages.map { it.id })
                            slots.save(header) { writeWorld(host.context,host = host) }
                        }
                    }
                }
                Files.write(tape,recorder.snapshot().withEmbeddedMapPackage(pkg).encode())
            }
        }

        fun verify() {
            DataInputStream(Files.newInputStream(root.resolve("slots/slot-1.sav"))).use {
                assertEquals(0x5257524553415645L,it.readLong())
                assertEquals(4,it.readInt())
            }
            val hashes = Files.readAllBytes(index)
            fun compare(host: OfflineSandboxHost,tick: Long,phase: String) {
                val start = tick.toInt()*32
                assertContentEquals(hashes.copyOfRange(start,start+32),digest(host,tick),"$phase $tick")
            }
            val rules = SaveRequirements(id.engineVersion,id.contentHash) { it == id.mapId }
            val loaded = slots.load(MatchSaveRepository.QUICK,rules) { readWorld(pkg,content.units) }
            assertNotNull(assertNotNull(loaded.value,loaded.status.toString()).host).use { host ->
                for (tick in CUT..END) {
                    if (tick > CUT) step(host,tick)
                    compare(host,tick,"load")
                }
            }
            val replay = ReplayTape.decode(Files.readAllBytes(tape))
            assertEquals(3,replay.header.formatVersion)
            ReplayDriver(replay,assertNotNull(replay.embeddedMapPackage()),content.units,-1L).use { driver ->
                val anchors = mutableListOf<ReplayHotAnchor>()
                for (tick in 0L..END) {
                    driver.advance()
                    compare(driver.host,tick,"replay")
                    if (tick == CUT || tick == 41L) anchors += assertNotNull(driver.captureHotAnchor())
                }
                assertTrue(driver.ended)
                driver.reopenAt(CUT+1,anchors).use { back ->
                    assertEquals(CUT,back.restoredFromHotAnchorStep)
                    compare(back.host,CUT+1,"back")
                    back.reopenAt(42L,anchors).use { forward ->
                        assertEquals(41L,forward.restoredFromHotAnchorStep)
                        for (tick in 42L..END) {
                            if (tick > 42) forward.advance()
                            compare(forward.host,tick,"forward")
                        }
                    }
                }
            }
        }
    }
}
