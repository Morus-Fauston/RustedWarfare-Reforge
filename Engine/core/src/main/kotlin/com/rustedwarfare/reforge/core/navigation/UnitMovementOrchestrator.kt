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

internal object UnitMovementOrchestrator {
    fun advanceUnit(
        host: UnitMovementHost,
        unit: MutableUnit,
        map: MapDefinition,
        delta: Double,
        executionStep: Long,
        movePlanning: MovePlanning,
        pendingFlowStart: Set<String>,
        translations: UnitContact.Translations,
        motionSamples: MutableList<MotionStepSample>?,
        routeContinuationSamples: MutableList<RouteContinuationSample>?,
        passageWaiting: Boolean,
        departureWaiting: Boolean,
    ) {
        if (!host.isUnitReadyForMotion(unit)) return
        val movement = UnitLocomotion.movement(unit)
        val narrowMouthStagingAim = if (host.trafficSeparationEnabled && passageWaiting &&
            unit.passageEntry?.commandId == unit.originMoveId &&
            unit.passageEntry?.entered == false &&
            unit.moveTarget != null &&
            movement.type != MovementType.AIR && movement.type != MovementType.NONE
        ) {
            LocomotionModule.computeNarrowMouthStagingAim(host, unit, host.planningTerrainFor(unit, map))
        } else null
        if (gateMovementLockOrWait(host, unit, movement, delta, executionStep, movePlanning, translations, motionSamples, passageWaiting && narrowMouthStagingAim == null, departureWaiting)) {
            if (unit.nav.cohortEscortYielding) unit.mutateNavHot { it.cohortEscortYielding = false }
            return
        }
        if (tryShortCircuitIdleGroundUnit(host, unit, map, movement, delta, executionStep, movePlanning, pendingFlowStart, motionSamples)) {
            return
        }

        val maximumSpeed = translations.maximumSpeed(unit, movement)
        val air = movement.type == MovementType.AIR
        val sliding = movement.slidingMode
        val positionBefore = unit.position
        val headingBefore = unit.heading
        val speedBefore = unit.speed
        val angularVelocityBefore = unit.angularVelocity
        val commandBefore = unit.moveTarget
        val originBefore = unit.originMoveId
        val progressBefore = unit.localProgressTime
        val correctionBefore = unit.terrainCorrectionTime

        val steering = computeSteeringAndArrival(
            host, unit, map, movement, maximumSpeed, air, sliding, delta, executionStep, movePlanning, pendingFlowStart, routeContinuationSamples, narrowMouthStagingAim,
        )
        if (steering.abortedForContinuation) {
            if (unit.nav.cohortEscortYielding) unit.mutateNavHot { it.cohortEscortYielding = false }
            return
        }

        val heading = resolveHeadingAndTurn(
            host, unit, map, movement, maximumSpeed, delta, headingBefore, steering, translations,
        )

        integrateAndResolveContact(
            host, unit, map, movement, maximumSpeed, air, sliding, delta, executionStep, translations, motionSamples,
            positionBefore, headingBefore, speedBefore, angularVelocityBefore, commandBefore,
            originBefore, progressBefore, correctionBefore, steering, heading,
        )
    }

    /** Phase 1: Returns true if the unit is locked or waiting on bay/publication/passage admission. */
    private fun gateMovementLockOrWait(
        host: UnitMovementHost,
        unit: MutableUnit,
        movement: com.rustedwarfare.reforge.core.content.MovementProfile,
        delta: Double,
        executionStep: Long,
        movePlanning: MovePlanning,
        translations: UnitContact.Translations,
        motionSamples: MutableList<MotionStepSample>?,
        passageWaiting: Boolean,
        departureWaiting: Boolean,
    ): Boolean {
        if (unit.spiderBlink != null || host.isMovementActionLocked(unit) ||
            movement.type == MovementType.NONE
        ) {
            unit.speed = 0.0
            unit.flightVelocity = Position(0.0, 0.0)
            unit.movementState = MovementState.IDLE
            return true
        }
        val nativeDeparture = host.isNativeSeaDeparture(unit)
        val passageTarget = unit.moveTarget
        if (passageTarget != null && unit.followsManeuverRoute && movePlanning.holdsManeuverRoute(unit.unitId)) {
            motionSamples?.add(
                MotionStepSample(
                    host.activeWorld.id, unit.unitId, unit.ownerPlayerId, unit.typeId,
                    executionStep, host.simulationTime, delta, unit.originMoveId, unit.position, unit.heading, unit.speed, unit.angularVelocity,
                    passageTarget, false, false, null, null, null, 0.0, unit.heading, 0.0, unit.position, unit.position,
                    MotionTerrainDisposition.DIRECT, unit.position, unit.heading, 0.0, 0.0,
                    unit.localProgressTime, unit.localProgressTime, unit.terrainCorrectionTime, unit.terrainCorrectionTime, false,
                )
            )
            unit.requestMovement(host.logicalRouteTarget(unit, passageTarget))
            unit.speed = 0.0
            unit.angularVelocity = 0.0
            unit.flightVelocity = Position(0.0, 0.0)
            return true
        }
        if (passageTarget != null && (departureWaiting && nativeDeparture ||
                passageWaiting && unit.passageEntry?.commandId == unit.originMoveId)
        ) {
            unit.requestMovement(host.logicalRouteTarget(unit, passageTarget))
            unit.speed = 0.0
            unit.angularVelocity = 0.0
            unit.flightVelocity = Position(0.0, 0.0)
            unit.resetLocalProgress()
            if (unit.stalledRouteTicks != 0L || unit.nearTargetTime != 0.0) {
                unit.mutateNavHot {
                    it.stalledRouteTicks = 0L
                    it.nearTargetTime = 0.0
                }
            }
            unit.movementState = MovementState.MOVING
            return true
        }
        if (passageTarget != null && unit.factoryExitPhasing && !unit.phasingFriendlyClearance &&
            !unit.phasingCenterInBuilding &&
            host.isFactoryDeparture(unit) && unit.ejectSaturationStreak >= 3
        ) {
            val period = if (unit.ejectSaturationStreak >= 6) 16L else 8L
            if ((executionStep % period) != 0L) {
                unit.requestMovement(host.logicalRouteTarget(unit, passageTarget))
                unit.speed = 0.0
                unit.angularVelocity = 0.0
                unit.flightVelocity = Position(0.0, 0.0)
                unit.movementState = MovementState.MOVING
                return true
            }
        }
        return false
    }

