package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.AuthorizedNavigationTerrain
import com.rustedwarfare.reforge.core.sim.Position
import java.util.Collections
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Coarse strategic combat movement domain used by Phase IX skirmish AI (`ADR-019` / `SPEC §3.1`).
 *
 * Transport amphibious loading/unloading is intentionally excluded in 1.0: cross-water maps
 * automatically shift production weights toward [AIR], [NAVAL], and [AMPHIBIOUS] domains.
 */
enum class AiCombatDomain(val canCrossWater: Boolean) {
    /** Pure land / cliff-walker ground forces (`LAND`, `OVER_CLIFF`) that cannot cross deep water. */
    LAND(canCrossWater = false),

    /** Surface forces traversing both land and water without transports (`HOVER`, `OVER_CLIFF_WATER`, dual-speed). */
    AMPHIBIOUS(canCrossWater = true),

    /** Pure water-bound ships and submarines (`WATER`). */
    NAVAL(canCrossWater = true),

    /** Aircraft and gunships (`AIR`) ignoring surface terrain barriers. */
    AIR(canCrossWater = true);

    companion object {
        fun forUnit(definition: UnitDefinition): AiCombatDomain = when (definition.movement.type) {
            MovementType.AIR -> AIR
            MovementType.WATER -> NAVAL
            MovementType.HOVER, MovementType.OVER_CLIFF_WATER -> AMPHIBIOUS
            MovementType.LAND, MovementType.OVER_CLIFF, MovementType.NONE -> {
                if (definition.effectiveWaterLandSpeed != null) AMPHIBIOUS else LAND
            }
        }
    }
}

/**
 * Capability- and topology-derived progression tier (`SPEC §3.1`), independent of unit ID strings.
 */
enum class AiUnitTier(val level: Int) {
    T1(1),
    T2(2),
    T3(3),
    EXPERIMENTAL(4),
}

/**
 * Functional production-facility domain category inferred purely from [UnitDefinition] capabilities.
 */
enum class AiFactoryCategory {
    LAND,
    MECH_OR_SPECIAL,
    AIR,
    SEA,
    EXPERIMENTAL,
}

/**
 * Fog-safe bounded connectivity assessment of a strictly known 4-connected coastal water pocket
 * (`ENG-P022-002` §1–§2).
 *
 * Never merges distinct water bodies across unexplored black fog (`waterTerrain.isUnknownCell`).
 */
data class WaterBodyAssessment(
    val pocketId: Int,
    val boundedKnownWaterCells: Int,
    val touchesUnexploredFog: Boolean,
    val fogFrontierCells: Int,
    val connectsToHostileSpawnWater: Boolean,
) {
    fun isNavigableMainWater(minMainWaterCells: Int = DEFAULT_MIN_MAIN_WATER_CELLS): Boolean =
        boundedKnownWaterCells >= minMainWaterCells ||
            (connectsToHostileSpawnWater && boundedKnownWaterCells >= MIN_COASTAL_OPEN_FOG_WATER_CELLS) ||
            (touchesUnexploredFog &&
                boundedKnownWaterCells >= MIN_COASTAL_OPEN_FOG_WATER_CELLS &&
                fogFrontierCells >= MIN_OPEN_FOG_FRONTIER_CELLS)

    companion object {
        const val DEFAULT_MIN_MAIN_WATER_CELLS: Int = 64
        const val MIN_COASTAL_OPEN_FOG_WATER_CELLS: Int = 36
        const val MIN_OPEN_FOG_FRONTIER_CELLS: Int = 6
        const val BOUNDED_WATER_BFS_CAP: Int = 512
    }
}

/**
 * Per-pass cache of strictly known 4-connected water pockets (`!isUnknownCell && !isBlocked`).
 *
 * Prevents optimistic `waterTerrain.componentId` from merging a tiny fog-adjacent puddle with a
 * separate navigable sea across unexplored black fog.
 */
