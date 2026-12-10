package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

/** Canonical base per-tile slowness constant for the Eikonal shared flow field. */
const val FLOW_FIELD_BASE_STEP_COST: Float = 10.0f

/** Public contact-layer discriminator exposed by [ReadOnlyNavSoAView]. */
enum class NavContactLayer {
    SURFACE,
    SUBMERGED,
    AIR,
}

/**
 * Read-only view over the step-start frozen navigation SoA snapshot (`ADR-024 §2.4` / `ENG-P027-007`).
 *
 * Exposes standard individual kinematic scalar fields without granting write access to internal
 * engine buffers: `teamId`, `contactLayer`, pose `(x, y, heading)`, step-start velocity, desired
 * velocity, `maxSpeed`, rigid-core and soft-capsule geometry dimensions, `allConnectedInRadius`
 * clearance indicator, `Alt` cohort-escort pacing flag, and per-player visibility mask queries.
 */
interface ReadOnlyNavSoAView {
    val count: Int

    fun slotOf(unitId: String): Int
    fun unitId(slot: Int): String
    fun ownerPlayerId(slot: Int): String
    fun teamId(slot: Int): String
    fun contactLayer(slot: Int): NavContactLayer

    fun posX(slot: Int): Double
    fun posY(slot: Int): Double
    fun headingDeg(slot: Int): Double
    fun speed(slot: Int): Double
    fun velX(slot: Int): Double
    fun velY(slot: Int): Double
    fun desiredVelX(slot: Int): Double
    fun desiredVelY(slot: Int): Double
    fun maxSpeed(slot: Int): Double
    fun maxTurnSpeed(slot: Int): Double
    fun canTurnInPlace(slot: Int): Boolean
    fun mass(slot: Int): Double
    fun invMass(slot: Int): Double

    fun spineAx(slot: Int): Double
    fun spineAy(slot: Int): Double
    fun halfSpine(slot: Int): Double
    fun capRadius(slot: Int): Double
    fun hardRadius(slot: Int): Double
    fun hardCoreScale(slot: Int): Double
    fun coreHalfSpine(slot: Int, pairStrict: Boolean = false): Double
    fun coreCapRadius(slot: Int, pairStrict: Boolean = false): Double

    fun isCapsule(slot: Int): Boolean
    fun isCircleHardCore(slot: Int): Boolean
    fun isStrictExteriorWall(slot: Int): Boolean
    fun isMoving(slot: Int): Boolean
    fun isAnchored(slot: Int): Boolean
    fun isAllConnectedInRadius(slot: Int, queryRadius: Double): Boolean

    /**
     * Pure authorized-terrain clearance check within Euclidean radius [queryRadius] around [slot].
     *
     * Reads strictly the authorized [PlanningTerrain] belonging to [slot]'s owner and movement domain,
     * with zero access to global cross-fog dynamic unit statistics. Works identically for both regular
     * and subdivided (`isSubdivided == true`) grids.
     */
    fun isTerrainClearInRadius(slot: Int, queryRadius: Double): Boolean

    /**
     * Lazily cached per-step world-space local corridor clearance around [slot] on its authorized
     * [PlanningTerrain], computed without `Position` boxing.
     */
    fun localClearanceWorld(slot: Int): Double

    /** Read-only authorized planning terrain for [slot]'s owner and movement domain, if available. */
    fun authorizedTerrain(slot: Int): AuthorizedNavigationTerrain?

    fun isAltEscortActive(slot: Int): Boolean

    /** True iff [targetSlot] is visible to [observerPlayerId] under active fog-of-war rules. */
    fun isVisibleTo(observerPlayerId: String, targetSlot: Int): Boolean

    /** Populates `outMask[0 until count]` with visibility flags for [observerPlayerId]; returns visible count. */
    fun fillVisibilityMask(observerPlayerId: String, outMask: BooleanArray): Int
}

/**
 * Per-unit immutable query passed into a pluggable [LocalAvoidancePolicy] (`Track A`).
 */
