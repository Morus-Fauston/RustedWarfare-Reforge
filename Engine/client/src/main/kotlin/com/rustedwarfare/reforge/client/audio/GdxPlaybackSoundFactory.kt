package com.rustedwarfare.reforge.client.audio
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.files.FileHandle
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*

/** Uses the current platform's actual audio backend; successful requests are not hearing evidence. */
object GdxPlaybackSoundFactory : PlaybackSoundFactory {
    internal fun bySignature(file: FileHandle): FileHandle {
        val signature = ByteArray(4)
        java.io.DataInputStream(file.read()).use { it.readFully(signature) }
        val format = when (String(signature, Charsets.US_ASCII)) {
            "RIFF" -> "wav"
            "OggS" -> "ogg"
            else -> return file
        }
        if (file.extension().equals(format, true)) return file
        return object : FileHandle(file.file()) { override fun extension(): String = format }
    }

    override fun load(sound: PreparedResourceSound): PlaybackSound = open(sound.path, false)

    override fun loadNative(sound: PreparedResourceSound): PlaybackSound = open(sound.path, true)

    override fun loadMapSound(path: java.nio.file.Path): PlaybackSound = open(path, false)

    private fun open(path: java.nio.file.Path, native: Boolean): PlaybackSound {
        val backend = checkNotNull(Gdx.audio) { "Audio backend is unavailable" }
        val normalized = path.toAbsolutePath().normalize()
        val handle = Gdx.files?.absolute(normalized.toString()) ?: FileHandle(normalized.toFile())
        // Desktop chooses a decoder by extension. Android requires its own platform handle.
        val desktop = native && Gdx.app?.type == com.badlogic.gdx.Application.ApplicationType.Desktop
        val loaded = backend.newSound(if (desktop) bySignature(handle) else handle)
        return object : PlaybackSound {
            override fun play(volume: Float, pitch: Float): Long = loaded.play(volume, pitch, 0f)
            override fun stop() = loaded.stop()
            override fun close() = loaded.dispose()
        }
    }
}
