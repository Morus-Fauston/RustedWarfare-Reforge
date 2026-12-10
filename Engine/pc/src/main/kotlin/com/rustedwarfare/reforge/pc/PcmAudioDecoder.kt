package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.audio.CanonicalPcm16Wav

/** Canonical, immutable PCM data; the rendering backend receives only its fixed WAV output. */
internal class PcmAudio(val channels: Int, val sampleRate: Int, pcm: ByteArray) {
    private val delegate = CanonicalPcm16Wav(channels, sampleRate, pcm)
    val frames: Int get() = delegate.frames
    fun wavBytes(): ByteArray = delegate.wavBytes()
}

/** PC-only, bounded admission. Delegates canonical PCM16 WAV validation to shared `Engine/client` [CanonicalPcm16Wav]. */
internal object PcmAudioDecoder {
    const val MAX_BYTES = CanonicalPcm16Wav.MAX_BYTES

    fun decode(bytes: ByteArray, source: String): PcmAudio {
        checkVisualCancellation()
        if (bytes.size > MAX_BYTES) {
            throw IllegalArgumentException("RESOURCE_PACK_AUDIO_INVALID: $source: Audio exceeds the existing 16 MiB input bound")
        }
        if (source.endsWith(".ogg", true)) return OggVorbisAdmission.decode(bytes, source, CanonicalPcm16Wav.SUPPORTED_SAMPLE_RATES)
        if (!source.endsWith(".wav", true)) {
            throw IllegalArgumentException("RESOURCE_PACK_AUDIO_INVALID: $source: Unsupported audio codec")
        }
        val wav = CanonicalPcm16Wav.decode(bytes, source, checkCancellation = ::checkVisualCancellation)
        val canonical = wav.wavBytes()
        return PcmAudio(wav.channels, wav.sampleRate, canonical.copyOfRange(44, canonical.size))
    }
}
