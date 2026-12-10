package com.rustedwarfare.reforge.client.assets
import java.nio.file.Path
import java.util.Locale
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.render.*

/**
 * Unified sealed address space for all visual sprite slots across unit parts, named turrets,
 * shared glow/shield effects, and custom projectile sprites (`ENG-P021-005`).
 */
internal sealed interface VisualSlotKey {
    val stableId: String

    data class UnitPart(val slot: UnitImageSlot) : VisualSlotKey {
        override val stableId: String get() = "part:${slot.manifestKey}"
    }

    data class NamedTurret(val weaponName: String) : VisualSlotKey {
        init {
            require(weaponName.isNotBlank()) { "Weapon name must not be blank" }
        }

        override val stableId: String get() = "turret:${weaponName.lowercase(Locale.ROOT)}"
    }

    data class SharedEffect(val effectId: String) : VisualSlotKey {
        init {
            require(effectId.isNotBlank()) { "Shared effect ID must not be blank" }
        }

        override val stableId: String get() = "effect:$effectId"
    }

    data class ProjectileSprite(val imageKey: String) : VisualSlotKey {
        init {
            require(imageKey.isNotBlank()) { "Projectile sprite key must not be blank" }
        }

        override val stableId: String get() = "projectile:$imageKey"
    }

    companion object {
        val LIGHTING_CHARGE = SharedEffect(SpecialVisualEffects.LIGHTING_CHARGE)
        val LIGHTING_CHARGE2 = SharedEffect(SpecialVisualEffects.LIGHTING_CHARGE2)
        val LASER_TANK_CHARGE = SharedEffect(SpecialVisualEffects.LASER_TANK_CHARGE)
        val LIGHT_25 = SharedEffect(SpecialVisualEffects.LIGHT_25)
        val DIRECTIONAL_SHIELD = SharedEffect(SpecialVisualEffects.DIRECTIONAL_SHIELD)

        val ALL_SHARED_EFFECTS: List<SharedEffect> = listOf(
            LIGHTING_CHARGE,
            LIGHTING_CHARGE2,
            LASER_TANK_CHARGE,
            LIGHT_25,
            DIRECTIONAL_SHIELD,
        )

        fun resolveSharedEffect(rawName: String?): SharedEffect? =
            SpecialVisualEffects.canonicalEffectId(rawName)?.let(::SharedEffect)

        fun extractSharedEffects(outputs: Map<String, Path>): Map<SharedEffect, Path> {
            val result = LinkedHashMap<SharedEffect, Path>(ALL_SHARED_EFFECTS.size)
            for (slot in ALL_SHARED_EFFECTS) {
                outputs[slot.effectId]?.let { result[slot] = it }
            }
            return result
        }
    }
}