internal class KnownWaterPocketCache(
    private val waterTerrain: AuthorizedNavigationTerrain,
    knownHostileWaterCells: List<Pair<Int, Int>> = emptyList(),
    private val bfsCap: Int = WaterBodyAssessment.BOUNDED_WATER_BFS_CAP,
) {
    private val w: Int = waterTerrain.widthTiles
    private val h: Int = waterTerrain.heightTiles
    private val hostileWaterIndices: Set<Int> = if (knownHostileWaterCells.isEmpty() || w <= 0) {
        emptySet()
    } else {
        knownHostileWaterCells.mapTo(HashSet(knownHostileWaterCells.size * 2)) { (c, r) -> r * w + c }
    }
    private val pocketIdByCellIndex = HashMap<Int, Int>(256)
    private val assessmentsByPocketId = LinkedHashMap<Int, WaterBodyAssessment>()
    private var nextPocketId: Int = 1

    val assessments: Collection<WaterBodyAssessment> get() = assessmentsByPocketId.values

    fun assess(seedCol: Int, seedRow: Int): WaterBodyAssessment {
        if (w <= 0 || h <= 0 || seedCol !in 0 until w || seedRow !in 0 until h) {
            return EMPTY_ASSESSMENT
        }
        if (waterTerrain.isUnknownCell(seedCol, seedRow) || waterTerrain.isBlocked(seedCol, seedRow)) {
            return EMPTY_ASSESSMENT
        }
        val seedIdx = seedRow * w + seedCol
        pocketIdByCellIndex[seedIdx]?.let { pid ->
            return assessmentsByPocketId.getValue(pid)
        }

        val pocketId = nextPocketId++
        val visited = HashSet<Int>(min(bfsCap * 2, 1024))
        val fogFrontier = HashSet<Int>(64)
        val queue = IntArray(bfsCap + 4)
        var head = 0
        var tail = 0
        visited.add(seedIdx)
        queue[tail++] = seedIdx
        var connectsToHostile = seedIdx in hostileWaterIndices

        while (head < tail && tail < bfsCap) {
            val cur = queue[head++]
            val cc = cur % w
            val cr = cur / w
            for (d in 0 until 4) {
                val nc = cc + DX_CARDINAL[d]
                val nr = cr + DY_CARDINAL[d]
                if (nc !in 0 until w || nr !in 0 until h) continue
                val nIdx = nr * w + nc
                if (waterTerrain.isUnknownCell(nc, nr)) {
                    fogFrontier.add(nIdx)
                    continue
                }
                if (waterTerrain.isBlocked(nc, nr)) continue
                if (visited.add(nIdx)) {
                    if (nIdx in hostileWaterIndices) connectsToHostile = true
                    queue[tail++] = nIdx
                    if (tail >= bfsCap) break
                }
            }
        }
        while (head < tail) {
            val cur = queue[head++]
            val cc = cur % w
            val cr = cur / w
            for (d in 0 until 4) {
                val nc = cc + DX_CARDINAL[d]
                val nr = cr + DY_CARDINAL[d]
                if (nc in 0 until w && nr in 0 until h && waterTerrain.isUnknownCell(nc, nr)) {
                    fogFrontier.add(nr * w + nc)
                }
            }
        }

        val assessment = WaterBodyAssessment(
            pocketId = pocketId,
            boundedKnownWaterCells = visited.size,
            touchesUnexploredFog = fogFrontier.isNotEmpty(),
            fogFrontierCells = fogFrontier.size,
            connectsToHostileSpawnWater = connectsToHostile,
        )
        assessmentsByPocketId[pocketId] = assessment
        for (cellIdx in visited) {
            pocketIdByCellIndex[cellIdx] = pocketId
        }
        return assessment
    }

    companion object {
        private val EMPTY_ASSESSMENT = WaterBodyAssessment(
            pocketId = 0,
            boundedKnownWaterCells = 0,
            touchesUnexploredFog = false,
            fogFrontierCells = 0,
            connectsToHostileSpawnWater = false,
        )
        private val DX_CARDINAL = intArrayOf(1, -1, 0, 0)
        private val DY_CARDINAL = intArrayOf(0, 0, 1, -1)
    }
}

/**
 * Read-only effective combat domain profile for an AI seat on the current map (`ENG-P022-002`).
 *
 * Computed purely from fog-isolated [AuthorizedNavigationTerrain] and static spawn coordinates
 * supplied by [AiMatchContext] — never touches `MapDefinition` or hidden truth grids.
 *
 * Note: [hasCliffRouteToAnyEnemySpawn] lazily skips `MovementType.OVER_CLIFF` terrain lookup
 * (reporting `false`) when `!hasLandRouteToAnyEnemySpawn && hasNavigableWaterNearBase`, because
 * cliff-only routing weights are only consulted when neither a direct land route nor navigable
 * coastal water exists.
 */
