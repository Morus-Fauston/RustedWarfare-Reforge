package com.rustedwarfare.reforge.core.sim.tactics
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.MovementProfile
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*

/**
 * Concrete 2D screen-plane geometry, differential steering, time-tick validation, and chassis
 * propulsion kinematics (ENG-P017-004).
 *
 * Replaces the 9 single-implementation `ExperimentalPolicies` fake interfaces and removes the
 * hidden non-final `< 9.0` dead-zone in [ReferencePropulsion] that previously forced callers to
 * pass fabricated `maxOf(d2, ...)` distances.
 */
internal object ScreenPlane {
    fun supports(model: CoordinateModel): Boolean = model.space == "2d" && model.xAxis == "x-right" &&
        model.yAxis == "y-down" && model.origin == "top-left" && model.unit == "world-unit" &&
        model.valueType == "double" && model.precision == "ieee754-binary64"

    fun normalize(heading: Double): Double = ((heading % 360.0) + 360.0) % 360.0

    fun difference(desired: Double, heading: Double): Double =
        ((desired - heading + 180.0) % 360.0 + 360.0) % 360.0 - 180.0

    fun desired(position: Position, target: Position): Double =
        normalize(Math.toDegrees(atan2(target.x - position.x, -(target.y - position.y))))

    fun distanceSquared(position: Position, target: Position): Double =
        (target.x - position.x) * (target.x - position.x) + (target.y - position.y) * (target.y - position.y)

    fun displacement(heading: Double, distance: Double): Position =
        Position(sin(Math.toRadians(heading)) * distance, -cos(Math.toRadians(heading)) * distance)
}

internal object AcceleratedSteering {
    fun syncRotateWithBodyTurrets(unit: MutableUnit, appliedTurn: Double) {
        if (appliedTurn == 0.0) return
        // Independent-aim amphibious bodies hold their turret aim only while tracking a combat target.
        val idleAmphibious = unit.amphibiousState != null && unit.primaryCombatTargetId == null
        if (unit.definition.combat?.rotateWithBody == true || idleAmphibious) {
            val slots = unit.namedWeaponSlots
            if (slots != null) {
                for (i in slots.indices) {
                    val state = slots[i]
                    state.turretHeading = ScreenPlane.normalize(state.turretHeading + appliedTurn)
                }
            } else {
                val state = unit.combat
                if (state != null) {
                    state.turretHeading = ScreenPlane.normalize(state.turretHeading + appliedTurn)
                }
            }
        }
    }

    fun turn(
        unit: MutableUnit,
        target: Position,
        delta: Double,
        faultHook: ((MutableUnit) -> Unit)? = null,
    ): Double {
        faultHook?.invoke(unit)
        val movement = UnitLocomotion.movement(unit)
        val turnLimit = unit.effectiveStats?.extra?.get("maxturnspeed") ?: movement.maxTurnSpeed
        val prevHeading = unit.heading
        val diff = ScreenPlane.difference(ScreenPlane.desired(unit.position, target), prevHeading)
        if (abs(diff) < 0.01) {
            if (!movement.canTurnInPlace && abs(unit.speed) <= 1e-9) unit.angularVelocity = 0.0
            return 0.0
        }
        if (!movement.canTurnInPlace) {
            val absSpeed = abs(unit.speed)
            if (absSpeed <= 1e-9 || movement.moveSpeed <= 1e-9) {
                unit.angularVelocity = 0.0
                return diff
            }
            val maxSpeed = UnitLocomotion.effectiveMaximumSpeed(unit, movement).coerceAtLeast(1e-6)
            val speedRatio = (absSpeed / maxSpeed).coerceIn(0.0, 1.0)
            val maxTurnRate = turnLimit * speedRatio
            val direction = if (diff < 0.0) -1.0 else 1.0
            val acceleration = movement.turnAcceleration
            val turn = if (acceleration == 0.0) {
                unit.angularVelocity = direction * maxTurnRate
                direction * minOf(maxTurnRate * delta, abs(diff))
            } else {
                val scaledAccel = acceleration * maxOf(0.25, speedRatio)
                val slowing = abs(diff) < abs(unit.angularVelocity) / maxOf(scaledAccel, 1e-6) &&
                    (diff > 0.0) == (unit.angularVelocity > 0.0)
                val targetVel = direction * if (slowing) minOf(maxTurnRate, scaledAccel) else maxTurnRate
                val nextVel = approach(unit.angularVelocity, targetVel, scaledAccel * delta)
                    .coerceIn(-maxTurnRate, maxTurnRate)
                unit.angularVelocity = nextVel
                val candidate = nextVel * delta
                if (abs(candidate) > abs(diff)) {
                    unit.angularVelocity = 0.0
                    diff
                } else candidate
            }
            unit.heading = ScreenPlane.normalize(prevHeading + turn)
            syncRotateWithBodyTurrets(unit, ScreenPlane.difference(unit.heading, prevHeading))
            return diff
        }
        val direction = if (diff < 0.0) -1.0 else 1.0
        val acceleration = movement.turnAcceleration
        val turn = if (acceleration == 0.0) {
            direction * minOf(turnLimit * delta, abs(diff))
        } else {
            val rate = if (abs(diff) < abs(unit.angularVelocity) / acceleration) acceleration else turnLimit
            unit.angularVelocity = approach(unit.angularVelocity, direction * rate, acceleration * delta)
            if (unit.effectiveStats?.extra?.containsKey("maxturnspeed") == true)
                unit.angularVelocity = unit.angularVelocity.coerceIn(-turnLimit,turnLimit)
            val candidate = unit.angularVelocity * delta
            if (abs(candidate) > abs(diff)) {
                unit.angularVelocity = 0.0
                diff
            } else candidate
        }
        unit.heading = ScreenPlane.normalize(prevHeading + turn)
        syncRotateWithBodyTurrets(unit, ScreenPlane.difference(unit.heading, prevHeading))
        return diff
    }
}

