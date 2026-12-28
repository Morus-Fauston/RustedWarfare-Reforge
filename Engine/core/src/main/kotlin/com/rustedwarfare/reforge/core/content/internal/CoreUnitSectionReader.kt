package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Shared typed field, time, image, sound, and payload-chain parser context for declarative `v2` unit reading.
 */
internal class CoreUnitSectionReader(
    val path: Path,
    val loaded: UnitSourceReader.EffectiveSections,
    val validatePath: (Path) -> Unit,
) {
    lateinit var symbols: CustomUnitSchema
    var triggers: Set<String> = emptySet()
    val sections: Map<String, Map<String, String>> = loaded.values

    fun invalid(code: ContentErrorCode, s: String, key: String, ref: String? = null, reason: String): Nothing {
        val origin = loaded.origins[s to key] ?: UnitSourceReader.Origin(path, s, key)
        val context = if (origin.chain.size > 1 || origin.section != s) {
            "; inheritance=${origin.chain.joinToString(" -> ")}; consumer=[$s].$key"
        } else ""
        reject(code, origin.path, origin.section, origin.field, ref, reason + context)
    }

    fun required(s: String, key: String): String = sections[s]?.get(key)?.takeIf { it.isNotBlank() }
        ?: invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, s, key, reason = "Required unit field is absent or empty")

    val native get() = ContentPackReadSession.current()?.nativeMod == true

    fun number(s: String, key: String, default: Double? = null, positive: Boolean = false, signed: Boolean = false): Double {
        val raw = sections[s]?.get(key) ?: return default ?: required(s, key).toDouble()
        val value = raw.toDoubleOrNull()
        if (value == null || !value.isFinite() || (!signed && value < 0.0) || (positive && value <= 0.0)) {
            invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, raw, "Expected finite number")
        }
        return value
    }

    fun integer(s: String, key: String, default: Int? = null, positive: Boolean = false): Int {
        val raw = sections[s]?.get(key) ?: return default ?: required(s, key).toInt()
        val value = raw.toIntOrNull()
        if (value == null || value < 0 || (positive && value == 0)) {
            invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, raw, "Expected integer")
        }
        return value
    }

    fun optionalBoolean(s: String, key: String, default: Boolean): Boolean = when (val value = sections[s]?.get(key)?.let {
        if (ContentPackReadSession.current()?.nativeMod == true) when (it.lowercase()) {
            "1", "true" -> "true"
            "0", "false" -> "false"
            else -> it
        } else it
    }) {
        null -> default
        "true" -> true
        "false" -> false
        else -> invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, value, "Expected boolean")
    }

    fun parseBuildRate(s: String, key: String): Float {
        val raw = required(s, key)
        val seconds = raw.endsWith('s')
        val parsed = (if (seconds) raw.dropLast(1) else raw).toDoubleOrNull()
        if (native && parsed == 0.0) return 1f
        val rate = parsed?.let { if (seconds) 1.0 / (it * 60.0) else it }?.toFloat()
        if (rate == null || !rate.isFinite() || rate <= 0f) {
            invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, raw, "Expected finite positive buildSpeed")
        }
        return rate
    }

    fun parseTimeTicks(s: String, key: String, default: Double? = null): Double {
        val raw = sections[s]?.get(key) ?: return default ?: required(s, key).toDouble()
        val seconds = raw.endsWith('s')
        val parsed = (if (seconds) raw.dropLast(1) else raw).toDoubleOrNull()
        val ticks = parsed?.let { if (seconds) it * 60.0 else it }
        if (ticks == null || !ticks.isFinite() || ticks <= 0.0) {
            invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, raw, "Expected finite positive time")
        }
        return ticks
    }

    fun parseTimeMillis(s: String, key: String, default: Double? = null): Double {
        val raw = sections[s]?.get(key) ?: return default ?: required(s, key).toDouble()
        val millis = when {
            raw.endsWith("ms") -> raw.dropLast(2).toDoubleOrNull()
            raw.endsWith('s') -> raw.dropLast(1).toDoubleOrNull()?.let { it * 1000.0 }
            else -> raw.toDoubleOrNull()
        }
        if (millis == null || !millis.isFinite() || millis < 0.0) {
            invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, raw, "Expected finite nonnegative millisecond time")
        }
        return millis
    }

    fun isBlankArm(s: String, key: String) =
        s.startsWith("arm_") && key == "image_end" && sections[s]?.get(key) == "SHARED:blank.png" &&
            ContentPackReadSession.current()?.nativeMod == true

    fun resolveImage(s: String, key: String, optional: Boolean = false): Path? {
        val raw = sections[s]?.get(key) ?: if (optional) return null else required(s, key)
        if (raw.equals("NONE", ignoreCase = true)) {
            if (optional) return null
            invalid(ContentErrorCode.BAD_REFERENCE, s, key, raw, "Required image field cannot be NONE")
        }
        if (optional && isBlankArm(s,key)) return null
        if (native && raw.startsWith("SHARED:", true)) return SharedProceduralSprites.resolve(raw)
            ?: invalid(ContentErrorCode.BAD_REFERENCE, s, key, raw, "Unknown built-in sprite")
        val originPath = loaded.origins[s to key]?.path ?: path
        return try {
            val resolved = ContentPackReadSession.current()?.resolveNativeRoot(originPath, raw, s, key)
                ?: resolveReference(originPath, raw, s, key)
            readPngMetadataInSession(resolved, validatePath, allowIndexed = true, allowGrayAlpha = true)
            resolved
        } catch (failure: ContentReadException) {
            invalid(failure.error.code, s, key, failure.error.objectRef, failure.error.reason)
        } catch (failure: InvalidPathException) {
            invalid(ContentErrorCode.BAD_REFERENCE, s, key, raw, "Invalid image path")
        } catch (failure: IOException) {
            invalid(ContentErrorCode.BAD_REFERENCE, s, key, raw, failure.message ?: "Cannot read image")
        } catch (failure: IllegalArgumentException) {
            invalid(ContentErrorCode.BAD_REFERENCE, s, key, raw, "Invalid image: ${failure.message}")
        }
    }

    fun resolveSound(
        s: String,
        soundKey: String,
        eventKey: String,
        volKey: String,
        pitchMinKey: String? = null,
        pitchMaxKey: String? = null,
    ): FireSoundProfile? {
        val token = sections[s]?.get(eventKey) ?: sections[s]?.get(soundKey) ?: return null
        if (token.equals("NONE", ignoreCase = true)) return null
        val native = ContentPackReadSession.current()?.takeIf { it.nativeMod }
        if (native == null && WorldSoundEvents.isClientOnlySound(token)) {
            invalid(ContentErrorCode.UNSUPPORTED_FEATURE, s, eventKey, token, "Client-only UI/alert sound cannot be used in world simulation")
        }
        val vol = sections[s]?.get(volKey)?.let { raw ->
            raw.toFloatOrNull()?.takeIf { it.isFinite() && it >= 0f }
                ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, s, volKey, raw, "Expected finite nonnegative sound volume")
        }
        val pMin = pitchMinKey?.let { sections[s]?.get(it) }?.let { raw ->
            raw.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }
                ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, s, pitchMinKey, raw, "Expected finite positive min pitch")
        }
        val pMax = pitchMaxKey?.let { sections[s]?.get(it) }?.let { raw ->
            raw.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }
                ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, s, pitchMaxKey, raw, "Expected finite positive max pitch")
        }
        val pitchRange = if (pMin != null || pMax != null) {
            val lo = pMin ?: pMax!!
            val hi = pMax ?: pMin!!
            if (hi < lo) invalid(ContentErrorCode.MALFORMED_SYNTAX, s, pitchMaxKey ?: pitchMinKey!!, "$hi", "pitchMax must be >= pitchMin")
            SoundPitchRange(lo, hi)
        } else null
        if (native != null && (',' in token || ':' in token && !token.startsWith("reforge:") ||
                token.endsWith(".ogg", true) || token.endsWith(".wav", true))) {
            val source = loaded.origins[s to soundKey]?.path ?: path
            try {
                return native.sounds.resolve(source, s, soundKey, token, vol, pitchRange)
            } catch (bad: IllegalArgumentException) {
                invalid(ContentErrorCode.BAD_REFERENCE, s, soundKey, token, bad.message ?: "Invalid sound reference")
            } catch (bad: IOException) {
                invalid(ContentErrorCode.BAD_REFERENCE, s, soundKey, token, bad.message ?: "Missing sound file")
            }
        }
        return WorldSoundEvents.resolve(token, vol, pitchRange)
            ?: invalid(ContentErrorCode.BAD_REFERENCE, s, eventKey, token, "Unknown world sound event '$token'")
    }

    fun resolveSpawnPayloadUnit(startProjectileName: String): String? {
        val visited = HashSet<String>()
        val queue = ArrayDeque<String>()
        queue += startProjectileName
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!visited.add(cur)) continue
            val sec = sections["projectile_$cur"] ?: continue
            sec["spawnUnit"]?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            val rawNext = sec["spawnProjectilesOnEndOfLife"] ?: continue
            if (rawNext.equals("NONE", ignoreCase = true)) continue
            for (token in rawNext.split(',')) {
                val name = token.substringBefore('(').trim()
                if (name.isNotEmpty() && !name.equals("NONE", ignoreCase = true)) queue += name
            }
        }
        return null
    }
}
