package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.Position

/**
 * Per-unit pre-step work slot owned by [DeterministicShardedAvoidanceSolver].
 *
 * Stores read-only step-start inputs, cached guidance samples, bit-exact validation fingerprints,
 * and solved outputs written strictly to disjoint indices during worker micro-chunk execution.
 */
internal class ShardedAvoidanceBatchEntry {
    var navSlot: Int = -1
    var unit: MutableUnit? = null
    var terrain: PlanningTerrain? = null
    var movement: MovementProfile? = null
    var target: Position? = null
    var routeWaypoint: Position? = null
    var pathSize: Int = 0
    var executionStep: Long = 0L
    var landingPool: SharedLandingSites? = null
    var claimedTarget: Position? = null

    var guidanceSample: NavigationGuidance.Sample? = null
    var guidanceValid: Boolean = false

    var desiredTarget: Position? = null
    var baseSpeedTarget: Double = 0.0
    var maximumSpeed: Double = 0.0
    var finalPoint: Boolean = false
    var delta: Double = 0.0
    var terminalDockingWeight: Double = 0.0
    var ignoredContactUnitId: String? = null
    var engagementArcCenter: Position? = null
    var engagementArcRadius: Double = 0.0
    var protectedClusterKey: Any? = null

    var avoidanceEligible: Boolean = false
    var skipBuiltInAvoidance: Boolean = false
    var needsEscortPacing: Boolean = false
    var hasPreEvaluatedEscortPacing: Boolean = false
    var preEvaluatedEscortPacing: CohortCoordinator.EscortPacingAdvice = CohortCoordinator.EscortPacingAdvice.NONE

    // Pre-step bit-exact input fingerprint
    var posXBits: Long = 0L
    var posYBits: Long = 0L
    var headingBits: Long = 0L
    var speedBits: Long = 0L
    var lastAvoidHeadingBits: Long = NO_AVOID_HEADING_BITS
    var hardContactLimitedTicks: Long = 0L
    var reversing: Boolean = false
    var factoryExitPhasing: Boolean = false
    var passageEntry: PassageEntry? = null
    var heightBits: Long = 0L
    var contactLayer: ContactLayer? = null
    var targetXBits: Long = 0L
    var targetYBits: Long = 0L
    var baseSpeedBits: Long = 0L
    var maxSpeedBits: Long = 0L
    var deltaBits: Long = 0L
    var dockingWeightBits: Long = 0L
    var engagementArcRadiusBits: Long = 0L

    var result: LocomotionModule.SolveResult? = null

    fun clearRefs() {
        navSlot = -1
        unit = null
        terrain = null
        movement = null
        target = null
        routeWaypoint = null
        pathSize = 0
        landingPool = null
        claimedTarget = null
        guidanceSample = null
        guidanceValid = false
        desiredTarget = null
        ignoredContactUnitId = null
        engagementArcCenter = null
        protectedClusterKey = null
        passageEntry = null
        contactLayer = null
        avoidanceEligible = false
        skipBuiltInAvoidance = false
        needsEscortPacing = false
        hasPreEvaluatedEscortPacing = false
        preEvaluatedEscortPacing = CohortCoordinator.EscortPacingAdvice.NONE
        result = null
    }

    companion object {
        internal const val NO_AVOID_HEADING_BITS: Long = 0x7FF8_0000_0000_0001L
    }
}