data class LocalAvoidanceRequest(
    val navSlot: Int,
    val unitId: String,
    val ownerPlayerId: String,
    val teamId: String,
    val contactLayer: NavContactLayer,
    val posX: Double,
    val posY: Double,
    val headingDeg: Double,
    val velX: Double,
    val velY: Double,
    val desiredTargetX: Double,
    val desiredTargetY: Double,
    val desiredVelX: Double,
    val desiredVelY: Double,
    val desiredSpeed: Double,
    val maxSpeed: Double,
    val delta: Double,
    val finalPoint: Boolean,
    val terminalDockingWeight: Double,
    val allConnectedInRadius: Boolean,
    val altEscortActive: Boolean,
    val localClearanceWorld: Double,
    val queryRadius: Double,
    val soa: ReadOnlyNavSoAView,
    val config: KinematicsExperimentConfig,
)

/** Velocity override returned by a custom [LocalAvoidancePolicy]. */
data class LocalAvoidanceOverride(
    val vx: Double,
    val vy: Double,
    val used3dFallback: Boolean = false,
    val lpSolved: Boolean = true,
)

/**
 * Deterministic work-stealing shard executor passed into [LocalAvoidancePolicy.computeBatch].
 *
 * Partitions `[0, totalItems)` into contiguous micro-chunks dispatched across the engine's
 * avoidance worker pool (or executed sequentially on the caller thread when single-threaded).
 * Callbacks must write strictly to disjoint indices within `[startInclusive, endExclusive)` and
 * read only step-start immutable snapshots so results remain bit-identical across thread counts.
 */
fun interface DeterministicShardRunner {
    fun runShards(
        totalItems: Int,
        task: (startInclusive: Int, endExclusive: Int, workerIndex: Int) -> Unit,
    )
}

/**
 * Track A pluggable local-avoidance policy interface (`ADR-024 §2.4` / `ENG-P027-007`).
 *
 * Returning `null` delegates cleanly to the engine's built-in [LocomotionModule] solver so
 * [DEFAULT] is bit-identical to direct `:Engine:core` execution.
 */
fun interface LocalAvoidancePolicy {
    fun computeVelocity(request: LocalAvoidanceRequest): LocalAvoidanceOverride?

    /**
     * Optional step-start batch avoidance hook executed once per step over eligible moving units
     * in strictly ascending `navSlot` order before sequential unit integration.
     *
     * Returning `true` indicates that batch evaluation handled this step; any slot left `null` in
     * `outOverrides[slot]` falls back to built-in avoidance without re-invoking [computeVelocity].
     * Returning `false` (default) evaluates each active unit via [computeVelocity].
     */
    @Suppress("LongParameterList")
    fun computeBatch(
        stepIndex: Long,
        delta: Double,
        soa: ReadOnlyNavSoAView,
        activeSlots: IntArray,
        activeCount: Int,
        requests: Array<LocalAvoidanceRequest?>,
        outOverrides: Array<LocalAvoidanceOverride?>,
        shards: DeterministicShardRunner,
        config: KinematicsExperimentConfig,
    ): Boolean = false

    companion object {
        val DEFAULT: LocalAvoidancePolicy = LocalAvoidancePolicy { null }
    }
}

/** Immutable descriptor of an active shared flow field exposed to [FlowCostModulator.onStepRefresh]. */
data class ActiveFlowFieldKey(
    val ownerPlayerId: String,
    val movementType: MovementType,
    val clearanceBand: Int,
    val goalCol: Int,
    val goalRow: Int,
    val smallYieldsWideCorridor: Boolean,
    val sourceComponentId: Int = 0,
)

/**
 * Read-only modulation host passed into [FlowCostModulator.onStepRefresh] once per step after
 * step-start SoA freezing and flow-field terrain synchronization, before Eikonal wavefront expansion.
 */
interface FlowFieldModulationHost {
    /** Active shared flow fields currently managed by the engine (deterministic iteration order). */
    fun activeFields(): List<ActiveFlowFieldKey>

