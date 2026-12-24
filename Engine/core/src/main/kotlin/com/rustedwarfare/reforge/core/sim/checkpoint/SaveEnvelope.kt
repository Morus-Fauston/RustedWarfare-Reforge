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
    private const val FORMAT = 3
    private const val MAX_HEADER = 65536
    private const val MAX_COMPRESSED = 64 shl 20
    private const val MAX_RAW = 256 shl 20
    private const val FIXED_OVERHEAD_BYTES = 16L + 4 + 4 + 32
    private const val MIN_GZIP = 20

    class UnsupportedFormat : Exception()

    fun write(channel: FileChannel, header: SaveSlotHeader, encode: CheckpointWriter.() -> Unit) {
        write(Channels.newOutputStream(channel), header, encode)
        channel.force(true)
    }

    internal fun write(output: OutputStream, header: SaveSlotHeader, encode: CheckpointWriter.() -> Unit) {
        val bytes = header.encode()
        require(bytes.size in 1..MAX_HEADER)
        val hash = MessageDigest.getInstance("SHA-256")
        val digest = DigestOutputStream(output.buffered(), hash)
        val crc = CRC32()
        val data = DataOutputStream(CheckedOutputStream(digest, crc))
        data.writeLong(MAGIC)
        data.writeInt(FORMAT)
        data.writeInt(bytes.size)
        data.write(bytes)
        val compressed = ByteArrayOutputStream()
        compress(compressed, ByteArray(8192), encode)
        data.writeInt(compressed.size())
        compressed.writeTo(data)
        data.writeInt(crc.value.toInt())
        digest.on(false)
        data.write(hash.digest())
        data.flush()
    }

    private fun compress(compressed: OutputStream, buffer: ByteArray, encode: CheckpointWriter.() -> Unit) {
        val gzip = object : GZIPOutputStream(LimitedOutput(compressed, MAX_COMPRESSED), 65536) {
            init { def.setLevel(java.util.zip.Deflater.BEST_SPEED) }
        }
        LimitedOutput(gzip, MAX_RAW).use { sink ->
            val block = PayloadBuffer(sink, buffer)
            CheckpointWriter(DataOutputStream(block), block).encode()
            block.drain()
        }
    }

    /** Recorder-owned scratch. Only the trimmed, sealed byte array can escape. */
    internal class AnchorBuffer {
        private val payload = ByteArray(8192)
        private var stream = AnchorStream()

        fun encode(header: SaveSlotHeader, write: CheckpointWriter.() -> Unit): ByteArray {
            val bytes = header.encode()
            require(bytes.size in 1..MAX_HEADER)
            stream.reset()
            val data = DataOutputStream(stream)
            data.writeLong(MAGIC)
            data.writeInt(FORMAT)
            data.writeInt(bytes.size)
            data.write(bytes)
            data.writeInt(0)
            val offset = stream.size()
            try {
                compress(stream, payload, write)
                return stream.seal(offset)
            } finally {
                if (stream.size() > 2 shl 20) stream = AnchorStream()
            }
        }
    }

    private class AnchorStream : ByteArrayOutputStream(128 * 1024) {
        fun seal(offset: Int): ByteArray {
            val out = ByteBuffer.wrap(buf)
            out.putInt(offset - 4, count - offset)
            val crc = CRC32()
            crc.update(buf, 0, count)
            DataOutputStream(this).writeInt(crc.value.toInt())
            val hash = MessageDigest.getInstance("SHA-256")
            hash.update(buf, 0, count)
            write(hash.digest())
            return toByteArray()
        }
    }

    private class Header(val value: SaveSlotHeader, val length: Int)

    private fun header(data: DataInputStream, size: Long, slot: String): Header {
        val prefix = ByteBuffer.wrap(ByteArray(16).also(data::readFully))
        require(prefix.long == MAGIC)
        if (prefix.int != FORMAT) throw UnsupportedFormat()
        val length = prefix.int
        require(length in 1..MAX_HEADER && size - FIXED_OVERHEAD_BYTES - length in MIN_GZIP..MAX_COMPRESSED)
        val value = SaveSlotHeader.decode(ByteArray(length).also(data::readFully))
        require(value.slotId == slot)
        return Header(value, length)
    }

    fun scan(path: Path, slot: String): SaveSlotHeader =
        FileChannel.open(path).use { channel ->
            header(DataInputStream(Channels.newInputStream(channel)), channel.size(), slot).value
        }

    fun verify(path: Path, slot: String, retainPayload: Boolean): Pair<SaveSlotHeader, ByteArray?> =
        FileChannel.open(path).use { verify(it, slot, retainPayload) }

    /** The caller owns the fresh handle. A rename during verification cannot change the file we read. */
    fun verify(channel: FileChannel, slot: String, retainPayload: Boolean): Pair<SaveSlotHeader, ByteArray?> {
        return verify(Channels.newInputStream(channel), channel.size(), slot, retainPayload)
    }

    internal fun verify(input: InputStream, size: Long, slot: String, retainPayload: Boolean): Pair<SaveSlotHeader, ByteArray?> {
        val hash = MessageDigest.getInstance("SHA-256")
        val digest = DigestInputStream(input.buffered(), hash)
        val crc = CRC32()
        val data = DataInputStream(CheckedInputStream(digest, crc))
        val header = header(data, size, slot)
        val length = data.readInt()
        require(length.toLong() == size - FIXED_OVERHEAD_BYTES - header.length)
        val payload = if (retainPayload) ByteArray(length).also(data::readFully) else {
            val buffer = ByteArray(32 * 1024)
            var remaining = length
            while (remaining > 0) {
                val count = minOf(buffer.size, remaining)
                data.readFully(buffer, 0, count)
                remaining -= count
            }
            null
        }
        val expected = crc.value.toInt()
        require(data.readInt() == expected)
        digest.on(false)
        require(hash.digest().contentEquals(ByteArray(32).also(data::readFully)) && data.read() == -1)
        return header.value to payload
    }

    fun <T> decode(payload: ByteArray, read: CheckpointReader.() -> T): T {
        val gzip = GZIPInputStream(payload.inputStream(), 65536)
        return DataInputStream(LimitedInput(gzip).buffered()).use { input ->
            CheckpointReader(input).read().also { require(input.read() == -1) }
        }
    }

    // A committed checkpoint has exactly one writer. Batch its many small scalar writes
    // without taking a BufferedOutputStream monitor per field on the simulation thread.
    internal class PayloadBuffer(private val sink: OutputStream, private val bytes: ByteArray) : OutputStream() {
        private var used = 0

        init { require(bytes.size >= 8) }

        fun putInt(value: Int) {
            if (bytes.size - used < 4) drain()
            bytes[used++] = (value ushr 24).toByte()
            bytes[used++] = (value ushr 16).toByte()
            bytes[used++] = (value ushr 8).toByte()
            bytes[used++] = value.toByte()
        }

        fun putLong(value: Long) {
            if (bytes.size - used < 8) drain()
            putInt((value ushr 32).toInt())
            putInt(value.toInt())
        }

        fun tryAscii(value: String): Boolean {
            if (value.length > bytes.size) return false
            for (i in value.indices) if (value[i].code > 127) return false
            putInt(value.length)
            if (bytes.size - used < value.length) drain()
            for (i in value.indices) bytes[used++] = value[i].code.toByte()
            return true
        }

        override fun write(b: Int) {
            if (used == bytes.size) drain()
            bytes[used++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > bytes.size - used) drain()
            if (len >= bytes.size) {
                sink.write(b, off, len)
            } else {
                b.copyInto(bytes, used, off, off + len)
                used += len
            }
        }

        fun drain() {
            if (used > 0) sink.write(bytes, 0, used)
            used = 0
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