    @Suppress("LongParameterList")
    private fun tryShortCircuitIdleGroundUnit(
        host: UnitMovementHost,
        unit: MutableUnit,
        map: MapDefinition,
        movement: com.rustedwarfare.reforge.core.content.MovementProfile,
        delta: Double,
        executionStep: Long,
        movePlanning: MovePlanning,
        pendingFlowStart: Set<String>,
        motionSamples: MutableList<MotionStepSample>?,
    ): Boolean {
        if (motionSamples != null ||
            unit.moveTarget != null ||
            unit.speed != 0.0 ||
            unit.angularVelocity != 0.0 ||
            unit.flightVelocity.x != 0.0 ||
            unit.flightVelocity.y != 0.0 ||
            movement.type == MovementType.AIR ||
            unit.birthRemaining > 0f ||
            unit.factoryExitPhasing ||
            unit.nativeTransportPlacement ||
            unit.maneuverTurnWaypoint != null
        ) {
            return false
        }
        if (unit.optimisticSteerTarget != null &&
            (movePlanning.pending(unit.unitId) || unit.unitId in pendingFlowStart)
        ) {
            return false
        }
        if (movement.canTurnInPlace && host.terminalDesiredHeading(unit) != null) {
            return false
        }
        val pad = maxOf(unit.definition.movementCollision.boundingRadius, UnitLocomotion.boundaryRadius(unit))
        if (!MapBounds.contains(
                map.widthTiles.toDouble() * map.tileWidth,
                map.heightTiles.toDouble() * map.tileHeight,
                unit.position,
                pad,
            )
        ) {
            return false
        }
        if (unit.nav.cohortEscortYielding) unit.mutateNavHot { it.cohortEscortYielding = false }
        if (unit.mechState?.hadMotionAim == true) unit.mechState = unit.mechState?.copy(hadMotionAim = false)
        if (unit.transportState?.motionGate == true) host.recordMotionGate(unit, false)
        if (delta > 0.0 && unit.terrainClearSteps < 3) {
            val clearSteps = (unit.terrainClearSteps + 1).coerceAtMost(3)
            val cleared = clearSteps >= 3
            unit.mutateNavHot {
                it.terrainClearSteps = clearSteps
                if (cleared) {
                    it.terrainCorrectionTime = 0.0
                    it.terrainOnlyStall = false
                    it.repairBackoffStep = 0L
                    it.repairConsecutiveFailures = 0
                }
            }
        }
        LinearThrottleAndKTurn.recordPostStepProgress(
            unit = unit,
            movement = movement,
            positionBefore = unit.position,
            resolvedPosition = unit.position,
            headingBefore = unit.heading,
            resolvedHeading = unit.heading,
            terrainCorrected = false,
            unitContactLimited = false,
            attemptedForwardMotion = false,
            attemptedReverseMotion = false,
            executionStep = executionStep,
            staticOrHeavyRearBlocked = false,
        )
        unit.movementState = MovementState.IDLE
        return true
    }

