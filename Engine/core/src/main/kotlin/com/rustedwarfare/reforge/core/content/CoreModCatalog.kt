package com.rustedwarfare.reforge.core.content

import java.util.Collections

/**
 * Built-in `reforge:core` Core Mod registry, 18 original `overrideAndReplace` identity mappings
 * (DEC-UI004-001 Table 2A), canonical unit ID normalization aliases, and `#1~#21` world sound
 * event definitions strictly isolated from `#22~#30` client UI/alert sounds (ADR-017).
 */
object CoreModCatalog {
    const val CORE_PACK_ID: String = "reforge:core"
    const val BASE_RESOURCE_PACK_ID: String = "reforge:base"
    const val LEGACY_COMMAND_BASE_ID = "commandCenter"
    const val CORE_PACK_NAME: String = "Rusted Warfare Reforge Core"
    const val CORE_PACK_RESOURCE_PATH: String = "content/reforge-core/pack.json"

    /**
     * Exact 18 original native `ar` -> `overrideAndReplace` custom INI identity pairs
     * (DEC-UI004-001 §2.1 Table 2A).
     */
    val NATIVE_OVERRIDE_REPLACEMENTS: Map<String, String> = Collections.unmodifiableMap(linkedMapOf(
        "extractor" to "extractorT1",
        "turret" to "c_turret_t1",
        "antiAirTurret" to "c_antiAirTurret",
        "tank" to "c_tank",
        "artillery" to "c_artillery",
        "helicopter" to "c_helicopter",
        "airShip" to "c_interceptor",
        "laserTank" to "c_laserTank",
        "NukeLaucher" to "nukeLauncherC",
        "AntiNukeLaucher" to "antiNukeLauncherC",
        "mammothTank" to "c_mammothTank",
        "experimentalTank" to "c_experimentalTank",
        "fabricator" to "fabricatorT1",
        "turret_artillery" to "c_turret_t1_artillery",
        "turret_flamethrower" to "c_turret_t2_flame",
        "antiAirTurretT2" to "c_antiAirTurretT2",
        "turretT2" to "c_turret_t2_gun",
        "turretT3" to "c_turret_t3_gun",
    ))

    /**
     * Canonical normalization equivalence pairs required across original typo spellings,
     * case differences, and Reforge naming conventions (ENG-P019-001).
     */
    val CANONICAL_ALIAS_GROUPS: List<Set<String>> = Collections.unmodifiableList(listOf(
        setOf("experiementalCarrier", "experimentalCarrier"),
        setOf("gunBoat", "gunboat"),
        setOf("c_helicopter", "helicopter"),
    ))

    private val lowercaseNativeReplacements: Map<String, String> =
        NATIVE_OVERRIDE_REPLACEMENTS.entries.associate { (k, v) -> k.lowercase() to v }

    private val lowercaseAliasPeers: Map<String, List<String>> = buildMap<String, MutableList<String>> {
        for (group in CANONICAL_ALIAS_GROUPS) {
            val ordered = group.toList()
            for (item in ordered) {
                getOrPut(item.lowercase()) { mutableListOf() }.addAll(ordered)
            }
        }
        for ((nativeId, replacementId) in NATIVE_OVERRIDE_REPLACEMENTS) {
            getOrPut(nativeId.lowercase()) { mutableListOf() }.add(replacementId)
            getOrPut(replacementId.lowercase()) { mutableListOf() }.add(nativeId)
        }
    }.mapValues { (_, list) -> Collections.unmodifiableList(list.distinct()) }

