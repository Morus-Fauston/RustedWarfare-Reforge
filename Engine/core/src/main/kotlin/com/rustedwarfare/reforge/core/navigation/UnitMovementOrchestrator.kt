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
internal interface UnitMovementHost {
    val activeWorld: WorldHandle
    val simulationTime: Double
    val movementContract: MovementContract
    val trafficSeparationEnabled: Boolean
    val units: Map<String, MutableUnit>
    val spatialIndex: WorldSpatialIndex
    val landingOccupancy: LandingOccupancy
    val navigationGuidance: NavigationGuidance
    val buildingTerrain: DynamicBuildingGrid?
    val pendingEvents: MutableList<Event>
    val steeringFaultHook: ((MutableUnit) -> Unit)? get() = null

    fun unitActionHead(unit: MutableUnit): PendingUnitAction?
    fun logicalRouteTarget(unit: MutableUnit, fallback: Position): Position
    fun planningTerrainFor(unit: MutableUnit, map: MapDefinition): PlanningTerrain
    fun routeRadius(unit: MutableUnit): Double
    fun routeOccupancy(unit: MutableUnit, includeMoving: Boolean = false): RouteOccupancy?
    fun continuationFits(
        terrain: PlanningTerrain,
        start: Position,
        target: Position,
        heading: Double,
        hull: HullRoute?,
        radius: Double,
        occupancy: RouteOccupancy? = null,
    ): Boolean
    fun scheduleManeuverRepair(unit: MutableUnit, target: Position, reason: ManeuverRepair)
    fun landingSitesFor(group: GroupMoveRequest, map: MapDefinition): SharedLandingSites?
    fun preparesRouteSuccessor(unit: MutableUnit): Boolean
    fun onMotionArrivalCompleted(unit: MutableUnit, completedMoveId: String?)
    fun requestRouteContinuation(
        unit: MutableUnit,
        step: Long,
        estimate: Double,
        samples: MutableList<RouteContinuationSample>?,
    ): RouteContinuation
    fun recordRouteContinuation(
        samples: MutableList<RouteContinuationSample>?,
        step: Long,
        unit: MutableUnit,
        continuation: RouteContinuation,
        remaining: Double,
        stage: RouteContinuationStage,
    )
    fun knowsRouteOccupant(unit: MutableUnit, other: MutableUnit): Boolean
    fun canDisplaceInContact(unit: MutableUnit): Boolean
    val hasActiveFogVision: Boolean get() = true
    fun isVisibleTo(playerId: String, storedPosition: Position, nativeTransportPlacement: Boolean = false): Boolean
    fun isParkedPeer(mover: MutableUnit, other: MutableUnit): Boolean
    fun blockAtMapBoundary(unit: MutableUnit)
    fun approachSpeed(current: Double, target: Double, maxDelta: Double): Double
    fun isUnitReadyForMotion(unit: MutableUnit): Boolean
    fun isMovementActionLocked(unit: MutableUnit): Boolean
    fun isNativeSeaDeparture(unit: MutableUnit): Boolean
    fun combatWeaponRange(unit: MutableUnit): Double?
    fun recordMotionGate(unit: MutableUnit, active: Boolean)
    fun isLoadingPairAtContact(pusher: MutableUnit, blocker: MutableUnit): Boolean
    fun limitAttachmentTurn(unit: MutableUnit, map: MapDefinition, headingBefore: Double, terrainHeading: Double): Double
    fun limitAttachmentTranslation(unit: MutableUnit, map: MapDefinition, candidate: Position): Position
    fun synchronizeAttachmentChildren(unit: MutableUnit)
    fun recordSeparationIntervention()
}

/**
 * Per-unit movement orchestrator extracted from the simulation loop (ENG-P016-003).
 *
 * Executes the four deterministic movement phases over [UnitNavigationState]:
 * 1. Admission/lock gating (construction readiness, blink/action lock, bay/publication/passage wait)
 * 2. Route follow, waypoint handoff, and atomic arrival transition
 * 3. Heading/steering integration, hull turn terrain/contact clamping, and velocity integration
 * 4. Terrain sweep, unit-contact resolution, spatial-index sync, and motion-sample recording
 */
internal object UnitMovementOrchestrator {
    private class ReusableCanPush : (MutableUnit, MutableUnit) -> Boolean {
        var host: UnitMovementHost? = null
        var mover: MutableUnit? = null
        fun clear() {
            host = null
            mover = null
        }
        override fun invoke(pusher: MutableUnit, blocker: MutableUnit): Boolean {
            val h = checkNotNull(host)
            val m = checkNotNull(mover)
            return h.canDisplaceInContact(blocker) && !(m.landingMember != null &&
                blocker.ownerPlayerId == m.ownerPlayerId &&
                blocker.landingMember?.parked == true &&
                blocker.landingMember?.group === m.landingMember?.group) &&
                !h.isLoadingPairAtContact(pusher, blocker)
        }
    }

    private class ReusableCanBuffer : (MutableUnit) -> Boolean {
        var host: UnitMovementHost? = null
        var ownerId: String = ""
        fun clear() {
            host = null
            ownerId = ""
        }
        override fun invoke(blocker: MutableUnit): Boolean =
            checkNotNull(host).isVisibleTo(ownerId, blocker.position, blocker.nativeTransportPlacement)
    }

    private val reusableCanPushPool = ThreadLocal.withInitial { ReusableCanPush() }
    private val reusableCanBufferPool = ThreadLocal.withInitial { ReusableCanBuffer() }

    /** Zero-allocation lazy `PlanningTerrain` holder scoped to a single `computeSteeringAndArrival` call. */
    private class TerrainSlot {
        var host: UnitMovementHost? = null
        var unit: MutableUnit? = null
        var map: MapDefinition? = null
        var cached: PlanningTerrain? = null
        fun bind(host: UnitMovementHost, unit: MutableUnit, map: MapDefinition) {
            this.host = host
            this.unit = unit
            this.map = map
            this.cached = null
        }
        fun get(): PlanningTerrain =
            cached ?: checkNotNull(host).planningTerrainFor(checkNotNull(unit), checkNotNull(map)).also { cached = it }
        fun clear() {
            host = null
            unit = null
            map = null
            cached = null
        }
    }

    private val terrainSlotPool = ThreadLocal.withInitial { TerrainSlot() }

