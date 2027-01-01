package com.rustedwarfare.reforge.client.audio

import com.rustedwarfare.reforge.client.UserSettings
import com.rustedwarfare.reforge.client.assets.BgmAudioSource
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Collections
import java.util.Random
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
    private val random: Random = Random(),
    private val duration: (BgmAudioSource) -> Float? = ::vorbisSeconds,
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
        val lengthSeconds: Float?,
        val music: PlaybackMusic,
        val singleTrackPool: Boolean,
        initialEnvelope: Float,
        initialTargetEnvelope: Float,
        var durationSec: Float,
        var activeCycle: Long,
    ) {
        val envelopeRamp = GainRamp(initialEnvelope).apply {
            setTarget(initialTargetEnvelope, durationSec)
        }
        val envelope: Float get() = envelopeRamp.current
        val targetEnvelope: Float get() = envelopeRamp.target
    }

    private class Bag {
        val remaining = mutableListOf<Int>()
        var last: Int = -1
    }

    private val failedTracks = mutableSetOf<BgmAudioSource>()
    private data class Timing(val size: Long, val modified: java.nio.file.attribute.FileTime?, val seconds: Float?)
    private val timings = mutableMapOf<BgmAudioSource, Timing>()

    private fun sourceKey(source: BgmAudioSource) =
        if (source is BgmAudioSource.LocalFile) BgmAudioSource.LocalFile(source.path.toAbsolutePath().normalize()) else source

    private fun scanOnce(source: BgmAudioSource): Float? {
        val key = sourceKey(source)
        val attrs = if (key is BgmAudioSource.LocalFile) runCatching {
            Files.readAttributes(key.path, java.nio.file.attribute.BasicFileAttributes::class.java)
        }.getOrNull() else null
        val size = attrs?.size() ?: -1L
        val modified = attrs?.lastModifiedTime()
        val previous = timings[key]
        if (previous != null && previous.size == size && previous.modified == modified) return previous.seconds
        val seconds = duration(key)
        timings[key] = Timing(size, modified, seconds)
        return seconds
    }

    private val bags = mutableMapOf<BgmSlot, Bag>()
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
    val credits: List<ResolvedBgmTrack> get() = synchronized(lock) {
        Collections.unmodifiableList(catalog.slots.values.flatten().distinct())
    }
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
            for (slot in BgmSlot.entries) {
                val next = nextCatalog.tracksFor(slot)
                if (next != catalog.tracksFor(slot)) {
                    bags.remove(slot)
                    val current = primary?.takeIf { it.slot == slot }?.track
                    val retained = next.indexOfFirst { it == current }
                    if (retained >= 0 && next.size > 1) {
                        bags[slot] = Bag().apply {
                            last = retained
                            remaining.addAll(next.indices.filter { it != retained })
                            Collections.shuffle(remaining, random)
                        }
                    }
                }
            }
            failedTracks.clear()
            timings.keys.retainAll(nextCatalog.slots.values.flatten().mapTo(mutableSetOf()) { sourceKey(it.source) })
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
                    stream.envelopeRamp.step(dt, stream.durationSec)
                }
                if (!stream.music.isPlaying && stream.targetEnvelope > 0f) {
                    handleTrackFinishedLocked(stream)
                }
            }

            outgoing?.let { out ->
                out.envelopeRamp.step(dt, out.durationSec)
                if (out.envelope <= 0.0001f) {
                    closeStream(out)
                    outgoing = null
                }
            }

            // Start the next decoder before EOS. A late completion cannot overlap an ended stream.
            primary?.let { active ->
                val length = active.lengthSeconds
                if (length != null && outgoing == null && active.music.isPlaying && active.envelope == 1f &&
                    active.music.positionSeconds >= length - minOf(crossfadeSeconds, length / 2)
                ) {
                    startTrackFromPoolLocked(active.slot, catalog.tracksFor(active.slot), true, preserveDuckRamp = true)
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
            crossfade = currentPrimary != null || outgoing != null,
        )
    }

    // Probe muted before publishing the stream or demoting the old primary.
    private fun openPlaying(track: ResolvedBgmTrack, single: Boolean): PlaybackMusic? {
        if (sourceKey(track.source) in failedTracks) return null
        val music = musicFactory.open(track.source) ?: return null
        music.isLooping = single && track.loopStartSec <= 0.0
        music.volume = 0f
        if (runCatching { music.play() }.getOrDefault(false)) return music
        failedTracks.add(sourceKey(track.source))
        runCatching { music.close() }
        return null
    }

    private fun restart(stream: ActiveStream): Boolean {
        if (runCatching { stream.music.play() }.getOrDefault(false)) return true
        failedTracks.add(sourceKey(stream.track.source))
        if (primary === stream) primary = null
        if (outgoing === stream) outgoing = null
        closeStream(stream)
        return false
    }

    private fun openNext(slot: BgmSlot, pool: List<ResolvedBgmTrack>): Pair<ResolvedBgmTrack, PlaybackMusic>? {
        if (pool.size == 1) return openPlaying(pool.first(), true)?.let { pool.first() to it }
        val bag = bags.getOrPut(slot) { Bag() }
        val failed = mutableSetOf<Int>()
        while (failed.size < pool.size) {
            if (bag.remaining.isEmpty()) {
                bag.remaining.addAll(pool.indices.filterNot { it in failed })
                Collections.shuffle(bag.remaining, random)
            }
            // Recheck the boundary after *each* failed open, too.
            val pick = bag.remaining.indexOfFirst { it != bag.last }.coerceAtLeast(0)
            val index = bag.remaining.removeAt(pick)
            val track = pool[index]
            val music = openPlaying(track, false)
            if (music != null) {
                bag.last = index
                return track to music
            }
            failed += index
        }
        return null
    }

    private fun startTrackFromPoolLocked(
        slot: BgmSlot,
        pool: List<ResolvedBgmTrack>,
        crossfade: Boolean,
        preserveDuckRamp: Boolean = false,
    ) {
        if (pool.isEmpty()) {
            fadeOutPrimaryLocked(immediate = false)
            pendingTrackStart = false
            return
        }
        val opened = openNext(slot, pool)
        val track = opened?.first
        val music = opened?.second
        if (track == null || music == null) {
            // Silent zero-warning no-op when every candidate in the pool is unavailable
            fadeOutPrimaryLocked(immediate = false)
            pendingTrackStart = false
            return
        }

        val singleTrackPool = pool.size == 1
        val useNativeLoop = singleTrackPool && track.loopStartSec <= 0.0

        val length = if (singleTrackPool || crossfadeSeconds <= 0f) null else scanOnce(track.source)
        // Both envelopes must finish before EOS and before the next short track needs its own tail.
        val remaining = primary?.let { old -> old.lengthSeconds?.minus(old.music.positionSeconds) }
        val overlap = if (!crossfade) 0f else minOf(
            crossfadeSeconds, remaining?.coerceAtLeast(0f) ?: crossfadeSeconds, length?.div(2f) ?: crossfadeSeconds,
        )
        val initialEnv = if (overlap > 0f) 0f else 1f
        val newStream = ActiveStream(
            slot = slot,
            track = track,
            lengthSeconds = length,
            music = music,
            singleTrackPool = singleTrackPool,
            initialEnvelope = initialEnv,
            initialTargetEnvelope = 1f,
            durationSec = overlap,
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
            prev.durationSec = overlap
            prev.envelopeRamp.setTarget(0f, overlap)
            if (overlap > 0f && bakedStart > 0.001f) {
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
            if (!restart(stream)) return
            if (targetSec > 0f) {
                stream.music.positionSeconds = targetSec
            }
            stream.music.volume = computeStreamVolumeLocked(stream)
            return
        }
        // End-of-stream fallback for unreadable timing metadata or a delayed frame.
        startTrackFromPoolLocked(
            slot = stream.slot,
            pool = pool,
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
        active.durationSec = crossfadeSeconds
        active.envelopeRamp.setTarget(0f, crossfadeSeconds)
        outgoing = active
        duckRamp.setImmediate(1.0f)
    }

    private fun suspendAllStreamsLocked() {
        outgoing?.let { stream ->
            if (stream.music.isPlaying && primary != null) {
                stream.music.pause()
                stream.music.volume = 0f
            } else {
                closeStream(stream)
                outgoing = null
            }
        }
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
            outgoing?.let { restart(it) }
            active.music.volume = computeStreamVolumeLocked(active)
            if (!restart(active)) reconcileSceneTargetLocked(immediateIfEmpty = true)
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

/** Read only Ogg page headers and the Vorbis identification packet. Never decode PCM here. */
internal fun vorbisSeconds(source: BgmAudioSource): Float? = runCatching {
    val stream = when (source) {
        is BgmAudioSource.LocalFile -> Files.newInputStream(source.path)
        is BgmAudioSource.Classpath -> ClientBgmController::class.java.classLoader?.getResourceAsStream(source.resourcePath)
    } ?: return null
    DataInputStream(stream).use { input ->
        val header = ByteBuffer.allocate(27).order(ByteOrder.LITTLE_ENDIAN)
        val sizes = ByteArray(255)
        val ident = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        var rate = 0
        var serial = 0
        var total = 0L
        repeat(16_384) { page ->
            input.readFully(header.array())
            if (header.getInt(0) != 0x5367674f || header.get(4).toInt() != 0) return null
            val segments = header.get(26).toInt() and 255
            input.readFully(sizes, 0, segments)
            var payload = 0
            for (i in 0 until segments) payload += sizes[i].toInt() and 255
            total += 27 + segments + payload
            if (total > 128L * 1024 * 1024) return null
            if (page == 0) {
                if (payload < 16) return null
                input.readFully(ident.array())
                if (ident.get(0).toInt() != 1 || String(ident.array(), 1, 6, Charsets.US_ASCII) != "vorbis") return null
                payload -= 16
                serial = header.getInt(14)
                rate = ident.getInt(12)
                if (rate <= 0) return null
            }
            if (header.getInt(14) != serial) return null
            if (header.get(5).toInt() and 4 != 0) {
                return (header.getLong(6).toFloat() / rate).takeIf { it > 0f }
            }
            if (input.skipBytes(payload) != payload) return null
        }
        null
    }
}.getOrNull()
