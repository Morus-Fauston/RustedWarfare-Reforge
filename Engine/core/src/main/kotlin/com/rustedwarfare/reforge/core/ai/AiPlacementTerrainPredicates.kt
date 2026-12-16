package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.BuildingProfile
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.navigation.AuthorizedNavigationTerrain
import com.rustedwarfare.reforge.core.navigation.NavigationTopologyMasks
import com.rustedwarfare.reforge.core.sim.ConstructionPlacement
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Fog-safe terrain, factory-exit, coastline, gate-throat, and candidate-scoring predicates
 * extracted from [AiPlacementAdvisor].
 */
internal object AiPlacementTerrainPredicates {
    private val DX = intArrayOf(1, -1, 0, 0)
    private val DY = intArrayOf(0, 0, 1, -1)

    fun collectProtectedFactoryExitCells(
        context: AiMatchContext,
        observation: PlayerObservation,
        config: AiPlacementConfig,
        clearanceTiles: Int = config.factoryExitClearanceTiles,
    ): HashSet<Long> {
        val protected = HashSet<Long>()
        val defs = context.unitDefinitions
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val tw = observation.tileWidth
        val th = observation.tileHeight
        if (w <= 0 || h <= 0 || tw <= 0 || th <= 0) return protected

        fun clearanceFor(def: UnitDefinition): Int {
            val exitProfile = def.production?.exitProfile
            return if (exitProfile == FactoryExitProfile.NATIVE_SEA ||
                exitProfile == FactoryExitProfile.NATIVE_EXPERIMENTAL ||
                def.foundationMovementType == MovementType.WATER
            ) {
                max(clearanceTiles, config.seaAndExperimentalExitClearanceTiles)
            } else {
                clearanceTiles
            }
        }

        fun markFactoryFootprintExit(pos: Position, headingDeg: Double, bld: BuildingProfile, effectiveClearance: Int) {
            val placeFp = try {
                ConstructionPlacement.footprint(w, h, tw, th, pos, bld.placementFootprint, bld.anchor, clipToMap = true).cells
            } catch (_: IllegalArgumentException) {
                emptyList()
            }
            if (placeFp.isEmpty()) return
            val physFp = try {
                ConstructionPlacement.footprint(w, h, tw, th, pos, bld.footprint, bld.anchor, clipToMap = true).cells
            } catch (_: IllegalArgumentException) {
                placeFp
            }.ifEmpty { placeFp }
            val minCol = placeFp.minOf { it.first }
            val maxCol = placeFp.maxOf { it.first }
            val physMaxRow = physFp.maxOf { it.second }
            val placeMaxRow = placeFp.maxOf { it.second }
            val exitEndRow = min(h - 1, max(placeMaxRow, physMaxRow + effectiveClearance))
            val centerCol = (minCol + maxCol) / 2
            val mouthRow = (physMaxRow + 1).coerceAtMost(h - 1)

            for (r in (physMaxRow + 1)..exitEndRow) {
                for (c in max(0, minCol - 1)..min(w - 1, maxCol + 1)) {
                    protected.add(AiPlacementAdvisor.packCell(c, r))
                }
            }
            for (dr in -effectiveClearance..effectiveClearance) {
                val r = mouthRow + dr
                if (r !in 0 until h) continue
                for (dc in -effectiveClearance..effectiveClearance) {
                    val c = centerCol + dc
                    if (c !in 0 until w) continue
                    if (dc * dc + dr * dr <= effectiveClearance * effectiveClearance && r >= physMaxRow) {
                        protected.add(AiPlacementAdvisor.packCell(c, r))
                    }
                }
            }
            if (headingDeg != 0.0) {
                val exitRad = Math.toRadians(headingDeg + 180.0)
                val stepX = sin(exitRad)
                val stepY = -cos(exitRad)
                val baseC = AiDomainProfile.worldToCol(pos.x, tw, w)
                val baseR = AiDomainProfile.worldToRow(pos.y, th, h)
                for (step in 1..(effectiveClearance + 2)) {
                    val ec = (baseC + (stepX * step).roundToInt())
                    val er = (baseR + (stepY * step).roundToInt())
                    for (oy in -1..1) for (ox in -1..1) {
                        val c = ec + ox
                        val r = er + oy
                        if (c in 0 until w && r in 0 until h) protected.add(AiPlacementAdvisor.packCell(c, r))
                    }
                }
            }
        }

        for (u in observation.units) {
            if (!u.alive || !context.areAllies(u.ownerPlayerId)) continue
            val uDef = defs[u.typeId] ?: continue
            if (uDef.building != null && uDef.production != null) {
                markFactoryFootprintExit(u.position, u.heading, uDef.building, clearanceFor(uDef))
            }
            if (u.ownerPlayerId == context.playerId) {
                for (task in u.tasks) {
                    if (task.kind != UnitTaskKind.BUILD) continue
                    val qDef = task.buildingTypeId?.let(defs::get) ?: continue
                    if (qDef.building != null && qDef.production != null) {
                        val qPos = task.target ?: continue
                        val snapped = ConstructionPlacement.snap(qPos, qDef.building.anchor)
                        markFactoryFootprintExit(snapped, 0.0, qDef.building, clearanceFor(qDef))
                    }
                }
            }
        }
        return protected
    }

