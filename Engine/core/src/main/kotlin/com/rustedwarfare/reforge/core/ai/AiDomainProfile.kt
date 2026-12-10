package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.AuthorizedNavigationTerrain
import com.rustedwarfare.reforge.core.sim.MatchPlayerStatus
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import java.util.Collections
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Dynamic three-state connectivity classification between an AI's home base and all currently
 * active (non-eliminated) hostile anchors (`ENG-P025-009` / `ADR-019`).
 */
enum class AiTheatreConnectivity {
    /** Every active hostile anchor is land-connected (traditional land or land-dominant coastal play). */
    ALL_LAND_CONNECTED,

    /** At least one active hostile anchor is land-connected AND at least one requires cross-water/air travel. */
    MIXED_LAND_AND_SEA,

    /** No active hostile anchor is land-connected (all remaining active enemies are cross-sea or cliff-isolated). */
    ALL_CROSS_SEA,
}

/**
 * Shared fog-safe single source of truth for active (non-eliminated) hostile anchors (`ENG-P025-009`).
 *
 * Uses strictly public elimination state ([PlayerObservation.matchOutcome]) plus legal own/shared
 * vision and remembered hostile buildings — zero fog maphack.
 */
internal object AiActiveHostileAnchors {
    private const val COARSE_ANCHOR_BUCKET_TILES: Int = 4

    fun isActiveHostilePlayer(
        context: AiMatchContext,
        observation: PlayerObservation?,
        playerId: String,
    ): Boolean {
        if (!context.isHostile(playerId)) return false
        val status = observation?.matchOutcome?.statusOf(playerId)
        return status != MatchPlayerStatus.ELIMINATED
    }

    fun activeHostileSpawnAnchors(
        context: AiMatchContext,
        observation: PlayerObservation? = null,
    ): List<Position> = buildList {
        for ((pid, pts) in context.initialSpawnPointsByPlayer) {
            if (isActiveHostilePlayer(context, observation, pid)) {
                addAll(pts)
            }
        }
    }

    /**
     * Collects deduplicated active hostile anchors:
     * 1. Initial spawn points of all non-eliminated hostile seats;
     * 2. Currently visible alive buildings owned by non-eliminated hostile seats;
     * 3. Optional remembered hostile building positions supplied by [AiIntelAndThreatTracker].
     */
    fun activeHostileAnchors(
        context: AiMatchContext,
        observation: PlayerObservation? = null,
        extraActiveHostileAnchors: Collection<Position> = emptyList(),
    ): List<Position> {
        val tw = max(1, observation?.tileWidth ?: context.rules.tileWidth)
        val th = max(1, observation?.tileHeight ?: context.rules.tileHeight)
        val bucketPxX = (tw * COARSE_ANCHOR_BUCKET_TILES).toDouble()
        val bucketPxY = (th * COARSE_ANCHOR_BUCKET_TILES).toDouble()
        val seenBuckets = HashSet<Long>(16)
        val out = ArrayList<Position>(16)

        fun addDeduplicated(pos: Position) {
            val bx = floor(pos.x / bucketPxX).toLong()
            val by = floor(pos.y / bucketPxY).toLong()
            val key = (bx shl 32) xor (by and 0xffffffffL)
            if (seenBuckets.add(key)) {
                out += pos
            }
        }

        for ((pid, pts) in context.initialSpawnPointsByPlayer) {
            if (!isActiveHostilePlayer(context, observation, pid)) continue
            for (pt in pts) addDeduplicated(pt)
        }
        if (observation != null) {
            val defs = context.unitDefinitions
            for (u in observation.units) {
                if (!u.alive || !isActiveHostilePlayer(context, observation, u.ownerPlayerId)) continue
                if (defs[u.typeId]?.building != null) {
                    addDeduplicated(u.position)
                }
            }
        }
        for (extra in extraActiveHostileAnchors) {
            addDeduplicated(extra)
        }
        return out
    }

