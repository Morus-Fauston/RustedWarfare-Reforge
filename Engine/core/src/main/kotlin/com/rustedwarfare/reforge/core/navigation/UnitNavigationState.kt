package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.MoveArrival
import com.rustedwarfare.reforge.core.sim.immutable

import java.util.Collections

/**
 * Immutable host-only path-acceptance and logical-request audit counters carried inside
 * [UnitNavigationState] (ENG-P017-005).
 *
 * Consolidates the 6 node-count / logical-request fields plus [movementRequested] so
 * [StepState.fork] shares them in O(1) without mutable per-unit fields on [MutableUnit].
 */
internal data class NavigationRequestAudit(
    val singleNodePathCount: Byte = 0,
    val logicalRequestX: Float? = null,
    val logicalRequestY: Float? = null,
    val pendingPathNodeCounts: List<Int> = emptyList(),
    val consumedPathNodeCounts: List<Int> = emptyList(),
    val qBeforeDispatch: Byte = 0,
) {
    fun validate() {
        require(
            (logicalRequestX == null) == (logicalRequestY == null) &&
                logicalRequestX?.isFinite() != false &&
                logicalRequestY?.isFinite() != false,
        ) {
            "Logical movement coordinates must be a finite pair"
        }
        require(pendingPathNodeCounts.all { it >= 0 } && consumedPathNodeCounts.all { it >= 0 }) {
            "Accepted path node counts must remain nonnegative"
        }
    }

    fun snapshotDispatchWindow(): NavigationRequestAudit =
        if (qBeforeDispatch == singleNodePathCount && consumedPathNodeCounts.isEmpty()) this
        else copy(qBeforeDispatch = singleNodePathCount, consumedPathNodeCounts = emptyList())

    fun recordLogicalTarget(target: Position): NavigationRequestAudit {
        val x = target.x.toFloat()
        val y = target.y.toFloat()
        require(x.isFinite() && y.isFinite()) { "Logical movement target must remain finite" }
        val sameTarget = logicalRequestX != null && logicalRequestY != null &&
            logicalRequestX == x && logicalRequestY == y
        val nextSingle = if (sameTarget) singleNodePathCount else 0
        val nextPending = if (sameTarget) pendingPathNodeCounts else emptyList()
        if (nextSingle == singleNodePathCount &&
            logicalRequestX == x &&
            logicalRequestY == y &&
            nextPending === pendingPathNodeCounts
        ) {
            return this
        }
        return copy(
            singleNodePathCount = nextSingle,
            logicalRequestX = x,
            logicalRequestY = y,
            pendingPathNodeCounts = nextPending,
        )
    }

    fun recordAdoptedPath(logicalTarget: Position, nodeCount: Int): NavigationRequestAudit {
        val base = recordLogicalTarget(logicalTarget)
        val combined = ArrayList<Int>(base.pendingPathNodeCounts.size + 1)
        combined.addAll(base.pendingPathNodeCounts)
        combined.add(nodeCount)
        return base.copy(pendingPathNodeCounts = Collections.unmodifiableList(combined))
    }

    fun resetAccepted(): NavigationRequestAudit {
        if (singleNodePathCount == 0.toByte() &&
            logicalRequestX == null &&
            logicalRequestY == null &&
            pendingPathNodeCounts.isEmpty() &&
            consumedPathNodeCounts.isEmpty()
        ) {
            return this
        }
        return copy(
            singleNodePathCount = 0,
            logicalRequestX = null,
            logicalRequestY = null,
            pendingPathNodeCounts = emptyList(),
            consumedPathNodeCounts = emptyList(),
        )
    }

    fun finishMovementStep(movementRequested: Boolean): NavigationRequestAudit {
        if (!movementRequested) {
            return resetAccepted()
        }
        val consumed = pendingPathNodeCounts
        if (consumed.isEmpty() && consumedPathNodeCounts.isEmpty()) return this
        var nextSingle = singleNodePathCount
        for (count in consumed) {
            if (count == 1) nextSingle = (nextSingle + 1).toByte()
        }
        return copy(
            singleNodePathCount = nextSingle,
            pendingPathNodeCounts = emptyList(),
            consumedPathNodeCounts = consumed,
        )
    }

    companion object {
        val EMPTY = NavigationRequestAudit()
    }
}

