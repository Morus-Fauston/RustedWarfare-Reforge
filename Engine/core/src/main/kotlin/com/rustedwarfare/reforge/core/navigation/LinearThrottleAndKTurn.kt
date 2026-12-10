package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.tactics.approach
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Domain-agnostic four-stage linear throttle propulsion, remaining-path arc-length braking,
 * rear clearance checks for slow direct reverse, and bounded local reactive K-Turn escape
 * (ADR-018 / SPEC §4.2 / ENG-P020-002).
 *
 * Guarantees:
 * - Zero global multi-dimensional `(x, y, theta, gear)` search-tree state explosion (Guardrail 2);
 * - Exact discrete-step braking envelope converging smoothly to `0` at the final destination
 *   without overshoot oscillation or full-speed air-wall stops;
 * - Gear switches (`+ <-> -`) always decelerate linearly through `0` via `moveDecelerationSpeed`;
 * - Reactive K-Turn strictly bounded to at most [MAX_K_TURN_REVERSALS] (`2`) reversals per trap region.
 */
internal object LinearThrottleAndKTurn {
    const val MAX_K_TURN_REVERSALS = 2
    const val MAX_K_TURN_DYNAMIC_REFUNDS = 2
    private const val TRAP_RESET_HULL_MULTIPLIER = 3.6
    private const val MIN_FORWARD_ESCAPE_HULL_MULTIPLIER = 1.15
    private const val K_TURN_REVERSE_HULL_MULTIPLIER = 1.45

    data class KTurnSteeringOverride(
        val activeReversing: Boolean,
        val steerTarget: Position,
        val forcedReverse: Boolean,
        val speedCap: Double,
    )

    /**
     * Computes true remaining travel arc length `s_rem` along the active guidance / waypoint chain
     * down to [finalTarget], preventing intermediate waypoints from triggering false braking.
     */
    fun computeRemainingArcLength(
        unit: MutableUnit,
        movement: MovementProfile,
        maximumSpeed: Double,
        currentAim: Position,
        finalTarget: Position,
        guidanceSample: NavigationGuidance.Sample?,
        rangeGoal: MotionGoalGeometry.RangeBand?,
        reversing: Boolean,
    ): Double {
        val basePolyline = when {
            guidanceSample != null && (guidanceSample.fromFlowField && unit.landingMember?.claimed == null) ->
                guidanceSample.remainingDistance
            guidanceSample != null && !guidanceSample.fromFlowField ->
                guidanceSample.remainingDistance
            unit.pathPoints.size >= 2 -> {
                val pts = unit.pathPoints
                var sum = hypot(pts[0].x - unit.position.x, pts[0].y - unit.position.y)
                for (i in 0 until pts.lastIndex) {
                    sum += hypot(pts[i + 1].x - pts[i].x, pts[i + 1].y - pts[i].y)
                }
                sum
            }
            else -> hypot(finalTarget.x - unit.position.x, finalTarget.y - unit.position.y)
        }
        var total = basePolyline
        if (!movement.canTurnInPlace && basePolyline > 6.0) {
            val travelHeading = if (reversing) ScreenPlane.normalize(unit.heading + 180.0) else unit.heading
            val aimHeading = ScreenPlane.desired(unit.position, currentAim)
            val errRad = Math.toRadians(abs(ScreenPlane.difference(aimHeading, travelHeading)))
            val rMin = UnitLocomotion.minimumTurnRadius(maximumSpeed, movement.maxTurnSpeed)
            if (errRad > 0.15 && rMin > 1.0) {
                val clampedAngle = min(errRad, Math.PI * 0.5)
                val arcExtra = rMin * (clampedAngle - sin(clampedAngle)) * 0.5
                val fadeWindow = maxOf(8.0, rMin * 0.6)
                val fade = ((basePolyline - 4.0) / fadeWindow).coerceIn(0.0, 1.0)
                total += min(basePolyline * 0.35, arcExtra) * fade
            }
        }
        if (rangeGoal != null) {
            total = (total - rangeGoal.range).coerceAtLeast(0.0)
        }
        return total.coerceAtLeast(0.0)
    }