    fun collectExistingBuildingBufferCells(
        context: AiMatchContext,
        observation: PlayerObservation,
    ): HashSet<Long> {
        val halo = HashSet<Long>()
        val defs = context.unitDefinitions
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val tw = observation.tileWidth
        val th = observation.tileHeight
        for (u in observation.units) {
            if (!u.alive || !context.areAllies(u.ownerPlayerId)) continue
            val bld = defs[u.typeId]?.building ?: continue
            val fp = try {
                ConstructionPlacement.footprint(w, h, tw, th, u.position, bld.placementFootprint, bld.anchor, clipToMap = true).cells
            } catch (_: IllegalArgumentException) {
                emptyList()
            }
            for ((c, r) in fp) {
                for (dy in -1..1) for (dx in -1..1) {
                    val nc = c + dx
                    val nr = r + dy
                    if (nc in 0 until w && nr in 0 until h) halo.add(AiPlacementAdvisor.packCell(nc, nr))
                }
            }
        }
        return halo
    }

    // AI receives base tiles. Apply the same two navigation predicates to those few cells without
    // materializing an entire new throat mask every time a seat discovers more terrain.
    fun isGate(terrain: AuthorizedNavigationTerrain, c: Int, r: Int): Boolean =
        c in 1 until (terrain.widthTiles - 1) && r in 1 until (terrain.heightTiles - 1) &&
            !terrain.isBlocked(c, r) && (NavigationTopologyMasks.isVerticallyBoundedThroat(terrain, c, r) ||
            NavigationTopologyMasks.isHorizontallyBoundedThroat(terrain, c, r))

    fun touchesGateThroat(
        terrain: AuthorizedNavigationTerrain,
        observation: PlayerObservation,
        footprintCells: List<Pair<Int, Int>>,
    ): Boolean {
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        for ((c, r) in footprintCells) {
            if (c in 0 until w && r in 0 until h && observation.isCellKnown(c, r) && isGate(terrain, c, r)) {
                return true
            }
            for (d in 0 until 4) {
                val nc = c + DX[d]
                val nr = r + DY[d]
                if (nc in 0 until w && nr in 0 until h && observation.isCellKnown(nc, nr) &&
                    terrain.singleTilePinholeAxis(nc, nr) != 0
                ) {
                    return true
                }
            }
        }
        return false
    }

