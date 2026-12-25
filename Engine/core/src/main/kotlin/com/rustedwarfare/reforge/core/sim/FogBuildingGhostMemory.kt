package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BuildingFootprint
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import java.util.Arrays
import java.util.Collections
import kotlin.math.abs
import com.rustedwarfare.reforge.core.sim.runtime.*

/**
 * Read-only frozen snapshot of a non-own static building witnessed inside valid vision under
 * explored-gray-fog memory rules (`TerrainRetention.MEMORY`).
 *
 * Strictly exposes ONLY static appearance fields (identity, type, owner, position, heading,
 * and canonical footprint cells) — zero live health, shield, build/upgrade progress, or behavior.
 */
data class FogBuildingGhost(
    val buildingUnitId: String,
    val typeId: String,
    val ownerPlayerId: String,
    val position: Position,
    val heading: Double,
    val footprintCells: List<Pair<Int, Int>>,
)

/**
 * Reusable per-engine scratch buffers owned by [FogVisionAndBuildingKnowledgeCommitter] so steady-state
 * [FogBuildingGhostMemory.advance] steps perform zero heap allocations and release all
 * transient [MutableUnit] references before returning.
 */
internal class FogGhostAdvanceScratch {
    val liveBuildings = ArrayList<MutableUnit>(32)
    var anchorCols = IntArray(32)
    var anchorRows = IntArray(32)
    var cachedCells = arrayOfNulls<Pair<List<Pair<Int, Int>>, LongArray>>(32)

    fun ensureCapacity(size: Int) {
        if (size <= anchorCols.size) return
        var cap = anchorCols.size
        while (cap < size) cap = cap shl 1
        anchorCols = IntArray(cap)
        anchorRows = IntArray(cap)
        cachedCells = arrayOfNulls(cap)
    }

    fun clearFrameRefs(usedCount: Int) {
        liveBuildings.clear()
        val limit = minOf(usedCount, cachedCells.size)
        for (i in 0 until limit) {
            cachedCells[i] = null
        }
    }

    fun reset() {
        liveBuildings.clear()
        Arrays.fill(cachedCells, null)
    }
}

/**
 * Immutable copy-on-write per-player memory of witnessed non-own static buildings mounted on
 * [StepState] for zero-copy [StepState.fork] and atomic candidate-step rollback.
 */