    /**
     * Four-stage linear throttle target speed (signed: `+` forward, `-` reverse):
     * - Stage 1 (Ramp-up): requests full cruise cap so [integrateSpeed] climbs linearly at `a_acc`;
     * - Stage 2 (Cornering): keeps smooth non-zero cornering speed for `!canTurnInPlace` and moving vessels;
     * - Stage 3 (Predictive Braking): bounds speed by discrete-exact `sqrt(2 * a_dec * s_rem)` envelope.
     */
    fun computeTargetSpeed(
        movement: MovementProfile,
        currentSpeed: Double,
        maximumSpeed: Double,
        remainingArcLength: Double,
        headingErrorDeg: Double,
        applyFinalStop: Boolean,
        reversing: Boolean,
        delta: Double,
    ): Double {
        if (maximumSpeed <= 1e-7) return 0.0
        val cruiseCap = if (reversing) {
            maximumSpeed * movement.reverseSpeedPercentage.coerceIn(0.0, 1.0)
        } else {
            maximumSpeed
        }
        if (cruiseCap <= 1e-7) return 0.0

        val absErr = abs(headingErrorDeg)
        val curveFactor = when {
            movement.ignoringBody -> 1.0
            !movement.canTurnInPlace -> when {
                absErr <= 12.0 -> 1.0
                absErr >= 110.0 -> 0.42
                else -> 0.42 + 0.58 * cos(Math.toRadians((absErr - 12.0) * (90.0 / 98.0)))
            }
            abs(currentSpeed) < 1e-4 && absErr > 55.0 -> 0.0
            absErr <= 15.0 -> 1.0
            absErr >= 120.0 -> 0.28
            else -> 0.28 + 0.72 * cos(Math.toRadians((absErr - 15.0) * (90.0 / 105.0)))
        }

        val cruiseTarget = cruiseCap * curveFactor
        val magnitude = if (applyFinalStop) {
            if (remainingArcLength <= 1e-4) {
                0.0
            } else {
                val dt = maxOf(1e-3, delta)
                val aDec = maxOf(1e-5, movement.moveDecelerationSpeed) * maximumSpeed
                val aStep = aDec * dt
                val vBrake = min(
                    remainingArcLength / dt,
                    (sqrt(2.0 * aDec * remainingArcLength + 0.25 * aStep * aStep) - 0.5 * aStep).coerceAtLeast(0.0),
                )
                min(cruiseTarget, vBrake)
            }
        } else {
            cruiseTarget
        }
        return if (reversing) -magnitude else magnitude
    }

    /**
     * Stage 1 & Stage 4 velocity integrator for `effectiveLinearThrottle` units:
     * - Opposing signs (`currentSpeed * targetSpeed < 0`) MUST first decelerate to `0.0` at `a_dec`;
     * - Increasing speed magnitude (`|target| > |current|`) ramps linearly at `a_acc`;
     * - Decreasing speed magnitude (`|target| < |current|`) brakes linearly at `a_dec`.
     */
    fun integrateSpeed(
        movement: MovementProfile,
        currentSpeed: Double,
        targetSpeed: Double,
        maximumSpeed: Double,
        delta: Double,
    ): Double {
        if (delta <= 0.0 || maximumSpeed <= 0.0) return currentSpeed
        val aAccStep = maxOf(1e-5, movement.moveAccelerationSpeed) * maximumSpeed * delta
        val aDecStep = maxOf(1e-5, movement.moveDecelerationSpeed) * maximumSpeed * delta
        if (currentSpeed * targetSpeed < -1e-9) {
            return approach(currentSpeed, 0.0, aDecStep)
        }
        val absCurr = abs(currentSpeed)
        val absTarg = abs(targetSpeed)
        val stepAmount = if (absTarg >= absCurr - 1e-12) aAccStep else aDecStep
        return approach(currentSpeed, targetSpeed, stepAmount)
    }

    internal class RearUnitOccupancy(
        val mover: MutableUnit,
        val spatialIndex: WorldSpatialIndex,
        val isKnown: (MutableUnit) -> Boolean,
        val canDisplace: (MutableUnit) -> Boolean,
    )

    private fun isBlockingRearUnit(
        mover: MutableUnit,
        other: MutableUnit,
        isKnown: (MutableUnit) -> Boolean,
        canDisplace: (MutableUnit) -> Boolean,
    ): Boolean {
        if (other === mover || !UnitContact.shareLayer(mover, other) || !isKnown(other)) return false
        if (!canDisplace(other) || !UnitContact.canPushMass(mover, other)) return true
        val otherSpeed = abs(other.speed)
        // Stationary / parked units (no active route) block astern maneuvering;
        // actively moving convoy peers are only treated as static blockers when genuinely stalled.
        if (other.moveTarget == null) return otherSpeed < 0.08
        return otherSpeed < 0.03 && other.stalledRouteTicks >= 5L
    }

