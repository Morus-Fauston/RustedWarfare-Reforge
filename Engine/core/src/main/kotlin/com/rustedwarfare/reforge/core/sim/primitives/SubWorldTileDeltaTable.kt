package com.rustedwarfare.reforge.core.sim.primitives

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TileCellDelta
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.TilesBinCodec
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.sim.ConstructionPlacement
import com.rustedwarfare.reforge.core.sim.Event
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.TileCellDeltaObservation
import com.rustedwarfare.reforge.core.sim.runtime.BuildingTerrain
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.PlayableZoneRuntime
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount
import java.util.ArrayDeque
import kotlin.math.floor

enum class TileSetConflictPolicy {
    REJECT,
    PUSH,
    DESTROY,
}

sealed interface TileLayerValueSpec {
    data object Clear : TileLayerValueSpec
    data class TileRef(val tilesetName: String, val localId: Int?, val col: Int?, val row: Int?) : TileLayerValueSpec
}

sealed interface TileSetTargetSpec {
    data class Cell(val worldId: String?, val col: Int, val row: Int) : TileSetTargetSpec
    data class Region(val ref: MapObjectRef) : TileSetTargetSpec
}

internal data class PendingTileSetMutation(
    val worldId: String,
    val cells: List<Pair<Int, Int>>,
    val groundSpec: TileLayerValueSpec?,
    val detailsSpec: TileLayerValueSpec?,
    val details2Spec: TileLayerValueSpec?,
    val itemsSpec: TileLayerValueSpec?,
    val semanticsOverride: String?,
    val conflictPolicy: TileSetConflictPolicy,
)

/**
 * Per-sub-world sparse runtime `Tile Delta` patch table (`ENG-P040-002`).
 * Uses [EMPTY] singleton on unmodified sub-worlds for zero steady-state overhead.
 */
internal class SubWorldTileDeltaTable(
    private val readOnlySingleton: Boolean = false,
) {
    var revision: Long = 0L
        private set
    private val deltasByKey = LinkedHashMap<Long, TileCellDelta>()

    fun isEmpty(): Boolean = deltasByKey.isEmpty() && revision == 0L

    fun deltas(): Collection<TileCellDelta> = deltasByKey.values

    fun deltaAt(col: Int, row: Int): TileCellDelta? = deltasByKey[packKey(col, row)]

    fun putAll(entries: List<TileCellDelta>) {
        check(!readOnlySingleton) { "Cannot mutate EMPTY SubWorldTileDeltaTable" }
        if (entries.isEmpty()) return
        for (d in entries) {
            deltasByKey[packKey(d.col, d.row)] = d
        }
        revision++
    }

    fun fork(): SubWorldTileDeltaTable {
        if (readOnlySingleton || isEmpty()) return EMPTY
        val copy = SubWorldTileDeltaTable()
        copy.revision = revision
        copy.deltasByKey.putAll(deltasByKey)
        return copy
    }

    fun toObservations(): List<TileCellDeltaObservation> {
        if (deltasByKey.isEmpty()) return emptyList()
        val out = ArrayList<TileCellDeltaObservation>(deltasByKey.size)
        for (d in deltasByKey.values) {
            out.add(
                TileCellDeltaObservation(
                    col = d.col,
                    row = d.row,
                    groundGid = d.groundGid,
                    detailsGid = d.detailsGid,
                    details2Gid = d.details2Gid,
                    itemsGid = d.itemsGid,
                    semantics = d.semantics,
                ),
            )
        }
        return out
    }

    companion object {
        val EMPTY: SubWorldTileDeltaTable = SubWorldTileDeltaTable(readOnlySingleton = true)
        fun packKey(col: Int, row: Int): Long = (col.toLong() shl 32) or (row.toLong() and 0xFFFFFFFFL)

        fun restore(revision: Long, entries: List<TileCellDelta>): SubWorldTileDeltaTable {
            if (revision == 0L && entries.isEmpty()) return EMPTY
            val tbl = SubWorldTileDeltaTable()
            tbl.revision = revision
            for (d in entries) {
                tbl.deltasByKey[packKey(d.col, d.row)] = d
            }
            return tbl
        }
    }
}

