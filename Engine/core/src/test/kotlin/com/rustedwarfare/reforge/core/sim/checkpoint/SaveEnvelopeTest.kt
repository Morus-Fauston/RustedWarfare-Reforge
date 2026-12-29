package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.navigation.*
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

    @Test fun rawGridBitsSurvivePageEdgesAndInvalidIndicesAreRejected() {
        val random = java.util.Random(35)
        for ((width, height) in listOf(1 to 1, 1 to 64, 77 to 1, 67 to 73)) {
            val grid = FlowPages(width, height, FlowPagePool())
            for (i in 0 until width * height) {
                grid[i] = Float.fromBits(random.nextInt())
                grid.putPacked(i, random.nextInt().toShort())
            }
            grid[0] = Float.fromBits(0x7fc00031)
            grid.penalty[0] = 7
            grid.reused[width * height - 1] = true
            val out = ByteArrayOutputStream()
            CheckpointWriter(DataOutputStream(out)).flowGrid(grid, true, true)
            fun decode(input: DataInputStream) =
                CheckpointReader(input).flowGrid(width, height, FlowPagePool(), true, true)
            val input = DataInputStream(out.toByteArray().inputStream())
            val copy = decode(input)
            for (i in 0 until width * height) {
                assertEquals(grid[i].toRawBits(), copy[i].toRawBits())
                assertEquals(grid.packed(i), copy.packed(i))
                assertEquals(grid.penalty[i], copy.penalty[i])
                assertEquals(grid.reused[i], copy.reused[i])
            }
            assertEquals(-1, input.read())
            for (invalid in listOf(-1, grid.pages.size, Int.MAX_VALUE)) {
                val malformed = ByteBuffer.wrap(out.toByteArray()).putInt(4, invalid).array()
                assertFailsWith<IllegalArgumentException> { decode(DataInputStream(malformed.inputStream())) }
            }
            if (grid.count > 1) {
                val malformed = ByteBuffer.wrap(out.toByteArray())
                // Count, page index, costs, paired codes, penalty count, one penalty, bitmap.
                malformed.putInt(8 + 6144 + 4 + 4 + 128, 0)
                assertFailsWith<IllegalArgumentException> { decode(DataInputStream(malformed.array().inputStream())) }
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