    private fun isPoseOrSegmentClearOfRearUnits(
        shape: MovementCollisionShape,
        from: Position,
        fromHeading: Double,
        to: Position,
        toHeading: Double,
        occ: RearUnitOccupancy?,
        useHardCore: Boolean = true,
    ): Boolean {
        if (occ == null) return true
        val moverDef = occ.mover.definition
        val layer = UnitContact.layer(occ.mover)?.let(SpatialLayer::fromContact) ?: return true
        val reach = UnitContact.boundingRadius(moverDef.movementCollision) + 48.0
        val minX = minOf(from.x, to.x) - reach
        val maxX = maxOf(from.x, to.x) + reach
        val minY = minOf(from.y, to.y) - reach
        val maxY = maxOf(from.y, to.y) + reach
        val segDist = hypot(to.x - from.x, to.y - from.y)
        val dHeading = ScreenPlane.difference(toHeading, fromHeading)
        val distSamples = if (segDist <= 8.0) 1 else (segDist / 8.0).toInt().coerceIn(2, 12)
        val angleSamples = if (abs(dHeading) <= 10.0) 1 else (abs(dHeading) / 10.0).toInt().coerceIn(2, 8)
        val samples = maxOf(distSamples, angleSamples)
        var blocked = false
        occ.spatialIndex.forEachInBoundsUnordered(layer, minX, maxX, minY, maxY) { other ->
            if (blocked) return@forEachInBoundsUnordered true
            if (!isBlockingRearUnit(occ.mover, other, occ.isKnown, occ.canDisplace)) return@forEachInBoundsUnordered false
            val forceStrict = occ.spatialIndex.forceStrictHardHull
            val moverShape = if (useHardCore) moverDef.pairHardCoreShape(other.definition, forceStrict) else moverDef.movementCollision
            val otherShape = if (useHardCore) other.definition.pairHardCoreShape(moverDef, forceStrict) else other.definition.movementCollision
            val curClear = CapsuleGeometry.clearance(moverShape, from, fromHeading, otherShape, other.position, other.heading)
            val floorClear = minOf(0.0, curClear) - 1e-4
            for (s in 1..samples) {
                val t = s.toDouble() / samples
                val px = from.x + (to.x - from.x) * t
                val py = from.y + (to.y - from.y) * t
                val ph = if (dHeading == 0.0) fromHeading else ScreenPlane.normalize(fromHeading + dHeading * t)
                val nextClear = CapsuleGeometry.clearance(moverShape, Position(px, py), ph, otherShape, other.position, other.heading)
                if (nextClear < floorClear) {
                    blocked = true
                    return@forEachInBoundsUnordered true
                }
            }
            false
        }
        return !blocked
    }

    private fun clampSegmentAgainstRearUnits(
        shape: MovementCollisionShape,
        from: Position,
        to: Position,
        heading: Double,
        occ: RearUnitOccupancy?,
        useHardCore: Boolean = true,
    ): Position {
        if (occ == null) return to
        val segDist = hypot(to.x - from.x, to.y - from.y)
        if (segDist <= 1e-6) return to
        if (isPoseOrSegmentClearOfRearUnits(shape, from, heading, to, heading, occ, useHardCore)) return to
        var lo = 0.0
        var hi = 1.0
        for (i in 0 until 8) {
            val mid = (lo + hi) * 0.5
            val probe = Position(from.x + (to.x - from.x) * mid, from.y + (to.y - from.y) * mid)
            if (isPoseOrSegmentClearOfRearUnits(shape, from, heading, probe, heading, occ, useHardCore)) {
                lo = mid
            } else {
                hi = mid
            }
        }
        return Position(from.x + (to.x - from.x) * lo, from.y + (to.y - from.y) * lo)
    }

    fun hasStaticOrHeavyRearBlocker(
        unit: MutableUnit,
        map: MapDefinition,
        occ: RearUnitOccupancy?,
    ): Boolean {
        if (occ == null) return false
        val shape = UnitLocomotion.terrainHull(unit, map) ?: return false
        val hullLen = maxOf(16.0, UnitLocomotion.hullLength(unit.definition))
        val probeDist = maxOf(8.0, hullLen * 0.25)
        val backStep = ScreenPlane.displacement(ScreenPlane.normalize(unit.heading + 180.0), probeDist)
        val backPos = Position(unit.position.x + backStep.x, unit.position.y + backStep.y)
        if (!isPoseOrSegmentClearOfRearUnits(shape, unit.position, unit.heading, backPos, unit.heading, occ, useHardCore = false)) {
            return true
        }
        val yawLeft = ScreenPlane.normalize(unit.heading - 4.0)
        val yawRight = ScreenPlane.normalize(unit.heading + 4.0)
        return !isPoseOrSegmentClearOfRearUnits(shape, unit.position, unit.heading, backPos, yawLeft, occ, useHardCore = false) &&
            !isPoseOrSegmentClearOfRearUnits(shape, unit.position, unit.heading, backPos, yawRight, occ, useHardCore = false)
    }

