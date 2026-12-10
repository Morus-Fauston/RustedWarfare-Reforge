package com.rustedwarfare.reforge.client.render
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.client.*

internal data class HoverUnitFrame(val bodyX: Float, val bodyY: Float, val rotation: Float,
    val shadowX: Float, val shadowY: Float, val drawShadow: Boolean)

/** The caller supplies an authorized visible unit; delegates to [UnitSceneProjector]. */
internal object HoverPresentation {
    fun project(unit: UnitObservation, projection: MapProjection): HoverUnitFrame? =
        UnitSceneProjector.projectHoverUnit(unit, projection)
}