    /** Authorized read-only planning terrain backing [field], or `null` if not found. */
    fun authorizedTerrain(field: ActiveFlowFieldKey): AuthorizedNavigationTerrain?

    /**
     * Samples the unit flow gradient `(dirX, dirY)` at world coordinates `(worldX, worldY)` into
     * caller-owned `outDir2` (`length >= 2`). Returns `true` iff a valid non-zero vector was written.
     */
    fun sampleFlowDirection(
        field: ActiveFlowFieldKey,
        worldX: Double,
        worldY: Double,
        outDir2: DoubleArray,
    ): Boolean

    /**
     * Samples the live Eikonal cost-to-go at grid cell `(col, row)` on [field]
     * (returns `Float.POSITIVE_INFINITY` if unreached or out of bounds).
     */
    fun sampleCellCost(field: ActiveFlowFieldKey, col: Int, row: Int): Float

    /**
     * Notifies the engine that [FlowCostModulator.additionalSlowness] changed for [field] at cells
     * with live cost `>= minChangedCost`, scheduling a rollback-safe monotonic shadow rebuild and
     * toggling sight-chord toll-skipping protection on that field.
     */
    fun notifyCostChanged(
        field: ActiveFlowFieldKey,
        minChangedCost: Float = 0f,
        modulatorTollActive: Boolean = true,
    )
}

/**
 * Track A pluggable flow-field slowness modulator (`ADR-024 §2.4` / `ENG-P027-007`).
 *
 * Returns a non-negative additive slowness penalty for cell `(col, row)` during Eikonal wavefront
 * expansion (negative or non-finite values are clamped to `0f` to preserve Fast Marching monotonicity).
 *
 * **Thread-safety contract**: `additionalSlowness` may be invoked concurrently from read-only worker
 * threads during parallel step-start guidance pre-sampling as well as on the main thread during
 * wavefront expansion; implementations must be stateless or thread-safe read-only after [onStepRefresh].
 */
fun interface FlowCostModulator {
    @Suppress("LongParameterList")
    fun additionalSlowness(
        ownerPlayerId: String,
        movementType: MovementType,
        clearanceBand: Int,
        col: Int,
        row: Int,
        baseSlowness: Float,
        congestionPenalty: Float,
    ): Float

    /**
     * Optional step-start hook invoked after SoA freezing and flow-field terrain synchronization
     * (regardless of `enableFlowGateCongestion`), immediately before wavefront expansion.
     */
    fun onStepRefresh(
        stepIndex: Long,
        soa: ReadOnlyNavSoAView,
        host: FlowFieldModulationHost,
    ) {}

    companion object {
        const val BASE_STEP_COST: Float = FLOW_FIELD_BASE_STEP_COST
        val NONE: FlowCostModulator = FlowCostModulator { _, _, _, _, _, _, _ -> 0f }
    }
}

/** Read-only step-batch pre-solve cache telemetry exposed for deterministic concurrency validation. */
data class ShardedAvoidanceStats(
    val preparedCount: Long,
    val hitCount: Long,
    val missCount: Long,
    val guidanceHitCount: Long,
    val parallelBatches: Long,
    val firstMissDiagnostic: String?,
)

/**
 * Read-only safety and LP telemetry snapshot sampled from `:Engine:core` for Track A 4D metrics.
 */