/**
 * Bounded local reactive K-Turn state for `canTurnInPlace == false` units whose forward
 * minimum-radius turn arc is blocked in a narrow bay, dock, or canyon (ADR-018 / SPEC §4.2.2).
 *
 * Strictly bounded to at most 2 gear reversals per trap region (`trapOrigin`) so units never
 * oscillate infinitely in sealed cul-de-sacs, with zero global multi-dimensional A* state growth.
 */
internal data class ReactiveKTurnState(
    val trapOrigin: Position,
    val gearReversalsUsed: Int,
    val reversingPhase: Boolean,
    val phaseStartPos: Position,
    val phaseStartHeading: Double,
    val reverseDistanceGoal: Double,
    val turnSign: Double,
    val phaseTicks: Int = 0,
    val stalledTicks: Int = 0,
    val cooldownUntilStep: Long = 0L,
    val terrainBlockedInPhase: Boolean = false,
    val dynamicRefundsRemaining: Int = 2,
)

/**
 * Immutable navigation & movement-orchestration state for a [MutableUnit].
 *
 * Consolidates all route, maneuver, passage, unified terminal landing ([LandingMember]),
 * orthogonal [MotionContract], and [NavigationRequestAudit] fields into a single immutable
 * value object so [StepState.fork] shares the reference in O(1) and all mutations occur
 * through semantic atomic transitions.
 */
