package com.rustedwarfare.reforge.core.sim.combat
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*

/** Admission of the one qualified AA representative, not arbitrary custom energy weapons. */
internal object AaBeamGunship {
    fun advanceCorpse(unit: MutableUnit, map: MapDefinition, delta: Double) {
        if (unit.definition.afterburn == null || unit.definition.movement.type != MovementType.AIR || unit.waterSettled) return
        val elapsed = delta.toFloat()
        if (unit.height > 0.0) {
            val moving = unit.speed != 0.0 || unit.flightVelocity.x != 0.0 || unit.flightVelocity.y != 0.0
            unit.sinkSpeed += (if (moving) .017f else .06f) * elapsed
            unit.height = (unit.height.toFloat() - unit.sinkSpeed * elapsed).toDouble()
            if (moving) unit.position = Position(unit.position.x + unit.flightVelocity.x * delta,
                unit.position.y + unit.flightVelocity.y * delta)
        } else if (!unit.flightLanded) {
            unit.flightLanded = true
            unit.flightLandedInWater = map.isLiquid(MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles),
                MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles))
            unit.sinkSpeed = 0f
        } else if (!unit.flightLandedInWater) {
            unit.height = 0.0
            unit.waterSettled = true
        } else if (unit.height > -10.0) {
            unit.sinkSpeed += .0008f * elapsed
            unit.height = (unit.height.toFloat() - unit.sinkSpeed * elapsed).toDouble()
        } else unit.waterSettled = true
        require(unit.sinkSpeed.isFinite() && unit.height.isFinite()) { "AA corpse must remain finite" }
    }

    fun supports(unit: UnitDefinition): Boolean {
        val profile = unit.afterburn ?: return false
        if (!profile.validIds()) return false
        val burning = unit.id == profile.boostedForm
        if (unit.id != profile.normalForm && !burning) return false
        if ((unit.afterburnTrailImagePath != null) != burning) return false
        val actions = unit.customActions ?: return false
        val afterBurnAction = actions.actions.firstOrNull { it.name == "afterBurn" } ?: return false
        if (afterBurnAction.targetTypeId != profile.boostedForm || afterBurnAction.canPlayerCancel || afterBurnAction.allowMultipleInQueue) {
            return false
        }
        if (burning) {
            val cancel = actions.actions.firstOrNull { it.name == "cancelBurn" } ?: return false
            val auto = actions.actions.firstOrNull { it.name == "autoSwitchBack" } ?: return false
            if (cancel.targetTypeId != profile.normalForm || auto.targetTypeId != profile.normalForm ||
                auto.automatic != AutomaticActionCondition.ENERGY_EMPTY) return false
        } else if (actions.actions.size != 1) return false
        val weapon = unit.combat ?: return false
        val turret = weapon.namedWeapons?.ordered?.singleOrNull() ?: return false
        val shot = weapon.projectile
        val beam = shot.beam ?: return false
        val mount = turret.mount
        return unit.className == "CustomUnitMetadata" &&
            unit.radius > 0.0 && unit.displayRadius > 0.0 && unit.maximumHealth != null &&
            unit.movement.type == MovementType.AIR && unit.movement.flight?.isValid() == true &&
            unit.movement.moveSpeed > 0.0 && unit.rotor == null &&
            unit.energy != null && unit.shadowImagePath != null &&
            weapon.turretImagePath != null && (weapon.deadImagePath != null || unit.durability?.deadImagePath != null) &&
            !shot.retargetOnDeath && shot.instant && shot.beam == beam &&
            mount.localX in -200.0..200.0 && mount.localY in -200.0..200.0 &&
            turret.shootDelay > 0.0 && turret.energyUsage > 0f &&
            unit.building == null && unit.production == null && unit.builder == null && unit.shield == null &&
            unit.transport == null && unit.submarine == null && unit.amphibiousJet == null && unit.pointDefense == null &&
            unit.upgrades == null && unit.income == null && unit.construction == null && unit.deathExplosion == null &&
            unit.mech == null && unit.fixedUnderwaterTarget == null && !unit.authoredWaterCombat &&
            unit.directHitTargetKind == DirectHitTargetKind.ORDINARY
    }
}
