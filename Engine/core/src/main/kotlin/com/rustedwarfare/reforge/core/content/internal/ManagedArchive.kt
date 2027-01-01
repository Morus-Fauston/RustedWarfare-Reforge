package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.content.internal.LegacyRwModCompatibilityDelegate
import java.io.RandomAccessFile
import java.util.zip.Inflater
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.zip.CRC32
import java.util.zip.ZipInputStream

/** Classic single-disk ZIP only. The caller owns a fresh, private, empty staging directory. */
object ManagedArchive {
    const val DEFAULT_PACK_MAX_ENTRIES: Int = 4096
    const val DEFAULT_PACK_MAX_BYTES: Long = 128L * 1024 * 1024
    const val MOD_MAX_ENTRIES = 16384
    const val MOD_MAX_BYTES = 512L * 1024 * 1024
    private fun isMod(path: Path) = LegacyRwModCompatibilityDelegate.isArchive(path)
    const val MAP_PACKAGE_MAX_ENTRIES: Int = 2048
    const val MAP_PACKAGE_MAX_BYTES: Long = 64L * 1024 * 1024

    val PACK_MANIFEST_NAMES: List<String> = listOf("pack.json", "pack.hjson")
    val MAP_MANIFEST_NAMES: List<String> = listOf("map.json")

    private val devices = Regex("""(?i)CON|PRN|AUX|NUL|(?:COM|LPT)[0-9¹²³]""")

    fun checkName(name: String) {
        require(name.length in 1..180 && name.last() !in " ." &&
            name.none { it.isISOControl() || it in """/\:*?"<>|""" } &&
            !devices.matches(name.substringBefore('.').trimEnd()))
    }

    fun extract(
        archive: Path,
        stage: Path,
        maxEntries: Int = if (isMod(archive)) MOD_MAX_ENTRIES else DEFAULT_PACK_MAX_ENTRIES,
        maxBytes: Long = if (isMod(archive)) MOD_MAX_BYTES else DEFAULT_PACK_MAX_BYTES,
        manifestNames: List<String> = PACK_MANIFEST_NAMES,
    ): Path {
        require(manifestNames.isNotEmpty() && manifestNames.all { it.isNotBlank() && '/' !in it && '\\' !in it })
        require(Files.isDirectory(stage, NOFOLLOW_LINKS) && stage.toRealPath() == stage)
        require(Files.newDirectoryStream(stage).use { !it.iterator().hasNext() })
        if (isMod(archive) && manifestNames == PACK_MANIFEST_NAMES) {
            return RandomAccessFile(archive.toFile(), "r").use { file ->
                extractMod(file, stage, directory(file, minOf(MOD_MAX_ENTRIES, maxEntries), minOf(MOD_MAX_BYTES, maxBytes), true))
            }
        }
        val records = RandomAccessFile(archive.toFile(), "r").use {
            directory(it, minOf(maxEntries, DEFAULT_PACK_MAX_ENTRIES), minOf(maxBytes, DEFAULT_PACK_MAX_BYTES))
        }
        val root = records.map { it.name.substringBefore('/') }.distinct().singleOrNull()
        val base = if (root != null && records.all { '/' in it.name }) stage.resolve(root) else stage
        val buffer = ByteArray(32768)
        var remaining = maxBytes
        ZipInputStream(Files.newInputStream(archive).buffered()).use { zip ->
            for (record in records) {
                val entry = requireNotNull(zip.nextEntry)
                require(entry.name == record.name && entry.method == record.method)
                val file = stage.resolve(entry.name).normalize()
                require(file.startsWith(stage) && file != stage)
                val parent = Files.createDirectories(if (entry.isDirectory) file else file.parent)
                require(parent.toRealPath() == parent)
                val crc = CRC32()
                var size = 0L
                (if (entry.isDirectory) null else Files.newOutputStream(file, CREATE_NEW)).use { target ->
                    while (true) {
                        check(!Thread.currentThread().isInterrupted)
                        val count = zip.read(buffer)
                        if (count < 0) break
                        size += count
                        remaining -= count
                        require(remaining >= 0 && size <= record.size)
                        crc.update(buffer, 0, count)
                        requireNotNull(target).write(buffer, 0, count)
                    }
                }
                require(size == record.size && crc.value == record.crc && entry.compressedSize == record.compressed)
            }
            require(zip.nextEntry == null)
        }
        return manifestNames.map(base::resolve).single { Files.exists(it, NOFOLLOW_LINKS) }
            .also { require(Files.isRegularFile(it, NOFOLLOW_LINKS)) }
    }

