package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.tactics.StrictCapture

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.MovementState
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.MoveArrival
import com.rustedwarfare.reforge.core.sim.Event
import com.rustedwarfare.reforge.core.sim.WorldHandle
import com.rustedwarfare.reforge.core.sim.tactics.AcceleratedSteering
import com.rustedwarfare.reforge.core.sim.tactics.ReferencePropulsion
import com.rustedwarfare.reforge.core.sim.units.BodyMotion
import com.rustedwarfare.reforge.core.sim.units.FlightMotion
import com.rustedwarfare.reforge.core.sim.units.MechMotion
import com.rustedwarfare.reforge.core.sim.economy.PendingUnitAction

import com.rustedwarfare.reforge.core.content.AttackMovementProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * Narrow-seam host contract consumed by [UnitMovementOrchestrator].
 *
 * Isolates per-unit locomotion orchestration from the simulation host's combat, production,
 * construction, and knowledge-publication machinery while keeping deterministic step-state
 * ownership inside the simulation host.
 */

internal fun UnitMovementOrchestrator.steerNarrowMouthStaging(
    host: UnitMovementHost,
    unit: MutableUnit,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    target: Position,
    narrowMouthStagingAim: Position,
    maximumSpeed: Double,
    delta: Double,
    normalCompleted: Boolean,
    terrainSlot: TerrainSlot,
): SteeringIntent {
    unit.requestMovement(host.logicalRouteTarget(unit, target))
    unit.resetLocalProgress()
    if (unit.stalledRouteTicks != 0L || unit.nearTargetTime != 0.0) {
        unit.mutateNavHot {
            it.stalledRouteTicks = 0L
            it.nearTargetTime = 0.0
        }
    }
    val terrainForStage = terrainSlot.get()
    val stageDist = sqrt(ScreenPlane.distanceSquared(unit.position, narrowMouthStagingAim))
    val stageSpeedCap = minOf(maximumSpeed * 0.72, stageDist / maxOf(delta, 1.0))
    val stageSolve = LocomotionModule.solveGroundLocomotion(
        host = host,
        unit = unit,
        terrain = terrainForStage,
        movement = movement,
        desiredTarget = narrowMouthStagingAim,
        baseSpeedTarget = stageSpeedCap,
        maximumSpeed = maximumSpeed,
        finalPoint = true,
        delta = delta,
        terminalDockingWeight = 0.35,
        ignoredContactUnitId = unit.attackCommand?.targetUnitId ?: unit.primaryCombatTargetId,
    )
    if (stageSolve.lpSolved) host.recordLpSolve(stageSolve.used3dFallback)
    var avoidanceApplied = false
    val effectiveAim = if (stageSolve.applied) {
        avoidanceApplied = true
        unit.recordAvoidHeading(stageSolve.nextAvoidHeadingDeg)
        val probe = ScreenPlane.displacement(stageSolve.targetHeadingDeg, maxOf(24.0, stageDist))
        Position(unit.position.x + probe.x, unit.position.y + probe.y)
    } else narrowMouthStagingAim
    val diff = BodyMotion.turnOrdinary(
        unit, effectiveAim, delta, allowReverse = false, alignHeading = false, faultHook = host.steeringFaultHook,
    )
    val desiredHeading = ScreenPlane.desired(unit.position, effectiveAim)
    val postErr = abs(ScreenPlane.difference(desiredHeading, unit.heading))
    val cosT = when {
        postErr <= 15.0 -> 1.0
        postErr >= 95.0 -> 0.0
        else -> maxOf(0.0, kotlin.math.cos(Math.toRadians((postErr - 15.0) * (90.0 / 80.0))))
    }
    val rawSpd = if (stageSolve.applied) minOf(stageSpeedCap, stageSolve.solvedVelocity.length()) else stageSpeedCap
    val speedTarget = rawSpd * cosT
    val requestedFraction = if (maximumSpeed > 1e-7) speedTarget / maximumSpeed else 0.0
    return SteeringIntent(
        target = target,
        speedTarget = speedTarget,
        requestedFraction = requestedFraction,
        maneuverLeg = null,
        aimForSample = effectiveAim,
        finalForSample = false,
        differenceForSample = diff,
        normalCompleted = normalCompleted,
        avoidanceApplied = avoidanceApplied,
    )
}

