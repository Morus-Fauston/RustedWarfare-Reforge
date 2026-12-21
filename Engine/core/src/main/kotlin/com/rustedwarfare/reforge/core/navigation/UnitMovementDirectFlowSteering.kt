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

internal fun UnitMovementOrchestrator.steerDirectOrFlowUnit(
    host: UnitMovementHost,
    unit: MutableUnit,
    map: MapDefinition,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    motionContract: MotionContract?,
    target: Position,
    maximumSpeed: Double,
    sliding: Boolean,
    delta: Double,
    executionStep: Long,
    routeContinuationSamples: MutableList<RouteContinuationSample>?,
    approachingBuilding: Boolean,
    approachingRangeBand: Boolean,
    approachingBoarding: Boolean,
    rangeGoal: MotionGoalGeometry.RangeBand?,
    pointGoal: MotionGoalGeometry.Point?,
    terminalDecision: TerminalLanding.Decision?,
    convergenceAdvice: CohortCoordinator.ConvergenceAdvice,
    normalCompleted: Boolean,
    terrainSlot: TerrainSlot,
): SteeringIntent {
    val contract = host.movementContract
    unit.requestMovement(host.logicalRouteTarget(unit, target))
    val temporaryBirth = unit.birthRemaining > 0f
    val terrainForAvoid = terrainSlot.get()
    val handoffFlags = evaluateRouteContinuationHandoff(
        host, unit, map, movement, contract, maximumSpeed, temporaryBirth, approachingRangeBand,
        executionStep, routeContinuationSamples, terrainForAvoid,
    )
    if ((handoffFlags and 4) != 0) {
        return SteeringIntent(target, 0.0, 0.0, null, null, false, 0.0, normalCompleted, abortedForContinuation = true)
    }
    val usesPreparedJoin = (handoffFlags and 1) != 0
    val canHandOff = (handoffFlags and 2) != 0
    val routeWaypoint = unit.pathPoints.firstOrNull() ?: target
    val guidanceSample = if (temporaryBirth) {
        null
    } else {
        host.consumePreSampledGuidance(
            unit = unit,
            terrain = terrainForAvoid,
            routeWaypoint = routeWaypoint,
            pathSize = unit.pathPoints.size,
            executionStep = executionStep,
        ) ?: host.navigationGuidance.sampleGuidance(
            host, unit, terrainForAvoid, routeWaypoint, unit.pathPoints.size <= 1, executionStep,
        )
    }
    if (guidanceSample != null && guidanceSample.waypointIndex > 0 && !usesPreparedJoin) {
        var nextNav = unit.nav
        repeat(guidanceSample.waypointIndex) {
            nextNav = nextNav.popFrontWaypoint(clearLocalSegment = true)
        }
        unit.nav = nextNav
        unit.resetLocalProgress()
    }
    val plannedAim = guidanceSample?.aimPosition ?: target
    val steeringTarget = if (host.trafficSeparationEnabled) {
        LocomotionModule.alignNarrowMouthReentryAim(unit, plannedAim)
    } else plannedAim
    val reentryAligned = steeringTarget != plannedAim
    val finalPoint = temporaryBirth || (!reentryAligned && (guidanceSample?.finalApproach ?: (unit.pathPoints.size <= 1)))
    val d2 = ScreenPlane.distanceSquared(unit.position, steeringTarget)
    val preciseSlide = sliding && finalPoint && unit.nearestMoveTarget != null && steeringTarget == target
    val closingAnchor = usesPreparedJoin && !canHandOff &&
        unit.pathPoints.size > 1 && steeringTarget == unit.pathPoints.first()
    val isSharedClusterLanding = unit.landingMember != null &&
        unit.landingMember?.group?.formationSlotsByUnit?.isEmpty() != false
    val zeroStopGate = ((approachingBuilding || approachingRangeBand || approachingBoarding || rangeGoal?.zeroStopOnFinalLeg == true) && finalPoint) ||
        preciseSlide || closingAnchor || isSharedClusterLanding
    val effectiveStopRadius = if (zeroStopGate) 0.0 else contract.targetRadius
    val hardR = maxOf(1.0, unit.definition.movementCollision.boundingRadius)
    val isExactDockingGoal = unit.nearestMoveTarget != null || unit.landingMember?.claimed != null
    val closeExactSnap = terminalDecision?.flankAim == null && (
        (unit.nearestMoveTarget != null && finalPoint && d2 <= (hardR * 2.5).let { r -> r * r }) ||
        (isExactDockingGoal && unit.landingMember?.claimed != null && finalPoint && d2 <= (hardR * 2.2).let { r -> r * r })
    )
    val terminalDockingWeight = maxOf(
        if (finalPoint && isExactDockingGoal) {
            ((3.2 * hardR - sqrt(d2)) / maxOf(1.0, 1.85 * hardR)).coerceIn(0.0, 1.0)
        } else 0.0,
        if (terminalDecision?.inClusterZone == true && terminalDecision.flankAim == null) 0.72 else 0.0,
        if (terminalDecision?.flankAim == null) convergenceAdvice.dockingWeightFloor else 0.0,
    )
    val departingProducer = isUnitDepartingProducerFootprint(host, unit, map, target)
    val saturatedDepartureProbe = host.isFactoryDeparture(unit) && unit.ejectSaturationStreak >= 3
    val useLocomotion2d = host.trafficSeparationEnabled && !temporaryBirth && !departingProducer && !saturatedDepartureProbe &&
        !approachingBoarding && movement.type != MovementType.AIR && !preciseSlide && !closeExactSnap &&
        (motionContract?.enableLocalAvoidance != false)
    val enRouteParallelAim = if (terminalDecision?.flankAim == null && unit.landingMember != null &&
        unit.nearestMoveTarget == null && !approachingBuilding && !approachingRangeBand
    ) {
        host.landingSitesFor(unit.landingMember!!.group, map)?.slenderBerthPlan?.enRouteLaneAim(
            unit, plannedAim, terrainForAvoid,
        )
    } else null
    val guidedTarget = terminalDecision?.flankAim ?: enRouteParallelAim ?: plannedAim
    val avoidanceTarget = if (host.trafficSeparationEnabled && terminalDecision?.flankAim == null && enRouteParallelAim == null) {
        LocomotionModule.alignNarrowMouthReentryAim(unit, guidedTarget)
    } else guidedTarget
    val applyFinalStopCurve = terminalDecision?.flankAim == null && (closingAnchor || (finalPoint &&
        (pointGoal?.brakesAtAnchor != false) &&
        (unit.landingMember == null || unit.landingMember?.claimed != null || terminalDecision?.inClusterZone == true)))
    val distanceOnlyFraction = if (terminalDecision?.flankAim != null) {
        0.85
    } else {
        ReferencePropulsion.targetFraction(
            movement, unit.speed, d2,
            0.0, applyFinalStopCurve, effectiveStopRadius,
        )
    }
    val escortPacing = resolveEscortPacingForDirectFlow(
        host, unit, terrainForAvoid, target, maximumSpeed, motionContract, temporaryBirth, departingProducer, guidanceSample,
    )
    val effectiveBaseSpeed = minOf(
        maximumSpeed * distanceOnlyFraction * convergenceAdvice.speedScale,
        escortPacing.speedCap,
    )
    val locSolve = if (useLocomotion2d) {
        solveDirectFlowLocomotionAvoidance(
            host, unit, terrainForAvoid, movement, avoidanceTarget, effectiveBaseSpeed,
            maximumSpeed, applyFinalStopCurve, delta, terminalDockingWeight,
        )
    } else null
    if (locSolve != null && locSolve.lpSolved) host.recordLpSolve(locSolve.used3dFallback)
    val useFlowAimFallback = guidanceSample?.fromFlowField == true && unit.landingMember?.claimed == null
    val rawEffectiveAim = resolveRawDirectFlowAim(
        unit, d2, locSolve, terminalDecision, enRouteParallelAim, useFlowAimFallback, avoidanceTarget, steeringTarget,
    )
    val useAntiTwitchRearProbe = !movement.canTurnInPlace && movement.type != MovementType.WATER
    val rearUnitOccupancy = if (movement.reverseSpeedPercentage > 0.0 && !temporaryBirth && useAntiTwitchRearProbe) {
        LinearThrottleAndKTurn.RearUnitOccupancy(
            mover = unit,
            spatialIndex = host.spatialIndex,
            isKnown = { other -> host.isVisibleTo(unit.ownerPlayerId, other.position, other.nativeTransportPlacement) },
            canDisplace = { other -> host.canDisplaceInContact(other) },
        )
    } else null
    val kTurnOverride = evaluateKTurnOverrideForUnit(
        unit = unit, map = map, terrainForAvoid = terrainForAvoid, movement = movement,
        maximumSpeed = maximumSpeed, target = target, plannedAim = plannedAim, pointGoal = pointGoal,
        temporaryBirth = temporaryBirth, useAntiTwitchRearProbe = useAntiTwitchRearProbe,
        executionStep = executionStep, rearUnitOccupancy = rearUnitOccupancy,
    )
    val effectiveAim = kTurnOverride?.steerTarget ?: rawEffectiveAim
    val diff = executeBodyTurnForDirectFlow(
        host, unit, map, terrainForAvoid, movement, sliding, delta, executionStep,
        target, plannedAim, effectiveAim, kTurnOverride, rearUnitOccupancy,
    )
    var speedTarget: Double
    var requestedFraction: Double
    val aimForSample: Position = effectiveAim
    val finalForSample: Boolean
    var avoidanceApplied = false
    val fraction: Double
    if (kTurnOverride != null) {
        unit.recordAvoidHeading(null)
        speedTarget = -kTurnOverride.speedCap
        fraction = if (maximumSpeed > 1e-7) abs(speedTarget) / maximumSpeed else 0.0
        requestedFraction = if (maximumSpeed > 1e-7) speedTarget / maximumSpeed else 0.0
        finalForSample = false
    } else if (movement.effectiveLinearThrottle) {
        avoidanceApplied = locSolve != null && locSolve.applied
        speedTarget = computeLinearThrottleSpeedTarget(
            host = host,
            unit = unit,
            movement = movement,
            maximumSpeed = maximumSpeed,
            delta = delta,
            executionStep = executionStep,
            closingAnchor = closingAnchor,
            reentryAligned = reentryAligned,
            temporaryBirth = temporaryBirth,
            approachingBuilding = approachingBuilding,
            approachingBoarding = approachingBoarding,
            steeringTarget = steeringTarget,
            effectiveAim = effectiveAim,
            target = target,
            guidanceSample = guidanceSample,
            rangeGoal = rangeGoal,
            pointGoal = pointGoal,
            terminalDecision = terminalDecision,
            locSolve = locSolve,
            convergenceAdvice = convergenceAdvice,
            escortPacing = escortPacing,
        )
        fraction = if (maximumSpeed > 1e-7) abs(speedTarget) / maximumSpeed else 0.0
        requestedFraction = if (maximumSpeed > 1e-7) speedTarget / maximumSpeed else 0.0
        finalForSample = finalPoint
    } else if (locSolve != null && locSolve.applied) {
        avoidanceApplied = true
        speedTarget = computeAvoidanceThrottleSpeedTarget(
            host = host,
            unit = unit,
            movement = movement,
            maximumSpeed = maximumSpeed,
            d2 = d2,
            delta = delta,
            distanceOnlyFraction = distanceOnlyFraction,
            applyFinalStopCurve = applyFinalStopCurve,
            effectiveStopRadius = effectiveStopRadius,
            finalPoint = finalPoint,
            locSolve = locSolve,
        )
        fraction = if (maximumSpeed > 1e-7) abs(speedTarget) / maximumSpeed else 0.0
        requestedFraction = if (maximumSpeed > 1e-7) speedTarget / maximumSpeed else 0.0
        finalForSample = finalPoint
    } else {
        unit.recordAvoidHeading(null)
        finalForSample = when {
            terminalDecision?.flankAim != null -> false
            useFlowAimFallback -> applyFinalStopCurve
            else -> finalPoint
        }
        fraction = computeFallbackPropulsionFraction(
            host = host,
            unit = unit,
            map = map,
            terrainForAvoid = terrainForAvoid,
            movement = movement,
            sliding = sliding,
            delta = delta,
            diff = diff,
            effectiveAim = effectiveAim,
            fallbackFinal = finalForSample,
            effectiveStopRadius = effectiveStopRadius,
        )
        speedTarget = computeFallbackDirectFlowSpeedTarget(
            host, unit, target, movement, maximumSpeed, fraction, convergenceAdvice, escortPacing,
        )
        requestedFraction = if (maximumSpeed > 1e-7) speedTarget / maximumSpeed else 0.0
    }
    if (preciseSlide && delta > 0.0) {
        val remaining = sqrt(d2)
        val rate = movement.moveAccelerationSpeed * 1.41
        speedTarget = sign(speedTarget) * minOf(abs(speedTarget), remaining / delta, sqrt(rate * remaining))
    }
    if (temporaryBirth) {
        // cn supplies the command aim directly, without normal route-node lookahead.
    } else if (canHandOff && (usesPreparedJoin || (guidanceSample?.waypointIndex ?: 0) == 0)) {
        unit.nav = unit.nav.popFrontWaypoint(clearLocalSegment = true)
        unit.resetLocalProgress()
    } else if (fraction > 0.0) {
        unit.advanceLocalProgress(delta)
    }
    return SteeringIntent(
        target = target,
        speedTarget = speedTarget,
        requestedFraction = requestedFraction,
        maneuverLeg = null,
        aimForSample = aimForSample,
        finalForSample = finalForSample,
        differenceForSample = diff,
        normalCompleted = normalCompleted,
        avoidanceApplied = avoidanceApplied,
        cohortEscortYielding = escortPacing.activelyYielding,
    )
}

