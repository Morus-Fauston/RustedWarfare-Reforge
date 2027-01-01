package com.rustedwarfare.reforge.core.sim.replay

import com.rustedwarfare.reforge.core.ai.BasicAiDifficulty
import com.rustedwarfare.reforge.core.ai.BasicSkirmishAiController
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointContinuityTest
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointWriter
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class EngP041001ReplayHeaderAndHotAnchorTest {
    @TempDir lateinit var temp: Path

    @Test
    fun lightweightHeaderScanSkipsFramesAndAnchorsAndRejectsCorruptInputs() {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val scene = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.units))
            .copy(unitDefinitions = pack.units)
        val id = ReplayIdentity("v0.11.15", "b".repeat(64), "scene:cross-sea-3v3")
        val tape = OfflineSandboxHost(scene).use { host ->
            val recorder = ReplayRecorder(host, id, interval = 10, seed = 4242L) {
                string("launch-marker")
                int(6)
            }
            for (step in 0L..25L) {
                host.advance(Step(step, 1.0, "sim-tick"), false)
                recorder.committed()
            }
            recorder.snapshot()
        }
        val rawBytes = tape.encode()
        val withMapBytes = tape.withEmbeddedMap(scene.map).encode()

        var streamBytesRead = 0L
        val countingStream = object : FilterInputStream(ByteArrayInputStream(rawBytes)) {
            override fun read(): Int = super.read().also { if (it >= 0) streamBytesRead++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) streamBytesRead += it }
        }
        val scanned = ReplayTape.scanHeader(countingStream, rawBytes.size.toLong())
        assertEquals(ReplayTape.FORMAT, scanned.formatVersion)
        assertEquals(id, scanned.identity)
        assertEquals(tape.terrainHash, scanned.terrainHash)
        assertEquals(4242L, scanned.seed)
        assertEquals(25L, scanned.lastStep)
        assertFalse(scanned.hasEmbeddedMap)
        assertEquals("launch-marker" to 6, scanned.readLaunch { string() to int() })
        // Must skip keyframe anchors and trailer rather than reading the entire file!
        assertTrue(streamBytesRead < rawBytes.size / 2L, "Expected prefix-only scan, read $streamBytesRead of ${rawBytes.size}")

        val file = temp.resolve("portable.rwrereplay")
        Files.write(file, withMapBytes)
        val scannedFile = ReplayTape.scanHeader(file)
        assertEquals(id, scannedFile.identity)
        assertTrue(scannedFile.hasEmbeddedMap)
        assertEquals(25L, scannedFile.lastStep)

        // Corrupt / truncated inputs cleanly fail without crash
        assertFailsWith<IllegalArgumentException> { ReplayTape.scanHeader(byteArrayOf(1, 2, 3, 4)) }
        assertFailsWith<IllegalArgumentException> { ReplayTape.scanHeader(rawBytes.copyOf(24)) }
        val badMagic = rawBytes.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        assertFailsWith<IllegalArgumentException> { ReplayTape.scanHeader(badMagic) }
        val wrongFormat = rawBytes.copyOf().also { it[11] = 1 }
        assertFailsWith<IllegalArgumentException> { ReplayTape.scanHeader(wrongFormat) }
    }

    @Test
    fun hotCheckpointExpansionIsBoundedByDeclaredSize() {
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.DeflaterOutputStream(out).use { it.write(ByteArray(4096)) }
        for (raw in listOf(1, 4095, 4097, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> {
                ReplayHotAnchor(1L, 0, out.toByteArray(), raw).open().use { it.readBytes() }
            }
        }
        assertEquals(4096, ReplayHotAnchor(1L, 0, out.toByteArray(), 4096).open().use { it.readBytes().size })
    }

    @Test
    fun hotAnchorRestoreAndForwardFastForwardAreBitIdenticalWithZeroRedundantObservations() {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val scene = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.units))
            .copy(unitDefinitions = pack.units)
        val id = ReplayIdentity("v0.11.15", "c".repeat(64), "coasts")
        val oracle = CheckpointContinuityTest()
        val truth = HashMap<Long, Map<String, String>>()

        val tape = OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            for (seat in scene.players.drop(1)) {
                ctx.registerAiController(ctx.world, seat.playerId, BasicSkirmishAiController(BasicAiDifficulty.NORMAL))
            }
            val recorder = ReplayRecorder(host, id, interval = 14_400)
            ctx.enableStepDiagnostics(ctx.world)
            for (step in 0L..80L) {
                if (step == 5L) {
                    assertIs<ActionResult.Accepted>(
                        ctx.submit(MoveAction("m5", "p1", "coast-7", Position(860.0, 220.0), ctx.world)),
                    )
                }
                val obs = host.advance(Step(step, 1.0, "sim-tick"))
                recorder.committed()
                if (step in setOf(20L, 40L, 60L, 75L, 80L)) {
                    truth[step] = oracle.domains(ctx, obs)
                }
            }
            recorder.snapshot()
        }

        val anchors = ArrayList<ReplayHotAnchor>()
        ReplayDriver(tape, scene.map, pack.units).use { driver ->
            for (step in 0L..60L) {
                driver.advance(materializeObservation = false)
                if (step == 20L || step == 40L || step == 60L) {
                    val anchor = assertNotNull(driver.captureHotAnchor())
                    assertTrue(anchor.compressedSize < anchor.rawSize)
                    anchors.add(anchor)
                }
            }
            // Seek backward to 45 using hot anchor @40 -> catch-up steps 41..44 perform zero Observation materializations!
            driver.reopenAt(45L, anchors).use { back ->
                assertEquals(40L, back.restoredFromHotAnchorStep)
                assertEquals(45L, back.currentStep)
                assertEquals(0L, back.host.context.materializedObservationCount, "Catch-up steps must perform zero Observation materializations")
                // Materialize step 45 explicitly, then fast-forward 46..75: intermediate 46..74 must add 0 materializations!
                back.host.context.observe().units
                val beforeMat = back.host.context.materializedObservationCount
                assertEquals(1L, beforeMat)
                back.host.context.enableStepDiagnostics(back.host.context.world)
                back.fastForwardTo(74L)
                assertEquals(beforeMat, back.host.context.materializedObservationCount, "Intermediate fast-forward steps must not materialize Observation")
                val obs75 = back.advance(materializeObservation = true)
                assertEquals(truth.getValue(75L), oracle.domains(back.host.context, obs75))
                back.fastForwardTo(79L)
                val obs80 = back.advance(materializeObservation = true)
                assertEquals(truth.getValue(80L), oracle.domains(back.host.context, obs80))
            }
        }
    }

    @Test
    fun hotAnchorRestoreMatchesContinuousPlaybackOnMultiWorldReplay() {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val base = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.units))
            .copy(unitDefinitions = pack.units)
        val subWorlds = listOf(
            ScenarioSubWorld("surface", base.map, wakeOnEnter = false, displayName = "Surface"),
            ScenarioSubWorld("underground", base.map, wakeOnEnter = false, displayName = "Underground"),
        )
        val remappedUnits = base.units.mapIndexed { idx, u ->
            u.copy(worldId = if (idx == base.units.lastIndex) "underground" else "surface")
        }
        val scene = base.copy(
            scenarioId = "mw-replay-test",
            units = remappedUnits,
            subWorlds = subWorlds,
            defaultWorldId = "surface",
        )
        val id = ReplayIdentity("v0.11.15", "d".repeat(64), "map:mw.map")
        val oracle = CheckpointContinuityTest()
        val truth = HashMap<Long, Map<String, String>>()
        val tape = OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            for (seat in scene.players.drop(1)) {
                ctx.registerAiController(ctx.world, seat.playerId, BasicSkirmishAiController(BasicAiDifficulty.NORMAL))
            }
            val recorder = ReplayRecorder(host, id, interval = 14_400)
            ctx.enableStepDiagnostics(ctx.world)
            for (step in 0L..40L) {
                if (step == 3L) {
                    assertIs<ActionResult.Accepted>(
                        ctx.submit(MoveAction("mw-m", "p1", "coast-7", Position(860.0, 220.0), ctx.world)),
                    )
                }
                val obs = host.advance(Step(step, 1.0, "sim-tick"))
                recorder.committed()
                if (step == 35L) truth[step] = oracle.domains(ctx, obs)
            }
            recorder.snapshot().withEmbeddedScenario(scene)
        }
        val pkg = assertNotNull(tape.embeddedMapPackage())
        ReplayDriver(tape, pkg, pack.units).use { driver ->
            var anchor20: ReplayHotAnchor? = null
            for (step in 0L..25L) {
                driver.advance(false)
                if (step == 20L) anchor20 = assertNotNull(driver.captureHotAnchor())
            }
            driver.reopenAt(34L, listOf(requireNotNull(anchor20))).use { restored ->
                assertEquals(20L, restored.restoredFromHotAnchorStep)
                assertEquals(0L, restored.host.context.materializedObservationCount)
                restored.host.context.enableStepDiagnostics(restored.host.context.world)
                val obs35 = restored.advance(materializeObservation = true)
                assertEquals(truth.getValue(35L), oracle.domains(restored.host.context, obs35))
            }
        }
    }
}
