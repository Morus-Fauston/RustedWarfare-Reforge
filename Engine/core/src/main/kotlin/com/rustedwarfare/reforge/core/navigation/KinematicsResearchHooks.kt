package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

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
)

/**
 * Track A pluggable local-avoidance policy interface (`ADR-024 §2.4` / `ENG-P027-007`).
 *
 * Returning `null` delegates cleanly to the engine's built-in [LocomotionModule] solver so
 * [DEFAULT] is bit-identical to direct `:Engine:core` execution.
 */
fun interface LocalAvoidancePolicy {
    fun computeVelocity(request: LocalAvoidanceRequest): LocalAvoidanceOverride?

    companion object {
        val DEFAULT: LocalAvoidancePolicy = LocalAvoidancePolicy { null }
    }
}

/**
 * Track A pluggable flow-field slowness modulator (`ADR-024 §2.4` / `ENG-P027-007`).
 *
 * Returns a non-negative additive slowness penalty for cell `(col, row)` during Eikonal wavefront
 * expansion (negative or non-finite values are clamped to `0f` to preserve Fast Marching monotonicity).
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

    companion object {
        val NONE: FlowCostModulator = FlowCostModulator { _, _, _, _, _, _, _ -> 0f }
    }
}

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
) : ReadOnlyNavSoAView {
    override val count: Int get() = soa.count

    private fun checkSlot(slot: Int) {
        if (slot !in 0 until soa.count) {
            throw IndexOutOfBoundsException("navSlot $slot out of bounds [0, ${soa.count})")
        }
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

    override fun isAllConnectedInRadius(slot: Int, queryRadius: Double): Boolean {
        checkSlot(slot)
        val t = terrain ?: return false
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
}