    /**
     * Resolves an input unit identity (exact, declared `overrideAndReplace`, canonical alias, or
     * case-insensitive match) against [units].
     */
    fun resolveUnitId(
        rawId: String,
        units: Map<String, UnitDefinition>,
        declaredOverrides: Map<String, String> = emptyMap(),
    ): String? {
        if (rawId in units) return rawId
        declaredOverrides[rawId]?.takeIf { it in units }?.let { return it }
        NATIVE_OVERRIDE_REPLACEMENTS[rawId]?.takeIf { it in units }?.let { return it }

        val lower = rawId.lowercase()
        val exactIgnoreCase = units.keys.firstOrNull { it.equals(rawId, ignoreCase = true) }
        if (exactIgnoreCase != null) return exactIgnoreCase

        for ((aliasKey, targetId) in declaredOverrides) {
            if (aliasKey.equals(rawId, ignoreCase = true) && targetId in units) return targetId
        }
        lowercaseNativeReplacements[lower]?.takeIf { it in units }?.let { return it }

        for (peer in lowercaseAliasPeers[lower].orEmpty()) {
            if (peer in units) return peer
            val peerIgnoreCase = units.keys.firstOrNull { it.equals(peer, ignoreCase = true) }
            if (peerIgnoreCase != null) return peerIgnoreCase
        }
        return null
    }
}

/**
 * Open catalog of the `#1 ~ #21` authoritative world sound events (weapons, interceptions, impacts,
 * and death explosions) strictly separated from `#22 ~ #30` client-local UI/alert sounds (ADR-017).
 */
object WorldSoundEvents {
    data class Spec(
        val number: Int,
        val eventId: String,
        val iniAliases: Set<String>,
        val defaultVolume: Float,
        val defaultPitchRange: SoundPitchRange,
    )

    val ALL: List<Spec> = Collections.unmodifiableList(listOf(
        Spec(1, "reforge:events/tank-fire", setOf("tank_firing", "tank-fire"), 0.3f, SoundPitchRange(0.95f, 1.05f)),
        Spec(2, "reforge:events/naval-main-fire", setOf("large_gun_fire2", "naval-main-fire", "heavy-cannon-fire", "mammoth-cannon-fire"), 0.3f, SoundPitchRange(0.95f, 1.05f)),
        Spec(3, "reforge:events/naval-missile-fire", setOf("missile_fire", "naval-missile-fire", "missile-fire", "torpedo-launch"), 0.8f, SoundPitchRange(0.95f, 1.05f)),
        Spec(4, "reforge:events/nuke-launch", setOf("nuke_launch", "nuke-launch", "anti-nuke-launch"), 0.27f, SoundPitchRange(0.8f, 0.8f)),
        Spec(5, "reforge:events/nuke-explode", setOf("nuke_explode", "nuke-explode"), 1.0f, SoundPitchRange(0.95f, 1.05f)),
        Spec(6, "reforge:events/cannon-fire", setOf("cannon_firing", "cannon-fire", "artillery-fire"), 0.2f, SoundPitchRange(0.95f, 1.05f)),
        Spec(7, "reforge:events/gun-fire", setOf("gun_fire", "gun-fire", "machinegun-fire", "gunboat-fire"), 0.15f, SoundPitchRange(0.95f, 1.05f)),
        Spec(8, "reforge:events/autocannon-fire", setOf("firing3", "autocannon-fire", "spider-gun-fire", "turret-gun-fire"), 0.3f, SoundPitchRange(0.95f, 1.05f)),
        Spec(9, "reforge:events/heavy-autocannon-fire", setOf("firing4", "heavy-autocannon-fire", "gunship-fire", "heavy-tank-fire"), 0.3f, SoundPitchRange(0.95f, 1.05f)),
        Spec(10, "reforge:events/flak-cannon-fire", setOf("large_gun_fire1", "flak-cannon-fire", "large-gun-fire-1"), 0.3f, SoundPitchRange(0.95f, 1.05f)),
        Spec(11, "reforge:events/missile-hit", setOf("missile_hit", "missile-hit", "projectile-hit", "torpedo-hit"), 0.5f, SoundPitchRange(0.95f, 1.05f)),
        Spec(12, "reforge:events/plasma-fire", setOf("plasma_fire", "plasma-fire", "hover-fire", "scout-plasma-fire"), 0.3f, SoundPitchRange(0.95f, 1.05f)),
        Spec(13, "reforge:events/heavy-plasma-fire", setOf("plasma_fire2", "heavy-plasma-fire", "heavy-hover-fire"), 0.3f, SoundPitchRange(0.95f, 1.05f)),
        Spec(14, "reforge:events/lightning-burst", setOf("lighting_burst", "lightning_burst", "lightning-burst", "amphibious-lightning-fire", "spider-lightning-fire"), 0.4f, SoundPitchRange(0.95f, 1.05f)),
        Spec(15, "reforge:events/laser-deflect-charge", setOf("laser_deflect", "laser-deflect-charge", "beam-charge"), 0.3f, SoundPitchRange(0.95f, 1.05f)),
        Spec(16, "reforge:events/point-defense-intercept", setOf("laser_deflect2", "point-defense-intercept", "nuke-intercept", "laser-deflect-2"), 0.2f, SoundPitchRange(0.95f, 1.05f)),
        Spec(17, "reforge:events/unit-explode", setOf("unit_explode", "unit-explode", "medium-explode"), 0.7f, SoundPitchRange(0.95f, 1.05f)),
        Spec(18, "reforge:events/unit-explode-small", setOf("unit_explode_old", "unit-explode-small", "light-unit-explode"), 0.6f, SoundPitchRange(0.95f, 1.05f)),
        Spec(19, "reforge:events/building-explode", setOf("buiding_explode", "building_explode", "building-explode", "large-explode", "structure-collapse"), 0.8f, SoundPitchRange(0.95f, 1.05f)),
        Spec(20, "reforge:events/bug-die", setOf("bug_die", "bug-die", "bio-unit-die"), 0.8f, SoundPitchRange(0.95f, 1.05f)),
        Spec(21, "reforge:events/bug-attack", setOf("bug_attack", "bug-attack", "melee-bite"), 0.3f, SoundPitchRange(0.95f, 1.05f)),
    ))

