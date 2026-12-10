package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.StrictCapture

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScreenPlane
import com.rustedwarfare.reforge.core.sim.MapBounds
import com.rustedwarfare.reforge.core.sim.MutableUnit
import com.rustedwarfare.reforge.core.sim.MovementState
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.MoveArrival
import com.rustedwarfare.reforge.core.sim.Event
import com.rustedwarfare.reforge.core.sim.WorldHandle
import com.rustedwarfare.reforge.core.sim.AcceleratedSteering
import com.rustedwarfare.reforge.core.sim.ReferencePropulsion
import com.rustedwarfare.reforge.core.sim.BodyMotion
import com.rustedwarfare.reforge.core.sim.FlightMotion
import com.rustedwarfare.reforge.core.sim.MechMotion
import com.rustedwarfare.reforge.core.sim.PendingUnitAction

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
    val faultHook = host.steeringFaultHook
    unit.requestMovement(host.logicalRouteTarget(unit, target))
    val temporaryBirth = unit.birthRemaining > 0f
    val terrainForAvoid = terrainSlot.get()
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
        val routeSamples = routeContinuationSamples
        val continuation = host.requestRouteContinuation(unit, executionStep, 0.0, routeSamples)
        if (!continuation.ready) {
            if (!continuation.waiting) {
                unit.updateNavigation { it.withRouteContinuation(continuation.copy(waiting = true)) }
                host.recordRouteContinuation(routeSamples, executionStep, unit, continuation, 0.0, RouteContinuationStage.WAITING)
            }
            unit.speed = 0.0
            unit.flightVelocity = Position(0.0, 0.0)
            if (unit.stalledRouteTicks != 0L) unit.mutateNavHot { it.stalledRouteTicks = 0L }
            unit.movementState = MovementState.MOVING
            return SteeringIntent(target, 0.0, 0.0, null, null, false, 0.0, normalCompleted, abortedForContinuation = true)
        }
        host.recordRouteContinuation(routeSamples, executionStep, unit, continuation, 0.0, RouteContinuationStage.HANDED_OFF)
    }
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
    val zeroStopGate = ((approachingBuilding || approachingRangeBand || approachingBoarding || rangeGoal?.zeroStopOnFinalLeg == true) && finalPoint) ||
        preciseSlide || closingAnchor || unit.landingMember != null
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
    val departingProducer = (unit.factoryExitPhasing && unit.phasingCenterInBuilding) || unit.productionOrigin?.let { origin ->
        val producer = host.units[origin.producerId]
        val reach = unit.definition.movementCollision.boundingRadius + (producer?.definition?.radius ?: 0.0) + maxOf(map.tileWidth, map.tileHeight) * 2.0
        if (host.buildingTerrain == null || producer == null ||
            ScreenPlane.distanceSquared(unit.position, producer.position) > reach * reach
        ) {
            false
        } else if (producer.definition.production?.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_SEA) {
            BuildingOverlapEscape.departingSeaFactoryCells(
                map, unit, producer, target,
                unit.definition.movementCollision, requireExitOrder = false,
                buildingTerrain = host.buildingTerrain,
            ).isNotEmpty()
        } else {
            // Only bypass ORCA while unit's center is still inside the producer's physical footprint
            // (so solid building walls don't zero-clamp ORCA); once center clears the south wall,
            // re-enable ORCA immediately so no-rally fan sheets steer smoothly around doorway peers.
            val bld = producer.definition.building
            val centerInsideSouthWall = bld != null && run {
                val anchor = bld.anchor
                val row = if (anchor == null) MapBounds.cell(producer.position.y, map.tileHeight, map.heightTiles)
                else (((producer.position.y.toFloat() - anchor.offsetY) + 1f) * (1f / map.tileHeight.toFloat())).toInt()
                val south = ((row + bld.footprint.bottom).coerceAtMost(map.heightTiles - 1) + 1.0) * map.tileHeight
                unit.position.y < south
            }
            centerInsideSouthWall && BuildingOverlapEscape.departingProducerFootprintCells(
                map, unit, producer, target,
                unit.definition.movementCollision, requireExitOrderForSea = false,
                buildingTerrain = host.buildingTerrain,
            ).isNotEmpty()
        }
    } == true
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
    var escortPacing = CohortCoordinator.EscortPacingAdvice.NONE
    if (motionContract?.traversalMode == TraversalMode.COHORT_ESCORT && !temporaryBirth && !departingProducer) {
        escortPacing = (if (host.localAvoidancePolicy != null) host.consumePreEvaluatedEscortPacing(unit) else null)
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
    val effectiveBaseSpeed = minOf(
        maximumSpeed * distanceOnlyFraction * convergenceAdvice.speedScale,
        escortPacing.speedCap,
    )
    val explicitAttackTargetId = unit.attackCommand?.targetUnitId
    val boardingTargetId = resolveDeterministicBoardingTargetId(host, unit)
    val ignoredTargetId = explicitAttackTargetId ?: unit.primaryCombatTargetId ?: boardingTargetId
    val visibleCombatTarget = explicitAttackTargetId?.let { host.units[it] }?.takeIf {
        it.alive && host.isVisibleTo(unit.ownerPlayerId, it.position, it.nativeTransportPlacement)
    }
    val combatArcRadius = if (visibleCombatTarget != null) host.combatWeaponRange(unit) ?: 0.0 else 0.0
    val locSolve = if (useLocomotion2d) {
        host.consumePreSolvedAvoidance(
            unit = unit,
            terrain = terrainForAvoid,
            movement = movement,
            desiredTarget = avoidanceTarget,
            baseSpeedTarget = effectiveBaseSpeed,
            maximumSpeed = maximumSpeed,
            finalPoint = applyFinalStopCurve,
            delta = delta,
            terminalDockingWeight = terminalDockingWeight,
            ignoredContactUnitId = ignoredTargetId,
            engagementArcCenter = visibleCombatTarget?.position,
            engagementArcRadius = combatArcRadius,
            protectedClusterKey = unit.landingMember?.group,
        ) ?: LocomotionModule.solveGroundLocomotion(
            host = host,
            unit = unit,
            terrain = terrainForAvoid,
            movement = movement,
            desiredTarget = avoidanceTarget,
            baseSpeedTarget = effectiveBaseSpeed,
            maximumSpeed = maximumSpeed,
            finalPoint = applyFinalStopCurve,
            delta = delta,
            terminalDockingWeight = terminalDockingWeight,
            ignoredContactUnitId = ignoredTargetId,
            engagementArcCenter = visibleCombatTarget?.position,
            engagementArcRadius = combatArcRadius,
            protectedClusterKey = unit.landingMember?.group,
        )
    } else null
    if (locSolve != null && locSolve.lpSolved) host.recordLpSolve(locSolve.used3dFallback)
    val useFlowAimFallback = guidanceSample?.fromFlowField == true && unit.landingMember?.claimed == null
    val rawEffectiveAim = if (locSolve != null && locSolve.applied) {
        val probeOffset = ScreenPlane.displacement(locSolve.targetHeadingDeg, maxOf(32.0, sqrt(d2)))
        Position(unit.position.x + probeOffset.x, unit.position.y + probeOffset.y)
    } else if (terminalDecision?.flankAim != null) {
        terminalDecision.flankAim
    } else if (enRouteParallelAim != null) {
        enRouteParallelAim
    } else if (useFlowAimFallback) {
        avoidanceTarget
    } else {
        steeringTarget
    }
    val useAntiTwitchRearProbe = !movement.canTurnInPlace && movement.type != MovementType.WATER
    val rearUnitOccupancy = if (movement.reverseSpeedPercentage > 0.0 && !temporaryBirth && useAntiTwitchRearProbe) {
        LinearThrottleAndKTurn.RearUnitOccupancy(
            mover = unit,
            spatialIndex = host.spatialIndex,
            isKnown = { other -> host.isVisibleTo(unit.ownerPlayerId, other.position, other.nativeTransportPlacement) },
            canDisplace = { other -> host.canDisplaceInContact(other) },
        )
    } else null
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
    val directReverseCandidate = movement.reverseSpeedPercentage > 0.0 &&
        !temporaryBirth &&
        gearReadyForDirectRev &&
        unit.nav.kTurnState == null &&
        !unit.nav.directReverseBlocked &&
        (pointGoal == null || pointGoal.allowShortReverse) &&
        directReverseSegment &&
        distSqForRev >= minStartRevDistSq &&
        distSqForRev <= maxRevDist * maxRevDist &&
        goalDiffForRev > directRevAngleFloor &&
        LinearThrottleAndKTurn.isRearClearForDirectReverse(unit, map, terrainForAvoid, movement, target, rearUnitOccupancy)
    val kTurnOverride = if (!movement.canTurnInPlace && movement.reverseSpeedPercentage > 0.0 && !temporaryBirth) {
        LinearThrottleAndKTurn.stepReactiveKTurn(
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
    } else null
    val effectiveAim = kTurnOverride?.steerTarget ?: rawEffectiveAim
    val useOrdinaryBodyTurn = movement.type == MovementType.WATER ||
        !movement.canTurnInPlace ||
        (movement.reverseSpeedPercentage > 0.0 && !sliding && !movement.ignoringBody)
    val rearClearCheck: (() -> Boolean)? = if (movement.reverseSpeedPercentage > 0.0) {
        { LinearThrottleAndKTurn.isRearClearForDirectReverse(unit, map, terrainForAvoid, movement, target, rearUnitOccupancy) }
    } else null
    val diff = when {
        unit.mechState != null -> MechMotion.turn(
            unit = unit,
            target = effectiveAim,
            delta = delta,
            faultHook = faultHook,
            forcedReverse = kTurnOverride?.forcedReverse,
            rearClear = rearClearCheck,
        )
        useOrdinaryBodyTurn -> BodyMotion.turnOrdinary(
            unit = unit,
            target = effectiveAim,
            delta = delta,
            faultHook = faultHook,
            forcedReverse = kTurnOverride?.forcedReverse,
            rearClear = rearClearCheck,
            executionStep = executionStep,
            reverseIntentAim = plannedAim,
        )
        else -> AcceleratedSteering.turn(unit, effectiveAim, delta, faultHook)
    }
    var speedTarget: Double
    var requestedFraction: Double
    val aimForSample: Position
    val finalForSample: Boolean
    var avoidanceApplied = false
    val fraction: Double
    if (kTurnOverride != null) {
        unit.recordAvoidHeading(null)
        speedTarget = -kTurnOverride.speedCap
        fraction = if (maximumSpeed > 1e-7) abs(speedTarget) / maximumSpeed else 0.0
        requestedFraction = if (maximumSpeed > 1e-7) speedTarget / maximumSpeed else 0.0
        aimForSample = effectiveAim
        finalForSample = false
    } else if (movement.effectiveLinearThrottle) {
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
            avoidanceApplied = true
            unit.recordAvoidHeading(locSolve.nextAvoidHeadingDeg)
            host.recordSeparationIntervention()
            val avoidCap = minOf(maximumSpeed, locSolve.solvedVelocity.length())
            val minStartFloor = if (!movement.canTurnInPlace &&
                abs(unit.speed) <= 1e-5 &&
                abs(rawLinear) > 1e-5 &&
                executionStep >= unit.nav.startFloorBackoffUntilStep
            ) {
                // ENG-TEST015-003 Loop 3: step-damp startup floor once consecutive close unit-contact rollbacks
                // accumulate (preserving full 0.35 open-field & minor-bump fleet responsiveness for rollbacks < 2).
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
        speedTarget = if (escortPacing.active && abs(scaledSpeed) > escortPacing.speedCap) {
            sign(scaledSpeed) * escortPacing.speedCap
        } else scaledSpeed
        fraction = if (maximumSpeed > 1e-7) abs(speedTarget) / maximumSpeed else 0.0
        requestedFraction = if (maximumSpeed > 1e-7) speedTarget / maximumSpeed else 0.0
        aimForSample = effectiveAim
        finalForSample = finalPoint
    } else if (locSolve != null && locSolve.applied) {
        avoidanceApplied = true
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
        speedTarget = if (applyFinalStopCurve && d2 < 9.0) 0.0 else signedSpeed
        fraction = if (maximumSpeed > 1e-7) abs(speedTarget) / maximumSpeed else 0.0
        requestedFraction = if (maximumSpeed > 1e-7) speedTarget / maximumSpeed else 0.0
        aimForSample = effectiveAim
        finalForSample = finalPoint
        host.recordSeparationIntervention()
    } else {
        unit.recordAvoidHeading(null)
        val fallbackFinal = when {
            terminalDecision?.flankAim != null -> false
            useFlowAimFallback -> applyFinalStopCurve
            else -> finalPoint
        }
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
        fraction = if (forwardTurnBlocked) 0.0 else ReferencePropulsion.targetFraction(
            movement, unit.speed, propulsionDistSq,
            if (movement.ignoringBody) 0.0 else diff, fallbackFinal, effectiveStopRadius,
        )
        aimForSample = effectiveAim
        finalForSample = fallbackFinal
        val rectYield = if (unit.definition.movementCollision is MovementCollisionShape.Rectangle &&
            unit.landingMember != null
        ) {
            rectangularPeerYieldFactor(host, unit, target)
        } else 1.0
        requestedFraction = (if (unit.reversing) -fraction * movement.reverseSpeedPercentage else fraction) * rectYield * convergenceAdvice.speedScale
        val rawFallbackSpeed = maximumSpeed * requestedFraction
        speedTarget = if (escortPacing.active && abs(rawFallbackSpeed) > escortPacing.speedCap) {
            sign(rawFallbackSpeed) * escortPacing.speedCap
        } else rawFallbackSpeed
        if (escortPacing.active && maximumSpeed > 1e-7) {
            requestedFraction = speedTarget / maximumSpeed
        }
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

