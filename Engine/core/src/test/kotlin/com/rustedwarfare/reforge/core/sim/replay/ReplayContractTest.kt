package com.rustedwarfare.reforge.core.sim.replay

import com.rustedwarfare.reforge.core.sim.checkpoint.*
import java.io.DataInputStream
import kotlin.test.*
import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*

class ReplayContractTest {
    @Test fun bufferedPrimitivesMatchTheWireAcrossDrainsAndInvalidStrings() {
        val bytes = java.io.ByteArrayOutputStream()
        val buffer = SaveEnvelope.PayloadBuffer(bytes, ByteArray(31))
        val fast = CheckpointWriter(java.io.DataOutputStream(buffer), buffer)
        val direct = java.io.ByteArrayOutputStream()
        val reference = java.io.DataOutputStream(direct)
        val random = kotlin.random.Random(383)
        for (i in 0..511) {
            val a = random.nextLong()
            val b = random.nextInt()
            val text = when (i % 4) {
                0 -> "x".repeat(i)
                1 -> "雪🌊"
                2 -> "a\u0000b"
                else -> ""
            }
            fast.long(a)
            fast.int(b)
            fast.boolean(i % 2 == 0)
            fast.string(text)
            reference.writeLong(a)
            reference.writeInt(b)
            reference.writeBoolean(i % 2 == 0)
            val utf = text.encodeToByteArray()
            reference.writeInt(utf.size)
            reference.write(utf)
        }
        buffer.drain()
        assertContentEquals(direct.toByteArray(), bytes.toByteArray())
        assertFails { fast.string("\ud800") }
        buffer.drain()
        assertEquals(direct.size(), bytes.size())
    }

    @Test fun repeatedAnchorsOwnTheirBytesAndReuseTheCompressionWorkspace() {
        val header = SaveSlotHeader("slot-1", SaveMatchMode.SKIRMISH, "coasts", "Coasts", 60, 1.0,
            "6", 0, "v1", "a".repeat(64), emptyList())
        val block = kotlin.random.Random(73).nextBytes(128 * 1024)
        val buffer = SaveEnvelope.AnchorBuffer()
        fun encode(size: Int) = buffer.encode(header) { block(block, size) }
        val first = encode(block.size)
        val expected = java.io.ByteArrayOutputStream()
        SaveEnvelope.write(expected, header) { block(block, block.size) }
        assertFails { buffer.encode(header) { error("aborted") } }
        val small = encode(1)
        assertTrue(small.size < first.size)
        assertContentEquals(expected.toByteArray(), first)
        assertContentEquals(first, encode(block.size))
    }