    /**
     * Lightweight deterministic signature capturing active (non-eliminated) hostile seats and
     * coarse known/remembered hostile building buckets so [AiEconomyExpansionPolicy] immediately
     * invalidates its cached [AiDomainProfile] when a same-shore enemy is eliminated or a forward
     * enemy base is discovered.
     */
    fun activeHostileSeatSignature(
        context: AiMatchContext,
        observation: PlayerObservation? = null,
        extraActiveHostileAnchors: Collection<Position> = emptyList(),
    ): Int {
        var hash = 17
        for ((pid, _) in context.initialSpawnPointsByPlayer) {
            if (!context.isHostile(pid)) continue
            val active = if (isActiveHostilePlayer(context, observation, pid)) 1 else 0
            hash = hash * 31 + pid.hashCode()
            hash = hash * 31 + active
        }
        val tw = max(1, observation?.tileWidth ?: context.rules.tileWidth)
        val th = max(1, observation?.tileHeight ?: context.rules.tileHeight)
        val bucketPxX = (tw * 8).toDouble()
        val bucketPxY = (th * 8).toDouble()
        var extraXor = 0L
        var extraCount = 0
        val seen = HashSet<Long>(8)
        if (observation != null) {
            val defs = context.unitDefinitions
            for (u in observation.units) {
                if (!u.alive || !isActiveHostilePlayer(context, observation, u.ownerPlayerId)) continue
                if (defs[u.typeId]?.building != null) {
                    val key = (floor(u.position.x / bucketPxX).toLong() shl 32) xor
                        (floor(u.position.y / bucketPxY).toLong() and 0xffffffffL)
                    if (seen.add(key)) {
                        extraXor = extraXor xor (key * -7046029254386353131L)
                        extraCount++
                    }
                }
            }
        }
        for (pos in extraActiveHostileAnchors) {
            val key = (floor(pos.x / bucketPxX).toLong() shl 32) xor
                (floor(pos.y / bucketPxY).toLong() and 0xffffffffL)
            if (seen.add(key)) {
                extraXor = extraXor xor (key * -7046029254386353131L)
                extraCount++
            }
        }
        hash = hash * 31 + extraCount
        hash = hash * 31 + (extraXor xor (extraXor ushr 32)).toInt()
        return hash
    }
}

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
    val theatreConnectivity: AiTheatreConnectivity = if (hasLandRouteToAnyEnemySpawn) {
        AiTheatreConnectivity.ALL_LAND_CONNECTED
    } else {
        AiTheatreConnectivity.ALL_CROSS_SEA
    },
) {
    val hasCrossSeaActiveEnemy: Boolean
        get() = theatreConnectivity != AiTheatreConnectivity.ALL_LAND_CONNECTED

    fun weightFor(domain: AiCombatDomain): Double = domainWeights[domain] ?: 0.0

    companion object {
        const val DEFAULT_COASTAL_SCAN_RADIUS_TILES: Int = 28
        const val MAX_DYNAMIC_COASTAL_SCAN_RADIUS_TILES: Int = 72
        private const val WIDE_MAIN_SEA_SPAN_CELLS: Int = 12
        private const val FLANK_WIDE_MAIN_SEA_SPAN_CELLS: Int = 10

        /**
         * Scales coastal water detection radius dynamically to map size so large maritime maps
         * (e.g. `270x80` maps where spawns sit `32–42` tiles inland from the coast) reliably discover
         * navigable main water once explored, while compact `<= 56`-tile maps keep their tight `28`-tile
         * coastal horizon (`ENG-P025-002` / `SPEC §2.2`).
         */
        fun computeDynamicCoastalScanRadius(widthTiles: Int, heightTiles: Int): Int {
            val mapExtent = max(widthTiles, heightTiles)
            if (mapExtent <= 0) return DEFAULT_COASTAL_SCAN_RADIUS_TILES
            return max(DEFAULT_COASTAL_SCAN_RADIUS_TILES, min(MAX_DYNAMIC_COASTAL_SCAN_RADIUS_TILES, mapExtent / 2))
                .coerceAtMost(mapExtent)
        }

        /**
         * Analyzes active-hostile land/island connectivity and coastal navigable water around [anchorOverrides]
         * (or [context]'s own static spawn points when [anchorOverrides] is empty).
         *
         * When [observation] is supplied, eliminated hostile seats (`MatchPlayerStatus.ELIMINATED`)
         * are excluded and visible/remembered hostile buildings are merged via [AiActiveHostileAnchors]
         * (`ENG-P025-009` / `ADR-019`).
         */
        fun analyze(
            context: AiMatchContext,
            anchorOverrides: List<Position> = emptyList(),
            minMainWaterCells: Int = WaterBodyAssessment.DEFAULT_MIN_MAIN_WATER_CELLS,
            coastalScanRadiusTiles: Int = -1,
            observation: PlayerObservation? = null,
            extraActiveHostileAnchors: Collection<Position> = emptyList(),
        ): AiDomainProfile {
            val landTerrain = context.navigationTerrain(MovementType.LAND)
            val waterTerrain = context.navigationTerrain(MovementType.WATER)
            val w = landTerrain.widthTiles
            val h = landTerrain.heightTiles
            val tw = max(1, landTerrain.tileWidth)
            val th = max(1, landTerrain.tileHeight)
            val effectiveCoastalRadius = if (coastalScanRadiusTiles > 0) {
                coastalScanRadiusTiles
            } else {
                computeDynamicCoastalScanRadius(w, h)
            }

            val ownWorldAnchors = anchorOverrides.ifEmpty {
                context.initialSpawnPointsByPlayer[context.playerId].orEmpty()
            }.ifEmpty {
                listOf(Position((w * tw) * 0.5, (h * th) * 0.5))
            }

            val hostileWorldAnchors = AiActiveHostileAnchors.activeHostileAnchors(
                context = context,
                observation = observation,
                extraActiveHostileAnchors = extraActiveHostileAnchors,
            )

            val ownLandCells = ownWorldAnchors.mapNotNull { pos ->
                nearestPassableTile(landTerrain, worldToCol(pos.x, tw, w), worldToRow(pos.y, th, h), maxRing = 5)
            }
            val hostileLandCells = hostileWorldAnchors.mapNotNull { pos ->
                nearestPassableTile(landTerrain, worldToCol(pos.x, tw, w), worldToRow(pos.y, th, h), maxRing = 5)
            }
            val hostileWaterCells = hostileWorldAnchors.mapNotNull { pos ->
                nearestKnownPassableWaterTile(
                    waterTerrain,
                    worldToCol(pos.x, tw, w),
                    worldToRow(pos.y, th, h),
                    maxRing = min(36, max(18, max(w, h) / 4)),
                )
            }

            val pocketCache = KnownWaterPocketCache(waterTerrain, hostileWaterCells)
            for (anchor in ownWorldAnchors) {
                val ac = worldToCol(anchor.x, tw, w)
                val ar = worldToRow(anchor.y, th, h)
                val rMin = max(0, ar - effectiveCoastalRadius)
                val rMax = min(h - 1, ar + effectiveCoastalRadius)
                val cMin = max(0, ac - effectiveCoastalRadius)
                val cMax = min(w - 1, ac + effectiveCoastalRadius)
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

            val theatreConnectivity: AiTheatreConnectivity
            val hasLandRoute: Boolean
            if (hostileLandCells.isEmpty()) {
                // If map lacks active hostile anchors, treat land as connected unless our base sits on a small closed island.
                val connected = ownLandCells.isEmpty() || !isEnclosedSmallLandIsland(landTerrain, ownLandCells)
                hasLandRoute = connected
                theatreConnectivity = if (connected) {
                    AiTheatreConnectivity.ALL_LAND_CONNECTED
                } else {
                    AiTheatreConnectivity.ALL_CROSS_SEA
                }
            } else {
                val strictKnownReaches = ownLandCells.map { (sc, sr) ->
                    computeStrictKnownLandReach(landTerrain, sc, sr)
                }
                var anyLandConnected = false
                var anyCrossSea = false
                for ((gc, gr) in hostileLandCells) {
                    val anchorLandConnected = isHostileGoalLandConnected(
                        landTerrain = landTerrain,
                        waterTerrain = waterTerrain,
                        pocketCache = pocketCache,
                        minMainWaterCells = minMainWaterCells,
                        hasNavigableWater = hasNavigableWater,
                        ownLandCells = ownLandCells,
                        strictKnownReaches = strictKnownReaches,
                        gc = gc,
                        gr = gr,
                        goalIdx = gr * w + gc,
                    )
                    if (anchorLandConnected) {
                        anyLandConnected = true
                    } else {
                        anyCrossSea = true
                    }
                }
                hasLandRoute = anyLandConnected
                theatreConnectivity = when {
                    anyLandConnected && anyCrossSea -> AiTheatreConnectivity.MIXED_LAND_AND_SEA
                    anyLandConnected -> AiTheatreConnectivity.ALL_LAND_CONNECTED
                    else -> AiTheatreConnectivity.ALL_CROSS_SEA
                }
            }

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
                theatreConnectivity = theatreConnectivity,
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

        private fun isHostileGoalLandConnected(
            landTerrain: AuthorizedNavigationTerrain,
            waterTerrain: AuthorizedNavigationTerrain,
            pocketCache: KnownWaterPocketCache,
            minMainWaterCells: Int,
            hasNavigableWater: Boolean,
            ownLandCells: List<Pair<Int, Int>>,
            strictKnownReaches: List<StrictKnownLandReach>,
            gc: Int,
            gr: Int,
            goalIdx: Int,
        ): Boolean {
            for (ownIdx in ownLandCells.indices) {
                val (sc, sr) = ownLandCells[ownIdx]
                if (!landTerrain.isConnected(sc, sr, gc, gr, 1)) continue
                val reach = strictKnownReaches[ownIdx]
                if (reach.visited[goalIdx]) return true
                if (!reach.touchesUnknown) continue
                if (landTerrain.isClosedKnownIslandToFogTarget(sc, sr, gc, gr)) continue
                if (hasNavigableWater && isBlockedByKnownSeaBarrier(
                        landTerrain = landTerrain,
                        waterTerrain = waterTerrain,
                        pocketCache = pocketCache,
                        minMainWaterCells = minMainWaterCells,
                        sc = sc,
                        sr = sr,
                        gc = gc,
                        gr = gr,
                    )
                ) {
                    continue
                }
                return true
            }
            return false
        }

        private class StrictKnownLandReach(
            val visited: BooleanArray,
            val touchesUnknown: Boolean,
        )

        /**
         * Primitive zero-boxing BFS strictly over known passable land (`!isUnknownCell && !isBlocked`).
         * Determines in O(known land) both whether `(gc, gr)` is provably land-connected without crossing
         * fog AND whether the own known landmass touches any unexplored fog frontier at all.
         */
        private fun computeStrictKnownLandReach(
            landTerrain: AuthorizedNavigationTerrain,
            sc: Int,
            sr: Int,
        ): StrictKnownLandReach {
            val w = landTerrain.widthTiles
            val h = landTerrain.heightTiles
            if (w <= 0 || h <= 0) {
                return StrictKnownLandReach(BooleanArray(0), touchesUnknown = true)
            }
            val total = w * h
            val visited = BooleanArray(total)
            if (sc !in 0 until w || sr !in 0 until h) {
                return StrictKnownLandReach(visited, touchesUnknown = true)
            }
            if (landTerrain.isUnknownCell(sc, sr) || landTerrain.isBlocked(sc, sr)) {
                return StrictKnownLandReach(visited, touchesUnknown = true)
            }
            val queue = IntArray(total)
            var head = 0
            var tail = 0
            val startIdx = sr * w + sc
            visited[startIdx] = true
            queue[tail++] = startIdx
            var touchesUnknown = false
            while (head < tail) {
                val cur = queue[head++]
                val cc = cur % w
                val cr = cur / w
                for (d in 0 until 4) {
                    val nc = cc + DX[d]
                    val nr = cr + DY[d]
                    if (nc !in 0 until w || nr !in 0 until h) continue
                    if (landTerrain.isUnknownCell(nc, nr)) {
                        touchesUnknown = true
                        continue
                    }
                    if (landTerrain.isBlocked(nc, nr)) continue
                    val nIdx = nr * w + nc
                    if (!visited[nIdx]) {
                        visited[nIdx] = true
                        queue[tail++] = nIdx
                    }
                }
            }
            return StrictKnownLandReach(visited, touchesUnknown)
        }

        /**
         * Fog-safe anti-false-land-link heuristic (`ENG-P025-002` + `ENG-P025-009` / `SPEC §2.8`):
         * Invoked ONLY when `(sc, sr)` and `(gc, gr)` are NOT strictly known-land connected (so any
         * optimistic land path must route through unexplored fog). Never skips merely because `(gc, gr)`
         * itself was illuminated by shared allied vision or an earlier scout.
         *
         * Returns `true` when the main corridor and perpendicular flanking rays all either:
         * - enter unexplored fog across a contiguous stretch of known navigable main sea, OR
         * - cross a wide contiguous span (`>= 12` tiles main / `>= 10` tiles flank) of known navigable
         *   main sea before stepping onto far-shore land (protecting narrow ~5-tile rivers & land bridges).
         */
        private fun isBlockedByKnownSeaBarrier(
            landTerrain: AuthorizedNavigationTerrain,
            waterTerrain: AuthorizedNavigationTerrain,
            pocketCache: KnownWaterPocketCache,
            minMainWaterCells: Int,
            sc: Int,
            sr: Int,
            gc: Int,
            gr: Int,
        ): Boolean {
            val w = landTerrain.widthTiles
            val h = landTerrain.heightTiles
            val dx = gc - sc
            val dy = gr - sr
            val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble())
            if (dist < 12.0) return false

            fun rayBlockedByMainSea(tc: Int, tr: Int, minFogWaterCells: Int, minSpanWaterCells: Int): Boolean {
                val steps = max(kotlin.math.abs(tc - sc), kotlin.math.abs(tr - sr))
                if (steps <= 0) return false
                var knownMainWaterCount = 0
                var inMainWater = false
                var crossedWideMainSea = false
                for (i in 1..steps) {
                    val c = sc + ((tc - sc) * i) / steps
                    val r = sr + ((tr - sr) * i) / steps
                    if (c !in 0 until w || r !in 0 until h) break
                    if (waterTerrain.isUnknownCell(c, r)) {
                        if (inMainWater && knownMainWaterCount >= minFogWaterCells) {
                            return true
                        }
                        break
                    }
                    if (!waterTerrain.isBlocked(c, r)) {
                        if (pocketCache.assess(c, r).isNavigableMainWater(minMainWaterCells)) {
                            knownMainWaterCount++
                            inMainWater = true
                        }
                    } else if (!landTerrain.isBlocked(c, r)) {
                        // Stepping onto known land:
                        // - narrow 5-tile river -> known far bank -> knownMainWaterCount < minSpanWaterCells -> resets cleanly;
                        // - wide ocean (>= 12 tiles) -> known far shore / mid-sea island -> latches crossedWideMainSea.
                        if (inMainWater && knownMainWaterCount >= minSpanWaterCells) {
                            crossedWideMainSea = true
                        }
                        inMainWater = false
                        knownMainWaterCount = 0
                    }
                }
                return crossedWideMainSea || (inMainWater && knownMainWaterCount >= minSpanWaterCells)
            }

            if (!rayBlockedByMainSea(gc, gr, minFogWaterCells = 4, minSpanWaterCells = WIDE_MAIN_SEA_SPAN_CELLS)) {
                return false
            }

            // Verify flanking rays aimed at enemy depth (offset perpendicular to the corridor) also cross
            // known navigable main sea — immune to shared vision lighting the far shore or mid-sea islands.
            val perpX = -dy / dist
            val perpY = dx / dist
            val flankOffset = min(14.0, max(6.0, dist * 0.20))
            var checkedFlanks = 0
            for (sign in intArrayOf(-1, 1)) {
                val fc = (gc + perpX * flankOffset * sign).toInt().coerceIn(0, w - 1)
                val fr = (gr + perpY * flankOffset * sign).toInt().coerceIn(0, h - 1)
                if (kotlin.math.abs(fc - gc) + kotlin.math.abs(fr - gr) < 3) continue
                if (kotlin.math.abs(fc - sc) + kotlin.math.abs(fr - sr) < 8) continue
                checkedFlanks++
                if (!rayBlockedByMainSea(fc, fr, minFogWaterCells = 3, minSpanWaterCells = FLANK_WIDE_MAIN_SEA_SPAN_CELLS)) {
                    return false
                }
            }
            return checkedFlanks > 0 || rayBlockedByMainSea(gc, gr, minFogWaterCells = 6, minSpanWaterCells = WIDE_MAIN_SEA_SPAN_CELLS)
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
