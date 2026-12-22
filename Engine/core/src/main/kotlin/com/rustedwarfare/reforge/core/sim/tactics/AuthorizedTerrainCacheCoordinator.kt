package com.rustedwarfare.reforge.core.sim.tactics
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.KnowledgeException
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.navigation.AuthorizedNavigationTerrain
import com.rustedwarfare.reforge.core.navigation.BuildingOverlapEscape
import com.rustedwarfare.reforge.core.navigation.PlanningTerrain
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Player-authorized navigation terrain cache, prewarming, and fog/building revision coordinator
 * extracted from [MovementPlanningCoordinator].
 */
internal class AuthorizedTerrainCacheCoordinator(private val context: SimulationContext) {
    internal var planningTerrainCacheHits: Long = 0L
        private set
    internal var planningTerrainCacheMisses: Long = 0L
        private set

    internal fun resetPlanningTerrainCacheStats() {
        planningTerrainCacheHits = 0L
        planningTerrainCacheMisses = 0L
    }

    internal fun prewarmNavigationTerrains() {
        val input = context.currentScenario ?: return
        val localPlayerId = input.players.firstOrNull { it.control == PlayerControl.LOCAL }?.playerId
            ?: input.players.firstOrNull()?.playerId
            ?: return
        for (mt in arrayOf(MovementType.LAND, MovementType.HOVER)) {
            val terrain = sharedFlowTerrainFor(localPlayerId, input.map, mt)
            terrain.clearanceField()
            terrain.gateThroatMask()
            terrain.isConnected(0, 0, 0, 0, 1)
        }
    }

    internal fun routeRadius(unit: MutableUnit): Double {
        val map = context.currentScenario?.map
        val tw = map?.tileWidth ?: 20
        val th = map?.tileHeight ?: 20
        return when (val shape = UnitLocomotion.terrainHull(unit, tw, th)) {
            is MovementCollisionShape.Rectangle -> minOf(shape.length, shape.width) / 2.0
            is MovementCollisionShape.Circle -> maxOf(shape.radius, Transport.boundaryRadius(unit))
            null -> Transport.boundaryRadius(unit)
        }
    }

    internal fun authorizedNavigationTerrain(
        world: WorldHandle,
        playerId: String,
        movementType: MovementType = MovementType.LAND,
    ): AuthorizedNavigationTerrain {
        context.checkKnowledgeWorld(world)
        val input = checkNotNull(context.currentScenario)
        if (input.players.none { it.playerId == playerId }) {
            throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
        }
        return resolveAuthorizedTerrain(
            ownerPlayerId = playerId,
            map = input.map,
            movementType = movementType,
            escaping = false,
            overlappedBuildingCells = emptySet(),
        )
    }

    internal fun sharedFlowTerrainFor(
        ownerPlayerId: String,
        map: MapDefinition,
        movementType: MovementType,
    ): PlanningTerrain = resolveAuthorizedTerrain(
        ownerPlayerId = ownerPlayerId,
        map = map,
        movementType = movementType,
        escaping = false,
        overlappedBuildingCells = emptySet(),
    )

    internal fun isGroundTargetBlockedForPlayer(
        playerId: String,
        movementType: MovementType,
        column: Int,
        row: Int,
    ): Boolean {
        val baseMap = checkNotNull(context.currentScenario).map
        if (column !in 0 until baseMap.widthTiles || row !in 0 until baseMap.heightTiles) return true
        val stores = context.knowledgeStores
        if (stores == null || context.knowledgeRules?.pathSource != PathInformationSource.PLAYER_KNOWLEDGE) {
            if (context.buildingTerrain?.isBuildingCell(column, row) == true) return true
            if (movementType == MovementType.AIR || movementType == MovementType.NONE) return false
            val authMap = context.buildingTerrain?.collisionMap ?: baseMap
            return authMap.blockingFor(movementType).isBlocked(column, row)
        }
        if (context.buildingKnowledge[playerId]?.containsCell(column, row) == true) return true
        val cell = stores.getValue(playerId).snapshot(checkNotNull(context.activeWorldOrNull)).cell(column, row)
        val known = cell.visible || cell.lastKnownBlocked != null || cell.lastKnownGroundGid != null
        if (!known) return false
        if (movementType == MovementType.AIR || movementType == MovementType.NONE) return false
        return baseMap.blockingFor(movementType).isBlocked(column, row)
    }

    internal fun planningTerrainFor(
        unit: MutableUnit,
        map: MapDefinition,
        movementType: MovementType = UnitLocomotion.movement(unit).type,
    ): PlanningTerrain {
        val ownerKnowledge = context.buildingKnowledge[unit.ownerPlayerId]
        val ownerBuildings = ownerKnowledge?.cells
        val escaping = unit.birthRemaining == 0f && ownerKnowledge != null && ownerKnowledge.containsCell(
            MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles),
            MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles),
        )
        val overlappedBuildingCells = if (unit.birthRemaining == 0f && !escaping && ownerBuildings != null && ownerBuildings.isNotEmpty()) {
            BuildingOverlapEscape.overlappedAuthorizedBuildingCells(
                unit, map, context.buildingTerrain, context.spatialIndex, context.units, ownerBuildings,
            )
        } else emptySet()
        return resolveAuthorizedTerrain(unit.ownerPlayerId, map, movementType, escaping, overlappedBuildingCells)
    }

    internal fun plannedKnowledgeRevision(unit: MutableUnit): Long =
        if (context.knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE)
            checkNotNull(context.knowledgeStores?.get(unit.ownerPlayerId)).snapshot(checkNotNull(context.activeWorldOrNull)).revision else -1L

    internal fun plannedBuildingRevision(unit: MutableUnit): Long =
        context.buildingKnowledge[unit.ownerPlayerId]?.revision ?: -1L

    private val cacheHit: () -> Unit = { planningTerrainCacheHits++ }
    private val cacheMiss: () -> Unit = { planningTerrainCacheMisses++ }

    private fun resolveAuthorizedTerrain(
        ownerPlayerId: String,
        map: MapDefinition,
        movementType: MovementType,
        escaping: Boolean,
        overlappedBuildingCells: Set<Pair<Int, Int>>,
    ): PlanningTerrain = context.currentStepState.terrainSpace.resolve(
        activeWorld = context.world,
        ownerPlayerId = ownerPlayerId,
        map = map,
        movementType = movementType,
        escaping = escaping,
        overlappedBuildingCells = overlappedBuildingCells,
        ownerBuildings = context.buildingKnowledge[ownerPlayerId]?.cells,
        knowledgeStores = context.knowledgeStores,
        knowledgeRules = context.knowledgeRules,
        onCacheHit = cacheHit,
        onCacheMiss = cacheMiss,
    )
}