    private fun extractMod(file: RandomAccessFile, stage: Path, records: List<Record>): Path {
        val input = ByteArray(32768)
        val output = ByteArray(32768)
        var budget = MOD_MAX_BYTES
        for (record in records) {
            val path = stage.resolve(record.name).normalize()
            require(path.startsWith(stage) && path != stage)
            val directory = record.name.endsWith('/')
            val parent = Files.createDirectories(if (directory) path else path.parent)
            require(parent.toRealPath() == parent)
            file.seek(record.dataOffset)
            (if (directory) null else Files.newOutputStream(path, CREATE_NEW)).use { target ->
                var left = record.size
                val inflater = if (record.method == 8) Inflater(true) else null
                var unread = record.compressed
                try {
                    while (inflater?.finished() == false || unread > 0) {
                        check(!Thread.currentThread().isInterrupted)
                        var n = 0
                        if (inflater == null || inflater.needsInput()) {
                            require(unread > 0) { "Truncated deflate stream" }
                            n = minOf(input.size.toLong(), unread).toInt()
                            file.readFully(input, 0, n)
                            unread -= n
                            inflater?.setInput(input, 0, n)
                        }
                        val count = try {
                            inflater?.inflate(output) ?: n
                        } catch (bad: java.util.zip.DataFormatException) {
                            throw IllegalArgumentException("Invalid compressed data in ${record.name}", bad)
                        }
                        require(count > 0 || inflater != null && (inflater.finished() || inflater.needsInput()))
                        left -= count
                        budget -= count
                        require(left >= 0 && budget >= 0) { "Expanded size exceeds declaration for ${record.name}" }
                        if (count > 0) requireNotNull(target).write(if (inflater == null) input else output, 0, count)
                        if (inflater?.finished() == true) {
                            require(unread == 0L && inflater.remaining == 0)
                            break
                        }
                    }
                    require(left == 0L) { "Incomplete data in ${record.name}" }
                } finally {
                    inflater?.end()
                }
            }
        }
        val wrapper = records.map { it.name.substringBefore('/') }.distinct().singleOrNull()
        val root = if (wrapper != null && records.all { '/' in it.name }) stage.resolve(wrapper) else stage
        val manifests = (PACK_MANIFEST_NAMES + LegacyRwModCompatibilityDelegate.MANIFEST).map(root::resolve).filter { Files.exists(it, NOFOLLOW_LINKS) }
        if (manifests.isEmpty() && records.any { it.name.endsWith(".ini", true) }) return root
        return manifests.single().also { require(Files.isRegularFile(it, NOFOLLOW_LINKS)) }
    }

    private data class Record(
        val name: String, val flags: Int, val method: Int, val crc: Long,
        var compressed: Long, val size: Long, val offset: Long, var dataOffset: Long = 0,
    )

