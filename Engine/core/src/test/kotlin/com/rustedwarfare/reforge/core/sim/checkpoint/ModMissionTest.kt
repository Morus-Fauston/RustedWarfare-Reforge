package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.replay.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import org.junit.jupiter.api.io.TempDir
import java.io.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.*

class ModMissionTest {
    @TempDir lateinit var directory: Path

    private class Mission(fixture: Path, stage: Path) {
        val manifest = ManagedArchive.extract(fixture.resolve("relay.rwmod"), Files.createDirectory(stage))
        val report = ContentLoader.diagnoseContentPacks(listOf(manifest))
        val content = assertNotNull(report.content, report.issues.toString())
        val pack = content.packages.single()
        val info = assertNotNull(pack.modInfo)
        val pkg = when (val result = ContentLoader.loadMapPackage(info.maps.single())) {
            is ContentResult.Success -> result.value
            is ContentResult.Failure -> error(result.error.describe())
        }
        val units = pkg.defaultSubWorld.map.startingUnits.mapIndexed { i, u ->
            UnitSpawn("u$i", if (u.team == "0") "p1" else "p2", u.unitType, Position(u.worldX, u.worldY), 0.0, worldId = "main")
        }
        val scenario = Scenario.fromMapPackage(
            "relay", pkg, pack.units, listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)), units,
            CoordinateModel("screen-plane", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("fixed-sim-tick", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(6.0, 6.0), combatContract = CombatContract(123, -1, units.indices.associate { "u$it" to it + 1L }, 13L),
            economyContract = EconomyContract(mapOf("p1" to 1500L, "p2" to 1500L)),
            matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX),
        )

