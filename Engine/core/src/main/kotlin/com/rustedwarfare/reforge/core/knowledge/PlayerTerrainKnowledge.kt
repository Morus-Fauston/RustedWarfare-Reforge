package com.rustedwarfare.reforge.core.knowledge

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.sim.WorldHandle
import java.util.Arrays
import java.util.Collections

class KnowledgeException(val code: String, message: String) : IllegalArgumentException(message)

data class VisibleTerrainCell(val column: Int, val row: Int, val blocked: Boolean, val groundGid: Int? = null)
data class CellKnowledge(val visible: Boolean, val lastKnownBlocked: Boolean?, val lastKnownGroundGid: Int? = null)

class KnowledgeSnapshot private constructor(
    val worldId: String,
    val playerId: String,
    val width: Int,
    val height: Int,
    val revision: Long,
    private val ownedCells: KnowledgeCells,
    val terrainRevision: Long = revision,
) {
    internal constructor(
        worldId: String,
        playerId: String,
        width: Int,
        height: Int,
        revision: Long,
        cells: List<CellKnowledge>,
    ) : this(worldId, playerId, width, height, revision, KnowledgeCells.copied(cells), revision)

    val cells: List<CellKnowledge> = ownedCells.view

    fun cellAt(index: Int): CellKnowledge {
        if (index !in 0 until ownedCells.size)
            throw KnowledgeException("out-of-bounds", "Knowledge cell index $index is outside ${ownedCells.size}")
        return ownedCells[index]
    }

    fun cell(column: Int, row: Int): CellKnowledge {
        if (column !in 0 until width || row !in 0 until height)
            throw KnowledgeException("out-of-bounds", "Knowledge cell is outside the map")
        return ownedCells[row * width + column]
    }

    fun planningBlocked(column: Int, row: Int): Boolean = cell(column, row).lastKnownBlocked ?: false

    fun forEachTerrainChangeFrom(previous: KnowledgeSnapshot, visit: (Int, CellKnowledge) -> Unit) {
        require(worldId == previous.worldId && playerId == previous.playerId &&
            width == previous.width && height == previous.height)
        ownedCells.forEachTerrainChangeFrom(previous.ownedCells, visit)
    }

    fun forEachCellChangeFrom(previous: KnowledgeSnapshot, visit: (Int, CellKnowledge) -> Unit) {
        require(worldId == previous.worldId && playerId == previous.playerId &&
            width == previous.width && height == previous.height)
        ownedCells.forEachCellChangeFrom(previous.ownedCells, visit)
    }

    internal companion object {
        fun owned(
            worldId: String,
            playerId: String,
            width: Int,
            height: Int,
            revision: Long,
            cells: KnowledgeCells,
            terrainRevision: Long = revision,
        ) = KnowledgeSnapshot(worldId, playerId, width, height, revision, cells, terrainRevision)
    }
}