    private fun RandomAccessFile.readAt(offset: Long, count: Int): ByteBuffer {
        seek(offset)
        return ByteBuffer.wrap(ByteArray(count).also { readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun ByteBuffer.u16(i: Int) = getShort(i).toInt() and 65535
    private fun ByteBuffer.u32(i: Int) = getInt(i).toLong() and 0xffffffffL

    // ZipInputStream alone accepts archives truncated before the central directory.
    private fun directory(file: RandomAccessFile, limit: Int, bytes: Long, mod: Boolean = false): List<Record> {
        val tailSize = minOf(file.length(), 65557L).toInt()
        val start = file.length() - tailSize
        val tail = file.readAt(start, tailSize)
        val end = (tailSize - 22 downTo 0).first { tail.getInt(it) == 0x06054b50 && it + 22 + tail.u16(it + 20) == tailSize }
        val count = tail.u16(end + 10)
        require(count in 1..limit && tail.getInt(end + 4) == 0 && tail.u16(end + 8) == count)
        val central = tail.u32(end + 16)
        require(central + tail.u32(end + 12) == start + end)
        var pos = central
        var remaining = bytes
        val seen = HashSet<String>()
        val entries = List(count) {
            val header = file.readAt(pos, 46)
            require(header.getInt(0) == 0x02014b50 && header.u16(34) == 0)
            val length = header.u16(28)
            require(length in 1..768)
            val raw = Charsets.UTF_8.newDecoder().decode(file.readAt(pos + 46, length)).toString()
            val pseudo = mod && header.u32(24) > 0 && raw.endsWith('/')
            val name = if (pseudo) raw.dropLast(1).also { require(!it.endsWith('/')) } else raw
            val parts = name.removeSuffix("/").split('/')
            require(parts.size <= 24 && seen.add(parts.joinToString("/").lowercase()))
            parts.forEach(::checkName)
            val mode = header.u16(40) and 0xf000
            require(mode == 0 || (pseudo && mode == 0x4000) || mode == if (name.endsWith('/')) 0x4000 else 0x8000)
            val flags = header.u16(8)
            require(flags and 0x080e.inv() == 0 && header.u16(10) in listOf(0, 8))
            remaining -= header.u32(24)
            require(remaining >= 0)
            pos += 46L + length + header.u16(30) + header.u16(32)
            Record(name, flags, header.u16(10), header.u32(16), header.u32(20), header.u32(24), header.u32(42))
        }.sortedBy { it.offset }
        require(pos == start + end && entries.first().offset == 0L)
        for ((index, record) in entries.withIndex()) {
            val local = file.readAt(record.offset, 30)
            val next = entries.getOrNull(index + 1)?.offset ?: central
            if (mod && local.array().all { it == 0.toByte() }) {
                // Recover only an unambiguous contiguous extent. Names and the quota come from the central directory.
                val descriptor = when {
                    record.flags and 8 == 0 -> 0L
                    next >= 16 && file.readAt(next - 16, 4).int == 0x08074b50 -> 16L
                    else -> 12L
                }
                record.dataOffset = next - descriptor - record.compressed
                val headerSize = record.dataOffset - record.offset
                require(headerSize in 30L..(30L + 768 + 65535) &&
                    file.readAt(record.offset, headerSize.toInt()).array().all { it == 0.toByte() }) {
                    "Ambiguous erased header for ${record.name}"
                }
                continue
            }
            require(local.getInt(0) == 0x04034b50 && local.u16(6) == record.flags)
            require(local.u16(8) == record.method || (mod && local.u16(8) == 0))
            if (mod) {
                require(local.u16(26) in 1..768)
                val localName = Charsets.UTF_8.newDecoder().decode(file.readAt(record.offset + 30, local.u16(26))).toString()
                require(localName == record.name || (record.size > 0 && localName == record.name + "/"))
            }
            record.dataOffset = record.offset + 30 + local.u16(26) + local.u16(28)
            if (mod && record.name.endsWith('/') && record.size == 0L && record.method == 0 &&
                record.compressed == 2L && record.dataOffset == next && record.flags and 8 == 0
            ) record.compressed = 0L
            val dataEnd = record.dataOffset + record.compressed
            if (record.flags and 8 == 0) {
                require(next == dataEnd)
            } else {
                require(next - dataEnd == 12L || (next - dataEnd == 16L && file.readAt(dataEnd, 4).int == 0x08074b50))
            }
        }
        return entries
    }
}
