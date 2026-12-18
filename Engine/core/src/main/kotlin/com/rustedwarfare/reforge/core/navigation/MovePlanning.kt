package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.MoveAction

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import java.util.Collections


/** The ordinary order queue and all tactical route searches belong to the same budgeted candidate transaction. */
internal class MovePlanning {
    internal class Order(
        val action: MoveAction,
        val repair: ManeuverRepair? = null,
        var requestKey: Any = Any(),
        var fastLaneEligible: Boolean = false,
    )

    internal class TacticalJob(
        var request: TacticalRouteRequest,
        var search: ExactPathSearch,
        var cache: PathClearanceCache,
        var searchNanos: Long = 0L,
    ) {
        fun fork(rollback: PathSearchRollback): TacticalJob = TacticalJob(
            request = request,
            search = search.fork(rollback),
            cache = cache.fork(),
            searchNanos = searchNanos,
        )

        fun advance(budget: PathWorkBudget): Int {
            if (search.finished || budget.exhausted) return 0
            val usedBefore = budget.used
            val t0 = if (request.collectDiagnostics) System.nanoTime() else 0L
            search.advance(budget, cache)
            if (request.collectDiagnostics) {
                searchNanos += (System.nanoTime() - t0).coerceAtLeast(0L)
            }
            return budget.used - usedBefore
        }
    }

    companion object {
        internal const val FAST_LANE_MAX_SQUAD_SIZE: Int = 5
        internal const val P2_REPAIR_MAX_SHARE_NUMERATOR: Int = 3
        internal const val P2_REPAIR_MAX_SHARE_DENOMINATOR: Int = 4
    }

    private fun repairShare(limit: Int): Int =
        maxOf(8, limit * P2_REPAIR_MAX_SHARE_NUMERATOR / P2_REPAIR_MAX_SHARE_DENOMINATOR)

    private val p0FastLane = linkedSetOf<Order>()
    private val p0Ordinary = linkedSetOf<Order>()
    private val p2Repairs = linkedSetOf<Order>()
    private val optionalRejoins = linkedSetOf<Order>()
    private val byMember = HashMap<String, Order>()
    internal val workByOrder = HashMap<Order, MovePlanningWork>()
    internal val tacticalJobs = LinkedHashMap<String, TacticalJob>()
    internal var sharedFrontierPool = ArrayDeque<PrimitiveGridFrontier>(2)
    internal var sharedRectangleChecks = PathClearanceCache.RectangleChecks()
    private var activeRollback: PathSearchRollback? = null

    private fun queueFor(order: Order): LinkedHashSet<Order> = when {
        order.repair == ManeuverRepair.SHORE_REJOIN -> optionalRejoins
        order.repair != null -> p2Repairs
        isFastLanePlayerOrder(order) -> p0FastLane
        else -> p0Ordinary
    }

    private fun isFastLanePlayerOrder(order: Order): Boolean {
        if (order.repair != null) return false
        return order.fastLaneEligible
    }

    internal fun allOrdersSequence(): Sequence<Order> =
        p0FastLane.asSequence() + p0Ordinary.asSequence() + p2Repairs.asSequence() + optionalRejoins.asSequence()

    fun fork(rollback: PathSearchRollback): MovePlanning = MovePlanning().also { pending ->
        pending.sharedFrontierPool = sharedFrontierPool
        pending.sharedRectangleChecks = sharedRectangleChecks
        pending.activeRollback = rollback
        for (order in allOrdersSequence()) {
            pending.add(order)
            workByOrder[order]?.let { pending.workByOrder[order] = it.fork(rollback) }
        }
        for ((unitId, job) in tacticalJobs) {
            pending.tacticalJobs[unitId] = job.fork(rollback)
        }
    }

    fun enqueue(action: MoveAction, selectionSize: Int = 1) {
        val prior = byMember[action.unitId]
        val reusable = prior?.takeIf { old ->
            old.repair == null && old.action.sameMoveRequest(action)
        }?.let(workByOrder::get)
        cancel(action.unitId)
        val fastLane = selectionSize <= FAST_LANE_MAX_SQUAD_SIZE
        val order = Order(action, fastLaneEligible = fastLane)
        add(order)
        if (reusable != null) workByOrder[order] = reusable
    }