/**
 * Resolves `tile set` specs without bare GIDs, enforces atomic 3-tier rigid-core conflict policy
 * (`reject | push | destroy`), updates per-sub-world `Tile Delta`, bumps `terrainRevision`,
 * invalidates affected flow fields and blueprints, and resynchronizes player knowledge without
 * touching frozen `core.navigation` or `core.knowledge` (`ENG-P040-002`).
 */
internal object TileDeltaRuntime {
    data class ResolutionResult(
        val pending: PendingTileSetMutation?,
        val errorCode: String? = null,
    )

    fun resolveLayerGid(tileSets: List<TileSetDefinition>, spec: TileLayerValueSpec): Int? {
        return when (spec) {
            TileLayerValueSpec.Clear -> 0
            is TileLayerValueSpec.TileRef -> {
                val ts = tileSets.firstOrNull { it.name == spec.tilesetName }
                    ?: tileSets.firstOrNull { it.name.equals(spec.tilesetName, ignoreCase = true) }
                    ?: return null
                val localId = when {
                    spec.localId != null -> spec.localId
                    spec.col != null && spec.row != null -> {
                        if (ts.columns <= 0 || spec.col < 0 || spec.col >= ts.columns || spec.row < 0) return null
                        spec.row * ts.columns + spec.col
                    }
                    else -> return null
                }
                if (localId < 0 || (ts.tileCount != Int.MAX_VALUE && localId >= ts.tileCount)) return null
                ts.firstGid + localId
            }
        }
    }

    fun resolveCommand(
        context: SimulationContext,
        cmd: WorldPrimitiveCommand.TileSet,
        defaultSubWorldId: String?,
    ): ResolutionResult {
        val root = context.rootScenario ?: return ResolutionResult(null, "closed")
        if (cmd.ground == null && cmd.details == null && cmd.details2 == null && cmd.items == null && cmd.semanticsOverride == null) {
            return ResolutionResult(null, "empty-tile-spec")
        }
        if (cmd.semanticsOverride != null && TilesBinCodec.overrideSemanticsShort(cmd.semanticsOverride) == null) {
            return ResolutionResult(null, "invalid-tile-semantics")
        }
        val (worldId, cells) = when (val t = cmd.target) {
            is TileSetTargetSpec.Cell -> {
                val wid = t.worldId ?: defaultSubWorldId ?: root.defaultWorldId
                if (root.subWorld(wid) == null) return ResolutionResult(null, "unknown-sub-world")
                val map = context.subWorldCoordinator.scenarioViewFor(wid).map
                if (t.col !in 0 until map.widthTiles || t.row !in 0 until map.heightTiles) {
                    return ResolutionResult(null, "tile-out-of-bounds")
                }
                wid to listOf(t.col to t.row)
            }
            is TileSetTargetSpec.Region -> {
                val wid = t.ref.worldId ?: defaultSubWorldId ?: root.defaultWorldId
                if (root.subWorld(wid) == null) return ResolutionResult(null, "unknown-sub-world")
                val map = context.subWorldCoordinator.scenarioViewFor(wid).map
                val obj = map.findMapObjectByName(t.ref.objectName)
                    ?: return ResolutionResult(null, "unknown-map-object")
                val matched = collectCellsInShape(map, obj.shape)
                if (matched.isEmpty()) return ResolutionResult(null, "empty-tile-region")
                wid to matched
            }
        }
        val map = context.subWorldCoordinator.scenarioViewFor(worldId).map
        for (spec in listOfNotNull(cmd.ground, cmd.details, cmd.details2, cmd.items)) {
            if (resolveLayerGid(map.tileSets, spec) == null) {
                return ResolutionResult(null, "unknown-tile-ref")
            }
        }
        return ResolutionResult(
            PendingTileSetMutation(
                worldId = worldId,
                cells = cells,
                groundSpec = cmd.ground,
                detailsSpec = cmd.details,
                details2Spec = cmd.details2,
                itemsSpec = cmd.items,
                semanticsOverride = cmd.semanticsOverride,
                conflictPolicy = cmd.onConflict,
            ),
        )
    }