private fun isUnitDepartingProducerFootprint(
    host: UnitMovementHost,
    unit: MutableUnit,
    map: MapDefinition,
    target: Position,
): Boolean {
    if (unit.factoryExitPhasing && unit.phasingCenterInBuilding) return true
    val origin = unit.productionOrigin ?: return false
    val producer = host.units[origin.producerId] ?: return false
    val buildingTerrain = host.buildingTerrain ?: return false
    val reach = unit.definition.movementCollision.boundingRadius + producer.definition.radius + maxOf(map.tileWidth, map.tileHeight) * 2.0
    if (ScreenPlane.distanceSquared(unit.position, producer.position) > reach * reach) return false
    if (producer.definition.production?.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_SEA) {
        return BuildingOverlapEscape.departingSeaFactoryCells(
            map, unit, producer, target,
            unit.definition.movementCollision, requireExitOrder = false,
            buildingTerrain = buildingTerrain,
        ).isNotEmpty()
    }
    // Only bypass ORCA while unit's center is still inside the producer's physical footprint
    // (so solid building walls don't zero-clamp ORCA); once center clears the south wall,
    // re-enable ORCA immediately so no-rally fan sheets steer smoothly around doorway peers.
    val bld = producer.definition.building ?: return false
    val anchor = bld.anchor
    val row = if (anchor == null) MapBounds.cell(producer.position.y, map.tileHeight, map.heightTiles)
    else (((producer.position.y.toFloat() - anchor.offsetY) + 1f) * (1f / map.tileHeight.toFloat())).toInt()
    val south = ((row + bld.footprint.bottom).coerceAtMost(map.heightTiles - 1) + 1.0) * map.tileHeight
    if (unit.position.y >= south) return false
    return BuildingOverlapEscape.departingProducerFootprintCells(
        map, unit, producer, target,
        unit.definition.movementCollision, requireExitOrderForSea = false,
        buildingTerrain = buildingTerrain,
    ).isNotEmpty()
}