    @Test fun staleCapabilitiesAndUnknownActorsPreserveRejectionResults() {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val scene = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.units))
            .copy(unitDefinitions = pack.units)
        val gate = ReplayIdentity("v1", "a".repeat(64), "coasts")
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            val recorder = ReplayRecorder(host, gate)
            val click = Position(860.0, 220.0)
            val order = MoveAction("stale", "p1", "coast-7", click, ctx.world)
            fun rejection(result: ActionResult) = assertIs<ActionResult.Rejected>(result).error.code
            OfflineSandboxHost(scene).use { other ->
                val plan = assertNotNull(other.context.requestGroupMove("p1", listOf("coast-7", "coast-9"), click))
                assertEquals("stale-group-move", rejection(ctx.submitGroupMove(order, plan)))
                assertEquals("stale-world", rejection(ctx.submit(order.copy(actionId = "foreign", world = other.context.world))))
                assertEquals("unknown-actor", rejection(ctx.submit(order.copy(actionId = "blank", actorPlayerId = ""))))
            }
            val expected = host.advance(Step(0, 1.0, "sim-tick")).actionResults
            recorder.committed()
            val tape = ReplayTape.decode(recorder.snapshot().encode(), gate)
            assertEquals(3, tape.commandCount)
            ReplayDriver(tape, scene.map, pack.units).use { driver ->
                assertEquals(expected, driver.advance().actionResults)
                assertEquals(ctx.actionIds, driver.host.context.actionIds)
            }
        }
    }

    @Test fun sandboxRejectionTextDoesNotEnterAnchorsOrOpeningState() {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val scene = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.units))
        OfflineSandboxHost(scene, deploymentEnabled = true).use { host ->
            val secret = "private-directory-marker"
            val input = SandboxCommandRequest(1, host.context.world, host.generation, secret)
            assertEquals(SandboxCommandStatus.REJECTED, host.submit(input).status)
            val recorder = ReplayRecorder(host, ReplayIdentity("v1", "a".repeat(64), "coasts"), 1)
            host.advance(Step(0, 1.0, "sim-tick"))
            recorder.committed()
            val tape = recorder.snapshot()
            val save = tape.anchors.single().save
            val payload = SaveEnvelope.verify(save.inputStream(), save.size.toLong(), "slot-1", true).second!!
            val raw = java.util.zip.GZIPInputStream(payload.inputStream()).use { it.readBytes() }
            assertFalse(secret in raw.decodeToString())
            assertFalse(secret in tape.initial.decodeToString())
        }
    }

    @Test fun anchorWritesAcrossBlockBoundariesKeepTheExactCheckpointBytes() {
        val header = SaveSlotHeader("slot-1", SaveMatchMode.SKIRMISH, "coasts", "Coasts", 60, 1.0,
            "6", 0, "v1", "a".repeat(64), emptyList())
        val expected = java.io.ByteArrayOutputStream()
        val anchor = java.io.ByteArrayOutputStream()
        val pattern = ByteArray(65537) { (it * 37).toByte() }
        fun CheckpointWriter.values() {
            for (n in listOf(0, 7, 8191, 8192, 8193, 65537)) {
                int(n)
                block(pattern, n)
                repeat(2050) { boolean(it % 2 == 0); long(-it.toLong()) }
                string("地形")
            }
        }
        CheckpointWriter(java.io.DataOutputStream(expected)).values()
        SaveEnvelope.write(anchor, header) { values() }
        val payload = SaveEnvelope.verify(anchor.toByteArray().inputStream(), anchor.size().toLong(), "slot-1", true)
        val raw = java.util.zip.GZIPInputStream(assertNotNull(payload.second).inputStream()).use { it.readBytes() }
        assertContentEquals(expected.toByteArray(), raw)
    }

    @Test fun defaultAnchorsAreSpacedFourMinutesApartInSimulationTime() {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val scene = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.units))
            .copy(unitDefinitions = pack.units)
        OfflineSandboxHost(scene).use { host ->
            val recorder = ReplayRecorder(host, ReplayIdentity("v1", "a".repeat(64), "coasts"))
            for (step in listOf(0L, 3599L, 14398L, 14399L)) {
                host.advance(Step(step, 1.0, "sim-tick"))
                recorder.committed()
            }
            assertEquals(listOf(14399L), recorder.snapshot().keySteps)
        }
    }

    @Test fun anchorBetweenOrdersDoesNotSplitSharedGroupReferences() {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val scene = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.units))
            .copy(unitDefinitions = pack.units)
        val id = ReplayIdentity("v1", "a".repeat(64), "coasts")
        val oracle = CheckpointContinuityTest()
        for (reuse in listOf(false, true)) {
            val truth = mutableListOf<Map<String, String>>()
            val tape = OfflineSandboxHost(scene).use { host ->
                val ctx = host.context
                val recorder = ReplayRecorder(host, id, interval = 1)
                host.advance(Step(0, 1.0, "sim-tick"))
                ctx.enableStepDiagnostics(ctx.world)
                fun group(x: Double) = assertNotNull(ctx.requestFormationGroupMove("p1",
                    mapOf("coast-7" to Position(x, 200.0), "coast-9" to Position(x, 240.0)), Position(x, 220.0)))
                val first = group(860.0)
                val second = if (reuse) first else group(900.0)
                assertIs<ActionResult.Accepted>(ctx.submitGroupMove(
                    MoveAction("first", "p1", "coast-7", first.click, ctx.world), first))
                recorder.committed()
                assertIs<ActionResult.Accepted>(ctx.submitGroupMove(
                    MoveAction("second", "p1", "coast-9", second.click, ctx.world), second))
                for (step in 1L..3L) {
                    truth += oracle.domains(ctx, host.advance(Step(step, 1.0, "sim-tick")))
                }
                ReplayTape.decode(recorder.snapshot().encode(), id)
            }
            assertEquals(1, tape.anchors.single().offset)
            for (start in listOf(-1L, 0L, 1L)) ReplayDriver(tape, scene.map, pack.units, start).use { driver ->
                if (start == -1L) driver.advance()
                val ctx = driver.host.context
                ctx.enableStepDiagnostics(ctx.world)
                for (i in maxOf(0, start.toInt())..truth.lastIndex) {
                    assertEquals(truth[i], oracle.domains(ctx, driver.advance()), "reuse=$reuse start=$start i=$i")
                }
            }
        }
    }

    @Test fun terminalCommandsAfterLastCommitAreAppliedEvenOnTheFinalAnchor() {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val scene = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.units))
            .copy(unitDefinitions = pack.units)
        val id = ReplayIdentity("v1", "a".repeat(64), "coasts")
        val tape = OfflineSandboxHost(scene).use { host ->
            val recorder = ReplayRecorder(host, id, 1)
            host.advance(Step(0, 1.0, "sim-tick"))
            recorder.committed()
            val ctx = host.context
            assertIs<ActionResult.Accepted>(ctx.submit(SurrenderAction("leave", "p1", ctx.world)))
            recorder.snapshot()
        }
        assertEquals(listOf(0L), tape.commandSteps("surrender"))
        for (start in listOf(-1L, 0L)) ReplayDriver(tape, scene.map, pack.units, start).use { driver ->
            if (start < 0) driver.advance()
            assertTrue(driver.ended)
            assertEquals(1L, driver.nextStep)
            assertTrue("leave" in driver.host.context.actionIds)
        }
    }

    @Test fun idleRecorderAllocatesNothingBetweenKeyframes() {
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        bean.isThreadAllocatedMemoryEnabled = true
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val scene = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.units))
        OfflineSandboxHost(scene).use { host ->
            val recorder = ReplayRecorder(host, ReplayIdentity("v1", "a".repeat(64), "coasts"))
            host.advance(Step(0, 1.0, "sim-tick"), false)
            fun measure(): Long {
                val start = bean.currentThreadAllocatedBytes
                repeat(100_000) { recorder.committed() }
                return bean.currentThreadAllocatedBytes - start
            }
            repeat(4) { measure() }
            val bytes = List(5) { measure() }
            println("idle replay hook, 100000 calls per run: $bytes bytes")
            assertEquals(0L, bytes.sorted()[2])
            assertEquals(0, recorder.snapshot().commandCount)
        }
    }

    @Test fun replayStartsAtZeroAndSeeksToACommittedAnchor() {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val base = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.units))
        val scene = base.copy(unitDefinitions = pack.units, units = base.units.map {
            if (it.unitId == "coast-11") it.copy(position = Position(1150.0, 270.0)) else it
        })
        val gate = ReplayIdentity("v1", "a".repeat(64), "coasts")
        fun accepted(result: ActionResult) { assertIs<ActionResult.Accepted>(result, result.toString()) }
        val truth = mutableListOf<Map<String, String>>()
        val oracle = CheckpointContinuityTest()
        val bytes = OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            for (seat in scene.players.drop(1)) {
                ctx.registerAiController(ctx.world, seat.playerId, BasicSkirmishAiController(BasicAiDifficulty.NORMAL))
            }
            val recorder = ReplayRecorder(host, gate, interval = 24)
            ctx.enableStepDiagnostics(ctx.world)
            var unloaded = false
            for (step in 0L..54L) {
                if (step == 0L) accepted(ctx.submit(LoadAction("board", "p1", "coast-11", "coast-6", LoadDirection.INTO, ctx.world)))
                if (step == 3L) {
                    assertIs<ActionResult.Rejected>(ctx.submit(MoveAction("reject", "p1", "ghost", Position(900.0, 200.0), ctx.world)))
                    accepted(ctx.submit(ProduceAction("make", "p1", "coast-2", "c_tank", "a".repeat(32), ctx.world)))
                    accepted(ctx.submit(BuildAction("build", "p1", "coast-1", "extractorT1",
                        Position(970.0, 270.0), "b".repeat(32), ctx.world)))
                }
                if (step == 1L || step == 32L) {
                    val slots = mapOf("coast-7" to Position(860.0, 200.0), "coast-9" to Position(860.0, 240.0))
                    val group = assertNotNull(ctx.requestFormationGroupMove("p1", slots, Position(860.0, 220.0)))
                    for (unit in slots.keys) assertIs<ActionResult.Accepted>(ctx.submitGroupMove(
                        MoveAction("move-$step-$unit", "p1", unit, group.click, ctx.world), group))
                }
                val view = host.advance(Step(step, 1.0, "sim-tick"))
                recorder.committed()
                truth += oracle.domains(ctx, view)
                // A rendering client checks this only at a publication boundary.
                if (!unloaded && step >= 31 && step % 4 == 3L &&
                    ctx.observePlayer(ctx.world, "p1").units.single { it.unitId == "coast-6" }.transport?.canUnload == true) {
                    accepted(ctx.submit(UnloadAction("disembark", "p1", "coast-6", true, ctx.world)))
                    unloaded = true
                }
            }
            recorder.snapshot().encode()
        }
        val tape = ReplayTape.decode(bytes, gate)
        val portable = ReplayTape.decode(tape.withEmbeddedMap(scene.map).encode(), gate)
        assertNull(tape.embeddedMap())
        val embedded = assertNotNull(portable.embeddedMap())
        ReplayDriver(portable, embedded, pack.units, 29).use { driver ->
            driver.host.context.enableStepDiagnostics(driver.host.context.world)
            assertEquals(truth[30], oracle.domains(driver.host.context, driver.advance()))
        }
        assertEquals(listOf(23L, 47L), tape.keySteps)
        assertEquals(9, tape.commandCount)
        assertEquals(31L, tape.commandSteps("unload").single())
        val forged = tape.frames.first()
        fun invalid(kind: String, body: ByteArray) {
            val changed = ReplayTape(gate, tape.terrainHash, tape.seed, tape.lastStep, byteArrayOf(), tape.initial,
                listOf(ReplayFrame(forged.step, forged.seat, kind, body)), emptyList()).encode()
            assertFailsWith<IllegalArgumentException> {
                ReplayDriver(ReplayTape.decode(changed, gate), scene.map, pack.units, 2).close()
            }
            if (kind == forged.kind) {
                ReplayDriver(ReplayTape.decode(changed, gate), scene.map, pack.units).use { driver ->
                    assertFailsWith<IllegalArgumentException> { driver.advance() }
                    assertFailsWith<IllegalStateException> { driver.advance() }
                }
            }
        }
        invalid("custom.未知", forged.payload)
        invalid(forged.kind, forged.payload.copyOf(3))
        invalid(forged.kind, forged.payload + 1.toByte())
        for (start in listOf(-1L, 29L)) {
            ReplayDriver(tape, scene.map, pack.units, start).use { driver ->
                val ctx = driver.host.context
                ctx.enableStepDiagnostics(ctx.world)
                assertEquals(start + 1, driver.nextStep)
                for (step in start + 1..54L) {
                    val actual = oracle.domains(ctx, driver.advance())
                    assertEquals(10, actual.size)
                    assertEquals(emptyList(), actual.keys.filter { actual[it] != truth[step.toInt()][it] }, "step $step")
                }
                assertIs<ActionResult.Rejected>(ctx.submit(MoveAction("deny", "p1", "coast-7", Position(860.0, 200.0), ctx.world)))
            }
        }
        assertFailsWith<IllegalArgumentException> { ReplayTape.decode(bytes, gate.copy(engineVersion = "wrong")) }
        assertFailsWith<IllegalArgumentException> { ReplayTape.decode(bytes, gate.copy(contentHash = "0".repeat(64))) }
        assertFailsWith<IllegalArgumentException> { ReplayTape.decode(bytes.copyOf(bytes.size - 1), gate) }
        bytes[bytes.lastIndex]++
        assertFailsWith<IllegalArgumentException> { ReplayTape.decode(bytes, gate) }
    }

    @Test fun invalidChunkLengthsAndEnumOrdinalsFailBeforeAllocation() {
        val source = CheckpointReader(DataInputStream(ByteArray(8) { 127 }.inputStream()))
        assertFailsWith<IllegalArgumentException> { source.chunkFlags(2) }
        assertFailsWith<IllegalArgumentException> { source.ordinal(SaveMatchMode.entries) }
    }

    @Test fun nonExistingReferencesAreFormatErrors() {
        val source = CheckpointReader(DataInputStream(ByteArray(4).inputStream()))
        assertFailsWith<IllegalArgumentException> { source.references<String>().read { "unexpected" } }
    }
}
