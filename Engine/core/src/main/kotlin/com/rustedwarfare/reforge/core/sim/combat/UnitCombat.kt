package com.rustedwarfare.reforge.core.sim.combat
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.CombatProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*

/** Current weapon envelope, independent of the unit's requested form. */
internal object UnitCombat {
    fun reach(unit: MutableUnit, target: MutableUnit, range: Double = range(unit)): Double {
        val rules = unit.definition.combat?.namedWeapons?.ordered?.firstOrNull()?.firing
        return if (rules?.melee == true) minOf(range, maxOf(rules.reach, unit.definition.radius + target.definition.radius + 2.0))
        else range
    }

    fun range(unit: MutableUnit): Double {
        val stats = unit.effectiveStats
        val range = stats?.attackRange ?: baseRange(unit)
        return if (stats == null || stats.range == 1.0) range else (range * stats.range).coerceIn(0.0, 1e9)
    }

    fun baseRange(unit: MutableUnit): Double = if (unit.amphibiousState != null) {
        if (UnitLocomotion.movement(unit).type == MovementType.WATER) 100.0 else 170.0
    } else SubmarineCombat.range(unit)

    fun profile(unit: MutableUnit): CombatProfile? =
        SubmarineCombat.profile(unit)?.let { if (unit.amphibiousState == null && it.attackRange == range(unit)) it else it.copy(attackRange = range(unit)) }
}
