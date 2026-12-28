package com.rustedwarfare.reforge.client.audio
import com.rustedwarfare.reforge.core.sim.AuthorizedSoundBatch
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SoundListener
import java.nio.file.Path
import kotlin.random.Random
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.render.*

interface PlaybackSound : AutoCloseable {
    fun play(volume: Float, pitch: Float): Long
    fun stop()
}

fun interface PlaybackSoundFactory {
    fun load(sound: PreparedResourceSound): PlaybackSound
    fun loadNative(sound: PreparedResourceSound): PlaybackSound = load(sound)
    fun loadMapSound(path: Path): PlaybackSound? = null
}

internal fun MapProjection.soundListener(): SoundListener {
    if (!overscrollFenceEnabled) {
        return SoundListener(camera.center, (mapArea.width / scale / 2).toFloat(), camera.zoom.toFloat())
    }
    val safeScale = scale.coerceAtLeast(1e-6)
    val halfInsetWorld = (sidebarRightInset.coerceAtLeast(0.0) * 0.5) / safeScale
    val inMapCenter = Position(
        (camera.center.x - halfInsetWorld).coerceIn(0.0, worldWidth),
        camera.center.y.coerceIn(0.0, worldHeight),
    )
    return SoundListener(
        center = inMapCenter,
        halfWidth = (mapArea.width / safeScale / 2.0).toFloat().coerceAtLeast(1e-3f),
        zoom = camera.zoom.toFloat().coerceIn(0.01f, 4f),
    )
}

