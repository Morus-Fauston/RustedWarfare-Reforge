package com.rustedwarfare.reforge.core.sim.units
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*

/** Admission of the normal four-legged mobile bunker and its inherited fixed form. */
internal object Bunker {
    fun advanceHeight(unit: MutableUnit, delta: Double) {
        val target = unit.definition.groundHeight?.target ?: return
        val elapsed = delta.toFloat()
        var height = unit.height.toFloat()
        if (height < target) height = minOf(target, height + .2f * elapsed)
        val rate = minOf(kotlin.math.abs(height - 2f) * .02f + .2f,
            kotlin.math.abs(height - target) * .015f + .1f) * elapsed
        require(rate.isFinite()) { "Ground height step must remain finite" }
        height = if (height < target) minOf(target, height + rate) else maxOf(target, height - rate)
        require(height.isFinite()) { "Ground body height must remain finite" }
        unit.height = height.toDouble()
    }

    /** Orthogonal deployable-mech-bunker capability admission (zero unit ID or fixed stat locks). */
    fun supports(unit: UnitDefinition): Boolean {
        val actions = unit.customActions ?: return false
        if (actions.actions.none { it.targetTypeId != null && it.automatic == null }) return false
        if (!actions.automaticCooldown.isFinite() || actions.automaticCooldown < 0f) return false
        val groundHeight = unit.groundHeight ?: return false
        if (!groundHeight.target.isFinite()) return false
        val mech = unit.mech ?: return false
        if (!mech.isValid()) return false
        val maxHp = unit.maximumHealth ?: return false
        if (!maxHp.isFinite() || maxHp <= 0.0 || !unit.radius.isFinite() || unit.radius <= 0.0) return false
        if (unit.building != null && unit.movement.type != MovementType.NONE) return false
        return unit.transport == null && unit.submarine == null && unit.amphibiousJet == null &&
            unit.builder == null && unit.production == null && unit.upgrades == null && unit.income == null &&
            unit.attachmentLayout == null && unit.attachmentModule == null
    }
}
