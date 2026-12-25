package com.rustedwarfare.reforge.client.audio

import com.rustedwarfare.reforge.client.assets.BgmAudioSource

/**
 * Streaming long-form music handle decoupled from LibGDX so [ClientBgmController] can run
 * deterministic headless lifecycle, crossfade, `loopStartSec`, and ducking tests (`ENG-P041-004`).
 *
 * Production backends MUST use streaming decoding (`Gdx.audio.newMusic`) and NEVER load long
 * `.ogg` tracks into memory-resident `SoundPool` buffers.
 */
internal interface PlaybackMusic : AutoCloseable {
    var volume: Float
    var isLooping: Boolean
    val isPlaying: Boolean
    var positionSeconds: Float

    fun play()
    fun pause()
    fun stop()
    fun setOnCompletionListener(listener: (() -> Unit)?)
    override fun close()
}

internal fun interface PlaybackMusicFactory {
    /**
     * Opens a streaming music handle for [source], or returns `null` silently when the source is
     * missing or audio output is unavailable.
     */
    fun open(source: BgmAudioSource): PlaybackMusic?
}