    private fun collectCellsInShape(map: MapDefinition, shape: MapObjectShape): List<Pair<Int, Int>> {
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        if (shape is MapObjectShape.Point) {
            val c = floor(shape.x / tw).toInt()
            val r = floor(shape.y / th).toInt()
            return if (c in 0 until map.widthTiles && r in 0 until map.heightTiles) listOf(c to r) else emptyList()
        }
        val b = shape.bounds()
        val minCol = floor(b.minX / tw).toInt().coerceIn(0, map.widthTiles - 1)
        val maxCol = floor(b.maxX / tw).toInt().coerceIn(0, map.widthTiles - 1)
        val minRow = floor(b.minY / th).toInt().coerceIn(0, map.heightTiles - 1)
        val maxRow = floor(b.maxY / th).toInt().coerceIn(0, map.heightTiles - 1)
        val out = ArrayList<Pair<Int, Int>>()
        for (row in minRow..maxRow) {
            val cy = (row + 0.5) * th
            for (col in minCol..maxCol) {
                val cx = (col + 0.5) * tw
                if (shape.containsPoint(cx, cy)) {
                    out.add(col to row)
                }
            }
        }
        return out
    }

    /**
     * Checks whether [pending] would conflict on the currently mounted sub-world under `REJECT`
     * or unpushable `PUSH` policies (used for eager validation feedback and step-end settlement).
     */
    fun canApplyWithoutConflict(
        context: SimulationContext,
        pending: PendingTileSetMutation,
    ): String? {
        return context.subWorldCoordinator.withMountedSubWorld(pending.worldId) {
            val map = context.subWorldCoordinator.scenarioViewFor(pending.worldId).map
            val proposed = buildProposedDeltas(map, pending) ?: return@withMountedSubWorld "unknown-tile-ref"
            val conflicts = findRigidCoreConflicts(map, context.currentStepState.units, proposed)
            if (conflicts.isEmpty()) return@withMountedSubWorld null
            when (pending.conflictPolicy) {
                TileSetConflictPolicy.REJECT -> "tile-conflict-rejected"
                TileSetConflictPolicy.PUSH -> {
                    if (conflicts.any { it.definition.building != null }) return@withMountedSubWorld "tile-conflict-building"
                    val nextMap = map.withTileDeltas(proposed.values, map.tileDeltaRevision + 1L)
                    val pushPlan = computePushPlan(nextMap, context.currentStepState.units, conflicts)
                    if (pushPlan == null) "tile-conflict-push-blocked" else null
                }
                TileSetConflictPolicy.DESTROY -> null
            }
        }
    }

    /**
     * Atomically settles all queued [StepState.pendingTileMutations] at step end.
     * Returns the ordered set of sub-world IDs whose terrain actually mutated.
     */
    fun settlePendingMutations(
        context: SimulationContext,
        state: StepState,
        rootScenario: Scenario,
    ): Set<String> {
        if (state.pendingTileMutations.isEmpty()) return emptySet()
        val pendingList = ArrayList(state.pendingTileMutations)
        state.pendingTileMutations.clear()
        val affectedWorlds = LinkedHashSet<String>()
        for (mut in pendingList) {
            if (rootScenario.subWorld(mut.worldId) == null) continue
            val applied = context.subWorldCoordinator.withMountedSubWorld(mut.worldId) {
                if (state.subWorlds != null) {
                    context.subWorldCoordinator.ensureSlotMutableAndMounted(mut.worldId, wake = false)
                }
                applySingleMutationInMountedWorld(context, state, mut)
            }
            if (applied) {
                affectedWorlds.add(mut.worldId)
            }
        }
        return affectedWorlds
    }