    fun hasClearSouthFactoryOutlet(
        observation: PlayerObservation,
        footprintCells: List<Pair<Int, Int>>,
        exitMovement: MovementType,
        forbiddenExitCells: Set<Long>,
        depthTiles: Int = 5,
        allowFogBeyondDepth: Int = 0,
        poolHaloDepth: Int = depthTiles,
    ): Boolean {
        val h = observation.mapHeightTiles
        val minCol = footprintCells.minOf { it.first }
        val maxCol = footprintCells.maxOf { it.first }
        val maxRow = footprintCells.maxOf { it.second }
        if (maxRow + depthTiles >= h) return false
        if (exitMovement == MovementType.WATER) {
            for (dr in 1..depthTiles) {
                val r = maxRow + dr
                val requireKnown = allowFogBeyondDepth <= 0 || dr <= allowFogBeyondDepth
                for (c in minCol..maxCol) {
                    if (AiPlacementAdvisor.packCell(c, r) in forbiddenExitCells) return false
                    if (observation.hasKnownAuthorizedBuildingCell(c, r)) return false
                    if (!observation.isCellKnown(c, r)) {
                        if (requireKnown) return false
                        continue
                    }
                    if (!observation.isKnownTerrainPassable(c, r, exitMovement)) return false
                }
            }
            return true
        }
        val terrainDepth = minOf(depthTiles, poolHaloDepth)
        for (dr in 1..depthTiles) {
            val r = maxRow + dr
            for (c in minCol..maxCol) {
                if (AiPlacementAdvisor.packCell(c, r) in forbiddenExitCells) return false
                if (observation.hasKnownAuthorizedBuildingCell(c, r)) return false
                if (dr <= terrainDepth) {
                    if (!observation.isCellKnown(c, r)) return false
                    if (!observation.isKnownTerrainPassable(c, r, exitMovement)) return false
                    for (pdy in -1..1) {
                        for (pdx in -1..1) {
                            if (observation.hasKnownResourcePool(c + pdx, r + pdy)) return false
                        }
                    }
                } else if (observation.isCellKnown(c, r) && !observation.isKnownTerrainPassable(c, r, exitMovement)) {
                    return false
                }
            }
        }
        return true
    }

    fun hasKnownPassableLandWithin(
        observation: PlayerObservation,
        col: Int,
        row: Int,
        radius: Int,
    ): Boolean {
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val minR = max(0, row - radius)
        val maxR = min(h - 1, row + radius)
        val minC = max(0, col - radius)
        val maxC = min(w - 1, col + radius)
        for (r in minR..maxR) {
            for (c in minC..maxC) {
                if (observation.isCellKnown(c, r) && observation.isKnownTerrainPassable(c, r, MovementType.LAND)) {
                    return true
                }
            }
        }
        return false
    }

    fun touchesKnownLandShoreline(
        observation: PlayerObservation,
        landTerrain: AuthorizedNavigationTerrain,
        footprintCells: List<Pair<Int, Int>>,
        requiredLandOrigin: Pair<Int, Int>? = null,
    ): Boolean {
        if (footprintCells.isEmpty()) return false
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        var minC = Int.MAX_VALUE
        var maxC = Int.MIN_VALUE
        var minR = Int.MAX_VALUE
        var maxR = Int.MIN_VALUE
        for ((c, r) in footprintCells) {
            if (c < minC) minC = c
            if (c > maxC) maxC = c
            if (r < minR) minR = r
            if (r > maxR) maxR = r
        }
        val rStart = max(0, minR - 4)
        val rEnd = min(h - 1, maxR + 4)
        val cStart = max(0, minC - 4)
        val cEnd = min(w - 1, maxC + 4)
        for (nr in rStart..rEnd) {
            for (nc in cStart..cEnd) {
                if (observation.isCellKnown(nc, nr) &&
                    observation.isKnownTerrainPassable(nc, nr, MovementType.LAND) &&
                    (requiredLandOrigin == null ||
                        landTerrain.isConnected(requiredLandOrigin.first, requiredLandOrigin.second, nc, nr, 1))
                ) {
                    return true
                }
            }
        }
        return false
    }

