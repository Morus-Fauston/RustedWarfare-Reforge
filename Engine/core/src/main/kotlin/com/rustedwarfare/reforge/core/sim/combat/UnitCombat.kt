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

    fun range(unit: MutableUnit): Double = unit.combat?.rangeOverride ?: if (unit.amphibiousState != null) {
        if (UnitLocomotion.movement(unit).type == MovementType.WATER) 100.0 else 170.0
    } else SubmarineCombat.range(unit)

    fun profile(unit: MutableUnit): CombatProfile? =
        SubmarineCombat.profile(unit)?.let { if (unit.amphibiousState == null && unit.combat?.rangeOverride == null) it else it.copy(attackRange = range(unit)) }
}