    /** Phase 2: Waypoint maintenance, arrival capture, and steering/propulsion target computation. */
    private fun computeSteeringAndArrival(
        host: UnitMovementHost,
        unit: MutableUnit,
        map: MapDefinition,
        movement: com.rustedwarfare.reforge.core.content.MovementProfile,
        maximumSpeed: Double,
        air: Boolean,
        sliding: Boolean,
        delta: Double,
        executionStep: Long,
        movePlanning: MovePlanning,
        pendingFlowStart: Set<String>,
        routeContinuationSamples: MutableList<RouteContinuationSample>?,
        narrowMouthStagingAim: Position?,
    ): SteeringIntent {
        val contract = host.movementContract
        val faultHook = host.steeringFaultHook
        var normalCompleted = false
        var aimForSample: Position? = null
        var finalForSample = false
        var differenceForSample = 0.0
        var requestedFraction = 0.0
        var target = unit.moveTarget
        var speedTarget = 0.0
        // Optimistic same-step turn while initial P0 planning runs (ENG-P016-005):
        // preserves speed and starts rotating toward the fresh right-click immediately on the command step.
        val optimisticTarget = if (target == null &&
            (movePlanning.pending(unit.unitId) || unit.unitId in pendingFlowStart)
        ) {
            unit.optimisticSteerTarget
        } else null
        var maneuverLeg: ManeuverLeg? = null
        var avoidanceApplied = false
        val terrainSlot = terrainSlotPool.get()
        terrainSlot.bind(host, unit, map)
        try {

        val motionContract = unit.motionContract
        val goalGeometry = motionContract?.goal
        val rangeGoal = goalGeometry as? MotionGoalGeometry.RangeBand
        val pointGoal = goalGeometry as? MotionGoalGeometry.Point
        val attackTarget = unit.attackCommand?.targetUnitId?.let { host.units[it] }
        val approachingBuilding = attackTarget?.alive == true && attackTarget.definition.building != null &&
            host.combatWeaponRange(unit)?.let { range ->
                ScreenPlane.distanceSquared(unit.position, attackTarget.position) >= range * range
            } == true
        val approachingRangeBand = rangeGoal != null &&
            ScreenPlane.distanceSquared(unit.position, rangeGoal.anchor) > rangeGoal.range * rangeGoal.range
        val reportsStop = unit.nearestMoveTarget != null || unit.landingMember?.claimed != null
        val followsManeuver = (unit.followsManeuverRoute ||
            unit.landingMember?.claimed != null && unit.pathPoints.size == 1) &&
            motionContract?.allowsManeuverFollow == true && !air && !sliding &&
            movement.canTurnInPlace

        fun maneuverAim(): Position {
            val first = unit.pathPoints.first()
            if (unit.definition.movementCollision !is MovementCollisionShape.Circle || unit.pathPoints.size < 2) return first
            val next = unit.pathPoints[1]
            val dx = next.x - first.x
            val dy = next.y - first.y
            val lengthSquared = dx * dx + dy * dy
            if (lengthSquared == 0.0) return first
            val fraction = (((unit.position.x - first.x) * dx + (unit.position.y - first.y) * dy) / lengthSquared).coerceIn(0.0, 1.0)
            val projection = Position(first.x + fraction * dx, first.y + fraction * dy)
            return if (projection == first || host.continuationFits(
                    terrainSlot.get(),
                    unit.position, projection, unit.heading, HullRoute.forUnit(unit, map),
                    host.routeRadius(unit), host.routeOccupancy(unit, includeMoving = true),
                )
            ) projection else first
        }

        maintainManeuverWaypoints(host, unit, map, contract, followsManeuver, target, executionStep, terrainSlot, ::maneuverAim)

        val approachingBoarding = motionContract?.isBoardingApproach == true
        if (target != null && !air && unit.birthRemaining == 0f && !approachingBuilding && !approachingRangeBand && !approachingBoarding) {
            val fogLogicalGoal = unit.nearestMoveTarget ?: unit.landingMember?.group?.let {
                it.formationSlotsByUnit[unit.unitId] ?: it.click
            }
            if (fogLogicalGoal != null && terrainSlot.get().isClosedKnownIslandToFogPosition(unit.position, fogLogicalGoal)) {
                val completedMoveId = unit.originMoveId
                unit.cancelRoute()
                host.onMotionArrivalCompleted(unit, completedMoveId)
                host.pendingEvents += Event("movement-cancelled", unit.unitId)
                host.pendingEvents += Event("path-unreachable", unit.unitId)
                unit.speed = 0.0
                unit.angularVelocity = 0.0
                unit.flightVelocity = Position(0.0, 0.0)
                unit.movementState = MovementState.IDLE
                return SteeringIntent(null, 0.0, 0.0, null, null, false, 0.0, false)
            }
        }
        val allowsArrivalCapture = !approachingBoarding && (goalGeometry == null || goalGeometry.completesOnCapture || rangeGoal != null)
        if (target != null && allowsArrivalCapture && tryCaptureTargetArrival(
                host = host,
                unit = unit,
                map = map,
                movement = movement,
                motionContract = motionContract,
                pointGoal = pointGoal,
                target = target,
                maximumSpeed = maximumSpeed,
                air = air,
                delta = delta,
                executionStep = executionStep,
                followsManeuver = followsManeuver,
                approachingBuilding = approachingBuilding,
                approachingRangeBand = approachingRangeBand,
            )
        ) {
            target = null
            normalCompleted = true
        }

        // ENG-P016-009B / ENG-P017-007 / ENG-P017-008 / ENG-P017-009:
        // Cohort convergence coordination + unified single terminal landing evaluation.
        // Skip terminal landing flank steering only while a departing hull is still actively phasing out of its producer dock.
        val stillInsideProducerDock = unit.factoryExitPhasing && !unit.phasingFriendlyClearance
        var convergenceAdvice = CohortCoordinator.ConvergenceAdvice.NONE
        val terminalDecision = if (target != null && !air && !stillInsideProducerDock &&
            (motionContract == null || motionContract.isSharedCluster) &&
            unit.birthRemaining == 0f && unit.landingMember != null && !unit.landingMember!!.parked
        ) {
            val eval = evaluateTerminalLandingAndConvergence(
                host, unit, map, movement, target, maximumSpeed, delta, terrainSlot,
            )
            convergenceAdvice = eval.convergenceAdvice
            val td = eval.terminalDecision
            if (td != null) {
                if (td.updatedMember != unit.landingMember) {
                    unit.updateNavigation { it.withLandingMember(td.updatedMember) }
                }
                if (td.settleNow) {
                    return settleSaturationOverflow(host, unit, movePlanning, executionStep)
                }
            }
            td
        } else null

        if (narrowMouthStagingAim != null && target != null) {
            return steerNarrowMouthStaging(
                host, unit, movement, target, narrowMouthStagingAim, maximumSpeed, delta, normalCompleted, terrainSlot,
            )
        }

        if (air) {
            return steerAirUnit(
                host, unit, movement, motionContract, target, maximumSpeed, sliding, delta,
                approachingBoarding, normalCompleted, terrainSlot,
            )
        }

        if (target != null && followsManeuver && unit.pathPoints.isNotEmpty()) {
            return steerManeuverRoute(
                host, unit, map, movement, motionContract, target, maneuverAim(), maximumSpeed, delta,
                executionStep, reportsStop, terminalDecision, convergenceAdvice, normalCompleted, terrainSlot,
            )
        }

        if (target != null && (unit.birthRemaining > 0f || unit.pathPoints.isNotEmpty())) {
            return steerDirectOrFlowUnit(
                host, unit, map, movement, motionContract, target, maximumSpeed, sliding, delta,
                executionStep, routeContinuationSamples, approachingBuilding, approachingRangeBand,
                approachingBoarding, rangeGoal, pointGoal, terminalDecision, convergenceAdvice,
                normalCompleted, terrainSlot,
            )
        }

        if (target == null && optimisticTarget != null) {
            return steerOptimisticTarget(
                host, unit, map, movement, optimisticTarget, maximumSpeed, delta, normalCompleted, terrainSlot,
            )
        }
        if (target == null && optimisticTarget == null && abs(unit.speed) <= 1e-9 && movement.canTurnInPlace) {
            val desiredHeading = host.terminalDesiredHeading(unit)
            if (desiredHeading != null) {
                return FormationChokepointCoordinator.steerStationaryTerminalHeading(
                    host, unit, desiredHeading, delta, normalCompleted,
                )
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
            airSeparationVel = null,
            cohortEscortYielding = false,
        )
        } finally {
            terrainSlot.clear()
        }
    }

    internal fun evaluateTerminalLandingAndConvergence(
        host: UnitMovementHost,
        unit: MutableUnit,
        map: MapDefinition,
        movement: com.rustedwarfare.reforge.core.content.MovementProfile,
        target: Position,
        maximumSpeed: Double,
        delta: Double,
        terrainSlot: TerrainSlot,
    ): TerminalEvaluation {
        val lmCur = unit.landingMember ?: return TerminalEvaluation(null, CohortCoordinator.ConvergenceAdvice.NONE)
        val tHardR = maxOf(1.0, unit.definition.movementCollision.boundingRadius)
        val gdx = target.x - unit.position.x
        val gdy = target.y - unit.position.y
        val gd = hypot(gdx, gdy)
        val maxGroupR = maxOf(tHardR, lmCur.group.maxRadiusByMovement[movement.type] ?: tHardR)
        val baseZoneR = minOf(340.0, maxOf(58.0, sqrt(lmCur.group.members.size.toDouble()) * maxOf(maxOf(tHardR * 2.4, maxGroupR * 2.2), 20.0) + 40.0))
        val landingZoneR = if (lmCur.group.dynamicCluster) maxOf(baseZoneR, minOf(360.0, maxOf(180.0, tHardR * 22.0))) else baseZoneR
        val farEnRoute = lmCur.claimed == null && gd > landingZoneR &&
            !TerminalLanding.hasNearbySettledSameGroupPeer(host, unit, lmCur.group, tHardR)
        if (farEnRoute) {
            if (lmCur.flankSign != 0 || lmCur.lowProgressTicks != 0L || lmCur.bestDistToGoal.isFinite()) {
                unit.updateNavigation {
                    it.withLandingMember(lmCur.copy(flankSign = 0, lowProgressTicks = 0L, bestDistToGoal = Double.POSITIVE_INFINITY))
                }
            }
            return TerminalEvaluation(null, CohortCoordinator.ConvergenceAdvice.NONE)
        }
        val tTerrain = terrainSlot.get()
        val tPool = host.landingSitesFor(lmCur.group, map)
        val tInPocket = tPool?.pocketTopology(tTerrain)?.hasPocket == true
        val tHasLos: Boolean? = if (!tInPocket && gd <= 220.0 && lmCur.claimed == null &&
            lmCur.group.noParkingCorridor == null
        ) {
            val tTerrainShape = UnitLocomotion.terrainHull(unit, map)
            val tTerrainR = UnitLocomotion.terrainPassabilityRadius(unit, map.tileWidth, map.tileHeight)
            val tHullGrid = HullTerrainGrid.authorized(tTerrain)
            PlanningSegmentClearance.allowsHull(
                terrain = tTerrain,
                hullGrid = tHullGrid,
                terrainHull = tTerrainShape,
                from = unit.position,
                to = target,
                heading = unit.heading,
                boundaryRadius = tTerrainR,
                terrainRadius = tTerrainR,
            )
        } else null
        val convergenceAdvice = if (tHasLos == true) {
            CohortCoordinator.evaluateConvergence(
                host = host,
                unit = unit,
                goal = target,
                hardR = tHardR,
                maxSpeed = maximumSpeed,
                hasTerrainLosToGoal = true,
                inConfinedPocket = false,
            )
        } else CohortCoordinator.ConvergenceAdvice.NONE
        val flowDir = if (tHasLos != true) host.navigationGuidance.sampleFlowDirection(host, unit, tTerrain, target) else null
        val dirX = flowDir?.first ?: if (gd > 1e-5) gdx / gd else ScreenPlane.displacement(unit.heading, 1.0).x
        val dirY = flowDir?.second ?: if (gd > 1e-5) gdy / gd else ScreenPlane.displacement(unit.heading, 1.0).y
        val td = TerminalLanding.evaluate(
            host, unit, map, tTerrain, target, dirX, dirY, maximumSpeed, delta, convergenceAdvice,
            precomputedHasTerrainLos = tHasLos,
        )
        return TerminalEvaluation(td, convergenceAdvice)
    }

    private fun resolveHeadingAndTurn(
        host: UnitMovementHost,
        unit: MutableUnit,
        map: MapDefinition,
        movement: com.rustedwarfare.reforge.core.content.MovementProfile,
        maximumSpeed: Double,
        delta: Double,
        headingBefore: Double,
        steering: SteeringIntent,
        translations: UnitContact.Translations,
    ): HeadingResolution {
        val maneuverLeg = steering.maneuverLeg
        val shape = if (unit.birthRemaining > 0f) null else UnitLocomotion.terrainHull(unit, map)
        val hull = shape as? MovementCollisionShape.Rectangle
        val circle = (shape as? MovementCollisionShape.Circle)?.let {
            CircularTerrain(it.radius, maxOf(it.radius, UnitLocomotion.boundaryRadius(unit)))
        }
        val rawCollisionMap = if (unit.birthRemaining > 0f) map else host.buildingTerrain?.collisionMap ?: map
        // Q1-A: Capsule hulls (hull != null) NEVER globally strip buildingTerrain to bare `map` (preventing
        // sideways intrusion across zero-gap factory seams); circular hulls preserve C6 center-escape parity.
        val escapingCircleBuildingCell = hull == null &&
            BuildingOverlapEscape.isCenterEscapingBuildingCell(unit, map, host.buildingTerrain, movement.type)
        val collisionMap = if (escapingCircleBuildingCell) map else rawCollisionMap
        val turnEscapeCells = if (shape != null && unit.birthRemaining == 0f && host.buildingTerrain != null) {
            BuildingOverlapEscape.overlappedBuildingCells(
                map = map,
                buildingTerrain = host.buildingTerrain,
                spatialIndex = host.spatialIndex,
                units = host.units,
                unit = unit,
                shapeOverride = shape,
                headingOverride = headingBefore,
            )
        } else emptySet()
        val hullTerrain = shape?.let {
            val baseGrid = HullTerrainGrid.authoritative(collisionMap, movement.type)
            BuildingOverlapEscape.leavingGrid(collisionMap, map, movement.type, turnEscapeCells, baseGrid) ?: baseGrid
        }
        val requestedHeading = unit.heading
        val nearShoreLeg = maneuverLeg != null && unit.nearestMoveTarget != null && hull != null && movement.type == MovementType.WATER
        val terrainHeading = if (hull != null && requestedHeading != headingBefore) {
            val grid = checkNotNull(hullTerrain)
            RectangularTurn.resolve(grid, hull, unit.position, headingBefore, requestedHeading)
        } else requestedHeading
        val boundedHeading = host.limitAttachmentTurn(unit, map, headingBefore, terrainHeading)
        val rawLegalHeading = if (hull != null && boundedHeading != headingBefore) {
            UnitContact.turn(unit, hull, headingBefore, boundedHeading, host.spatialIndex)
        } else boundedHeading

        // Guardrail 1 (SPEC §4.1.4): Single-step mass-ratio rotational sweep push + fluid/hover-ONLY shore lever escape.
        // LAND (and dry-land OVER_CLIFF / OVER_CLIFF_WATER / AMPHIBIOUS) strictly forbid lateral center translation due to ground tire/track friction!
        val nearShoreFinalDocking = unit.nearestMoveTarget != null && unit.pathPoints.size <= 1
        val allowsFluidLeverEscape = !nearShoreFinalDocking &&
            host.canDisplaceInContact(unit) &&
            UnitLocomotion.isFluidOrHoverMedium(unit, movement)
        val rotCanPush: ((MutableUnit, MutableUnit) -> Boolean)? = if (unit.birthRemaining == 0f) {
            { pusher, blocker ->
                host.canDisplaceInContact(blocker) && !(unit.landingMember != null &&
                    blocker.ownerPlayerId == unit.ownerPlayerId &&
                    blocker.landingMember?.parked == true &&
                    blocker.landingMember?.group === unit.landingMember?.group) &&
                    !host.isLoadingPairAtContact(pusher, blocker)
            }
        } else null
        val rotRes = if (hull != null && hullTerrain != null && rawLegalHeading != requestedHeading) {
            UnitContact.resolveRotationalSweepAndLeverEscape(
                unit = unit,
                hull = hull,
                fromHeading = headingBefore,
                requestedHeading = requestedHeading,
                terrainHeading = terrainHeading,
                boundedHeading = boundedHeading,
                legalHeading = rawLegalHeading,
                allowsFluidLeverEscape = allowsFluidLeverEscape,
                maxLeverStep = maxOf(maximumSpeed * delta * 1.15, 0.75 * delta),
                delta = delta,
                map = host.buildingTerrain?.collisionMap ?: map,
                ground = map,
                hullTerrain = hullTerrain,
                spatialIndex = host.spatialIndex,
                unitsById = host.units,
                translations = translations,
                canPush = rotCanPush,
                limitAttachmentTurn = { from, cand -> host.limitAttachmentTurn(unit, map, from, cand) },
                limitAttachmentPos = { cand -> host.limitAttachmentTranslation(unit, map, cand) },
            )
        } else UnitContact.RotationalResolution(rawLegalHeading, unit.position)

        val legalHeading = rotRes.heading
        val turnProbe = if (nearShoreLeg && unit.terrainCorrectionTime > 0.0 && boundedHeading == requestedHeading) {
            val wanted = ScreenPlane.desired(unit.position, maneuverLeg.target)
            val arc = movement.maxTurnSpeed * delta
            ScreenPlane.normalize(headingBefore + ScreenPlane.difference(wanted, headingBefore).coerceIn(-arc, arc))
        } else boundedHeading
        val forwardTurnEscape = nearShoreLeg && (legalHeading != boundedHeading || turnProbe != boundedHeading) &&
            UnitContact.canAdvanceAgainstTurn(
                unit, hull, headingBefore, turnProbe, host.spatialIndex,
                { host.knowsRouteOccupant(unit, it) }, host::canDisplaceInContact,
            )
        val sailClearOfBank = hull != null && maneuverLeg != null &&
            terrainHeading != requestedHeading && legalHeading == terrainHeading &&
            (nearShoreLeg || (unit.terrainCorrectionTime > 0.0 && abs(steering.differenceForSample) > 25.0))
        var speedTarget = steering.speedTarget
        var requestedFraction = steering.requestedFraction
        var wallPinnedTurnEscape = false
        if (forwardTurnEscape || sailClearOfBank) {
            speedTarget = maximumSpeed
            requestedFraction = if (maximumSpeed > 0.0) 1.0 else 0.0
        } else if (
            hull != null &&
            hullTerrain != null &&
            steering.target != null &&
            maximumSpeed > 1e-6 &&
            abs(speedTarget) <= 1e-4 &&
            terrainHeading != requestedHeading &&
            abs(ScreenPlane.difference(requestedHeading, headingBefore)) > 1e-3 &&
            abs(ScreenPlane.difference(legalHeading, headingBefore)) < 0.25 &&
            ScreenPlane.distanceSquared(unit.position, steering.target) > 4.0
        ) {
            // SPEC §4.1.4: When a stationary capsule's in-place turn (> 55°/95° heading error) is pinned by an
            // adjacent wall/building, drive longitudinally along its current track heading (zero lateral slide)
            // just until hull corner clearance unlocks rotation.
            val probeDist = maxOf(maximumSpeed * delta * 2.0, 2.0)
            val minClearSq = (probeDist * 0.25) * (probeDist * 0.25)
            val probeRect = RectangularTerrain(hull, legalHeading)
            val fwdDisp = ScreenPlane.displacement(legalHeading, probeDist)
            val fwdPos = probeRect.resolve(
                hullTerrain, unit.position, Position(unit.position.x + fwdDisp.x, unit.position.y + fwdDisp.y),
            )
            val fwdClear = ScreenPlane.distanceSquared(unit.position, fwdPos) >= minClearSq
            val revPct = movement.reverseSpeedPercentage.coerceIn(0.0, 1.0)
            val revPos = if (revPct > 0.0) {
                probeRect.resolve(
                    hullTerrain, unit.position, Position(unit.position.x - fwdDisp.x, unit.position.y - fwdDisp.y),
                )
            } else unit.position
            val revClear = revPct > 0.0 && ScreenPlane.distanceSquared(unit.position, revPos) >= minClearSq
            val escapeFrac = when {
                fwdClear && revClear -> {
                    val fwdTurn = abs(
                        ScreenPlane.difference(
                            RectangularTurn.resolve(hullTerrain, hull, fwdPos, legalHeading, requestedHeading),
                            legalHeading,
                        ),
                    )
                    val revTurn = abs(
                        ScreenPlane.difference(
                            RectangularTurn.resolve(hullTerrain, hull, revPos, legalHeading, requestedHeading),
                            legalHeading,
                        ),
                    )
                    if (revTurn > fwdTurn + 0.25) -revPct.coerceAtLeast(0.25) else 0.65
                }
                fwdClear -> 0.65
                revClear -> -revPct.coerceAtLeast(0.25)
                else -> 0.0
            }
            if (escapeFrac != 0.0) {
                speedTarget = maximumSpeed * escapeFrac
                requestedFraction = escapeFrac
                wallPinnedTurnEscape = true
            }
        }
        if (legalHeading != unit.heading) {
            val adjustment = ScreenPlane.difference(legalHeading, requestedHeading)
            unit.heading = legalHeading
            unit.angularVelocity = 0.0
            syncTurretAndMechAdjustment(
                unit = unit,
                adjustmentDeg = adjustment,
                adjustMech = boundedHeading != terrainHeading,
                syncTurret = true,
            )
        }
        return HeadingResolution(
            requestedHeading = requestedHeading,
            terrainHeading = terrainHeading,
            boundedHeading = boundedHeading,
            legalHeading = legalHeading,
            speedTarget = speedTarget,
            requestedFraction = requestedFraction,
            nearShoreLeg = nearShoreLeg,
            forwardTurnEscape = forwardTurnEscape,
            sailClearOfBank = sailClearOfBank || wallPinnedTurnEscape,
            shape = shape,
            hull = hull,
            circle = circle,
            collisionMap = collisionMap,
            hullTerrain = hullTerrain,
            postTurnCenter = rotRes.center,
            rotationalDisplaced = rotRes.displaced,
            leverShifted = rotRes.leverShifted,
        )
    }

    /** Phase 4: Velocity integration, terrain sweep, contact push settlement, spatial-index sync, and sample capture. */
    internal fun syncTurretAndMechAdjustment(
        unit: MutableUnit,
        adjustmentDeg: Double,
        adjustMech: Boolean,
        syncTurret: Boolean,
    ) {
        if (abs(adjustmentDeg) <= 0.0) return
        if (adjustMech) {
            unit.mechState = unit.mechState?.let { state ->
                state.copy(motionAngle = MechMotion.angleDifference(state.motionAngle + adjustmentDeg, 0.0))
            }
        }
        val shouldSyncTurret = syncTurret && (
            unit.definition.combat?.rotateWithBody == true ||
                (unit.amphibiousState != null && unit.primaryCombatTargetId == null)
            )
        if (shouldSyncTurret) {
            for (state in unit.namedWeapons?.values ?: listOfNotNull(unit.combat)) {
                state.turretHeading = ScreenPlane.normalize(state.turretHeading + adjustmentDeg)
            }
        }
    }

    private fun maintainManeuverWaypoints(
        host: UnitMovementHost,
        unit: MutableUnit,
        map: MapDefinition,
        contract: MovementContract,
        followsManeuver: Boolean,
        target: Position?,
        executionStep: Long,
        terrainSlot: TerrainSlot,
        maneuverAim: () -> Position,
    ) {
        if (host.trafficSeparationEnabled && unit.landingMember != null && unit.pathPoints.size >= 2 &&
            unit.definition.movementCollision is MovementCollisionShape.Circle
        ) {
            val first = unit.pathPoints[0]
            val next = unit.pathPoints[1]
            val dx = next.x - first.x
            val dy = next.y - first.y
            val length = hypot(dx, dy)
            val radius = unit.definition.movementCollision.boundingRadius
            if (length > radius) {
                val passed = ((unit.position.x - first.x) * dx + (unit.position.y - first.y) * dy) / length
                val lateral = abs((unit.position.x - first.x) * dy - (unit.position.y - first.y) * dx) / length
                val passedTurn = passed > radius || (followsManeuver && passed > 0.0 && lateral <= radius)
                if (passedTurn && passed + radius < length) {
                    val t = minOf(1.0, (passed + 2 * radius) / length)
                    val join = Position(first.x + t * dx, first.y + t * dy)
                    if (host.continuationFits(
                            terrainSlot.get(), unit.position, join, unit.heading,
                            HullRoute.forUnit(unit, map), host.routeRadius(unit), host.routeOccupancy(unit, includeMoving = true),
                        )
                    ) {
                        unit.nav = unit.nav.replaceFrontWaypoint(join, resetLocalSegment = true)
                        unit.resetLocalProgress(clearAvoidHeading = true)
                    }
                }
            }
        }

        val roundoffWaypoint = if (followsManeuver && unit.pathPoints.size > 1 &&
            unit.definition.movementCollision is MovementCollisionShape.Circle
        ) {
            val point = maneuverAim()
            val roundoff = 128.0 * Math.ulp(maxOf(abs(unit.position.x), abs(unit.position.y), abs(point.x), abs(point.y)))
            val onSegment = ScreenPlane.distanceSquared(unit.position, point) <= roundoff * roundoff
            val first = unit.pathPoints.first()
            val withinTurn = unit.landingMember != null &&
                StrictCapture.inside(ScreenPlane.distanceSquared(unit.position, first), contract.pathPointRadius)
            val canJoin = (point != first || withinTurn) && host.continuationFits(
                terrainSlot.get(),
                unit.position, unit.pathPoints[1], unit.heading, HullRoute.forUnit(unit, map),
                host.routeRadius(unit), host.routeOccupancy(unit, includeMoving = true),
            )
            onSegment || canJoin
        } else false

        if (followsManeuver && target != null && unit.nearestMoveTarget != null && unit.terrainCorrectionTime > 0.0 &&
            executionStep % ROUTE_RETRY_TICKS == 0L &&
            unit.definition.movementCollision is MovementCollisionShape.Rectangle && unit.pathPoints.size > 1
        ) {
            host.scheduleManeuverRepair(unit, target, ManeuverRepair.SHORE_REJOIN)
        }
        if (followsManeuver && unit.pathPoints.size > 1 && (unit.position == unit.pathPoints.first() || roundoffWaypoint)) {
            unit.nav = unit.nav.popFrontWaypoint(clearLocalSegment = false, maneuverTurnWaypoint = unit.position)
        }
    }

    private fun tryCaptureTargetArrival(
        host: UnitMovementHost,
        unit: MutableUnit,
        map: MapDefinition,
        movement: com.rustedwarfare.reforge.core.content.MovementProfile,
        motionContract: MotionContract?,
        pointGoal: MotionGoalGeometry.Point?,
        target: Position,
        maximumSpeed: Double,
        air: Boolean,
        delta: Double,
        executionStep: Long,
        followsManeuver: Boolean,
        approachingBuilding: Boolean,
        approachingRangeBand: Boolean,
    ): Boolean {
        val commandDistanceSquared = ScreenPlane.distanceSquared(unit.position, target)
        if (commandDistanceSquared < 1681.0) {
            unit.mutateNavHot { it.nearTargetTime += delta }
        }
        val isFormationSlotMember = unit.landingMember?.group?.formationSlotsByUnit?.isNotEmpty() == true
        val completionRadius = when {
            !air && unit.landingMember != null && !isFormationSlotMember -> 0.000001
            unit.nearestMoveTarget != null -> 0.000001
            followsManeuver -> 7.0
            unit.nearTargetTime > 340.0 -> 36.0
            unit.nearTargetTime > 240.0 -> 16.0
            else -> 7.0
        }
        val airRallyCaptured = air && host.trafficSeparationEnabled && pointGoal?.allowAirRallyRing == true &&
            unit.birthRemaining == 0f && LocomotionModule.isAirRallyRingArrived(host, unit, target)
        val hasParallelBerth = !air && unit.landingMember != null && unit.nearestMoveTarget == null &&
            host.landingSitesFor(unit.landingMember!!.group, map)?.slenderBerthPlan?.hasMultiMemberBerth(unit.unitId) == true
        val linearBrakingGate = if (movement.effectiveLinearThrottle && !air &&
            completionRadius > 0.5 && unit.nearTargetTime <= 240.0
        ) {
            val decelStep = maxOf(1e-5, movement.moveDecelerationSpeed) * maximumSpeed * maxOf(delta, 1.0)
            val travelDir = ScreenPlane.displacement(
                if (unit.reversing) ScreenPlane.normalize(unit.heading + 180.0) else unit.heading,
                1.0,
            )
            val passedClosestApproach = !movement.canTurnInPlace &&
                ((target.x - unit.position.x) * travelDir.x + (target.y - unit.position.y) * travelDir.y) <= 0.0 &&
                abs(unit.speed) <= maxOf(0.18, decelStep * 4.0)
            StrictCapture.inside(commandDistanceSquared, 0.0225) ||
                abs(unit.speed) <= maxOf(0.045, decelStep * 1.25) ||
                passedClosestApproach
        } else true
        val saturatedFactoryGatherCaptured = !air &&
            !unit.factoryExitPhasing &&
            host.isFactoryDeparture(unit) &&
            motionContract?.gatheringTarget != null &&
            StrictCapture.inside(commandDistanceSquared, 36.0) &&
            (unit.movementState == MovementState.BLOCKED ||
                unit.stalledRouteTicks >= 16L ||
                unit.hardContactLimitedTicks >= 16L) &&
            !hasStationaryRigidCoreOverlap(host, unit)
        val captured = !hasParallelBerth && (saturatedFactoryGatherCaptured || (linearBrakingGate && (air || unit.landingMember == null || isFormationSlotMember || unit.landingMember?.claimed != null ||
            (unit.nearestMoveTarget != null && unit.definition.movementCollision is MovementCollisionShape.Circle)) &&
            (StrictCapture.inside(commandDistanceSquared, completionRadius) || airRallyCaptured)))
        if (!approachingBuilding && !approachingRangeBand &&
            (!unit.routeTranslationClipped || saturatedFactoryGatherCaptured) &&
            (!followsManeuver || unit.pathPoints.size == 1) &&
            captured
        ) {
            val completedMoveId = unit.originMoveId
            val originalTarget = unit.nearestMoveTarget ?: unit.landingMember?.group?.click
            val wasGroup = unit.nearestMoveIsGroup || unit.landingMember != null
            val parked = unit.landingMember?.copy(parked = true)
            val arrival = originalTarget?.let {
                MoveArrival(
                    it, unit.position,
                    MoveArrival.distanceToHull(unit.definition.movementCollision, unit.position, unit.heading, it),
                    executionStep, wasGroup,
                )
            }
            unit.cancelRoute()
            unit.nav = unit.nav.markArrived(parked, arrival)
            if (parked != null) host.spatialIndex.markGroupHasParked(parked.group)
            host.onMotionArrivalCompleted(unit, completedMoveId)
            host.pendingEvents += Event("movement-arrived", unit.unitId)
            unit.speed = 0.0
            unit.angularVelocity = 0.0
            unit.flightVelocity = Position(0.0, 0.0)
            unit.movementState = MovementState.IDLE
            if (arrival != null) {
                host.pendingEvents += Event("movement-nearest-reached", unit.unitId)
            }
            return true
        }
        return false
    }

    private fun hasStationaryRigidCoreOverlap(host: UnitMovementHost, unit: MutableUnit): Boolean {
        val layer = UnitContact.layer(unit) ?: return false
        val scanR = unit.definition.movementCollision.boundingRadius + 48.0
        val forceStrict = host.spatialIndex.forceStrictHardHull
        var hit = false
        host.spatialIndex.forEachInBoundsUnordered(
            SpatialLayer.fromContact(layer),
            unit.position.x - scanR, unit.position.x + scanR,
            unit.position.y - scanR, unit.position.y + scanR,
        ) { other ->
            if (other !== unit && other.alive && !other.reclaimed &&
                other.carriedBy == null && other.attachment == null &&
                other.definition.building == null && other.moveTarget == null &&
                UnitContact.layer(other) == layer
            ) {
                val coreA = unit.definition.pairHardCoreShape(other.definition, forceStrict)
                val coreB = other.definition.pairHardCoreShape(unit.definition, forceStrict)
                if (UnitContact.posesOverlap(coreA, unit.position, unit.heading, coreB, other.position, other.heading)) {
                    hit = true
                    return@forEachInBoundsUnordered true
                }
            }
            false
        }
        return hit
    }
}
