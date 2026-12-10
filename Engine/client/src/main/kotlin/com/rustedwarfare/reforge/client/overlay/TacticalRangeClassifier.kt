package com.rustedwarfare.reforge.client.overlay
import com.rustedwarfare.reforge.core.content.NuclearSiloKind
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.Position
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import com.rustedwarfare.reforge.client.*

/**
 * Semantic classification for battlefield and minimap range/sight rings (`D-127 §3.3`).
 * Strictly derived via runtime unit capability introspection — zero unit ID hardcoding.
 */
internal enum class SemanticRangeKind {
    /** Ground or general-purpose primary weapon range (pale amber-gold-white + optional dashed min range). */
    GROUND_GENERAL,

    /** Air-only anti-air / interceptor range (cyan-blue). */
    AIR_ONLY,

    /** Sea / anti-submarine-only weapon range (sea-blue / indigo). */
    SEA_ASW_ONLY,

    /** Recon / radar vision radius (pale grey-white dashed; buildings only, never ordinary combat units). */
    SIGHT_RECON,

    /** Non-combat repair / maintenance support range (sky-cyan-white). */
    REPAIR_SUPPORT,
}

/** One semantic ring to render around a world position. */
internal data class SemanticRangeRing(
    val kind: SemanticRangeKind,
    val maxRadiusWorld: Double,
    val minRadiusWorld: Double = 0.0,
    val dashed: Boolean = false,
)

/** One clipped strategic coverage projection to render on the minimap. */
internal data class MinimapStrategicProjection(
    val center: Position,
    val radiusWorld: Double,
    val kind: SemanticRangeKind,
    val dashed: Boolean = false,
)

/**
 * Pure capability-introspection classifier for semantic range/sight rings and strategic minimap
 * coverage projections. Strictly forbids unit-ID hardcoding so any custom content pack works out
 * of the box.
 */
internal object TacticalRangeClassifier {
    /** Minimum sight range (in tiles) for an unarmed building to be classified as a recon/radar facility. */
    const val RECON_UNARMED_SIGHT_TILES: Int = 18

    /** Minimum sight range (in tiles) for an armed building whose vision clearly exceeds weapon reach. */
    const val RECON_ARMED_SIGHT_TILES: Int = 22

    /** World-unit weapon range threshold for projecting strategic facility coverage onto the minimap. */
    const val STRATEGIC_WEAPON_RANGE_WORLD: Double = 420.0

    /** World-unit sight radius threshold for projecting strategic recon/radar coverage onto the minimap. */
    const val STRATEGIC_SIGHT_RANGE_WORLD: Double = 420.0

    private const val MAX_CACHED_DEFINITIONS = 512

    private class CachedRingVariants(
        var normal20: List<SemanticRangeRing>? = null,
        var preview20: List<SemanticRangeRing>? = null,
        var other: HashMap<Int, List<SemanticRangeRing>>? = null,
    )

    private val ringCache = IdentityHashMap<UnitDefinition, CachedRingVariants>(128)

    /**
     * Classifies semantic rings for a unit definition in selected or pre-placement hover state.
     *
     * @param isPlacementPreview `true` during building construction/blueprint placement hover;
     *   `false` during normal unit/building selection.
     */
    fun classifyRings(
        def: UnitDefinition,
        tileWidth: Int = 20,
        isPlacementPreview: Boolean = false,
        repairRangeWorld: Double? = null,
    ): List<SemanticRangeRing> {
        val safeTileWInt = tileWidth.coerceAtLeast(1)
        if (repairRangeWorld == null) {
            synchronized(ringCache) {
                val entry = ringCache[def]
                if (entry != null) {
                    val cached = if (safeTileWInt == 20) {
                        if (isPlacementPreview) entry.preview20 else entry.normal20
                    } else {
                        entry.other?.get((safeTileWInt shl 1) or if (isPlacementPreview) 1 else 0)
                    }
                    if (cached != null) return cached
                }
            }
            val computed = Collections.unmodifiableList(
                computeClassifyRings(def, safeTileWInt, isPlacementPreview, repairRangeWorld = null),
            )
            synchronized(ringCache) {
                if (ringCache.size >= MAX_CACHED_DEFINITIONS) ringCache.clear()
                val entry = ringCache[def] ?: CachedRingVariants().also { ringCache[def] = it }
                if (safeTileWInt == 20) {
                    if (isPlacementPreview) entry.preview20 = computed else entry.normal20 = computed
                } else {
                    val map = entry.other ?: HashMap<Int, List<SemanticRangeRing>>(2).also { entry.other = it }
                    map[(safeTileWInt shl 1) or if (isPlacementPreview) 1 else 0] = computed
                }
            }
            return computed
        }
        return computeClassifyRings(def, safeTileWInt, isPlacementPreview, repairRangeWorld)
    }