private fun evaluateKTurnOverrideForUnit(
    unit: MutableUnit,
    map: MapDefinition,
    terrainForAvoid: PlanningTerrain,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    maximumSpeed: Double,
    target: Position,
    plannedAim: Position,
    pointGoal: MotionGoalGeometry.Point?,
    temporaryBirth: Boolean,
    useAntiTwitchRearProbe: Boolean,
    executionStep: Long,
    rearUnitOccupancy: LinearThrottleAndKTurn.RearUnitOccupancy?,
): LinearThrottleAndKTurn.KTurnSteeringOverride? {
    if (movement.canTurnInPlace || movement.reverseSpeedPercentage <= 0.0 || temporaryBirth) return null
    val hullLenForRev = maxOf(12.0, UnitLocomotion.hullLength(unit.definition))
    val goalDiffForRev = abs(ScreenPlane.difference(ScreenPlane.desired(unit.position, target), unit.heading))
    val maxRevDist = (if (unit.reversing) 3.25 else 3.0) * hullLenForRev
    val directReverseSegment = unit.pathPoints.size <= 1 ||
        ScreenPlane.distanceSquared(unit.pathPoints.first(), target) <= 9.0
    val distSqForRev = ScreenPlane.distanceSquared(unit.position, target)
    val minStartRevDistSq = if (unit.reversing) 0.0 else 64.0
    val inDirectRevCooldown = useAntiTwitchRearProbe && executionStep < unit.nav.directReverseGearCooldownUntilStep
    val gearReadyForDirectRev = unit.reversing || !inDirectRevCooldown
    val directRevAngleFloor = when {
        unit.reversing && inDirectRevCooldown -> 55.0
        unit.reversing -> 85.0
        else -> 110.0
    }
    val directReverseCandidate = gearReadyForDirectRev &&
        unit.nav.kTurnState == null &&
        !unit.nav.directReverseBlocked &&
        (pointGoal == null || pointGoal.allowShortReverse) &&
        directReverseSegment &&
        distSqForRev >= minStartRevDistSq &&
        distSqForRev <= maxRevDist * maxRevDist &&
        goalDiffForRev > directRevAngleFloor &&
        LinearThrottleAndKTurn.isRearClearForDirectReverse(unit, map, terrainForAvoid, movement, target, rearUnitOccupancy)
    return LinearThrottleAndKTurn.stepReactiveKTurn(
        unit = unit,
        map = map,
        terrain = terrainForAvoid,
        movement = movement,
        maximumSpeed = maximumSpeed,
        desiredTarget = plannedAim,
        directReverseEligible = directReverseCandidate,
        executionStep = executionStep,
        rearUnitOccupancy = rearUnitOccupancy,
    )
}