internal object StrictCapture {
    fun inside(distanceSquared: Double, radius: Double): Boolean = distanceSquared < radius * radius
}

internal object FixedSimTick {
    fun supports(model: TimeModel): Boolean = model.deltaUnit == "sim-tick" &&
        model.precision == "ieee754-binary64" && model.stepRule == "fixed-explicit-delta"

    fun validate(step: Step, model: TimeModel) {
        require(step.delta == 1.0) { "First-slice delta must be exactly 1.0" }
        require(step.deltaUnit == model.deltaUnit) { "deltaUnit must match the declared time model" }
    }
}

internal fun approach(current: Double, target: Double, amount: Double): Double = when {
    current < target -> (current + amount).coerceAtMost(target)
    current > target -> (current - amount).coerceAtLeast(target)
    else -> current
}

/**
 * Concrete chassis propulsion model explicitly distinguishing cruising (`finalStop = false`) from
 * final-stop braking (`finalStop = true`, gated by `stopRadius`).
 *
 * Never zeroes propulsion at `< 9.0` or `< 16.0` during intermediate waypoints, reentry alignment,
 * flow-field lookahead, or flank sliding, eliminating all fabricated `maxOf(d2, ...)` caller hacks.
 */
internal object ReferencePropulsion {
    fun targetSpeed(
        profile: MovementProfile,
        speed: Double,
        distanceSquared: Double,
        diff: Double,
        finalStop: Boolean,
        stopRadius: Double = 4.0,
    ): Double = profile.moveSpeed * targetFraction(profile, speed, distanceSquared, diff, finalStop, stopRadius)

    fun targetFraction(
        profile: MovementProfile,
        speed: Double,
        distanceSquared: Double,
        diff: Double,
        finalStop: Boolean,
        stopRadius: Double = 4.0,
    ): Double {
        val v = profile.moveSpeed
        val turn = profile.maxTurnSpeed
        val ratio = if (v == 0.0) 0.0 else speed / v
        var limit = 20.0
        if (distanceSquared > 361.0) limit = 46.0
        if (distanceSquared > 3600.0) limit = 89.0
        if (turn < 1.4) limit = if (distanceSquared > 6400.0) limit * 0.5 else 17.0
        if (v > 5.0 && ratio > -0.01 && ratio < 0.01) limit = 1.0
        if (turn < 1.1) limit *= 0.7
        if (ratio > 0.4 && distanceSquared > 16900.0) limit = 180.0

        val stopRadiusSq = if (finalStop && stopRadius > 0.0) stopRadius * stopRadius else 0.0
        var fraction = if (abs(diff) <= limit && !(finalStop && distanceSquared < stopRadiusSq)) 1.0 else 0.0
        if (finalStop && fraction != 0.0) {
            if (distanceSquared < 324.0 && profile.moveDecelerationSpeed < 0.13 && v > 1.0) fraction *= 0.5
            if (distanceSquared < 169.0 && profile.moveDecelerationSpeed < 0.15 && v > 0.9) fraction *= 0.5
            if (v > 5.0) {
                if (distanceSquared < 324.0 && fraction > 0.5) fraction = 0.5
                if (distanceSquared < 81.0 && fraction > 0.25) fraction = 0.25
            }
        }
        return fraction
    }
}
