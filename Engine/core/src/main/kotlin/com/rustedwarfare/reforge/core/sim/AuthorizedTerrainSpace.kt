package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.PlayerTerrainKnowledge
import com.rustedwarfare.reforge.core.navigation.PlanningTerrain

internal data class CachedPlanningTerrain(
    val world: WorldHandle,
    val map: MapDefinition,
    val knowledge: KnowledgeSnapshot?,
    val terrain: PlanningTerrain,
    val buildings: Set<Pair<Int, Int>>? = null,
    val movementType: MovementType = MovementType.LAND,
    val groundKnowledge: KnowledgeSnapshot? = null,
    val ground: PlanningTerrain? = null,
)

internal data class PlayerPlanningKey(
    val owner: String,
    val movementType: MovementType,
)

/**
 * Deep module owning player-isolated & no-fog [PlanningTerrain] caches across movement domains
 * (`ENG-P023-002` §3).
 *
 * Key invariants:
 * 1. Ordinary fog exploration (`escaping == false && overlappedBuildingCells.isEmpty()`) invokes
 *    [PlanningTerrain.withUpdatedKnowledge] **at most once** on the composite `terrain` instead of
 *    duplicating full-grid clones and clearance updates on both `ground` and `terrain`.
 * 2. Pure ground-only [PlanningTerrain] (`ground`) is materialized and incrementally caught up lazily
 *    only when an escaping/overlapping unit or a removed building cell actually needs base ground state.
 * 3. Simultaneous knowledge + building updates chain `withUpdatedKnowledge` -> `withUpdatedBuildings`
 *    on the existing `terrain` so precomputed clearance & gate-throat topology caches are never discarded.
 * 4. [fork] snapshots cache maps by value so candidate-step rollbacks leave committed caches untouched.
 */