    fun cancel(unitId: String) {
        tacticalJobs.remove(unitId)
        val order = byMember.remove(unitId) ?: return
        workByOrder.remove(order)
        p0FastLane.remove(order)
        p0Ordinary.remove(order)
        p2Repairs.remove(order)
        optionalRejoins.remove(order)
    }

    fun repair(action: MoveAction, reason: ManeuverRepair) {
        val existing = byMember[action.unitId]
        if (existing != null && (existing.repair == null || existing.repair >= reason)) return
        cancel(action.unitId)
        add(Order(action, reason))
    }

    internal fun add(order: Order) {
        queueFor(order).add(order)
        byMember[order.action.unitId] = order
    }

    fun pending(unitId: String): Boolean = unitId in byMember || unitId in tacticalJobs
    fun hasPendingTactical(unitId: String): Boolean = unitId in tacticalJobs
    fun repairing(unitId: String): Boolean = byMember[unitId]?.repair != null || tacticalJobs[unitId]?.request?.isRepair == true
    fun holdsManeuverRoute(unitId: String): Boolean = byMember[unitId]?.repair?.let { it != ManeuverRepair.SHORE_REJOIN } == true

    fun hasPendingFastLaneOrders(): Boolean = p0FastLane.isNotEmpty()

    fun hasPendingPlayerOrders(): Boolean =
        p0FastLane.isNotEmpty() || p0Ordinary.isNotEmpty() || tacticalJobs.values.any { !it.request.isRepair && !it.search.finished }

    fun hasPendingRepairs(): Boolean =
        p2Repairs.isNotEmpty() || optionalRejoins.isNotEmpty() || tacticalJobs.values.any { it.request.isRepair && !it.search.finished }

    fun completedRepairTacticalRequests(): List<TacticalRouteRequest> =
        tacticalJobs.values.filter { it.request.isRepair && it.search.finished }.map { it.request }

    fun advance(
        pathPolicy: ClearanceAStarPolicy,
        budget: PathWorkBudget,
        snapshot: (MoveAction, ManeuverRepair?) -> MovePlanningInput,
        publish: (MovePlanningMember, ManeuverRepair?, List<String>, PlannedMove) -> Unit,
        samples: MutableList<PlanningWorkSlice>? = null,
        liveUnitCount: () -> Int = { error("Missing shore snapshot size") },
        executionStep: Long = 0,
        p1FlowWork: ((PathWorkBudget) -> Unit)? = null,
        rotateQueues: Boolean = true,
        p2BudgetAlreadyUsed: Int = 0,
    ): Int {
        // Rotate active heads inside same-tier queues between simulation steps for fair time-slicing.
        // Only rotate multi-order repair queues (P2) between steps so stale/stuck repairs never starve peers;
        // preserve deterministic FIFO arrival order for fresh player orders in p0Ordinary so corridor warming
        // and multi-unit order publication stay reproducible.
        if (rotateQueues) {
            if (p2Repairs.size > 1) {
                val front = p2Repairs.first()
                if (front in workByOrder) {
                    p2Repairs.remove(front)
                    p2Repairs.add(front)
                }
            }
        }
        // A newly invalidated route cannot be followed while its repair waits. Once the
        // head search has already received a step, share the existing cap with that
        // repair instead of letting the same search exhaust every subsequent step.
        val head = p0FastLane.firstOrNull() ?: p0Ordinary.firstOrNull()
        val continuing = if (head != null) head in workByOrder else
            tacticalJobs.values.any { !it.request.isRepair && !it.search.finished }
        val competing = continuing && p2Repairs.any { it.repair == ManeuverRepair.KNOWLEDGE }
        val stepP2Cap = if (competing || p1FlowWork != null || optionalRejoins.isNotEmpty()) {
            repairShare(budget.limit)
        } else budget.limit
        val remainingP2Cap = (stepP2Cap - p2BudgetAlreadyUsed).coerceAtLeast(0)
        // Landings may already have spent part of this step. Split only what remains.
        val reserved = if (competing) minOf(remainingP2Cap, repairShare(budget.remaining)) else 0
        val priority = if (reserved > 0 && budget.remaining - reserved >= 8) {
            PathWorkBudget(budget.remaining - reserved)
        } else budget

        processQueue(p0FastLane, pathPolicy, priority, snapshot, publish, samples, liveUnitCount, executionStep)
        if (!priority.exhausted) {
            processQueue(p0Ordinary, pathPolicy, priority, snapshot, publish, samples, liveUnitCount, executionStep)
        }
        advanceSuspendedTactical(isRepair = false, budget = priority, samples = samples)
        if (priority !== budget) check(budget.take(priority.used))
        if (budget.exhausted) return 0

        // Tier 1: Shared flow-field build / dirty-chunk refresh slot (hook ready for ENG-P016-008).
        if (p1FlowWork != null && !budget.exhausted) {
            p1FlowWork(budget)
            if (budget.exhausted) return 0
        }

        // Tier 2: Background repairs (fair round-robin within tier, strictly isolated budget cap).
        val p2SubBudget = PathWorkBudget(minOf(budget.remaining, remainingP2Cap))
        val p2UsedBefore = p2SubBudget.used
        processQueue(
            p2Repairs, pathPolicy, p2SubBudget, snapshot, publish, samples, liveUnitCount, executionStep,
        )
        if (!p2SubBudget.exhausted) {
            advanceSuspendedTactical(isRepair = true, budget = p2SubBudget, samples = samples)
        }
        val p2Consumed = p2SubBudget.used - p2UsedBefore
        if (p2Consumed > 0) budget.take(p2Consumed)
        if (budget.exhausted) return p2Consumed

        // Optional lowest-priority shore rejoins.
        processQueue(optionalRejoins, pathPolicy, budget, snapshot, publish, samples, liveUnitCount, executionStep)
        return p2Consumed
    }

