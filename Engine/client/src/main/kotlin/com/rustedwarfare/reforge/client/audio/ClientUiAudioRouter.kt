package com.rustedwarfare.reforge.client.audio
import com.badlogic.gdx.Gdx
import org.hjson.JsonValue
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.random.Random
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*

/**
 * Client-local UI, command & settlement audio router for `#22 ~ #36` cues (`ENG-P018-007`, `UI-P005-001` & `ADR-017`).
 *
 * Strictly confined to the client presentation layer — zero events or state ever enter `Engine/core`
 * simulation steps. Respects [effectiveVolumeProvider] (`0f` when muted, else `masterVolume * sfxVolume`),
 * enforces per-category cooldown throttling, serves out-of-game UI directly from bundled owned WAVs with
 * zero heavy resource-pack retention, and falls back event-by-event to bundled WAVs whenever a mounted
 * external/original pack omits `#31 ~ #36`.
 */
internal enum class ClientUiSoundCue(
    val eventId: String,
    val defaultResourceRelPath: String,
    val defaultVolume: Float,
    val cooldownMillis: Long,
    val throttleGroup: String,
) {
    ORDER_MOVE("reforge:events/order-move", "sounds/order-move.wav", 0.72f, 90L, "order"),
    ORDER_ATTACK("reforge:events/order-attack", "sounds/order-attack.wav", 0.78f, 90L, "order"),
    ORDER_ATTACK_ALT("reforge:events/order-attack-alt", "sounds/order-attack-alt.wav", 0.78f, 90L, "order"),
    UI_CLICK("reforge:events/ui-click", "sounds/ui-click.wav", 0.65f, 45L, "click"),
    UI_QUEUE_ADD("reforge:events/ui-queue-add", "sounds/ui-queue-add.wav", 0.68f, 45L, "queue"),
    UI_QUEUE_REMOVE("reforge:events/ui-queue-remove", "sounds/ui-queue-remove.wav", 0.68f, 45L, "queue"),
    UI_ERROR("reforge:events/ui-error", "sounds/ui-error.wav", 0.75f, 260L, "error"),
    ALERT_WARNING("reforge:events/alert-warning", "sounds/alert-warning.wav", 0.85f, 2400L, "alert"),
    UI_MESSAGE("reforge:events/ui-message", "sounds/ui-message.wav", 0.70f, 220L, "message"),
    UI_TAB_SWITCH("reforge:events/ui-tab-switch", "sounds/ui-tab-switch.wav", 0.55f, 35L, "tab"),
    UI_MODAL_OPEN("reforge:events/ui-modal-open", "sounds/ui-modal-open.wav", 0.66f, 80L, "modal"),
    UI_MODAL_CLOSE("reforge:events/ui-modal-close", "sounds/ui-modal-close.wav", 0.64f, 80L, "modal"),
    UI_MATCH_START("reforge:events/ui-match-start", "sounds/ui-match-start.wav", 0.80f, 500L, "launch"),
    UI_MATCH_VICTORY("reforge:events/ui-match-victory", "sounds/ui-match-victory.wav", 0.82f, 1500L, "settlement"),
    UI_MATCH_DEFEAT("reforge:events/ui-match-defeat", "sounds/ui-match-defeat.wav", 0.80f, 1500L, "settlement"),
    ;

    val resourceId: ResourceId = ResourceId.parse(eventId)
}

/**
 * Lightweight UI sound feedback sink injected into out-of-game controls, screens, and modals (`UI-P005-001`).
 */
internal fun interface UiSoundSink {
    fun play(cue: ClientUiSoundCue)

    companion object {
        val NONE: UiSoundSink = UiSoundSink { _ -> }
    }
}