data class AiDomainProfile(
    val hasLandRouteToAnyEnemySpawn: Boolean,
    val hasCliffRouteToAnyEnemySpawn: Boolean,
    val hasNavigableWaterNearBase: Boolean,
    val largestNearBaseWaterCells: Int,
    val navigableWaterComponentIds: Set<Int>,
    val allowOffensiveLandProduction: Boolean,
    val allowSeaFactory: Boolean,
    val domainWeights: Map<AiCombatDomain, Double>,
) {
    fun weightFor(domain: AiCombatDomain): Double = domainWeights[domain] ?: 0.0

    companion object {
        const val DEFAULT_COASTAL_SCAN_RADIUS_TILES: Int = 28

        /**
         * Analyzes land/island connectivity and coastal navigable water around [anchorOverrides]
         * (or [context]'s own static spawn points when [anchorOverrides] is empty).
         */
        fun analyze(
            context: AiMatchContext,
            anchorOverrides: List<Position> = emptyList(),
            minMainWaterCells: Int = WaterBodyAssessment.DEFAULT_MIN_MAIN_WATER_CELLS,
            coastalScanRadiusTiles: Int = DEFAULT_COASTAL_SCAN_RADIUS_TILES,
        ): AiDomainProfile {
            val landTerrain = context.navigationTerrain(MovementType.LAND)
            val waterTerrain = context.navigationTerrain(MovementType.WATER)
            val w = landTerrain.widthTiles
            val h = landTerrain.heightTiles
            val tw = max(1, landTerrain.tileWidth)
            val th = max(1, landTerrain.tileHeight)

            val ownWorldAnchors = anchorOverrides.ifEmpty {
                context.initialSpawnPointsByPlayer[context.playerId].orEmpty()
            }.ifEmpty {
                listOf(Position((w * tw) * 0.5, (h * th) * 0.5))
            }

            val hostileWorldAnchors = buildList {
                for ((pid, pts) in context.initialSpawnPointsByPlayer) {
                    if (context.isHostile(pid)) addAll(pts)
                }
            }

            val ownLandCells = ownWorldAnchors.mapNotNull { pos ->
                nearestPassableTile(landTerrain, worldToCol(pos.x, tw, w), worldToRow(pos.y, th, h), maxRing = 5)
            }
            val hostileLandCells = hostileWorldAnchors.mapNotNull { pos ->
                nearestPassableTile(landTerrain, worldToCol(pos.x, tw, w), worldToRow(pos.y, th, h), maxRing = 5)
            }
            val hostileWaterCells = hostileWorldAnchors.mapNotNull { pos ->
                nearestKnownPassableWaterTile(waterTerrain, worldToCol(pos.x, tw, w), worldToRow(pos.y, th, h), maxRing = 18)
            }

            val hasLandRoute = if (hostileLandCells.isEmpty()) {
                // If map lacks static hostile spawn markers, treat land as connected unless our base sits on a small closed island.
                ownLandCells.isEmpty() || !isEnclosedSmallLandIsland(landTerrain, ownLandCells)
            } else {
                ownLandCells.any { (sc, sr) ->
                    hostileLandCells.any { (gc, gr) ->
                        landTerrain.isConnected(sc, sr, gc, gr, 1) &&
                            !landTerrain.isClosedKnownIslandToFogTarget(sc, sr, gc, gr)
                    }
                }
            }

            val pocketCache = KnownWaterPocketCache(waterTerrain, hostileWaterCells)
            for (anchor in ownWorldAnchors) {
                val ac = worldToCol(anchor.x, tw, w)
                val ar = worldToRow(anchor.y, th, h)
                val rMin = max(0, ar - coastalScanRadiusTiles)
                val rMax = min(h - 1, ar + coastalScanRadiusTiles)
                val cMin = max(0, ac - coastalScanRadiusTiles)
                val cMax = min(w - 1, ac + coastalScanRadiusTiles)
                for (r in rMin..rMax) {
                    for (c in cMin..cMax) {
                        if (waterTerrain.isUnknownCell(c, r) || waterTerrain.isBlocked(c, r)) continue
                        pocketCache.assess(c, r)
                    }
                }
            }

            val navigableComponents = LinkedHashSet<Int>()
            var largestWater = 0
            for (assessment in pocketCache.assessments) {
                if (assessment.boundedKnownWaterCells > largestWater) {
                    largestWater = assessment.boundedKnownWaterCells
                }
                if (assessment.isNavigableMainWater(minMainWaterCells)) {
                    navigableComponents += assessment.pocketId
                }
            }
            val hasNavigableWater = navigableComponents.isNotEmpty()

            // Lazily query OVER_CLIFF terrain only when neither direct land route nor navigable water exists
            // (avoids allocating a 350x350 OVER_CLIFF PlanningTerrain & clearance field on standard land/island maps).
            val hasCliffRoute = if (hasLandRoute) {
                true
            } else if (hasNavigableWater) {
                false
            } else {
                val cliffTerrain = context.navigationTerrain(MovementType.OVER_CLIFF)
                val ownCliffCells = ownWorldAnchors.mapNotNull { pos ->
                    nearestPassableTile(cliffTerrain, worldToCol(pos.x, tw, w), worldToRow(pos.y, th, h), maxRing = 5)
                }
                val hostileCliffCells = hostileWorldAnchors.mapNotNull { pos ->
                    nearestPassableTile(cliffTerrain, worldToCol(pos.x, tw, w), worldToRow(pos.y, th, h), maxRing = 5)
                }
                if (hostileCliffCells.isEmpty()) {
                    false
                } else {
                    ownCliffCells.any { (sc, sr) ->
                        hostileCliffCells.any { (gc, gr) ->
                            cliffTerrain.isConnected(sc, sr, gc, gr, 1) &&
                                !cliffTerrain.isClosedKnownIslandToFogTarget(sc, sr, gc, gr)
                        }
                    }
                }
            }
            val allowSeaFactory = hasNavigableWater
            val allowOffensiveLand = hasLandRoute

            val rawWeights = EnumMapOfDomains()
            when {
                hasLandRoute && !hasNavigableWater -> {
                    rawWeights[AiCombatDomain.LAND] = 0.60
                    rawWeights[AiCombatDomain.AMPHIBIOUS] = 0.15
                    rawWeights[AiCombatDomain.AIR] = 0.25
                    rawWeights[AiCombatDomain.NAVAL] = 0.0
                }
                hasLandRoute && hasNavigableWater -> {
                    rawWeights[AiCombatDomain.LAND] = 0.35
                    rawWeights[AiCombatDomain.AMPHIBIOUS] = 0.20
                    rawWeights[AiCombatDomain.NAVAL] = 0.25
                    rawWeights[AiCombatDomain.AIR] = 0.20
                }
                !hasLandRoute && hasNavigableWater -> {
                    rawWeights[AiCombatDomain.LAND] = 0.0
                    rawWeights[AiCombatDomain.AMPHIBIOUS] = 0.30
                    rawWeights[AiCombatDomain.NAVAL] = 0.35
                    rawWeights[AiCombatDomain.AIR] = 0.35
                }
                else -> {
                    // Disconnected plateau / cliff canyon map without navigable water
                    rawWeights[AiCombatDomain.LAND] = if (hasCliffRoute) 0.20 else 0.0
                    rawWeights[AiCombatDomain.AMPHIBIOUS] = 0.35
                    rawWeights[AiCombatDomain.NAVAL] = 0.0
                    rawWeights[AiCombatDomain.AIR] = if (hasCliffRoute) 0.45 else 0.65
                }
            }
            val totalWeight = rawWeights.values.sum().takeIf { it > 0.0 } ?: 1.0
            val normalized = LinkedHashMap<AiCombatDomain, Double>(AiCombatDomain.entries.size)
            for (domain in AiCombatDomain.entries) {
                normalized[domain] = (rawWeights[domain] ?: 0.0) / totalWeight
            }

            return AiDomainProfile(
                hasLandRouteToAnyEnemySpawn = hasLandRoute,
                hasCliffRouteToAnyEnemySpawn = hasCliffRoute,
                hasNavigableWaterNearBase = hasNavigableWater,
                largestNearBaseWaterCells = largestWater,
                navigableWaterComponentIds = Collections.unmodifiableSet(navigableComponents),
                allowOffensiveLandProduction = allowOffensiveLand,
                allowSeaFactory = allowSeaFactory,
                domainWeights = Collections.unmodifiableMap(normalized),
            )
        }

        internal fun worldToCol(worldX: Double, tileWidth: Int, widthTiles: Int): Int {
            if (widthTiles <= 0) return 0
            return floor(worldX / max(1, tileWidth)).toInt().coerceIn(0, widthTiles - 1)
        }

        internal fun worldToRow(worldY: Double, tileHeight: Int, heightTiles: Int): Int {
            if (heightTiles <= 0) return 0
            return floor(worldY / max(1, tileHeight)).toInt().coerceIn(0, heightTiles - 1)
        }

        internal fun nearestPassableTile(
            terrain: AuthorizedNavigationTerrain,
            centerCol: Int,
            centerRow: Int,
            maxRing: Int,
        ): Pair<Int, Int>? {
            val w = terrain.widthTiles
            val h = terrain.heightTiles
            if (w <= 0 || h <= 0) return null
            val cc = centerCol.coerceIn(0, w - 1)
            val cr = centerRow.coerceIn(0, h - 1)
            if (!terrain.isBlocked(cc, cr)) return cc to cr
            for (ring in 1..maxRing) {
                for (dy in -ring..ring) {
                    val r = cr + dy
                    if (r !in 0 until h) continue
                    for (dx in -ring..ring) {
                        if (kotlin.math.abs(dx) != ring && kotlin.math.abs(dy) != ring) continue
                        val c = cc + dx
                        if (c in 0 until w && !terrain.isBlocked(c, r)) {
                            return c to r
                        }
                    }
                }
            }
            return null
        }

        internal fun nearestKnownPassableWaterTile(
            waterTerrain: AuthorizedNavigationTerrain,
            centerCol: Int,
            centerRow: Int,
            maxRing: Int,
        ): Pair<Int, Int>? {
            val w = waterTerrain.widthTiles
            val h = waterTerrain.heightTiles
            if (w <= 0 || h <= 0) return null
            val cc = centerCol.coerceIn(0, w - 1)
            val cr = centerRow.coerceIn(0, h - 1)
            for (ring in 0..maxRing) {
                for (dy in -ring..ring) {
                    val r = cr + dy
                    if (r !in 0 until h) continue
                    for (dx in -ring..ring) {
                        if (ring > 0 && kotlin.math.abs(dx) != ring && kotlin.math.abs(dy) != ring) continue
                        val c = cc + dx
                        if (c in 0 until w &&
                            !waterTerrain.isUnknownCell(c, r) &&
                            !waterTerrain.isBlocked(c, r)
                        ) {
                            return c to r
                        }
                    }
                }
            }
            return null
        }

        private fun isEnclosedSmallLandIsland(
            landTerrain: AuthorizedNavigationTerrain,
            ownLandCells: List<Pair<Int, Int>>,
        ): Boolean {
            val (sc, sr) = ownLandCells.firstOrNull() ?: return false
            val w = landTerrain.widthTiles
            val h = landTerrain.heightTiles
            val cap = 400
            val visited = HashSet<Int>(512)
            val queue = IntArray(cap + 4)
            var head = 0
            var tail = 0
            val startIdx = sr * w + sc
            visited.add(startIdx)
            queue[tail++] = startIdx
            while (head < tail && tail < cap) {
                val cur = queue[head++]
                val cc = cur % w
                val cr = cur / w
                for (d in 0 until 4) {
                    val nc = cc + DX[d]
                    val nr = cr + DY[d]
                    if (nc !in 0 until w || nr !in 0 until h) continue
                    if (landTerrain.isUnknownCell(nc, nr)) return false
                    if (landTerrain.isBlocked(nc, nr)) continue
                    val nIdx = nr * w + nc
                    if (visited.add(nIdx)) {
                        queue[tail++] = nIdx
                        if (tail >= cap) return false
                    }
                }
            }
            return tail < cap
        }

        private fun EnumMapOfDomains(): java.util.EnumMap<AiCombatDomain, Double> =
            java.util.EnumMap(AiCombatDomain::class.java)

        private val DX = intArrayOf(1, -1, 0, 0)
        private val DY = intArrayOf(0, 0, 1, -1)
    }
}