    /**
     * Verifies over player-authorized [terrain] (never leaking fog-hidden enemy structures/terrain)
     * and authorized same-layer blocking units in [rearUnitOccupancy] that the full straight rear
     * corridor from [unit] to [target] is clear before engaging slow direct reverse.
     */
    fun isRearClearForDirectReverse(
        unit: MutableUnit,
        map: MapDefinition,
        terrain: PlanningTerrain,
        movement: MovementProfile,
        target: Position,
        rearUnitOccupancy: RearUnitOccupancy? = null,
    ): Boolean {
        if (unit.nav.directReverseBlocked) return false
        if (unit.pathPoints.size > 1 && ScreenPlane.distanceSquared(unit.pathPoints.first(), target) > 9.0) {
            return false
        }
        val hullLen = maxOf(12.0, UnitLocomotion.hullLength(unit.definition))
        val distToTarget = hypot(target.x - unit.position.x, target.y - unit.position.y)
        if (distToTarget <= 1.0) return true
        val boundR = UnitLocomotion.boundaryRadius(unit)
        val shape = UnitLocomotion.terrainHull(unit, map)
            ?: return !PlanningCenterTerrain.intersects(terrain, target, boundR) &&
                PlanningSegmentClearance.allows(terrain, unit.position, target, boundR)
        val grid = HullTerrainGrid.authorized(terrain)
        val initialProbeLen = min(distToTarget, maxOf(10.0, hullLen * 0.35))
        val backStep = ScreenPlane.displacement(ScreenPlane.normalize(unit.heading + 180.0), initialProbeLen)
        val backProbe = Position(unit.position.x + backStep.x, unit.position.y + backStep.y)
        val revAlignHeading = ScreenPlane.normalize(ScreenPlane.desired(unit.position, target) + 180.0)
        val tolerance = maxOf(2.5, hullLen * 0.06)
        return when (shape) {
            is MovementCollisionShape.Rectangle -> {
                val terrainInitial = RectangularTerrain(shape, unit.heading).resolve(grid, unit.position, backProbe)
                val initialResolved = clampSegmentAgainstRearUnits(shape, unit.position, terrainInitial, unit.heading, rearUnitOccupancy)
                if (hypot(initialResolved.x - unit.position.x, initialResolved.y - unit.position.y) < initialProbeLen * 0.75) {
                    return false
                }
                if (!UnitContact.poseFits(shape, target, revAlignHeading, grid)) return false
                val corridorStart = if (UnitContact.poseFits(shape, unit.position, revAlignHeading, grid) &&
                    isPoseOrSegmentClearOfRearUnits(shape, unit.position, unit.heading, unit.position, revAlignHeading, rearUnitOccupancy)
                ) {
                    unit.position
                } else {
                    initialResolved.takeIf {
                        UnitContact.poseFits(shape, it, revAlignHeading, grid) &&
                            isPoseOrSegmentClearOfRearUnits(shape, it, unit.heading, it, revAlignHeading, rearUnitOccupancy)
                    } ?: return false
                }
                val expectedCorridor = hypot(target.x - corridorStart.x, target.y - corridorStart.y)
                val terrainFull = RectangularTerrain(shape, revAlignHeading).resolve(grid, corridorStart, target)
                val fullResolved = clampSegmentAgainstRearUnits(shape, corridorStart, terrainFull, revAlignHeading, rearUnitOccupancy)
                hypot(fullResolved.x - corridorStart.x, fullResolved.y - corridorStart.y) >= expectedCorridor - tolerance
            }
            is MovementCollisionShape.Circle -> {
                val ct = CircularTerrain(shape.radius, maxOf(shape.radius, boundR))
                val terrainFull = ct.resolve(grid, unit.position, target)
                val fullResolved = clampSegmentAgainstRearUnits(shape, unit.position, terrainFull, unit.heading, rearUnitOccupancy)
                hypot(fullResolved.x - unit.position.x, fullResolved.y - unit.position.y) >= distToTarget - tolerance
            }
        }
    }

