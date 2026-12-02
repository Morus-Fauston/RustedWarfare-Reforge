package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.sim.AuthorizedSoundBatch
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SoundListener
import java.nio.file.Path
import kotlin.random.Random

interface PlaybackSound : AutoCloseable {
    fun play(volume: Float, pitch: Float): Long
    fun stop()
}

fun interface PlaybackSoundFactory { fun load(sound: PreparedResourceSound): PlaybackSound }

fun MapProjection.soundListener(): SoundListener {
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
class SoundPlayback internal constructor(initial: AuthorizedSoundBatch, private val resources: ResolvedResourceSounds,
    factory: PlaybackSoundFactory, private val evidence: ClientEvidence, private val drawTicket: (Long) -> Long) : AutoCloseable {
    var volumeMultiplierProvider: () -> Float = { 1f }
    constructor(initial: AuthorizedSoundBatch, resources: ResolvedResourceSounds, factory: PlaybackSoundFactory,
        evidence: ClientEvidence = ClientEvidence.NONE) :
        this(initial, resources, factory, evidence, { Random.Default.nextLong(it) })
    private val world = initial.world
    private var serial = initial.serial
    private var step = initial.stepIndex
    private val sounds = linkedMapOf<Path, PlaybackSound>()
    private val played = mutableSetOf<Path>()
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

    fun consume(batch: AuthorizedSoundBatch) {
        if (closed || batch.world !== world || batch.serial <= serial || batch.stepIndex <= step) return
        serial = batch.serial; step = batch.stepIndex
        for (request in batch.sounds) {
            val event = ResourceId.parse(request.eventId)
            val table = resources.events[event] ?: continue
            val resource = checkNotNull(resources.choose(event, drawTicket(table.totalWeight))).sound
            val prepared = resources.sounds.getValue(resource)
            // Admission is already complete. Aliases share the accepted fixed file and backend object.
            if (!played.add(prepared.path)) continue
            try {
                val gain = volumeMultiplierProvider().takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 1f
                val voice = sounds.getValue(prepared.path).play((request.volume * gain).coerceIn(0f, 1f), request.pitch)
                check(voice >= 0) { "Audio backend rejected the playback request" }
                evidence.record("sound-play-requested") {
                    soundPlayFields(event, resource, prepared, request.volume, request.pitch, batch, frame) + ("voice" to voice)
                }
            } catch (failure: Exception) {
                evidence.record("sound-play-failed") {
                    soundPlayFields(event, resource, prepared, request.volume, request.pitch, batch, frame) +
                        ("message" to (failure.message ?: failure.javaClass.name))
                }
            }
        }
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
        evidence.record("sound-objects-closed") { mapOf("objects" to count, "cleanupPassed" to (first == null)) }
        first?.let { throw it }
    }
}
