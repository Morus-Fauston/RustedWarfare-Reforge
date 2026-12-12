package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ReferencePropulsion
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Deterministic step-start sharded local-avoidance and guidance pre-solver over frozen read-only
 * [NavStepSoA] arrays.
 *
 * Guarantees bit-identical `SolveResult` and world-state SHA-256 across `1T`, `4T`, and `8T`:
 * 1. Main thread freezes [NavStepSoA], pre-warms read-only [PlanningTerrain] / `ClearanceField` /
 *    `SharedLandingSites`, and packs eligible moving units strictly in ascending `navSlot` order.
 * 2. Work is dynamically balanced across daemon workers via an `AtomicInteger.getAndAdd(8)`
 *    micro-chunk cursor (`DeterministicShardRunner`), eliminating static shard skew while writing
 *    exclusively to disjoint per-slot / per-entry indices.
 * 3. Built-in guidance sampling (`sampleGuidance`) runs in parallel during Stage 2A and is reused
 *    in O(1) on the main thread during sequential unit integration (`consumeGuidance`).
 * 4. Custom [LocalAvoidancePolicy] plugins execute uniformly through `preSolveStep` on `1T/4T/8T`
 *    (including step-start `COHORT_ESCORT` pacing pre-evaluation), while `localAvoidancePolicy == null`
 *    preserves zero behavior drift against built-in sequential execution.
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

    internal val shardRunner: DeterministicShardRunner = DeterministicShardRunner { totalItems, task ->
        runMicroChunkShards(totalItems, task)
    }

    private var entries: Array<ShardedAvoidanceBatchEntry> = Array(64) { ShardedAvoidanceBatchEntry() }
    private var batchCount: Int = 0
    private var slotToEntryIndex: IntArray = IntArray(64) { -1 }
    private var activeSlotCapacity: Int = 0
    private var batchActive: Boolean = false

    // Reusable custom-policy batch buffers indexed by navSlot (0..soaCount-1)
    private var activeSlotsBuf: IntArray = IntArray(64)
    private var batchRequests: Array<LocalAvoidanceRequest?> = arrayOfNulls(64)
    private var batchOverrides: Array<LocalAvoidanceOverride?> = arrayOfNulls(64)
    private var activeBatchSlotsCount: Int = 0

    var totalPreparedCount: Long = 0L
        private set
    var totalHitCount: Long = 0L
        private set
    var totalMissCount: Long = 0L
        private set
    var totalGuidanceHitCount: Long = 0L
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
        val customPolicy = host.localAvoidancePolicy
        if (closed.get() || !host.trafficSeparationEnabled || delta <= 0.0) return
        if (customPolicy == null && workerCount <= 0) return
        val cfg = host.kinematicsConfig
        if (!cfg.enableOrca && !cfg.enableSoftSeparation) return

        host.spatialIndex.ensureFrozenReady()
        val soa = host.spatialIndex.soaSnapshot()
        val soaCount = soa.count
        val minCount = if (customPolicy != null) 1 else 2
        if (soaCount < minCount) return
        ensureSlotLookupCapacity(soaCount)

        // Stage 1 (Main Thread): Pre-warm read-only PlanningTerrain, ClearanceField & SharedLandingSites,
        // and pack eligible units without running heavy raycasts on the main thread.
        var count = 0
        for (i in 0 until units.size) {
            val u = units[i]
            if (!isEligibleForPreSolve(host, u, customPolicy, passageWaiting, departureWaiting)) continue
            val slot = host.spatialIndex.navSlotOf(u.unitId)
            if (slot !in 0 until soaCount) continue
            val movement = UnitLocomotion.movement(u)
            val maxSpeed = translations.maximumSpeed(u, movement)
            if (maxSpeed <= LocomotionModule.EPS) continue
            val target = u.moveTarget ?: continue
            val terrain = host.planningTerrainFor(u, map)
            terrain.clearanceField()
            val lm = u.landingMember
            val landingPool = if (lm != null && u.nearestMoveTarget == null) {
                host.existingLandingSitesFor(lm.group)
            } else {
                null
            }
            val skipBuiltIn = customPolicy == null &&
                lm != null && !lm.parked &&
                isInsideTerminalLandingZone(host, u, lm, movement, target)

            packStage1Entry(
                entryIndex = count,
                unit = u,
                navSlot = slot,
                terrain = terrain,
                movement = movement,
                target = target,
                maximumSpeed = maxSpeed,
                delta = delta,
                executionStep = executionStep,
                landingPool = landingPool,
                skipBuiltInAvoidance = skipBuiltIn,
                needsEscortPacing = customPolicy != null &&
                    u.nav.motionContract?.traversalMode == TraversalMode.COHORT_ESCORT,
            )
            slotToEntryIndex[slot] = count
            count++
        }

        if (count < minCount) {
            clearStepBuffer()
            return
        }

        // Order batch entries strictly by ascending `navSlot` so chunk indices & custom `activeSlots`
        // are 100% invariant to unit iteration order.
        sortEntriesByNavSlot(count)
        for (i in 0 until count) {
            slotToEntryIndex[entries[i].navSlot] = i
        }
        batchCount = count
        if (workerCount > 0 && count > MICRO_CHUNK_SIZE) {
            totalParallelBatches++
        }

        // Stage 2A (Parallel via micro-chunks): Read-only `sampleGuidance` + target/speed derivation.
        runMicroChunkShards(count) { start, end, _ ->
            for (i in start until end) {
                sampleGuidanceAndPrepareAvoidance(host, entries[i])
            }
        }

        // Stage 2A.5 (Main Thread, custom policy COHORT_ESCORT only): Pre-evaluate step-start escort pacing
        // so `1T == 4T == 8T` share bit-identical `baseSpeedTarget` and achieve 100% `consume()` hits.
        if (customPolicy != null) {
            for (i in 0 until count) {
                val e = entries[i]
                if (e.avoidanceEligible && e.needsEscortPacing) {
                    val u = checkNotNull(e.unit)
                    val terrain = checkNotNull(e.terrain)
                    val target = checkNotNull(e.target)
                    val sample = e.guidanceSample
                    val remDist = sample?.remainingDistance ?: hypot(target.x - u.position.x, target.y - u.position.y)
                    val pacing = CohortCoordinator.evaluateEscortPacing(
                        host = host,
                        unit = u,
                        terrain = terrain,
                        goal = target,
                        maxSpeed = e.maximumSpeed,
                        remainingDistance = remDist,
                        isAir = false,
                    )
                    e.preEvaluatedEscortPacing = pacing
                    e.hasPreEvaluatedEscortPacing = true
                    val capped = min(e.baseSpeedTarget, pacing.speedCap)
                    e.baseSpeedTarget = capped
                    e.baseSpeedBits = capped.toRawBits()
                }
            }
        }

        // Stage 2B (Parallel via micro-chunks): Execute built-in or custom batch local avoidance.
        if (customPolicy == null) {
            var preparedAvoid = 0
            for (i in 0 until count) {
                if (entries[i].avoidanceEligible && !entries[i].skipBuiltInAvoidance) preparedAvoid++
            }
            totalPreparedCount += preparedAvoid.toLong()
            runMicroChunkShards(count) { start, end, _ ->
                for (i in start until end) {
                    val e = entries[i]
                    if (e.avoidanceEligible && !e.skipBuiltInAvoidance) {
                        e.result = solveBuiltInEntry(host, e, skipCustomPolicy = false)
                    }
                }
            }
        } else {
            runCustomPolicyStage2(host, customPolicy, soa, count, delta, executionStep, cfg)
        }

        batchActive = true
    }

    private fun runCustomPolicyStage2(
        host: UnitMovementHost,
        customPolicy: LocalAvoidancePolicy,
        soa: NavStepSoA,
        count: Int,
        delta: Double,
        executionStep: Long,
        cfg: com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig,
    ) {
        ensureCustomBatchBuffers(soa.count)
        var activeCount = 0
        for (i in 0 until count) {
            val e = entries[i]
            if (e.avoidanceEligible) {
                activeSlotsBuf[activeCount++] = e.navSlot
            }
        }
        activeBatchSlotsCount = activeCount
        if (activeCount == 0) return
        totalPreparedCount += activeCount.toLong()

        val soaView = NavStepSoAReadOnlyAdapter(
            host = host,
            soa = soa,
            terrain = null,
            primarySlot = -1,
            terrainBySlot = { slot ->
                val idx = if (slot in 0 until activeSlotCapacity) slotToEntryIndex[slot] else -1
                if (idx in 0 until count) {
                    entries[idx].terrain
                } else {
                    val uid = soa.unitIds[slot]
                    if (uid != null) host.authorizedPlanningTerrainForUnit(uid) else null
                }
            },
        )

        runMicroChunkShards(activeCount) { start, end, _ ->
            for (k in start until end) {
                val slot = activeSlotsBuf[k]
                val e = entries[slotToEntryIndex[slot]]
                val u = checkNotNull(e.unit)
                val terrain = checkNotNull(e.terrain)
                val mv = checkNotNull(e.movement)
                val desiredTarget = checkNotNull(e.desiredTarget)
                val scale = LocomotionModule.scratchPool.get().scale.populateFrom(
                    u, mv, e.maximumSpeed, terrain.tileWidth, terrain.tileHeight,
                )
                val toTx = desiredTarget.x - u.position.x
                val toTy = desiredTarget.y - u.position.y
                val dist = sqrt(toTx * toTx + toTy * toTy)
                val dirX = if (dist > LocomotionModule.EPS) toTx / dist else 0.0
                val dirY = if (dist > LocomotionModule.EPS) toTy / dist else 0.0
                val desiredSpeedNow = min(e.maximumSpeed, max(0.0, e.baseSpeedTarget))
                val queryRadius = scale.perceptionRadius + scale.hardRadius * 2.0
                val localClear = soaView.localClearanceWorld(slot)
                batchRequests[slot] = LocalAvoidanceRequest(
                    navSlot = slot,
                    unitId = u.unitId,
                    ownerPlayerId = u.ownerPlayerId,
                    teamId = soaView.teamId(slot),
                    contactLayer = soaView.contactLayer(slot),
                    posX = soa.posX[slot],
                    posY = soa.posY[slot],
                    headingDeg = soa.heading[slot],
                    velX = soa.velX[slot],
                    velY = soa.velY[slot],
                    desiredTargetX = desiredTarget.x,
                    desiredTargetY = desiredTarget.y,
                    desiredVelX = dirX * desiredSpeedNow,
                    desiredVelY = dirY * desiredSpeedNow,
                    desiredSpeed = desiredSpeedNow,
                    maxSpeed = e.maximumSpeed,
                    delta = e.delta,
                    finalPoint = e.finalPoint,
                    terminalDockingWeight = e.terminalDockingWeight,
                    allConnectedInRadius = soaView.isAllConnectedInRadius(slot, queryRadius),
                    altEscortActive = soa.isAltEscortActive(slot),
                    localClearanceWorld = localClear,
                    queryRadius = queryRadius,
                    soa = soaView,
                    config = cfg,
                )
                batchOverrides[slot] = null
            }
        }

        val handledByBatch = customPolicy.computeBatch(
            stepIndex = executionStep,
            delta = delta,
            soa = soaView,
            activeSlots = activeSlotsBuf,
            activeCount = activeCount,
            requests = batchRequests,
            outOverrides = batchOverrides,
            shards = shardRunner,
            config = cfg,
        )

        if (!handledByBatch) {
            // Single-unit computeVelocity has no thread-safety contract; run sequentially in ascending
            // navSlot order on the main thread so instance scratch buffers remain race-free across 1T/4T/8T.
            for (k in 0 until activeCount) {
                val slot = activeSlotsBuf[k]
                batchOverrides[slot] = customPolicy.computeVelocity(checkNotNull(batchRequests[slot]))
            }
        }

        runMicroChunkShards(activeCount) { start, end, _ ->
            for (k in start until end) {
                val slot = activeSlotsBuf[k]
                val e = entries[slotToEntryIndex[slot]]
                val u = checkNotNull(e.unit)
                val override = batchOverrides[slot]
                e.result = if (override != null) {
                    LocomotionModule.solveResultFromPolicyVelocity(u, override, e.maximumSpeed)
                } else {
                    solveBuiltInEntry(host, e, skipCustomPolicy = true)
                }
            }
        }
    }

    fun consumeGuidance(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        routeWaypoint: Position,
        pathSize: Int,
        executionStep: Long,
    ): NavigationGuidance.Sample? {
        if (!batchActive) return null
        val slot = host.spatialIndex.navSlotOf(unit.unitId)
        if (slot < 0 || slot >= activeSlotCapacity) return null
        val idx = slotToEntryIndex[slot]
        if (idx < 0 || idx >= batchCount) return null
        val e = entries[idx]
        if (!e.guidanceValid || e.guidanceSample == null) return null
        val matches = e.unit === unit &&
            e.terrain === terrain &&
            e.executionStep == executionStep &&
            e.pathSize == pathSize &&
            e.routeWaypoint == routeWaypoint &&
            e.claimedTarget == unit.landingMember?.claimed &&
            e.posXBits == unit.position.x.toRawBits() &&
            e.posYBits == unit.position.y.toRawBits()
        if (!matches) return null
        totalGuidanceHitCount++
        return e.guidanceSample
    }

    fun consumeEscortPacing(
        host: UnitMovementHost,
        unit: MutableUnit,
    ): CohortCoordinator.EscortPacingAdvice? {
        if (!batchActive) return null
        val slot = host.spatialIndex.navSlotOf(unit.unitId)
        if (slot < 0 || slot >= activeSlotCapacity) return null
        val idx = slotToEntryIndex[slot]
        if (idx < 0 || idx >= batchCount) return null
        val e = entries[idx]
        if (!e.hasPreEvaluatedEscortPacing || e.unit !== unit) return null
        if (e.posXBits != unit.position.x.toRawBits() || e.posYBits != unit.position.y.toRawBits()) return null
        return e.preEvaluatedEscortPacing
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
        val preSolved = entry.result ?: run {
            slotToEntryIndex[slot] = -1
            return null
        }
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
            return preSolved
        }
        totalMissCount++
        if (firstMissDiagnostic == null) {
            firstMissDiagnostic = buildMissDiagnostic(
                unit, entry, terrain, movement, currentLayer, desiredTarget, baseSpeedTarget,
                maximumSpeed, finalPoint, terminalDockingWeight, ignoredContactUnitId, protectedClusterKey,
            )
        }
        return null
    }

    private fun buildMissDiagnostic(
        unit: MutableUnit,
        entry: ShardedAvoidanceBatchEntry,
        terrain: PlanningTerrain,
        movement: MovementProfile,
        currentLayer: ContactLayer?,
        desiredTarget: Position,
        baseSpeedTarget: Double,
        maximumSpeed: Double,
        finalPoint: Boolean,
        terminalDockingWeight: Double,
        ignoredContactUnitId: String?,
        protectedClusterKey: Any?,
    ): String = buildString {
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
        if (entry.targetXBits != desiredTarget.x.toRawBits() || entry.targetYBits != desiredTarget.y.toRawBits()) {
            append(" TARGET(pre=${entry.desiredTarget},act=$desiredTarget)")
        }
        if (entry.baseSpeedBits != baseSpeedTarget.toRawBits()) {
            append(" BASE_SPD(pre=${entry.baseSpeedTarget},act=$baseSpeedTarget)")
        }
        if (entry.maxSpeedBits != maximumSpeed.toRawBits()) append(" MAX_SPD")
        if (entry.finalPoint != finalPoint) append(" FINAL(pre=${entry.finalPoint},act=$finalPoint)")
        if (entry.dockingWeightBits != terminalDockingWeight.toRawBits()) {
            append(" DOCK(pre=${entry.terminalDockingWeight},act=$terminalDockingWeight)")
        }
        if (entry.ignoredContactUnitId != ignoredContactUnitId) append(" IGN(pre=${entry.ignoredContactUnitId},act=$ignoredContactUnitId)")
        if (entry.protectedClusterKey !== protectedClusterKey) append(" CLUSTER")
    }

    fun clearStepBuffer() {
        for (k in 0 until activeBatchSlotsCount) {
            val slot = activeSlotsBuf[k]
            if (slot in batchRequests.indices) {
                batchRequests[slot] = null
                batchOverrides[slot] = null
            }
        }
        activeBatchSlotsCount = 0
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

    private fun runMicroChunkShards(
        totalItems: Int,
        task: (startInclusive: Int, endExclusive: Int, workerIndex: Int) -> Unit,
    ) {
        if (totalItems <= 0) return
        val pool = executor
        if (pool == null || workerCount <= 0 || totalItems <= MICRO_CHUNK_SIZE) {
            task(0, totalItems, 0)
            return
        }
        val totalChunks = (totalItems + MICRO_CHUNK_SIZE - 1) / MICRO_CHUNK_SIZE
        val activeWorkers = min(workerCount, totalChunks - 1).coerceAtLeast(0)
        if (activeWorkers <= 0) {
            task(0, totalItems, 0)
            return
        }
        val cursor = AtomicInteger(0)
        val latch = CountDownLatch(activeWorkers)
        val failure = AtomicReference<Throwable?>(null)
        for (w in 1..activeWorkers) {
            val workerIdx = w
            pool.execute {
                try {
                    while (failure.get() == null) {
                        val start = cursor.getAndAdd(MICRO_CHUNK_SIZE)
                        if (start >= totalItems) break
                        val end = min(totalItems, start + MICRO_CHUNK_SIZE)
                        task(start, end, workerIdx)
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    latch.countDown()
                }
            }
        }
        try {
            while (failure.get() == null) {
                val start = cursor.getAndAdd(MICRO_CHUNK_SIZE)
                if (start >= totalItems) break
                val end = min(totalItems, start + MICRO_CHUNK_SIZE)
                task(start, end, 0)
            }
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
            if (err is RuntimeException) throw err
            if (err is Error) throw err
            throw RuntimeException("Deterministic shard runner worker failed", err)
        }
    }

    private fun solveBuiltInEntry(
        host: UnitMovementHost,
        e: ShardedAvoidanceBatchEntry,
        skipCustomPolicy: Boolean,
    ): LocomotionModule.SolveResult = LocomotionModule.solveGroundLocomotion(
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
        skipCustomPolicy = skipCustomPolicy,
    )

    private fun isInsideTerminalLandingZone(
        host: UnitMovementHost,
        unit: MutableUnit,
        lm: LandingMember,
        movement: MovementProfile,
        target: Position,
    ): Boolean {
        val tHardR = maxOf(1.0, unit.definition.movementCollision.boundingRadius)
        val gd = hypot(target.x - unit.position.x, target.y - unit.position.y)
        val maxGroupR = maxOf(tHardR, lm.group.maxRadiusByMovement[movement.type] ?: tHardR)
        val baseZoneR = minOf(
            340.0,
            maxOf(58.0, sqrt(lm.group.members.size.toDouble()) * maxOf(maxOf(tHardR * 2.4, maxGroupR * 2.2), 20.0) + 40.0),
        )
        val landingZoneR = if (lm.group.dynamicCluster) {
            maxOf(baseZoneR, minOf(360.0, maxOf(180.0, tHardR * 22.0)))
        } else {
            baseZoneR
        }
        if (gd <= landingZoneR) return true
        return TerminalLanding.hasNearbySettledSameGroupPeer(host, unit, lm.group, tHardR)
    }

    private fun isEligibleForPreSolve(
        host: UnitMovementHost,
        u: MutableUnit,
        customPolicy: LocalAvoidancePolicy?,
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
        if (customPolicy == null && contract?.traversalMode == TraversalMode.COHORT_ESCORT) return false
        return true
    }

    @Suppress("LongParameterList")
    private fun packStage1Entry(
        entryIndex: Int,
        unit: MutableUnit,
        navSlot: Int,
        terrain: PlanningTerrain,
        movement: MovementProfile,
        target: Position,
        maximumSpeed: Double,
        delta: Double,
        executionStep: Long,
        landingPool: SharedLandingSites?,
        skipBuiltInAvoidance: Boolean,
        needsEscortPacing: Boolean,
    ) {
        ensureEntryCapacity(entryIndex + 1)
        val entry = entries[entryIndex]
        entry.navSlot = navSlot
        entry.unit = unit
        entry.terrain = terrain
        entry.movement = movement
        entry.target = target
        entry.routeWaypoint = unit.pathPoints.firstOrNull() ?: target
        entry.pathSize = unit.pathPoints.size
        entry.executionStep = executionStep
        entry.landingPool = landingPool
        entry.claimedTarget = unit.landingMember?.claimed
        entry.guidanceSample = null
        entry.guidanceValid = false
        entry.maximumSpeed = maximumSpeed
        entry.delta = delta
        entry.ignoredContactUnitId = null
        entry.engagementArcCenter = null
        entry.engagementArcRadius = 0.0
        entry.protectedClusterKey = unit.landingMember?.group
        entry.avoidanceEligible = false
        entry.skipBuiltInAvoidance = skipBuiltInAvoidance
        entry.needsEscortPacing = needsEscortPacing
        entry.hasPreEvaluatedEscortPacing = false
        entry.preEvaluatedEscortPacing = CohortCoordinator.EscortPacingAdvice.NONE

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
        entry.maxSpeedBits = maximumSpeed.toRawBits()
        entry.deltaBits = delta.toRawBits()
        entry.engagementArcRadiusBits = 0.0.toRawBits()
        entry.result = null
    }

    private fun sampleGuidanceAndPrepareAvoidance(
        host: UnitMovementHost,
        entry: ShardedAvoidanceBatchEntry,
    ) {
        val unit = checkNotNull(entry.unit)
        val terrain = checkNotNull(entry.terrain)
        val movement = checkNotNull(entry.movement)
        val routeWaypoint = checkNotNull(entry.routeWaypoint)
        val guidanceSample = host.navigationGuidance.sampleGuidance(
            host, unit, terrain, routeWaypoint, entry.pathSize <= 1, entry.executionStep,
        )
        entry.guidanceSample = guidanceSample
        entry.guidanceValid = true
        if (guidanceSample.waypointIndex > 0) return

        val plannedAim = guidanceSample.aimPosition
        val steeringTarget = LocomotionModule.alignNarrowMouthReentryAim(unit, plannedAim)
        val reentryAligned = steeringTarget != plannedAim
        val finalPoint = !reentryAligned && guidanceSample.finalApproach
        val d2 = ScreenPlane.distanceSquared(unit.position, steeringTarget)
        val hardR = maxOf(1.0, unit.definition.movementCollision.boundingRadius)
        if (unit.nearestMoveTarget != null && finalPoint && d2 <= (hardR * 2.5) * (hardR * 2.5)) return

        val pointGoal = unit.nav.motionContract?.goal as? MotionGoalGeometry.Point
        val zeroStopGate = unit.landingMember != null
        val effectiveStopRadius = if (zeroStopGate) 0.0 else host.movementContract.targetRadius
        val terminalDockingWeight = if (finalPoint && unit.nearestMoveTarget != null) {
            ((3.2 * hardR - sqrt(d2)) / maxOf(1.0, 1.85 * hardR)).coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        val enRouteParallelAim = if (unit.landingMember != null && unit.nearestMoveTarget == null) {
            entry.landingPool?.slenderBerthPlan?.enRouteLaneAim(unit, plannedAim, terrain)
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
        val effectiveBaseSpeed = entry.maximumSpeed * distanceOnlyFraction

        entry.desiredTarget = avoidanceTarget
        entry.baseSpeedTarget = effectiveBaseSpeed
        entry.finalPoint = applyFinalStopCurve
        entry.terminalDockingWeight = terminalDockingWeight
        entry.targetXBits = avoidanceTarget.x.toRawBits()
        entry.targetYBits = avoidanceTarget.y.toRawBits()
        entry.baseSpeedBits = effectiveBaseSpeed.toRawBits()
        entry.dockingWeightBits = terminalDockingWeight.toRawBits()
        entry.avoidanceEligible = true
    }

    private fun sortEntriesByNavSlot(count: Int) {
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
        entries = Array(next) { idx -> if (idx < entries.size) entries[idx] else ShardedAvoidanceBatchEntry() }
    }

    private fun ensureSlotLookupCapacity(required: Int) {
        if (required > slotToEntryIndex.size) {
            var next = slotToEntryIndex.size
            while (next < required) next = next shl 1
            slotToEntryIndex = IntArray(next) { -1 }
        }
        activeSlotCapacity = required
    }

    private fun ensureCustomBatchBuffers(soaCount: Int) {
        if (soaCount > activeSlotsBuf.size) {
            var next = activeSlotsBuf.size
            while (next < soaCount) next = next shl 1
            activeSlotsBuf = IntArray(next)
            batchRequests = arrayOfNulls(next)
            batchOverrides = arrayOfNulls(next)
        }
    }

    companion object {
        internal const val MAX_SOLVER_THREADS: Int = 32
        internal const val MICRO_CHUNK_SIZE: Int = 8
        private const val NO_AVOID_HEADING_BITS: Long = ShardedAvoidanceBatchEntry.NO_AVOID_HEADING_BITS
        private val NEXT_POOL_ID: AtomicInteger = AtomicInteger(1)
    }
}