    /**
     * Evaluates and advances the local bounded reactive K-Turn state machine for `canTurnInPlace == false`
     * units whose forward `R_min` turn arc is blocked by authorized terrain or immovable obstacles.
     */
    fun stepReactiveKTurn(
        unit: MutableUnit,
        map: MapDefinition,
        terrain: PlanningTerrain,
        movement: MovementProfile,
        maximumSpeed: Double,
        desiredTarget: Position,
        directReverseEligible: Boolean,
        executionStep: Long,
        rearUnitOccupancy: RearUnitOccupancy? = null,
    ): KTurnSteeringOverride? {
        if (movement.canTurnInPlace || movement.reverseSpeedPercentage <= 0.0 || unit.birthRemaining > 0f) {
            if (unit.nav.kTurnState != null || unit.nav.forwardArcBlockedTicks != 0) {
                unit.nav = unit.nav.copy(kTurnState = null, forwardArcBlockedTicks = 0)
            }
            return null
        }

        val hullLen = maxOf(16.0, UnitLocomotion.hullLength(unit.definition))
        var state = unit.nav.kTurnState
        if (state != null && !state.reversingPhase && !unit.reversing) {
            val forwardFromExit = hypot(unit.position.x - state.phaseStartPos.x, unit.position.y - state.phaseStartPos.y)
            val escapedDistSq = ScreenPlane.distanceSquared(unit.position, state.trapOrigin)
            val resetDist = TRAP_RESET_HULL_MULTIPLIER * hullLen
            if (forwardFromExit >= MIN_FORWARD_ESCAPE_HULL_MULTIPLIER * hullLen &&
                escapedDistSq >= resetDist * resetDist
            ) {
                state = null
                unit.nav = unit.nav.copy(kTurnState = null, forwardArcBlockedTicks = 0)
            }
        }

        val shape = UnitLocomotion.terrainHull(unit, map) ?: return null
        val grid = HullTerrainGrid.authorized(terrain)
        val desiredHeading = ScreenPlane.desired(unit.position, desiredTarget)
        val desiredDiff = ScreenPlane.difference(desiredHeading, unit.heading)
        val rMin = maxOf(hullLen * 0.45, UnitLocomotion.minimumTurnRadius(maximumSpeed, movement.maxTurnSpeed))

        // Active reversing leg of K-Turn
        if (state != null && state.reversingPhase) {
            val backedDist = hypot(unit.position.x - state.phaseStartPos.x, unit.position.y - state.phaseStartPos.y)
            val forwardReady = abs(desiredDiff) <= 32.0 &&
                isForwardArcClear(shape, grid, unit.position, unit.heading, desiredHeading, rMin, hullLen * 0.55)
            val goalReached = backedDist >= state.reverseDistanceGoal &&
                isForwardStepClear(shape, grid, unit.position, unit.heading, maxOf(12.0, hullLen * 0.35))
            val reverseExhausted = state.stalledTicks >= 2 || state.phaseTicks >= 300

            if (forwardReady || goalReached || reverseExhausted) {
                val blockedBeforeMoving = backedDist < 4.0 && state.stalledTicks >= 2
                val staticUnitBehind = blockedBeforeMoving && hasStaticOrHeavyRearBlocker(unit, map, rearUnitOccupancy)
                val canRefundDynamic = blockedBeforeMoving &&
                    !state.terrainBlockedInPhase &&
                    !staticUnitBehind &&
                    state.dynamicRefundsRemaining > 0
                val refundedReversals = if (canRefundDynamic) (state.gearReversalsUsed - 1).coerceAtLeast(0) else state.gearReversalsUsed
                val nextRefunds = if (canRefundDynamic) state.dynamicRefundsRemaining - 1 else state.dynamicRefundsRemaining
                val cooldown = when {
                    staticUnitBehind -> executionStep + 48L
                    canRefundDynamic -> executionStep + 36L
                    else -> executionStep + 16L
                }
                val exited = state.copy(
                    gearReversalsUsed = refundedReversals,
                    reversingPhase = false,
                    phaseStartPos = unit.position,
                    phaseStartHeading = unit.heading,
                    phaseTicks = 0,
                    stalledTicks = 0,
                    cooldownUntilStep = cooldown,
                    terrainBlockedInPhase = false,
                    dynamicRefundsRemaining = nextRefunds,
                )
                unit.nav = unit.nav.copy(kTurnState = exited, forwardArcBlockedTicks = 0)
                return null
            }

            // Compute reverse target that swings the bow toward `heading + turnSign * 68°`:
            // Since BodyMotion mirrors `aim = 2 * pos - target` when reversing, placing `target` at
            // `heading + 180° + turnSign * 68°` places `aim` at `heading + turnSign * 68°`.
            // If narrow walls or close blocking units obstruct rotational swing at the current spot,
            // test whether pure straight astern retreat opens room first.
            val swingAngle = if (canRotateSlightlyAstern(shape, grid, unit.position, unit.heading, state.turnSign, rearUnitOccupancy)) {
                68.0
            } else {
                0.0
            }
            val revTargetAngle = ScreenPlane.normalize(unit.heading + 180.0 + state.turnSign * swingAngle)
            val revOffset = ScreenPlane.displacement(revTargetAngle, maxOf(48.0, hullLen))
            val revSteerTarget = Position(unit.position.x + revOffset.x, unit.position.y + revOffset.y)
            val remBack = (state.reverseDistanceGoal - backedDist).coerceAtLeast(4.0)
            val aDec = maxOf(1e-5, movement.moveDecelerationSpeed) * maximumSpeed
            val revCap = min(
                maximumSpeed * movement.reverseSpeedPercentage,
                maxOf(0.08, sqrt(2.0 * aDec * remBack)),
            )
            return KTurnSteeringOverride(
                activeReversing = true,
                steerTarget = revSteerTarget,
                forcedReverse = true,
                speedCap = revCap,
            )
        }

        // Not currently in K-Turn reverse phase: check whether forward arc is blocked
        if (directReverseEligible) return null
        val usedReversals = state?.gearReversalsUsed ?: 0
        if (usedReversals >= MAX_K_TURN_REVERSALS || executionStep < (state?.cooldownUntilStep ?: 0L)) {
            return null
        }

        val blockedTicks = unit.nav.forwardArcBlockedTicks
        val straightClearDist = measureStepClearance(shape, grid, unit.position, unit.heading, maxOf(18.0, hullLen * 0.60))
        val needsTurn = abs(desiredDiff) > 24.0 ||
            (blockedTicks >= 3 && abs(desiredDiff) > 8.0) ||
            (blockedTicks >= 5 && straightClearDist < 2.5)
        if (!needsTurn) return null

        val forwardArcClear = isForwardArcClear(shape, grid, unit.position, unit.heading, desiredHeading, rMin, maxOf(22.0, hullLen * 0.65))
        val forwardBlocked = straightClearDist < maxOf(16.0, hullLen * 0.45) && (blockedTicks >= 3 || !forwardArcClear)
        if (!forwardBlocked) return null

        val closeRearUnitBlocked = hasStaticOrHeavyRearBlocker(unit, map, rearUnitOccupancy)
        val asternClearDist = if (closeRearUnitBlocked) {
            maxOf(
                measureAsternClearance(shape, grid, unit.position, unit.heading, maxOf(18.0, hullLen * 1.55), rearUnitOccupancy, useHardCore = false),
                scoreReverseArcClearance(shape, grid, unit.position, unit.heading, +1.0, rMin, hullLen, rearUnitOccupancy, includeTurnBonus = false, useHardCore = false),
                scoreReverseArcClearance(shape, grid, unit.position, unit.heading, -1.0, rMin, hullLen, rearUnitOccupancy, includeTurnBonus = false, useHardCore = false),
            )
        } else {
            maxOf(
                measureAsternClearance(shape, grid, unit.position, unit.heading, maxOf(18.0, hullLen * 1.55), rearUnitOccupancy),
                scoreReverseArcClearance(shape, grid, unit.position, unit.heading, +1.0, rMin, hullLen, rearUnitOccupancy) * 0.85,
                scoreReverseArcClearance(shape, grid, unit.position, unit.heading, -1.0, rMin, hullLen, rearUnitOccupancy) * 0.85,
            )
        }
        if (asternClearDist < maxOf(8.0, hullLen * 0.20)) return null

        val chosenSign = chooseBestKTurnSign(shape, grid, unit.position, unit.heading, desiredDiff, rMin, hullLen, rearUnitOccupancy)
        val revGoal = min(asternClearDist * 0.95, K_TURN_REVERSE_HULL_MULTIPLIER * hullLen).coerceAtLeast(maxOf(10.0, hullLen * 0.35))
        val nextState = ReactiveKTurnState(
            trapOrigin = state?.trapOrigin ?: unit.position,
            gearReversalsUsed = usedReversals + 1,
            reversingPhase = true,
            phaseStartPos = unit.position,
            phaseStartHeading = unit.heading,
            reverseDistanceGoal = revGoal,
            turnSign = chosenSign,
            phaseTicks = 0,
            stalledTicks = 0,
            cooldownUntilStep = 0L,
            terrainBlockedInPhase = false,
            dynamicRefundsRemaining = state?.dynamicRefundsRemaining ?: MAX_K_TURN_DYNAMIC_REFUNDS,
        )
        unit.nav = unit.nav.copy(kTurnState = nextState, forwardArcBlockedTicks = 0)
        val swingAngle = if (canRotateSlightlyAstern(shape, grid, unit.position, unit.heading, chosenSign, rearUnitOccupancy)) 68.0 else 0.0
        val revTargetAngle = ScreenPlane.normalize(unit.heading + 180.0 + chosenSign * swingAngle)
        val revOffset = ScreenPlane.displacement(revTargetAngle, maxOf(48.0, hullLen))
        val revSteerTarget = Position(unit.position.x + revOffset.x, unit.position.y + revOffset.y)
        return KTurnSteeringOverride(
            activeReversing = true,
            steerTarget = revSteerTarget,
            forcedReverse = true,
            speedCap = maximumSpeed * movement.reverseSpeedPercentage,
        )
    }