/** Trusted host-only state: one store per player, no real-map reference or geometry producer. */
class PlayerTerrainKnowledge private constructor(
    private val world: WorldHandle,
    val playerId: String,
    val width: Int,
    val height: Int,
    val rules: KnowledgeRules,
    initialCells: KnowledgeCells,
    initialRevision: Long = 0L,
    initialVisibleIndices: IntArray? = EMPTY_INDICES,
    initialTerrainRevision: Long = initialRevision,
    initialLastVisionArea: VisionArea? = null,
) {
    private var cells = initialCells
    private var visibleIndices: IntArray? = initialVisibleIndices
    private var revision = initialRevision
    private var terrainRevision = initialTerrainRevision
    private var lastVisionArea: VisionArea? = initialLastVisionArea
    private var cachedSnapshot: KnowledgeSnapshot? = null
    private var closed = false

    private fun currentVisibleIndices(): IntArray =
        visibleIndices ?: (lastVisionArea?.cellIndices ?: EMPTY_INDICES).also { visibleIndices = it }

    companion object {
        private val EMPTY_INDICES = IntArray(0)

        private fun validateCreateParameters(playerId: String, width: Int, height: Int, rules: KnowledgeRules) {
            if (width <= 0 || height <= 0 || width.toLong() * height > Int.MAX_VALUE)
                throw KnowledgeException("invalid-dimensions", "Positive dimensions with product within Int are required")
            if (playerId.isBlank()) throw KnowledgeException("invalid-player", "Player ID must not be blank")
            if (rules.retention == TerrainRetention.HARDCORE_FORGET && rules.pathSource != PathInformationSource.PLAYER_KNOWLEDGE)
                throw KnowledgeException("incompatible-rules", "Hardcore forgetting requires player knowledge path information")
            if (rules.initialTerrainKnown && rules.retention == TerrainRetention.HARDCORE_FORGET)
                throw KnowledgeException("incompatible-rules", "Initial terrain reveal requires memory retention")
        }

        fun create(world: WorldHandle, playerId: String, width: Int, height: Int, rules: KnowledgeRules): PlayerTerrainKnowledge {
            validateCreateParameters(playerId, width, height, rules)
            val initial = if (rules.initialTerrainKnown) {
                KnowledgeCells.initialKnown(width, height, { _, _ -> false }, { null })
            } else {
                KnowledgeCells.unknown(width * height)
            }
            return PlayerTerrainKnowledge(world, playerId, width, height, rules, initial)
        }

        internal fun createWithStaticTerrain(
            world: WorldHandle,
            playerId: String,
            width: Int,
            height: Int,
            rules: KnowledgeRules,
            blocking: BlockingGrid,
            groundGids: IntArray,
        ): PlayerTerrainKnowledge {
            validateCreateParameters(playerId, width, height, rules)
            val initial = if (rules.initialTerrainKnown) {
                KnowledgeCells.initialKnown(
                    width = width,
                    height = height,
                    isBlocked = { col, row -> blocking.isBlocked(col, row) },
                    groundGid = { index -> groundGids[index] },
                )
            } else {
                KnowledgeCells.unknown(width * height)
            }
            return PlayerTerrainKnowledge(world, playerId, width, height, rules, initial)
        }
    }

    fun accept(world: WorldHandle, visibleTerrain: List<VisibleTerrainCell>) {
        checkAccess(world)
        update(visibleTerrain)
    }

    private fun update(visibleTerrain: List<VisibleTerrainCell>): List<KnowledgeCellChange> {
        val projection = visibleTerrain.toList()
        val seen = HashSet<Int>((projection.size * 4) / 3 + 2)
        val nextVisible = IntArray(projection.size)
        for (i in projection.indices) {
            val cell = projection[i]
            if (cell.column !in 0 until width || cell.row !in 0 until height)
                throw KnowledgeException("out-of-bounds", "Visible terrain cell is outside the map")
            val index = cell.row * width + cell.column
            if (!seen.add(index))
                throw KnowledgeException("duplicate-cell", "Visible terrain projection contains a repeated cell")
            nextVisible[i] = index
        }
        Arrays.sort(nextVisible)
        val changes = ArrayList<KnowledgeCellChange>()
        var terrainChanged = false
        for (index in currentVisibleIndices()) {
            if (Arrays.binarySearch(nextVisible, index) < 0) {
                val before = cells[index]
                val after = if (rules.retention == TerrainRetention.MEMORY)
                    CellKnowledge(false, before.lastKnownBlocked, before.lastKnownGroundGid) else KnowledgeCells.UNKNOWN
                if (before != after) {
                    changes.add(KnowledgeCellChange(index, before, after))
                    if (before.lastKnownBlocked != after.lastKnownBlocked || before.lastKnownGroundGid != after.lastKnownGroundGid) {
                        terrainChanged = true
                    }
                }
            }
        }
        for (cell in projection) {
            val index = cell.row * width + cell.column
            val before = cells[index]
            if (!before.visible || before.lastKnownBlocked != cell.blocked || before.lastKnownGroundGid != cell.groundGid) {
                val after = CellKnowledge(true, cell.blocked, cell.groundGid)
                changes.add(KnowledgeCellChange(index, before, after))
                if (before.lastKnownBlocked != after.lastKnownBlocked || before.lastKnownGroundGid != after.lastKnownGroundGid) {
                    terrainChanged = true
                }
            }
        }
        visibleIndices = nextVisible
        lastVisionArea = null
        if (changes.isNotEmpty()) {
            cells = cells.replacing(changes)
            revision++
            if (terrainChanged) {
                terrainRevision++
            }
            cachedSnapshot = null
        }
        return Collections.unmodifiableList(changes)
    }

    /**
     * Zero-boxing `O(Δ)` fast path consuming an immutable [VisionArea] and static map arrays directly
     * (`ENG-P023-002` H-08). When [area] derives directly from [lastVisionArea], only the `Δ` cells in
     * `area.deltaVisibilityIndices` that actually entered or left vision are visited.
     */
    private fun updateFromVisionArea(
        area: VisionArea,
        blocking: BlockingGrid,
        groundGids: IntArray,
    ): List<KnowledgeCellChange> {
        var changes: ArrayList<KnowledgeCellChange>? = null
        var terrainChanged = false
        val prevArea = lastVisionArea
        if (prevArea != null && area.deltaFromAreaId == prevArea.areaId) {
            val dirty = area.deltaVisibilityIndices
            // Preserve exact order parity with full scan: process lost-visibility cells first, then newly
            // visible cells in ascending index order.
            for (i in dirty.indices) {
                val index = dirty[i]
                if (!area.containsIndex(index)) {
                    val before = cells[index]
                    val after = if (rules.retention == TerrainRetention.MEMORY) {
                        CellKnowledge(false, before.lastKnownBlocked, before.lastKnownGroundGid)
                    } else {
                        KnowledgeCells.UNKNOWN
                    }
                    if (before != after) {
                        if (changes == null) changes = ArrayList(dirty.size)
                        changes.add(KnowledgeCellChange(index, before, after))
                        if (before.lastKnownBlocked != after.lastKnownBlocked || before.lastKnownGroundGid != after.lastKnownGroundGid) {
                            terrainChanged = true
                        }
                    }
                }
            }
            for (i in dirty.indices) {
                val index = dirty[i]
                if (area.containsIndex(index)) {
                    val col = index % width
                    val row = index / width
                    val blocked = blocking.isBlocked(col, row)
                    val gid = groundGids[index]
                    val before = cells[index]
                    if (!before.visible || before.lastKnownBlocked != blocked || before.lastKnownGroundGid != gid) {
                        val after = CellKnowledge(true, blocked, gid)
                        if (changes == null) changes = ArrayList(dirty.size)
                        changes.add(KnowledgeCellChange(index, before, after))
                        if (before.lastKnownBlocked != after.lastKnownBlocked || before.lastKnownGroundGid != after.lastKnownGroundGid) {
                            terrainChanged = true
                        }
                    }
                }
            }
            visibleIndices = null
            lastVisionArea = area
        } else {
            val nextVisible = area.cellIndices
            val prevVisible = currentVisibleIndices()
            for (i in prevVisible.indices) {
                val index = prevVisible[i]
                if (!area.containsIndex(index)) {
                    val before = cells[index]
                    val after = if (rules.retention == TerrainRetention.MEMORY)
                        CellKnowledge(false, before.lastKnownBlocked, before.lastKnownGroundGid) else KnowledgeCells.UNKNOWN
                    if (before != after) {
                        if (changes == null) changes = ArrayList()
                        changes.add(KnowledgeCellChange(index, before, after))
                        if (before.lastKnownBlocked != after.lastKnownBlocked || before.lastKnownGroundGid != after.lastKnownGroundGid) {
                            terrainChanged = true
                        }
                    }
                }
            }
            for (i in nextVisible.indices) {
                val index = nextVisible[i]
                val col = index % width
                val row = index / width
                val blocked = blocking.isBlocked(col, row)
                val gid = groundGids[index]
                val before = cells[index]
                if (!before.visible || before.lastKnownBlocked != blocked || before.lastKnownGroundGid != gid) {
                    val after = CellKnowledge(true, blocked, gid)
                    if (changes == null) changes = ArrayList()
                    changes.add(KnowledgeCellChange(index, before, after))
                    if (before.lastKnownBlocked != after.lastKnownBlocked || before.lastKnownGroundGid != after.lastKnownGroundGid) {
                        terrainChanged = true
                    }
                }
            }
            visibleIndices = nextVisible
            lastVisionArea = area
        }
        if (changes != null && changes.isNotEmpty()) {
            cells = cells.replacing(changes)
            revision++
            if (terrainChanged) {
                terrainRevision++
            }
            cachedSnapshot = null
            return Collections.unmodifiableList(changes)
        }
        return emptyList()
    }

    fun snapshot(world: WorldHandle): KnowledgeSnapshot {
        checkAccess(world)
        return cachedSnapshot ?: KnowledgeSnapshot.owned(this.world.id, playerId, width, height, revision, cells, terrainRevision)
            .also { cachedSnapshot = it }
    }

    internal fun forkUnchanged(world: WorldHandle): KnowledgeProjection {
        checkAccess(world)
        val next = PlayerTerrainKnowledge(
            this.world, playerId, width, height, rules, cells, revision, visibleIndices, terrainRevision, lastVisionArea,
        ).also { it.cachedSnapshot = this.cachedSnapshot }
        return KnowledgeProjection(next, emptyList())
    }

    internal fun projected(world: WorldHandle, visibleTerrain: List<VisibleTerrainCell>): KnowledgeProjection {
        checkAccess(world)
        // accept replaces the list atomically; neither this store nor the projection mutates it.
        val next = PlayerTerrainKnowledge(
            this.world, playerId, width, height, rules, cells, revision, visibleIndices, terrainRevision, lastVisionArea,
        ).also { it.cachedSnapshot = this.cachedSnapshot }
        val changes = next.update(visibleTerrain)
        return KnowledgeProjection(next, changes)
    }

    internal fun projectedFromVisionArea(
        world: WorldHandle,
        area: VisionArea,
        blocking: BlockingGrid,
        groundGids: IntArray,
    ): KnowledgeProjection {
        checkAccess(world)
        val next = PlayerTerrainKnowledge(
            this.world, playerId, width, height, rules, cells, revision, visibleIndices, terrainRevision, lastVisionArea,
        ).also { it.cachedSnapshot = this.cachedSnapshot }
        val changes = next.updateFromVisionArea(area, blocking, groundGids)
        return KnowledgeProjection(next, changes)
    }

    fun close() {
        if (closed) return
        closed = true
        cells = KnowledgeCells.unknown(0)
        visibleIndices = EMPTY_INDICES
        lastVisionArea = null
        cachedSnapshot = null
    }

    private fun checkAccess(world: WorldHandle) {
        if (closed) throw KnowledgeException("closed", "Knowledge store is closed")
        if (world !== this.world) throw KnowledgeException("stale-world", "Knowledge access belongs to a different world capability")
    }
}