    private fun computeClassifyRings(
        def: UnitDefinition,
        safeTileWInt: Int,
        isPlacementPreview: Boolean,
        repairRangeWorld: Double?,
    ): List<SemanticRangeRing> {
        val rings = ArrayList<SemanticRangeRing>(3)
        val safeTileW = safeTileWInt.toDouble()
        var primaryWeaponRange = 0.0

        // 1. Nuclear silo / strategic interceptor capabilities
        val silo = def.nuclearSilo
        if (silo != null) {
            when (silo.kind) {
                NuclearSiloKind.LAUNCHER -> {
                    val range = def.nuclearOrdnanceRange
                    val minR = range?.start ?: 260.0
                    val maxR = range?.endInclusive ?: 9999.0
                    rings.add(SemanticRangeRing(SemanticRangeKind.GROUND_GENERAL, maxR, minRadiusWorld = minR))
                    primaryWeaponRange = max(primaryWeaponRange, maxR)
                }
                NuclearSiloKind.INTERCEPTOR -> {
                    val maxR = def.nuclearOrdnanceRange?.endInclusive ?: 1600.0
                    rings.add(SemanticRangeRing(SemanticRangeKind.AIR_ONLY, maxR))
                    primaryWeaponRange = max(primaryWeaponRange, maxR)
                }
            }
        }

        // 2. Combat weapon capabilities introspected from named weapons / combat profile
        val combat = def.combat
        if (combat != null && def.canAttackUnits) {
            val allNamed = combat.namedWeapons?.ordered
            var hasShootableNamed = false
            if (allNamed != null) {
                for (i in 0 until allNamed.size) {
                    if (allNamed[i].canShoot) {
                        hasShootableNamed = true
                        break
                    }
                }
            }
            if (allNamed != null && hasShootableNamed) {
                var groundMax = 0.0
                var groundMin = Double.POSITIVE_INFINITY
                var airOnlyMax = 0.0
                var airOnlyMin = Double.POSITIVE_INFINITY
                var seaOnlyMax = 0.0
                var seaOnlyMin = Double.POSITIVE_INFINITY
                var hasAnyGround = false
                var hasAnyAir = false
                var hasAnySea = false

                for (i in 0 until allNamed.size) {
                    val w = allNamed[i]
                    if (!w.canShoot) continue
                    val r = w.maximumRange ?: combat.attackRange
                    if (r <= 0.0) continue
                    val land = w.canAttackLandUnits
                    val air = w.canAttackFlyingUnits
                    val sea = w.canAttackUnderwaterUnits
                    if (land) hasAnyGround = true
                    if (air) hasAnyAir = true
                    if (sea) hasAnySea = true

                    when {
                        air && !land && !sea -> {
                            if (r > airOnlyMax) airOnlyMax = r
                            if (w.minimumRange < airOnlyMin) airOnlyMin = w.minimumRange
                        }
                        sea && !land && !air -> {
                            if (r > seaOnlyMax) seaOnlyMax = r
                            if (w.minimumRange < seaOnlyMin) seaOnlyMin = w.minimumRange
                        }
                        land || (air && sea) -> {
                            if (r > groundMax) groundMax = r
                            if (w.minimumRange < groundMin) groundMin = w.minimumRange
                        }
                    }
                }

                if (groundMax > 0.0) {
                    val minR = if (groundMin.isFinite() && groundMin > 0.0) groundMin else 0.0
                    rings.add(SemanticRangeRing(SemanticRangeKind.GROUND_GENERAL, groundMax, minRadiusWorld = minR))
                    primaryWeaponRange = max(primaryWeaponRange, groundMax)
                    // Add secondary air-only ring only when dedicated AA reaches meaningfully beyond primary ground reach
                    if (airOnlyMax > groundMax * 1.08) {
                        val aMin = if (airOnlyMin.isFinite() && airOnlyMin > 0.0) airOnlyMin else 0.0
                        rings.add(SemanticRangeRing(SemanticRangeKind.AIR_ONLY, airOnlyMax, minRadiusWorld = aMin))
                        primaryWeaponRange = max(primaryWeaponRange, airOnlyMax)
                    }
                    if (seaOnlyMax > groundMax * 1.08) {
                        val sMin = if (seaOnlyMin.isFinite() && seaOnlyMin > 0.0) seaOnlyMin else 0.0
                        rings.add(SemanticRangeRing(SemanticRangeKind.SEA_ASW_ONLY, seaOnlyMax, minRadiusWorld = sMin))
                        primaryWeaponRange = max(primaryWeaponRange, seaOnlyMax)
                    }
                } else if (airOnlyMax > 0.0 && !hasAnyGround && !hasAnySea) {
                    val aMin = if (airOnlyMin.isFinite() && airOnlyMin > 0.0) airOnlyMin else 0.0
                    rings.add(SemanticRangeRing(SemanticRangeKind.AIR_ONLY, airOnlyMax, minRadiusWorld = aMin))
                    primaryWeaponRange = max(primaryWeaponRange, airOnlyMax)
                } else if (seaOnlyMax > 0.0 && !hasAnyGround && !hasAnyAir) {
                    val sMin = if (seaOnlyMin.isFinite() && seaOnlyMin > 0.0) seaOnlyMin else 0.0
                    rings.add(SemanticRangeRing(SemanticRangeKind.SEA_ASW_ONLY, seaOnlyMax, minRadiusWorld = sMin))
                    primaryWeaponRange = max(primaryWeaponRange, seaOnlyMax)
                } else {
                    val maxR = def.effectiveMaxAttackRange
                    if (maxR > 0.0) {
                        val kind = when {
                            hasAnyAir && !hasAnyGround && !hasAnySea -> SemanticRangeKind.AIR_ONLY
                            hasAnySea && !hasAnyGround && !hasAnyAir -> SemanticRangeKind.SEA_ASW_ONLY
                            else -> SemanticRangeKind.GROUND_GENERAL
                        }
                        rings.add(SemanticRangeRing(kind, maxR, minRadiusWorld = def.effectiveMinAttackRange))
                        primaryWeaponRange = max(primaryWeaponRange, maxR)
                    }
                }
            } else {
                val maxR = def.effectiveMaxAttackRange
                if (maxR > 0.0) {
                    // When namedWeapons is null, UnitDefinition.canAttackLandUnits always defaults to true;
                    // respect explicit air-only / sea-only authored capabilities instead of masking them.
                    val isAirOnly = def.authoredAirCombat && !def.authoredWaterCombat && def.fixedUnderwaterTarget == null
                    val isSeaOnly = (def.authoredWaterCombat || def.fixedUnderwaterTarget != null || def.submarine != null) && !def.authoredAirCombat
                    val kind = when {
                        isAirOnly -> SemanticRangeKind.AIR_ONLY
                        isSeaOnly -> SemanticRangeKind.SEA_ASW_ONLY
                        else -> SemanticRangeKind.GROUND_GENERAL
                    }
                    rings.add(SemanticRangeRing(kind, maxR, minRadiusWorld = def.effectiveMinAttackRange))
                    primaryWeaponRange = max(primaryWeaponRange, maxR)
                }
            }
        } else if (def.pointDefense?.let { it.range > 0.0 } == true && rings.isEmpty()) {
            val pdRange = checkNotNull(def.pointDefense).range
            rings.add(SemanticRangeRing(SemanticRangeKind.AIR_ONLY, pdRange))
            primaryWeaponRange = max(primaryWeaponRange, pdRange)
        } else if (def.nuclearOrdnanceRange != null && rings.isEmpty()) {
            val r = checkNotNull(def.nuclearOrdnanceRange)
            if (r.endInclusive > 0.0) {
                rings.add(SemanticRangeRing(SemanticRangeKind.AIR_ONLY, r.endInclusive, minRadiusWorld = r.start))
                primaryWeaponRange = max(primaryWeaponRange, r.endInclusive)
            }
        }

        // 3. Repair / maintenance support range (when unarmed)
        if (rings.isEmpty() && repairRangeWorld != null && repairRangeWorld > 0.0) {
            rings.add(SemanticRangeRing(SemanticRangeKind.REPAIR_SUPPORT, repairRangeWorld))
            primaryWeaponRange = max(primaryWeaponRange, repairRangeWorld)
        }

        // 4. Recon / radar sight ring (ONLY for recon/radar buildings — never ordinary mobile combat units)
        if (def.building != null && isReconOrRadarBuilding(def, safeTileW, primaryWeaponRange, isPlacementPreview)) {
            val sightWorld = def.fogOfWarSightRange * safeTileW
            if (sightWorld > 0.0) {
                rings.add(SemanticRangeRing(SemanticRangeKind.SIGHT_RECON, sightWorld, dashed = true))
            }
        }

        return rings
    }