    /** Updates post-integration K-Turn and forward-arc stall counters after Phase 4 collision resolution. */
    fun recordPostStepProgress(
        unit: MutableUnit,
        movement: MovementProfile,
        positionBefore: Position,
        resolvedPosition: Position,
        headingBefore: Double,
        resolvedHeading: Double,
        terrainCorrected: Boolean,
        unitContactLimited: Boolean,
        attemptedForwardMotion: Boolean,
        attemptedReverseMotion: Boolean = false,
        executionStep: Long = 0L,
        staticOrHeavyRearBlocked: Boolean = false,
    ) {
        if (!unit.reversing && (movement.canTurnInPlace || movement.reverseSpeedPercentage <= 0.0)) return
        val mdx = resolvedPosition.x - positionBefore.x
        val mdy = resolvedPosition.y - positionBefore.y
        val movedDist = kotlin.math.sqrt(mdx * mdx + mdy * mdy)
        val turnedDeg = abs(ScreenPlane.difference(resolvedHeading, headingBefore))
        val active = unit.nav.kTurnState
        if (unit.reversing && active == null && !unit.nav.directReverseBlocked) {
            val nextRevStall = if (attemptedReverseMotion && (terrainCorrected || unitContactLimited) && movedDist < 0.03) {
                unit.nav.directReverseStallTicks + 1
            } else if (movedDist >= 0.08) {
                0
            } else {
                unit.nav.directReverseStallTicks
            }
            val latchBlocked = nextRevStall >= 2
            if (nextRevStall != unit.nav.directReverseStallTicks || latchBlocked) {
                unit.mutateNavHot {
                    it.directReverseStallTicks = nextRevStall
                    it.directReverseBlocked = latchBlocked
                }
            }
        }
        if (movement.canTurnInPlace || movement.reverseSpeedPercentage <= 0.0) return
        if (active != null && active.reversingPhase) {
            val latchedTerrainBlocked = active.terrainBlockedInPhase || (attemptedReverseMotion && terrainCorrected)
            if (attemptedReverseMotion && movedDist <= 1e-6 && turnedDeg < 0.02 && (terrainCorrected || unitContactLimited)) {
                // Hard astern contact after integrated velocity actually stepped astern:
                // NEVER refund when blocked by terrain or a stationary/heavy/immovable rear unit
                // (ENG-TEST015-003 Loop 2); only refund when purely a transient moving dynamic unit
                // crossed behind and bounded refund quota remains.
                val canRefundDynamic = unitContactLimited &&
                    !latchedTerrainBlocked &&
                    !staticOrHeavyRearBlocked &&
                    active.dynamicRefundsRemaining > 0
                val nextUsed = if (canRefundDynamic) (active.gearReversalsUsed - 1).coerceAtLeast(0) else active.gearReversalsUsed
                val nextRefunds = if (canRefundDynamic) active.dynamicRefundsRemaining - 1 else active.dynamicRefundsRemaining
                val nextCooldown = when {
                    staticOrHeavyRearBlocked -> executionStep + 48L
                    canRefundDynamic -> executionStep + 36L
                    else -> executionStep + 16L
                }
                unit.nav = unit.nav.copy(
                    kTurnState = active.copy(
                        gearReversalsUsed = nextUsed,
                        reversingPhase = false,
                        phaseStartPos = resolvedPosition,
                        phaseStartHeading = resolvedHeading,
                        phaseTicks = 0,
                        stalledTicks = 0,
                        cooldownUntilStep = nextCooldown,
                        terrainBlockedInPhase = false,
                        dynamicRefundsRemaining = nextRefunds,
                    ),
                    forwardArcBlockedTicks = 0,
                )
                return
            }
            val stalled = if (attemptedReverseMotion && movedDist < 0.02 && turnedDeg < 0.05) {
                active.stalledTicks + 1
            } else if (movedDist >= 0.05) {
                0
            } else {
                active.stalledTicks
            }
            unit.nav = unit.nav.copy(
                kTurnState = active.copy(
                    phaseTicks = active.phaseTicks + 1,
                    stalledTicks = stalled,
                    terrainBlockedInPhase = latchedTerrainBlocked,
                ),
            )
            return
        }

        val nextBlocked = if (attemptedForwardMotion && (terrainCorrected || unitContactLimited) && movedDist < 0.05) {
            (unit.nav.forwardArcBlockedTicks + 1).coerceAtMost(30)
        } else if (movedDist >= 0.20 && !terrainCorrected) {
            0
        } else {
            unit.nav.forwardArcBlockedTicks
        }
        if (nextBlocked != unit.nav.forwardArcBlockedTicks) {
            unit.mutateNavHot { it.forwardArcBlockedTicks = nextBlocked }
        }
    }