internal class ClientUiAudioRouter(
    private val soundFactory: PlaybackSoundFactory,
    private val effectiveVolumeProvider: () -> Float,
    private val evidence: ClientEvidence = ClientEvidence.NONE,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val randomTicket: (Long) -> Long = { bound -> if (bound <= 1L) 0L else Random.Default.nextLong(bound) },
) : AutoCloseable {
    private var resolvedSounds: ResolvedResourceSounds? = null
    private val matchLoadedByPath = LinkedHashMap<Path, PlaybackSound>()
    private val bundledLoadedByPath = LinkedHashMap<Path, PlaybackSound>()
    private val fallbackPreparedByCue = LinkedHashMap<ClientUiSoundCue, PreparedResourceSound>()
    private val lastPlayedByGroup = HashMap<String, Long>()
    private val playCounts = LinkedHashMap<ClientUiSoundCue, Int>()
    private var attackVariantToggle = false
    private var closed = false

    val totalPlayedCountForTest: Int get() = playCounts.values.sum()
    fun playCountForTest(cue: ClientUiSoundCue): Int = playCounts[cue] ?: 0
    fun asSoundSink(): UiSoundSink = UiSoundSink { cue -> play(cue) }

    /** Binds (or refreshes) the active match's resolved resource-pack sound stack without cutting off active out-of-game bundled cues (e.g. `UI_MATCH_START`). */
    fun bindResolvedSounds(resources: ResolvedResourceSounds?) {
        if (closed) return
        closeMatchLoadedSoundsOnly()
        resolvedSounds = resources
        if (!canLoadBackend()) return
        if (resources != null) {
            for (cue in ClientUiSoundCue.entries) {
                val event = resources.events[cue.resourceId]
                if (event != null && event.totalWeight > 0L) {
                    for (cand in event.candidates) {
                        val prep = resources.sounds[cand.sound] ?: continue
                        if (prep.path !in matchLoadedByPath) {
                            runCatching { soundFactory.load(prep) }.onSuccess { matchLoadedByPath[prep.path] = it }
                        }
                    }
                } else {
                    ensureFallbackBundledPrepared()
                    val fallback = fallbackPreparedByCue[cue] ?: continue
                    if (fallback.path !in bundledLoadedByPath) {
                        runCatching { soundFactory.load(fallback) }.onSuccess { bundledLoadedByPath[fallback.path] = it }
                    }
                }
            }
        } else {
            ensureFallbackBundledPrepared()
            for ((_, prep) in fallbackPreparedByCue) {
                if (prep.path !in bundledLoadedByPath) {
                    runCatching { soundFactory.load(prep) }.onSuccess { bundledLoadedByPath[prep.path] = it }
                }
            }
        }
    }

    /** Plays [ORDER_ATTACK] and [ORDER_ATTACK_ALT] alternately on direct attack orders for natural variety. */
    fun playOrderAttackAlternating(): Boolean {
        val cue = if (!attackVariantToggle) ClientUiSoundCue.ORDER_ATTACK else ClientUiSoundCue.ORDER_ATTACK_ALT
        attackVariantToggle = !attackVariantToggle
        return play(cue)
    }

    fun play(cue: ClientUiSoundCue): Boolean {
        if (closed) return false
        val gain = effectiveVolumeProvider().takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 1f
        if (gain <= 0.0001f) return false
        val now = clockMillis()
        val prev = lastPlayedByGroup[cue.throttleGroup]
        if (prev != null && now - prev in 0L until cue.cooldownMillis) {
            return false
        }

        val (prepared, sourceKind) = choosePreparedSoundWithSource(cue) ?: return false
        if (!canLoadBackend()) return false
        val targetPool = if (sourceKind == "bundled-fallback") bundledLoadedByPath else matchLoadedByPath
        val soundObj = targetPool[prepared.path] ?: runCatching { soundFactory.load(prepared) }
            .getOrNull()
            ?.also { targetPool[prepared.path] = it }
            ?: return false

        val finalVolume = (cue.defaultVolume * gain).coerceIn(0f, 1f)
        val voice = runCatching { soundObj.play(finalVolume, 1.0f) }.getOrDefault(-1L)
        if (voice < 0L) return false

        lastPlayedByGroup[cue.throttleGroup] = now
        playCounts[cue] = (playCounts[cue] ?: 0) + 1
        evidence.record("client-ui-sound") {
            mapOf(
                "eventId" to cue.eventId,
                "volume" to finalVolume,
                "voice" to voice,
                "source" to sourceKind,
            )
        }
        return true
    }

    fun resetCooldownsForTest() {
        lastPlayedByGroup.clear()
    }

    private fun canLoadBackend(): Boolean =
        soundFactory !== GdxPlaybackSoundFactory || Gdx.audio != null

    private fun choosePreparedSoundWithSource(cue: ClientUiSoundCue): Pair<PreparedResourceSound, String>? {
        val res = resolvedSounds
        if (res != null) {
            val table = res.events[cue.resourceId]
            if (table != null && table.totalWeight > 0L) {
                val chosen = res.choose(cue.resourceId, randomTicket(table.totalWeight))
                if (chosen != null) {
                    res.sounds[chosen.sound]?.let { prep ->
                        val provider = res.eventProviders[cue.resourceId] ?: "resolved-pack"
                        return prep to provider
                    }
                }
            }
        }
        ensureFallbackBundledPrepared()
        val fallback = fallbackPreparedByCue[cue] ?: return null
        return fallback to "bundled-fallback"
    }

    private fun ensureFallbackBundledPrepared() {
        if (fallbackPreparedByCue.isNotEmpty()) return
        val extracted = BundledUiSoundCache.ensureExtracted()
        fallbackPreparedByCue.putAll(extracted)
    }

    private fun closeMatchLoadedSoundsOnly() {
        for (snd in matchLoadedByPath.values) {
            runCatching { snd.stop() }
            runCatching { snd.close() }
        }
        matchLoadedByPath.clear()
    }

    private fun closeAllLoadedSounds() {
        closeMatchLoadedSoundsOnly()
        for (snd in bundledLoadedByPath.values) {
            runCatching { snd.stop() }
            runCatching { snd.close() }
        }
        bundledLoadedByPath.clear()
    }

    /**
     * Releases only match-scoped resource-pack sound handles on match exit or new-match launch,
     * preserving active out-of-game bundled cues (such as `UI_MATCH_START`) so they never get cut off mid-playback.
     */
    fun releaseMatchSounds() {
        closeMatchLoadedSoundsOnly()
        resolvedSounds = null
    }

    /**
     * Releases all loaded `PlaybackSound` handles on Android `pause()` without permanently
     * closing this router, so subsequent matches or `resume()` (`bindResolvedSounds`) continue playing.
     */
    fun releaseLoadedSounds() {
        closeAllLoadedSounds()
        resolvedSounds = null
    }

    override fun close() {
        if (closed) return
        closed = true
        closeAllLoadedSounds()
        resolvedSounds = null
    }

    internal object BundledUiSoundCache {
        @Volatile
        private var cachedDir: Path? = null

        @Volatile
        private var cachedMap: Map<ClientUiSoundCue, PreparedResourceSound>? = null

        @Synchronized
        fun ensureExtracted(): Map<ClientUiSoundCue, PreparedResourceSound> {
            val existing = cachedMap
            val dir = cachedDir
            if (existing != null && dir != null && Files.isDirectory(dir)) {
                return existing
            }
            val outDir = Files.createTempDirectory("rwre-ui-sounds-").toAbsolutePath().normalize()
            val map = LinkedHashMap<ClientUiSoundCue, PreparedResourceSound>()
            val cl = ClientUiAudioRouter::class.java.classLoader
            for (cue in ClientUiSoundCue.entries) {
                val bytes = cl.getResourceAsStream(cue.defaultResourceRelPath)?.use { it.readBytes() } ?: continue
                if (bytes.size < 44) continue
                val target = outDir.resolve(cue.defaultResourceRelPath.substringAfterLast('/')).normalize()
                Files.write(target, bytes)
                val channels = ((bytes[22].toInt() and 0xFF) or ((bytes[23].toInt() and 0xFF) shl 8)).coerceIn(1, 2)
                val sampleRate = (bytes[24].toInt() and 0xFF) or
                    ((bytes[25].toInt() and 0xFF) shl 8) or
                    ((bytes[26].toInt() and 0xFF) shl 16) or
                    ((bytes[27].toInt() and 0xFF) shl 24)
                val frames = ((bytes.size - 44).coerceAtLeast(2)) / (channels * 2)
                val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                map[cue] = PreparedResourceSound(
                    path = target,
                    channels = channels,
                    sampleRate = sampleRate.coerceAtLeast(8000),
                    frames = frames.coerceAtLeast(1),
                    bytes = bytes.size,
                    sha256 = sha,
                )
            }
            cachedDir = outDir
            cachedMap = map
            return map
        }

        @Synchronized
        fun clearCache() {
            val dir = cachedDir
            cachedDir = null
            cachedMap = null
            if (dir != null && Files.exists(dir)) {
                runCatching {
                    Files.walk(dir).use { s ->
                        s.sorted(Comparator.reverseOrder()).forEach { p ->
                            if (p.toAbsolutePath().normalize().startsWith(dir)) Files.deleteIfExists(p)
                        }
                    }
                }
            }
        }
    }
}
