package com.rustedwarfare.reforge.client.audio
import java.nio.ByteBuffer
import java.nio.ByteOrder
import com.rustedwarfare.reforge.client.*

/**
 * Shared canonical PCM16 WAV parser, validator, and serializer (`ENG-P021-005`).
 * Used by PC, Android, and in-memory unit tests so both platforms enforce identical chunk,
 * channel, sample-rate, and size invariants.
 */
class CanonicalPcm16Wav(
    val channels: Int,
    val sampleRate: Int,
    pcm: ByteArray,
) {
    private val samples: ByteArray = pcm.copyOf()
    val frames: Int = samples.size / (channels * 2)
    val pcmBytes: Int get() = samples.size

    fun wavBytes(): ByteArray = ByteBuffer.allocate(44 + samples.size).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray(Charsets.US_ASCII))
        putInt(36 + samples.size)
        put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        putInt(16)
        putShort(1)
        putShort(channels.toShort())
        putInt(sampleRate)
        putInt(sampleRate * channels * 2)
        putShort((channels * 2).toShort())
        putShort(16)
        put("data".toByteArray(Charsets.US_ASCII))
        putInt(samples.size)
        put(samples)
    }.array()

    companion object {
        const val MAX_BYTES: Int = 16 * 1024 * 1024
        val SUPPORTED_SAMPLE_RATES: Set<Int> = setOf(8000, 16000, 22050, 24000, 32000, 44100, 48000)

        fun decode(
            bytes: ByteArray,
            source: String,
            errorPrefix: String = "RESOURCE_PACK_AUDIO_INVALID",
            checkCancellation: () -> Unit = {},
        ): CanonicalPcm16Wav {
            fun bad(reason: String): Nothing = throw IllegalArgumentException("$errorPrefix: $source: $reason")
            checkCancellation()
            if (bytes.size > MAX_BYTES) bad("Audio exceeds the existing 16 MiB input bound")
            fun text(offset: Int, length: Int) = String(bytes, offset, length, Charsets.US_ASCII)
            fun u16(offset: Int) = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
            fun u32(offset: Int) = ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            if (bytes.size < 44 || text(0, 4) != "RIFF" || text(8, 4) != "WAVE" || u32(4) != bytes.size.toLong() - 8L) {
                bad("Expected a complete RIFF/WAVE file with its exact declared length")
            }
            var offset = 12
            var channels = 0
            var rate = 0
            var data: ByteArray? = null
            var formatSeen = false
            while (offset < bytes.size) {
                if (bytes.size - offset < 8) bad("Truncated WAV chunk header")
                val kind = text(offset, 4)
                val size = u32(offset + 4)
                val start = offset + 8
                val end = start.toLong() + size
                val padded = end + (size and 1L)
                if (padded > bytes.size || size > MAX_BYTES) bad("Truncated or oversized WAV chunk $kind")
                when (kind) {
                    "fmt " -> {
                        if (formatSeen) bad("Duplicate fmt chunk")
                        formatSeen = true
                        if (size != 16L && !(size == 18L && u16(start + 16) == 0)) {
                            bad("Expected PCM fmt length16 or18 with no extension")
                        }
                        if (u16(start) != 1 || u16(start + 14) != 16) {
                            bad("Only signed little-endian PCM16 WAV is supported")
                        }
                        channels = u16(start + 2)
                        val sampleRate = u32(start + 4)
                        if (channels !in 1..2 || sampleRate > Int.MAX_VALUE || sampleRate.toInt() !in SUPPORTED_SAMPLE_RATES) {
                            bad("Unsupported channel count or sample rate")
                        }
                        rate = sampleRate.toInt()
                        if (u16(start + 12) != channels * 2 || u32(start + 8) != rate.toLong() * channels * 2) {
                            bad("WAV byteRate/blockAlign disagree with PCM format")
                        }
                    }
                    "data" -> {
                        if (!formatSeen || data != null) bad("Expected one data chunk after fmt")
                        if (size <= 0L || size % (channels * 2) != 0L) {
                            bad("Expected complete nonempty PCM sample frames")
                        }
                        if (size + 44L > MAX_BYTES) {
                            bad("Decoded PCM exceeds the existing 16 MiB output bound")
                        }
                        data = bytes.copyOfRange(start, end.toInt())
                    }
                }
                offset = padded.toInt()
            }
            return CanonicalPcm16Wav(channels, rate, data ?: bad("Missing WAV data chunk"))
        }
    }
}