    private fun advanceSuspendedTactical(
        isRepair: Boolean,
        budget: PathWorkBudget,
        samples: MutableList<PlanningWorkSlice>?,
    ) {
        if (tacticalJobs.isEmpty() || budget.exhausted) return
        // Fair round-robin: rotate head if multi-entry unfinished jobs exist
        val matchingKeys = tacticalJobs.entries
            .filter { it.value.request.isRepair == isRepair && !it.value.search.finished }
            .map { it.key }
        for (unitId in matchingKeys) {
            if (budget.exhausted) break
            val job = tacticalJobs[unitId] ?: continue
            val consumed = job.advance(budget)
            if (consumed > 0) {
                samples?.add(
                    PlanningWorkSlice(
                        Collections.singletonList(unitId),
                        job.request.reason,
                        consumed,
                        job.search.finished,
                        false,
                    ),
                )
            }
        }
    }

    fun resolveTactical(
        request: TacticalRouteRequest,
        pathPolicy: ClearanceAStarPolicy,
        budget: PathWorkBudget,
        samples: MutableList<PlanningWorkSlice>? = null,
    ): TacticalRouteResolution {
        val existing = tacticalJobs[request.unitId]
        val job = if (existing != null && canReuseTacticalJob(existing.request, request, existing.search.finished)) {
            existing
        } else {
            createTacticalJob(request, pathPolicy).also { tacticalJobs[request.unitId] = it }
        }

        if (!job.search.finished && !budget.exhausted) {
            val consumed = job.advance(budget)
            if (consumed > 0) {
                samples?.add(
                    PlanningWorkSlice(
                        Collections.singletonList(request.unitId),
                        request.reason,
                        consumed,
                        job.search.finished,
                        false,
                    ),
                )
            }
        }

        if (!job.search.finished) {
            return TacticalRouteResolution.Pending
        }

        tacticalJobs.remove(request.unitId)
        val rawPath = job.search.path
            ?: return TacticalRouteResolution.Unreachable(
                counters = job.search.counters,
                preparationNanos = job.request.inputPreparationNanos,
                searchNanos = job.searchNanos,
            )

        val adaptedStart = spliceTacticalStartIfNeeded(job.request, request, rawPath)
        if (adaptedStart == null) {
            // Unit moved significantly across blocked terrain while search was suspended: restart cleanly on next slice
            val restarted = createTacticalJob(request, pathPolicy)
            tacticalJobs[request.unitId] = restarted
            samples?.add(
                PlanningWorkSlice(
                    Collections.singletonList(request.unitId),
                    request.reason,
                    0,
                    completed = false,
                    restarted = true,
                ),
            )
            return TacticalRouteResolution.Pending
        }

        val adaptedEnd = spliceTacticalGoalIfNeeded(job.request, request, adaptedStart)
        if (adaptedEnd == null) {
            val restarted = createTacticalJob(request, pathPolicy)
            tacticalJobs[request.unitId] = restarted
            samples?.add(
                PlanningWorkSlice(
                    Collections.singletonList(request.unitId),
                    request.reason,
                    0,
                    completed = false,
                    restarted = true,
                ),
            )
            return TacticalRouteResolution.Pending
        }

        val withPrefix = if (request.preservedPrefix.isEmpty()) {
            adaptedEnd
        } else {
            val suffix = if (adaptedEnd.firstOrNull() == request.preservedPrefix.last()) adaptedEnd.drop(1) else adaptedEnd
            request.preservedPrefix + suffix
        }
        val finalPoints = if (request.preservedSuffix.isEmpty()) {
            withPrefix
        } else {
            withPrefix + request.preservedSuffix
        }

        return TacticalRouteResolution.Ready(
            points = finalPoints,
            counters = job.search.counters,
            preparationNanos = job.request.inputPreparationNanos,
            searchNanos = job.searchNanos,
            preservedPrefixCount = request.preservedPrefix.size + request.preservedSuffix.size,
        )
    }

