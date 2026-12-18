package com.rustedwarfare.reforge.core.sim.checkpoint

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.CheckedOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal object SaveEnvelope {
    private const val MAGIC = 0x5257524553415645L // RWRESAVE
    private const val FORMAT = 1
    private const val MAX_HEADER = 65536
    private const val MAX_COMPRESSED = 64 shl 20
    private const val MAX_RAW = 256 shl 20
    private const val FIXED = 16L + 4 + 4 + 32
    private const val MIN_GZIP = 20

    class UnsupportedFormat : Exception()

    fun write(channel: FileChannel, header: SaveSlotHeader, encode: CheckpointWriter.() -> Unit) {
        val bytes = header.encode()
        require(bytes.size in 1..MAX_HEADER)
        val hash = MessageDigest.getInstance("SHA-256")
        val digest = DigestOutputStream(Channels.newOutputStream(channel).buffered(), hash)
        val crc = CRC32()
        val data = DataOutputStream(CheckedOutputStream(digest, crc))
        data.writeLong(MAGIC)
        data.writeInt(FORMAT)
        data.writeInt(bytes.size)
        data.write(bytes)
        val compressed = ByteArrayOutputStream()
        val gzip = object : GZIPOutputStream(LimitedOutput(compressed, MAX_COMPRESSED), 65536) {
            init { def.setLevel(java.util.zip.Deflater.BEST_SPEED) }
        }
        DataOutputStream(LimitedOutput(gzip, MAX_RAW).buffered()).use { CheckpointWriter(it).encode() }
        data.writeInt(compressed.size())
        compressed.writeTo(data)
        data.writeInt(crc.value.toInt())
        digest.on(false)
        data.write(hash.digest())
        data.flush()
        channel.force(true)
    }

    private fun header(data: DataInputStream, size: Long, slot: String): SaveSlotHeader {
        val prefix = ByteBuffer.wrap(ByteArray(16).also(data::readFully))
        require(prefix.long == MAGIC)
        if (prefix.int != FORMAT) throw UnsupportedFormat()
        val length = prefix.int
        require(length in 1..MAX_HEADER && size - FIXED - length in MIN_GZIP..MAX_COMPRESSED)
        return SaveSlotHeader.decode(ByteArray(length).also(data::readFully)).also { require(it.slotId == slot) }
    }

    fun scan(path: Path, slot: String): SaveSlotHeader =
        FileChannel.open(path).use { channel ->
            header(DataInputStream(Channels.newInputStream(channel)), channel.size(), slot)
        }

    /** Verify the entire envelope before invoking a decoder or mounting a world. */
    fun verify(path: Path, slot: String): Pair<SaveSlotHeader, ByteArray> =
        Files.newInputStream(path).buffered().use { stream ->
            val hash = MessageDigest.getInstance("SHA-256")
            val digest = DigestInputStream(stream, hash)
            val crc = CRC32()
            val data = DataInputStream(CheckedInputStream(digest, crc))
            val size = Files.size(path)
            val header = header(data, size, slot)
            val length = data.readInt()
            require(length in MIN_GZIP..MAX_COMPRESSED && size - FIXED - length in 1..MAX_HEADER)
            val payload = ByteArray(length).also(data::readFully)
            val expected = crc.value.toInt()
            require(data.readInt() == expected)
            digest.on(false)
            require(hash.digest().contentEquals(ByteArray(32).also(data::readFully)) && data.read() == -1)
            header to payload
        }

    fun <T> decode(payload: ByteArray, read: CheckpointReader.() -> T): T {
        val gzip = GZIPInputStream(payload.inputStream(), 65536)
        return DataInputStream(LimitedInput(gzip).buffered()).use { input ->
            CheckpointReader(input).read().also { require(input.read() == -1) }
        }
    }

    private class LimitedOutput(out: OutputStream, private var remaining: Int) : FilterOutputStream(out) {
        override fun write(b: Int) {
            require(--remaining >= 0)
            out.write(b)
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            require(len <= remaining)
            remaining -= len
            out.write(b, off, len)
        }
    }

    private class LimitedInput(input: InputStream) : FilterInputStream(input) {
        private var remaining = MAX_RAW
        override fun read(): Int = super.read().also { if (it >= 0) require(--remaining >= 0) }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also {
                require(it <= remaining)
                if (it > 0) remaining -= it
            }
    }
}