    private fun applySingleMutationInMountedWorld(
        context: SimulationContext,
        state: StepState,
        mut: PendingTileSetMutation,
    ): Boolean {
        val currentScenario = context.subWorldCoordinator.scenarioViewFor(mut.worldId)
        val map = currentScenario.map
        val proposed = buildProposedDeltas(map, mut) ?: return false
        if (proposed.isEmpty()) return false

        val conflicts = findRigidCoreConflicts(map, state.units, proposed)
        var pushDestinations: Map<String, Position>? = null
        if (conflicts.isNotEmpty()) {
            when (mut.conflictPolicy) {
                TileSetConflictPolicy.REJECT -> return false
                TileSetConflictPolicy.PUSH -> {
                    if (conflicts.any { it.definition.building != null }) return false
                    val candidateMap = map.withTileDeltas(proposed.values, map.tileDeltaRevision + 1L)
                    pushDestinations = computePushPlan(candidateMap, state.units, conflicts) ?: return false
                }
                TileSetConflictPolicy.DESTROY -> Unit
            }
        }

        // Commit sparse Tile Delta table & derived MapDefinition.
        val table = state.ensureMutableTileDeltaTable()
        table.putAll(proposed.values.toList())
        val updatedScenario = context.subWorldCoordinator.updateSubWorldTerrain(
            worldId = mut.worldId,
            tileDeltas = table,
            nextMask = state.playableZoneMask,
        )
        val nextMap = updatedScenario.map

        // Apply conflict resolution (push or destroy).
        if (pushDestinations != null) {
            for (unit in conflicts) {
                val dest = pushDestinations[unit.unitId] ?: continue
                unit.position = dest
                state.movePlanning.cancel(unit.unitId)
                state.pendingFlowStart.remove(unit.unitId)
                unit.cancelRoute(clearRequested = true)
                state.spatialIndex.relocate(unit)
            }
        } else if (conflicts.isNotEmpty() && mut.conflictPolicy == TileSetConflictPolicy.DESTROY) {
            for (unit in conflicts) {
                if (!unit.alive) continue
                unit.deathPending = false
                if (unit.health != null) unit.health = 0.0 else unit.destroyedWithoutHealth = true
                context.combat.processDeath(unit)
            }
        }

        // Invalidate flow fields, rebuild building terrain, revalidate pending blueprints, and bump terrainRevision.
        state.terrainSpace = com.rustedwarfare.reforge.core.sim.tactics.AuthorizedTerrainSpace()
        state.flowFields = com.rustedwarfare.reforge.core.navigation.ChunkedFlowFieldAdapter().also {
            it.flowCostModulator = context.flowCostModulator
        }
        state.buildingTerrain = BuildingTerrain.fromLive(
            nextMap,
            PlayableZoneRuntime.activeUnitsForBuildingTerrain(nextMap, state.units),
            old = null,
        )
        revalidateBlueprintsOnMutatedTerrain(context, state, updatedScenario)
        resyncKnowledgeStoresForTileDelta(context, state, nextMap)
        state.pendingEvents += Event("tile-delta-applied", mut.worldId)
        SubWorldStateMount.syncMounted(state)
        return true
    }

    private fun buildProposedDeltas(
        map: MapDefinition,
        mut: PendingTileSetMutation,
    ): LinkedHashMap<Long, TileCellDelta>? {
        val groundLayer = map.visualLayers.firstOrNull { it.kind == MapVisualLayerKind.GROUND }
        val detailsLayer = map.visualLayers.firstOrNull { it.kind == MapVisualLayerKind.GROUND_DETAILS }
        val details2Layer = map.visualLayers.firstOrNull { it.kind == MapVisualLayerKind.GROUND_DETAILS_2 }
        val itemsLayer = map.visualLayers.firstOrNull { it.kind == MapVisualLayerKind.ITEMS }

        val resolvedGround = mut.groundSpec?.let { resolveLayerGid(map.tileSets, it) ?: return null }
        val resolvedDetails = mut.detailsSpec?.let { resolveLayerGid(map.tileSets, it) ?: return null }
        val resolvedDetails2 = mut.details2Spec?.let { resolveLayerGid(map.tileSets, it) ?: return null }
        val resolvedItems = mut.itemsSpec?.let { resolveLayerGid(map.tileSets, it) ?: return null }
        val overrideSem = mut.semanticsOverride?.let { TilesBinCodec.overrideSemanticsShort(it) ?: return null }

        val proposed = LinkedHashMap<Long, TileCellDelta>(mut.cells.size * 2)
        for ((col, row) in mut.cells) {
            if (col !in 0 until map.widthTiles || row !in 0 until map.heightTiles) continue
            val idx = row * map.widthTiles + col
            val curGround = groundLayer?.rawGidAt(idx) ?: map.groundGids.getOrElse(idx) { 0 }
            val curDetails = detailsLayer?.rawGidAt(idx) ?: 0
            val curDetails2 = details2Layer?.rawGidAt(idx) ?: 0
            val curItems = itemsLayer?.rawGidAt(idx) ?: 0

            val nextGround = resolvedGround ?: curGround
            val nextDetails = resolvedDetails ?: curDetails
            val nextDetails2 = resolvedDetails2 ?: curDetails2
            val nextItems = resolvedItems ?: curItems
            val nextSem = overrideSem ?: TilesBinCodec.bakeSingleCellSemantics(map.tileSets, nextGround, nextItems)

            proposed[SubWorldTileDeltaTable.packKey(col, row)] = TileCellDelta(
                col = col,
                row = row,
                groundGid = nextGround,
                detailsGid = nextDetails,
                details2Gid = nextDetails2,
                itemsGid = nextItems,
                semantics = nextSem,
            )
        }
        return proposed
    }

