package com.rustedwarfare.reforge.client.audio

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.files.FileHandle
import com.rustedwarfare.reforge.client.assets.BgmAudioSource

/**
 * Production LibGDX streaming [PlaybackMusicFactory] backed strictly by `Gdx.audio.newMusic`
 * (zero `SoundPool` buffering, silent `null` degradation when audio backend or file is absent).
 */
internal object GdxPlaybackMusicFactory : PlaybackMusicFactory {
    override fun open(source: BgmAudioSource): PlaybackMusic? {
        val audio = Gdx.audio ?: return null
        val handle: FileHandle = when (source) {
            is BgmAudioSource.Classpath -> {
                val files = Gdx.files ?: return null
                val h = files.classpath(source.resourcePath)
                if (!h.exists()) return null
                h
            }
            is BgmAudioSource.LocalFile -> {
                val normalized = source.path.toAbsolutePath().normalize()
                val h = Gdx.files?.absolute(normalized.toString()) ?: FileHandle(normalized.toFile())
                if (!h.exists()) return null
                h
            }
        }
        val music = runCatching { audio.newMusic(handle) }.getOrNull() ?: return null
        return object : PlaybackMusic {
            private var closed = false

            override var volume: Float
                get() = if (closed) 0f else runCatching { music.volume }.getOrDefault(0f)
                set(value) {
                    if (!closed) runCatching { music.volume = value.coerceIn(0f, 1f) }
                }

            override var isLooping: Boolean
                get() = if (closed) false else runCatching { music.isLooping }.getOrDefault(false)
                set(value) {
                    if (!closed) runCatching { music.isLooping = value }
                }

            override val isPlaying: Boolean
                get() = if (closed) false else runCatching { music.isPlaying }.getOrDefault(false)

            override var positionSeconds: Float
                get() = if (closed) 0f else runCatching { music.position }.getOrDefault(0f)
                set(value) {
                    if (!closed) runCatching { music.position = value.coerceAtLeast(0f) }
                }

            override fun play(): Boolean = !closed && runCatching {
                music.play()
                music.isPlaying
            }.getOrDefault(false)

            override fun pause() {
                if (!closed) runCatching { music.pause() }
            }

            override fun stop() {
                if (!closed) runCatching { music.stop() }
            }

            override fun setOnCompletionListener(listener: (() -> Unit)?) {
                if (closed) return
                runCatching {
                    if (listener == null) {
                        music.setOnCompletionListener(null)
                    } else {
                        music.setOnCompletionListener { listener() }
                    }
                }
            }

            override fun close() {
                if (closed) return
                closed = true
                runCatching { music.setOnCompletionListener(null) }
                runCatching { music.stop() }
                runCatching { music.dispose() }
            }
        }
    }
}