private fun UnitMovementOrchestrator.computeLinearThrottleSpeedTarget(
    host: UnitMovementHost,
    unit: MutableUnit,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    maximumSpeed: Double,
    delta: Double,
    executionStep: Long,
    closingAnchor: Boolean,
    reentryAligned: Boolean,
    temporaryBirth: Boolean,
    approachingBuilding: Boolean,
    approachingBoarding: Boolean,
    steeringTarget: Position,
    effectiveAim: Position,
    target: Position,
    guidanceSample: NavigationGuidance.Sample?,
    rangeGoal: MotionGoalGeometry.RangeBand?,
    pointGoal: MotionGoalGeometry.Point?,
    terminalDecision: TerminalLanding.Decision?,
    locSolve: LocomotionModule.SolveResult?,
    convergenceAdvice: CohortCoordinator.ConvergenceAdvice,
    escortPacing: CohortCoordinator.EscortPacingAdvice,
): Double {
    val sRem = if (closingAnchor) {
        hypot(steeringTarget.x - unit.position.x, steeringTarget.y - unit.position.y)
    } else {
        LinearThrottleAndKTurn.computeRemainingArcLength(
            unit = unit,
            movement = movement,
            maximumSpeed = maximumSpeed,
            currentAim = effectiveAim,
            finalTarget = target,
            guidanceSample = guidanceSample,
            rangeGoal = rangeGoal,
            reversing = unit.reversing,
        )
    }
    val linearApplyFinalStop = terminalDecision?.flankAim == null && !temporaryBirth && (
        closingAnchor || (
            !reentryAligned &&
                !approachingBuilding &&
                !approachingBoarding &&
                (rangeGoal?.zeroStopOnFinalLeg != true) &&
                (pointGoal?.brakesAtAnchor != false) &&
                (unit.landingMember == null || unit.landingMember?.claimed != null || terminalDecision?.inClusterZone == true)
            )
        )
    val travelHeading = if (unit.reversing) ScreenPlane.normalize(unit.heading + 180.0) else unit.heading
    val errDeg = ScreenPlane.difference(ScreenPlane.desired(unit.position, effectiveAim), travelHeading)
    val rawLinear = LinearThrottleAndKTurn.computeTargetSpeed(
        movement = movement,
        currentSpeed = unit.speed,
        maximumSpeed = maximumSpeed,
        remainingArcLength = sRem,
        headingErrorDeg = errDeg,
        applyFinalStop = linearApplyFinalStop,
        reversing = unit.reversing,
        delta = delta,
    )
    val avoidedSigned = if (locSolve != null && locSolve.applied) {
        unit.recordAvoidHeading(locSolve.nextAvoidHeadingDeg)
        host.recordSeparationIntervention()
        val avoidCap = minOf(maximumSpeed, locSolve.solvedVelocity.length())
        val minStartFloor = if (!movement.canTurnInPlace &&
            abs(unit.speed) <= 1e-5 &&
            abs(rawLinear) > 1e-5 &&
            executionStep >= unit.nav.startFloorBackoffUntilStep
        ) {
            val floorFactor = when (unit.nav.consecutiveContactRollbacks) {
                0, 1 -> 0.35
                2 -> 0.18
                3 -> 0.08
                else -> 0.0
            }
            if (floorFactor > 0.0) minOf(abs(rawLinear), maximumSpeed * floorFactor) else 0.0
        } else 0.0
        val cappedMag = minOf(abs(rawLinear), maxOf(avoidCap, minStartFloor))
        if (unit.reversing) -cappedMag else cappedMag
    } else {
        unit.recordAvoidHeading(null)
        rawLinear
    }
    val rectYield = if (unit.definition.movementCollision is MovementCollisionShape.Rectangle &&
        unit.landingMember != null
    ) {
        rectangularPeerYieldFactor(host, unit, target)
    } else 1.0
    val scaledSpeed = avoidedSigned * rectYield * convergenceAdvice.speedScale
    return if (escortPacing.active && abs(scaledSpeed) > escortPacing.speedCap) {
        sign(scaledSpeed) * escortPacing.speedCap
    } else scaledSpeed
}