    /**
     * Pure capability predicate identifying recon/radar buildings that warrant a subtle dashed sight ring.
     * Ordinary combat units (`def.building == null`) strictly return `false`.
     */
    fun isReconOrRadarBuilding(
        def: UnitDefinition,
        tileWidth: Double = 20.0,
        primaryWeaponRange: Double = def.effectiveMaxAttackRange,
        isPlacementPreview: Boolean = false,
    ): Boolean {
        if (def.building == null) return false
        val sightTiles = def.fogOfWarSightRange
        if (sightTiles <= 0) return false
        val sightWorld = sightTiles * tileWidth.coerceAtLeast(1.0)
        val hasOffense = def.canAttackUnits || def.nuclearSilo != null || def.pointDefense != null
        if (!hasOffense && (sightTiles >= RECON_UNARMED_SIGHT_TILES || def.showRangeUIGuide)) {
            return true
        }
        if (sightTiles >= RECON_ARMED_SIGHT_TILES && sightWorld > primaryWeaponRange * 1.25) {
            return true
        }
        return false
    }

    /**
     * Introspects whether a building qualifies for strategic range/sight projection on the minimap.
     * Strictly zero unit-ID hardcoding.
     */
    fun strategicMinimapProjections(
        def: UnitDefinition,
        center: Position,
        tileWidth: Int = 20,
        isPlacementPreview: Boolean = false,
    ): List<MinimapStrategicProjection> {
        if (def.building == null) return emptyList()
        val rings = classifyRings(def, tileWidth = tileWidth, isPlacementPreview = isPlacementPreview)
        if (rings.isEmpty()) return emptyList()
        val isNuclear = def.nuclearSilo != null
        val out = ArrayList<MinimapStrategicProjection>(2)
        for (i in 0 until rings.size) {
            val ring = rings[i]
            val qualifies = when (ring.kind) {
                SemanticRangeKind.SIGHT_RECON -> ring.maxRadiusWorld >= STRATEGIC_SIGHT_RANGE_WORLD
                SemanticRangeKind.REPAIR_SUPPORT -> false
                else -> isNuclear || ring.maxRadiusWorld >= STRATEGIC_WEAPON_RANGE_WORLD
            }
            if (!qualifies) continue
            // For global-range nuclear launchers, project the minimum safety exclusion ring on minimap if max exceeds map
            if (isNuclear && def.nuclearSilo?.kind == NuclearSiloKind.LAUNCHER && ring.minRadiusWorld > 0.0) {
                out.add(MinimapStrategicProjection(center, ring.minRadiusWorld, ring.kind, dashed = true))
            } else {
                out.add(MinimapStrategicProjection(center, ring.maxRadiusWorld, ring.kind, dashed = ring.dashed))
            }
        }
        return out
    }