internal fun UnitMovementOrchestrator.steerAirUnit(
    host: UnitMovementHost,
    unit: MutableUnit,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    motionContract: MotionContract?,
    target: Position?,
    maximumSpeed: Double,
    sliding: Boolean,
    delta: Double,
    approachingBoarding: Boolean,
    normalCompleted: Boolean,
    terrainSlot: TerrainSlot,
): SteeringIntent {
    val contract = host.movementContract
    val faultHook = host.steeringFaultHook
    val airSepVec = if (host.trafficSeparationEnabled && !approachingBoarding) {
        LocomotionModule.solveAirSoftSeparation(
            host = host,
            unit = unit,
            movement = movement,
            desiredTarget = target,
            maximumSpeed = maximumSpeed,
            delta = delta,
        )
    } else null
    var speedTarget = 0.0
    var requestedFraction = 0.0
    var aimForSample: Position? = null
    var finalForSample = false
    var differenceForSample = 0.0
    var avoidanceApplied = false
    var escortPacing = CohortCoordinator.EscortPacingAdvice.NONE
    if (target != null) {
        unit.requestMovement(host.logicalRouteTarget(unit, target))
        val d2 = ScreenPlane.distanceSquared(unit.position, target)
        val ordinaryBody = unit.definition.attackMovement == AttackMovementProfile.BOMBER ||
            unit.amphibiousState != null ||
            UnitLocomotion.shortReverseDistance(unit.definition) != null
        val difference = if (ordinaryBody)
            BodyMotion.turnOrdinary(unit, target, delta, faultHook = faultHook)
        else AcceleratedSteering.turn(unit, target, delta, faultHook)
        val fraction = ReferencePropulsion.targetFraction(
            movement, unit.speed, d2,
            if (ordinaryBody) difference else 0.0, true, contract.targetRadius,
        )
        requestedFraction = if (ordinaryBody && unit.reversing) -fraction * movement.reverseSpeedPercentage else fraction
        speedTarget = maximumSpeed * requestedFraction
        aimForSample = target
        finalForSample = true
        differenceForSample = difference
        if (airSepVec != null && !ordinaryBody && sliding) {
            val baseDir = ScreenPlane.displacement(ScreenPlane.desired(unit.position, target), abs(speedTarget))
            val blendX = baseDir.x + airSepVec.x * 0.55
            val blendY = baseDir.y + airSepVec.y * 0.55
            val blendMag = hypot(blendX, blendY)
            if (blendMag > 1e-5) {
                val capped = minOf(maximumSpeed, blendMag)
                aimForSample = Position(unit.position.x + blendX / blendMag * maxOf(32.0, sqrt(d2)), unit.position.y + blendY / blendMag * maxOf(32.0, sqrt(d2)))
                speedTarget = capped
                requestedFraction = if (maximumSpeed > 1e-7) capped / maximumSpeed else 0.0
                avoidanceApplied = true
            }
        }
        if (motionContract?.traversalMode == TraversalMode.COHORT_ESCORT && unit.birthRemaining == 0f) {
            escortPacing = CohortCoordinator.evaluateEscortPacing(
                host = host,
                unit = unit,
                terrain = terrainSlot.get(),
                goal = target,
                maxSpeed = maximumSpeed,
                remainingDistance = sqrt(d2),
                isAir = true,
            )
            if (escortPacing.active && abs(speedTarget) > escortPacing.speedCap) {
                speedTarget = sign(speedTarget) * escortPacing.speedCap
                requestedFraction = if (maximumSpeed > 1e-7) speedTarget / maximumSpeed else 0.0
            }
        }
    } else if (airSepVec != null && unit.birthRemaining == 0f) {
        avoidanceApplied = true
    } else if (abs(unit.speed) <= 1e-9 && movement.canTurnInPlace) {
        val desiredHeading = host.terminalDesiredHeading(unit)
        if (desiredHeading != null) {
            val diff = ScreenPlane.difference(desiredHeading, unit.heading)
            if (abs(diff) > 0.5) {
                val offset = ScreenPlane.displacement(desiredHeading, 100.0)
                val virtualAim = Position(unit.position.x + offset.x, unit.position.y + offset.y)
                differenceForSample = AcceleratedSteering.turn(unit, virtualAim, delta, faultHook)
                aimForSample = virtualAim
                finalForSample = true
            } else {
                unit.angularVelocity = 0.0
            }
        }
    }
    return SteeringIntent(
        target = target,
        speedTarget = speedTarget,
        requestedFraction = requestedFraction,
        maneuverLeg = null,
        aimForSample = aimForSample,
        finalForSample = finalForSample,
        differenceForSample = differenceForSample,
        normalCompleted = normalCompleted,
        avoidanceApplied = avoidanceApplied,
        airSeparationVel = airSepVec,
        cohortEscortYielding = escortPacing.activelyYielding,
    )
}