    private fun isSemanticsBlockedForMovement(semantics: Short, mvType: MovementType): Boolean {
        val bits = semantics.toInt() and 0xFFFF
        return when (mvType) {
            MovementType.AIR -> false
            MovementType.NONE -> (bits and TilesBinCodec.SEM_LAND_BLOCKED) != 0
            MovementType.LAND -> (bits and TilesBinCodec.SEM_LAND_BLOCKED) != 0
            MovementType.WATER -> (bits and TilesBinCodec.SEM_WATER_BLOCKED) != 0
            MovementType.HOVER -> (bits and TilesBinCodec.SEM_HOVER_BLOCKED) != 0
            MovementType.OVER_CLIFF -> (bits and TilesBinCodec.SEM_OVER_CLIFF_BLOCKED) != 0
            MovementType.OVER_CLIFF_WATER -> (bits and TilesBinCodec.SEM_OVER_CLIFF_WATER_BLOCKED) != 0
        }
    }

    private fun findRigidCoreConflicts(
        map: MapDefinition,
        units: Map<String, MutableUnit>,
        proposed: Map<Long, TileCellDelta>,
    ): List<MutableUnit> {
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val conflicts = ArrayList<MutableUnit>()
        for (unit in units.values) {
            if (!unit.alive || unit.reclaimed || unit.carriedBy != null || unit.attachment != null) continue
            val building = unit.definition.building
            if (building != null) {
                val fp = try {
                    ConstructionPlacement.footprint(
                        map.widthTiles, map.heightTiles, map.tileWidth, map.tileHeight,
                        unit.position, building.placementFootprint, building.anchor,
                    ).cells
                } catch (_: IllegalArgumentException) {
                    emptyList()
                }
                val foundationMv = unit.definition.foundationMovementType
                var bldConflict = false
                for ((c, r) in fp) {
                    val delta = proposed[SubWorldTileDeltaTable.packKey(c, r)] ?: continue
                    val bits = delta.semantics.toInt() and 0xFFFF
                    if (building.requiresResourcePool) {
                        val centerC = floor(unit.position.x / tw).toInt()
                        val centerR = floor(unit.position.y / th).toInt()
                        if (c == centerC && r == centerR && (bits and TilesBinCodec.SEM_RESOURCE_POOL) == 0) {
                            bldConflict = true
                            break
                        }
                    } else {
                        if ((bits and TilesBinCodec.SEM_BUILDING_BLOCKED) != 0 ||
                            (bits and TilesBinCodec.SEM_RESOURCE_POOL) != 0 ||
                            isSemanticsBlockedForMovement(delta.semantics, foundationMv)
                        ) {
                            bldConflict = true
                            break
                        }
                    }
                }
                if (bldConflict) conflicts.add(unit)
                continue
            }
            val mvType = UnitLocomotion.movement(unit).type
            if (mvType == MovementType.AIR) continue
            val r = unit.definition.radius.coerceAtLeast(1.0)
            val cMin = floor((unit.position.x - r) / tw).toInt().coerceIn(0, map.widthTiles - 1)
            val cMax = floor((unit.position.x + r) / tw).toInt().coerceIn(0, map.widthTiles - 1)
            val rMin = floor((unit.position.y - r) / th).toInt().coerceIn(0, map.heightTiles - 1)
            val rMax = floor((unit.position.y + r) / th).toInt().coerceIn(0, map.heightTiles - 1)
            var mobileConflict = false
            outer@ for (row in rMin..rMax) {
                for (col in cMin..cMax) {
                    val delta = proposed[SubWorldTileDeltaTable.packKey(col, row)] ?: continue
                    if (isSemanticsBlockedForMovement(delta.semantics, mvType)) {
                        mobileConflict = true
                        break@outer
                    }
                }
            }
            if (mobileConflict) conflicts.add(unit)
        }
        conflicts.sortBy { it.unitId }
        return conflicts
    }

