package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.primitives.SelectorRandomSource
import com.rustedwarfare.reforge.core.sim.runtime.BuildingTerrain
import com.rustedwarfare.reforge.core.sim.runtime.PlayableZoneRuntime
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount
import kotlin.math.floor

/** Evaluated world coordinate returned by `rand.point(@region, passable=...)`. */
data class ScriptPointValue(
    val worldId: String,
    val x: Double,
    val y: Double,
)

/**
 * Pure 64-bit bitwise `Xoroshiro128++` map-logic PRNG (`ADR-031 §6` / `ENG-P040-005`).
 *
 * - Physically isolated from strategic AI RNG and client audiovisual RNG (16 bytes: `s0, s1`).
 * - Seeded from match root `worldSeed` via `SplitMix64` (never uses `Math.random()` or `java.util.Random`).
 * - Shared deterministically by all `rand.*` script built-ins and `@e[..., sort=random]`.
 */
class MapLogicRng private constructor(
    s0: Long,
    s1: Long,
) : SelectorRandomSource {
    var s0: Long = s0
        private set
    var s1: Long = s1
        private set

    init {
        if (this.s0 == 0L && this.s1 == 0L) {
            this.s0 = FALLBACK_NONZERO_S0
            this.s1 = FALLBACK_NONZERO_S1
        }
    }

    /** Produces the next 64-bit pseudo-random unsigned value using standard `xoroshiro128++`. */
    fun nextLong(): Long {
        val state0 = s0
        var state1 = s1
        val result = java.lang.Long.rotateLeft(state0 + state1, 17) + state0
        state1 = state1 xor state0
        s0 = java.lang.Long.rotateLeft(state0, 49) xor state1 xor (state1 shl 21)
        s1 = java.lang.Long.rotateLeft(state1, 28)
        return result
    }

    /** Unbiased uniform integer in `[0, bound)` for [SelectorRandomSource] and `rand.pick`. */
    override fun nextInt(bound: Int): Int {
        require(bound > 0) { "bound must be positive: $bound" }
        return nextLongBounded(bound.toLong()).toInt()
    }

    /** Unbiased uniform integer in inclusive `[min, max]` (`rand.int`). */
    fun nextIntInclusive(min: Long, max: Long): Long {
        val lo = minOf(min, max)
        val hi = maxOf(min, max)
        if (lo == hi) return lo
        val span = hi - lo + 1L
        // Handle full-64-bit overflow gracefully
        if (span <= 0L) {
            while (true) {
                val r = nextLong()
                if (r in lo..hi) return r
            }
        }
        return lo + nextLongBounded(span)
    }

    /** Uniform IEEE-754 double in `[0.0, 1.0)` with full 53-bit mantissa precision. */
    fun nextDouble01(): Double =
        (nextLong() ushr 11).toDouble() * DOUBLE_UNIT

    /** Uniform IEEE-754 double in `[min, max)` (`rand.float`). */
    fun nextDoubleRange(min: Double, max: Double): Double {
        if (!min.isFinite() || !max.isFinite()) return Double.NaN
        val lo = minOf(min, max)
        val hi = maxOf(min, max)
        if (lo == hi) return lo
        val v = lo + nextDouble01() * (hi - lo)
        return if (v >= hi) lo else v
    }

    /** Bernoulli trial with probability `p` (`rand.chance`). */
    fun chance(probability: Double): Boolean {
        if (!probability.isFinite() || probability <= 0.0) return false
        if (probability >= 1.0) return true
        return nextDouble01() < probability
    }

    /** Deep-copies the 16-byte `(s0, s1)` state for rollback-safe `CandidateStep.fork()`. */
    fun copy(): MapLogicRng = MapLogicRng(s0, s1)

    fun copyStateFrom(other: MapLogicRng) {
        s0 = other.s0
        s1 = other.s1
    }

    /**
     * Deterministically samples a legal passable point inside [region] respecting target
     * sub-world `PlayableZoneMask`, terrain passability bitmaps, and live building occupancy
     * (`rand.point(@region, passable=land|water|hover|air)`).
     *
     * Bounded to [maxAttempts] random draws followed by a bounded deterministic grid sweep;
     * returns `null` if no legal passable cell exists inside the region (never loops forever).
     */
    fun samplePassablePoint(
        context: SimulationContext,
        worldId: String,
        region: MapObjectDefinition,
        passableMode: String = "land",
        maxAttempts: Int = 64,
    ): ScriptPointValue? {
        val root = context.rootScenario ?: return null
        if (root.subWorld(worldId) == null) return null
        val swMap = context.subWorldCoordinator.scenarioViewFor(worldId).map
        val bounds = region.shape.bounds()
        val worldW = swMap.widthTiles.toDouble() * swMap.tileWidth
        val worldH = swMap.heightTiles.toDouble() * swMap.tileHeight
        val minX = bounds.minX.coerceIn(0.0, worldW)
        val maxX = bounds.maxX.coerceIn(0.0, worldW)
        val minY = bounds.minY.coerceIn(0.0, worldH)
        val maxY = bounds.maxY.coerceIn(0.0, worldH)
        if (maxX <= minX || maxY <= minY) return null

        val mode = passableMode.lowercase()
        val swState = resolveSubWorldState(context, worldId)
        val effectiveMap = swState?.buildingTerrain?.collisionMap ?: swMap
        val liveBuildingCells = if (mode != "air" && swState != null) {
            collectLiveBuildingCells(swMap, swState)
        } else emptySet()

        for (attempt in 0 until maxAttempts) {
            val rx = nextDoubleRange(minX, maxX)
            val ry = nextDoubleRange(minY, maxY)
            if (isLegalPoint(effectiveMap, liveBuildingCells, region, rx, ry, mode)) {
                return ScriptPointValue(worldId, rx, ry)
            }
        }

        // Bounded deterministic cell-center fallback sweep inside bounding box
        val minCol = floor(minX / swMap.tileWidth).toInt().coerceIn(0, swMap.widthTiles - 1)
        val maxCol = floor(maxX / swMap.tileWidth).toInt().coerceIn(0, swMap.widthTiles - 1)
        val minRow = floor(minY / swMap.tileHeight).toInt().coerceIn(0, swMap.heightTiles - 1)
        val maxRow = floor(maxY / swMap.tileHeight).toInt().coerceIn(0, swMap.heightTiles - 1)
        val legalCenters = ArrayList<Position>(16)
        for (row in minRow..maxRow) {
            for (col in minCol..maxCol) {
                val cx = (col + 0.5) * swMap.tileWidth
                val cy = (row + 0.5) * swMap.tileHeight
                if (isLegalPoint(effectiveMap, liveBuildingCells, region, cx, cy, mode)) {
                    legalCenters.add(Position(cx, cy))
                }
            }
        }
        if (legalCenters.isEmpty()) return null
        val picked = legalCenters[nextInt(legalCenters.size)]
        return ScriptPointValue(worldId, picked.x, picked.y)
    }

    private fun isLegalPoint(
        map: MapDefinition,
        liveBuildingCells: Set<Pair<Int, Int>>,
        region: MapObjectDefinition,
        x: Double,
        y: Double,
        mode: String,
    ): Boolean {
        if (!region.shape.containsPoint(x, y)) return false
        val col = floor(x / map.tileWidth).toInt()
        val row = floor(y / map.tileHeight).toInt()
        if (col !in 0 until map.widthTiles || row !in 0 until map.heightTiles) return false
        val mask = map.playableZoneMask
        if (mask != null && !mask.isFullOpen && !mask.isPlayableCell(col, row)) return false
        val terrainOk = when (mode) {
            "air" -> true
            "hover" -> !map.blockingFor(MovementType.HOVER).isBlocked(col, row)
            "water" -> !map.blockingFor(MovementType.WATER).isBlocked(col, row)
            else -> !map.blockingFor(MovementType.LAND).isBlocked(col, row)
        }
        if (!terrainOk) return false
        if (mode != "air" && (col to row) in liveBuildingCells) return false
        return true
    }

    private fun collectLiveBuildingCells(map: MapDefinition, swState: StepState): Set<Pair<Int, Int>> {
        var out: HashSet<Pair<Int, Int>>? = null
        val allUnits = swState.units
        for (u in allUnits.values) {
            if (!u.alive || u.deathPending || u.reclaimed) continue
            val bld = u.definition.building ?: continue
            if (PlayableZoneRuntime.isUnitDormant(u, allUnits, map)) continue
            val cells = try {
                BuildingTerrain.footprint(map, u.position, bld.footprint, bld.anchor, clipToMap = true)
            } catch (_: Exception) {
                emptySet()
            }
            if (cells.isNotEmpty()) {
                val target = out ?: HashSet<Pair<Int, Int>>(cells.size * 2).also { out = it }
                target.addAll(cells)
            }
        }
        return out ?: emptySet()
    }

    private fun resolveSubWorldState(
        context: SimulationContext,
        worldId: String,
    ): StepState? {
        val state = context.currentStepState
        SubWorldStateMount.syncMounted(state)
        val sw = state.subWorlds
        return if (sw == null) {
            if (state.activeSubWorldId == worldId) state else null
        } else {
            sw[worldId]?.state
        }
    }

    private fun nextLongBounded(bound: Long): Long {
        // Lemire / rejection-sampling unbiased reduction on non-negative 63-bit values
        val limit = Long.MAX_VALUE - (Long.MAX_VALUE % bound)
        while (true) {
            val r = nextLong() ushr 1
            if (r < limit) return r % bound
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is MapLogicRng && s0 == other.s0 && s1 == other.s1)

    override fun hashCode(): Int = 31 * s0.hashCode() + s1.hashCode()

    companion object {
        private const val DOUBLE_UNIT: Double = 1.0 / (1L shl 53).toDouble()
        private const val DEFAULT_SEED_SALT: Long = 0x525752455F524E47L // "RWRE_RNG"
        private val FALLBACK_NONZERO_S0: Long = 0x9E3779B97F4A7C15uL.toLong()
        private val FALLBACK_NONZERO_S1: Long = 0xD1B54A32D192ED03uL.toLong()

        fun fromMatchSeed(worldSeed: Int, salt: Long = DEFAULT_SEED_SALT): MapLogicRng {
            var z = (worldSeed.toLong() shl 32) xor (worldSeed.toLong() and 0xFFFFFFFFL) xor salt
            val s0 = splitMix64Next(z).also { z += 0x9E3779B97F4A7C15uL.toLong() }
            val s1 = splitMix64Next(z)
            return MapLogicRng(s0, s1)
        }

        fun fromState(s0: Long, s1: Long): MapLogicRng = MapLogicRng(s0, s1)

        private fun splitMix64Next(seed: Long): Long {
            var z = seed + 0x9E3779B97F4A7C15uL.toLong()
            z = (z xor (z ushr 30)) * 0xBF58476D1CE4E5B9uL.toLong()
            z = (z xor (z ushr 27)) * 0x94D049BB133111EBuL.toLong()
            return z xor (z ushr 31)
        }
    }
}