    /**
     * Zero-allocation variant of [clippedCircleSegments] writing clipped `(x0, y0, x1, y1)` quads
     * directly into [outCoords] and returning the exact number of written floats (a multiple of 4).
     * Never allocates or copies [outCoords], even when [dashed] is `true` or chords clip against
     * `[minX, maxX] x [minY, maxY]`.
     */
    fun clippedCircleSegmentsInto(
        cx: Float,
        cy: Float,
        radiusPx: Float,
        minX: Float,
        minY: Float,
        maxX: Float,
        maxY: Float,
        outCoords: FloatArray,
        segments: Int = 72,
        dashed: Boolean = false,
    ): Int {
        if (radiusPx <= 1f || maxX <= minX || maxY <= minY) return 0
        val n = segments.coerceIn(24, 144)
        require(outCoords.size >= n * 4) {
            "outCoords size ${outCoords.size} is smaller than required ${n * 4} for $n segments"
        }
        var count = 0
        val step = (2.0 * Math.PI) / n
        for (i in 0 until n) {
            if (dashed && (i and 1) == 1) continue
            val a0 = i * step
            val a1 = (i + 1) * step
            val x0 = cx + (cos(a0) * radiusPx).toFloat()
            val y0 = cy + (sin(a0) * radiusPx).toFloat()
            val x1 = cx + (cos(a1) * radiusPx).toFloat()
            val y1 = cy + (sin(a1) * radiusPx).toFloat()
            if (clipSegment(x0, y0, x1, y1, minX, minY, maxX, maxY, outCoords, count)) {
                count += 4
            }
        }
        return count
    }