internal data class UnitNavigationState(
    val moveTarget: Position? = null,
    val motionContract: MotionContract? = null,
    val nearestMoveTarget: Position? = null,
    val nearestMoveIsGroup: Boolean = false,
    val moveArrival: MoveArrival? = null,
    val pathPoints: List<Position> = emptyList(),
    val originMoveId: String? = null,
    val originAtStep: Long? = null,
    val lastPlannedKnowledgeRevision: Long = -1L,
    val lastPlannedBuildingRevision: Long = -1L,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var nearTargetTime: Double = 0.0,
    val routeContinuation: RouteContinuation? = null,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var stalledRouteTicks: Long = 0L,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var hardContactLimitedTicks: Long = 0L,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var routeTranslationClipped: Boolean = false,
    val followsManeuverRoute: Boolean = false,
    val maneuverTurnWaypoint: Position? = null,
    val lastManeuverContactRepair: Long? = null,
    val routeOccupantIds: List<String> = emptyList(),
    val passageEntry: PassageEntry? = null,
    val landingMember: LandingMember? = null,
    val indexedLandingBody: LandingOccupancy.IndexedBody? = null,
    val adoptedRouteRevision: Long = 0L,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var terrainCorrectionTime: Double = 0.0,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var terrainClearSteps: Int = 0,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var terrainOnlyStall: Boolean = false,
    val optimisticSteerTarget: Position? = null,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var cohortEscortYielding: Boolean = false,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var repairBackoffStep: Long = 0L,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var repairConsecutiveFailures: Int = 0,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var progressAnchorPos: Position? = null,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var progressAnchorStep: Long = -1L,
    val kTurnState: ReactiveKTurnState? = null,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var forwardArcBlockedTicks: Int = 0,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var directReverseBlocked: Boolean = false,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var directReverseStallTicks: Int = 0,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var directReverseGearCooldownUntilStep: Long = 0L,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var consecutiveContactRollbacks: Int = 0,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var startFloorBackoffUntilStep: Long = 0L,
    @set:Deprecated(DIRECT_MUTATION_MSG, level = DeprecationLevel.ERROR)
    var flowBypassActive: Boolean = false,
    val requestAudit: NavigationRequestAudit = NavigationRequestAudit.EMPTY,
) {
    /**
     * Step-epoch COW ownership guard (`ENG-P027-003`): defaults to [SHARED_EPOCH] (`-1L`) on
     * [EMPTY] and every newly copied instance, and is invalidated via [markShared] on every
     * [MutableUnit.forkCopy]. Hot scalar counters mutate in-place ONLY when
     * `ownerEpoch == unit.copyEpoch && ownerUnit === unit`, eliminating per-substep
     * `data class.copy()` churn while preserving strict bidirectional `forkCopy` / `.copy()` /
     * rollback isolation.
     */
    private var ownerEpoch: Long = SHARED_EPOCH
    private var ownerUnit: MutableUnit? = null

    internal fun markShared() {
        ownerEpoch = SHARED_EPOCH
        ownerUnit = null
    }

    internal fun isOwnedBy(unit: MutableUnit): Boolean =
        ownerEpoch == unit.copyEpoch && ownerUnit === unit

    internal fun cloneForUnit(unit: MutableUnit): UnitNavigationState =
        copy().also {
            it.ownerEpoch = unit.copyEpoch
            it.ownerUnit = unit
        }

    /**
     * Zero-allocation controlled write handle passed exclusively to [MutableUnit.mutateNavHot]
     * after COW ownership is verified, making direct external writes to hot `var` fields a
     * compile-time error so [EMPTY] and shared snapshots cannot be accidentally mutated.
     */
    @JvmInline
    @Suppress("DEPRECATION_ERROR")
    internal value class HotEditor internal constructor(private val state: UnitNavigationState) {
        var nearTargetTime: Double
            get() = state.nearTargetTime
            set(value) { state.nearTargetTime = value }
        var stalledRouteTicks: Long
            get() = state.stalledRouteTicks
            set(value) { state.stalledRouteTicks = value }
        var hardContactLimitedTicks: Long
            get() = state.hardContactLimitedTicks
            set(value) { state.hardContactLimitedTicks = value }
        var routeTranslationClipped: Boolean
            get() = state.routeTranslationClipped
            set(value) { state.routeTranslationClipped = value }
        var terrainCorrectionTime: Double
            get() = state.terrainCorrectionTime
            set(value) { state.terrainCorrectionTime = value }
        var terrainClearSteps: Int
            get() = state.terrainClearSteps
            set(value) { state.terrainClearSteps = value }
        var terrainOnlyStall: Boolean
            get() = state.terrainOnlyStall
            set(value) { state.terrainOnlyStall = value }
        var cohortEscortYielding: Boolean
            get() = state.cohortEscortYielding
            set(value) { state.cohortEscortYielding = value }
        var repairBackoffStep: Long
            get() = state.repairBackoffStep
            set(value) { state.repairBackoffStep = value }
        var repairConsecutiveFailures: Int
            get() = state.repairConsecutiveFailures
            set(value) { state.repairConsecutiveFailures = value }
        var progressAnchorPos: Position?
            get() = state.progressAnchorPos
            set(value) { state.progressAnchorPos = value }
        var progressAnchorStep: Long
            get() = state.progressAnchorStep
            set(value) { state.progressAnchorStep = value }
        var forwardArcBlockedTicks: Int
            get() = state.forwardArcBlockedTicks
            set(value) { state.forwardArcBlockedTicks = value }
        var directReverseBlocked: Boolean
            get() = state.directReverseBlocked
            set(value) { state.directReverseBlocked = value }
        var directReverseStallTicks: Int
            get() = state.directReverseStallTicks
            set(value) { state.directReverseStallTicks = value }
        var directReverseGearCooldownUntilStep: Long
            get() = state.directReverseGearCooldownUntilStep
            set(value) { state.directReverseGearCooldownUntilStep = value }
        var consecutiveContactRollbacks: Int
            get() = state.consecutiveContactRollbacks
            set(value) { state.consecutiveContactRollbacks = value }
        var startFloorBackoffUntilStep: Long
            get() = state.startFloorBackoffUntilStep
            set(value) { state.startFloorBackoffUntilStep = value }
        var flowBypassActive: Boolean
            get() = state.flowBypassActive
            set(value) { state.flowBypassActive = value }
    }
    fun withPathPoints(points: List<Position>): UnitNavigationState =
        copy(pathPoints = immutableList(points))

    fun rejoinFlow(): UnitNavigationState = copy(
        pathPoints = moveTarget?.let { listOf(it) } ?: immutableList(pathPoints),
        flowBypassActive = false,
    )

    fun withRouteOccupantIds(ids: List<String>): UnitNavigationState =
        copy(routeOccupantIds = immutableList(ids))

    fun withMoveTarget(
        target: Position?,
        contract: MotionContract? = if (target == null) null else (motionContract?.withAnchor(target) ?: MotionContract.pointMove(target)),
    ): UnitNavigationState = copy(moveTarget = target, motionContract = contract)

    fun withMotionContract(contract: MotionContract?): UnitNavigationState =
        if (motionContract == contract) this else copy(motionContract = contract)

    fun withMoveArrival(arrival: MoveArrival?): UnitNavigationState =
        if (moveArrival == arrival) this else copy(moveArrival = arrival)

    fun withOptimisticSteerTarget(target: Position?): UnitNavigationState =
        if (optimisticSteerTarget == target) this else copy(optimisticSteerTarget = target)

    fun withPassageEntry(entry: PassageEntry?): UnitNavigationState =
        if (passageEntry == entry) this else copy(passageEntry = entry)

    fun withIndexedLandingBody(indexed: LandingOccupancy.IndexedBody?): UnitNavigationState =
        if (indexedLandingBody === indexed) this else copy(indexedLandingBody = indexed)

    fun withRouteContinuation(continuation: RouteContinuation?): UnitNavigationState =
        if (routeContinuation == continuation) this else copy(routeContinuation = continuation)

    fun withNearTargetTime(time: Double): UnitNavigationState =
        if (nearTargetTime == time) this else copy(nearTargetTime = time)

    fun withStalledRouteTicks(ticks: Long): UnitNavigationState =
        if (stalledRouteTicks == ticks) this else copy(stalledRouteTicks = ticks)

    fun withHardContactLimitedTicks(ticks: Long): UnitNavigationState =
        if (hardContactLimitedTicks == ticks) this else copy(hardContactLimitedTicks = ticks)

    fun withFollowsManeuverRoute(enabled: Boolean): UnitNavigationState =
        if (followsManeuverRoute == enabled) this else copy(followsManeuverRoute = enabled)

    fun withManeuverTurnWaypoint(waypoint: Position?): UnitNavigationState =
        if (maneuverTurnWaypoint == waypoint) this else copy(maneuverTurnWaypoint = waypoint)

    fun withLastManeuverContactRepair(step: Long?): UnitNavigationState =
        if (lastManeuverContactRepair == step) this else copy(lastManeuverContactRepair = step)

    fun withTerrainHistory(correctionTime: Double, clearSteps: Int = terrainClearSteps, terrainOnly: Boolean = terrainOnlyStall): UnitNavigationState =
        copy(terrainCorrectionTime = correctionTime, terrainClearSteps = clearSteps, terrainOnlyStall = terrainOnly)

    fun withLandingMember(value: LandingMember?): UnitNavigationState =
        if (landingMember == value) this else copy(landingMember = value)

    /** Atomically binds command origin, target, unified landing membership, and orthogonal [MotionContract] prior to route adoption. */
    fun bindCommandTarget(
        target: Position,
        originMoveId: String? = this.originMoveId,
        originAtStep: Long? = this.originAtStep,
        contract: MotionContract,
        followsManeuverRoute: Boolean = this.followsManeuverRoute,
        nearestMoveTarget: Position? = this.nearestMoveTarget,
        nearestMoveIsGroup: Boolean = this.nearestMoveIsGroup,
        nearTargetTime: Double = this.nearTargetTime,
        lastManeuverContactRepair: Long? = this.lastManeuverContactRepair,
        landingMember: LandingMember? = this.landingMember,
    ): UnitNavigationState {
        val freshOrigin = originMoveId != this.originMoveId
        val nextKTurn = if (freshOrigin) null else kTurnState
        return copy(
            moveTarget = target,
            motionContract = contract,
            originMoveId = originMoveId,
            originAtStep = originAtStep,
            followsManeuverRoute = followsManeuverRoute,
            nearestMoveTarget = nearestMoveTarget,
            nearestMoveIsGroup = nearestMoveIsGroup,
            nearTargetTime = nearTargetTime,
            lastManeuverContactRepair = lastManeuverContactRepair,
            landingMember = landingMember,
            kTurnState = nextKTurn,
            forwardArcBlockedTicks = if (freshOrigin) 0 else forwardArcBlockedTicks,
            directReverseBlocked = if (freshOrigin) false else directReverseBlocked,
            directReverseStallTicks = if (freshOrigin) 0 else directReverseStallTicks,
            directReverseGearCooldownUntilStep = if (freshOrigin) 0L else directReverseGearCooldownUntilStep,
            consecutiveContactRollbacks = if (freshOrigin) 0 else consecutiveContactRollbacks,
            startFloorBackoffUntilStep = if (freshOrigin) 0L else startFloorBackoffUntilStep,
            flowBypassActive = if (freshOrigin) false else flowBypassActive,
        )
    }

    /** Clears command origin, route-repair counters, motion contract, and unified landing membership atomically. */
    fun clearMoveOrigin(): UnitNavigationState = copy(
        motionContract = null,
        nearestMoveTarget = null,
        nearestMoveIsGroup = false,
        originMoveId = null,
        originAtStep = null,
        landingMember = null,
        lastPlannedKnowledgeRevision = -1L,
        lastPlannedBuildingRevision = -1L,
        nearTargetTime = 0.0,
        routeContinuation = null,
        stalledRouteTicks = 0L,
        hardContactLimitedTicks = 0L,
        routeTranslationClipped = false,
        followsManeuverRoute = false,
        maneuverTurnWaypoint = null,
        lastManeuverContactRepair = null,
        routeOccupantIds = emptyList(),
        terrainOnlyStall = false,
        optimisticSteerTarget = null,
        cohortEscortYielding = false,
        repairBackoffStep = 0L,
        repairConsecutiveFailures = 0,
        progressAnchorPos = null,
        progressAnchorStep = -1L,
        kTurnState = null,
        forwardArcBlockedTicks = 0,
        directReverseBlocked = false,
        directReverseStallTicks = 0,
        directReverseGearCooldownUntilStep = 0L,
        consecutiveContactRollbacks = 0,
        startFloorBackoffUntilStep = 0L,
        flowBypassActive = false,
    )

    /** Pauses the physical route while keeping arrival history, terrain correction state, and request audit. */
    fun pauseRoute(): UnitNavigationState = clearMoveOrigin().copy(
        moveTarget = null,
        pathPoints = emptyList(),
        passageEntry = null,
    )

    /** Ends the active command route and resets accepted path-node audit counters atomically. */
    fun cancelRoute(): UnitNavigationState =
        pauseRoute().copy(requestAudit = requestAudit.resetAccepted())

    /** Adopts a freshly planned or repaired immutable waypoint list atomically (without touching requestAudit). */
    fun adoptRoute(
        points: List<Position>,
        knowledgeRevision: Long,
        buildingRevision: Long = -1L,
        occupantIds: List<String> = emptyList(),
        repairReset: Boolean = false,
    ): UnitNavigationState = copy(
        adoptedRouteRevision = adoptedRouteRevision + 1L,
        pathPoints = immutableList(points),
        routeContinuation = null,
        stalledRouteTicks = 0L,
        hardContactLimitedTicks = 0L,
        routeTranslationClipped = false,
        maneuverTurnWaypoint = null,
        routeOccupantIds = immutableList(occupantIds),
        lastPlannedKnowledgeRevision = knowledgeRevision,
        lastPlannedBuildingRevision = buildingRevision,
        optimisticSteerTarget = null,
        repairBackoffStep = if (repairReset) 0L else repairBackoffStep,
        repairConsecutiveFailures = if (repairReset) 0 else repairConsecutiveFailures,
        progressAnchorPos = null,
        progressAnchorStep = -1L,
    )

    /** Adopts a route AND records the logical acceptance in [requestAudit] in one atomic transition. */
    fun adoptTrackedRoute(
        points: List<Position>,
        logicalTarget: Position,
        knowledgeRevision: Long,
        buildingRevision: Long = -1L,
        occupantIds: List<String> = emptyList(),
        repairReset: Boolean = false,
    ): UnitNavigationState = adoptRoute(
        points = points,
        knowledgeRevision = knowledgeRevision,
        buildingRevision = buildingRevision,
        occupantIds = occupantIds,
        repairReset = repairReset,
    ).copy(
        requestAudit = requestAudit.recordAdoptedPath(logicalTarget, points.size),
    )

    /**
     * Splices the terminal waypoint in O(1) when tracking a moving target with clear line-of-sight
     * from the preceding waypoint/unit position, without triggering a full A* replan or node-acceptance increment.
     */
    fun spliceTailTarget(newDestination: Position): UnitNavigationState {
        if (pathPoints.isEmpty()) return this
        val nextPoints = if (pathPoints.size == 1) {
            Collections.singletonList(newDestination)
        } else {
            val updated = ArrayList<Position>(pathPoints.size)
            for (i in 0 until pathPoints.lastIndex) updated.add(pathPoints[i])
            updated.add(newDestination)
            Collections.unmodifiableList(updated)
        }
        return copy(
            moveTarget = newDestination,
            motionContract = motionContract?.withAnchor(newDestination),
            pathPoints = nextPoints,
            nearTargetTime = 0.0,
        )
    }

    /** Pops the front waypoint when a leg completes or hands off. */
    fun popFrontWaypoint(
        clearLocalSegment: Boolean = false,
        maneuverTurnWaypoint: Position? = this.maneuverTurnWaypoint,
    ): UnitNavigationState {
        if (pathPoints.isEmpty()) return this
        val remaining = if (pathPoints.size == 1) emptyList() else immutableList(pathPoints.subList(1, pathPoints.size))
        val nextFlowBypass = flowBypassActive && remaining.size > 1
        return if (clearLocalSegment) {
            copy(
                pathPoints = remaining,
                routeContinuation = null,
                maneuverTurnWaypoint = maneuverTurnWaypoint,
                flowBypassActive = nextFlowBypass,
            )
        } else {
            copy(
                pathPoints = remaining,
                maneuverTurnWaypoint = maneuverTurnWaypoint,
                flowBypassActive = nextFlowBypass,
            )
        }
    }

    /** Prepends bypass or bend waypoints in front of the current route and resets local segment state. */
    fun prependWaypoints(prefix: List<Position>, resetLocalSegment: Boolean = true): UnitNavigationState {
        if (prefix.isEmpty()) return this
        val combined = ArrayList<Position>(prefix.size + pathPoints.size)
        combined.addAll(prefix)
        combined.addAll(pathPoints)
        val frozen = Collections.unmodifiableList(combined)
        return if (resetLocalSegment) {
            copy(
                pathPoints = frozen,
                routeContinuation = null,
            )
        } else {
            copy(pathPoints = frozen)
        }
    }

    /** Replaces the front waypoint (e.g. rejoining a forward point on the active leg after a push). */
    fun replaceFrontWaypoint(point: Position, resetLocalSegment: Boolean = true): UnitNavigationState {
        if (pathPoints.isEmpty()) return this
        val next = ArrayList<Position>(pathPoints.size)
        next.add(point)
        for (i in 1 until pathPoints.size) next.add(pathPoints[i])
        val frozen = Collections.unmodifiableList(next)
        return if (resetLocalSegment) {
            copy(
                pathPoints = frozen,
                routeContinuation = null,
            )
        } else {
            copy(pathPoints = frozen)
        }
    }

    /** Transitions atomically to an arrived/parked state while preserving arrival metadata. */
    fun markArrived(
        parkedLanding: LandingMember?,
        arrival: MoveArrival?,
    ): UnitNavigationState = pauseRoute().copy(
        landingMember = parkedLanding,
        moveArrival = arrival ?: moveArrival,
    )

    fun recordRepairBackoff(backoffUntilStep: Long, nextConsecutiveFailures: Int): UnitNavigationState =
        copy(
            repairBackoffStep = backoffUntilStep,
            repairConsecutiveFailures = nextConsecutiveFailures,
        )

    fun withCohortEscortYielding(yielding: Boolean): UnitNavigationState =
        if (cohortEscortYielding == yielding) this else copy(cohortEscortYielding = yielding)

    companion object {
        private const val DIRECT_MUTATION_MSG =
            "Do not mutate UnitNavigationState hot fields directly; use MutableUnit.mutateNavHot { ... }."
        internal const val SHARED_EPOCH: Long = -1L
        val EMPTY = UnitNavigationState()

        private fun <T> immutableList(items: List<T>): List<T> =
            if (items.isEmpty()) emptyList() else Collections.unmodifiableList(ArrayList(items))
    }
}

/**
 * Mutates hot per-step scalar counters in [MutableUnit.nav] in-place when already owned by
 * this unit's current `copyEpoch`, cloning once per step via COW otherwise.
 */
internal inline fun MutableUnit.mutateNavHot(mutate: (UnitNavigationState.HotEditor) -> Unit) {
    val cur = nav
    val owned = if (cur.isOwnedBy(this)) {
        cur
    } else {
        cur.cloneForUnit(this).also { nav = it }
    }
    mutate(UnitNavigationState.HotEditor(owned))
}
