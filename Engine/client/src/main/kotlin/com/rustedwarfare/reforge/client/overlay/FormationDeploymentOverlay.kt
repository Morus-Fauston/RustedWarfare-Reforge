package com.rustedwarfare.reforge.client.overlay

import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.rustedwarfare.reforge.client.input.TargetSelectionState
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Draws the live explicit formation deployment preview (`ENG-P032-004`):
 * - Formation front line across the planned slot span
 * - Facing arrow indicating `facingAngle` (flips 180° with `R` or `[⇅]`)
 * - Individual slot circles/capsules color-coded by movement domain / reachability
 */
internal object FormationDeploymentOverlay {

    fun draw(
        shapes: ShapeRenderer,
        projection: MapProjection,
        state: TargetSelectionState.FormationDeploy?,
    ) {
        if (state == null) return
        val plan = state.preview ?: return
        if (plan.assignments.isEmpty()) return

        // ScreenPlane heading: 0° = North (0,-1), 90° = East (1,0), 180° = South (0,1), 270° = West (-1,0).
        val heading = Math.toRadians(plan.facingAngle)
        val fwdX = sin(heading)
        val fwdY = -cos(heading)
        val anchor = plan.midpoint

        when (state.orderKind) {
            UnitTaskKind.ATTACK_MOVE -> shapes.setColor(0.96f, 0.36f, 0.28f, 0.92f)
            UnitTaskKind.PATROL -> shapes.setColor(0.95f, 0.80f, 0.28f, 0.92f)
            else -> shapes.setColor(0.24f, 0.92f, 0.88f, 0.92f)
        }
        val sx = projection.x(plan.lineStart.x)
        val sy = projection.y(plan.lineStart.y)
        val ex = projection.x(plan.lineEnd.x)
        val ey = projection.y(plan.lineEnd.y)
        shapes.line(sx, sy, ex, ey)

        // Facing arrow from midpoint.
        val arrowLen = 46.0
        val tip = Position(anchor.x + fwdX * arrowLen, anchor.y + fwdY * arrowLen)
        val ax = projection.x(anchor.x)
        val ay = projection.y(anchor.y)
        val tx = projection.x(tip.x)
        val ty = projection.y(tip.y)
        shapes.line(ax, ay, tx, ty)

        val headLen = 14.0
        val leftWingAngle = heading + PI * 0.78
        val rightWingAngle = heading - PI * 0.78
        val lx = projection.x(tip.x + sin(leftWingAngle) * headLen)
        val ly = projection.y(tip.y - cos(leftWingAngle) * headLen)
        val rx = projection.x(tip.x + sin(rightWingAngle) * headLen)
        val ry = projection.y(tip.y - cos(rightWingAngle) * headLen)
        shapes.line(tx, ty, lx, ly)
        shapes.line(tx, ty, rx, ry)

        // Individual slot outlines.
        for (i in 0 until plan.assignments.size) {
            val slot = plan.assignments[i]
            val radiusWorld = slot.outerRadius.coerceAtLeast(10.0)
            val cx = projection.x(slot.slotPosition.x)
            val cy = projection.y(slot.slotPosition.y)
            val rPx = (radiusWorld * projection.scale).toFloat().coerceAtLeast(6f)
            when {
                !slot.reachable -> shapes.setColor(0.95f, 0.30f, 0.28f, 0.90f)
                slot.movementType == MovementType.AIR -> shapes.setColor(0.45f, 0.76f, 1.0f, 0.90f)
                else -> shapes.setColor(0.25f, 0.94f, 0.85f, 0.90f)
            }
            shapes.circle(cx, cy, rPx, 20)
            if (hypot(slot.slotPosition.x - anchor.x, slot.slotPosition.y - anchor.y) >= 0.0) {
                val slotRad = Math.toRadians(slot.facingAngle)
                val ux = projection.x(slot.slotPosition.x + sin(slotRad) * radiusWorld * 0.85)
                val uy = projection.y(slot.slotPosition.y - cos(slotRad) * radiusWorld * 0.85)
                shapes.line(cx, cy, ux, uy)
            }
        }
    }
}