    /**
     * Samples a circle in minimap coordinates and clips every chord segment strictly inside
     * `[minX, maxX] x [minY, maxY]` using Liang-Barsky clipping so strategic projections never
     * bleed outside the minimap frame.
     */
    fun clippedCircleSegments(
        cx: Float,
        cy: Float,
        radiusPx: Float,
        minX: Float,
        minY: Float,
        maxX: Float,
        maxY: Float,
        segments: Int = 72,
        dashed: Boolean = false,
        outCoords: FloatArray? = null,
    ): FloatArray {
        if (radiusPx <= 1f || maxX <= minX || maxY <= minY) return FloatArray(0)
        val n = segments.coerceIn(24, 144)
        val buf = if (outCoords != null && outCoords.size >= n * 4) outCoords else FloatArray(n * 4)
        val count = clippedCircleSegmentsInto(
            cx = cx,
            cy = cy,
            radiusPx = radiusPx,
            minX = minX,
            minY = minY,
            maxX = maxX,
            maxY = maxY,
            outCoords = buf,
            segments = n,
            dashed = dashed,
        )
        return if (count == buf.size) buf else buf.copyOf(count)
    }

    private fun clipSegment(
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        minX: Float,
        minY: Float,
        maxX: Float,
        maxY: Float,
        out: FloatArray,
        offset: Int,
    ): Boolean {
        val dx = x1 - x0
        val dy = y1 - y0
        var t0 = 0f
        var t1 = 1f
        fun clip(p: Float, q: Float): Boolean {
            if (p == 0f) return q >= 0f
            val r = q / p
            if (p < 0f) {
                if (r > t1) return false
                if (r > t0) t0 = r
            } else {
                if (r < t0) return false
                if (r < t1) t1 = r
            }
            return true
        }
        if (!clip(-dx, x0 - minX)) return false
        if (!clip(dx, maxX - x0)) return false
        if (!clip(-dy, y0 - minY)) return false
        if (!clip(dy, maxY - y0)) return false
        out[offset] = x0 + t0 * dx
        out[offset + 1] = y0 + t0 * dy
        out[offset + 2] = x0 + t1 * dx
        out[offset + 3] = y0 + t1 * dy
        return true
    }
}
