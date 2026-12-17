package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
import kotlin.math.roundToInt

/** Independent weights in [0, 1]. A value of 0.5 preserves the base profile. */
data class TacticalPreferences(
    val initiative: Double, val cohesion: Double, val fortification: Double, val antiAir: Double,
    val expansion: Double, val technology: Double, val flanking: Double,
) {
    init {
        require(listOf(initiative, cohesion, fortification, antiAir, expansion, technology, flanking).all { it in 0.0..1.0 })
    }

    val rally: RallyThresholdTier
        get() = if (cohesion < 0.4) RallyThresholdTier.FAST_60 else RallyThresholdTier.STANDARD_85
}

enum class AiPersonality(val weights: TacticalPreferences) {
    BALANCED(TacticalPreferences(0.5, 0.5, 0.5, 0.5, 0.5, 0.5, 0.5)),
    AGGRESSIVE(TacticalPreferences(0.95, 0.2, 0.1, 0.25, 0.3, 0.3, 0.8)),
    DEFENSIVE(TacticalPreferences(0.2, 0.9, 1.0, 1.0, 0.4, 0.5, 0.25)),
    ECONOMIC(TacticalPreferences(0.3, 0.65, 0.25, 0.45, 1.0, 1.0, 0.55));

    internal fun applyTo(base: BasicAiProfile): BasicAiProfile {
        if (this == BALANCED) return base
        val w = weights
        val investment = ((w.expansion - 0.5) * 4).roundToInt()
        fun defense(target: Int, priority: Double) = (target + ((priority - 0.5) * 4).roundToInt()).coerceAtLeast(0)
        return base.copy(
            personality = this,
            squadMinUnits = (base.squadMinUnits + ((w.cohesion - 0.5) * 6).roundToInt()).coerceAtLeast(2),
            squadMinTotalValue = base.squadMinTotalValue * (1.5 - w.initiative),
            targetGroundTurrets = defense(base.targetGroundTurrets, w.fortification),
            targetAntiAirTurrets = defense(base.targetAntiAirTurrets, w.antiAir),
            maxExtractors = (base.maxExtractors + investment).coerceAtLeast(2),
            maxUpgradedExtractors = when (base.maxUpgradedExtractors) {
                0, Int.MAX_VALUE -> base.maxUpgradedExtractors
                else -> (base.maxUpgradedExtractors + investment).coerceAtLeast(1)
            },
            extractorUpgradeSurplusMultiplier = (base.extractorUpgradeSurplusMultiplier * (1.5 - w.expansion)).coerceAtLeast(1.0),
        )
    }
}