/** One accepted world and one set of fixed sound objects, owned by the presentation thread. */
class SoundPlayback internal constructor(
    initial: AuthorizedSoundBatch,
    private val resources: ResolvedResourceSounds,
    private val factory: PlaybackSoundFactory,
    private val evidence: ClientEvidence,
    private val drawTicket: (Long) -> Long,
) : AutoCloseable {
    var volumeMultiplierProvider: () -> Float = { 1f }
    /** Pure client presentation pitch jitter supplier (`[0.95f, 1.05f]`); injectable for tests. */
    internal var drawPitchMultiplier: () -> Float = ::defaultWeaponPitchJitter
    /** Cross-frame minimum replay cooldown per sound file (`ENG-P024-009`, default 3 frames ≈ 50ms @ 60fps). */
    var minReplayCooldownFrames: Long = DEFAULT_MIN_REPLAY_COOLDOWN_FRAMES
    /** Minimum simulation-step spacing below which rapid cross-frame replays are throttled (preserves normal reload cycles in headless tests). */
    var minReplayCooldownSteps: Long = DEFAULT_MIN_REPLAY_COOLDOWN_STEPS
    /** Wall-clock override allowing replay at low FPS once >= 45ms elapsed even within cooldown frames. */
    var minReplayCooldownNanos: Long = DEFAULT_MIN_REPLAY_COOLDOWN_NANOS
    /** Concurrent active voice cap per event within [concurrentWindowFrames] to prevent volley clipping (`ENG-P024-009`). */
    var maxConcurrentPerEvent: Int = DEFAULT_MAX_CONCURRENT_PER_EVENT
    var concurrentWindowFrames: Long = DEFAULT_CONCURRENT_WINDOW_FRAMES
    internal var nowNanosProvider: () -> Long = { System.nanoTime() }
    constructor(initial: AuthorizedSoundBatch, resources: ResolvedResourceSounds, factory: PlaybackSoundFactory,
        evidence: ClientEvidence = ClientEvidence.NONE) :
        this(initial, resources, factory, evidence, { Random.Default.nextLong(it) })
    private var world = initial.world
    private var serial = initial.serial
    private var step = initial.stepIndex
    internal var mapSounds = emptyMap<String, com.rustedwarfare.reforge.core.content.MapPackageBinaryAsset>()
    private val mapFiles = mutableMapOf<String, Path>()
    private val sounds = linkedMapOf<Path, PlaybackSound>()
    private val played = mutableSetOf<Path>()
    private val lastPlayedFrameByPath = HashMap<Path, Long>()
    private val lastPlayedStepByPath = HashMap<Path, Long>()
    private val lastPlayedNanosByPath = HashMap<Path, Long>()
    private val activeEventVoiceFrames = HashMap<ResourceId, ArrayDeque<Long>>()
    private var closed = false
    private var frame = 0L

    init {
        try {
            for (sound in resources.sounds.values) if (sound.path !in sounds) sounds[sound.path] = factory.load(sound)
            evidence.record("sound-objects-ready") { mapOf("objects" to sounds.size,
                "resources" to resources.sounds.mapKeys { it.key.value }.mapValues { (_, sound) ->
                    mapOf("path" to sound.path.toString(), "sha256" to sound.sha256) }) }
        } catch (failure: Exception) {
            try { close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    fun beginFrame() { if (!closed) { played.clear(); frame = Math.addExact(frame, 1L) } }

    /**
     * Explicitly rebinds authorized world identity, serial, and step cursor to [baseline] and
     * clears per-path cooldown/concurrency state after a replay driver replacement or spectator
     * listener switch, while keeping foreign world rejection intact for un-rebound batches.
     */
    internal fun rebindBaseline(baseline: AuthorizedSoundBatch) {
        if (closed) return
        world = baseline.world
        serial = baseline.serial
        step = baseline.stepIndex
        played.clear()
        lastPlayedFrameByPath.clear()
        lastPlayedStepByPath.clear()
        lastPlayedNanosByPath.clear()
        activeEventVoiceFrames.clear()
    }

    fun consume(batch: AuthorizedSoundBatch) {
        if (closed || batch.world !== world || batch.serial <= serial || batch.stepIndex <= step) return
        serial = batch.serial; step = batch.stepIndex
        for (request in batch.sounds) {
            if (request.eventId.startsWith("assets/sounds/")) {
                playMapCue(request)
                continue
            }
            val choices = batch.candidates(request.eventId)
            val candidate = if (choices.isEmpty()) null else choices[drawTicket(choices.size.toLong()).toInt()]
            val name = candidate?.event ?: request.eventId
            val event = try {
                ResourceId.parse(if (':' in name) name else "reforge:events/$name")
            } catch (_: IllegalArgumentException) {
                continue
            }
            val file = candidate?.file
            val resource: ResourceId
            val prepared: PreparedResourceSound
            if (file == null) {
                val table = resources.events[event] ?: continue
                resource = checkNotNull(resources.choose(event, drawTicket(table.totalWeight))).sound
                prepared = resources.sounds.getValue(resource)
            } else {
                resource = ResourceId.parse("native:samples/" + file.identity.sha256)
                prepared = PreparedResourceSound(file.identity.path, file.channels, file.rate, file.frames,
                    file.identity.bytes.toInt(), file.identity.sha256)
            }
            // Admission is already complete. Aliases share the accepted fixed file and backend object.
            if (!played.add(prepared.path)) continue
            val nowNs = nowNanosProvider()
            val lastFrame = lastPlayedFrameByPath[prepared.path]
            val lastStep = lastPlayedStepByPath[prepared.path]
            val lastNs = lastPlayedNanosByPath[prepared.path]
            if (lastFrame != null && minReplayCooldownFrames > 0L) {
                val frameDelta = frame - lastFrame
                val stepDelta = if (lastStep != null) (batch.stepIndex - lastStep).coerceAtLeast(0L) else Long.MAX_VALUE
                val wallDelta = if (lastNs != null) (nowNs - lastNs).coerceAtLeast(0L) else Long.MAX_VALUE
                if (frameDelta < minReplayCooldownFrames && stepDelta < minReplayCooldownSteps && wallDelta < minReplayCooldownNanos) {
                    evidence.record("sound-play-throttled") {
                        soundPlayFields(event, resource, prepared, request.volume, request.pitch, batch, frame) +
                            ("reason" to "cooldown")
                    }
                    continue
                }
            }
            if (maxConcurrentPerEvent > 0) {
                val voices = activeEventVoiceFrames.getOrPut(event) { ArrayDeque() }
                while (voices.isNotEmpty() && frame - voices.first() >= concurrentWindowFrames) {
                    voices.removeFirst()
                }
                if (voices.size >= maxConcurrentPerEvent) {
                    evidence.record("sound-play-throttled") {
                        soundPlayFields(event, resource, prepared, request.volume, request.pitch, batch, frame) +
                            ("reason" to "concurrency-cap")
                    }
                    continue
                }
            }
            try {
                val gain = volumeMultiplierProvider().takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 1f
                val effectivePitch = resolveEffectivePitch(event, request.pitch)
                val sample = sounds.getOrPut(prepared.path) {
                    check(file != null && file.identity.verifyStable() is com.rustedwarfare.reforge.core.content.ContentResult.Success)
                    factory.loadNative(prepared)
                }
                val voice = sample.play((request.volume * (candidate?.volume ?: 1f) * gain).coerceIn(0f, 1f), effectivePitch)
                check(voice >= 0) { "Audio backend rejected the playback request" }
                lastPlayedFrameByPath[prepared.path] = frame
                lastPlayedStepByPath[prepared.path] = batch.stepIndex
                lastPlayedNanosByPath[prepared.path] = nowNs
                if (maxConcurrentPerEvent > 0) {
                    activeEventVoiceFrames.getOrPut(event) { ArrayDeque() }.addLast(frame)
                }
                evidence.record("sound-play-requested") {
                    soundPlayFields(event, resource, prepared, request.volume, effectivePitch, batch, frame) + ("voice" to voice)
                }
            } catch (failure: Exception) {
                evidence.record("sound-play-failed") {
                    soundPlayFields(event, resource, prepared, request.volume, request.pitch, batch, frame) +
                        ("message" to (failure.message ?: failure.javaClass.name))
                }
            }
        }
    }

    private fun playMapCue(request: com.rustedwarfare.reforge.core.sim.AuthorizedSound) {
        val asset = mapSounds[request.eventId] ?: return
        try {
            // Only the backend sees the private file. The archive path is never a host filename.
            val path = mapFiles.getOrPut(request.eventId) {
                val temp = java.nio.file.Files.createTempFile("map-sample-", ".ogg")
                try {
                    java.nio.file.Files.write(temp, asset.bytes())
                } catch (failure: Exception) {
                    java.nio.file.Files.deleteIfExists(temp)
                    throw failure
                }
            }
            if (!played.add(path)) return
            if (frame - (lastPlayedFrameByPath[path] ?: -minReplayCooldownFrames) < minReplayCooldownFrames) return
            val clip = sounds.getOrPut(path) { factory.loadMapSound(path) ?: return }
            val gain = volumeMultiplierProvider().takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 1f
            val voice = clip.play((request.volume * gain).coerceIn(0f, 1f), request.pitch)
            check(voice >= 0)
            lastPlayedFrameByPath[path] = frame
        } catch (failure: Exception) {
            evidence.record("map-sound-failed") { mapOf("event" to request.eventId, "reason" to failure.javaClass.simpleName) }
        }
    }

    internal fun resolveEffectivePitch(event: ResourceId, basePitch: Float): Float {
        if (isPitchJitterExempt(event)) {
            return 1.0f
        }
        val jitter = drawPitchMultiplier().takeIf(Float::isFinite)?.coerceIn(PITCH_JITTER_MIN, PITCH_JITTER_MAX) ?: 1.0f
        return (basePitch * jitter).coerceIn(0.5f, 2.0f)
    }

    private fun soundPlayFields(
        event: ResourceId,
        resource: ResourceId,
        prepared: PreparedResourceSound,
        volume: Float,
        pitch: Float,
        batch: AuthorizedSoundBatch,
        currentFrame: Long,
    ): Map<String, Any?> = mapOf(
        "eventId" to event.value,
        "resourceId" to resource.value,
        "path" to prepared.path.toString(),
        "sha256" to prepared.sha256,
        "volume" to volume,
        "pitch" to pitch,
        "pan" to 0f,
        "step" to batch.stepIndex,
        "serial" to batch.serial,
        "frame" to currentFrame,
    )

    override fun close() {
        if (closed) return
        closed = true; played.clear()
        val count = sounds.size
        var first: Exception? = null
        for (sound in sounds.values) for (cleanup in listOf<() -> Unit>({ sound.stop() }, { sound.close() })) {
            try { cleanup() } catch (failure: Exception) { if (first == null) first = failure else first.addSuppressed(failure) }
        }
        sounds.clear()
        for (path in mapFiles.values) {
            try { java.nio.file.Files.deleteIfExists(path) } catch (failure: Exception) {
                if (first == null) first = failure else first.addSuppressed(failure)
            }
        }
        mapFiles.clear()
        mapSounds = emptyMap()
        lastPlayedFrameByPath.clear()
        lastPlayedStepByPath.clear()
        lastPlayedNanosByPath.clear()
        activeEventVoiceFrames.clear()
        evidence.record("sound-objects-closed") { mapOf("objects" to count, "cleanupPassed" to (first == null)) }
        first?.let { throw it }
    }

    companion object {
        const val DEFAULT_MIN_REPLAY_COOLDOWN_FRAMES: Long = 3L
        const val DEFAULT_MIN_REPLAY_COOLDOWN_STEPS: Long = 3L
        const val DEFAULT_MIN_REPLAY_COOLDOWN_NANOS: Long = 45_000_000L
        const val DEFAULT_MAX_CONCURRENT_PER_EVENT: Int = 3
        const val DEFAULT_CONCURRENT_WINDOW_FRAMES: Long = 15L
        const val PITCH_JITTER_MIN: Float = 0.95f
        const val PITCH_JITTER_MAX: Float = 1.05f

        private val FIXED_UNIT_PITCH_EVENTS: Set<ResourceId> = setOf(
            ResourceId.parse("reforge:events/alert-warning"),
            ResourceId.parse("reforge:events/nuke-launch"),
        )

        /** Pure client presentation random pitch multiplier in `[0.95f, 1.05f]`; never touches core simulation RNG. */
        internal fun defaultWeaponPitchJitter(): Float =
            PITCH_JITTER_MIN + Random.Default.nextFloat() * (PITCH_JITTER_MAX - PITCH_JITTER_MIN)

        /**
         * Canonical strategic global warning sirens (`reforge:events/alert-warning`,
         * `reforge:events/nuke-launch`) lock final playback pitch strictly to `1.0f`.
         */
        internal fun isPitchJitterExempt(event: ResourceId): Boolean =
            event in FIXED_UNIT_PITCH_EVENTS

        fun listener(projection: MapProjection): SoundListener = projection.soundListener()
    }
}