internal fun UnitMovementOrchestrator.steerManeuverRoute(
    host: UnitMovementHost,
    unit: MutableUnit,
    map: MapDefinition,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    motionContract: MotionContract?,
    target: Position,
    rawManeuverTarget: Position,
    maximumSpeed: Double,
    delta: Double,
    executionStep: Long,
    reportsStop: Boolean,
    terminalDecision: TerminalLanding.Decision?,
    convergenceAdvice: CohortCoordinator.ConvergenceAdvice,
    normalCompleted: Boolean,
    terrainSlot: TerrainSlot,
): SteeringIntent {
    val contract = host.movementContract
    val faultHook = host.steeringFaultHook
    unit.requestMovement(host.logicalRouteTarget(unit, target))
    val alignedManeuverTarget = if (host.trafficSeparationEnabled) {
        LocomotionModule.alignNarrowMouthReentryAim(unit, rawManeuverTarget)
    } else rawManeuverTarget
    val reentryAlignedManeuver = alignedManeuverTarget != rawManeuverTarget
    val leg = ManeuverLeg(unit.position, alignedManeuverTarget)
    val finalForSample = !reentryAlignedManeuver && unit.pathPoints.size == 1
    val hardRadius = maxOf(1.0, unit.definition.movementCollision.boundingRadius)
    val distSqToLeg = ScreenPlane.distanceSquared(unit.position, leg.target)
    val isExactManeuverGoal = unit.nearestMoveTarget != null || unit.landingMember?.claimed != null
    val preciseCircleApproach = (unit.landingMember?.claimed != null && !finalForSample) ||
        (finalForSample && isExactManeuverGoal && distSqToLeg <= (hardRadius * 2.2).let { it * it }) ||
        (finalForSample && distSqToLeg <= (hardRadius * 1.4).let { it * it })
    val maneuverDockingWeight = maxOf(
        if (finalForSample && isExactManeuverGoal) {
            ((3.2 * hardRadius - sqrt(distSqToLeg)) / maxOf(1.0, 1.85 * hardRadius)).coerceIn(0.0, 1.0)
        } else 0.0,
        if (terminalDecision?.inClusterZone == true && terminalDecision.flankAim == null) 0.72 else 0.0,
        if (terminalDecision?.flankAim == null) convergenceAdvice.dockingWeightFloor else 0.0,
    )
    val boardingTargetId = resolveDeterministicBoardingTargetId(host, unit)
    val ignoredTargetId = unit.attackCommand?.targetUnitId ?: unit.primaryCombatTargetId ?: boardingTargetId
    val enRouteParallelAim = if (terminalDecision?.flankAim == null && unit.landingMember != null &&
        unit.nearestMoveTarget == null && unit.pathPoints.size <= 1
    ) {
        host.landingSitesFor(unit.landingMember!!.group, map)?.slenderBerthPlan?.enRouteLaneAim(
            unit, alignedManeuverTarget, terrainSlot.get(),
        )
    } else null
    val maneuverDesired = terminalDecision?.flankAim ?: enRouteParallelAim ?: leg.target
    var escortPacing = CohortCoordinator.EscortPacingAdvice.NONE
    if (motionContract?.traversalMode == TraversalMode.COHORT_ESCORT && unit.birthRemaining == 0f) {
        escortPacing = CohortCoordinator.evaluateEscortPacing(
            host = host,
            unit = unit,
            terrain = terrainSlot.get(),
            goal = target,
            maxSpeed = maximumSpeed,
            remainingDistance = Double.NaN,
            isAir = false,
        )
    }
    val maneuverBaseSpeed = minOf(
        if (terminalDecision?.flankAim != null || enRouteParallelAim != null) maximumSpeed * 0.85
        else leg.approachSpeed(maximumSpeed, movement.moveDecelerationSpeed * maximumSpeed, finalForSample),
        escortPacing.speedCap,
    ) * convergenceAdvice.speedScale
    val isCircle = unit.definition.movementCollision is MovementCollisionShape.Circle
    val allowCapsuleManeuverAvoid = !isCircle && unit.birthRemaining == 0f && unit.nearestMoveTarget == null && (
        unit.landingMember != null || (unit.pathPoints.size <= 1 && run {
            val cLayer = UnitContact.layer(unit) ?: return@run false
            val qR = hardRadius * 2.5 + 24.0
            var hasActivePeer = false
            host.spatialIndex.forEachInBoundsUnordered(
                SpatialLayer.fromContact(cLayer),
                unit.position.x - qR, unit.position.x + qR,
                unit.position.y - qR, unit.position.y + qR,
            ) { other ->
                if (other !== unit && other.alive && (other.moveTarget != null || abs(other.speed) > 1e-4) &&
                    UnitContact.shareLayer(unit, other)
                ) {
                    hasActivePeer = true
                    return@forEachInBoundsUnordered true
                }
                false
            }
            hasActivePeer
        })
    )
    val maneuverAvoid = if (host.trafficSeparationEnabled &&
        ((isCircle && (!preciseCircleApproach || terminalDecision?.flankAim != null)) || allowCapsuleManeuverAvoid)
    ) LocomotionModule.solveGroundLocomotion(
        host = host,
        unit = unit,
        terrain = terrainSlot.get(),
        movement = movement,
        desiredTarget = maneuverDesired,
        baseSpeedTarget = maneuverBaseSpeed,
        maximumSpeed = maximumSpeed,
        finalPoint = finalForSample && terminalDecision?.flankAim == null && enRouteParallelAim == null,
        delta = delta,
        terminalDockingWeight = maneuverDockingWeight,
        ignoredContactUnitId = ignoredTargetId,
        protectedClusterKey = unit.landingMember?.group,
    ).also { if (it.lpSolved) host.recordLpSolve(it.used3dFallback) }.takeIf { it.applied } else null

    var maneuverLeg: ManeuverLeg? = null
    var aimForSample: Position?
    var differenceForSample: Double
    var speedTarget = 0.0
    var requestedFraction = 0.0
    var avoidanceApplied = false
    if (maneuverAvoid != null) {
        avoidanceApplied = true
        unit.recordAvoidHeading(maneuverAvoid.nextAvoidHeadingDeg)
        val probeDist = maxOf(32.0, sqrt(ScreenPlane.distanceSquared(unit.position, leg.target)))
        val probeOff = ScreenPlane.displacement(maneuverAvoid.targetHeadingDeg, probeDist)
        val effectiveAim = Position(unit.position.x + probeOff.x, unit.position.y + probeOff.y)
        aimForSample = effectiveAim
        differenceForSample = BodyMotion.turnOrdinary(
            unit, effectiveAim, delta, allowReverse = false, alignHeading = false, faultHook = faultHook,
        )
        val postErr = abs(ScreenPlane.difference(maneuverAvoid.targetHeadingDeg, unit.heading))
        val cosThrottle = when {
            postErr <= 12.0 -> 1.0
            postErr >= 95.0 -> 0.0
            else -> {
                val c = maxOf(0.0, kotlin.math.cos(Math.toRadians((postErr - 12.0) * (90.0 / 83.0))))
                if (!isCircle) c * c else c
            }
        }
        val turnGate = if (!isCircle) {
            ReferencePropulsion.targetFraction(movement, unit.speed, distSqToLeg, postErr, false, 0.0)
        } else 1.0
        speedTarget = minOf(maximumSpeed, maneuverAvoid.solvedVelocity.length()) * minOf(cosThrottle, turnGate)
        requestedFraction = if (maximumSpeed > 1e-7) speedTarget / maximumSpeed else 0.0
        host.recordSeparationIntervention()
    } else if (terminalDecision?.flankAim != null || enRouteParallelAim != null) {
        unit.recordAvoidHeading(null)
        val guidedAim = terminalDecision?.flankAim ?: checkNotNull(enRouteParallelAim)
        val guidedLeg = ManeuverLeg(unit.position, guidedAim)
        maneuverLeg = guidedLeg
        aimForSample = guidedAim
        differenceForSample = BodyMotion.turnOrdinary(
            unit, guidedAim, delta, allowReverse = false, alignHeading = false, faultHook = faultHook,
        )
        val postErr = abs(ScreenPlane.difference(ScreenPlane.desired(unit.position, guidedAim), unit.heading))
        val turnGate = ReferencePropulsion.targetFraction(movement, unit.speed, ScreenPlane.distanceSquared(unit.position, guidedAim), postErr, false, 0.0)
        speedTarget = maneuverBaseSpeed * turnGate
        if (maximumSpeed > 0.0) requestedFraction = speedTarget / maximumSpeed
    } else {
        unit.recordAvoidHeading(null)
        maneuverLeg = leg
        val fallbackAim = leg.target
        aimForSample = fallbackAim
        val wasAligned = leg.aligned(unit.heading)
        val allowManeuverReverse = finalForSample && movement.effectiveLinearThrottle &&
            movement.reverseSpeedPercentage > 0.0
        val useRearUnitProbe = allowManeuverReverse && !movement.canTurnInPlace && movement.type != MovementType.WATER
        val maneuverRearOccupancy = if (useRearUnitProbe) {
            LinearThrottleAndKTurn.RearUnitOccupancy(
                mover = unit,
                spatialIndex = host.spatialIndex,
                isKnown = { other -> host.isVisibleTo(unit.ownerPlayerId, other.position, other.nativeTransportPlacement) },
                canDisplace = { other -> host.canDisplaceInContact(other) },
            )
        } else null
        differenceForSample = BodyMotion.turnOrdinary(
            unit, fallbackAim, delta, allowReverse = allowManeuverReverse,
            alignHeading = true, faultHook = faultHook,
            rearClear = if (allowManeuverReverse) {
                { LinearThrottleAndKTurn.isRearClearForDirectReverse(unit, map, terrainSlot.get(), movement, target, maneuverRearOccupancy) }
            } else null,
            executionStep = executionStep,
            reverseIntentAim = fallbackAim,
        )
        if (movement.effectiveLinearThrottle) {
            val sRem = LinearThrottleAndKTurn.computeRemainingArcLength(
                unit, movement, maximumSpeed, leg.target, target, null, null, unit.reversing,
            )
            val travelHeading = if (unit.reversing) ScreenPlane.normalize(unit.heading + 180.0) else unit.heading
            val errDeg = ScreenPlane.difference(ScreenPlane.desired(unit.position, leg.target), travelHeading)
            val rectYield = if (unit.definition.movementCollision is MovementCollisionShape.Rectangle &&
                unit.landingMember != null
            ) rectangularPeerYieldFactor(host, unit, target) else 1.0
            val maneuverPointGoal = motionContract?.goal as? MotionGoalGeometry.Point
            val linearApplyStop = !reentryAlignedManeuver &&
                (maneuverPointGoal?.brakesAtAnchor != false) &&
                (unit.landingMember == null || unit.landingMember?.claimed != null || terminalDecision?.inClusterZone == true)
            val rawTarget = LinearThrottleAndKTurn.computeTargetSpeed(
                movement = movement,
                currentSpeed = unit.speed,
                maximumSpeed = maximumSpeed,
                remainingArcLength = sRem,
                headingErrorDeg = errDeg,
                applyFinalStop = linearApplyStop,
                reversing = unit.reversing,
                delta = delta,
            ) * rectYield * convergenceAdvice.speedScale
            speedTarget = if (abs(rawTarget) > escortPacing.speedCap) sign(rawTarget) * escortPacing.speedCap else rawTarget
            if (maximumSpeed > 0.0) requestedFraction = speedTarget / maximumSpeed
            if (!wasAligned || unit.reversing) maneuverLeg = null
        } else if (unit.definition.movementCollision is MovementCollisionShape.Circle ||
            (unit.definition.hardCoreCollision is MovementCollisionShape.Circle && movement.type != MovementType.WATER)
        ) {
            val distanceSquared = ScreenPlane.distanceSquared(unit.position, leg.target)
            val difference = ScreenPlane.difference(ScreenPlane.desired(unit.position, leg.target), unit.heading)
            val maneuverStopRadius = if (reportsStop) 0.0 else contract.targetRadius
            requestedFraction = ReferencePropulsion.targetFraction(
                movement, unit.speed, distanceSquared,
                difference, finalForSample, maneuverStopRadius,
            )
            speedTarget = minOf(
                leg.approachSpeed(maximumSpeed, movement.moveDecelerationSpeed * maximumSpeed, finalForSample) * requestedFraction * convergenceAdvice.speedScale,
                escortPacing.speedCap,
            )
            if (maximumSpeed > 0.0) requestedFraction = speedTarget / maximumSpeed
        } else if (wasAligned) {
            val rectYield = if (unit.definition.movementCollision is MovementCollisionShape.Rectangle &&
                unit.landingMember != null
            ) {
                rectangularPeerYieldFactor(host, unit, target)
            } else 1.0
            speedTarget = minOf(
                leg.approachSpeed(maximumSpeed, movement.moveDecelerationSpeed * maximumSpeed, finalForSample) * rectYield,
                escortPacing.speedCap,
            )
            if (maximumSpeed > 0.0) requestedFraction = speedTarget / maximumSpeed
        }
    }
    return SteeringIntent(
        target = target,
        speedTarget = speedTarget,
        requestedFraction = requestedFraction,
        maneuverLeg = maneuverLeg,
        aimForSample = aimForSample,
        finalForSample = finalForSample,
        differenceForSample = differenceForSample,
        normalCompleted = normalCompleted,
        avoidanceApplied = avoidanceApplied,
        cohortEscortYielding = escortPacing.activelyYielding,
    )
}


