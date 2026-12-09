package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.MutableUnit
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ReferencePropulsion
import com.rustedwarfare.reforge.core.sim.ScreenPlane
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/**
 * Deterministic step-start sharded local-avoidance solver over frozen read-only [NavStepSoA] arrays
 * (`ADR-024 §2.3` / `ENG-P027-006`).
 *
 * Guarantees bit-identical `SolveResult` and world-state SHA-256 between `avoidanceThreads = 1` and any
 * `avoidanceThreads = N > 1`:
 * 1. Main thread freezes [NavStepSoA] and pre-warms all read-only [PlanningTerrain] / `ClearanceField`
 *    instances before fan-out, then packs eligible moving units strictly in ascending `navSlot` order.
 * 2. Contiguous `navSlot` shards are solved concurrently by a bounded daemon worker pool reading only
 *    frozen step-start arrays and per-thread `ThreadLocal<LocomotionModule.Scratch>`.
 * 3. After the synchronous barrier, the main thread consumes results sequentially in ascending step order
 *    only when every scalar and reference input matches bit-for-bit (`Double.toRawBits`); any mid-step
 *    state mutation seamlessly falls back to synchronous solving on the main thread.
 */
internal class DeterministicShardedAvoidanceSolver(
    requestedThreads: Int,
) : AutoCloseable {
    val threadCount: Int = requestedThreads.coerceIn(1, MAX_SOLVER_THREADS)
    private val workerCount: Int = (threadCount - 1).coerceAtLeast(0)
    private val poolId: Int = NEXT_POOL_ID.getAndIncrement()
    private val workerThreads: CopyOnWriteArrayList<Thread> = CopyOnWriteArrayList()
    private val executor: ExecutorService? = if (workerCount > 0) {
        val nextWorkerIdx = AtomicInteger(1)
        val factory = ThreadFactory { runnable ->
            Thread(runnable, "rw-avoid-worker-$poolId-${nextWorkerIdx.getAndIncrement()}").apply {
                isDaemon = true
                workerThreads.add(this)
            }
        }
        Executors.newFixedThreadPool(workerCount, factory)
    } else {
        null
    }

    private val closed: AtomicBoolean = AtomicBoolean(false)

    private class BatchEntry {
        var navSlot: Int = -1
        var unit: MutableUnit? = null
        var terrain: PlanningTerrain? = null
        var movement: MovementProfile? = null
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
            desiredTarget = null
            ignoredContactUnitId = null
            engagementArcCenter = null
            protectedClusterKey = null
            passageEntry = null
            contactLayer = null
            result = null
        }
    }

    private var entries: Array<BatchEntry> = Array(64) { BatchEntry() }
    private var batchCount: Int = 0
    private var slotToEntryIndex: IntArray = IntArray(64) { -1 }
    private var activeSlotCapacity: Int = 0
    private var batchActive: Boolean = false

    var totalPreparedCount: Long = 0L
        private set
    var totalHitCount: Long = 0L
        private set
    var totalMissCount: Long = 0L
        private set
    var totalParallelBatches: Long = 0L
        private set
    var firstMissDiagnostic: String? = null
        private set

    fun preSolveStep(
        host: UnitMovementHost,
        units: List<MutableUnit>,
        map: MapDefinition,
        delta: Double,
        executionStep: Long,
        translations: UnitContact.Translations,
        passageWaiting: Set<String>,
        departureWaiting: Set<String>,
    ) {
        clearStepBuffer()
        if (closed.get() || workerCount <= 0 || !host.trafficSeparationEnabled || delta <= 0.0) return
        if (host.localAvoidancePolicy != null) return
        val cfg = host.kinematicsConfig
        if (!cfg.enableOrca && !cfg.enableSoftSeparation) return

        host.spatialIndex.ensureFrozenReady()
        val soa = host.spatialIndex.soaSnapshot()
        val soaCount = soa.count
        if (soaCount < 2) return
        ensureSlotLookupCapacity(soaCount)

        // Stage 1 (Main Thread): Pre-warm read-only PlanningTerrain + ClearanceField and pack eligible entries.
        var count = 0
        for (i in 0 until units.size) {
            val u = units[i]
            if (!isEligibleForPreSolve(host, u, passageWaiting, departureWaiting)) continue
            val slot = host.spatialIndex.navSlotOf(u.unitId)
            if (slot !in 0 until soaCount) continue
            val movement = UnitLocomotion.movement(u)
            val maxSpeed = translations.maximumSpeed(u, movement)
            if (maxSpeed <= LocomotionModule.EPS) continue
            val target = u.moveTarget ?: continue
            val terrain = host.planningTerrainFor(u, map)
            terrain.clearanceField()

            val entry = prepareDirectFlowEntry(
                host = host,
                unit = u,
                navSlot = slot,
                map = map,
                target = target,
                terrain = terrain,
                movement = movement,
                maximumSpeed = maxSpeed,
                delta = delta,
                executionStep = executionStep,
                entryIndex = count,
            ) ?: continue
            slotToEntryIndex[slot] = count
            count++
        }

        if (count < 2) {
            clearStepBuffer()
            return
        }

        // Order batch entries strictly by ascending `navSlot` so shard boundaries are invariant to input order.
        sortEntriesByNavSlot(count)
        for (i in 0 until count) {
            slotToEntryIndex[entries[i].navSlot] = i
        }
        batchCount = count
        totalPreparedCount += count.toLong()

        // Stage 2 (Worker Pool): Solve contiguous `navSlot` shards concurrently over read-only SoA.
        val shards = min(threadCount, count)
        val pool = executor
        if (pool == null || shards <= 1) {
            solveShardRange(host, 0, count)
        } else {
            totalParallelBatches++
            val latch = CountDownLatch(shards - 1)
            val failure = AtomicReference<Throwable?>(null)
            for (shard in 1 until shards) {
                val start = (shard * count) / shards
                val end = ((shard + 1) * count) / shards
                pool.execute {
                    try {
                        solveShardRange(host, start, end)
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            val shard0End = count / shards
            try {
                solveShardRange(host, 0, shard0End)
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
            var interrupted = false
            while (true) {
                try {
                    latch.await()
                    break
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
            failure.get()?.let { err ->
                clearStepBuffer()
                if (err is RuntimeException) throw err
                if (err is Error) throw err
                throw RuntimeException("Deterministic sharded avoidance worker failed", err)
            }
        }
        batchActive = true
    }

    fun consume(
        host: UnitMovementHost,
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
    ): LocomotionModule.SolveResult? {
        if (!batchActive) return null
        val slot = host.spatialIndex.navSlotOf(unit.unitId)
        if (slot < 0 || slot >= activeSlotCapacity) return null
        val idx = slotToEntryIndex[slot]
        if (idx < 0 || idx >= batchCount) return null
        val entry = entries[idx]
        val currentLayer = UnitContact.layer(unit)
        val matches = entry.unit === unit &&
            entry.terrain === terrain &&
            entry.movement === movement &&
            entry.posXBits == unit.position.x.toRawBits() &&
            entry.posYBits == unit.position.y.toRawBits() &&
            entry.headingBits == unit.heading.toRawBits() &&
            entry.speedBits == unit.speed.toRawBits() &&
            entry.heightBits == unit.height.toRawBits() &&
            entry.contactLayer == currentLayer &&
            entry.lastAvoidHeadingBits == (unit.lastAvoidHeadingDeg?.toRawBits() ?: NO_AVOID_HEADING_BITS) &&
            entry.hardContactLimitedTicks == unit.hardContactLimitedTicks &&
            entry.reversing == unit.reversing &&
            entry.factoryExitPhasing == unit.factoryExitPhasing &&
            entry.passageEntry === unit.passageEntry &&
            entry.targetXBits == desiredTarget.x.toRawBits() &&
            entry.targetYBits == desiredTarget.y.toRawBits() &&
            entry.baseSpeedBits == baseSpeedTarget.toRawBits() &&
            entry.maxSpeedBits == maximumSpeed.toRawBits() &&
            entry.finalPoint == finalPoint &&
            entry.deltaBits == delta.toRawBits() &&
            entry.dockingWeightBits == terminalDockingWeight.toRawBits() &&
            entry.ignoredContactUnitId == ignoredContactUnitId &&
            entry.engagementArcCenter == engagementArcCenter &&
            entry.engagementArcRadiusBits == engagementArcRadius.toRawBits() &&
            entry.protectedClusterKey === protectedClusterKey
        slotToEntryIndex[slot] = -1
        if (matches) {
            totalHitCount++
            return entry.result
        }
        totalMissCount++
        if (firstMissDiagnostic == null) {
            firstMissDiagnostic = buildString {
                append("unit=${unit.unitId}")
                if (entry.terrain !== terrain) append(" TERRAIN")
                if (entry.movement !== movement) append(" MOVEMENT")
                if (entry.posXBits != unit.position.x.toRawBits() || entry.posYBits != unit.position.y.toRawBits()) append(" POS")
                if (entry.headingBits != unit.heading.toRawBits()) append(" HDG")
                if (entry.speedBits != unit.speed.toRawBits()) append(" SPD")
                if (entry.heightBits != unit.height.toRawBits()) append(" HEIGHT")
                if (entry.contactLayer != currentLayer) append(" LAYER")
                if (entry.lastAvoidHeadingBits != (unit.lastAvoidHeadingDeg?.toRawBits() ?: NO_AVOID_HEADING_BITS)) append(" LAST_AVOID")
                if (entry.hardContactLimitedTicks != unit.hardContactLimitedTicks) append(" HARD_TICKS")
                if (entry.reversing != unit.reversing) append(" REV")
                if (entry.targetXBits != desiredTarget.x.toRawBits() || entry.targetYBits != desiredTarget.y.toRawBits()) append(" TARGET(pre=${entry.desiredTarget},act=$desiredTarget)")
                if (entry.baseSpeedBits != baseSpeedTarget.toRawBits()) append(" BASE_SPD(pre=${entry.baseSpeedTarget},act=$baseSpeedTarget)")
                if (entry.maxSpeedBits != maximumSpeed.toRawBits()) append(" MAX_SPD")
                if (entry.finalPoint != finalPoint) append(" FINAL(pre=${entry.finalPoint},act=$finalPoint)")
                if (entry.dockingWeightBits != terminalDockingWeight.toRawBits()) append(" DOCK(pre=${entry.terminalDockingWeight},act=$terminalDockingWeight)")
                if (entry.ignoredContactUnitId != ignoredContactUnitId) append(" IGN(pre=${entry.ignoredContactUnitId},act=$ignoredContactUnitId)")
                if (entry.protectedClusterKey !== protectedClusterKey) append(" CLUSTER")
            }
        }
        return null
    }

    fun clearStepBuffer() {
        for (i in 0 until batchCount) {
            val slot = entries[i].navSlot
            if (slot in 0 until activeSlotCapacity) slotToEntryIndex[slot] = -1
            entries[i].clearRefs()
        }
        batchCount = 0
        batchActive = false
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        clearStepBuffer()
        val pool = executor ?: return
        pool.shutdownNow()
        try {
            pool.awaitTermination(5L, TimeUnit.SECONDS)
            for (worker in workerThreads) {
                if (worker.isAlive) {
                    worker.join(1_000L)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            workerThreads.clear()
        }
    }

    private fun solveShardRange(host: UnitMovementHost, start: Int, end: Int) {
        for (i in start until end) {
            val e = entries[i]
            e.result = LocomotionModule.solveGroundLocomotion(
                host = host,
                unit = checkNotNull(e.unit),
                terrain = checkNotNull(e.terrain),
                movement = checkNotNull(e.movement),
                desiredTarget = checkNotNull(e.desiredTarget),
                baseSpeedTarget = e.baseSpeedTarget,
                maximumSpeed = e.maximumSpeed,
                finalPoint = e.finalPoint,
                delta = e.delta,
                terminalDockingWeight = e.terminalDockingWeight,
                ignoredContactUnitId = e.ignoredContactUnitId,
                engagementArcCenter = e.engagementArcCenter,
                engagementArcRadius = e.engagementArcRadius,
                protectedClusterKey = e.protectedClusterKey,
            )
        }
    }

    private fun isEligibleForPreSolve(
        host: UnitMovementHost,
        u: MutableUnit,
        passageWaiting: Set<String>,
        departureWaiting: Set<String>,
    ): Boolean {
        if (!u.alive || u.carriedBy != null || u.attachment != null) return false
        if (u.exhibitionPedestal || u.immortalTarget || u.exhibitionHoldPosition) return false
        if (u.moveTarget == null || u.followsManeuverRoute || u.birthRemaining > 0f || u.factoryExitPhasing) return false
        if (u.spiderBlink != null || !host.isUnitReadyForMotion(u) || host.isMovementActionLocked(u)) return false
        if (u.unitId in passageWaiting || u.unitId in departureWaiting) return false
        if (u.attackCommand != null || u.primaryCombatTargetId != null || u.productionOrigin != null) return false
        if (u.landingMember?.claimed != null || u.pathPoints.size > 1) return false
        val movement = UnitLocomotion.movement(u)
        if (movement.type == MovementType.AIR || movement.type == MovementType.NONE || movement.slidingMode) return false
        val contract = u.nav.motionContract
        if (contract?.enableLocalAvoidance == false) return false
        if (contract?.goal is MotionGoalGeometry.RangeBand) return false
        if (contract?.traversalMode == TraversalMode.COHORT_ESCORT) return false
        return true
    }

    private fun prepareDirectFlowEntry(
        host: UnitMovementHost,
        unit: MutableUnit,
        navSlot: Int,
        map: MapDefinition,
        target: Position,
        terrain: PlanningTerrain,
        movement: MovementProfile,
        maximumSpeed: Double,
        delta: Double,
        executionStep: Long,
        entryIndex: Int,
    ): BatchEntry? {
        val routeWaypoint = unit.pathPoints.firstOrNull() ?: target
        val guidanceSample = host.navigationGuidance.sampleGuidance(
            host, unit, terrain, routeWaypoint, unit.pathPoints.size <= 1, executionStep,
        )
        if (guidanceSample.waypointIndex > 0) return null
        val plannedAim = guidanceSample.aimPosition
        val steeringTarget = LocomotionModule.alignNarrowMouthReentryAim(unit, plannedAim)
        val reentryAligned = steeringTarget != plannedAim
        val finalPoint = !reentryAligned && guidanceSample.finalApproach
        val d2 = ScreenPlane.distanceSquared(unit.position, steeringTarget)
        val hardR = maxOf(1.0, unit.definition.movementCollision.boundingRadius)
        if (unit.nearestMoveTarget != null && finalPoint && d2 <= (hardR * 2.5) * (hardR * 2.5)) return null
        val pointGoal = unit.nav.motionContract?.goal as? MotionGoalGeometry.Point
        val zeroStopGate = unit.landingMember != null
        val effectiveStopRadius = if (zeroStopGate) 0.0 else host.movementContract.targetRadius
        val terminalDockingWeight = if (finalPoint && unit.nearestMoveTarget != null) {
            ((3.2 * hardR - kotlin.math.sqrt(d2)) / maxOf(1.0, 1.85 * hardR)).coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        val enRouteParallelAim = if (unit.landingMember != null && unit.nearestMoveTarget == null) {
            host.existingLandingSitesFor(unit.landingMember!!.group)?.slenderBerthPlan?.enRouteLaneAim(
                unit, plannedAim, terrain,
            )
        } else {
            null
        }
        val guidedTarget = enRouteParallelAim ?: plannedAim
        val avoidanceTarget = if (enRouteParallelAim == null) {
            LocomotionModule.alignNarrowMouthReentryAim(unit, guidedTarget)
        } else {
            guidedTarget
        }
        val applyFinalStopCurve = finalPoint &&
            (pointGoal?.brakesAtAnchor != false) &&
            unit.landingMember == null
        val distanceOnlyFraction = ReferencePropulsion.targetFraction(
            movement, unit.speed, d2,
            0.0, applyFinalStopCurve, effectiveStopRadius,
        )
        val effectiveBaseSpeed = maximumSpeed * distanceOnlyFraction
        val protectedClusterKey = unit.landingMember?.group

        ensureEntryCapacity(entryIndex + 1)
        val entry = entries[entryIndex]
        entry.navSlot = navSlot
        entry.unit = unit
        entry.terrain = terrain
        entry.movement = movement
        entry.desiredTarget = avoidanceTarget
        entry.baseSpeedTarget = effectiveBaseSpeed
        entry.maximumSpeed = maximumSpeed
        entry.finalPoint = applyFinalStopCurve
        entry.delta = delta
        entry.terminalDockingWeight = terminalDockingWeight
        entry.ignoredContactUnitId = null
        entry.engagementArcCenter = null
        entry.engagementArcRadius = 0.0
        entry.protectedClusterKey = protectedClusterKey

        entry.posXBits = unit.position.x.toRawBits()
        entry.posYBits = unit.position.y.toRawBits()
        entry.headingBits = unit.heading.toRawBits()
        entry.speedBits = unit.speed.toRawBits()
        entry.lastAvoidHeadingBits = unit.lastAvoidHeadingDeg?.toRawBits() ?: NO_AVOID_HEADING_BITS
        entry.hardContactLimitedTicks = unit.hardContactLimitedTicks
        entry.reversing = unit.reversing
        entry.factoryExitPhasing = unit.factoryExitPhasing
        entry.passageEntry = unit.passageEntry
        entry.heightBits = unit.height.toRawBits()
        entry.contactLayer = UnitContact.layer(unit)
        entry.targetXBits = avoidanceTarget.x.toRawBits()
        entry.targetYBits = avoidanceTarget.y.toRawBits()
        entry.baseSpeedBits = effectiveBaseSpeed.toRawBits()
        entry.maxSpeedBits = maximumSpeed.toRawBits()
        entry.deltaBits = delta.toRawBits()
        entry.dockingWeightBits = terminalDockingWeight.toRawBits()
        entry.engagementArcRadiusBits = 0.0.toRawBits()
        entry.result = null
        return entry
    }

    private fun sortEntriesByNavSlot(count: Int) {
        // Insertion/TimSort-friendly in-place sort by ascending navSlot (usually already near-sorted).
        for (i in 1 until count) {
            val key = entries[i]
            val keySlot = key.navSlot
            var j = i - 1
            while (j >= 0 && entries[j].navSlot > keySlot) {
                entries[j + 1] = entries[j]
                j--
            }
            entries[j + 1] = key
        }
    }

    private fun ensureEntryCapacity(required: Int) {
        if (required <= entries.size) return
        var next = entries.size
        while (next < required) next = next shl 1
        entries = Array(next) { idx -> if (idx < entries.size) entries[idx] else BatchEntry() }
    }

    private fun ensureSlotLookupCapacity(required: Int) {
        if (required > slotToEntryIndex.size) {
            var next = slotToEntryIndex.size
            while (next < required) next = next shl 1
            slotToEntryIndex = IntArray(next) { -1 }
        }
        activeSlotCapacity = required
    }

    companion object {
        internal const val MAX_SOLVER_THREADS: Int = 32
        private const val NO_AVOID_HEADING_BITS: Long = 0x7FF8_0000_0000_0001L
        private val NEXT_POOL_ID: AtomicInteger = AtomicInteger(1)
    }
}
