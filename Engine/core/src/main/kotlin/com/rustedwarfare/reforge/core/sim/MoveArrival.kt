package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import kotlin.math.abs
import kotlin.math.hypot

/** Player-authorized result of one completed ordinary movement command. */
data class MoveArrival(val originalTarget: Position, val stoppedAt: Position, val distance: Double,
                       val stepIndex: Long, val group: Boolean) {
    internal companion object {
        fun distanceToHull(shape: MovementCollisionShape, position: Position, heading: Double, target: Position): Double {
            val distance = CapsuleGeometry.pointDistanceOutside(shape, position, heading, target)
            val roundoff = 64.0 * Math.ulp(maxOf(abs(target.x), abs(target.y), abs(position.x), abs(position.y)))
            return if (distance <= roundoff) 0.0 else distance
        }
    }
}