    fun resolvePureLandConstructorOrigin(
        context: AiMatchContext,
        observation: PlayerObservation,
        landTerrain: AuthorizedNavigationTerrain,
        constructorUnitIds: Set<String>,
        fallbackCol: Int,
        fallbackRow: Int,
    ): Pair<Int, Int>? {
        val defs = context.unitDefinitions
        val liveConstructors = observation.units.filter { u ->
            u.alive && u.ownerPlayerId == context.playerId &&
                (if (constructorUnitIds.isNotEmpty()) u.unitId in constructorUnitIds else defs[u.typeId]?.builder != null)
        }
        if (liveConstructors.isEmpty()) return null
        val allPureLand = liveConstructors.all { u ->
            val mt = defs[u.typeId]?.movement?.type ?: MovementType.LAND
            mt == MovementType.LAND || mt == MovementType.OVER_CLIFF
        }
        if (!allPureLand) return null
        val tw = max(1, observation.tileWidth)
        val th = max(1, observation.tileHeight)
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val first = liveConstructors.first()
        val bc = AiDomainProfile.worldToCol(first.position.x, tw, w)
        val br = AiDomainProfile.worldToRow(first.position.y, th, h)
        return AiDomainProfile.nearestPassableTile(landTerrain, bc, br, maxRing = 4)
            ?: AiDomainProfile.nearestPassableTile(landTerrain, fallbackCol, fallbackRow, maxRing = 4)
    }

    fun scoreCandidate(
        role: AiPlacementRole,
        candidatePos: Position,
        footprintCells: List<Pair<Int, Int>>,
        baseAnchor: Position,
        dirX: Double,
        dirY: Double,
        tileSize: Double,
        spacedBuildingHaloCells: Set<Long>,
        waterBonus: Double,
    ): Double {
        val vx = (candidatePos.x - baseAnchor.x) / max(1.0, tileSize)
        val vy = (candidatePos.y - baseAnchor.y) / max(1.0, tileSize)
        val distTiles = hypot(vx, vy)
        val hasDir = dirX != 0.0 || dirY != 0.0
        val forwardProjTiles = if (hasDir) (vx * dirX + vy * dirY) else 0.0
        val alignment = if (hasDir && distTiles > 0.25) forwardProjTiles / distTiles else 0.0

        val crowdingCount = footprintCells.count { AiPlacementAdvisor.packCell(it.first, it.second) in spacedBuildingHaloCells }
        val crowdingPenalty = crowdingCount * 18.0

        return when (role) {
            AiPlacementRole.DEFENSE_OR_REPAIR -> {
                val idealRingPenalty = abs(distTiles - 6.5) * 14.0
                val forwardBonus = alignment * 160.0 + forwardProjTiles.coerceIn(-8.0, 10.0) * 18.0
                forwardBonus - idealRingPenalty - crowdingPenalty + waterBonus
            }
            AiPlacementRole.ECONOMY_GENERATOR, AiPlacementRole.STRATEGIC_SILO -> {
                val idealRingPenalty = abs(distTiles - 5.5) * 14.0
                val rearSafetyBonus = -alignment * 35.0
                rearSafetyBonus - idealRingPenalty - crowdingPenalty + waterBonus
            }
            AiPlacementRole.FACTORY -> {
                val idealRingPenalty = abs(distTiles - 6.0) * 12.0
                val slightForwardBonus = alignment * 30.0
                slightForwardBonus - idealRingPenalty - crowdingPenalty * 1.5 + waterBonus
            }
            AiPlacementRole.GENERAL_BUILDING -> {
                -abs(distTiles - 5.5) * 12.0 - crowdingPenalty + waterBonus
            }
        }
    }

    fun resolveHumanAllyAnchors(
        context: AiMatchContext,
        observation: PlayerObservation,
    ): List<Position> {
        val result = ArrayList<Position>()
        val defs = context.unitDefinitions
        for (seat in context.seats) {
            if (seat.playerId == context.playerId || !context.areAllies(seat.playerId)) continue
            if (seat.control != PlayerControl.LOCAL) continue
            val staticSpawns = context.initialSpawnPointsByPlayer[seat.playerId].orEmpty()
            if (staticSpawns.isNotEmpty()) {
                result.addAll(staticSpawns)
            } else {
                val allyFactories = observation.units.filter { u ->
                    u.alive && u.ownerPlayerId == seat.playerId && defs[u.typeId]?.let { it.building != null && it.production != null } == true
                }
                if (allyFactories.isNotEmpty()) {
                    val cx = allyFactories.sumOf { it.position.x } / allyFactories.size
                    val cy = allyFactories.sumOf { it.position.y } / allyFactories.size
                    result += Position(cx, cy)
                }
            }
        }
        return result
    }

