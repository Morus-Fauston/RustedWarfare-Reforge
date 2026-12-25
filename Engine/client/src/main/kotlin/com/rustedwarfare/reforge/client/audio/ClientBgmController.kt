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
 * Pure-client single-track streaming BGM lifecycle controller (`ENG-P041-004` / `ADR-031` Decision 5):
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

    private class ActiveStream(
        val slot: BgmSlot,
        val track: ResolvedBgmTrack,
        val poolIndex: Int,
        val music: PlaybackMusic,
        val singleTrackPool: Boolean,
        var envelope: Float,
        var targetEnvelope: Float,
    )

    private val lock = Any()
    private var catalog: ResourceBgmComposer.Resolved = ResourceBgmComposer.EMPTY
    private var scene: BgmScene = BgmScene.SHELL
    private var masterGain: Float = UserSettings.DEFAULT_BGM_VOLUME
    private var hostPaused: Boolean = false
    private var disposed: Boolean = false

    private var currentDuck: Float = 1.0f
    private var targetDuck: Float = 1.0f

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
    val currentDuckFactor: Float get() = synchronized(lock) { currentDuck }
    val currentPrimaryVolume: Float get() = synchronized(lock) { primary?.music?.volume ?: 0f }
    val hasOpenStreams: Boolean get() = synchronized(lock) { primary != null || outgoing != null }

    fun applySettings(settings: UserSettings) {
        synchronized(lock) {
            if (disposed) return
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
            if (catalog == nextCatalog) return
            catalog = nextCatalog
            reconcileSceneTargetLocked(immediateIfEmpty = true)
        }
    }

    fun setScene(nextScene: BgmScene) {
        synchronized(lock) {
            if (disposed) return
            if (scene == nextScene && !pendingTrackStart) return
            scene = nextScene
            reconcileSceneTargetLocked(immediateIfEmpty = false)
        }
    }

    fun onHostPause() {
        synchronized(lock) {
            if (disposed || hostPaused) return
            hostPaused = true
            suspendAllStreamsLocked()
        }
    }

    fun onHostResume() {
        synchronized(lock) {
            if (disposed || !hostPaused) return
            hostPaused = false
            if (!isSuspendedLocked()) {
                resumeOrStartAfterUnsuspendLocked()
            }
        }
    }

    fun update(deltaSeconds: Float) {
        synchronized(lock) {
            if (disposed) return
            val dt = if (deltaSeconds.isFinite() && deltaSeconds > 0f) deltaSeconds.coerceAtMost(0.25f) else 0f
            if (isSuspendedLocked()) return

            if (pendingTrackStart && primary == null) {
                reconcileSceneTargetLocked(immediateIfEmpty = false)
            }

            if (currentDuck != targetDuck) {
                currentDuck = stepLinear(currentDuck, targetDuck, dt, crossfadeSeconds)
            }

            primary?.let { stream ->
                if (stream.envelope != stream.targetEnvelope) {
                    stream.envelope = stepLinear(stream.envelope, stream.targetEnvelope, dt, crossfadeSeconds)
                }
                if (!stream.music.isPlaying && stream.targetEnvelope > 0f) {
                    handleTrackFinishedLocked(stream)
                }
            }

            outgoing?.let { out ->
                out.envelope = stepLinear(out.envelope, 0f, dt, crossfadeSeconds)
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
                targetDuck = settlementDuckFactor
                pendingTrackStart = false
                if (!isSuspendedLocked()) refreshStreamVolumesLocked()
                return
            }
            if (active != null && active.slot == BgmSlot.MATCH && matchTracks.isNotEmpty() && !isSuspendedLocked()) {
                // Match pack hot-swapped during ducked settlement: smoothly switch to the replacement match track while staying ducked.
                startTrackFromPoolLocked(
                    slot = BgmSlot.MATCH,
                    pool = matchTracks,
                    poolIndex = 0,
                    crossfade = true,
                    initialDuck = settlementDuckFactor,
                    nextTargetDuck = settlementDuckFactor,
                )
                return
            }
            // No active MATCH track (or match pack was unloaded) and no settlement track -> silent release
            targetDuck = 1.0f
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
                targetDuck = 1.0f
                pendingTrackStart = false
                if (!isSuspendedLocked()) refreshStreamVolumesLocked()
                return
            }
        }

        targetDuck = 1.0f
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
        initialDuck: Float = 1.0f,
        nextTargetDuck: Float = 1.0f,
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
            envelope = initialEnv,
            targetEnvelope = 1f,
        )

        if (!useNativeLoop) {
            music.setOnCompletionListener {
                synchronized(lock) {
                    if (!disposed && !isSuspendedLocked() && primary === newStream) {
                        handleTrackFinishedLocked(newStream)
                    }
                }
            }
        }

        // Demote previous primary to outgoing crossfade slot (baking active ducking into its fade envelope)
        primary?.let { prev ->
            outgoing?.let(::closeStream)
            val prevDuck = if (prev.slot == BgmSlot.MATCH) currentDuck else 1.0f
            prev.envelope = (prev.envelope * prevDuck).coerceIn(0f, 1f)
            prev.targetEnvelope = 0f
            if (crossfade && crossfadeSeconds > 0f && prev.envelope > 0.001f) {
                outgoing = prev
            } else {
                closeStream(prev)
                outgoing = null
            }
        }
        currentDuck = initialDuck
        targetDuck = nextTargetDuck

        primary = newStream
        pendingTrackStart = false
        music.volume = computeStreamVolumeLocked(newStream)
        music.play()
        refreshStreamVolumesLocked()
    }

    private fun handleTrackFinishedLocked(stream: ActiveStream) {
        if (disposed || isSuspendedLocked() || primary !== stream) return
        val pool = catalog.tracksFor(stream.slot)
        if (pool.isEmpty()) {
            fadeOutPrimaryLocked(immediate = true)
            return
        }
        if (stream.singleTrackPool && pool.size == 1) {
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
            initialDuck = currentDuck,
            nextTargetDuck = targetDuck,
        )
    }

    private fun fadeOutPrimaryLocked(immediate: Boolean) {
        val active = primary ?: return
        primary = null
        if (immediate || crossfadeSeconds <= 0f || isSuspendedLocked()) {
            closeStream(active)
            outgoing?.let(::closeStream)
            outgoing = null
            currentDuck = 1.0f
            targetDuck = 1.0f
            return
        }
        outgoing?.let(::closeStream)
        val activeDuck = if (active.slot == BgmSlot.MATCH) currentDuck else 1.0f
        active.envelope = (active.envelope * activeDuck).coerceIn(0f, 1f)
        active.targetEnvelope = 0f
        outgoing = active
        currentDuck = 1.0f
        targetDuck = 1.0f
    }

    private fun suspendAllStreamsLocked() {
        outgoing?.let(::closeStream)
        outgoing = null
        primary?.let { stream ->
            stream.music.pause()
            stream.music.volume = 0f
        }
    }

    private fun resumeOrStartAfterUnsuspendLocked() {
        val active = primary
        if (active != null && !pendingTrackStart) {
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
        val duck = if (stream === primary && stream.slot == BgmSlot.MATCH) currentDuck else 1.0f
        return (masterGain * stream.track.gain * stream.envelope * duck).coerceIn(0f, 1f)
    }

    private fun closeStream(stream: ActiveStream) {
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

    private fun stepLinear(current: Float, target: Float, dt: Float, duration: Float): Float {
        if (duration <= 0f) return target
        val maxDelta = dt / duration
        return when {
            current < target -> (current + maxDelta).coerceAtMost(target)
            current > target -> (current - maxDelta).coerceAtLeast(target)
            else -> target
        }
    }

    companion object {
        const val DEFAULT_CROSSFADE_SEC: Float = 1.2f
        const val SETTLEMENT_DUCKING_FACTOR: Float = 0.55f

        fun computeEffectiveBgmGain(settings: UserSettings): Float =
            if (settings.muted) 0f else (settings.masterVolume * settings.bgmVolume).coerceIn(0f, 1f)
    }
}