private fun computeAvoidanceThrottleSpeedTarget(
    host: UnitMovementHost,
    unit: MutableUnit,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    maximumSpeed: Double,
    d2: Double,
    delta: Double,
    distanceOnlyFraction: Double,
    applyFinalStopCurve: Boolean,
    effectiveStopRadius: Double,
    finalPoint: Boolean,
    locSolve: LocomotionModule.SolveResult,
): Double {
    unit.recordAvoidHeading(locSolve.nextAvoidHeadingDeg)
    val effectiveHeading = if (unit.reversing) ScreenPlane.normalize(unit.heading + 180.0) else unit.heading
    val postTurnErr = abs(ScreenPlane.difference(locSolve.targetHeadingDeg, effectiveHeading))
    val isSlenderNonInPlace = unit.definition.movementCollision is MovementCollisionShape.Rectangle &&
        !movement.canTurnInPlace
    val cosThrottle = when {
        movement.ignoringBody || postTurnErr <= 12.0 -> 1.0
        postTurnErr >= 95.0 -> 0.0
        else -> {
            val c = kotlin.math.cos(Math.toRadians((postTurnErr - 12.0) * (90.0 / 83.0)))
            if (isSlenderNonInPlace) c * c else maxOf(0.0, c)
        }
    }
    val effectiveThrottle = if ((isSlenderNonInPlace || (finalPoint && movement.maxTurnSpeed < 1.4)) && distanceOnlyFraction > 1e-6) {
        val nativeTurnFrac = ReferencePropulsion.targetFraction(
            movement, unit.speed, d2,
            if (movement.ignoringBody) 0.0 else postTurnErr, applyFinalStopCurve, effectiveStopRadius,
        )
        minOf(cosThrottle, nativeTurnFrac / distanceOnlyFraction)
    } else cosThrottle
    val rawMag = minOf(maximumSpeed, locSolve.solvedVelocity.length()) * effectiveThrottle
    val signedSpeed = if (unit.reversing) -rawMag * movement.reverseSpeedPercentage else rawMag
    host.recordSeparationIntervention()
    if (!applyFinalStopCurve || d2 >= 9.0) return signedSpeed
    return brakingSpeedNearWaypoint(movement, maximumSpeed, delta, finalPoint, signedSpeed)
}