internal class AuthorizedTerrainSpace private constructor(
    private val noFogPlanning: MutableMap<MovementType, CachedPlanningTerrain>,
    private val playerPlanning: MutableMap<PlayerPlanningKey, CachedPlanningTerrain>,
) {
    constructor() : this(HashMap(), HashMap())

    fun fork(): AuthorizedTerrainSpace = AuthorizedTerrainSpace(
        HashMap(noFogPlanning),
        HashMap(playerPlanning),
    )

    fun reset() {
        noFogPlanning.clear()
        playerPlanning.clear()
    }

    internal fun isNoFogEmptyForTest(): Boolean = noFogPlanning.isEmpty()

    fun resolve(
        activeWorld: WorldHandle,
        ownerPlayerId: String,
        map: MapDefinition,
        movementType: MovementType,
        escaping: Boolean,
        overlappedBuildingCells: Set<Pair<Int, Int>>,
        ownerBuildings: Set<Pair<Int, Int>>?,
        knowledgeStores: Map<String, PlayerTerrainKnowledge>?,
        knowledgeRules: KnowledgeRules?,
        onCacheHit: () -> Unit,
        onCacheMiss: () -> Unit,
    ): PlanningTerrain {
        if (movementType == MovementType.AIR) {
            val cached = noFogPlanning[MovementType.AIR]
            if (cached != null && cached.world === activeWorld && cached.map === map) {
                onCacheHit()
                return cached.terrain
            }
            onCacheMiss()
            return PlanningTerrain(
                map.widthTiles,
                map.heightTiles,
                map.tileWidth,
                map.tileHeight,
                BooleanArray(map.widthTiles * map.heightTiles),
            ).also {
                noFogPlanning[MovementType.AIR] = CachedPlanningTerrain(
                    world = activeWorld,
                    map = map,
                    knowledge = null,
                    terrain = it,
                    movementType = movementType,
                    ground = it,
                )
            }
        }

        val usesKnowledge = knowledgeStores != null &&
            checkNotNull(knowledgeRules).pathSource == PathInformationSource.PLAYER_KNOWLEDGE
        if (!usesKnowledge && ownerBuildings == null) {
            val cached = noFogPlanning[movementType]
            if (cached != null && cached.world === activeWorld && cached.map === map && cached.movementType == movementType) {
                onCacheHit()
                return cached.terrain
            }
            onCacheMiss()
            return PlanningTerrain.fromNoFog(map, movementType).also {
                noFogPlanning[movementType] = CachedPlanningTerrain(
                    world = activeWorld,
                    map = map,
                    knowledge = null,
                    terrain = it,
                    movementType = movementType,
                    ground = it,
                )
            }
        }

        val snapshot = if (usesKnowledge) checkNotNull(knowledgeStores[ownerPlayerId]).snapshot(activeWorld) else null
        val key = PlayerPlanningKey(ownerPlayerId, movementType)
        val cached = playerPlanning[key]?.takeIf { it.world === activeWorld && it.map === map }

        val sameTerrainKnowledge = isSameTerrainKnowledge(snapshot, cached?.knowledge)
        val sameBuildings = cached != null && (cached.buildings === ownerBuildings || cached.buildings == ownerBuildings)

        if (cached != null && sameTerrainKnowledge && sameBuildings) {
            onCacheHit()
            var entry = if (cached.knowledge !== snapshot) cached.copy(knowledge = snapshot) else cached
            if (!escaping && overlappedBuildingCells.isEmpty()) {
                if (entry !== cached) playerPlanning[key] = entry
                return entry.terrain
            }
            val resolvedGround = ensureGroundCaughtUp(entry, snapshot, map, movementType)
            if (resolvedGround !== entry.ground || entry.groundKnowledge !== snapshot) {
                entry = entry.copy(ground = resolvedGround, groundKnowledge = snapshot)
            }
            if (entry !== cached) playerPlanning[key] = entry
            return if (escaping) {
                resolvedGround
            } else {
                resolvedGround.withBuildingsCached((ownerBuildings ?: emptySet()) - overlappedBuildingCells)
            }
        }

        onCacheMiss()
        if (cached == null) {
            val ground = if (snapshot != null) {
                PlanningTerrain.fromKnowledge(snapshot, map.tileWidth, map.tileHeight, movementType, map.tileSets)
            } else {
                PlanningTerrain.fromNoFog(map, movementType)
            }
            val terrain = if (ownerBuildings.isNullOrEmpty()) ground else ground.withBuildings(ownerBuildings)
            val entry = CachedPlanningTerrain(
                world = activeWorld,
                map = map,
                knowledge = snapshot,
                terrain = terrain,
                buildings = ownerBuildings,
                movementType = movementType,
                groundKnowledge = snapshot,
                ground = ground,
            )
            playerPlanning[key] = entry
            return when {
                escaping -> ground
                overlappedBuildingCells.isEmpty() -> terrain
                else -> ground.withBuildingsCached((ownerBuildings ?: emptySet()) - overlappedBuildingCells)
            }
        }

        // Incremental progression from `cached`:
        // 1. If only knowledge changed and buildings are unchanged (`!sameTerrainKnowledge && sameBuildings`),
        //    update ONLY `cached.terrain` once (do NOT eagerly update `ground` unless `escaping` or `overlapped`!).
        // 2. If buildings changed (`!sameBuildings`), first advance `cached.terrain` for any knowledge delta
        //    while preserving `cached.buildings`, then apply `withUpdatedBuildings` using caught-up `ground`
        //    so clearance & gate-throat masks carry forward incrementally without full-map rebuilds.
        val previousKnowledge = cached.knowledge
        val afterKnowledgeTerrain = if (!sameTerrainKnowledge && snapshot != null && previousKnowledge != null) {
            val fixedBuildingsDuringKnowledgeStep = if (sameBuildings) ownerBuildings else cached.buildings
            cached.terrain.withUpdatedKnowledge(
                previousKnowledge,
                snapshot,
                movementType,
                map.tileSets,
                fixedBuildingsDuringKnowledgeStep,
            )
        } else if (!sameTerrainKnowledge) {
            val freshGround = if (snapshot != null) {
                PlanningTerrain.fromKnowledge(snapshot, map.tileWidth, map.tileHeight, movementType, map.tileSets)
            } else {
                PlanningTerrain.fromNoFog(map, movementType)
            }
            if (cached.buildings.isNullOrEmpty()) freshGround else freshGround.withBuildings(cached.buildings)
        } else {
            cached.terrain
        }

        val needsGroundNow = !sameBuildings || escaping || overlappedBuildingCells.isNotEmpty()
        val nextGround: PlanningTerrain?
        val nextGroundKnowledge: KnowledgeSnapshot?
        if (needsGroundNow) {
            nextGround = ensureGroundCaughtUp(cached, snapshot, map, movementType)
            nextGroundKnowledge = snapshot
        } else {
            nextGround = cached.ground
            nextGroundKnowledge = cached.groundKnowledge
        }

        val nextTerrain = if (sameBuildings) {
            afterKnowledgeTerrain
        } else {
            afterKnowledgeTerrain.withUpdatedBuildings(
                checkNotNull(nextGround),
                cached.buildings ?: emptySet(),
                ownerBuildings ?: emptySet(),
            )
        }

        val nextEntry = CachedPlanningTerrain(
            world = activeWorld,
            map = map,
            knowledge = snapshot,
            terrain = nextTerrain,
            buildings = ownerBuildings,
            movementType = movementType,
            groundKnowledge = nextGroundKnowledge,
            ground = nextGround,
        )
        playerPlanning[key] = nextEntry
        return when {
            escaping -> checkNotNull(nextGround)
            overlappedBuildingCells.isEmpty() -> nextTerrain
            else -> checkNotNull(nextGround).withBuildingsCached((ownerBuildings ?: emptySet()) - overlappedBuildingCells)
        }
    }

    private fun ensureGroundCaughtUp(
        entry: CachedPlanningTerrain,
        snapshot: KnowledgeSnapshot?,
        map: MapDefinition,
        movementType: MovementType,
    ): PlanningTerrain {
        val existingGround = entry.ground
        if (existingGround != null && isSameTerrainKnowledge(snapshot, entry.groundKnowledge)) {
            return existingGround
        }
        if (existingGround != null && snapshot != null && entry.groundKnowledge != null) {
            return existingGround.withUpdatedKnowledge(entry.groundKnowledge, snapshot, movementType, map.tileSets)
        }
        return if (snapshot != null) {
            PlanningTerrain.fromKnowledge(snapshot, map.tileWidth, map.tileHeight, movementType, map.tileSets)
        } else {
            PlanningTerrain.fromNoFog(map, movementType)
        }
    }

    private fun isSameTerrainKnowledge(first: KnowledgeSnapshot?, second: KnowledgeSnapshot?): Boolean {
        if (first === second) return true
        if (first == null || second == null) return false
        return first.terrainRevision == second.terrainRevision
    }
}
