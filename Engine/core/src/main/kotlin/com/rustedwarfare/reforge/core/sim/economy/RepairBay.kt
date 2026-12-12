package com.rustedwarfare.reforge.core.sim.economy
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*

/**
 * Capability-driven qualification for stationary repair bay buildings (ENG-P021-002 / ADR-017).
 * Replaces fixed unit ID / HP / price / radius / footprint locks with orthogonal invariants.
 */
internal object RepairBay {
    fun supports(unit: UnitDefinition): Boolean {
        if (unit.maintenance != MaintenanceProfile.NATIVE_REPAIR_BAY) return false
        val building = unit.building ?: return false
        val maxHp = unit.maximumHealth ?: return false
        val validFootprint = building.footprint.left <= 0 && building.footprint.top <= 0 &&
            building.footprint.right >= 0 && building.footprint.bottom >= 0 &&
            building.footprint.left <= building.footprint.right &&
            building.footprint.top <= building.footprint.bottom &&
            building.placementFootprint.left <= building.placementFootprint.right &&
            building.placementFootprint.top <= building.placementFootprint.bottom
        val validConstruction = unit.construction?.let {
            it.price >= 0L && it.rate.isFinite() && it.rate > 0f
        } ?: true
        val validBuild = unit.build?.let {
            it.price >= 0L && it.rate.isFinite() && it.rate > 0f &&
                (unit.construction == null || unit.construction.price == it.price)
        } ?: true
        return unit.movement.type == MovementType.NONE &&
            unit.radius.isFinite() && unit.radius > 0.0 &&
            unit.displayRadius.isFinite() && unit.displayRadius > 0.0 &&
            unit.totalFrames > 0 && unit.imageScale.isFinite() && unit.imageScale > 0.0 &&
            maxHp.isFinite() && maxHp > 0.0 &&
            validFootprint && validConstruction && validBuild &&
            unit.combat == null && unit.production == null && unit.builder == null &&
            unit.income == null && unit.pointDefense == null &&
            unit.mech == null && unit.rotor == null && unit.fixedUnderwaterTarget == null &&
            !unit.authoredWaterCombat && unit.submarine == null && unit.amphibiousJet == null &&
            unit.transport == null && unit.attachmentLayout == null && unit.attachmentModule == null &&
            unit.nuclearSilo == null
    }
}