internal fun brakingSpeedNearWaypoint(
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    maximumSpeed: Double,
    delta: Double,
    finalPoint: Boolean,
    signedSpeed: Double,
): Double {
    // Sliding motion brakes the velocity vector with a different integration rule.
    if (finalPoint || movement.slidingMode) return 0.0

    // A prepared turn uses the same braking curve, but still needs motion until
    // the next segment clears the corner. Keep only what integration can brake
    // to zero in one step, including when approaching the turn in reverse.
    val rateToZero = if (signedSpeed < 0.0) movement.moveAccelerationSpeed else movement.moveDecelerationSpeed
    return sign(signedSpeed) * minOf(abs(signedSpeed), rateToZero * maximumSpeed * delta)
}

private fun computeFallbackPropulsionFraction(
    host: UnitMovementHost,
    unit: MutableUnit,
    map: MapDefinition,
    terrainForAvoid: PlanningTerrain,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    sliding: Boolean,
    delta: Double,
    diff: Double,
    effectiveAim: Position,
    fallbackFinal: Boolean,
    effectiveStopRadius: Double,
): Double {
    val fallbackDistSq = ScreenPlane.distanceSquared(unit.position, effectiveAim)
    val propulsionDistSq = minOf(fallbackDistSq, 16900.0)
    val forwardTurnBlocked = !sliding && !movement.ignoringBody && unit.speed > 0.0 && abs(diff) > 20.0 && run {
        val forwardProbeDist = maxOf(unit.speed * delta * 1.5, host.routeRadius(unit) * 0.5)
        val forwardOffset = ScreenPlane.displacement(unit.heading, forwardProbeDist)
        val forwardProbe = Position(unit.position.x + forwardOffset.x, unit.position.y + forwardOffset.y)
        val clearanceRadius = UnitLocomotion.terrainPassabilityRadius(unit, map.tileWidth, map.tileHeight)
        !PlanningSegmentClearance.allows(
            terrainForAvoid,
            UnitLocomotion.queryPosition(unit, map),
            forwardProbe,
            host.routeRadius(unit),
            clearanceRadius,
        )
    }
    return if (forwardTurnBlocked) 0.0 else ReferencePropulsion.targetFraction(
        movement, unit.speed, propulsionDistSq,
        if (movement.ignoringBody) 0.0 else diff, fallbackFinal, effectiveStopRadius,
    )
}