    private fun computePushPlan(
        candidateMap: MapDefinition,
        units: Map<String, MutableUnit>,
        conflicts: List<MutableUnit>,
    ): Map<String, Position>? {
        val tw = candidateMap.tileWidth.toDouble()
        val th = candidateMap.tileHeight.toDouble()
        val buildingCells = HashSet<Long>(64)
        for (u in units.values) {
            if (!u.alive || u.reclaimed || u.carriedBy != null || u.attachment != null) continue
            val bld = u.definition.building ?: continue
            val fp = try {
                ConstructionPlacement.footprint(
                    candidateMap.widthTiles, candidateMap.heightTiles, candidateMap.tileWidth, candidateMap.tileHeight,
                    u.position, bld.placementFootprint, bld.anchor,
                ).cells
            } catch (_: IllegalArgumentException) {
                emptyList()
            }
            for ((c, r) in fp) buildingCells.add(SubWorldTileDeltaTable.packKey(c, r))
        }
        val reservedCells = HashSet<Long>(conflicts.size * 2)
        val destinations = LinkedHashMap<String, Position>(conflicts.size * 2)
        val dirs = arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, 1 to -1, -1 to 1, -1 to -1)

        for (unit in conflicts) {
            val mvType = UnitLocomotion.movement(unit).type
            val blocking = candidateMap.blockingFor(mvType)
            val unitRadius = unit.definition.radius.coerceAtLeast(1.0)
            val startCol = floor(unit.position.x / tw).toInt().coerceIn(0, candidateMap.widthTiles - 1)
            val startRow = floor(unit.position.y / th).toInt().coerceIn(0, candidateMap.heightTiles - 1)
            val visited = HashSet<Long>(64)
            val queue = ArrayDeque<Triple<Int, Int, Int>>()
            visited.add(SubWorldTileDeltaTable.packKey(startCol, startRow))
            queue.add(Triple(startCol, startRow, 0))
            var found: Position? = null
            fun fitsAtCellCenter(cc: Int, cr: Int): Boolean {
                val px = (cc + 0.5) * tw
                val py = (cr + 0.5) * th
                val c0 = floor((px - unitRadius) / tw).toInt()
                val c1 = floor((px + unitRadius) / tw).toInt()
                val r0 = floor((py - unitRadius) / th).toInt()
                val r1 = floor((py + unitRadius) / th).toInt()
                if (c0 < 0 || r0 < 0 || c1 >= candidateMap.widthTiles || r1 >= candidateMap.heightTiles) return false
                for (rr in r0..r1) {
                    for (cc2 in c0..c1) {
                        if (blocking.isBlocked(cc2, rr)) return false
                        if (!PlayableZoneRuntime.isCellPlayable(cc2, rr, candidateMap)) return false
                        if (SubWorldTileDeltaTable.packKey(cc2, rr) in buildingCells) return false
                    }
                }
                return true
            }
            while (queue.isNotEmpty()) {
                val (c, r, dist) = queue.removeFirst()
                val key = SubWorldTileDeltaTable.packKey(c, r)
                if (dist > 0 && key !in reservedCells && fitsAtCellCenter(c, r)) {
                    reservedCells.add(key)
                    found = Position((c + 0.5) * tw, (r + 0.5) * th)
                    break
                }
                if (dist >= MAX_PUSH_SEARCH_RADIUS) continue
                for ((dc, dr) in dirs) {
                    val nc = c + dc
                    val nr = r + dr
                    if (nc !in 0 until candidateMap.widthTiles || nr !in 0 until candidateMap.heightTiles) continue
                    val nKey = SubWorldTileDeltaTable.packKey(nc, nr)
                    if (visited.add(nKey)) {
                        queue.add(Triple(nc, nr, dist + 1))
                    }
                }
            }
            if (found == null) return null
            destinations[unit.unitId] = found
        }
        return destinations
    }

    private fun revalidateBlueprintsOnMutatedTerrain(
        context: SimulationContext,
        state: StepState,
        updatedScenario: Scenario,
    ) {
        if (state.blueprintPool.isEmpty()) return
        val map = updatedScenario.map
        val defs = updatedScenario.unitDefinitions
        for (player in updatedScenario.players) {
            val owner = player.playerId
            val owned = state.blueprintPool.forOwner(owner)
            if (owned.isEmpty()) continue
            var invalidIds: MutableSet<String>? = null
            for (bp in owned) {
                val desiredDef = defs[bp.desiredTypeId] ?: continue
                val rootDef = defs[bp.rootTypeId]
                val invalid = isBlueprintInvalidOnMap(map, bp.position, desiredDef) ||
                    (rootDef != null && rootDef !== desiredDef && isBlueprintInvalidOnMap(map, bp.position, rootDef))
                if (invalid) {
                    val set = invalidIds ?: LinkedHashSet<String>().also { invalidIds = it }
                    set.add(bp.blueprintId)
                }
            }
            val ids = invalidIds ?: continue
            val (nextPool, removed) = state.blueprintPool.removeByIds(owner, ids)
            state.blueprintPool = nextPool
            if (removed.isNotEmpty()) {
                context.fogBridgeHandle.clearBuilderBlueprintTasks(state, owner, ids)
                for (bp in removed) {
                    state.pendingEvents += Event("blueprint-cancelled", bp.blueprintId)
                }
            }
        }
    }

    private fun isBlueprintInvalidOnMap(
        map: MapDefinition,
        position: Position,
        def: com.rustedwarfare.reforge.core.content.UnitDefinition,
    ): Boolean {
        val bld = def.building ?: return false
        val cells = try {
            ConstructionPlacement.footprint(
                map.widthTiles, map.heightTiles, map.tileWidth, map.tileHeight,
                position, bld.placementFootprint, bld.anchor,
            ).cells
        } catch (_: IllegalArgumentException) {
            return true
        }
        if (bld.requiresResourcePool) {
            val c = floor(position.x / map.tileWidth).toInt()
            val r = floor(position.y / map.tileHeight).toInt()
            if (c !in 0 until map.widthTiles || r !in 0 until map.heightTiles || !map.isResourcePool(c, r)) {
                return true
            }
        }
        val mv = def.foundationMovementType
        for ((c, r) in cells) {
            if (!PlayableZoneRuntime.isCellPlayable(c, r, map)) return true
            if (!bld.requiresResourcePool && map.isFoundationBlocked(c, r, mv)) return true
        }
        return false
    }

    private fun resyncKnowledgeStoresForTileDelta(
        context: SimulationContext,
        state: StepState,
        nextMap: MapDefinition,
    ) {
        val stores = state.knowledgeStores ?: return
        val world = context.activeWorldOrNull ?: return
        val updated = LinkedHashMap<String, com.rustedwarfare.reforge.core.knowledge.PlayerTerrainKnowledge>(stores.size * 2)
        for ((pid, store) in stores) {
            updated[pid] = store.resyncStaticTerrainBlocking(world, nextMap.blocking, nextMap.staticLayerBlockMasks)
        }
        state.knowledgeStores = updated
        // Clear cached vision state so the step-end automatic knowledge pass refreshes visible ground GIDs
        // from nextMap.groundGids without revealing unexplored fog cells.
        state.automaticVisionState = null
        state.automaticVisionSnapshots = null
    }

    private const val MAX_PUSH_SEARCH_RADIUS: Int = 6
}
