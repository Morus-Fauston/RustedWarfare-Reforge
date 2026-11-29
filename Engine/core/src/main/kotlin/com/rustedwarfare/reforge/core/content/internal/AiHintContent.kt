package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path

/**
 * Shared parser & cost-based soft-cap clamping for the 9% special-unit AI equivalent tags
 * (`ai_effectiveDps`, `ai_effectiveValue`, `ai_targetRole`, `ai_microDemand`) across INI/JSON/Hjson.
 */
internal object AiHintContent {
    const val KEY_EFFECTIVE_DPS = "ai_effectiveDps"
    const val KEY_EFFECTIVE_VALUE = "ai_effectiveValue"
    const val KEY_TARGET_ROLE = "ai_targetRole"
    const val KEY_MICRO_DEMAND = "ai_microDemand"

    val numericFields: Set<String> = setOf(KEY_EFFECTIVE_DPS, KEY_EFFECTIVE_VALUE, KEY_MICRO_DEMAND)
    val textFields: Set<String> = setOf(KEY_TARGET_ROLE)
    val allFields: Set<String> = numericFields + textFields

    fun read(
        path: Path,
        loaded: UnitSourceReader.EffectiveSections,
        unitCost: Long,
    ): AiHintProfile? {
        fun locateError(section: String, key: String, value: String?, reason: String, code: ContentErrorCode = ContentErrorCode.MALFORMED_SYNTAX): Nothing {
            val origin = loaded.origins[section to key] ?: UnitSourceReader.Origin(path, section, key)
            val err = ContentError(code, origin.path.toString(), origin.section, origin.field, value, reason)
            throw ContentReadException(origin.locate(err, "[$section].$key"))
        }

        fun resolveRaw(key: String): Pair<String, String>? {
            val fromCore = loaded.values["core"]?.get(key)
            val fromAi = loaded.values["ai"]?.get(key)
            if (fromCore != null && fromAi != null && fromCore != fromAi) {
                locateError("ai", key, fromAi, "Conflicting AI hint $key declared in both [core] and [ai]", ContentErrorCode.IDENTITY_CONFLICT)
            }
            return when {
                fromCore != null -> "core" to fromCore
                fromAi != null -> "ai" to fromAi
                else -> null
            }
        }

        fun nonNegativeFinite(key: String): Double? {
            val (section, raw) = resolveRaw(key) ?: return null
            val parsed = raw.toDoubleOrNull()
            if (parsed == null || !parsed.isFinite() || parsed < 0.0) {
                locateError(section, key, raw, "Expected finite nonnegative number for $key")
            }
            return parsed
        }

        val rawDps = nonNegativeFinite(KEY_EFFECTIVE_DPS)
        val rawValue = nonNegativeFinite(KEY_EFFECTIVE_VALUE)
        val rawMicro = nonNegativeFinite(KEY_MICRO_DEMAND)?.also { v ->
            if (v !in 0.0..1.0) {
                val (section, raw) = resolveRaw(KEY_MICRO_DEMAND)!!
                locateError(section, KEY_MICRO_DEMAND, raw, "Expected ai_microDemand in [0.0, 1.0]")
            }
        }
        val role = resolveRaw(KEY_TARGET_ROLE)?.let { (section, raw) ->
            AiTargetRole.parse(raw) ?: locateError(
                section,
                KEY_TARGET_ROLE,
                raw,
                "Expected ai_targetRole in {single, crowd, structure, antiExperimental}",
                ContentErrorCode.UNSUPPORTED_FEATURE,
            )
        }
        return AiHintClamping.clamp(unitCost, rawDps, rawValue, role, rawMicro)
    }
}