/** Returns bitmask: 1=usesPreparedJoin, 2=canHandOff, 4=abortedForContinuation. */
private fun evaluateRouteContinuationHandoff(
    host: UnitMovementHost,
    unit: MutableUnit,
    map: MapDefinition,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    contract: MovementContract,
    maximumSpeed: Double,
    temporaryBirth: Boolean,
    approachingRangeBand: Boolean,
    executionStep: Long,
    routeContinuationSamples: MutableList<RouteContinuationSample>?,
    terrainForAvoid: PlanningTerrain,
): Int {
    val turnDistance = when {
        !movement.canTurnInPlace -> maxOf(
            contract.pathPointRadius,
            minOf(22.0, UnitLocomotion.minimumTurnRadius(maximumSpeed, movement.maxTurnSpeed) * 0.30),
        )
        unit.routeContinuation?.ready == true && unit.landingMember?.claimed == null &&
            unit.landingMember != null && unit.definition.movementCollision is MovementCollisionShape.Circle ->
            maxOf(contract.pathPointRadius, minOf(map.tileWidth, map.tileHeight) * 2.0)
        else -> contract.pathPointRadius
    }
    val nearHandoff = !temporaryBirth && unit.pathPoints.size > 1 && StrictCapture.inside(
        ScreenPlane.distanceSquared(unit.position, unit.pathPoints.first()), turnDistance,
    )
    val usesPreparedJoin = nearHandoff && host.preparesRouteSuccessor(unit)
    val canHandOff = nearHandoff &&
        host.continuationFits(
            terrainForAvoid, UnitLocomotion.queryPosition(unit, map),
            unit.pathPoints[1], unit.heading,
            if (usesPreparedJoin || approachingRangeBand || !movement.canTurnInPlace ||
                unit.definition.movementCollision is MovementCollisionShape.Rectangle
            ) HullRoute.forUnit(unit, map) else null,
            host.routeRadius(unit), host.routeOccupancy(unit),
        )
    if (canHandOff && usesPreparedJoin) {
        val continuation = host.requestRouteContinuation(unit, executionStep, 0.0, routeContinuationSamples)
        if (!continuation.ready) {
            if (!continuation.waiting) {
                unit.updateNavigation { it.withRouteContinuation(continuation.copy(waiting = true)) }
                host.recordRouteContinuation(routeContinuationSamples, executionStep, unit, continuation, 0.0, RouteContinuationStage.WAITING)
            }
            unit.speed = 0.0
            unit.flightVelocity = Position(0.0, 0.0)
            if (unit.stalledRouteTicks != 0L) unit.mutateNavHot { it.stalledRouteTicks = 0L }
            unit.movementState = MovementState.MOVING
            return 7
        }
        host.recordRouteContinuation(routeContinuationSamples, executionStep, unit, continuation, 0.0, RouteContinuationStage.HANDED_OFF)
    }
    return (if (usesPreparedJoin) 1 else 0) or (if (canHandOff) 2 else 0)
}

private fun UnitMovementOrchestrator.solveDirectFlowLocomotionAvoidance(
    host: UnitMovementHost,
    unit: MutableUnit,
    terrainForAvoid: PlanningTerrain,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    avoidanceTarget: Position,
    effectiveBaseSpeed: Double,
    maximumSpeed: Double,
    applyFinalStopCurve: Boolean,
    delta: Double,
    terminalDockingWeight: Double,
): LocomotionModule.SolveResult {
    val explicitAttackTargetId = unit.attackCommand?.targetUnitId
    val boardingTargetId = resolveDeterministicBoardingTargetId(host, unit)
    val ignoredTargetId = explicitAttackTargetId ?: unit.primaryCombatTargetId ?: boardingTargetId
    val visibleCombatTarget = explicitAttackTargetId?.let { host.units[it] }?.takeIf {
        it.alive && host.isVisibleTo(unit.ownerPlayerId, it.position, it.nativeTransportPlacement)
    }
    val combatArcRadius = if (visibleCombatTarget != null) host.combatWeaponRange(unit) ?: 0.0 else 0.0
    return host.consumePreSolvedAvoidance(
        unit = unit, terrain = terrainForAvoid, movement = movement, desiredTarget = avoidanceTarget,
        baseSpeedTarget = effectiveBaseSpeed, maximumSpeed = maximumSpeed, finalPoint = applyFinalStopCurve,
        delta = delta, terminalDockingWeight = terminalDockingWeight, ignoredContactUnitId = ignoredTargetId,
        engagementArcCenter = visibleCombatTarget?.position, engagementArcRadius = combatArcRadius,
        protectedClusterKey = unit.landingMember?.group,
    ) ?: LocomotionModule.solveGroundLocomotion(
        host = host, unit = unit, terrain = terrainForAvoid, movement = movement, desiredTarget = avoidanceTarget,
        baseSpeedTarget = effectiveBaseSpeed, maximumSpeed = maximumSpeed, finalPoint = applyFinalStopCurve,
        delta = delta, terminalDockingWeight = terminalDockingWeight, ignoredContactUnitId = ignoredTargetId,
        engagementArcCenter = visibleCombatTarget?.position, engagementArcRadius = combatArcRadius,
        protectedClusterKey = unit.landingMember?.group,
    )
}