    fun resolveHostileWaterSeeds(
        context: AiMatchContext,
        observation: PlayerObservation,
        waterTerrain: AuthorizedNavigationTerrain,
        tw: Int,
        th: Int,
        w: Int,
        h: Int,
    ): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        val maxHostileRing = min(36, max(16, max(w, h) / 4))
        for (pt in AiActiveHostileAnchors.activeHostileAnchors(context, observation)) {
            val c = AiDomainProfile.worldToCol(pt.x, tw, w)
            val r = AiDomainProfile.worldToRow(pt.y, th, h)
            AiDomainProfile.nearestKnownPassableWaterTile(waterTerrain, c, r, maxRing = maxHostileRing)?.let(out::add)
        }
        return out
    }

    fun resolveFactoryExitMovement(def: UnitDefinition, roster: AiRosterIndex): MovementType {
        val entry = roster.factoryEntry(def.id)
        if (entry != null) {
            return when (entry.category) {
                AiFactoryCategory.SEA -> MovementType.WATER
                AiFactoryCategory.AIR -> MovementType.AIR
                else -> if (def.foundationMovementType == MovementType.WATER) MovementType.WATER else MovementType.LAND
            }
        }
        return if (def.foundationMovementType == MovementType.WATER) MovementType.WATER else MovementType.LAND
    }

    fun inferPlacementRole(buildingTypeId: String, roster: AiRosterIndex): AiPlacementRole = when {
        roster.factoryEntry(buildingTypeId) != null -> AiPlacementRole.FACTORY
        roster.groundTurrets.any { it.unitId == buildingTypeId } ||
            roster.antiAirTurrets.any { it.unitId == buildingTypeId } ||
            roster.pointDefenseBuildings.any { it.unitId == buildingTypeId } ||
            roster.repairBays.any { it.unitId == buildingTypeId } -> AiPlacementRole.DEFENSE_OR_REPAIR
        roster.nukeLaunchers.any { it.unitId == buildingTypeId } ||
            roster.antiNukeInterceptors.any { it.unitId == buildingTypeId } -> AiPlacementRole.STRATEGIC_SILO
        roster.passiveGenerators.any { it.unitId == buildingTypeId } -> AiPlacementRole.ECONOMY_GENERATOR
        else -> AiPlacementRole.GENERAL_BUILDING
    }

    fun nearestHostileSpawn(
        context: AiMatchContext,
        observation: PlayerObservation,
        reference: Position,
    ): Position? {
        var best: Position? = null
        var bestDistSq = Double.POSITIVE_INFINITY
        for (pt in AiActiveHostileAnchors.activeHostileAnchors(context, observation)) {
            val dx = pt.x - reference.x
            val dy = pt.y - reference.y
            val d2 = dx * dx + dy * dy
            if (d2 < bestDistSq) {
                bestDistSq = d2
                best = pt
            }
        }
        return best
    }

    fun unitDirectionOrZero(from: Position, to: Position?): Pair<Double, Double> {
        if (to == null) return 0.0 to 0.0
        val dx = to.x - from.x
        val dy = to.y - from.y
        val len = hypot(dx, dy)
        return if (len > 1e-6) (dx / len) to (dy / len) else 0.0 to 0.0
    }

    fun unitDirectionOrDefault(
        from: Position,
        to: Position?,
        defaultX: Double,
        defaultY: Double,
    ): Pair<Double, Double> {
        val (dx, dy) = unitDirectionOrZero(from, to)
        return if (dx == 0.0 && dy == 0.0) defaultX to defaultY else dx to dy
    }
}
