package com.rustedwarfare.reforge.core.sim.economy
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.*

/** Parameterized building maintenance validation over declared unit definitions (zero ID dictionaries). */
internal object MaintenanceRules {
    fun validate(input: Scenario): SimulationError? {
        val contract = input.maintenanceContract ?: return null
        fun invalid() = SimulationError("unsupported-maintenance", "Expected a complete finite ordinary building maintenance registration")
        val buildingIds = MaintenanceContract.requiredBuildingTypeIds(input.unitDefinitions)
        if (input.economyContract == null || input.unitDefinitions.values.none { it.builder != null } ||
            buildingIds.isEmpty() || contract.basePrices.keys != buildingIds) return invalid()
        for (key in buildingIds) {
            val definition = input.unitDefinitions.getValue(key)
            val hp = definition.maximumHealth
            val declaredPrice = definition.nuclearSilo?.kind?.constructionPrice
                ?: definition.construction?.price
                ?: definition.build?.price
            val contractPrice = contract.basePrices[key]
            if (key != definition.id || contractPrice == null || contractPrice < 0L ||
                (declaredPrice != null && contractPrice != declaredPrice) ||
                definition.movement.type != MovementType.NONE || hp == null || !hp.isFinite() || hp <= 0.0 ||
                !hp.toFloat().isFinite()) return invalid()
        }
        return null
    }
}
