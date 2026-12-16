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
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig

import com.rustedwarfare.reforge.core.content.AttackMovementProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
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
    val kinematicsConfig: KinematicsExperimentConfig get() = KinematicsExperimentConfig.DEFAULT
    val localAvoidancePolicy: LocalAvoidancePolicy? get() = null
    val units: Map<String, MutableUnit>
    val spatialIndex: WorldSpatialIndex
    val landingOccupancy: LandingOccupancy
    val navigationGuidance: NavigationGuidance
    val buildingTerrain: DynamicBuildingGrid?
    val pendingEvents: MutableList<Event>
    val steeringFaultHook: ((MutableUnit) -> Unit)? get() = null

    fun unitActionHead(unit: MutableUnit): PendingUnitAction?
    fun terminalDesiredHeading(unit: MutableUnit): Double? = null
    fun logicalRouteTarget(unit: MutableUnit, fallback: Position): Position
    fun planningTerrainFor(unit: MutableUnit, map: MapDefinition): PlanningTerrain
    fun authorizedPlanningTerrainForUnit(unitId: String): PlanningTerrain? = null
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
    fun existingLandingSitesFor(group: GroupMoveRequest): SharedLandingSites? = null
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
    fun isUnitIdleForSoftRelaxation(unit: MutableUnit): Boolean = true
    fun isNativeSeaDeparture(unit: MutableUnit): Boolean
    fun isFactoryDeparture(unit: MutableUnit): Boolean =
        unit.productionOrigin != null && unit.originMoveId == "production-exit:${unit.unitId}"
    fun combatWeaponRange(unit: MutableUnit): Double?
    fun recordMotionGate(unit: MutableUnit, active: Boolean)
    fun isLoadingPairAtContact(pusher: MutableUnit, blocker: MutableUnit): Boolean
    fun limitAttachmentTurn(unit: MutableUnit, map: MapDefinition, headingBefore: Double, terrainHeading: Double): Double
    fun limitAttachmentTranslation(unit: MutableUnit, map: MapDefinition, candidate: Position): Position
    fun synchronizeAttachmentChildren(unit: MutableUnit)
    fun recordSeparationIntervention()
    fun recordLpSolve(used3dFallback: Boolean) {}

    fun consumePreSampledGuidance(
        unit: MutableUnit,
        terrain: PlanningTerrain,
        routeWaypoint: Position,
        pathSize: Int,
        executionStep: Long,
    ): NavigationGuidance.Sample? = null

    fun consumePreEvaluatedEscortPacing(unit: MutableUnit): CohortCoordinator.EscortPacingAdvice? = null

    fun consumePreSolvedAvoidance(
        unit: MutableUnit,
        terrain: PlanningTerrain,
        movement: MovementProfile,
        desiredTarget: Position,
        baseSpeedTarget: Double,
        maximumSpeed: Double,
        finalPoint: Boolean,
        delta: Double,
        terminalDockingWeight: Double,
        ignoredContactUnitId: String?,
        engagementArcCenter: Position?,
        engagementArcRadius: Double,
        protectedClusterKey: Any?,
    ): LocomotionModule.SolveResult? = null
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

internal class ReusableCanPush : (MutableUnit, MutableUnit) -> Boolean {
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

internal val reusableCanPushPool = ThreadLocal.withInitial { ReusableCanPush() }

/** Zero-allocation lazy `PlanningTerrain` holder scoped to a single `computeSteeringAndArrival` call. */
internal class TerrainSlot {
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

internal val terrainSlotPool = ThreadLocal.withInitial { TerrainSlot() }

internal data class SteeringIntent(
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

internal data class HeadingResolution(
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


internal data class TerminalEvaluation(
    val terminalDecision: TerminalLanding.Decision?,
    val convergenceAdvice: CohortCoordinator.ConvergenceAdvice,
)