private fun executeBodyTurnForDirectFlow(
    host: UnitMovementHost,
    unit: MutableUnit,
    map: MapDefinition,
    terrainForAvoid: PlanningTerrain,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    sliding: Boolean,
    delta: Double,
    executionStep: Long,
    target: Position,
    plannedAim: Position,
    effectiveAim: Position,
    kTurnOverride: LinearThrottleAndKTurn.KTurnSteeringOverride?,
    rearUnitOccupancy: LinearThrottleAndKTurn.RearUnitOccupancy?,
): Double {
    val faultHook = host.steeringFaultHook
    val useOrdinaryBodyTurn = movement.type == MovementType.WATER ||
        !movement.canTurnInPlace ||
        (movement.reverseSpeedPercentage > 0.0 && !sliding && !movement.ignoringBody)
    val rearClearCheck: (() -> Boolean)? = if (movement.reverseSpeedPercentage > 0.0) {
        { LinearThrottleAndKTurn.isRearClearForDirectReverse(unit, map, terrainForAvoid, movement, target, rearUnitOccupancy) }
    } else null
    return when {
        unit.mechState != null -> MechMotion.turn(
            unit = unit, target = effectiveAim, delta = delta, faultHook = faultHook,
            forcedReverse = kTurnOverride?.forcedReverse, rearClear = rearClearCheck,
        )
        useOrdinaryBodyTurn -> BodyMotion.turnOrdinary(
            unit = unit, target = effectiveAim, delta = delta, faultHook = faultHook,
            forcedReverse = kTurnOverride?.forcedReverse, rearClear = rearClearCheck,
            executionStep = executionStep, reverseIntentAim = plannedAim,
        )
        else -> AcceleratedSteering.turn(unit, effectiveAim, delta, faultHook)
    }
}

private fun resolveEscortPacingForDirectFlow(
    host: UnitMovementHost,
    unit: MutableUnit,
    terrainForAvoid: PlanningTerrain,
    target: Position,
    maximumSpeed: Double,
    motionContract: MotionContract?,
    temporaryBirth: Boolean,
    departingProducer: Boolean,
    guidanceSample: NavigationGuidance.Sample?,
): CohortCoordinator.EscortPacingAdvice {
    if (motionContract?.traversalMode != TraversalMode.COHORT_ESCORT || temporaryBirth || departingProducer) {
        return CohortCoordinator.EscortPacingAdvice.NONE
    }
    return (if (host.localAvoidancePolicy != null) host.consumePreEvaluatedEscortPacing(unit) else null)
        ?: CohortCoordinator.evaluateEscortPacing(
            host = host,
            unit = unit,
            terrain = terrainForAvoid,
            goal = target,
            maxSpeed = maximumSpeed,
            remainingDistance = guidanceSample?.remainingDistance ?: hypot(target.x - unit.position.x, target.y - unit.position.y),
            isAir = false,
        )
}

private fun resolveRawDirectFlowAim(
    unit: MutableUnit,
    d2: Double,
    locSolve: LocomotionModule.SolveResult?,
    terminalDecision: TerminalLanding.Decision?,
    enRouteParallelAim: Position?,
    useFlowAimFallback: Boolean,
    avoidanceTarget: Position,
    steeringTarget: Position,
): Position = when {
    locSolve != null && locSolve.applied -> {
        val angle = Math.toRadians(locSolve.targetHeadingDeg)
        val distance = maxOf(32.0, sqrt(d2))
        Position(unit.position.x + kotlin.math.sin(angle) * distance, unit.position.y + -kotlin.math.cos(angle) * distance)
    }
    terminalDecision?.flankAim != null -> terminalDecision.flankAim
    enRouteParallelAim != null -> enRouteParallelAim
    useFlowAimFallback -> avoidanceTarget
    else -> steeringTarget
}

private fun UnitMovementOrchestrator.computeFallbackDirectFlowSpeedTarget(
    host: UnitMovementHost,
    unit: MutableUnit,
    target: Position,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    maximumSpeed: Double,
    fraction: Double,
    convergenceAdvice: CohortCoordinator.ConvergenceAdvice,
    escortPacing: CohortCoordinator.EscortPacingAdvice,
): Double {
    val rectYield = if (unit.definition.movementCollision is MovementCollisionShape.Rectangle &&
        unit.landingMember != null
    ) {
        rectangularPeerYieldFactor(host, unit, target)
    } else 1.0
    val rawFraction = (if (unit.reversing) -fraction * movement.reverseSpeedPercentage else fraction) *
        rectYield * convergenceAdvice.speedScale
    val rawFallbackSpeed = maximumSpeed * rawFraction
    return if (escortPacing.active && abs(rawFallbackSpeed) > escortPacing.speedCap) {
        sign(rawFallbackSpeed) * escortPacing.speedCap
    } else rawFallbackSpeed
}

