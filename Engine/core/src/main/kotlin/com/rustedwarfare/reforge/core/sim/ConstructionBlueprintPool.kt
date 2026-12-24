package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BuildingFootprint
import com.rustedwarfare.reforge.core.content.BuildingProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.canConstruct
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.knowledge.CellKnowledge
import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import java.util.Collections
import java.util.WeakHashMap
import com.rustedwarfare.reforge.core.sim.runtime.*

/** Recruitment radius tier carried by a player construction blueprint (`ENG-P024-004` / `ADR-020`). */
enum class BlueprintRecruitmentScope {
    /** Placed while directly commanding selected builder(s): prioritizes selected builders and standard nearby assist radius. */
    DIRECT_BUILDER,

    /** Placed via global build panel / pipette / copy-paste / quick-rebuild: enables wider builder recruitment radius. */
    GLOBAL_PLAN,
}

/** Single placement entry submitted in a [PlaceBlueprintAction]. */
data class BlueprintPlacementRequest(
    val desiredTypeId: String,
    val target: Position,
    val recruitmentScope: BlueprintRecruitmentScope = BlueprintRecruitmentScope.GLOBAL_PLAN,
)

/**
 * Immutable player-owned unbuilt construction blueprint (`ENG-P024-004` / `ADR-020`).
 * Decouples desired target building form ([desiredTypeId]) from the lowest directly buildable predecessor
 * ([upgradeChainFromRoot]) so heterogeneous builders can claim and auto-upgrade cleanly without hardcoded unit IDs.
 */
data class ConstructionBlueprint(
    val blueprintId: String,
    val ownerPlayerId: String,
    val position: Position,
    val desiredTypeId: String,
    val upgradeChainFromRoot: List<String>,
    val recruitmentScope: BlueprintRecruitmentScope,
    val createdAtStep: Long,
) {
    /** Lowest directly buildable root form derived from the content upgrade graph. */
    val rootTypeId: String
        get() = upgradeChainFromRoot.firstOrNull() ?: desiredTypeId
}

internal data class ValidatedBlueprintEntry(
    val position: Position,
    val desiredTypeId: String,
    val upgradeChainFromRoot: List<String>,
    val recruitmentScope: BlueprintRecruitmentScope,
)

/**
 * Immutable copy-on-write player-scoped global construction blueprint pool mounted on [StepState].
 *
 * `StepState.fork` shares this reference at zero cost and rolls back atomically on candidate failure.
 * [revision] increments monotonically on every mutation so [PlayerObservationProjector] caches invalidate in O(1).
 */