    private fun createTacticalJob(
        request: TacticalRouteRequest,
        pathPolicy: ClearanceAStarPolicy,
    ): TacticalJob {
        val counters = if (request.collectDiagnostics) PathSearchCounters() else null
        val cache = PathClearanceCache(
            reuseApproach = false,
            rectangleChecks = sharedRectangleChecks,
            sharedPool = sharedFrontierPool,
        )
        val rawSearch = if (request.targetRange > 0.0) {
            pathPolicy.beginRange(
                request.terrain,
                request.start,
                request.target,
                request.radius,
                request.targetRange,
                request.hull,
                request.occupancy,
                counters,
            )
        } else {
            pathPolicy.beginExact(
                request.terrain,
                request.start,
                request.target,
                request.radius,
                request.hull,
                request.occupancy,
                counters,
            )
        }
        val boundSearch = activeRollback?.let { rawSearch.fork(it) } ?: rawSearch
        return TacticalJob(request = request, search = boundSearch, cache = cache)
    }

    private fun canReuseTacticalJob(
        saved: TacticalRouteRequest,
        live: TacticalRouteRequest,
        finished: Boolean = false,
    ): Boolean {
        if (saved.actionId != live.actionId ||
            saved.reason != live.reason ||
            saved.isRepair != live.isRepair ||
            saved.radius != live.radius ||
            saved.targetRange != live.targetRange ||
            saved.terrain !== live.terrain ||
            saved.occupantIds != live.occupantIds ||
            saved.preservedPrefix != live.preservedPrefix
        ) return false

        val minTile = minOf(live.terrain.tileWidth, live.terrain.tileHeight).toDouble()
        val startOkay = if (saved.start == live.start || (finished && live.isCircleShape)) {
            saved.hull == live.hull || live.isCircleShape
        } else if (live.isCircleShape) {
            val maxDrift = minTile * 2.0
            ScreenPlane.distanceSquared(saved.start, live.start) <= maxDrift * maxDrift ||
                PlanningSegmentClearance.allows(
                    live.terrain, saved.start, live.start, live.radius,
                )
        } else false
        if (!startOkay) return false

        if (saved.target == live.target) return true
        if (live.targetRange > 0.0) {
            val driftSq = ScreenPlane.distanceSquared(saved.target, live.target)
            return driftSq <= minTile * minTile
        }
        // Moving pursuit target hysteresis while multi-step search is in flight:
        // keep in-flight search as long as target stays within 2 tiles of saved goal cell,
        // or within 35% of remaining straight-line distance while crossing distant obstacles
        // (preventing live-lock starvation in large-group 350x350 pursuits; tail is spliced on completion).
        val sc = MapBounds.cell(saved.target.x, live.terrain.tileWidth, live.terrain.widthTiles)
        val sr = MapBounds.cell(saved.target.y, live.terrain.tileHeight, live.terrain.heightTiles)
        val lc = MapBounds.cell(live.target.x, live.terrain.tileWidth, live.terrain.widthTiles)
        val lr = MapBounds.cell(live.target.y, live.terrain.tileHeight, live.terrain.heightTiles)
        if (maxOf(kotlin.math.abs(sc - lc), kotlin.math.abs(sr - lr)) <= 2) return true
        val minBridgeDistSq = (6.0 * minTile) * (6.0 * minTile)
        val remainingDistSq = ScreenPlane.distanceSquared(live.start, live.target)
        return remainingDistSq > minBridgeDistSq &&
            ScreenPlane.distanceSquared(saved.target, live.target) <= 0.12 * remainingDistSq
    }