        init {
            assertContentEquals(Files.readAllBytes(fixture.resolve("relay.tmx")), Files.readAllBytes(info.maps.single()))
            assertEquals(PackCompatibility.PERFECT, report.compatibility)
            assertNotNull(pkg.compiledScript)
            assertTrue(com.rustedwarfare.reforge.core.sim.text.SubWorldTextDisplayTable
                .staticEntriesFromMap(pkg.defaultSubWorld.map).isEmpty(), "Trigger labels must not be visible before activation")
            assertEquals(12, units.size)
            assertTrue(info.exclusiveMusic && Files.size(info.tracks.single()) > 1000L)
            assertTrue(pack.units.getValue("lance").isPickableStartingUnit)
            assertNotNull(pack.units.getValue("lance").attachmentLayout)
            assertEquals(3.0, pack.units.getValue("lance").projectileTable.getValue("1").damageModifiers.piercing)
            assertEquals(ArmorProfile(8.0, 2.0), pack.units.getValue("lance").durability?.armor)
            assertTrue(pack.units.getValue("dock").placementRules.isNotEmpty())
            assertTrue(pack.units.getValue("dock").buildOptions.isNotEmpty())
        }
    }

    companion object {
        private const val MAP = "tmx:relay.tmx"
        private const val ENGINE = "test"
        private const val CUT = 67L
        private const val END = 132L

        @JvmStatic fun main(args: Array<String>) {
            val root = Path.of(args[0])
            val mission = Mission(Path.of(args[1]), root.resolve("child"))
            val digest = mission.content.fingerprint
            OfflineSandboxHost(mission.scenario, false).use { host ->
                val recording = ReplayRecorder(host, ReplayIdentity(ENGINE, digest, MAP), interval = 120)
                for (tick in 0L..END) {
                    host.advance(Step(tick, 1.0, "sim-tick"))
                    recording.committed()
                    if (tick == CUT) {
                        val header = SaveSlotHeader(MatchSaveRepository.QUICK, SaveMatchMode.SKIRMISH, MAP, "Relay", CUT,
                            (CUT + 1) / 60.0, "2", 100L, ENGINE, digest, listOf(mission.pack.id))
                        MatchSaveRepository(root.resolve("saves")).save(header) { writeWorld(host.context, host = host) }
                    }
                }
                Files.write(root.resolve("relay.rwrereplay"), recording.snapshot().withEmbeddedScenario(mission.scenario).encode())
            }
        }
    }

    private fun record(fixture: Path) {
        val java = File(System.getProperty("java.home"), if (File.separatorChar == '/') "bin/java" else "bin/java.exe")
        val classpath = generateSequence(javaClass.classLoader) { it.parent }.filterIsInstance<java.net.URLClassLoader>()
            .flatMap { it.urLs.asSequence() }.filter { it.protocol == "file" }.map { File(it.toURI()).path }
            .distinct().joinToString(File.pathSeparator).ifBlank { System.getProperty("java.class.path") }
        val log = directory.resolve("record.log").toFile()
        val proc = ProcessBuilder(java.absolutePath, "-Xmx512m", "-cp", classpath, javaClass.name, directory.toString(),
            fixture.toString()).redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue(proc.waitFor(180, TimeUnit.SECONDS))
            assertEquals(0, proc.exitValue(), log.readText().takeLast(3000))
        } finally {
            if (proc.isAlive) proc.destroyForcibly().waitFor()
        }
    }

    private fun snapshot(host: OfflineSandboxHost) = ByteArrayOutputStream().also { out ->
        DataOutputStream(out).use { CheckpointWriter(it).writeWorld(host.context, host = host) }
    }.toByteArray()

    @Test fun missionSurvivesProcessAndReplaySeek() {
        val fixture = (System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs"))
            .resolve("mod-mission").toRealPath()
        val mission = Mission(fixture, directory.resolve("local"))
        val expected = mutableMapOf<Long, ByteArray>()
        OfflineSandboxHost(mission.scenario, false).use { host ->
            for (tick in 0L..END) {
                host.advance(Step(tick, 1.0, "sim-tick"))
                expected[tick] = snapshot(host)
                if (tick == CUT) {
                    val state = host.context.currentStepState
                    val arena = state.subWorlds?.get("main")?.state ?: state
                    val overlay = assertNotNull(arena.slots.overlay(arena.units.getValue("u1")))
                    assertEquals(1500.0, overlay.stats.maxHp)
                    assertTrue("hot" in overlay.tags)
                    assertTrue((overlay.memory["charge"] as UnitMemory.Number).value > 1)
                    assertEquals(9.0, overlay.resources["fuel"])
                    assertTrue(state.global("p1", "ore") > 37.0)
                    check(state.nextCameraCueSeq > 1) { "credits=${state.productionLedger?.balances}, tags=${state.modBus?.teamTags}" }
                    assertTrue(state.dynamicRules.isAiDisabled("p2", false))
                }
            }
            assertEquals(1551L, host.context.currentStepState.productionLedger!!.balances["p1"])
        }

        record(fixture)
        val saves = directory.resolve("saves")
        DataInputStream(Files.newInputStream(saves.resolve("slot-1.sav"))).use {
            assertEquals(0x5257524553415645L, it.readLong())
            assertEquals(4, it.readInt())
        }
        val rules = SaveRequirements(ENGINE, mission.content) { it == MAP }
        val load = MatchSaveRepository(saves).load(MatchSaveRepository.QUICK, rules) { readWorld(mission.pkg, mission.pack.units) }
        assertNotNull(assertNotNull(load.value, load.status.toString()).host).use { host ->
            for (tick in CUT..END) {
                if (tick > CUT) host.advance(Step(tick, 1.0, "sim-tick"))
                assertContentEquals(expected.getValue(tick), snapshot(host), "save $tick")
            }
        }
        // Seek publishes only the target frame, with all events since the last publication.
        val catchUp = OfflineSandboxHost(mission.scenario, false).use { host ->
            for (tick in 0L..71L) host.advance(Step(tick, 1.0, "sim-tick"), materializeObservation = tick == 71L)
            snapshot(host)
        }
        val tape = ReplayTape.decode(Files.readAllBytes(directory.resolve("relay.rwrereplay")))
        assertEquals(3, tape.header.formatVersion)
        ReplayDriver(tape, assertNotNull(tape.embeddedMapPackage()), mission.pack.units, targetStep = -1L).use { base ->
            base.reopenAt(targetStep = 85L, collectHotAnchorInterval = 60L).use { playback ->
                playback.reopenAt(targetStep = 71L, hotAnchors = playback.capturedHotAnchors).use { hot ->
                    assertEquals(59L, hot.restoredFromHotAnchorStep)
                    for (tick in 71L..END) {
                        if (tick > 71) hot.advance()
                        assertContentEquals(if (tick == 71L) catchUp else expected.getValue(tick), snapshot(hot.host), "seek $tick")
                    }
                    assertTrue(hot.ended)
                }
            }
        }
    }
}
