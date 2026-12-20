package com.rustedwarfare.reforge.core.sim.checkpoint

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

class SaveEnvelopeTest {
    @TempDir lateinit var directory: Path
    private val slot = "slot-1"
    private val header = SaveSlotHeader(slot, SaveMatchMode.SKIRMISH, "ridge", "山脊", 60, 1.0,
        "1 vs 3", 1800000000000L, "v1.2.3", "a".repeat(64), listOf("base"))
    private val main get() = directory.resolve("$slot.sav")

    @Test fun narrowArraysKeepSignedExtremesAndRejectOversizedGrids() {
        val shorts = ShortArray(65536) { it.toShort() }
        val bytes = ByteArray(256) { it.toByte() }
        val out = ByteArrayOutputStream()
        CheckpointWriter(DataOutputStream(out)).apply { values(shorts); values(bytes) }
        assertEquals(8 + 2 * shorts.size + bytes.size, out.size())
        val input = DataInputStream(out.toByteArray().inputStream())
        CheckpointReader(input).apply {
            assertContentEquals(shorts, readShortArray())
            assertContentEquals(bytes, readByteArray())
        }
        assertEquals(-1, input.read())
        for (count in listOf(-1, 4_194_305, Int.MAX_VALUE)) {
            fun bad() = CheckpointReader(DataInputStream(ByteBuffer.allocate(4).putInt(count).array().inputStream()))
            assertFailsWith<IllegalArgumentException> { bad().readShortArray() }
            assertFailsWith<IllegalArgumentException> { bad().readByteArray() }
        }
    }

    @Test fun rawGridBitsSurviveCorrectionsAndOverflowAcrossRowEdges() {
        val random = java.util.Random(35)
        for ((width, height) in listOf(1 to 1, 1 to 64, 77 to 1, 67 to 73)) {
            fun floats() = FloatArray(width * height) { Float.fromBits(random.nextInt()) }
            val cost = floats()
            val x = floats()
            val y = floats()
            cost[0] = Float.fromBits(0x7fc00031)
            x[0] = -0f
            y[0] = Float.NEGATIVE_INFINITY
            val out = ByteArrayOutputStream()
            CheckpointWriter(DataOutputStream(out)).flowGrid(width, height, cost, x, y)
            val input = DataInputStream(out.toByteArray().inputStream())
            val grid = CheckpointReader(input).flowGrid(width, height)
            for ((a, b) in listOf(cost to grid.cost, x to grid.x, y to grid.y)) {
                assertContentEquals(a.map(Float::toRawBits), b.map(Float::toRawBits))
            }
            assertEquals(-1, input.read())
            val malformed = ByteBuffer.wrap(out.toByteArray()).putInt(cost.size * 4, cost.size).array()
            assertFailsWith<IllegalArgumentException> {
                CheckpointReader(DataInputStream(malformed.inputStream())).flowGrid(width, height)
            }
        }
    }

    @Test fun declaredLengthMustCloseAgainstTheSameHeaderBeforeReadingPayload() {
        MatchSaveRepository(directory).save(header) { int(42) }
        val bytes = Files.readAllBytes(main)
        val data = ByteBuffer.wrap(bytes)
        val offset = 16 + data.getInt(12)
        val length = data.getInt(offset)
        assertEquals(bytes.size - 56 - data.getInt(12), length)
        fun reject(specimen: ByteArray) {
            Files.write(main, specimen)
            for (keep in listOf(false, true)) {
                assertFailsWith<IllegalArgumentException> { SaveEnvelope.verify(main, slot, retainPayload = keep) }
            }
        }
        for (delta in listOf(1, -1)) reject(ByteBuffer.wrap(bytes.copyOf()).putInt(offset, length + delta).array())
        reject(bytes.copyOf(bytes.size - 1))
        reject(bytes + 0.toByte())
        Files.write(main, bytes.copyOf(18))
        assertFails { SaveEnvelope.verify(main, slot, retainPayload = false) }
    }

    @Test fun openHandleRemainsOnItsGenerationWhenAnotherFileTakesItsName() {
        val repository = MatchSaveRepository(directory)
        repository.save(header) { int(42) }
        FileChannel.open(main).use { generation ->
            Files.move(main, directory.resolve("first.sav"))
            repository.save(header.copy(stepIndex = 61)) { string("a different payload") }
            val (original, bytes) = SaveEnvelope.verify(generation, slot, retainPayload = true)
            assertEquals(header, original)
            assertEquals(42, SaveEnvelope.decode(assertNotNull(bytes)) { int() })
            assertEquals(61L, SaveEnvelope.scan(main, slot).stepIndex)
        }
    }

    @Test fun rotationStreamsBothChecksumsWithoutAllocatingThePayload() {
        val payload = ByteArray(512 shl 10).also { java.util.Random(47L).nextBytes(it) }
        MatchSaveRepository(directory).save(header) { repeat(4) { values(payload) } }
        assertTrue(Files.size(main) > 4 * payload.size)
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        fun checkOnly() {
            val result = SaveEnvelope.verify(main, slot, retainPayload = false)
            assertEquals(header, result.first)
            assertNull(result.second)
        }
        checkOnly()
        val start = bean.currentThreadAllocatedBytes
        checkOnly()
        val allocated = bean.currentThreadAllocatedBytes - start
        assertTrue(allocated in 1..262144L, "check-only bytes: $allocated")
        val bytes = Files.readAllBytes(main)
        for (offset in listOf(bytes.size / 2, bytes.size - 36, bytes.lastIndex)) {
            val damaged = bytes.copyOf()
            damaged[offset] = (damaged[offset].toInt() xor 1).toByte()
            Files.write(main, damaged)
            assertFailsWith<IllegalArgumentException> { checkOnly() }
        }
    }
}