    private fun spliceTacticalStartIfNeeded(
        saved: TacticalRouteRequest,
        live: TacticalRouteRequest,
        rawPath: List<Position>,
    ): List<Position>? {
        if (saved.start == live.start || rawPath.isEmpty()) return rawPath
        if (!live.isCircleShape) return null
        fun legClear(from: Position, to: Position): Boolean {
            if (!PlanningSegmentClearance.allows(live.terrain, from, to, live.radius)) {
                return false
            }
            val hull = live.hull
            if (hull != null && hull.arrival(HullTerrainGrid.authorized(live.terrain), from, to, hull.heading) == null) {
                return false
            }
            return live.occupancy?.allows(from, to, 0.0, 0.0) != false
        }
        val first = rawPath.first()
        return when {
            legClear(live.start, first) -> rawPath
            rawPath.size > 1 && legClear(live.start, rawPath[1]) -> rawPath.drop(1)
            else -> {
                val mid = Position(
                    (kotlin.math.floor(live.start.x / live.terrain.tileWidth) + 0.5) * live.terrain.tileWidth,
                    (kotlin.math.floor(live.start.y / live.terrain.tileHeight) + 0.5) * live.terrain.tileHeight,
                )
                val bend = listOf(mid, saved.start).firstOrNull { p ->
                    p != live.start && p != first && legClear(live.start, p) && legClear(p, first)
                } ?: return null
                listOf(bend) + rawPath
            }
        }
    }

    private fun spliceTacticalGoalIfNeeded(
        saved: TacticalRouteRequest,
        live: TacticalRouteRequest,
        path: List<Position>,
    ): List<Position>? {
        if (saved.target == live.target || path.isEmpty()) return path
        if (live.targetRange > 0.0) {
            val end = path.last()
            return if (ScreenPlane.distanceSquared(end, live.target) < live.targetRange * live.targetRange) path else null
        }
        val width = live.terrain.widthTiles.toDouble() * live.terrain.tileWidth
        val height = live.terrain.heightTiles.toDouble() * live.terrain.tileHeight
        if (!MapBounds.contains(width, height, live.target, live.radius) ||
            PlanningCenterTerrain.intersects(live.terrain, live.target, live.radius)
        ) return null
        val anchor = if (path.size >= 2) path[path.size - 2] else live.start
        val tailOk = if (live.hull == null) {
            PlanningSegmentClearance.allows(live.terrain, anchor, live.target, live.radius)
        } else {
            live.hull.arrival(HullTerrainGrid.authorized(live.terrain), anchor, live.target, live.hull.heading) != null
        }
        if (tailOk && live.occupancy?.allows(anchor, live.target, 0.0, 0.0) != false) {
            return if (path.size == 1) listOf(live.target) else path.dropLast(1) + live.target
        }
        // If multi-segment detour around obstacle, keep prefix to reach around obstacle first; updateAttackRoute will refine tail near arrival
        return if (path.size >= 2) path else null
    }