    private fun canRotateSlightlyAstern(
        shape: MovementCollisionShape,
        grid: HullTerrainGrid,
        pos: Position,
        heading: Double,
        turnSign: Double,
        occ: RearUnitOccupancy? = null,
    ): Boolean {
        if (shape !is MovementCollisionShape.Rectangle) return true
        val back = ScreenPlane.displacement(ScreenPlane.normalize(heading + 180.0), 4.0)
        val terrainBack = RectangularTerrain(shape, heading).resolve(grid, pos, Position(pos.x + back.x, pos.y + back.y))
        val backPos = clampSegmentAgainstRearUnits(shape, pos, terrainBack, heading, occ)
        val probeHeading = ScreenPlane.normalize(heading + turnSign * 6.0)
        val resolved = RectangularTurn.resolve(grid, shape, backPos, heading, probeHeading)
        if (abs(ScreenPlane.difference(resolved, heading)) < 1.5) return false
        if (!isPoseOrSegmentClearOfRearUnits(shape, backPos, heading, backPos, resolved, occ)) return false
        val deepProbe = ScreenPlane.normalize(heading + turnSign * 22.0)
        val deepResolved = RectangularTurn.resolve(grid, shape, backPos, heading, deepProbe)
        if (abs(ScreenPlane.difference(deepResolved, heading)) < 14.0) return false
        return isPoseOrSegmentClearOfRearUnits(shape, backPos, heading, backPos, deepResolved, occ)
    }

    private fun chooseBestKTurnSign(
        shape: MovementCollisionShape,
        grid: HullTerrainGrid,
        pos: Position,
        heading: Double,
        desiredDiff: Double,
        rMin: Double,
        hullLen: Double,
        occ: RearUnitOccupancy? = null,
    ): Double {
        val preferred = if (abs(desiredDiff) > 1e-3) sign(desiredDiff) else 1.0
        val scorePlus = scoreReverseArcClearance(shape, grid, pos, heading, +1.0, rMin, hullLen, occ) +
            if (preferred > 0.0 && abs(desiredDiff) < 165.0) 18.0 else 0.0
        val scoreMinus = scoreReverseArcClearance(shape, grid, pos, heading, -1.0, rMin, hullLen, occ) +
            if (preferred < 0.0 && abs(desiredDiff) < 165.0) 18.0 else 0.0
        return if (scorePlus >= scoreMinus) +1.0 else -1.0
    }

