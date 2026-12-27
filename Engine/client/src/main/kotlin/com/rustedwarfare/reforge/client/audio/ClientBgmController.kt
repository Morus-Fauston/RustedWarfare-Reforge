package com.rustedwarfare.reforge.client.audio

import com.rustedwarfare.reforge.client.UserSettings
import com.rustedwarfare.reforge.client.assets.BgmSlot
import com.rustedwarfare.reforge.client.assets.ResolvedBgmTrack
import com.rustedwarfare.reforge.client.assets.ResourceBgmComposer

/** High-level presentation scene states driving [ClientBgmController]. */
internal enum class BgmScene {
    SHELL,
    MATCH,
    SETTLEMENT_VICTORY,
    SETTLEMENT_DEFEAT,
    SETTLEMENT_NEUTRAL,
}

/**
 * Pure-client single-track streaming BGM lifecycle controller:
 * - Driven exclusively by client presentation state (`shell`, `match`, `settlementVictory`, `settlementDefeat`);
 * - Thread-safe across GLThread updates and Android `MediaPlayer.OnCompletionListener` main-looper callbacks;
 * - Empty slots are 100% silent zero-warning no-ops;
 * - When entering settlement with an empty target settlement slot while `match` music is active,
 *   smoothly ducks the active `match` stream to `55%` gain (`0.55f`) over `1.2s` instead of cutting abruptly;
 * - Dual-mode seamless looping: `loopStartSec <= 0.0` delegates to native `setLooping(true)`;
 *   `loopStartSec > 0.0` seeks immediately to `loopStartSec` on completion (plus end-of-frame fallback);
 * - Multi-track `match` pools rotate cleanly across tracks (gracefully skipping unopenable entries);
 * - Immediately suspends (`pause()`) streaming decoders whenever `effectiveBgmGain == 0f` (muted or
 *   `bgmVolume == 0f`) or Android/host `onHostPause()` is active, ensuring zero background decode burn.
 */