    private fun processQueue(
        queue: LinkedHashSet<Order>,
        pathPolicy: ClearanceAStarPolicy,
        budget: PathWorkBudget,
        snapshot: (MoveAction, ManeuverRepair?) -> MovePlanningInput,
        publish: (MovePlanningMember, ManeuverRepair?, List<String>, PlannedMove) -> Unit,
        samples: MutableList<PlanningWorkSlice>?,
        liveUnitCount: () -> Int,
        executionStep: Long,
    ) {
        val queued = queue.iterator()
        while (!budget.exhausted && queued.hasNext()) {
            val order = queued.next()
            val usedBefore = budget.used
            var firstSegment: FirstSegmentDecision? = null
            fun record(completed: Boolean, restarted: Boolean = false) {
                samples?.add(PlanningWorkSlice(Collections.singletonList(order.action.unitId),
                    order.repair?.reason ?: PathSearchReason.USER_MOVE, budget.used - usedBefore, completed, restarted,
                    0, firstSegment))
            }
            var previousWork = workByOrder[order]
            if (previousWork != null && previousWork.requestKey !== order.requestKey) {
                if (!budget.take()) {
                    record(completed = false)
                    return
                }
                val current = snapshot(order.action, order.repair)
                if (!previousWork.rebind(current)) previousWork = MovePlanningWork(current, sharedFrontierPool, sharedRectangleChecks)
                previousWork.requestKey = order.requestKey
                workByOrder[order] = previousWork
            }
            if (previousWork == null && order.repair != null && !budget.take()) {
                record(completed = false)
                return
            }
            val work = previousWork ?: MovePlanningWork(snapshot(order.action, order.repair), sharedFrontierPool, sharedRectangleChecks).also {
                it.requestKey = order.requestKey
            }
            var result = work.advance(pathPolicy, budget)
            if (result == null) {
                record(completed = false)
                workByOrder[order] = work
                return
            }
            var liveInput: MovePlanningInput? = null
            if (previousWork != null && order.repair == ManeuverRepair.SHORE_REJOIN) {
                if (result.isNotEmpty()) {
                    val cost = 8L + 2L * liveUnitCount()
                    if (cost > budget.limit) result = emptyMap()
                    else if (!budget.take(cost.toInt())) {
                        workByOrder[order] = work
                        record(completed = false)
                        return
                    } else if (!work.input.matches(snapshot(order.action, order.repair))) result = emptyMap()
                }
            } else if (previousWork != null) {
                val current = snapshot(order.action, order.repair)
                liveInput = current
                val valid = work.stillValid(current, result)
                val spliced = if (valid) result else work.trySpliceMicroNudge(current, result)
                if (spliced == null) {
                    record(completed = true, restarted = true)
                    workByOrder.remove(order)
                    queued.remove()
                    queue.add(order)
                    return
                }
                if (!valid) {
                    work.adoptSpliced(current, spliced)
                }
                result = spliced
            }
            val member = work.input.members.singleOrNull()
            if ((order.repair == null || order.repair == ManeuverRepair.CONTACT) && member?.body?.landingMember != null) {
                val end = result[member.action.unitId]?.route?.path?.firstOrNull { it != member.start }
                if (end != null) {
                    val live = liveInput ?: work.input
                    val blockers = work.checkFirstSegment(member, end, live.segmentPeers, budget)
                    if (blockers == null) {
                        workByOrder[order] = work
                        queued.remove(); queue.add(order)
                        record(completed = false)
                        return
                    }
                    if (samples != null) firstSegment = FirstSegmentDecision(member.action.actionId, member.action.unitId,
                        member.start, end, blockers.map { it.body.unitId }, if (blockers.isEmpty()) "adopt" else "replan-member")
                    if (blockers.isNotEmpty()) {
                        val retry = MovePlanningWork(live, sharedFrontierPool, sharedRectangleChecks)
                        retry.localObstacles = blockers
                        retry.requestKey = order.requestKey
                        workByOrder[order] = retry
                        queued.remove(); queue.add(order)
                        record(completed = false, restarted = true)
                        return
                    }
                }
            }
            record(completed = true)
            byMember.remove(order.action.unitId)
            workByOrder.remove(order)
            queued.remove()
            for (m in work.input.members) {
                if (order.repair == ManeuverRepair.SHORE_REJOIN && m.action.unitId !in result) continue
                val planned = result[m.action.unitId] ?: PlannedMove(null, null, 0)
                val occupants = if (order.repair == null) emptyList()
                    else work.input.occupants.filter { it.obstructsRoute }.map { it.body.unitId }
                publish(m, order.repair, occupants, planned)
            }
        }
    }

}
