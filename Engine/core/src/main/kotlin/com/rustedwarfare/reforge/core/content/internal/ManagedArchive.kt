package com.rustedwarfare.reforge.core.content

import java.io.RandomAccessFile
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
        maxEntries: Int = DEFAULT_PACK_MAX_ENTRIES,
        maxBytes: Long = DEFAULT_PACK_MAX_BYTES,
        manifestNames: List<String> = PACK_MANIFEST_NAMES,
    ): Path {
        require(manifestNames.isNotEmpty() && manifestNames.all { it.isNotBlank() && '/' !in it && '\\' !in it })
        require(Files.isDirectory(stage, NOFOLLOW_LINKS) && stage.toRealPath() == stage)
        require(Files.newDirectoryStream(stage).use { !it.iterator().hasNext() })
        val records = RandomAccessFile(archive.toFile(), "r").use { directory(it, maxEntries, maxBytes) }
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

    private data class Record(
        val name: String, val flags: Int, val method: Int, val crc: Long,
        val compressed: Long, val size: Long, val offset: Long,
    )

    private fun RandomAccessFile.readAt(offset: Long, count: Int): ByteBuffer {
        seek(offset)
        return ByteBuffer.wrap(ByteArray(count).also { readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun ByteBuffer.u16(i: Int) = getShort(i).toInt() and 65535
    private fun ByteBuffer.u32(i: Int) = getInt(i).toLong() and 0xffffffffL

    // ZipInputStream alone accepts archives truncated before the central directory.
    private fun directory(file: RandomAccessFile, limit: Int, bytes: Long): List<Record> {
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
            val name = Charsets.UTF_8.newDecoder().decode(file.readAt(pos + 46, length)).toString()
            val parts = name.removeSuffix("/").split('/')
            require(parts.size <= 24 && seen.add(parts.joinToString("/").lowercase()))
            parts.forEach(::checkName)
            val mode = header.u16(40) and 0xf000
            require(mode == 0 || mode == if (name.endsWith('/')) 0x4000 else 0x8000)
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
            require(local.getInt(0) == 0x04034b50 && local.u16(6) == record.flags && local.u16(8) == record.method)
            val next = entries.getOrNull(index + 1)?.offset ?: central
            val dataEnd = record.offset + 30 + local.u16(26) + local.u16(28) + record.compressed
            if (record.flags and 8 == 0) {
                require(next == dataEnd)
            } else {
                require(next - dataEnd == 12L || (next - dataEnd == 16L && file.readAt(dataEnd, 4).int == 0x08074b50))
            }
        }
        return entries
    }
}
