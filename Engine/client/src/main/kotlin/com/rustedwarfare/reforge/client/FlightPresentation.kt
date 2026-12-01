package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.UnitObservation
import java.util.Collections

/** Caller supplies an authorized visible unit; this is also the click and box-selection center. */
internal fun UnitObservation.displayedVerticalShift(includeEnergy: Boolean = false): Double =
    UnitSceneProjector.displayedVerticalShift(this, includeEnergy)

internal fun UnitObservation.displayedBodyPosition(): Position =
    UnitSceneProjector.displayedBodyPosition(this)

data class FlightUnitFrame(val unitId: String, val bodyX: Float, val bodyY: Float, val bodyRotation: Float,
    val rotorX: Float, val rotorY: Float, val rotorRotation: Float, val drawShadow: Boolean)

/** Only presentation geometry from the caller's authorized view; delegates to [UnitSceneProjector]. */
object FlightPresentation {
    fun project(observation: PlayerObservation, projection: MapProjection): List<FlightUnitFrame> {
        val units = observation.units
        val out = ArrayList<FlightUnitFrame>(units.size)
        for (i in 0 until units.size) {
            UnitSceneProjector.projectFlightUnit(units[i], projection)?.let(out::add)
        }
        return Collections.unmodifiableList(out)
    }
}
