package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.CohortCoordinator
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import kotlin.math.max

internal enum class TacticalRoleTier {
    VANGUARD_MELEE,
    MID_RANGE,
    RANGED_FRAGILE,
    UNARMED_SUPPORT,
}

internal data class UnitTacticalProfile(
    val movementType: MovementType,
    val outerRadius: Double,
    val lateralRadius: Double,
    val rigidCoreRadius: Double,
    val canTurnInPlace: Boolean,
    val maxTurnSpeed: Double,
    val moveSpeed: Double,
    val totalDurability: Double,
    val isArmed: Boolean,
    val effectiveMaxRange: Double,
    val isBuilderOrRepairer: Boolean,
)

/**
 * Pure read-only tactical capability extractor consuming active [UnitDefinition] instances
 * with zero unit-ID string checks and zero modifications to `core.content` (`ENG-P032-001` / `ADR-026`).
 * Reuses [CohortCoordinator] durability and effective weapon range formulas as single source of truth.
 */
internal object UnitTacticalCapabilities {
    fun extract(def: UnitDefinition): UnitTacticalProfile {
        val collision = def.movementCollision
        val outerRadius = collision.boundingRadius
        val lateralRadius = when (collision) {
            is MovementCollisionShape.Circle -> collision.radius
            is MovementCollisionShape.Rectangle -> collision.capRadius
        }
        val rigidCoreRadius = lateralRadius * def.movement.effectiveHardCoreScale
        val rawRange = CohortCoordinator.effectiveMaxWeaponRange(def)
        val isArmed = def.combat != null && rawRange >= 0.0
        val effectiveMaxRange = if (isArmed) rawRange else 0.0
        return UnitTacticalProfile(
            movementType = def.movement.type,
            outerRadius = outerRadius,
            lateralRadius = lateralRadius,
            rigidCoreRadius = rigidCoreRadius,
            canTurnInPlace = def.movement.canTurnInPlace,
            maxTurnSpeed = def.movement.maxTurnSpeed,
            moveSpeed = def.movement.moveSpeed,
            totalDurability = CohortCoordinator.unitDurability(def),
            isArmed = isArmed,
            effectiveMaxRange = effectiveMaxRange,
            isBuilderOrRepairer = def.builder != null,
        )
    }

    /**
     * Classifies members into front-to-rear tactical role tiers using the same durability and
     * range gradients as [CohortCoordinator.computeEscortBiases].
     */
    fun classifyRoles(members: Collection<MutableUnit>): Map<String, TacticalRoleTier> {
        if (members.isEmpty()) return emptyMap()
        val profiles = LinkedHashMap<String, UnitTacticalProfile>(members.size)
        var minDur = Double.POSITIVE_INFINITY
        var maxDur = Double.NEGATIVE_INFINITY
        var minRng = Double.POSITIVE_INFINITY
        var maxRng = Double.NEGATIVE_INFINITY
        var anyArmed = false

        for (u in members) {
            val profile = extract(u.definition)
            profiles[u.unitId] = profile
            if (profile.isArmed) {
                anyArmed = true
                if (profile.effectiveMaxRange < minRng) minRng = profile.effectiveMaxRange
                if (profile.effectiveMaxRange > maxRng) maxRng = profile.effectiveMaxRange
                if (profile.totalDurability < minDur) minDur = profile.totalDurability
                if (profile.totalDurability > maxDur) maxDur = profile.totalDurability
            }
        }

        val hasDurGradient = anyArmed && minDur.isFinite() && maxDur.isFinite() && (maxDur > minDur * 1.15 + 1e-3)
        val hasRngGradient = anyArmed && minRng.isFinite() && maxRng.isFinite() && (maxRng > minRng + 20.0)
        val result = LinkedHashMap<String, TacticalRoleTier>(members.size)

        for (u in members) {
            val profile = profiles.getValue(u.unitId)
            if (!profile.isArmed) {
                result[u.unitId] = TacticalRoleTier.UNARMED_SUPPORT
                continue
            }
            val fragility = if (hasDurGradient) {
                (1.0 - (profile.totalDurability - minDur) / max(1.0, maxDur - minDur)).coerceIn(0.0, 1.0)
            } else 0.0
            val rangedness = if (hasRngGradient) {
                ((profile.effectiveMaxRange - minRng) / max(1.0, maxRng - minRng)).coerceIn(0.0, 1.0)
            } else 0.0
            val rearWeight = when {
                hasDurGradient && hasRngGradient -> (0.60 * fragility + 0.40 * rangedness).coerceIn(0.0, 1.0)
                hasDurGradient -> fragility
                hasRngGradient -> rangedness
                else -> 0.0
            }
            result[u.unitId] = when {
                rearWeight <= 0.25 -> TacticalRoleTier.VANGUARD_MELEE
                rearWeight <= 0.65 -> TacticalRoleTier.MID_RANGE
                else -> TacticalRoleTier.RANGED_FRAGILE
            }
        }
        return result
    }
}