    private fun scoreReverseArcClearance(
        shape: MovementCollisionShape,
        grid: HullTerrainGrid,
        pos: Position,
        heading: Double,
        turnSign: Double,
        rMin: Double,
        hullLen: Double,
        occ: RearUnitOccupancy? = null,
        includeTurnBonus: Boolean = true,
        useHardCore: Boolean = true,
    ): Double {
        val totalArc = maxOf(24.0, hullLen * 0.95)
        val samples = 4
        val ds = totalArc / samples
        val dThetaDeg = Math.toDegrees(ds / maxOf(16.0, rMin)) * turnSign
        var curPos = pos
        var curHeading = heading
        var cleared = 0.0
        for (i in 1..samples) {
            val stepVec = ScreenPlane.displacement(ScreenPlane.normalize(curHeading + 180.0), ds)
            val candPos = Position(curPos.x + stepVec.x, curPos.y + stepVec.y)
            val terrainMoved = resolveTerrainStep(shape, grid, curPos, candPos, curHeading)
            val movedPos = clampSegmentAgainstRearUnits(shape, curPos, terrainMoved, curHeading, occ, useHardCore)
            val stepMoved = hypot(movedPos.x - curPos.x, movedPos.y - curPos.y)
            if (stepMoved < ds * 0.35) break
            curPos = movedPos
            val candHeading = ScreenPlane.normalize(curHeading + dThetaDeg)
            val terrainHeading = if (shape is MovementCollisionShape.Rectangle) {
                RectangularTurn.resolve(grid, shape, curPos, curHeading, candHeading)
            } else candHeading
            val nextHeading = if (isPoseOrSegmentClearOfRearUnits(shape, curPos, curHeading, curPos, terrainHeading, occ, useHardCore)) {
                terrainHeading
            } else {
                curHeading
            }
            val turned = abs(ScreenPlane.difference(nextHeading, curHeading))
            cleared += if (includeTurnBonus) stepMoved + turned * 0.8 else stepMoved
            curHeading = nextHeading
        }
        return cleared
    }

    private fun isForwardArcClear(
        shape: MovementCollisionShape,
        grid: HullTerrainGrid,
        pos: Position,
        heading: Double,
        desiredHeading: Double,
        rMin: Double,
        probeArcLen: Double,
    ): Boolean {
        val diff = ScreenPlane.difference(desiredHeading, heading)
        val turnSign = if (abs(diff) < 1e-3) 0.0 else sign(diff)
        val samples = 4
        val ds = probeArcLen / samples
        var curPos = pos
        var curHeading = heading
        var remTurn = abs(diff)
        for (i in 1..samples) {
            val maxTurnStep = Math.toDegrees(ds / maxOf(16.0, rMin))
            val appliedTurn = min(remTurn, maxTurnStep) * turnSign
            val candHeading = ScreenPlane.normalize(curHeading + appliedTurn)
            if (shape is MovementCollisionShape.Rectangle) {
                val legalH = RectangularTurn.resolve(grid, shape, curPos, curHeading, candHeading)
                if (abs(ScreenPlane.difference(legalH, candHeading)) > 0.5) return false
                curHeading = legalH
            } else {
                curHeading = candHeading
            }
            remTurn = (remTurn - abs(appliedTurn)).coerceAtLeast(0.0)
            val stepVec = ScreenPlane.displacement(curHeading, ds)
            val candPos = Position(curPos.x + stepVec.x, curPos.y + stepVec.y)
            val movedPos = resolveTerrainStep(shape, grid, curPos, candPos, curHeading)
            if (hypot(movedPos.x - candPos.x, movedPos.y - candPos.y) > 0.25) return false
            curPos = movedPos
        }
        return true
    }

    private fun isForwardStepClear(
        shape: MovementCollisionShape,
        grid: HullTerrainGrid,
        pos: Position,
        heading: Double,
        dist: Double,
    ): Boolean = measureStepClearance(shape, grid, pos, heading, dist) >= dist * 0.9

    private fun measureAsternClearance(
        shape: MovementCollisionShape,
        grid: HullTerrainGrid,
        pos: Position,
        heading: Double,
        maxDist: Double,
        occ: RearUnitOccupancy? = null,
        useHardCore: Boolean = true,
    ): Double {
        val backVec = ScreenPlane.displacement(ScreenPlane.normalize(heading + 180.0), maxDist)
        val cand = Position(pos.x + backVec.x, pos.y + backVec.y)
        val terrainResolved = resolveTerrainStep(shape, grid, pos, cand, heading)
        val resolved = clampSegmentAgainstRearUnits(shape, pos, terrainResolved, heading, occ, useHardCore)
        return hypot(resolved.x - pos.x, resolved.y - pos.y)
    }

    private fun measureStepClearance(
        shape: MovementCollisionShape,
        grid: HullTerrainGrid,
        pos: Position,
        heading: Double,
        maxDist: Double,
    ): Double {
        val fwdVec = ScreenPlane.displacement(heading, maxDist)
        val cand = Position(pos.x + fwdVec.x, pos.y + fwdVec.y)
        val resolved = resolveTerrainStep(shape, grid, pos, cand, heading)
        return hypot(resolved.x - pos.x, resolved.y - pos.y)
    }

    private fun resolveTerrainStep(
        shape: MovementCollisionShape,
        grid: HullTerrainGrid,
        from: Position,
        to: Position,
        heading: Double,
    ): Position = when (shape) {
        is MovementCollisionShape.Rectangle -> RectangularTerrain(shape, heading).resolve(grid, from, to)
        is MovementCollisionShape.Circle -> CircularTerrain(shape.radius, shape.radius).resolve(grid, from, to)
    }
}