internal class ConstructionBlueprintPool(
    val revision: Long,
    val nextSequence: Long,
    private val byOwner: Map<String, List<ConstructionBlueprint>>,
    internal val byId: Map<String, ConstructionBlueprint>,
) {
    fun isEmpty(): Boolean = byId.isEmpty()

    fun hasOwner(playerId: String): Boolean = byOwner[playerId]?.isNotEmpty() == true

    fun forOwner(playerId: String): List<ConstructionBlueprint> =
        byOwner[playerId] ?: EMPTY_UNMODIFIABLE_BLUEPRINTS

    fun get(blueprintId: String): ConstructionBlueprint? = byId[blueprintId]

    fun allBlueprints(): Collection<ConstructionBlueprint> = byId.values

    fun addAll(
        ownerPlayerId: String,
        entries: List<ValidatedBlueprintEntry>,
        createdAtStep: Long,
    ): Pair<ConstructionBlueprintPool, List<ConstructionBlueprint>> {
        if (entries.isEmpty()) return this to emptyList()
        var seq = nextSequence
        val created = ArrayList<ConstructionBlueprint>(entries.size)
        val existingOwner = byOwner[ownerPlayerId]
        val nextOwnerList = ArrayList<ConstructionBlueprint>((existingOwner?.size ?: 0) + entries.size)
        if (existingOwner != null) nextOwnerList.addAll(existingOwner)
        val nextById = LinkedHashMap<String, ConstructionBlueprint>(byId.size + entries.size)
        nextById.putAll(byId)
        for (i in 0 until entries.size) {
            val entry = entries[i]
            seq += 1L
            val bpId = formatBlueprintId(ownerPlayerId, seq)
            val bp = ConstructionBlueprint(
                blueprintId = bpId,
                ownerPlayerId = ownerPlayerId,
                position = entry.position,
                desiredTypeId = entry.desiredTypeId,
                upgradeChainFromRoot = immutable(entry.upgradeChainFromRoot),
                recruitmentScope = entry.recruitmentScope,
                createdAtStep = createdAtStep,
            )
            created.add(bp)
            nextOwnerList.add(bp)
            nextById[bpId] = bp
        }
        val nextByOwner = LinkedHashMap<String, List<ConstructionBlueprint>>(byOwner.size + 1)
        nextByOwner.putAll(byOwner)
        nextByOwner[ownerPlayerId] = Collections.unmodifiableList(nextOwnerList)
        val updated = ConstructionBlueprintPool(
            revision = revision + 1L,
            nextSequence = seq,
            byOwner = Collections.unmodifiableMap(nextByOwner),
            byId = Collections.unmodifiableMap(nextById),
        )
        return updated to Collections.unmodifiableList(created)
    }

    fun removeByIds(
        ownerPlayerId: String,
        ids: Set<String>,
    ): Pair<ConstructionBlueprintPool, List<ConstructionBlueprint>> {
        if (ids.isEmpty()) return this to emptyList()
        val existing = byOwner[ownerPlayerId] ?: return this to emptyList()
        if (existing.isEmpty()) return this to emptyList()
        val removed = ArrayList<ConstructionBlueprint>()
        val kept = ArrayList<ConstructionBlueprint>(existing.size)
        for (i in 0 until existing.size) {
            val bp = existing[i]
            if (bp.blueprintId in ids) removed.add(bp) else kept.add(bp)
        }
        if (removed.isEmpty()) return this to emptyList()
        return rebuildOwner(ownerPlayerId, kept, removed)
    }

    fun removeInArea(
        ownerPlayerId: String,
        minX: Double,
        minY: Double,
        maxX: Double,
        maxY: Double,
    ): Pair<ConstructionBlueprintPool, List<ConstructionBlueprint>> {
        val existing = byOwner[ownerPlayerId] ?: return this to emptyList()
        if (existing.isEmpty()) return this to emptyList()
        val loX = minOf(minX, maxX)
        val hiX = maxOf(minX, maxX)
        val loY = minOf(minY, maxY)
        val hiY = maxOf(minY, maxY)
        val removed = ArrayList<ConstructionBlueprint>()
        val kept = ArrayList<ConstructionBlueprint>(existing.size)
        for (i in 0 until existing.size) {
            val bp = existing[i]
            if (bp.position.x in loX..hiX && bp.position.y in loY..hiY) {
                removed.add(bp)
            } else {
                kept.add(bp)
            }
        }
        if (removed.isEmpty()) return this to emptyList()
        return rebuildOwner(ownerPlayerId, kept, removed)
    }

    fun removeOwner(ownerPlayerId: String): ConstructionBlueprintPool {
        val existing = byOwner[ownerPlayerId] ?: return this
        if (existing.isEmpty()) return this
        return rebuildOwner(ownerPlayerId, emptyList(), existing).first
    }

    /**
     * Retains only blueprints owned by [authorizedOwners], renumbers every retained entry
     * sequentially from `1L` so cross-player enemy blueprint counts can never leak via
     * [ConstructionBlueprint.blueprintId] or [nextSequence], and returns the `oldId -> newId` map.
     */
    internal fun retainOwnersCanonical(
        authorizedOwners: Set<String>,
    ): Pair<ConstructionBlueprintPool, Map<String, String>> {
        val nextByOwner = LinkedHashMap<String, List<ConstructionBlueprint>>()
        val nextById = LinkedHashMap<String, ConstructionBlueprint>()
        val idRemap = LinkedHashMap<String, String>()
        var seq = 0L
        for (owner in byOwner.keys.sorted()) {
            if (owner !in authorizedOwners) continue
            val list = byOwner[owner] ?: continue
            if (list.isEmpty()) continue
            val sorted = list.sortedWith(
                compareBy<ConstructionBlueprint> { it.createdAtStep }
                    .thenBy { it.position.x.toRawBits() }
                    .thenBy { it.position.y.toRawBits() }
                    .thenBy { it.desiredTypeId }
                    .thenBy { it.blueprintId },
            )
            val renumbered = ArrayList<ConstructionBlueprint>(sorted.size)
            for (i in 0 until sorted.size) {
                val bp = sorted[i]
                seq += 1L
                val newId = formatBlueprintId(owner, seq)
                val updated = bp.copy(blueprintId = newId)
                renumbered.add(updated)
                nextById[newId] = updated
                idRemap[bp.blueprintId] = newId
            }
            nextByOwner[owner] = Collections.unmodifiableList(renumbered)
        }
        if (nextById.isEmpty()) return EMPTY to emptyMap()
        return ConstructionBlueprintPool(
            revision = 0L,
            nextSequence = seq,
            byOwner = Collections.unmodifiableMap(nextByOwner),
            byId = Collections.unmodifiableMap(nextById),
        ) to Collections.unmodifiableMap(idRemap)
    }

    private fun rebuildOwner(
        ownerPlayerId: String,
        kept: List<ConstructionBlueprint>,
        removed: List<ConstructionBlueprint>,
    ): Pair<ConstructionBlueprintPool, List<ConstructionBlueprint>> {
        val nextByOwner = LinkedHashMap<String, List<ConstructionBlueprint>>(byOwner.size)
        for ((owner, list) in byOwner) {
            if (owner == ownerPlayerId) {
                if (kept.isNotEmpty()) nextByOwner[owner] = Collections.unmodifiableList(kept)
            } else {
                nextByOwner[owner] = list
            }
        }
        val nextById = LinkedHashMap<String, ConstructionBlueprint>(byId.size)
        nextById.putAll(byId)
        for (i in 0 until removed.size) {
            nextById.remove(removed[i].blueprintId)
        }
        val updated = ConstructionBlueprintPool(
            revision = revision + 1L,
            nextSequence = nextSequence,
            byOwner = Collections.unmodifiableMap(nextByOwner),
            byId = Collections.unmodifiableMap(nextById),
        )
        return updated to Collections.unmodifiableList(removed)
    }

    fun validate(input: Scenario) {
        if (byId.isEmpty()) return
        val validOwners = HashSet<String>(input.players.size * 2)
        for (p in input.players) validOwners.add(p.playerId)
        var total = 0
        for ((owner, list) in byOwner) {
            require(owner in validOwners) { "Blueprint owner '$owner' is not a declared player" }
            for (i in 0 until list.size) {
                val bp = list[i]
                total++
                require(bp.ownerPlayerId == owner) { "Blueprint owner mismatch for '${bp.blueprintId}'" }
                require(ownerOfBlueprintId(bp.blueprintId) == owner) { "Invalid blueprint ID '${bp.blueprintId}'" }
                require(byId[bp.blueprintId] === bp) { "Blueprint index mismatch for '${bp.blueprintId}'" }
                require(bp.position.x.isFinite() && bp.position.y.isFinite()) { "Blueprint position must be finite" }
                require(bp.createdAtStep >= 0L) { "Blueprint createdAtStep must be nonnegative" }
                require(bp.desiredTypeId in input.unitDefinitions) { "Unknown blueprint desiredTypeId '${bp.desiredTypeId}'" }
                require(bp.upgradeChainFromRoot.isNotEmpty() && bp.upgradeChainFromRoot.last() == bp.desiredTypeId) {
                    "Invalid blueprint upgradeChainFromRoot for '${bp.blueprintId}'"
                }
                for (t in bp.upgradeChainFromRoot) {
                    require(t in input.unitDefinitions) { "Unknown upgrade chain type '$t'" }
                }
            }
        }
        require(total == byId.size) { "Blueprint pool size invariant violated" }
    }

    companion object {
        const val BLUEPRINT_ID_PREFIX: String = "bp:"

        val EMPTY_UNMODIFIABLE_BLUEPRINTS: List<ConstructionBlueprint> =
            Collections.unmodifiableList(ArrayList(0))

        val EMPTY: ConstructionBlueprintPool = ConstructionBlueprintPool(
            revision = 0L,
            nextSequence = 0L,
            byOwner = Collections.emptyMap(),
            byId = Collections.emptyMap(),
        )

        fun formatBlueprintId(ownerPlayerId: String, sequence: Long): String =
            "$BLUEPRINT_ID_PREFIX$ownerPlayerId:$sequence"

        /**
         * Extracts the owning player ID from a canonical blueprint ID (`"bp:<ownerPlayerId>:<positiveDigits>"`).
         * Safe even when `<ownerPlayerId>` itself contains colons because the final segment is strictly digits.
         */
        fun ownerOfBlueprintId(blueprintId: String?): String? {
            if (blueprintId == null || !blueprintId.startsWith(BLUEPRINT_ID_PREFIX)) return null
            val lastColon = blueprintId.lastIndexOf(':')
            if (lastColon <= BLUEPRINT_ID_PREFIX.length || lastColon >= blueprintId.length - 1) return null
            for (i in (lastColon + 1) until blueprintId.length) {
                val c = blueprintId[i]
                if (c < '0' || c > '9') return null
            }
            return blueprintId.substring(BLUEPRINT_ID_PREFIX.length, lastColon)
        }

        private class CachedUpgradeGraph(
            val directlyBuildable: Set<String>,
            val reverseParents: Map<String, List<String>>,
            val chainsByTarget: MutableMap<String, List<String>> = HashMap(),
        )

        private class FastGraphSlot(
            val definitions: Map<String, UnitDefinition>,
            val graph: CachedUpgradeGraph,
        )

        @Volatile
        private var fastGraphSlot: FastGraphSlot? = null
        private val upgradeGraphCache = WeakHashMap<Map<String, UnitDefinition>, CachedUpgradeGraph>()

        private fun graphFor(unitDefinitions: Map<String, UnitDefinition>): CachedUpgradeGraph {
            fastGraphSlot?.let { slot ->
                if (slot.definitions === unitDefinitions) return slot.graph
            }
            synchronized(upgradeGraphCache) {
                upgradeGraphCache[unitDefinitions]?.let { cached ->
                    fastGraphSlot = FastGraphSlot(unitDefinitions, cached)
                    return cached
                }
            }
            val directlyBuildable = HashSet<String>()
            for (def in unitDefinitions.values) {
                val builder = def.builder ?: continue
                for (targetId in builder.buildingTypeIds) {
                    val targetDef = unitDefinitions[targetId] ?: continue
                    if (targetDef.building != null && def.canConstruct(targetDef)) {
                        directlyBuildable.add(targetId)
                    }
                }
            }
            val reverse = HashMap<String, MutableList<String>>()
            for (source in unitDefinitions.values) {
                if (source.building == null) continue
                val upgrades = source.upgrades ?: continue
                for (action in upgrades.actions) {
                    if (action.completionCredits > 0L) continue
                    val targetId = action.targetTypeId
                    if (targetId == source.id) continue
                    val target = unitDefinitions[targetId] ?: continue
                    if (target.building == null) continue
                    if (source.techLevel > target.techLevel) continue
                    val list = reverse.getOrPut(targetId) { ArrayList(2) }
                    if (source.id !in list) list.add(source.id)
                }
            }
            for (list in reverse.values) list.sort()
            val built = CachedUpgradeGraph(directlyBuildable, reverse)
            synchronized(upgradeGraphCache) {
                upgradeGraphCache[unitDefinitions]?.let { existing ->
                    fastGraphSlot = FastGraphSlot(unitDefinitions, existing)
                    return existing
                }
                upgradeGraphCache[unitDefinitions] = built
                fastGraphSlot = FastGraphSlot(unitDefinitions, built)
                return built
            }
        }

        /**
         * Derives the canonical ordered upgrade chain `[rootTypeId, ..., desiredTypeId]` from loaded content
         * definitions with zero hardcoded unit IDs (`ENG-P024-004` / `ADR-020`).
         *
         * Picks the deepest (most foundational) directly buildable root reachable by deterministic reverse BFS
         * so both basic builders (able to build T1 root + auto-upgrade) and advanced builders (able to directly
         * build T2 intermediate/target) can claim the blueprint cleanly.
         * Returns an empty list if [desiredTypeId] is not a buildable building or has no directly buildable root.
         */
        fun deriveUpgradeChainFromRoot(
            desiredTypeId: String,
            unitDefinitions: Map<String, UnitDefinition>,
        ): List<String> {
            val target = unitDefinitions[desiredTypeId] ?: return emptyList()
            if (target.building == null) return emptyList()
            val graph = graphFor(unitDefinitions)
            synchronized(graph) {
                graph.chainsByTarget[desiredTypeId]?.let { return it }
            }
            // Deterministic reverse BFS from desiredTypeId to all ancestors (cycle-safe via visited map).
            val nextStepTowardTarget = HashMap<String, String?>()
            val depthByNode = HashMap<String, Int>()
            val queue = ArrayDeque<String>()
            nextStepTowardTarget[desiredTypeId] = null
            depthByNode[desiredTypeId] = 0
            queue.addLast(desiredTypeId)

            var bestRoot: String? = null
            var bestDepth = -1
            var bestTechLevel = Int.MAX_VALUE

            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                val curDepth = depthByNode.getValue(cur)
                if (cur in graph.directlyBuildable) {
                    val tech = unitDefinitions[cur]?.techLevel ?: Int.MAX_VALUE
                    val isBetter = bestRoot == null ||
                        curDepth > bestDepth ||
                        (curDepth == bestDepth && tech < bestTechLevel) ||
                        (curDepth == bestDepth && tech == bestTechLevel && cur < bestRoot)
                    if (isBetter) {
                        bestRoot = cur
                        bestDepth = curDepth
                        bestTechLevel = tech
                    }
                }
                val parents = graph.reverseParents[cur] ?: continue
                for (i in 0 until parents.size) {
                    val parent = parents[i]
                    if (parent !in nextStepTowardTarget) {
                        nextStepTowardTarget[parent] = cur
                        depthByNode[parent] = curDepth + 1
                        queue.addLast(parent)
                    }
                }
            }

            val result: List<String> = if (bestRoot == null) {
                emptyList()
            } else {
                val chain = ArrayList<String>(bestDepth + 1)
                var node: String? = bestRoot
                while (node != null) {
                    chain.add(node)
                    node = nextStepTowardTarget[node]
                }
                Collections.unmodifiableList(chain)
            }
            synchronized(graph) {
                graph.chainsByTarget[desiredTypeId] = result
            }
            return result
        }

        internal fun isKnownCell(cell: CellKnowledge): Boolean =
            cell.visible || cell.lastKnownBlocked != null || cell.lastKnownGroundGid != null

        internal fun footprintCells(
            map: MapDefinition,
            position: Position,
            definition: UnitDefinition,
        ): List<Pair<Int, Int>> {
            val building = definition.building ?: BuildingProfile(BuildingFootprint(0, 0, 0, 0))
            return try {
                ConstructionPlacement.footprint(
                    map.widthTiles,
                    map.heightTiles,
                    map.tileWidth,
                    map.tileHeight,
                    position,
                    building.placementFootprint,
                    building.anchor,
                ).cells
            } catch (_: IllegalArgumentException) {
                emptyList()
            }
        }

        internal fun blueprintFootprintCells(
            map: MapDefinition,
            position: Position,
            desiredDef: UnitDefinition,
            rootDef: UnitDefinition?,
        ): List<Pair<Int, Int>> {
            val desiredCells = footprintCells(map, position, desiredDef)
            if (rootDef == null || rootDef === desiredDef) return desiredCells
            val rootCells = footprintCells(map, position, rootDef)
            if (rootCells.isEmpty() || rootCells == desiredCells) return desiredCells
            if (desiredCells.isEmpty()) return rootCells
            val union = LinkedHashSet<Pair<Int, Int>>(desiredCells.size + rootCells.size)
            union.addAll(desiredCells)
            union.addAll(rootCells)
            return union.toList()
        }

        /**
         * Fog-safe authorized static terrain & remembered-building conflict check (`ADR-015` / `ENG-P024-004`).
         *
         * Strictly NEVER inspects unexplored fog cells (`!isKnownCell`). Returns `true` ONLY when map bounds are
         * violated or when already-explored player knowledge proves static terrain illegality or a known building
         * footprint occupation.
         */
        internal fun isKnownPlacementInvalid(
            map: MapDefinition,
            position: Position,
            definition: UnitDefinition,
            knowledge: KnowledgeSnapshot?,
            authorizedBuildings: BuildingKnowledge?,
        ): Boolean {
            val building = definition.building ?: return true
            val cells = footprintCells(map, position, definition)
            if (cells.isEmpty() || !ConstructionPlacement.contains(
                    map.widthTiles,
                    map.heightTiles,
                    map.tileWidth,
                    map.tileHeight,
                    position,
                    definition.radius,
                )
            ) {
                return true
            }
            val wTiles = map.widthTiles
            val hTiles = map.heightTiles
            val pzMask = map.playableZoneMask
            if (pzMask != null && !pzMask.isFullOpen) {
                for ((col, row) in cells) {
                    if (!pzMask.isPlayableCell(col, row)) return true
                }
            }
            val knownCells = knowledge?.cells

            fun cellKnown(col: Int, row: Int): Boolean {
                if (col !in 0 until wTiles || row !in 0 until hTiles) return false
                if (knownCells == null) return true
                return isKnownCell(knownCells[row * wTiles + col])
            }

            if (building.requiresResourcePool) {
                val centerCol = if (position.x == wTiles.toDouble() * map.tileWidth) wTiles - 1
                else kotlin.math.floor(position.x / map.tileWidth).toInt()
                val centerRow = if (position.y == hTiles.toDouble() * map.tileHeight) hTiles - 1
                else kotlin.math.floor(position.y / map.tileHeight).toInt()
                if (centerCol !in 0 until wTiles || centerRow !in 0 until hTiles) return true
                if (cellKnown(centerCol, centerRow) && !map.isResourcePool(centerCol, centerRow)) {
                    return true
                }
            }

            val foundationMove = definition.foundationMovementType
            for (i in 0 until cells.size) {
                val (col, row) = cells[i]
                if (col !in 0 until wTiles || row !in 0 until hTiles) return true
                if (!cellKnown(col, row)) continue
                if (!building.requiresResourcePool && map.isFoundationBlocked(col, row, foundationMove)) {
                    return true
                }
                if (authorizedBuildings != null && authorizedBuildings.containsCell(col, row)) {
                    return true
                }
            }
            return false
        }
    }
}
