package com.rustedwarfare.reforge.client.render

import com.rustedwarfare.reforge.core.sim.UnitObservation

internal fun unitDrawOrder(units: List<UnitObservation>): List<UnitObservation> {
    fun layer(unit: UnitObservation): Int = when {
        unit.flightPose != null && unit.height > 0.0 -> 3
        !unit.alive -> 0
        unit.amphibiousJet?.surfacePresentation == false -> 1
        unit.amphibiousJet?.surfacePresentation == true || unit.flightPose != null -> 3
        else -> 2
    }
    val byId = units.associateBy { it.unitId }
    return units.sortedWith(compareBy({ unit ->
        val host = unit.attachment?.let { byId[it.parentUnitId] }
        layer(host ?: unit)
    }, { it.attachment != null }))
}