internal class ClientBgmController(
    private val musicFactory: PlaybackMusicFactory = GdxPlaybackMusicFactory,
    private val crossfadeSeconds: Float = DEFAULT_CROSSFADE_SEC,
    private val settlementDuckFactor: Float = SETTLEMENT_DUCKING_FACTOR,
    private val nextTrackIndexPicker: (poolSize: Int, currentIndex: Int) -> Int = { size, cur ->
        if (size <= 1) 0 else (cur + 1) % size
    },
) : AutoCloseable {

    private class GainRamp(initial: Float) {
        var current: Float = initial
            private set
        var target: Float = initial
            private set
        private var start: Float = initial
        private var elapsed: Float = 0f

        fun setImmediate(value: Float) {
            current = value
            target = value
            start = value
            elapsed = 0f
        }

        fun setTarget(nextTarget: Float, durationSec: Float) {
            if (durationSec <= 0f) {
                setImmediate(nextTarget)
                return
            }
            if (nextTarget != target) {
                start = current
                target = nextTarget
                elapsed = 0f
            }
        }

        fun step(dt: Float, durationSec: Float): Float {
            if (current == target) return current
            if (durationSec <= 0f) {
                setImmediate(target)
                return current
            }
            elapsed = (elapsed + dt).coerceAtMost(durationSec)
            current = if (elapsed >= durationSec - 1e-6f) {
                target
            } else {
                val t = (elapsed / durationSec).coerceIn(0f, 1f)
                start + (target - start) * t
            }
            return current
        }
    }

    private class ActiveStream(
        val slot: BgmSlot,
        val track: ResolvedBgmTrack,
        val poolIndex: Int,
        val music: PlaybackMusic,
        val singleTrackPool: Boolean,
        initialEnvelope: Float,
        initialTargetEnvelope: Float,
        durationSec: Float,
        var activeCycle: Long,
    ) {
        val envelopeRamp = GainRamp(initialEnvelope).apply {
            setTarget(initialTargetEnvelope, durationSec)
        }
        val envelope: Float get() = envelopeRamp.current
        val targetEnvelope: Float get() = envelopeRamp.target
    }

    private val lock = Any()
    private var ownerThread: Thread = Thread.currentThread()
    private var nextCycleToken: Long = 0L
    private var deferredCompletionStream: ActiveStream? = null
    private var deferredCompletionCycle: Long = -1L
    private var catalog: ResourceBgmComposer.Resolved = ResourceBgmComposer.EMPTY
    private var scene: BgmScene = BgmScene.SHELL
    private var masterGain: Float = UserSettings.DEFAULT_BGM_VOLUME
    private var hostPaused: Boolean = false
    private var disposed: Boolean = false

    private val duckRamp = GainRamp(1.0f)

    private var primary: ActiveStream? = null
    private var outgoing: ActiveStream? = null
    private var pendingTrackStart: Boolean = false

    private fun isSuspendedLocked(): Boolean = disposed || hostPaused || masterGain <= 0f

    val currentScene: BgmScene get() = synchronized(lock) { scene }
    val effectiveMasterGain: Float get() = synchronized(lock) { masterGain }
    val isHostPaused: Boolean get() = synchronized(lock) { hostPaused }
    val isSuspended: Boolean get() = synchronized(lock) { isSuspendedLocked() }
    val activeTrack: ResolvedBgmTrack? get() = synchronized(lock) { primary?.track }
    val activeSlot: BgmSlot? get() = synchronized(lock) { primary?.slot }
    val currentDuckFactor: Float get() = synchronized(lock) { duckRamp.current }
    val currentPrimaryVolume: Float get() = synchronized(lock) { primary?.music?.volume ?: 0f }
    val hasOpenStreams: Boolean get() = synchronized(lock) { primary != null || outgoing != null }

    fun applySettings(settings: UserSettings) {
        synchronized(lock) {
            if (disposed) return
            ownerThread = Thread.currentThread()
            val nextGain = computeEffectiveBgmGain(settings)
            val wasSuspended = isSuspendedLocked()
            masterGain = nextGain
            val nowSuspended = isSuspendedLocked()
            if (!wasSuspended && nowSuspended) {
                suspendAllStreamsLocked()
            } else if (wasSuspended && !nowSuspended) {
                resumeOrStartAfterUnsuspendLocked()
            } else if (!nowSuspended) {
                refreshStreamVolumesLocked()
            }
        }
    }

    fun applyCatalog(nextCatalog: ResourceBgmComposer.Resolved) {
        synchronized(lock) {
            if (disposed) return
            ownerThread = Thread.currentThread()
            if (catalog == nextCatalog) return
            catalog = nextCatalog
            outgoing?.let { out ->
                if (nextCatalog.tracksFor(out.slot).none { it == out.track }) {
                    closeStream(out)
                    outgoing = null
                }
            }
            reconcileSceneTargetLocked(immediateIfEmpty = true)
        }
    }

    fun setScene(nextScene: BgmScene) {
        synchronized(lock) {
            if (disposed) return
            ownerThread = Thread.currentThread()
            if (scene == nextScene && !pendingTrackStart) return
            scene = nextScene
            reconcileSceneTargetLocked(immediateIfEmpty = false)
        }
    }

    fun onHostPause() {
        synchronized(lock) {
            if (disposed || hostPaused) return
            val wasSuspended = isSuspendedLocked()
            hostPaused = true
            if (!wasSuspended) {
                suspendAllStreamsLocked()
            }
        }
    }

    fun onHostResume() {
        synchronized(lock) {
            if (disposed || !hostPaused) return
            ownerThread = Thread.currentThread()
            hostPaused = false
            if (!isSuspendedLocked()) {
                resumeOrStartAfterUnsuspendLocked()
            }
        }
    }

    fun update(deltaSeconds: Float) {
        synchronized(lock) {
            if (disposed) return
            ownerThread = Thread.currentThread()
            val dt = if (deltaSeconds.isFinite() && deltaSeconds > 0f) deltaSeconds.coerceAtMost(0.25f) else 0f
            if (isSuspendedLocked()) return

            val pendingStream = deferredCompletionStream
            val pendingCycle = deferredCompletionCycle
            deferredCompletionStream = null
            deferredCompletionCycle = -1L
            if (pendingStream != null) {
                onCompletionCycleLocked(pendingStream, pendingCycle)
            }

            if (pendingTrackStart && primary == null) {
                reconcileSceneTargetLocked(immediateIfEmpty = false)
            }

            if (duckRamp.current != duckRamp.target) {
                duckRamp.step(dt, crossfadeSeconds)
            }

            primary?.let { stream ->
                if (stream.envelope != stream.targetEnvelope) {
                    stream.envelopeRamp.step(dt, crossfadeSeconds)
                }
                if (!stream.music.isPlaying && stream.targetEnvelope > 0f) {
                    handleTrackFinishedLocked(stream)
                }
            }

            outgoing?.let { out ->
                out.envelopeRamp.step(dt, crossfadeSeconds)
                if (out.envelope <= 0.0001f) {
                    closeStream(out)
                    outgoing = null
                }
            }

            refreshStreamVolumesLocked()
        }
    }

    override fun close() {
        synchronized(lock) {
            if (disposed) return
            disposed = true
            pendingTrackStart = false
            deferredCompletionStream = null
            deferredCompletionCycle = -1L
            primary?.let(::closeStream)
            primary = null
            outgoing?.let(::closeStream)
            outgoing = null
        }
    }

    private fun reconcileSceneTargetLocked(immediateIfEmpty: Boolean) {
        val desiredSlot = resolveTargetSlot(scene)
        val desiredTracks = desiredSlot?.let { catalog.tracksFor(it) }.orEmpty()

        // Settlement with empty target slot -> keep active MATCH track (if still in catalog) and duck smoothly to 55%!
        val isSettlement = scene == BgmScene.SETTLEMENT_VICTORY ||
            scene == BgmScene.SETTLEMENT_DEFEAT ||
            scene == BgmScene.SETTLEMENT_NEUTRAL
        if (isSettlement && desiredTracks.isEmpty()) {
            val matchTracks = catalog.tracksFor(BgmSlot.MATCH)
            val active = primary
            if (active != null &&
                active.slot == BgmSlot.MATCH &&
                active.singleTrackPool == (matchTracks.size == 1) &&
                matchTracks.any { it == active.track }
            ) {
                duckRamp.setTarget(settlementDuckFactor, crossfadeSeconds)
                pendingTrackStart = false
                if (!isSuspendedLocked()) refreshStreamVolumesLocked()
                return
            }
            if (active != null && active.slot == BgmSlot.MATCH && matchTracks.isNotEmpty() && !isSuspendedLocked()) {
                // Match pack hot-swapped during ducked settlement: smoothly switch to the replacement match track while staying ducked.
                if (duckRamp.current == 1.0f && duckRamp.target == 1.0f) {
                    duckRamp.setImmediate(settlementDuckFactor)
                } else {
                    duckRamp.setTarget(settlementDuckFactor, crossfadeSeconds)
                }
                startTrackFromPoolLocked(
                    slot = BgmSlot.MATCH,
                    pool = matchTracks,
                    poolIndex = 0,
                    crossfade = true,
                    preserveDuckRamp = true,
                )
                return
            }
            // No active MATCH track (or match pack was unloaded) and no settlement track -> silent release
            duckRamp.setTarget(1.0f, crossfadeSeconds)
            fadeOutPrimaryLocked(immediate = immediateIfEmpty)
            pendingTrackStart = false
            return
        }

        // Returning from ducked settlement to MATCH with same match pool -> smoothly un-duck without restarting
        if (scene == BgmScene.MATCH) {
            val active = primary
            if (active != null &&
                active.slot == BgmSlot.MATCH &&
                active.singleTrackPool == (desiredTracks.size == 1) &&
                desiredTracks.any { it == active.track }
            ) {
                duckRamp.setTarget(1.0f, crossfadeSeconds)
                pendingTrackStart = false
                if (!isSuspendedLocked()) refreshStreamVolumesLocked()
                return
            }
        }

        duckRamp.setTarget(1.0f, crossfadeSeconds)
        if (desiredSlot == null || desiredTracks.isEmpty()) {
            fadeOutPrimaryLocked(immediate = immediateIfEmpty)
            pendingTrackStart = false
            return
        }

        val currentPrimary = primary
        if (currentPrimary != null &&
            currentPrimary.slot == desiredSlot &&
            currentPrimary.singleTrackPool == (desiredTracks.size == 1) &&
            desiredTracks.any { it == currentPrimary.track }
        ) {
            pendingTrackStart = false
            if (!isSuspendedLocked()) refreshStreamVolumesLocked()
            return
        }

        if (isSuspendedLocked()) {
            fadeOutPrimaryLocked(immediate = true)
            pendingTrackStart = true
            return
        }

        startTrackFromPoolLocked(
            slot = desiredSlot,
            pool = desiredTracks,
            poolIndex = 0,
            crossfade = currentPrimary != null || outgoing != null,
        )
    }

    private fun startTrackFromPoolLocked(
        slot: BgmSlot,
        pool: List<ResolvedBgmTrack>,
        poolIndex: Int,
        crossfade: Boolean,
        preserveDuckRamp: Boolean = false,
    ) {
        if (pool.isEmpty()) {
            fadeOutPrimaryLocked(immediate = false)
            pendingTrackStart = false
            return
        }
        val startIdx = poolIndex.coerceIn(0, pool.lastIndex)
        var chosenIdx = -1
        var chosenTrack: ResolvedBgmTrack? = null
        var openedMusic: PlaybackMusic? = null
        for (offset in pool.indices) {
            val idx = (startIdx + offset) % pool.size
            val candidate = pool[idx]
            val opened = musicFactory.open(candidate.source)
            if (opened != null) {
                chosenIdx = idx
                chosenTrack = candidate
                openedMusic = opened
                break
            }
        }
        val track = chosenTrack
        val music = openedMusic
        if (track == null || music == null) {
            // Silent zero-warning no-op when every candidate in the pool is unavailable
            fadeOutPrimaryLocked(immediate = false)
            pendingTrackStart = false
            return
        }

        val singleTrackPool = pool.size == 1
        val useNativeLoop = singleTrackPool && track.loopStartSec <= 0.0
        music.isLooping = useNativeLoop

        val initialEnv = if (crossfade && crossfadeSeconds > 0f) 0f else 1f
        val newStream = ActiveStream(
            slot = slot,
            track = track,
            poolIndex = chosenIdx,
            music = music,
            singleTrackPool = singleTrackPool,
            initialEnvelope = initialEnv,
            initialTargetEnvelope = 1f,
            durationSec = if (crossfade) crossfadeSeconds else 0f,
            activeCycle = ++nextCycleToken,
        )

        if (!useNativeLoop) {
            armCompletionListenerLocked(newStream)
        }

        // Demote previous primary to outgoing crossfade slot (baking active ducking into its fade envelope)
        primary?.let { prev ->
            outgoing?.let(::closeStream)
            val prevDuck = if (prev.slot == BgmSlot.MATCH) duckRamp.current else 1.0f
            val bakedStart = (prev.envelope * prevDuck).coerceIn(0f, 1f)
            prev.envelopeRamp.setImmediate(bakedStart)
            prev.envelopeRamp.setTarget(0f, crossfadeSeconds)
            if (crossfade && crossfadeSeconds > 0f && bakedStart > 0.001f) {
                outgoing = prev
            } else {
                closeStream(prev)
                outgoing = null
            }
        }
        if (!preserveDuckRamp) {
            duckRamp.setImmediate(1.0f)
        }

        primary = newStream
        pendingTrackStart = false
        music.volume = computeStreamVolumeLocked(newStream)
        music.play()
        refreshStreamVolumesLocked()
    }

    private fun armCompletionListenerLocked(stream: ActiveStream) {
        val expectedCycle = stream.activeCycle
        stream.music.setOnCompletionListener {
            val handleNow = synchronized(lock) {
                if (disposed || primary !== stream || stream.activeCycle != expectedCycle) {
                    return@setOnCompletionListener
                }
                if (!isSuspendedLocked() && Thread.currentThread() === ownerThread) {
                    true
                } else {
                    deferredCompletionStream = stream
                    deferredCompletionCycle = expectedCycle
                    false
                }
            }
            if (handleNow) {
                synchronized(lock) {
                    onCompletionCycleLocked(stream, expectedCycle)
                }
            }
        }
    }

    private fun onCompletionCycleLocked(stream: ActiveStream, expectedCycle: Long) {
        if (disposed || isSuspendedLocked() || primary !== stream || stream.activeCycle != expectedCycle) return
        if (stream.music.isPlaying) return
        handleTrackFinishedLocked(stream)
    }

    private fun handleTrackFinishedLocked(stream: ActiveStream) {
        if (disposed || isSuspendedLocked() || primary !== stream) return
        if (deferredCompletionStream === stream) {
            deferredCompletionStream = null
            deferredCompletionCycle = -1L
        }
        val pool = catalog.tracksFor(stream.slot)
        if (pool.isEmpty()) {
            fadeOutPrimaryLocked(immediate = true)
            return
        }
        if (stream.singleTrackPool && pool.size == 1) {
            stream.activeCycle = ++nextCycleToken
            armCompletionListenerLocked(stream)
            val targetSec = stream.track.loopStartSec.toFloat().coerceAtLeast(0f)
            stream.music.play()
            if (targetSec > 0f) {
                stream.music.positionSeconds = targetSec
            }
            stream.music.volume = computeStreamVolumeLocked(stream)
            return
        }
        val nextIdx = nextTrackIndexPicker(pool.size, stream.poolIndex).coerceIn(0, pool.lastIndex)
        startTrackFromPoolLocked(
            slot = stream.slot,
            pool = pool,
            poolIndex = nextIdx,
            crossfade = false,
            preserveDuckRamp = true,
        )
    }

    private fun fadeOutPrimaryLocked(immediate: Boolean) {
        if (immediate || crossfadeSeconds <= 0f || isSuspendedLocked()) {
            primary?.let(::closeStream)
            primary = null
            outgoing?.let(::closeStream)
            outgoing = null
            duckRamp.setImmediate(1.0f)
            return
        }
        val active = primary ?: return
        primary = null
        outgoing?.let(::closeStream)
        val activeDuck = if (active.slot == BgmSlot.MATCH) duckRamp.current else 1.0f
        val bakedStart = (active.envelope * activeDuck).coerceIn(0f, 1f)
        active.envelopeRamp.setImmediate(bakedStart)
        active.envelopeRamp.setTarget(0f, crossfadeSeconds)
        outgoing = active
        duckRamp.setImmediate(1.0f)
    }

    private fun suspendAllStreamsLocked() {
        outgoing?.let(::closeStream)
        outgoing = null
        primary?.let { stream ->
            if (!stream.music.isPlaying && stream.targetEnvelope > 0f && deferredCompletionStream == null) {
                deferredCompletionStream = stream
                deferredCompletionCycle = stream.activeCycle
            }
            stream.music.pause()
            stream.music.volume = 0f
        }
    }

    private fun resumeOrStartAfterUnsuspendLocked() {
        val active = primary
        if (active != null && !pendingTrackStart) {
            val pendingStream = deferredCompletionStream
            val pendingCycle = deferredCompletionCycle
            if (pendingStream === active && pendingCycle == active.activeCycle) {
                deferredCompletionStream = null
                deferredCompletionCycle = -1L
                handleTrackFinishedLocked(active)
                refreshStreamVolumesLocked()
                return
            }
            active.music.volume = computeStreamVolumeLocked(active)
            active.music.play()
            refreshStreamVolumesLocked()
        } else {
            reconcileSceneTargetLocked(immediateIfEmpty = true)
        }
    }

    private fun refreshStreamVolumesLocked() {
        primary?.let { it.music.volume = computeStreamVolumeLocked(it) }
        outgoing?.let { it.music.volume = computeStreamVolumeLocked(it) }
    }

    private fun computeStreamVolumeLocked(stream: ActiveStream): Float {
        if (isSuspendedLocked()) return 0f
        val duck = if (stream === primary && stream.slot == BgmSlot.MATCH) duckRamp.current else 1.0f
        return (masterGain * stream.track.gain * stream.envelope * duck).coerceIn(0f, 1f)
    }

    private fun closeStream(stream: ActiveStream) {
        if (deferredCompletionStream === stream) {
            deferredCompletionStream = null
            deferredCompletionCycle = -1L
        }
        runCatching { stream.music.setOnCompletionListener(null) }
        runCatching { stream.music.stop() }
        runCatching { stream.music.close() }
    }

    private fun resolveTargetSlot(targetScene: BgmScene): BgmSlot? = when (targetScene) {
        BgmScene.SHELL -> BgmSlot.SHELL
        BgmScene.MATCH -> BgmSlot.MATCH
        BgmScene.SETTLEMENT_VICTORY -> BgmSlot.SETTLEMENT_VICTORY
        BgmScene.SETTLEMENT_DEFEAT -> BgmSlot.SETTLEMENT_DEFEAT
        BgmScene.SETTLEMENT_NEUTRAL -> null
    }

    companion object {
        const val DEFAULT_CROSSFADE_SEC: Float = 1.2f
        const val SETTLEMENT_DUCKING_FACTOR: Float = 0.55f

        fun computeEffectiveBgmGain(settings: UserSettings): Float =
            if (settings.muted) 0f else (settings.masterVolume * settings.bgmVolume).coerceIn(0f, 1f)
    }
}