internal fun UnitMovementOrchestrator.steerOptimisticTarget(
    host: UnitMovementHost,
    unit: MutableUnit,
    map: MapDefinition,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    optimisticTarget: Position,
    maximumSpeed: Double,
    delta: Double,
    normalCompleted: Boolean,
    terrainSlot: TerrainSlot,
): SteeringIntent {
    val differenceForSample = AcceleratedSteering.turn(unit, optimisticTarget, delta, host.steeringFaultHook)
    val cosFactor = kotlin.math.cos(Math.toRadians(kotlin.math.abs(differenceForSample).coerceAtMost(90.0)))
    val forwardProbeDist = maxOf(unit.speed * delta * 1.5, host.routeRadius(unit) * 0.5)
    val forwardOffset = ScreenPlane.displacement(unit.heading, forwardProbeDist)
    val forwardProbe = Position(
        unit.position.x + forwardOffset.x,
        unit.position.y + forwardOffset.y,
    )
    val clearanceRadius = UnitLocomotion.terrainPassabilityRadius(unit, map.tileWidth, map.tileHeight)
    val forwardClear = movement.type == MovementType.AIR ||
        PlanningSegmentClearance.allows(
            terrainSlot.get(),
            UnitLocomotion.queryPosition(unit, map),
            forwardProbe,
            host.routeRadius(unit),
            clearanceRadius,
        )
    val speedTarget = if (unit.speed > 0.0 && forwardClear) maxOf(unit.speed * cosFactor, maximumSpeed * 0.25 * cosFactor)
    else 0.0
    val requestedFraction = if (maximumSpeed > 0.0) (speedTarget / maximumSpeed).coerceIn(0.0, 1.0) else 0.0
    return SteeringIntent(
        target = null,
        speedTarget = speedTarget,
        requestedFraction = requestedFraction,
        maneuverLeg = null,
        aimForSample = optimisticTarget,
        finalForSample = false,
        differenceForSample = differenceForSample,
        normalCompleted = normalCompleted,
    )
}