    private data class SteeringIntent(
        val target: Position?,
        val speedTarget: Double,
        val requestedFraction: Double,
        val maneuverLeg: ManeuverLeg?,
        val aimForSample: Position?,
        val finalForSample: Boolean,
        val differenceForSample: Double,
        val normalCompleted: Boolean,
        val abortedForContinuation: Boolean = false,
        val avoidanceApplied: Boolean = false,
        val airSeparationVel: LocomotionModule.Vec2? = null,
        val cohortEscortYielding: Boolean = false,
    )

    private data class HeadingResolution(
        val requestedHeading: Double,
        val terrainHeading: Double,
        val boundedHeading: Double,
        val legalHeading: Double,
        val speedTarget: Double,
        val requestedFraction: Double,
        val nearShoreLeg: Boolean,
        val forwardTurnEscape: Boolean,
        val sailClearOfBank: Boolean,
        val shape: MovementCollisionShape?,
        val hull: MovementCollisionShape.Rectangle?,
        val circle: CircularTerrain?,
        val collisionMap: MapDefinition,
        val hullTerrain: HullTerrainGrid?,
        val postTurnCenter: Position,
        val rotationalDisplaced: List<UnitContact.Adjustment> = emptyList(),
        val leverShifted: Boolean = false,
    )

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
            if (unit.nav.cohortEscortYielding) unit.updateNavigation { it.withCohortEscortYielding(false) }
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
            if (unit.nav.cohortEscortYielding) unit.updateNavigation { it.withCohortEscortYielding(false) }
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
                unit.nav = unit.nav.copy(stalledRouteTicks = 0L, nearTargetTime = 0.0)
            }
            unit.movementState = MovementState.MOVING
            return true
        }
        return false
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

        // Rejoin a forward point on the existing leg if a push carried the body past its start.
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

        val approachingBoarding = motionContract?.isBoardingApproach == true
        if (target != null && !air && unit.birthRemaining == 0f && !approachingBuilding && !approachingRangeBand && !approachingBoarding) {
            val fogLogicalGoal = unit.nearestMoveTarget ?: unit.landingMember?.group?.click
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
        if (target != null && allowsArrivalCapture) {
            val commandDistanceSquared = ScreenPlane.distanceSquared(unit.position, target)
            if (commandDistanceSquared < 1681.0) {
                unit.updateNavigation { it.withNearTargetTime(it.nearTargetTime + delta) }
            }
            val completionRadius = when {
                !air && unit.landingMember != null -> 0.000001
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
            val captured = !hasParallelBerth && linearBrakingGate && (air || unit.landingMember == null || unit.landingMember?.claimed != null ||
                (unit.nearestMoveTarget != null && unit.definition.movementCollision is MovementCollisionShape.Circle)) &&
                (StrictCapture.inside(commandDistanceSquared, completionRadius) || airRallyCaptured)
            if (!approachingBuilding && !approachingRangeBand && !unit.routeTranslationClipped &&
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
                target = null
                normalCompleted = true
            }
        }

        // ENG-P016-009B / ENG-P017-007 / ENG-P017-008 / ENG-P017-009:
        // Cohort convergence coordination + unified single terminal landing evaluation.
        // Skip terminal landing flank steering only while a departing hull is still actively phasing out of its producer dock.
        val stillInsideProducerDock = unit.factoryExitPhasing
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

    private data class TerminalEvaluation(
        val terminalDecision: TerminalLanding.Decision?,
        val convergenceAdvice: CohortCoordinator.ConvergenceAdvice,
    )

    private fun evaluateTerminalLandingAndConvergence(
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

    private fun steerNarrowMouthStaging(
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
            unit.nav = unit.nav.copy(stalledRouteTicks = 0L, nearTargetTime = 0.0)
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

    private fun steerAirUnit(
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

    private fun steerManeuverRoute(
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
        val ignoredTargetId = unit.attackCommand?.targetUnitId ?: unit.primaryCombatTargetId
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
        ).takeIf { it.applied } else null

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
            } else if (unit.definition.movementCollision is MovementCollisionShape.Circle) {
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

    private fun steerDirectOrFlowUnit(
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
                unit.updateNavigation { it.withStalledRouteTicks(0L) }
                unit.movementState = MovementState.MOVING
                return SteeringIntent(target, 0.0, 0.0, null, null, false, 0.0, normalCompleted, abortedForContinuation = true)
            }
            host.recordRouteContinuation(routeSamples, executionStep, unit, continuation, 0.0, RouteContinuationStage.HANDED_OFF)
        }
        val routeWaypoint = unit.pathPoints.firstOrNull() ?: target
        val guidanceSample = if (temporaryBirth) {
            null
        } else {
            host.navigationGuidance.sampleGuidance(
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
        val departingProducer = (unit.factoryExitPhasing && unit.landingMember == null) || unit.productionOrigin?.let { origin ->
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
        val useLocomotion2d = host.trafficSeparationEnabled && !temporaryBirth && !departingProducer && !approachingBoarding &&
            movement.type != MovementType.AIR && !preciseSlide && !closeExactSnap &&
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
            escortPacing = CohortCoordinator.evaluateEscortPacing(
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
        val ignoredTargetId = explicitAttackTargetId ?: unit.primaryCombatTargetId
        val visibleCombatTarget = explicitAttackTargetId?.let { host.units[it] }?.takeIf {
            it.alive && host.isVisibleTo(unit.ownerPlayerId, it.position, it.nativeTransportPlacement)
        }
        val combatArcRadius = if (visibleCombatTarget != null) host.combatWeaponRange(unit) ?: 0.0 else 0.0
        val locSolve = if (useLocomotion2d) {
            LocomotionModule.solveGroundLocomotion(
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
            val isRect = unit.definition.movementCollision is MovementCollisionShape.Rectangle
            val cosThrottle = when {
                movement.ignoringBody || postTurnErr <= 12.0 -> 1.0
                postTurnErr >= 95.0 -> 0.0
                else -> {
                    val c = kotlin.math.cos(Math.toRadians((postTurnErr - 12.0) * (90.0 / 83.0)))
                    if (isRect) c * c else maxOf(0.0, c)
                }
            }
            val effectiveThrottle = if ((isRect || (finalPoint && movement.maxTurnSpeed < 1.4)) && distanceOnlyFraction > 1e-6) {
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

    private fun steerOptimisticTarget(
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
    private fun settleSaturationOverflow(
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

    /** Phase 3: Hull turn terrain/attachment/contact clamping and escape probing. */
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
        val escapingBuildingCell = BuildingOverlapEscape.isCenterEscapingBuildingCell(
            unit, map, host.buildingTerrain, movement.type,
        )
        val collisionMap = if (escapingBuildingCell) map else rawCollisionMap
        val phasingProducerCellsForTurn = if (shape != null && unit.factoryExitPhasing && unit.birthRemaining == 0f && host.buildingTerrain != null) {
            BuildingOverlapEscape.phasingProducerFootprintCells(
                map = map,
                buildingTerrain = host.buildingTerrain,
                unit = unit,
                producer = unit.productionOrigin?.let { host.units[it.producerId] },
            )
        } else emptySet()
        val hullTerrain = shape?.let {
            val baseGrid = HullTerrainGrid.authoritative(collisionMap, movement.type)
            BuildingOverlapEscape.leavingGrid(collisionMap, map, movement.type, phasingProducerCellsForTurn, baseGrid) ?: baseGrid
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
        if (forwardTurnEscape || sailClearOfBank) {
            speedTarget = maximumSpeed
            requestedFraction = if (maximumSpeed > 0.0) 1.0 else 0.0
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
            sailClearOfBank = sailClearOfBank,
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
    private fun integrateAndResolveContact(
        host: UnitMovementHost,
        unit: MutableUnit,
        map: MapDefinition,
        movement: com.rustedwarfare.reforge.core.content.MovementProfile,
        maximumSpeed: Double,
        air: Boolean,
        sliding: Boolean,
        delta: Double,
        executionStep: Long,
        translations: UnitContact.Translations,
        motionSamples: MutableList<MotionStepSample>?,
        positionBefore: Position,
        headingBefore: Double,
        speedBefore: Double,
        angularVelocityBefore: Double,
        commandBefore: Position?,
        originBefore: String?,
        progressBefore: Double,
        correctionBefore: Double,
        steering: SteeringIntent,
        heading: HeadingResolution,
    ) {
        val nativeDeparture = host.isNativeSeaDeparture(unit)
        val maneuverLeg = steering.maneuverLeg
        val aimForSample = steering.aimForSample
        val finalForSample = steering.finalForSample
        val differenceForSample = steering.differenceForSample
        val normalCompleted = steering.normalCompleted
        var speedTarget = heading.speedTarget
        var requestedFraction = heading.requestedFraction

        // Apply rotational sweep displacements or fluid/hover shore lever micro-shift from Phase 3
        if (heading.rotationalDisplaced.isNotEmpty()) {
            translations.recordRotationalSweep(unit, heading.rotationalDisplaced)
            for (shift in heading.rotationalDisplaced) {
                shift.unit.position = shift.position
                host.spatialIndex.relocate(shift.unit)
                host.synchronizeAttachmentChildren(shift.unit)
                for (cid in shift.unit.attachmentIds.values) host.units[cid]?.let(host.spatialIndex::relocate)
            }
        }
        var leverShiftDist = 0.0
        if (heading.leverShifted && heading.postTurnCenter != unit.position) {
            val ldx = heading.postTurnCenter.x - unit.position.x
            val ldy = heading.postTurnCenter.y - unit.position.y
            leverShiftDist = sqrt(ldx * ldx + ldy * ldy)
            unit.position = heading.postTurnCenter
            host.spatialIndex.relocate(unit)
            if (unit.attachmentOffsets.isNotEmpty()) {
                host.synchronizeAttachmentChildren(unit)
                for (number in unit.attachmentOffsets.keys) {
                    unit.attachmentIds[number]?.let(host.units::get)?.let(host.spatialIndex::relocate)
                }
            }
        }

        unit.mechState = unit.mechState?.copy(hadMotionAim = aimForSample != null)
        host.recordMotionGate(unit, aimForSample != null)
        val rawDisplacement = if (sliding) {
            val desiredVelocity = aimForSample?.let {
                ScreenPlane.displacement(ScreenPlane.desired(unit.position, it), abs(speedTarget))
            } ?: Position(0.0, 0.0)
            unit.flightVelocity = FlightMotion.velocity(movement, unit.flightVelocity, desiredVelocity, requestedFraction, delta, maximumSpeed)
            unit.speed = sqrt(unit.flightVelocity.x * unit.flightVelocity.x + unit.flightVelocity.y * unit.flightVelocity.y)
            // Apply lightweight Boids soft-separation drift directly to airborne displacement (like non-sliding
            // aircraft) so low-acceleration helicopters (moveAccelerationSpeed=0.03) still spread apart smoothly
            // at shared rally points without overshooting or piling into overlapping clusters.
            val airSep = if (air) steering.airSeparationVel else null
            if (airSep != null) {
                val sepGain = if (steering.target == null) 0.75 else 0.55
                val dx = unit.flightVelocity.x * delta + airSep.x * delta * sepGain
                val dy = unit.flightVelocity.y * delta + airSep.y * delta * sepGain
                val maxStep = maximumSpeed * delta
                val len = sqrt(dx * dx + dy * dy)
                if (len > maxStep && len > 1e-9) Position(dx * (maxStep / len), dy * (maxStep / len))
                else Position(dx, dy)
            } else {
                Position(unit.flightVelocity.x * delta, unit.flightVelocity.y * delta)
            }
        } else {
            if (movement.effectiveLinearThrottle) {
                unit.speed = LinearThrottleAndKTurn.integrateSpeed(movement, unit.speed, speedTarget, maximumSpeed, delta)
            } else {
                val rate = if (unit.speed < speedTarget) movement.moveAccelerationSpeed else movement.moveDecelerationSpeed
                unit.speed = host.approachSpeed(unit.speed, speedTarget, rate * maximumSpeed * delta)
            }
            // Pre-sweep curvature sync for `canTurnInPlace == false`: bind Phase 2 turn increment to the
            // integrated step speed BEFORE RectangularTerrain.resolve so braking and zero-crossing ticks
            // obey R_min without conflicting with bank-scraping translation sweeps.
            if (!movement.canTurnInPlace && !heading.leverShifted && unit.heading != headingBefore) {
                val syncTurret = true
                if (abs(unit.speed) <= 1e-9) {
                    val revertDelta = ScreenPlane.difference(headingBefore, unit.heading)
                    syncTurretAndMechAdjustment(unit, revertDelta, adjustMech = true, syncTurret = syncTurret)
                    unit.heading = headingBefore
                    unit.angularVelocity = 0.0
                } else if (maximumSpeed > 1e-9 && delta > 0.0) {
                    val maxStepTurn = movement.maxTurnSpeed * (abs(unit.speed) / maximumSpeed).coerceIn(0.0, 1.0) * delta
                    val curTurn = ScreenPlane.difference(unit.heading, headingBefore)
                    if (abs(curTurn) > maxStepTurn + 1e-9) {
                        val preClamped = ScreenPlane.normalize(headingBefore + curTurn.coerceIn(-maxStepTurn, maxStepTurn))
                        val preFits = heading.hull == null || heading.hullTerrain == null || (
                            UnitContact.poseFits(heading.hull, unit.position, preClamped, heading.hullTerrain) &&
                                UnitContact.turn(unit, heading.hull, unit.heading, preClamped, host.spatialIndex) == preClamped
                            )
                        if (preFits) {
                            val adj = ScreenPlane.difference(preClamped, unit.heading)
                            syncTurretAndMechAdjustment(unit, adj, adjustMech = true, syncTurret = syncTurret)
                            unit.heading = preClamped
                            val maxVel = maxStepTurn / delta
                            unit.angularVelocity = unit.angularVelocity.coerceIn(-maxVel, maxVel)
                        }
                    }
                }
            }
            val baseDisp = if (unit.definition.attackMovement == AttackMovementProfile.BOMBER) {
                unit.flightVelocity = ScreenPlane.displacement(unit.heading, unit.speed)
                Position(unit.flightVelocity.x * delta, unit.flightVelocity.y * delta)
            } else ScreenPlane.displacement(unit.heading, unit.speed * delta)
            val airSep = if (air) steering.airSeparationVel else null
            if (airSep != null && !sliding) {
                val dx = baseDisp.x + airSep.x * delta * 0.65
                val dy = baseDisp.y + airSep.y * delta * 0.65
                val maxStep = maximumSpeed * delta
                val len = sqrt(dx * dx + dy * dy)
                if (len > maxStep && len > 1e-9) Position(dx * (maxStep / len), dy * (maxStep / len))
                else Position(dx, dy)
            } else baseDisp
        }
        val displacement = if (leverShiftDist > 0.0) {
            val stepCap = maxOf(maximumSpeed * delta * 1.15, 0.75 * delta)
            val remAllowance = (stepCap - leverShiftDist).coerceAtLeast(0.0)
            val rawLen = sqrt(rawDisplacement.x * rawDisplacement.x + rawDisplacement.y * rawDisplacement.y)
            if (rawLen > remAllowance && rawLen > 1e-9) {
                val s = remAllowance / rawLen
                Position(rawDisplacement.x * s, rawDisplacement.y * s)
            } else rawDisplacement
        } else rawDisplacement

        val finishNearestWaterLeg = maneuverLeg != null && finalForSample && movement.type == MovementType.WATER &&
            unit.nearestMoveTarget != null && unit.landingMember == null &&
            unit.definition.movementCollision is MovementCollisionShape.Circle &&
            ScreenPlane.distanceSquared(unit.position, maneuverLeg.target) <= (maximumSpeed * delta) * (maximumSpeed * delta)
        val candidate = if (maneuverLeg != null && (finishNearestWaterLeg ||
                unit.landingMember?.claimed == maneuverLeg.target && ScreenPlane.distanceSquared(unit.position, maneuverLeg.target) <=
                unit.definition.movementCollision.boundingRadius * unit.definition.movementCollision.boundingRadius)
        ) maneuverLeg.position(unit.heading, unit.speed * delta)
        else if (maneuverLeg != null && unit.definition.movementCollision is MovementCollisionShape.Circle) {
            if (maneuverLeg.aligned(unit.heading) &&
                ScreenPlane.distanceSquared(unit.position, maneuverLeg.target) <= unit.speed * delta * unit.speed * delta
            ) maneuverLeg.target else Position(unit.position.x + displacement.x, unit.position.y + displacement.y)
        } else if (heading.forwardTurnEscape || heading.sailClearOfBank || heading.leverShifted) Position(unit.position.x + displacement.x, unit.position.y + displacement.y)
        else maneuverLeg?.position(unit.heading, unit.speed * delta)
            ?: Position(unit.position.x + displacement.x, unit.position.y + displacement.y)

        val integratedHeading = unit.heading
        val integratedSpeed = unit.speed
        fun recordMotion(resolved: Position?, disposition: MotionTerrainDisposition, unitContactLimited: Boolean) {
            motionSamples?.add(
                MotionStepSample(
                    host.activeWorld.id, unit.unitId, unit.ownerPlayerId, unit.typeId,
                    executionStep, host.simulationTime, delta, originBefore, positionBefore, headingBefore, speedBefore, angularVelocityBefore,
                    commandBefore, normalCompleted, aimForSample != null, aimForSample,
                    finalForSample.takeIf { aimForSample != null }, differenceForSample.takeIf { aimForSample != null },
                    requestedFraction, integratedHeading, integratedSpeed, candidate, resolved, disposition,
                    unit.position, unit.heading, unit.speed, unit.angularVelocity,
                    progressBefore, unit.localProgressTime, correctionBefore, unit.terrainCorrectionTime, unitContactLimited,
                )
            )
        }
        if (!candidate.x.isFinite() || !candidate.y.isFinite()) {
            throw ArithmeticException("Non-finite movement candidate for ${unit.unitId}")
        }

        val shape = heading.shape
        val hull = heading.hull
        val circle = heading.circle
        val hullTerrain = heading.hullTerrain
        val rectangle = hull?.let { RectangularTerrain(it, unit.heading) }
        if (hull == null && !steering.avoidanceApplied &&
            movement.type != MovementType.WATER && !UnitLocomotion.containsPosition(unit, map, candidate)
        ) {
            host.blockAtMapBoundary(unit)
            recordMotion(null, MotionTerrainDisposition.CANDIDATE_OUTSIDE_MAP, heading.legalHeading != heading.boundedHeading)
            return
        }
        val buildingTerrain = host.buildingTerrain
        val producerCells = if (shape != null && unit.birthRemaining == 0f && buildingTerrain != null)
            BuildingOverlapEscape.departingOverlappedBuildingCells(
                map, buildingTerrain, host.spatialIndex, host.units, unit, candidate, shape,
            )
        else emptySet()
        val translationTerrain = BuildingOverlapEscape.leavingGrid(
            heading.collisionMap, map, movement.type, producerCells, hullTerrain,
        )
        val useFluidCapsuleSlide = UnitLocomotion.isFluidOrHoverMedium(unit, movement)
        val terrainResolved = when {
            rectangle != null -> if (useFluidCapsuleSlide) {
                rectangle.resolveWithSlide(checkNotNull(translationTerrain), unit.position, candidate)
            } else {
                rectangle.resolve(checkNotNull(translationTerrain), unit.position, candidate)
            }
            circle != null -> if (buildingTerrain == null && producerCells.isEmpty()) {
                circle.resolveWithSlide(checkNotNull(hullTerrain), unit.position, candidate)
            } else {
                BuildingOverlapEscape.resolveCircleTranslation(
                    circle = circle,
                    collisionMap = heading.collisionMap,
                    hardGroundMap = map,
                    buildingTerrain = buildingTerrain,
                    spatialIndex = host.spatialIndex,
                    units = host.units,
                    unit = unit,
                    movementType = movement.type,
                    ordinaryGrid = checkNotNull(hullTerrain),
                    candidate = candidate,
                    shape = shape as MovementCollisionShape.Circle,
                    producerCells = producerCells,
                )
            }
            air -> if (steering.airSeparationVel != null) {
                val br = UnitLocomotion.boundaryRadius(unit)
                Position(
                    candidate.x.coerceIn(br, map.widthTiles.toDouble() * map.tileWidth - br),
                    candidate.y.coerceIn(br, map.heightTiles.toDouble() * map.tileHeight - br),
                )
            } else candidate
            unit.birthRemaining > 0f -> TerrainMotion.resolve(map, unit.position, candidate, movementType = movement.type)
            else -> TerrainMotion.resolve(
                host.buildingTerrain?.collisionMap ?: map, unit.position, candidate,
                map.takeIf { host.buildingTerrain != null }, movement.type, unit.nativeTransportPlacement,
            )
        }
        val legalTerrainEnd = if (hull != null && producerCells.isEmpty()) UnitContact.lastLegalPoint(unit.position, terrainResolved) {
            UnitContact.poseFits(hull, it, unit.heading, checkNotNull(translationTerrain))
        } else terrainResolved
        val boundedPosition = host.limitAttachmentTranslation(unit, map, legalTerrainEnd)
        fun insideMap(position: Position): Boolean = when {
            rectangle != null -> rectangle.contains(checkNotNull(hullTerrain), position)
            circle != null -> circle.contains(checkNotNull(hullTerrain), position)
            else -> UnitLocomotion.containsPosition(unit, map, position)
        }
        val tracksStall = unit.motionContract?.tracksRouteStall == true
        val rangeApproach = unit.motionContract?.isRangeBand == true
        val contactMap = host.buildingTerrain?.collisionMap ?: map
        val canPush: ReusableCanPush? = if (unit.birthRemaining == 0f && insideMap(boundedPosition)) {
            reusableCanPushPool.get().also {
                it.host = host
                it.mover = unit
            }
        } else null
        val canBuffer: ReusableCanBuffer? = if (host.hasActiveFogVision) {
            reusableCanBufferPool.get().also {
                it.host = host
                it.ownerId = unit.ownerPlayerId
            }
        } else null
        val translation = try {
            translations.resolve(
                unit, boundedPosition, contactMap, host.units, canPush, map, heading.forwardTurnEscape, canBuffer,
            )
        } finally {
            canPush?.clear()
            canBuffer?.clear()
        }
        var resolved = translation.position
        val bodyTurnedTurret = true
        var nonInPlaceClipped = false
        var nonInPlaceUnitClipped = false
        if (translation.supported) {
            val revertDelta = ScreenPlane.difference(headingBefore, unit.heading)
            syncTurretAndMechAdjustment(unit, revertDelta, adjustMech = true, syncTurret = bodyTurnedTurret)
            unit.heading = headingBefore
            unit.speed = 0.0
            unit.angularVelocity = 0.0
            unit.flightVelocity = Position(0.0, 0.0)
        } else if (!movement.canTurnInPlace && !heading.leverShifted) {
            val mdx = resolved.x - positionBefore.x
            val mdy = resolved.y - positionBefore.y
            val rawMovedDist = sqrt(mdx * mdx + mdy * mdy)
            if (rawMovedDist <= 1e-6) {
                if (resolved != positionBefore || candidate != positionBefore || unit.heading != headingBefore) {
                    nonInPlaceClipped = candidate != positionBefore || heading.requestedHeading != headingBefore
                    if (nonInPlaceClipped && (resolved != boundedPosition || heading.legalHeading != heading.boundedHeading)) {
                        nonInPlaceUnitClipped = true
                    }
                    resolved = positionBefore
                    val revertDelta = ScreenPlane.difference(headingBefore, unit.heading)
                    syncTurretAndMechAdjustment(unit, revertDelta, adjustMech = true, syncTurret = bodyTurnedTurret)
                    unit.heading = headingBefore
                    unit.speed = 0.0
                    unit.angularVelocity = 0.0
                    unit.flightVelocity = Position(0.0, 0.0)
                }
            } else {
                // Enforce exact step curvature bound |dTheta| <= maxTurnSpeed * (rawMovedDist / maximumSpeed)
                // so braking, zero-crossing gear switches, and wall-clipped steps strictly obey ds / dTheta >= R_min.
                val maxTurnDeg = if (maximumSpeed > 1e-9) movement.maxTurnSpeed * (rawMovedDist / maximumSpeed) else 0.0
                val appliedTurnDeg = ScreenPlane.difference(unit.heading, headingBefore)
                if (abs(appliedTurnDeg) > maxTurnDeg + 1e-9) {
                    val clampedHeading = ScreenPlane.normalize(headingBefore + appliedTurnDeg.coerceIn(-maxTurnDeg, maxTurnDeg))
                    val unitTurnBlocked = hull != null &&
                        UnitContact.turn(unit, hull, unit.heading, clampedHeading, host.spatialIndex) != clampedHeading
                    val clampedFits = hull == null || (
                        !unitTurnBlocked &&
                            UnitContact.poseFits(hull, resolved, clampedHeading, checkNotNull(translationTerrain))
                        )
                    if (clampedFits) {
                        val clampAdj = ScreenPlane.difference(clampedHeading, unit.heading)
                        syncTurretAndMechAdjustment(unit, clampAdj, adjustMech = true, syncTurret = bodyTurnedTurret)
                        unit.heading = clampedHeading
                        val maxVel = maxTurnDeg / maxOf(delta, 1e-3)
                        unit.angularVelocity = unit.angularVelocity.coerceIn(-maxVel, maxVel)
                    } else {
                        // Bank-scrape clip: re-sweep from unit.position along clampedHeading rather than freezing speed
                        val sweepTerrain = checkNotNull(translationTerrain)
                        val reDisp = ScreenPlane.displacement(clampedHeading, unit.speed * delta)
                        val reAim = Position(unit.position.x + reDisp.x, unit.position.y + reDisp.y)
                        val reSwept = if (useFluidCapsuleSlide) {
                            RectangularTerrain(hull, clampedHeading).resolveWithSlide(sweepTerrain, unit.position, reAim)
                        } else {
                            RectangularTerrain(hull, clampedHeading).resolve(sweepTerrain, unit.position, reAim)
                        }
                        val reLegal = if (producerCells.isEmpty()) {
                            UnitContact.lastLegalPoint(unit.position, reSwept) {
                                UnitContact.poseFits(hull, it, clampedHeading, sweepTerrain)
                            }
                        } else reSwept
                        val rmdx = reLegal.x - positionBefore.x
                        val rmdy = reLegal.y - positionBefore.y
                        val reMoved = sqrt(rmdx * rmdx + rmdy * rmdy)
                        val reUnitTurnOk = UnitContact.turn(unit, hull, unit.heading, clampedHeading, host.spatialIndex) == clampedHeading
                        if (reMoved > 1e-6 && reUnitTurnOk) {
                            val reMaxTurn = if (maximumSpeed > 1e-9) movement.maxTurnSpeed * (reMoved / maximumSpeed) else 0.0
                            val reClamped = ScreenPlane.normalize(headingBefore + appliedTurnDeg.coerceIn(-reMaxTurn, reMaxTurn))
                            if (UnitContact.poseFits(hull, reLegal, reClamped, sweepTerrain)) {
                                resolved = reLegal
                                val clampAdj = ScreenPlane.difference(reClamped, unit.heading)
                                syncTurretAndMechAdjustment(unit, clampAdj, adjustMech = true, syncTurret = bodyTurnedTurret)
                                unit.heading = reClamped
                            } else {
                                nonInPlaceClipped = true
                                if (unitTurnBlocked || resolved != boundedPosition) nonInPlaceUnitClipped = true
                                resolved = positionBefore
                                val revertDelta = ScreenPlane.difference(headingBefore, unit.heading)
                                syncTurretAndMechAdjustment(unit, revertDelta, adjustMech = true, syncTurret = bodyTurnedTurret)
                                unit.heading = headingBefore
                                unit.speed = 0.0
                                unit.angularVelocity = 0.0
                                unit.flightVelocity = Position(0.0, 0.0)
                            }
                        } else {
                            nonInPlaceClipped = true
                            if (unitTurnBlocked || !reUnitTurnOk || resolved != boundedPosition) nonInPlaceUnitClipped = true
                            resolved = positionBefore
                            val revertDelta = ScreenPlane.difference(headingBefore, unit.heading)
                            syncTurretAndMechAdjustment(unit, revertDelta, adjustMech = true, syncTurret = bodyTurnedTurret)
                            unit.heading = headingBefore
                            unit.speed = 0.0
                            unit.angularVelocity = 0.0
                            unit.flightVelocity = Position(0.0, 0.0)
                        }
                    }
                }
            }
        }
        var nextNavProgressAnchorPos = unit.nav.progressAnchorPos
        var nextNavProgressAnchorStep = unit.nav.progressAnchorStep
        var navDirty = false
        if (unit.moveTarget != null && insideMap(resolved)) {
            val anchor = nextNavProgressAnchorPos
            if (anchor == null || ((resolved.x - anchor.x) * (resolved.x - anchor.x) + (resolved.y - anchor.y) * (resolved.y - anchor.y)) >= 100.0) {
                nextNavProgressAnchorPos = resolved
                nextNavProgressAnchorStep = executionStep
                navDirty = true
            }
        }
        translations.recordOwnMotion(
            unit, positionBefore, resolved, unit.heading != headingBefore,
            heading.legalHeading != heading.boundedHeading,
        )
        val unitContactLimited = translation.supported || heading.legalHeading != heading.boundedHeading || resolved != boundedPosition || nonInPlaceClipped
        if (!insideMap(resolved)) {
            if (navDirty) {
                unit.nav = unit.nav.copy(progressAnchorPos = nextNavProgressAnchorPos, progressAnchorStep = nextNavProgressAnchorStep)
            }
            host.blockAtMapBoundary(unit)
            recordMotion(boundedPosition, MotionTerrainDisposition.RESOLVED_OUTSIDE_MAP, unitContactLimited)
            return
        }
        for (shift in translation.displaced) {
            translations.recordPush(shift.unit, shift.position)
            shift.unit.position = shift.position
            host.spatialIndex.relocate(shift.unit)
            host.synchronizeAttachmentChildren(shift.unit)
            for (cid in shift.unit.attachmentIds.values) host.units[cid]?.let(host.spatialIndex::relocate)
        }
        val terrainCorrected = (!heading.leverShifted && heading.boundedHeading != heading.requestedHeading) || boundedPosition != candidate ||
            (nonInPlaceClipped && boundedPosition != candidate)
        val activeEscortYield = steering.cohortEscortYielding && !terrainCorrected && !unitContactLimited
        var nextEscortYield = unit.nav.cohortEscortYielding
        if (nextEscortYield != activeEscortYield) {
            nextEscortYield = activeEscortYield
            navDirty = true
        }
        var nextClipped = unit.routeTranslationClipped
        var nextNear = unit.nearTargetTime
        var nextStalled = unit.stalledRouteTicks
        if (unit.moveTarget != null && (nativeDeparture || tracksStall)) {
            val clipped = resolved != candidate
            val attemptedPoseChange = candidate != positionBefore || heading.requestedHeading != headingBefore
            val heldAtPriorPose = resolved == positionBefore && unit.heading == headingBefore
            val dpx = resolved.x - positionBefore.x
            val dpy = resolved.y - positionBefore.y
            val nearStaticAvoidance = rangeApproach && steering.avoidanceApplied && unit.pathPoints.isNotEmpty() &&
                (dpx * dpx + dpy * dpy) < 0.0025 &&
                nextNavProgressAnchorStep >= 0L && (executionStep - nextNavProgressAnchorStep) >= 45L
            val avoidanceBrakedStall = (steering.avoidanceApplied && heldAtPriorPose && unit.pathPoints.isNotEmpty()) ||
                nearStaticAvoidance
            val stalled = if (activeEscortYield) {
                0L
            } else if ((attemptedPoseChange && heldAtPriorPose && (terrainCorrected || unitContactLimited)) || avoidanceBrakedStall) {
                unit.stalledRouteTicks + 1L
            } else 0L
            val candidateNear = if (clipped) 0.0 else unit.nearTargetTime
            if (clipped != nextClipped || candidateNear != nextNear || stalled != nextStalled) {
                nextClipped = clipped
                nextNear = candidateNear
                nextStalled = stalled
                navDirty = true
            }
        }
        var nextTerrainCorr = unit.terrainCorrectionTime
        var nextTerrainClear = unit.terrainClearSteps
        var nextTerrainOnly = unit.terrainOnlyStall
        var nextRepairBackoff = unit.repairBackoffStep
        var nextRepairFailures = unit.repairConsecutiveFailures
        if (terrainCorrected || unitContactLimited) {
            host.pendingEvents += Event("movement-blocked", unit.unitId)
            nextTerrainCorr = unit.terrainCorrectionTime + delta
            nextTerrainClear = 0
            nextTerrainOnly = terrainCorrected && !unitContactLimited
            navDirty = true
        } else if (delta > 0.0) {
            val clearSteps = (unit.terrainClearSteps + 1).coerceAtMost(3)
            val cleared = clearSteps >= 3
            val candCorr = if (cleared) 0.0 else unit.terrainCorrectionTime
            val candOnly = if (cleared) false else unit.terrainOnlyStall
            val candBackoff = if (cleared) 0L else unit.repairBackoffStep
            val candFailures = if (cleared) 0 else unit.repairConsecutiveFailures
            if (clearSteps != nextTerrainClear ||
                candCorr != nextTerrainCorr ||
                candOnly != nextTerrainOnly ||
                candBackoff != nextRepairBackoff ||
                candFailures != nextRepairFailures
            ) {
                nextTerrainClear = clearSteps
                nextTerrainCorr = candCorr
                nextTerrainOnly = candOnly
                nextRepairBackoff = candBackoff
                nextRepairFailures = candFailures
                navDirty = true
            }
        }
        if (navDirty) {
            unit.nav = unit.nav.copy(
                progressAnchorPos = nextNavProgressAnchorPos,
                progressAnchorStep = nextNavProgressAnchorStep,
                cohortEscortYielding = nextEscortYield,
                routeTranslationClipped = nextClipped,
                nearTargetTime = nextNear,
                stalledRouteTicks = nextStalled,
                terrainCorrectionTime = nextTerrainCorr,
                terrainClearSteps = nextTerrainClear,
                terrainOnlyStall = nextTerrainOnly,
                repairBackoffStep = nextRepairBackoff,
                repairConsecutiveFailures = nextRepairFailures,
            )
        }
        val staticOrHeavyRearBlocked = if (integratedSpeed < -1e-5 && unitContactLimited && !terrainCorrected &&
            !movement.canTurnInPlace && movement.type != MovementType.WATER
        ) {
            LinearThrottleAndKTurn.hasStaticOrHeavyRearBlocker(
                unit = unit,
                map = map,
                occ = LinearThrottleAndKTurn.RearUnitOccupancy(
                    mover = unit,
                    spatialIndex = host.spatialIndex,
                    isKnown = { other -> host.isVisibleTo(unit.ownerPlayerId, other.position, other.nativeTransportPlacement) },
                    canDisplace = { other -> host.canDisplaceInContact(other) },
                ),
            )
        } else false
        // ENG-TEST015-003 Loop 3: track consecutive close unit-contact curvature/translation rollback zeroings
        // for non-fluid `!canTurnInPlace` startup-floor damping (never damping water buoyant hulls or pure terrain
        // U-bend maneuvers), and immediately release damping once clear movement resumes.
        if (!movement.canTurnInPlace && movement.type != MovementType.WATER) {
            val contactRollbackZeroed = translation.supported || nonInPlaceUnitClipped
            val smdx = resolved.x - positionBefore.x
            val smdy = resolved.y - positionBefore.y
            val stepMovedDist = sqrt(smdx * smdx + smdy * smdy)
            if (contactRollbackZeroed) {
                val nextRollbacks = (unit.nav.consecutiveContactRollbacks + 1).coerceAtMost(8)
                val backoffTicks = when (nextRollbacks) {
                    1, 2 -> 0L
                    3 -> 6L
                    4 -> 12L
                    else -> 20L
                }
                val nextBackoff = if (backoffTicks > 0L) {
                    maxOf(unit.nav.startFloorBackoffUntilStep, executionStep + backoffTicks)
                } else {
                    unit.nav.startFloorBackoffUntilStep
                }
                if (nextRollbacks != unit.nav.consecutiveContactRollbacks || nextBackoff != unit.nav.startFloorBackoffUntilStep) {
                    unit.nav = unit.nav.copy(
                        consecutiveContactRollbacks = nextRollbacks,
                        startFloorBackoffUntilStep = nextBackoff,
                    )
                }
            } else if (stepMovedDist >= 0.05 && !unitContactLimited &&
                (unit.nav.consecutiveContactRollbacks != 0 || unit.nav.startFloorBackoffUntilStep != 0L)
            ) {
                unit.nav = unit.nav.copy(
                    consecutiveContactRollbacks = 0,
                    startFloorBackoffUntilStep = 0L,
                )
            }
        }
        LinearThrottleAndKTurn.recordPostStepProgress(
            unit = unit,
            movement = movement,
            positionBefore = positionBefore,
            resolvedPosition = resolved,
            headingBefore = headingBefore,
            resolvedHeading = unit.heading,
            terrainCorrected = terrainCorrected,
            unitContactLimited = unitContactLimited,
            attemptedForwardMotion = integratedSpeed > 1e-5,
            attemptedReverseMotion = integratedSpeed < -1e-5,
            executionStep = executionStep,
            staticOrHeavyRearBlocked = staticOrHeavyRearBlocked,
        )
        unit.position = resolved
        host.spatialIndex.relocate(unit)
        if (unit.factoryExitPhasing) {
            val stillPhasing = BuildingOverlapEscape.refreshFactoryExitPhasing(
                map = map,
                buildingTerrain = host.buildingTerrain,
                units = host.units,
                unit = unit,
            )
            if (!stillPhasing) {
                val uLayer = UnitContact.layer(unit)
                if (uLayer != null) {
                    val ownShape = unit.definition.movementCollision
                    val scanR = ownShape.boundingRadius + 56.0
                    var overlapsSolidPeer = false
                    host.spatialIndex.forEachInBoundsUnordered(
                        SpatialLayer.fromContact(uLayer),
                        unit.position.x - scanR, unit.position.x + scanR,
                        unit.position.y - scanR, unit.position.y + scanR,
                    ) { other ->
                        if (other !== unit && other.alive && !other.reclaimed &&
                            other.carriedBy == null && other.attachment == null &&
                            other.definition.building == null && !other.factoryExitPhasing &&
                            UnitContact.layer(other) == uLayer &&
                            UnitContact.posesOverlap(
                                ownShape, unit.position, unit.heading,
                                other.definition.movementCollision, other.position, other.heading,
                            )
                        ) {
                            overlapsSolidPeer = true
                            return@forEachInBoundsUnordered true
                        }
                        false
                    }
                    if (overlapsSolidPeer) {
                        unit.centrifugalEjecting = true
                    }
                }
            }
        }
        if (unit.attachmentOffsets.isNotEmpty()) {
            host.synchronizeAttachmentChildren(unit)
            for (number in unit.attachmentOffsets.keys) {
                unit.attachmentIds[number]?.let(host.units::get)?.let(host.spatialIndex::relocate)
            }
        }
        if (unit.maneuverTurnWaypoint != null && resolved != unit.maneuverTurnWaypoint) {
            unit.updateNavigation { it.withManeuverTurnWaypoint(null) }
        }
        if (maneuverLeg != null && !finalForSample && resolved == maneuverLeg.target && !movement.effectiveLinearThrottle) unit.speed = 0.0
        if ((movement.type == MovementType.OVER_CLIFF || movement.type == MovementType.OVER_CLIFF_WATER) && aimForSample != null) {
            val column = MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles)
            val row = MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles)
            unit.terrainSpeedMultiplier = if (map.isCliff(column, row)) .7 else 1.0
        }
        unit.movementState = when {
            translation.supported -> MovementState.BLOCKED
            unit.moveTarget != null -> MovementState.MOVING
            unit.speed != 0.0 -> MovementState.DECELERATING
            else -> MovementState.IDLE
        }
        recordMotion(
            boundedPosition,
            if (terrainCorrected) MotionTerrainDisposition.CORRECTED else MotionTerrainDisposition.DIRECT,
            unitContactLimited,
        )
    }

    /**
     * Geometric right-of-way yielding for non-circular (capsule) group hulls converging on a
     * shared terminal goal: uses exact closed-form [CapsuleGeometry.clearance] (never `boundingRadius`
     * spheres that falsely freeze side-by-side parallel squadrons!) and engages only within the
     * terminal approach when a higher-priority teammate is genuinely cutting across the forward bow.
     */
    private fun rectangularPeerYieldFactor(
        host: UnitMovementHost,
        unit: MutableUnit,
        goal: Position,
    ): Double {
        val group = unit.landingMember?.group ?: return 1.0
        val layer = UnitContact.layer(unit) ?: return 1.0
        val ownShape = unit.definition.movementCollision
        val ownR = maxOf(1.0, ownShape.boundingRadius)
        val ownDistSq = ScreenPlane.distanceSquared(unit.position, goal)
        return rectangularPeerYieldCapsule(host, unit, group, layer, ownShape, ownR, ownDistSq, goal)
    }

    private fun rectangularPeerYieldCapsule(
        host: UnitMovementHost,
        unit: MutableUnit,
        group: GroupMoveRequest,
        layer: ContactLayer,
        ownShape: MovementCollisionShape,
        ownR: Double,
        ownDistSq: Double,
        goal: Position,
    ): Double {
        val terminalHorizon = maxOf(96.0, ownR * 4.5)
        val enRouteFar = ownDistSq > terminalHorizon * terminalHorizon
        val fwd = ScreenPlane.displacement(unit.heading, 1.0)
        val ownCapR = when (ownShape) {
            is MovementCollisionShape.Circle -> ownShape.radius
            is MovementCollisionShape.Rectangle -> ownShape.capRadius
        }
        val queryR = ownR * 2.4 + 12.0
        val nearby = host.spatialIndex.queryBounds(
            SpatialLayer.fromContact(layer),
            unit.position.x - queryR, unit.position.x + queryR,
            unit.position.y - queryR, unit.position.y + queryR,
            useBufferRadius = false,
        )
        var yieldFactor = 1.0
        for (i in 0 until nearby.size) {
            val other = nearby[i]
            if (other === unit || !other.alive || other.moveTarget == null) continue
            val ol = other.landingMember ?: continue
            if (ol.group !== group || ol.parked) continue
            val dx = other.position.x - unit.position.x
            val dy = other.position.y - unit.position.y
            val ahead = dx * fwd.x + dy * fwd.y
            // Side-by-side parallel lanes (`ahead <= ownCapR * 0.6`) sail abreast freely without yielding
            if (ahead <= ownCapR * 0.6) continue
            val capClear = CapsuleGeometry.clearance(
                ownShape, unit.position, unit.heading,
                other.definition.movementCollision, other.position, other.heading,
            )
            val maxClear = if (enRouteFar) 3.5 else 8.0
            if (capClear > maxClear) continue
            val otherDistSq = ScreenPlane.distanceSquared(other.position, goal)
            val otherHasPriority = otherDistSq < ownDistSq - 4.0 ||
                (abs(otherDistSq - ownDistSq) <= 4.0 && other.unitId < unit.unitId)
            if (!otherHasPriority) continue
            val floorYield = if (!UnitLocomotion.movement(unit).canTurnInPlace) 0.22 else 0.0
            yieldFactor = minOf(yieldFactor, if (capClear <= 1.5) floorYield else maxOf(0.25, floorYield))
        }
        return yieldFactor
    }

    private fun syncTurretAndMechAdjustment(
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
}