    /** `#22 ~ #30` client UI / command / alert sounds forbidden from authoritative simulation definitions. */
    val CLIENT_ONLY_SOUNDS: Set<String> = Collections.unmodifiableSet(setOf(
        "order-move", "move", "move.wav", "unit-move-order", "rally-point-set",
        "order-attack", "attack2", "attack2.wav", "unit-attack-order",
        "order-attack-alt", "attack", "attack.wav", "attack-move-order",
        "ui-click", "click", "click.ogg", "button-click", "unit-select",
        "ui-queue-add", "click_add", "click_add.ogg", "build-start", "upgrade-start",
        "ui-queue-remove", "click_remove", "click_remove.ogg", "build-cancel",
        "ui-error", "interface_error", "interface_error.ogg", "insufficient-funds", "invalid-placement",
        "alert-warning", "warning", "warning.ogg", "nuke-warning", "base-under-attack",
        "ui-message", "message", "message.ogg", "chat-message", "system-notification",
    ))

    private val byEventId: Map<String, Spec> = ALL.associateBy { it.eventId }
    private val byTokenLower: Map<String, Spec> = buildMap {
        for (spec in ALL) {
            put(spec.eventId.lowercase(), spec)
            for (alias in spec.iniAliases) {
                put(alias.lowercase(), spec)
            }
        }
    }

    fun isClientOnlySound(token: String): Boolean {
        val cleaned = token.trim().removePrefix("reforge:events/").removePrefix("reforge:sounds/").lowercase()
        return cleaned in CLIENT_ONLY_SOUNDS
    }

    fun findSpec(token: String): Spec? {
        val trimmed = token.trim()
        byEventId[trimmed]?.let { return it }
        val normalized = trimmed.removePrefix("reforge:events/").lowercase()
        return byTokenLower[trimmed.lowercase()] ?: byTokenLower[normalized]
    }

    fun resolve(
        token: String,
        volumeOverride: Float? = null,
        pitchRangeOverride: SoundPitchRange? = null,
    ): FireSoundProfile? {
        val trimmed = token.trim()
        if (trimmed.isEmpty() || trimmed.equals("NONE", ignoreCase = true)) return null
        if (isClientOnlySound(trimmed)) return null
        val spec = findSpec(trimmed)
        val eventId = if (trimmed.startsWith("reforge:events/")) trimmed else spec?.eventId ?: return null
        val volume = volumeOverride ?: spec?.defaultVolume ?: 0.3f
        val range = pitchRangeOverride ?: spec?.defaultPitchRange ?: SoundPitchRange(1f, 1f)
        val nominalPitch = (range.min + range.max) * 0.5f
        return FireSoundProfile(eventId, volume, nominalPitch, range)
    }
}
