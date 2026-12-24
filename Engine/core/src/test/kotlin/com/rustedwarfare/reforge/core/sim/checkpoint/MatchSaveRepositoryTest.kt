package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

class MatchSaveRepositoryTest {
    @TempDir lateinit var directory: Path
    private val header = SaveSlotHeader("slot-1", SaveMatchMode.SKIRMISH, "ridge", "山脊", 60, 1.0,
        "1 vs 3", 1800000000000L, "v1.2.3", "a".repeat(64), listOf("base", "extra"))
    private val rules = SaveRequirements(header.engineVersion, header.contentDigestSha256) { it == "ridge" }
    private val saves get() = MatchSaveRepository(directory)

    @Test fun preservesBitsAndIdentityAcrossDiskAndListsNineSlots() {
        val bits = listOf(-0.0, Double.MIN_VALUE, Math.PI, Double.fromBits(0x7ff8000000001234))
        val pair = listOf("ship")
        saves.save(header) {
            list(bits) { double(it) }
            float(Float.fromBits(0x7fc01234))
            val ids = references<List<String>>()
            list(listOf(pair, pair, pair.toMutableList())) { ids.write(it) { list(it) { string(it) } } }
        }
        val entries = saves.scan(rules)
        assertEquals(listOf("autosave") + (1..8).map { "slot-$it" }, entries.map { it.slotId })
        assertEquals(header, entries[1].header)
        assertEquals(8, entries.count { it.empty })
        val loaded = saves.load("slot-1", rules) {
            assertEquals(bits.map { it.toRawBits() }, list { double().toRawBits() })
            assertEquals(0x7fc01234, float().toRawBits())
            val ids = references<List<String>>()
            list { ids.read { list { string() } } }
        }
        val groups = assertNotNull(loaded.value)
        assertSame(groups[0], groups[1])
        assertNotSame(groups[1], groups[2])
        assertEquals(pair, groups[2])
    }

    private val main get() = directory.resolve("slot-1.sav")
    private val backup get() = directory.resolve("slot-1.sav.bak")