data class KinematicsSafetySnapshot(
    val stepIndex: Long,
    val activeMobileUnits: Int,
    val terrainPenetrationCount: Int,
    val hardCoreViolationCount: Int,
    val softCompressionSamples: Int,
    val softCompressionSum: Double,
    val softCompressionMax: Double,
    val softCompressionValues: DoubleArray,
    val totalLp2dCount: Long,
    val totalLp3dFallbackCount: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KinematicsSafetySnapshot) return false
        return stepIndex == other.stepIndex &&
            activeMobileUnits == other.activeMobileUnits &&
            terrainPenetrationCount == other.terrainPenetrationCount &&
            hardCoreViolationCount == other.hardCoreViolationCount &&
            softCompressionSamples == other.softCompressionSamples &&
            softCompressionSum.toRawBits() == other.softCompressionSum.toRawBits() &&
            softCompressionMax.toRawBits() == other.softCompressionMax.toRawBits() &&
            softCompressionValues.contentEquals(other.softCompressionValues) &&
            totalLp2dCount == other.totalLp2dCount &&
            totalLp3dFallbackCount == other.totalLp3dFallbackCount
    }

    override fun hashCode(): Int {
        var result = stepIndex.hashCode()
        result = 31 * result + activeMobileUnits
        result = 31 * result + terrainPenetrationCount
        result = 31 * result + hardCoreViolationCount
        result = 31 * result + softCompressionSamples
        result = 31 * result + softCompressionSum.hashCode()
        result = 31 * result + softCompressionMax.hashCode()
        result = 31 * result + softCompressionValues.contentHashCode()
        result = 31 * result + totalLp2dCount.hashCode()
        result = 31 * result + totalLp3dFallbackCount.hashCode()
        return result
    }
}

