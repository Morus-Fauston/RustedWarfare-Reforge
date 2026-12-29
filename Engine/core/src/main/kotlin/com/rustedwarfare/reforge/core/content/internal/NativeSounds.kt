package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections

internal class NativeSounds(private val session: ContentPackReadSession) {
    private val files = linkedMapOf<Path, NativeSoundFile>()
    private val skipped = linkedMapOf<Path, ContentSourceIdentity>()
    val identities get() = files.values.map { it.identity } + skipped.values

    private fun read(path: Path): NativeSoundFile? {
        session.requireOrdinary(path)
        if (path in skipped) return null
        return files.getOrPut(path) {
            val bytes = Files.newInputStream(path).use { it.readUpToBytes(16 * 1024 * 1024 + 1) }
            require(bytes.size in 44..16 * 1024 * 1024) { "Invalid sample size" }
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            fun text(at: Int, size: Int) = String(bytes, at, size, Charsets.US_ASCII)
            val identity = contentSourceIdentity(path, bytes)
            // Unsupported optional codecs are a presentation warning. A broken
            // container or a missing active reference still fails admission.
            val mpeg = bytes[0].toInt() == -1 && bytes[1].toInt() and 0xe0 == 0xe0
            if (text(4, 4) == "ftyp" || text(0, 3) == "ID3" || mpeg) {
                skipped[path] = identity
                return null
            }
            if (text(0, 4) == "RIFF") {
                val declared = buffer.getInt(4)
                require(text(8, 4) == "WAVE" && declared in 36..bytes.size-8)
                val end = declared + 8
                var pos = 12
                var channels = 0
                var supported = true
                var rate = 0
                var data = 0
                while (pos <= end - 8) {
                    val n = buffer.getInt(pos + 4)
                    require(n in 0..end - pos - 8)
                    when (text(pos, 4)) {
                        "fmt " -> {
                            require(n >= 16)
                            supported = buffer.getShort(pos + 8).toInt() == 1 && buffer.getShort(pos + 22).toInt() == 16
                            channels = buffer.getShort(pos + 10).toInt()
                            rate = buffer.getInt(pos + 12)
                        }
                        "data" -> data = n
                    }
                    pos += 8 + n
                    if (n and 1 != 0) {
                        if (pos < end) pos++ else session.degrade(path,"audio","sample",1,
                            "Final odd-sized RIFF chunk ends exactly at container boundary without padding.")
                    }
                }
                require(pos == end && channels > 0 && rate > 0 && data > 0)
                if (end < bytes.size) session.degrade(path,"audio","sample",1,
                    "Ignored ${bytes.size-end} trailing bytes after RIFF sample.")
                if (!supported || channels > 2) {
                    skipped[path] = identity
                    return null
                }
                require(data % (2 * channels) == 0)
                NativeSoundFile(identity, channels, rate, data / (2 * channels))
            } else {
                require(text(0, 4) == "OggS" && bytes[4].toInt() == 0)
                val packet = 27 + (bytes[26].toInt() and 255)
                require(packet <= bytes.size - 30 && bytes[packet].toInt() == 1 && text(packet + 1, 6) == "vorbis")
                val channels = bytes[packet + 11].toInt()
                val rate = buffer.getInt(packet + 12)
                var pos = 0
                var frames = 0L
                while (pos < bytes.size) {
                    require(pos <= bytes.size - 27 && text(pos, 4) == "OggS")
                    val segments = bytes[pos + 26].toInt() and 255
                    require(pos + 27 + segments <= bytes.size)
                    frames = maxOf(frames, buffer.getLong(pos + 6))
                    pos += 27
                    var length = 0
                    repeat(segments) { length += bytes[pos++].toInt() and 255 }
                    pos += length
                }
                require(pos == bytes.size && channels in 1..2 && rate > 0 && frames in 1..Int.MAX_VALUE.toLong())
                NativeSoundFile(identity, channels, rate, frames.toInt())
            }
        }
    }

    fun resolve(path: Path, section: String, key: String, token: String, volume: Float?, range: SoundPitchRange?): FireSoundProfile? {
        val choices = token.split(',').mapNotNull { item ->
            val raw = item.trim()
            val colon = raw.lastIndexOf(':')
            val suffix = colon > 0 && !(colon == 4 && raw.startsWith("ROOT:")) && !raw.startsWith("reforge:")
            val gain = if (suffix) raw.substring(colon + 1).trim().toFloat() else 1f
            require(gain.isFinite() && gain >= 0f)
            val name = if (suffix) raw.take(colon).trim() else raw
            if (name.endsWith(".ogg", true) || name.endsWith(".wav", true)) {
                val file = session.resolveNativeRoot(path, name, section, key) ?: resolveReference(path, name, section, key)
                val sound = read(file)
                if (sound == null) {
                    session.degrade(path, section, key, 1, "Unsupported optional sample encoding: $name")
                    return@mapNotNull null
                }
                NativeSoundCandidate(sound, null, gain)
            } else {
                val event = requireNotNull(WorldSoundEvents.resolve(name))
                NativeSoundCandidate(null, event.eventId, gain)
            }
        }
        if (choices.isEmpty()) return null
        val signature = choices.joinToString("|") { "${it.file?.identity?.sha256 ?: it.event}:${it.volume}" }
        val id = "native:effects/" + contentSourceIdentity(path, signature.toByteArray()).sha256
        return FireSoundProfile(id, volume ?: 1f, pitchRange = range ?: SoundPitchRange(1f, 1f),
            nativeChoices = Collections.unmodifiableList(choices))
    }
}
