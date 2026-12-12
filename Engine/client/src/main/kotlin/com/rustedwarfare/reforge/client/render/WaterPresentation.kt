package com.rustedwarfare.reforge.client.render
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.UnitObservation
import java.util.Collections
import com.rustedwarfare.reforge.client.*

internal data class WaterUnitFrame(
    val unitId: String,
    val bodyX: Float,
    val bodyY: Float,
    val bodyRotation: Float,
    val submerged: Boolean = false,
)

/** Current authorized ordinary water-body geometry; delegates to [UnitSceneProjector]. */
internal object WaterPresentation {
    /** True when an alive unit is actively submerged underwater (deep-sea translucent tint + shadow suppression). */
    fun isSubmerged(unit: UnitObservation): Boolean = UnitSceneProjector.isSubmerged(unit)

    fun project(observation: PlayerObservation, projection: MapProjection): List<WaterUnitFrame> {
        val units = observation.units
        val out = ArrayList<WaterUnitFrame>(units.size)
        for (i in 0 until units.size) {
            UnitSceneProjector.projectWaterUnit(units[i], projection)?.let(out::add)
        }
        return Collections.unmodifiableList(out)
    }
}
