package com.rustedwarfare.reforge.client.render
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.VisibleUnitWeapon
import java.util.Collections
import com.rustedwarfare.reforge.client.*

internal data class MechShaftFrame(val sourceY: Int, val sourceHeight: Int, val width: Float, val height: Float,
    val x: Float, val y: Float, val rotation: Float, val sourceImageHeight: Int)

internal data class MechLegFrame(val index: Int, val anchorX: Float, val anchorY: Float,
    val footX: Float, val footY: Float, val length: Float, val rotation: Float, val footRotation: Float,
    val shaft: MechShaftFrame? = null)

internal data class MechUnitFrame(val unitId: String, val rotation: Float, val legs: List<MechLegFrame>,
    val bodyX: Float, val bodyY: Float, val drawShadow: Boolean = false,
    val shadowX: Float = bodyX, val shadowY: Float = bodyY)

/** Geometry consumes only the caller's already-filtered observation; delegates to [UnitSceneProjector]. */
internal object MechPresentation {
    fun project(
        observation: PlayerObservation,
        projection: MapProjection,
        resources: SandboxRenderResources? = null,
    ): List<MechUnitFrame> {
        val weapons = observation.weapons
        val mainBodies = HashMap<String, VisibleUnitWeapon>()
        for (i in 0 until weapons.size) {
            val w = weapons[i]
            if (w.weaponName == "mainBody") mainBodies[w.unitId] = w
        }
        val units = observation.units
        val out = ArrayList<MechUnitFrame>(units.size)
        for (i in 0 until units.size) {
            val unit = units[i]
            if (!unit.alive || unit.mechPose == null) continue
            val appearance = resources?.units?.getValue(unit.typeId)
            UnitSceneProjector.projectMechUnit(unit, projection, appearance, mainBodies[unit.unitId])?.let(out::add)
        }
        return Collections.unmodifiableList(out)
    }
}
