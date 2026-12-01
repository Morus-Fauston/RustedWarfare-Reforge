package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.sim.UnitObservation

data class HoverUnitFrame(val bodyX: Float, val bodyY: Float, val rotation: Float,
    val shadowX: Float, val shadowY: Float, val drawShadow: Boolean)

/** The caller supplies an authorized visible unit; delegates to [UnitSceneProjector]. */
object HoverPresentation {
    fun project(unit: UnitObservation, projection: MapProjection): HoverUnitFrame? =
        UnitSceneProjector.projectHoverUnit(unit, projection)
}
