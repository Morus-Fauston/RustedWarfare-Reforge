package com.rustedwarfare.reforge.core.sim.units
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*

/** Orthogonal mobile mech-engineer capability admission (zero unit ID or fixed stat locks). */
internal object MechEngineer {
    fun supports(unit: UnitDefinition): Boolean {
        if (unit.maintenance != MaintenanceProfile.MECH_ENGINEER) return false
        val builder = unit.builder ?: return false
        if (builder.buildingTypeIds.isEmpty() || builder.buildingTypeIds.distinct().size != builder.buildingTypeIds.size) return false
        val maxHp = unit.maximumHealth ?: return false
        if (!maxHp.isFinite() || maxHp <= 0.0 || !unit.radius.isFinite() || unit.radius <= 0.0) return false
        if (unit.building != null || unit.movement.type == MovementType.NONE) return false
        if (unit.mech?.isValid() == false) return false
        val nano = builder.mainNanoTurret
        if (nano != null && nano !in unit.combat?.namedWeapons?.byName.orEmpty()) return false
        return builder.range.isFinite() && builder.range > 0f &&
            builder.preparation.isFinite() && builder.preparation >= 0f &&
            builder.decay.isFinite() && builder.decay >= 0f &&
            builder.repairRate.isFinite() && builder.repairRate >= 0f &&
            builder.buildSpeedMultiplier.isFinite() && builder.buildSpeedMultiplier > 0f &&
            unit.production == null && unit.upgrades == null && unit.transport == null &&
            unit.submarine == null && unit.amphibiousJet == null && unit.rotor == null
    }
}