/**
 * Atomically settles a cul-de-sac / shoreline saturation-overflow unit: cancels any pending
 * async route/repair planning job, marks the landing member parked, updates landing occupancy,
 * and emits arrival events cleanly.
 */
internal fun UnitMovementOrchestrator.settleSaturationOverflow(
    host: UnitMovementHost,
    unit: MutableUnit,
    movePlanning: MovePlanning,
    executionStep: Long,
): SteeringIntent {
    movePlanning.cancel(unit.unitId)
    val completedMoveId = unit.originMoveId
    val originalTarget = unit.nearestMoveTarget ?: unit.landingMember?.group?.click
    val parked = unit.landingMember?.copy(parked = true)
    val arrival = originalTarget?.let {
        MoveArrival(
            it, unit.position,
            MoveArrival.distanceToHull(unit.definition.movementCollision, unit.position, unit.heading, it),
            executionStep, true,
        )
    }
    unit.cancelRoute()
    unit.nav = unit.nav.markArrived(parked, arrival)
    if (parked != null) host.spatialIndex.markGroupHasParked(parked.group)
    host.landingOccupancy.update(unit)
    host.onMotionArrivalCompleted(unit, completedMoveId)
    host.pendingEvents += Event("movement-arrived", unit.unitId)
    unit.speed = 0.0
    unit.angularVelocity = 0.0
    unit.flightVelocity = Position(0.0, 0.0)
    unit.movementState = MovementState.IDLE
    if (arrival != null) host.pendingEvents += Event("movement-nearest-reached", unit.unitId)
    return SteeringIntent(null, 0.0, 0.0, null, null, false, 0.0, normalCompleted = true)
}