internal class NavStepSoAReadOnlyAdapter(
    private val host: UnitMovementHost,
    private val soa: NavStepSoA,
    private val terrain: PlanningTerrain?,
    private val primarySlot: Int = -1,
    private val terrainBySlot: ((Int) -> PlanningTerrain?)? = null,
) : ReadOnlyNavSoAView {
    override val count: Int get() = soa.count

    private val cacheLock = Any()
    @Volatile
    private var localClearanceCache: AtomicLongArray? = null
    @Volatile
    private var slotTerrainCache: AtomicReferenceArray<Any?>? = null

    private fun checkSlot(slot: Int) {
        if (slot !in 0 until soa.count) {
            throw IndexOutOfBoundsException("navSlot $slot out of bounds [0, ${soa.count})")
        }
    }

    private fun ensureClearanceCache(): AtomicLongArray {
        localClearanceCache?.let { if (it.length() >= soa.count) return it }
        synchronized(cacheLock) {
            localClearanceCache?.let { if (it.length() >= soa.count) return it }
            val created = AtomicLongArray(soa.count)
            val nanBits = Double.NaN.toRawBits()
            for (i in 0 until soa.count) created.set(i, nanBits)
            localClearanceCache = created
            return created
        }
    }

    private fun ensureSlotTerrainCache(): AtomicReferenceArray<Any?> {
        slotTerrainCache?.let { if (it.length() >= soa.count) return it }
        synchronized(cacheLock) {
            slotTerrainCache?.let { if (it.length() >= soa.count) return it }
            val created = AtomicReferenceArray<Any?>(soa.count)
            slotTerrainCache = created
            return created
        }
    }

    private fun resolveTerrain(slot: Int): PlanningTerrain? {
        if (slot == primarySlot && terrain != null) return terrain
        if (terrainBySlot != null) return terrainBySlot.invoke(slot)
        if (primarySlot < 0 && terrain != null) return terrain
        val cache = ensureSlotTerrainCache()
        val cached = cache.get(slot)
        if (cached != null) {
            return if (cached === NULL_TERRAIN) null else cached as PlanningTerrain
        }
        val uid = soa.unitIds[slot]
        val lookedUp = if (uid != null) host.authorizedPlanningTerrainForUnit(uid) else null
        cache.set(slot, lookedUp ?: NULL_TERRAIN)
        return lookedUp
    }

    override fun slotOf(unitId: String): Int = host.spatialIndex.navSlotOf(unitId)
    override fun unitId(slot: Int): String { checkSlot(slot); return checkNotNull(soa.unitIds[slot]) }
    override fun ownerPlayerId(slot: Int): String { checkSlot(slot); return checkNotNull(soa.ownerPlayerIds[slot]) }
    override fun teamId(slot: Int): String { checkSlot(slot); return soa.teamIds[slot] ?: ownerPlayerId(slot) }

    override fun contactLayer(slot: Int): NavContactLayer {
        checkSlot(slot)
        return when (SpatialLayer.entries[soa.layer[slot].toInt()]) {
            SpatialLayer.SURFACE -> NavContactLayer.SURFACE
            SpatialLayer.SUBMERGED -> NavContactLayer.SUBMERGED
            SpatialLayer.AIR -> NavContactLayer.AIR
        }
    }

    override fun posX(slot: Int): Double { checkSlot(slot); return soa.posX[slot] }
    override fun posY(slot: Int): Double { checkSlot(slot); return soa.posY[slot] }
    override fun headingDeg(slot: Int): Double { checkSlot(slot); return soa.heading[slot] }
    override fun speed(slot: Int): Double { checkSlot(slot); return soa.speed[slot] }
    override fun velX(slot: Int): Double { checkSlot(slot); return soa.velX[slot] }
    override fun velY(slot: Int): Double { checkSlot(slot); return soa.velY[slot] }
    override fun desiredVelX(slot: Int): Double { checkSlot(slot); return soa.desiredVelX[slot] }
    override fun desiredVelY(slot: Int): Double { checkSlot(slot); return soa.desiredVelY[slot] }
    override fun maxSpeed(slot: Int): Double { checkSlot(slot); return soa.moveSpeed[slot] }
    override fun maxTurnSpeed(slot: Int): Double { checkSlot(slot); return soa.maxTurnSpeed[slot] }
    override fun canTurnInPlace(slot: Int): Boolean { checkSlot(slot); return soa.canTurnInPlace(slot) }
    override fun mass(slot: Int): Double { checkSlot(slot); return soa.mass[slot] }
    override fun invMass(slot: Int): Double { checkSlot(slot); return soa.invMass[slot] }

    override fun spineAx(slot: Int): Double { checkSlot(slot); return soa.spineAx[slot] }
    override fun spineAy(slot: Int): Double { checkSlot(slot); return soa.spineAy[slot] }
    override fun halfSpine(slot: Int): Double { checkSlot(slot); return soa.halfSpine[slot] }
    override fun capRadius(slot: Int): Double { checkSlot(slot); return soa.capRadius[slot] }
    override fun hardRadius(slot: Int): Double { checkSlot(slot); return soa.hardRadius[slot] }
    override fun hardCoreScale(slot: Int): Double { checkSlot(slot); return soa.hardCoreScale[slot] }
    override fun coreHalfSpine(slot: Int, pairStrict: Boolean): Double {
        checkSlot(slot)
        return soa.coreHalfSpine(slot, pairStrict || soa.isStrictExteriorWall(slot))
    }

    override fun coreCapRadius(slot: Int, pairStrict: Boolean): Double {
        checkSlot(slot)
        return soa.coreCapRadius(slot, pairStrict || soa.isStrictExteriorWall(slot))
    }

    override fun isCapsule(slot: Int): Boolean { checkSlot(slot); return soa.isCapsule(slot) }
    override fun isCircleHardCore(slot: Int): Boolean { checkSlot(slot); return soa.isCircleHardCore(slot) }
    override fun isStrictExteriorWall(slot: Int): Boolean { checkSlot(slot); return soa.isStrictExteriorWall(slot) }
    override fun isMoving(slot: Int): Boolean { checkSlot(slot); return soa.isMoving(slot) }
    override fun isAnchored(slot: Int): Boolean { checkSlot(slot); return soa.isAnchored(slot) }
    override fun isAltEscortActive(slot: Int): Boolean { checkSlot(slot); return soa.isAltEscortActive(slot) }

    override fun authorizedTerrain(slot: Int): AuthorizedNavigationTerrain? {
        checkSlot(slot)
        return resolveTerrain(slot)
    }

    override fun localClearanceWorld(slot: Int): Double {
        checkSlot(slot)
        val cache = ensureClearanceCache()
        val cachedBits = cache.get(slot)
        val cached = Double.fromBits(cachedBits)
        if (!cached.isNaN()) return cached
        val t = resolveTerrain(slot)
        val computed = if (t == null) {
            0.0
        } else {
            LocomotionModule.estimateLocalClearanceWorldXY(t, soa.posX[slot], soa.posY[slot])
        }
        cache.set(slot, computed.toRawBits())
        return computed
    }

    override fun isTerrainClearInRadius(slot: Int, queryRadius: Double): Boolean {
        checkSlot(slot)
        if (!queryRadius.isFinite() || queryRadius < 0.0) return false
        val t = resolveTerrain(slot) ?: return false
        val w = t.widthTiles
        val h = t.heightTiles
        val tw = t.tileWidth.toDouble()
        val th = t.tileHeight.toDouble()
        val worldW = w * tw
        val worldH = h * th
        val px = soa.posX[slot]
        val py = soa.posY[slot]
        if (!px.isFinite() || !py.isFinite()) return false
        if (px < queryRadius || py < queryRadius || px > worldW - queryRadius || py > worldH - queryRadius) {
            return false
        }
        val col = floor(px / tw).toInt().coerceIn(0, w - 1)
        val row = floor(py / th).toInt().coerceIn(0, h - 1)
        if (t.isBlocked(col, row)) return false
        if (!t.isSubdivided) {
            val rings = t.clearanceField().clearanceRingsAt(row * w + col)
            val minTile = min(tw, th)
            if (rings > ceil(queryRadius / minTile).toInt() + 1) {
                return true
            }
        }
        val c0 = (ceil((px - queryRadius) / tw).toInt() - 1).coerceIn(0, w - 1)
        val c1 = floor((px + queryRadius) / tw).toInt().coerceIn(0, w - 1)
        val r0 = (ceil((py - queryRadius) / th).toInt() - 1).coerceIn(0, h - 1)
        val r1 = floor((py + queryRadius) / th).toInt().coerceIn(0, h - 1)
        val rSq = queryRadius * queryRadius
        return !t.anyBlockedPrim(c0, c1, r0, r1) { bc, br ->
            val minX = bc * tw
            val maxX = minX + tw
            val minY = br * th
            val maxY = minY + th
            val cx = px.coerceIn(minX, maxX)
            val cy = py.coerceIn(minY, maxY)
            val dx = px - cx
            val dy = py - cy
            dx * dx + dy * dy <= rSq
        }
    }

    override fun isAllConnectedInRadius(slot: Int, queryRadius: Double): Boolean {
        checkSlot(slot)
        val t = resolveTerrain(slot) ?: return false
        if (t.isSubdivided) return false
        val w = t.widthTiles
        val h = t.heightTiles
        val tw = t.tileWidth.toDouble()
        val th = t.tileHeight.toDouble()
        val ac = floor(soa.posX[slot] / tw).toInt().coerceIn(0, w - 1)
        val ar = floor(soa.posY[slot] / th).toInt().coerceIn(0, h - 1)
        if (t.isBlocked(ac, ar)) return false
        val cf = t.clearanceField()
        val aRings = cf.clearanceRingsAt(ar * w + ac)
        if (aRings <= 1) return false
        val spatialLayer = SpatialLayer.entries[soa.layer[slot].toInt()]
        val maxCandDist = queryRadius + soa.bufferRadius[slot] + host.spatialIndex.frozenMaxBufferRadiusFor(spatialLayer)
        return aRings > ceil(maxCandDist / min(tw, th)).toInt() + 1
    }

    override fun isVisibleTo(observerPlayerId: String, targetSlot: Int): Boolean {
        checkSlot(targetSlot)
        if (!host.hasActiveFogVision) return true
        if (soa.ownerPlayerIds[targetSlot] == observerPlayerId) return true
        val pos = soa.positions[targetSlot] ?: return false
        return host.isVisibleTo(observerPlayerId, pos, soa.isNativeTransportPlacement(targetSlot))
    }

    override fun fillVisibilityMask(observerPlayerId: String, outMask: BooleanArray): Int {
        val n = min(soa.count, outMask.size)
        var visible = 0
        for (i in 0 until n) {
            val v = isVisibleTo(observerPlayerId, i)
            outMask[i] = v
            if (v) visible++
        }
        return visible
    }

    private companion object {
        val NULL_TERRAIN = Any()
    }
}
