package com.rustedwarfare.reforge.core.sim.units
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.navigation.MotionGoalGeometry
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import kotlin.math.abs
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

internal data class BodyTurn(val difference: Double, val applied: Double, val reversing: Boolean)

/** Shared ordinary body steering; mech presentation and feet remain in MechMotion. */
internal object BodyMotion {
    /** Minimum dwell cooldown (ticks, ~0.47s at 60Hz) after entering or exiting direct reverse (ENG-TEST015-003). */
    const val DIRECT_REVERSE_GEAR_DWELL_TICKS: Long = 28L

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
        executionStep: Long = -1L,
        reverseIntentAim: Position? = null,
    ): BodyTurn {
        val desired = ScreenPlane.desired(unit.position, target)
        val movement = UnitLocomotion.movement(unit)
        val revPct = movement.reverseSpeedPercentage
        val pointGoal = unit.motionContract?.goal as? MotionGoalGeometry.Point
        val shortReverseDistance = UnitLocomotion.shortReverseDistance(unit.definition)
        var evaluatedDirectReverse = false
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
                val useAntiTwitchDwell = !movement.canTurnInPlace &&
                    movement.type != com.rustedwarfare.reforge.core.content.MovementType.WATER
                evaluatedDirectReverse = useAntiTwitchDwell
                // SPEC §4.2.2 + ENG-TEST015-003 Loop 1:
                // Slow/linear reverse in (0.0, 1.0]. For non-fluid `!canTurnInPlace` units (which lack
                // water lever-reaction slip), anchor on the unperturbed segment intent (never ORCA jitter)
                // with a bounded minimum gear-dwell cooldown so close rear-side scraping cannot F<->R ping-pong.
                val finalGoal = unit.moveTarget ?: target
                val intentAim = if (useAntiTwitchDwell) (reverseIntentAim ?: target) else target
                val hullLen = maxOf(12.0, UnitLocomotion.hullLength(unit.definition))
                val maxDist = (if (wasReversing) 3.25 else 3.0) * hullLen
                val goalDiff = abs(ScreenPlane.difference(ScreenPlane.desired(unit.position, finalGoal), unit.heading))
                val intentDiff = abs(ScreenPlane.difference(ScreenPlane.desired(unit.position, intentAim), unit.heading))
                val angleThreshold = if (wasReversing) 85.0 else 110.0
                val directSegment = unit.pathPoints.size <= 1 ||
                    ScreenPlane.distanceSquared(unit.pathPoints.first(), finalGoal) <= 9.0
                val distSqToGoal = ScreenPlane.distanceSquared(unit.position, finalGoal)
                val minStartRevDistSq = if (wasReversing) 0.0 else 64.0
                val baseEligible = unit.birthRemaining == 0f &&
                    unit.nav.kTurnState == null &&
                    !unit.nav.directReverseBlocked &&
                    (pointGoal == null || pointGoal.allowShortReverse) &&
                    directSegment &&
                    distSqToGoal <= maxDist * maxDist
                val inGearCooldown = useAntiTwitchDwell &&
                    executionStep >= 0L &&
                    executionStep < unit.nav.directReverseGearCooldownUntilStep
                if (inGearCooldown) {
                    if (wasReversing) {
                        // Hold reverse during dwell unless emergency invalidation / rear blockage occurs.
                        baseEligible && goalDiff > 55.0 && (rearClear?.invoke() != false)
                    } else {
                        false
                    }
                } else {
                    baseEligible &&
                        distSqToGoal >= minStartRevDistSq &&
                        goalDiff > angleThreshold && intentDiff > angleThreshold &&
                        (rearClear?.invoke() != false)
                }
            }
        }
        if (evaluatedDirectReverse && reverse != wasReversing && executionStep >= 0L) {
            unit.nav = unit.nav.copy(
                directReverseGearCooldownUntilStep = executionStep + DIRECT_REVERSE_GEAR_DWELL_TICKS,
            )
        }
        if (reverse != wasReversing) unit.combat?.let { it.idleHold = maxOf(25f, it.idleHold) }
        val aim = if (reverse) Position(2.0 * unit.position.x - target.x, 2.0 * unit.position.y - target.y) else target
        val headingBefore = unit.heading
        val difference = AcceleratedSteering.turn(unit, aim, delta, faultHook)
        val afterSteering = unit.heading
        if (alignHeading && abs(ScreenPlane.difference(desired, afterSteering)) < 0.01) {
            unit.heading = desired
            unit.angularVelocity = 0.0
            AcceleratedSteering.syncRotateWithBodyTurrets(unit, ScreenPlane.difference(desired, afterSteering))
        }
        val applied = ScreenPlane.difference(unit.heading, headingBefore)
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
        executionStep: Long = -1L,
        reverseIntentAim: Position? = null,
    ): Double =
        turn(
            unit, target, delta, unit.bodyReversing, allowReverse, alignHeading, faultHook,
            forcedReverse, rearClear, executionStep, reverseIntentAim,
        ).also {
            unit.bodyReversing = it.reversing
        }.difference
}
