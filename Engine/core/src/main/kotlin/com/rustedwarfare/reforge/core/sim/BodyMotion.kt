package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.navigation.MotionGoalGeometry
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import kotlin.math.abs

internal data class BodyTurn(val difference: Double, val applied: Double, val reversing: Boolean)

/** Shared ordinary body steering; mech presentation and feet remain in MechMotion. */
internal object BodyMotion {
    fun turn(
        unit: MutableUnit,
        target: Position,
        delta: Double,
        wasReversing: Boolean,
        allowReverse: Boolean = true,
        alignHeading: Boolean = false,
        faultHook: ((MutableUnit) -> Unit)? = null,
        forcedReverse: Boolean? = null,
        rearClear: (() -> Boolean)? = null,
    ): BodyTurn {
        val desired = ScreenPlane.desired(unit.position, target)
        val movement = UnitLocomotion.movement(unit)
        val revPct = movement.reverseSpeedPercentage
        val pointGoal = unit.motionContract?.goal as? MotionGoalGeometry.Point
        val shortReverseDistance = UnitLocomotion.shortReverseDistance(unit.definition)
        val reverse = when {
            !allowReverse -> false
            forcedReverse != null -> forcedReverse
            shortReverseDistance != null -> {
                unit.birthRemaining == 0f &&
                    pointGoal?.allowShortReverse == true && unit.pathPoints.size in 1..2 &&
                    ScreenPlane.distanceSquared(unit.position, target) < shortReverseDistance * shortReverseDistance &&
                    abs(ScreenPlane.difference(desired, unit.heading)) > 100.0
            }
            revPct <= 0.0 -> false
            revPct > 0.95 && !movement.effectiveLinearThrottle ->
                abs(ScreenPlane.difference(desired, unit.heading)) > 100.0
            else -> {
                // SPEC §4.2.2: Slow/linear reverse in (0.0, 1.0] when final goal is directly in the rear sector
                // (> 110°, with 85° hysteresis while already backing up), within <= 3x hull length, with no
                // intermediate detour bend and an unobstructed player-authorized rear corridor.
                val finalGoal = unit.moveTarget ?: target
                val hullLen = maxOf(12.0, UnitLocomotion.hullLength(unit.definition))
                val maxDist = (if (wasReversing) 3.25 else 3.0) * hullLen
                val goalDiff = abs(ScreenPlane.difference(ScreenPlane.desired(unit.position, finalGoal), unit.heading))
                val targetDiff = abs(ScreenPlane.difference(desired, unit.heading))
                val angleThreshold = if (wasReversing) 85.0 else 110.0
                val directSegment = unit.pathPoints.size <= 1 ||
                    ScreenPlane.distanceSquared(unit.pathPoints.first(), finalGoal) <= 9.0
                val distSqToGoal = ScreenPlane.distanceSquared(unit.position, finalGoal)
                val minStartRevDistSq = if (wasReversing) 0.0 else 64.0
                unit.birthRemaining == 0f &&
                    unit.nav.kTurnState == null &&
                    !unit.nav.directReverseBlocked &&
                    (pointGoal == null || pointGoal.allowShortReverse) &&
                    directSegment &&
                    distSqToGoal >= minStartRevDistSq &&
                    distSqToGoal <= maxDist * maxDist &&
                    goalDiff > angleThreshold && targetDiff > angleThreshold &&
                    (rearClear?.invoke() != false)
            }
        }
        if (reverse != wasReversing) unit.combat?.let { it.idleHold = maxOf(25f, it.idleHold) }
        val aim = if (reverse) Position(2.0 * unit.position.x - target.x, 2.0 * unit.position.y - target.y) else target
        val headingBefore = unit.heading
        val difference = AcceleratedSteering.turn(unit, aim, delta, faultHook)
        if (alignHeading && abs(ScreenPlane.difference(desired, unit.heading)) < 0.01) {
            unit.heading = desired
            unit.angularVelocity = 0.0
        }
        val applied = ScreenPlane.difference(unit.heading, headingBefore)
        // Independent-aim amphibious bodies hold their turret aim only while tracking a combat target.
        val idleAmphibious = unit.amphibiousState != null && unit.primaryCombatTargetId == null
        if (unit.definition.combat?.rotateWithBody == true || idleAmphibious) {
            for (state in unit.namedWeapons?.values ?: listOfNotNull(unit.combat)) {
                state.turretHeading = ScreenPlane.normalize(state.turretHeading + applied)
            }
        }
        return BodyTurn(difference, applied, reverse)
    }

    fun turnOrdinary(
        unit: MutableUnit,
        target: Position,
        delta: Double,
        allowReverse: Boolean = true,
        alignHeading: Boolean = false,
        faultHook: ((MutableUnit) -> Unit)? = null,
        forcedReverse: Boolean? = null,
        rearClear: (() -> Boolean)? = null,
    ): Double =
        turn(unit, target, delta, unit.bodyReversing, allowReverse, alignHeading, faultHook, forcedReverse, rearClear).also {
            unit.bodyReversing = it.reversing
        }.difference
}
