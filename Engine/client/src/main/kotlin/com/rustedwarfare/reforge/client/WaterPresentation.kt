package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.UnitObservation
import java.util.Collections

data class WaterUnitFrame(
    val unitId: String,
    val bodyX: Float,
    val bodyY: Float,
    val bodyRotation: Float,
    val submerged: Boolean = false,
)

/** Current authorized ordinary water-body geometry, including its sinking corpse and submerged tint state. */
object WaterPresentation {
    /** True when an alive unit is actively submerged underwater (deep-sea translucent tint + shadow suppression). */
    fun isSubmerged(unit: UnitObservation): Boolean =
        unit.alive && (unit.submarine?.underwater == true || unit.amphibiousJet?.underwater == true || unit.height < -1.0)

    fun project(observation: PlayerObservation, projection: MapProjection): List<WaterUnitFrame> =
        Collections.unmodifiableList(observation.units.mapNotNull { unit ->
            if (unit.waterPose == null) return@mapNotNull null
            val center = unit.displayedBodyPosition()
            val x = projection.x(center.x)
            val y = projection.y(center.y)
            val rotation = -unit.heading.toFloat()
            if (listOf(x, y, rotation).any { !it.isFinite() }) null
            else WaterUnitFrame(unit.unitId, x, y, rotation, isSubmerged(unit))
        })
}