    @Test fun interruptionAndBadPrimaryNeverReplaceLastGoodCopy() {
        saves.save(header) { int(60) }
        val first = Files.readAllBytes(main)
        saves.save(header.copy(stepIndex = 90)) { int(90) }
        val second = Files.readAllBytes(main)
        assertContentEquals(first, Files.readAllBytes(backup))
        assertFailsWith<java.io.IOException> {
            saves.save(header) { int(42); throw java.io.IOException("short write") }
        }
        assertFalse(Files.exists(directory.resolve("slot-1.sav.tmp")))
        assertContentEquals(second, Files.readAllBytes(main))
        assertContentEquals(first, Files.readAllBytes(backup))
        for (damaged in listOf(second.copyOf(13), second.clone().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })) {
            Files.write(main, damaged)
            val loaded = saves.load(header.slotId, rules) { int() }
            assertTrue(loaded.recoveredFromBackup)
            assertEquals(60L, loaded.stepIndex)
            assertEquals(60, loaded.value)
            if (damaged.size == 13) {
                val slot = saves.scan(rules)[1]
                assertTrue(slot.backupFallbackAvailable)
                assertEquals(header, slot.header)
            }
        }
        Files.write(main, second.clone().also { it[16] = 0xff.toByte() })
        assertTrue(saves.scan(rules)[1].backupFallbackAvailable)
        saves.save(header.copy(stepIndex = 120)) { int(120) }
        assertContentEquals(first, Files.readAllBytes(backup))
        Files.write(main, byteArrayOf())
        Files.write(backup, byteArrayOf())
        assertEquals(SaveCompatibilityStatus.CORRUPTED, saves.load(header.slotId, rules) { int() }.status)
        saves.delete(header.slotId)
        assertTrue(saves.scan(rules).all { it.empty })
        assertFailsWith<IllegalArgumentException> { saves.delete("../slot-1") }
        assertFailsWith<IllegalArgumentException> { saves.save(header.copy(slotId = "../slot-1")) {} }
        assertFailsWith<IllegalArgumentException> { saves.save(header.copy(slotId = "autosave")) {} }
        saves.autosave(header.copy(slotId = "autosave")) { int(7) }
        assertEquals(7, saves.load("autosave", rules) { int() }.value)
    }

    @Test fun headerScanSkipsGzipAndLoadChecksBothSignatures() {
        saves.save(header) { int(42) }
        val bytes = Files.readAllBytes(main)
        val data = java.nio.ByteBuffer.wrap(bytes)
        assertEquals("RWRESAVE", String(bytes, 0, 8, Charsets.US_ASCII))
        assertEquals(3, data.getInt(8))
        val legacyV2 = bytes.copyOf().also { java.nio.ByteBuffer.wrap(it).putInt(8, 2) }
        val legacyCrc = java.util.zip.CRC32().apply { update(legacyV2, 0, legacyV2.size - 36) }.value.toInt()
        java.nio.ByteBuffer.wrap(legacyV2).putInt(legacyV2.size - 36, legacyCrc)
        java.security.MessageDigest.getInstance("SHA-256").digest(legacyV2.copyOf(legacyV2.size - 32)).copyInto(legacyV2, legacyV2.size - 32)
        Files.write(main, legacyV2)
        assertEquals(SaveCompatibilityStatus.ENGINE_VERSION_MISMATCH, saves.load(header.slotId, rules) { int() }.status)
        Files.write(main, bytes)
        val start = 20 + data.getInt(12)
        assertEquals(0x1f8b, data.getShort(start).toInt())
        val crc = java.util.zip.CRC32().apply { update(bytes, 0, bytes.size - 36) }
        assertEquals(crc.value.toInt(), data.getInt(bytes.size - 36))
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        assertContentEquals(sha.digest(bytes.copyOf(bytes.size - 32)), bytes.takeLast(32).toByteArray())
        fun rejected() {
            Files.write(main, bytes)
            assertEquals(SaveCompatibilityStatus.CORRUPTED, saves.load(header.slotId, rules) { int() }.status)
        }
        data.putInt(bytes.size - 36, crc.value.toInt() xor 1)
        sha.digest(bytes.copyOf(bytes.size - 32)).copyInto(bytes, bytes.size - 32)
        rejected()
        data.putInt(start, 0)
        rejected()
        assertEquals(header, saves.scan(rules)[1].header)
        data.putInt(12, Int.MAX_VALUE)
        rejected()
        assertEquals(SaveCompatibilityStatus.CORRUPTED, saves.scan(rules)[1].status)
    }

    @Test fun incompatibleMainCannotLoadAnOlderCompatibleBackup() {
        fun rejected(current: SaveRequirements, reason: SaveCompatibilityStatus) {
            assertEquals(reason, saves.scan(current)[1].status)
            val result = saves.load(header.slotId, current) { fail("decoder should not run") }
            assertEquals(reason, result.status)
        }
        saves.save(header) { int(1) }
        saves.save(header.copy(engineVersion = "v1.2.4")) { int(2) }
        rejected(rules, SaveCompatibilityStatus.ENGINE_VERSION_MISMATCH)
        saves.save(header) { int(3) }
        rejected(rules.copy(mapAvailable = { false }), SaveCompatibilityStatus.MAP_MISSING)
        fun pack(id: String, hash: String = "b") = LoadedContentPack(directory, directory.resolve(id), id, id,
            emptyMap(), listOf(ContentSourceIdentity(directory.resolve("$id.json"), 10, hash.repeat(64))))
        fun content(vararg packs: LoadedContentPack) = LoadedContentSet(packs.toList(), emptyMap(), emptyMap(), emptyList())
        val base = pack("base")
        val extra = pack("extra")
        val saved = content(base, extra)
        saves.save(header.copy(contentDigestSha256 = saved.fingerprint)) { int(4) }
        for (changed in listOf(content(extra, base), content(base), content(base, pack("extra", "c")))) {
            rejected(SaveRequirements(header.engineVersion, changed) { true }, SaveCompatibilityStatus.CONTENT_PACK_MISMATCH)
        }
        val bytes = Files.readAllBytes(main)
        val data = java.nio.ByteBuffer.wrap(bytes).putInt(8, 1)
        val crc = java.util.zip.CRC32().apply { update(bytes, 0, bytes.size - 36) }
        data.putInt(bytes.size - 36, crc.value.toInt())
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes.copyOf(bytes.size - 32))
            .copyInto(bytes, bytes.size - 32)
        Files.write(main, bytes)
        val previous = Files.readAllBytes(backup)
        rejected(rules, SaveCompatibilityStatus.ENGINE_VERSION_MISMATCH)
        assertFalse(saves.scan(rules)[1].backupFallbackAvailable)
        saves.save(header) { int(5) }
        assertContentEquals(previous, Files.readAllBytes(backup))
        assertEquals(5, saves.load(header.slotId, rules) { int() }.value)
    }

    @Test fun rejectsUnboundedCountsAndDanglingReferences() {
        saves.save(header) { int(Int.MAX_VALUE) }
        assertEquals(SaveCompatibilityStatus.CORRUPTED, saves.load(header.slotId, rules) { list { int() } }.status)
        assertEquals(SaveCompatibilityStatus.CORRUPTED, saves.load(header.slotId, rules) { string() }.status)
        assertEquals(SaveCompatibilityStatus.CORRUPTED, saves.load(header.slotId, rules) {
            references<String>().read { string() }
        }.status)
    }

    @Test fun rollbackAfterFinalRenameFailureRestoresBothGenerations() {
        saves.save(header) { int(60) }
        saves.save(header.copy(stepIndex = 1238, simSeconds = 1238.0 / 60)) { int(1238) }
        val previous = Files.readAllBytes(backup)
        val latest = Files.readAllBytes(main)
        val broken = MatchSaveRepository(directory) { _, target ->
            assertEquals(main, target)
            assertContentEquals(latest, Files.readAllBytes(backup))
            throw java.io.IOException("failed to publish")
        }
        assertFailsWith<java.io.IOException> { broken.save(header) { int(2) } }
        assertContentEquals(latest, Files.readAllBytes(main))
        assertContentEquals(previous, Files.readAllBytes(backup))
        assertFalse(Files.exists(directory.resolve("slot-1.sav.tmp")))
    }

    @Test fun secondWriterCannotDeleteAnActiveTemporaryFile() {
        saves.save(header) {
            assertFailsWith<java.nio.channels.OverlappingFileLockException> { saves.delete(header.slotId) }
            assertFailsWith<java.nio.channels.OverlappingFileLockException> { saves.save(header) { int(2) } }
            int(1)
        }
        assertEquals(1, saves.load(header.slotId, rules) { int() }.value)
    }

}