/**
 * Deterministically resolves the boarding partner ID to ignore during local avoidance
 * when [unit] is executing a boarding approach (`motionContract.isBoardingApproach == true`).
 *
 * Scans ALL candidates in bounds without early-exit (independent of unordered spatial bucket order),
 * selecting the nearest candidate to `unit.moveTarget ?: unit.position` with ties broken by ascending `updateKey`.
 */
internal fun UnitMovementOrchestrator.resolveDeterministicBoardingTargetId(
    host: UnitMovementHost,
    unit: MutableUnit,
): String? {
    if (unit.motionContract?.isBoardingApproach != true) return null
    val bLayer = UnitContact.layer(unit) ?: return null
    val anchor = unit.moveTarget ?: unit.position
    val scanR = unit.definition.hardBoundingRadius + 64.0
    var bestId: String? = null
    var bestKey: String? = null
    var bestDistSq = Double.POSITIVE_INFINITY
    host.spatialIndex.forEachInBoundsUnordered(
        SpatialLayer.fromContact(bLayer),
        anchor.x - scanR, anchor.x + scanR, anchor.y - scanR, anchor.y + scanR,
    ) { other ->
        if (other !== unit && other.alive && host.isLoadingPairAtContact(unit, other)) {
            val dx = other.position.x - anchor.x
            val dy = other.position.y - anchor.y
            val distSq = dx * dx + dy * dy
            val better = bestId == null ||
                distSq < bestDistSq - 1e-9 ||
                (abs(distSq - bestDistSq) <= 1e-9 && other.updateKey < bestKey!!)
            if (better) {
                bestId = other.unitId
                bestKey = other.updateKey
                bestDistSq = distSq
            }
        }
        false
    }
    return bestId
}

/** Phase 3: Hull turn terrain/attachment/contact clamping and escape probing. */