internal class FogBuildingGhostMemory(
    val revision: Long,
    internal val byViewer: Map<String, ViewerMemory>,
) {
    internal class StoredGhost(
        val ghost: FogBuildingGhost,
        val anchorCol: Int,
        val anchorRow: Int,
        val packedCells: LongArray,
        val minCol: Int,
        val maxCol: Int,
        val minRow: Int,
        val maxRow: Int,
    ) {
        /**
         * Pure scalar match against static fields; on a fixed scenario [MapDefinition], matching
         * these scalars guarantees identical footprint cells without recomputing `footprint(...)`.
         */
        fun matchesStaticScalar(
            typeId: String,
            ownerPlayerId: String,
            position: Position,
            heading: Double,
            anchorCol: Int,
            anchorRow: Int,
        ): Boolean =
            this.anchorCol == anchorCol &&
                this.anchorRow == anchorRow &&
                ghost.typeId == typeId &&
                ghost.ownerPlayerId == ownerPlayerId &&
                ghost.position.x.toRawBits() == position.x.toRawBits() &&
                ghost.position.y.toRawBits() == position.y.toRawBits() &&
                ghost.heading.toRawBits() == heading.toRawBits()

        /**
         * Conservative tile-space AABB rejection test so distant visible buildings never allocate
         * exact footprint lists during overlap checks.
         */
        fun mayOverlapBuilding(col: Int, row: Int, footprint: BuildingFootprint?): Boolean {
            val halfExtent = if (footprint != null) {
                maxOf(
                    abs(footprint.left),
                    abs(footprint.right),
                    abs(footprint.top),
                    abs(footprint.bottom),
                ) + 2
            } else {
                2
            }
            return col + halfExtent >= minCol &&
                col - halfExtent <= maxCol &&
                row + halfExtent >= minRow &&
                row - halfExtent <= maxRow
        }

        fun overlapsAny(otherPackedCells: LongArray): Boolean {
            val a = packedCells
            val b = otherPackedCells
            var ia = 0
            var ib = 0
            while (ia < a.size && ib < b.size) {
                val va = a[ia]
                val vb = b[ib]
                when {
                    va == vb -> return true
                    va < vb -> ia++
                    else -> ib++
                }
            }
            return false
        }
    }

    internal class ViewerMemory(
        val byUnitId: Map<String, StoredGhost>,
        val orderedStored: Array<StoredGhost>,
        val orderedGhosts: List<FogBuildingGhost>,
    )

    fun isEmpty(): Boolean = byViewer.isEmpty()

    fun forViewer(playerId: String): List<FogBuildingGhost> =
        byViewer[playerId]?.orderedGhosts ?: EMPTY_UNMODIFIABLE_GHOSTS

    fun validate(input: Scenario) {
        if (byViewer.isEmpty()) return
        val validPlayers = HashSet<String>(input.players.size * 2)
        for (p in input.players) validPlayers.add(p.playerId)
        for ((viewer, mem) in byViewer) {
            require(viewer in validPlayers) { "Fog ghost viewer '$viewer' is not a declared player" }
            require(mem.byUnitId.size == mem.orderedGhosts.size && mem.orderedStored.size == mem.orderedGhosts.size) {
                "Fog ghost index mismatch for '$viewer'"
            }
            for (i in 0 until mem.orderedGhosts.size) {
                val g = mem.orderedGhosts[i]
                require(g.ownerPlayerId != viewer) { "Fog ghost '${g.buildingUnitId}' must not belong to viewer '$viewer'" }
                require(g.ownerPlayerId in validPlayers) { "Fog ghost owner '${g.ownerPlayerId}' is not a declared player" }
                require(g.typeId in input.unitDefinitions) { "Unknown fog ghost typeId '${g.typeId}'" }
                require(g.position.x.isFinite() && g.position.y.isFinite() && g.heading.isFinite()) {
                    "Fog ghost coordinates and heading must be finite"
                }
                require(g.footprintCells.isNotEmpty()) { "Fog ghost '${g.buildingUnitId}' must have footprint cells" }
            }
        }
    }

    companion object {
        val EMPTY_UNMODIFIABLE_GHOSTS: List<FogBuildingGhost> =
            Collections.unmodifiableList(ArrayList(0))

        val EMPTY: FogBuildingGhostMemory = FogBuildingGhostMemory(
            revision = 0L,
            byViewer = Collections.emptyMap(),
        )

        private fun packCell(col: Int, row: Int): Long =
            (row.toLong() shl 32) or (col.toLong() and 0xFFFFFFFFL)

        private fun createStoredGhost(
            unit: MutableUnit,
            anchorCol: Int,
            anchorRow: Int,
            cells: List<Pair<Int, Int>>,
            packed: LongArray,
        ): StoredGhost {
            var minC = anchorCol
            var maxC = anchorCol
            var minR = anchorRow
            var maxR = anchorRow
            for (i in 0 until cells.size) {
                val c = cells[i]
                if (c.first < minC) minC = c.first
                if (c.first > maxC) maxC = c.first
                if (c.second < minR) minR = c.second
                if (c.second > maxR) maxR = c.second
            }
            return StoredGhost(
                ghost = FogBuildingGhost(
                    buildingUnitId = unit.unitId,
                    typeId = unit.typeId,
                    ownerPlayerId = unit.ownerPlayerId,
                    position = unit.position,
                    heading = unit.heading,
                    footprintCells = cells,
                ),
                anchorCol = anchorCol,
                anchorRow = anchorRow,
                packedCells = packed,
                minCol = minC,
                maxCol = maxC,
                minRow = minR,
                maxRow = maxR,
            )
        }

        private fun computeCanonicalCells(
            map: MapDefinition,
            unit: MutableUnit,
            anchorCol: Int,
            anchorRow: Int,
        ): Pair<List<Pair<Int, Int>>, LongArray> {
            val bld = unit.definition.building
            val rawCells = if (bld != null) {
                try {
                    ConstructionPlacement.footprint(
                        map.widthTiles,
                        map.heightTiles,
                        map.tileWidth,
                        map.tileHeight,
                        unit.position,
                        bld.footprint,
                        bld.anchor,
                        clipToMap = true,
                    ).cells
                } catch (_: IllegalArgumentException) {
                    emptyList()
                }
            } else {
                emptyList()
            }
            val list = if (rawCells.isEmpty()) {
                Collections.singletonList(anchorCol to anchorRow)
            } else if (rawCells.size == 1) {
                Collections.singletonList(rawCells[0])
            } else {
                val sorted = ArrayList<Pair<Int, Int>>(rawCells.size)
                sorted.addAll(rawCells)
                sorted.sortWith(compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first })
                Collections.unmodifiableList(sorted)
            }
            val packed = LongArray(list.size)
            for (i in 0 until list.size) {
                val c = list[i]
                packed[i] = packCell(c.first, c.second)
            }
            if (packed.size > 1) Arrays.sort(packed)
            return list to packed
        }

        fun advance(
            previous: FogBuildingGhostMemory,
            rules: KnowledgeRules,
            input: Scenario,
            units: Map<String, MutableUnit>,
            views: Map<String, VisionSnapshot>,
            scratch: FogGhostAdvanceScratch,
        ): FogBuildingGhostMemory {
            if (rules.retention != TerrainRetention.MEMORY) {
                return if (previous.isEmpty()) previous else EMPTY
            }
            val map = input.map
            val liveBuildings = scratch.liveBuildings
            liveBuildings.clear()
            var bldCount = 0
            try {
                for (u in units.values) {
                    if (u.alive && !u.reclaimed && u.carriedBy == null && u.attachment == null &&
                        u.definition.building != null && !PlayableZoneRuntime.isUnitDormant(u, units, map)
                    ) {
                        liveBuildings.add(u)
                    }
                }
                bldCount = liveBuildings.size
                if (bldCount == 0 && previous.isEmpty()) {
                    return previous
                }

                scratch.ensureCapacity(bldCount)
                val anchorCols = scratch.anchorCols
                val anchorRows = scratch.anchorRows
                val cachedCells = scratch.cachedCells
                for (bi in 0 until bldCount) {
                    val pos = liveBuildings[bi].position
                    anchorCols[bi] = MapBounds.cell(pos.x, map.tileWidth, map.widthTiles)
                    anchorRows[bi] = MapBounds.cell(pos.y, map.tileHeight, map.heightTiles)
                }

                var nextByViewer: LinkedHashMap<String, ViewerMemory>? = null
                val players = input.players
                for (pi in 0 until players.size) {
                    val viewerId = players[pi].playerId
                    val view = views[viewerId] ?: continue
                    val updatedMem = reconcileViewerGhosts(
                        viewerId = viewerId,
                        view = view,
                        prevMem = previous.byViewer[viewerId],
                        map = map,
                        liveBuildings = liveBuildings,
                        bldCount = bldCount,
                        anchorCols = anchorCols,
                        anchorRows = anchorRows,
                        cachedCells = cachedCells,
                    )
                    if (updatedMem === UNCHANGED_VIEWER_SENTINEL) continue
                    val targetByViewer = nextByViewer ?: LinkedHashMap<String, ViewerMemory>(previous.byViewer.size + 2).also {
                        it.putAll(previous.byViewer)
                        nextByViewer = it
                    }
                    if (updatedMem == null) {
                        targetByViewer.remove(viewerId)
                    } else {
                        targetByViewer[viewerId] = updatedMem
                    }
                }

                val updatedByViewer = nextByViewer ?: return previous
                return FogBuildingGhostMemory(
                    revision = previous.revision + 1L,
                    byViewer = Collections.unmodifiableMap(updatedByViewer),
                )
            } finally {
                scratch.clearFrameRefs(bldCount)
            }
        }

        private val UNCHANGED_VIEWER_SENTINEL = ViewerMemory(
            byUnitId = emptyMap(),
            orderedStored = emptyArray(),
            orderedGhosts = emptyList(),
        )

        private fun cellsForBuilding(
            map: MapDefinition,
            liveBuildings: ArrayList<MutableUnit>,
            anchorCols: IntArray,
            anchorRows: IntArray,
            cachedCells: Array<Pair<List<Pair<Int, Int>>, LongArray>?>,
            index: Int,
        ): Pair<List<Pair<Int, Int>>, LongArray> {
            cachedCells[index]?.let { return it }
            val computed = computeCanonicalCells(map, liveBuildings[index], anchorCols[index], anchorRows[index])
            cachedCells[index] = computed
            return computed
        }

        private fun findVisibleForeignLiveBuilding(
            gid: String,
            viewerId: String,
            view: VisionSnapshot,
            liveBuildings: ArrayList<MutableUnit>,
            bldCount: Int,
            anchorCols: IntArray,
            anchorRows: IntArray,
        ): Int {
            for (bi in 0 until bldCount) {
                val u = liveBuildings[bi]
                if (u.unitId == gid && u.ownerPlayerId != viewerId && view.contains(anchorCols[bi], anchorRows[bi])) {
                    return bi
                }
            }
            return -1
        }

        private fun storedGhostOverlapsAnyVisibleBuilding(
            stored: StoredGhost,
            view: VisionSnapshot,
            map: MapDefinition,
            liveBuildings: ArrayList<MutableUnit>,
            bldCount: Int,
            anchorCols: IntArray,
            anchorRows: IntArray,
            cachedCells: Array<Pair<List<Pair<Int, Int>>, LongArray>?>,
        ): Boolean {
            for (bi in 0 until bldCount) {
                val col = anchorCols[bi]
                val row = anchorRows[bi]
                if (!view.contains(col, row)) continue
                val u = liveBuildings[bi]
                if (!stored.mayOverlapBuilding(col, row, u.definition.building?.footprint)) continue
                val (_, packed) = cellsForBuilding(map, liveBuildings, anchorCols, anchorRows, cachedCells, bi)
                if (stored.overlapsAny(packed)) return true
            }
            return false
        }

        private fun hasViewerGhostDelta(
            viewerId: String,
            view: VisionSnapshot,
            prevMap: Map<String, StoredGhost>?,
            prevStored: Array<StoredGhost>?,
            visibleAnyCount: Int,
            visibleNonOwnCount: Int,
            map: MapDefinition,
            liveBuildings: ArrayList<MutableUnit>,
            bldCount: Int,
            anchorCols: IntArray,
            anchorRows: IntArray,
            cachedCells: Array<Pair<List<Pair<Int, Int>>, LongArray>?>,
        ): Boolean {
            if (prevStored != null) {
                for (si in 0 until prevStored.size) {
                    val stored = prevStored[si]
                    if (!PlayableZoneRuntime.isCellPlayable(stored.anchorCol, stored.anchorRow, map)) {
                        return true
                    }
                    val liveIndex = findVisibleForeignLiveBuilding(
                        stored.ghost.buildingUnitId, viewerId, view, liveBuildings, bldCount, anchorCols, anchorRows,
                    )
                    if (liveIndex >= 0) {
                        val u = liveBuildings[liveIndex]
                        if (!stored.matchesStaticScalar(
                                u.typeId, u.ownerPlayerId, u.position, u.heading,
                                anchorCols[liveIndex], anchorRows[liveIndex],
                            )
                        ) return true
                    } else if (view.contains(stored.anchorCol, stored.anchorRow)) {
                        return true
                    } else if (visibleAnyCount > 0 && storedGhostOverlapsAnyVisibleBuilding(
                            stored, view, map, liveBuildings, bldCount, anchorCols, anchorRows, cachedCells,
                        )
                    ) {
                        return true
                    }
                }
            }
            if (visibleNonOwnCount > 0) {
                for (bi in 0 until bldCount) {
                    val u = liveBuildings[bi]
                    if (u.ownerPlayerId == viewerId || !view.contains(anchorCols[bi], anchorRows[bi])) continue
                    if (prevMap == null || u.unitId !in prevMap) return true
                }
            }
            return false
        }

        private fun reconcileViewerGhosts(
            viewerId: String,
            view: VisionSnapshot,
            prevMem: ViewerMemory?,
            map: MapDefinition,
            liveBuildings: ArrayList<MutableUnit>,
            bldCount: Int,
            anchorCols: IntArray,
            anchorRows: IntArray,
            cachedCells: Array<Pair<List<Pair<Int, Int>>, LongArray>?>,
        ): ViewerMemory? {
            val prevMap = prevMem?.byUnitId
            val prevStored = prevMem?.orderedStored
            var visibleNonOwnCount = 0
            var visibleAnyCount = 0
            for (bi in 0 until bldCount) {
                if (view.contains(anchorCols[bi], anchorRows[bi])) {
                    visibleAnyCount++
                    if (liveBuildings[bi].ownerPlayerId != viewerId) {
                        visibleNonOwnCount++
                    }
                }
            }
            if (prevStored == null && visibleNonOwnCount == 0) {
                return UNCHANGED_VIEWER_SENTINEL
            }
            if (!hasViewerGhostDelta(
                    viewerId, view, prevMap, prevStored, visibleAnyCount, visibleNonOwnCount,
                    map, liveBuildings, bldCount, anchorCols, anchorRows, cachedCells,
                )
            ) {
                return UNCHANGED_VIEWER_SENTINEL
            }

            val updatedMap = LinkedHashMap<String, StoredGhost>((prevStored?.size ?: 0) + visibleNonOwnCount + 2)
            if (prevStored != null) {
                for (si in 0 until prevStored.size) {
                    val stored = prevStored[si]
                    if (!PlayableZoneRuntime.isCellPlayable(stored.anchorCol, stored.anchorRow, map)) continue
                    val gid = stored.ghost.buildingUnitId
                    val liveIndex = findVisibleForeignLiveBuilding(
                        gid, viewerId, view, liveBuildings, bldCount, anchorCols, anchorRows,
                    )
                    if (liveIndex >= 0) {
                        val u = liveBuildings[liveIndex]
                        updatedMap[gid] = if (stored.matchesStaticScalar(
                                u.typeId, u.ownerPlayerId, u.position, u.heading,
                                anchorCols[liveIndex], anchorRows[liveIndex],
                            )
                        ) {
                            stored
                        } else {
                            val (cells, packed) = cellsForBuilding(map, liveBuildings, anchorCols, anchorRows, cachedCells, liveIndex)
                            createStoredGhost(u, anchorCols[liveIndex], anchorRows[liveIndex], cells, packed)
                        }
                    } else if (!view.contains(stored.anchorCol, stored.anchorRow)) {
                        val overlapped = visibleAnyCount > 0 && storedGhostOverlapsAnyVisibleBuilding(
                            stored, view, map, liveBuildings, bldCount, anchorCols, anchorRows, cachedCells,
                        )
                        if (!overlapped) {
                            updatedMap[gid] = stored
                        }
                    }
                }
            }
            for (bi in 0 until bldCount) {
                val u = liveBuildings[bi]
                if (u.ownerPlayerId == viewerId || !view.contains(anchorCols[bi], anchorRows[bi])) continue
                if (u.unitId in updatedMap) continue
                val (cells, packed) = cellsForBuilding(map, liveBuildings, anchorCols, anchorRows, cachedCells, bi)
                updatedMap[u.unitId] = createStoredGhost(u, anchorCols[bi], anchorRows[bi], cells, packed)
            }
            if (updatedMap.isEmpty()) return null
            val storedList = ArrayList<StoredGhost>(updatedMap.size)
            for (entry in updatedMap.values) storedList.add(entry)
            if (storedList.size > 1) storedList.sortBy { it.ghost.buildingUnitId }
            val orderedStored = storedList.toTypedArray()
            val orderedGhosts = ArrayList<FogBuildingGhost>(orderedStored.size)
            for (i in orderedStored.indices) orderedGhosts.add(orderedStored[i].ghost)
            return ViewerMemory(
                byUnitId = Collections.unmodifiableMap(updatedMap),
                orderedStored = orderedStored,
                orderedGhosts = Collections.unmodifiableList(orderedGhosts),
            )
        }
    }
}
