package com.rustedwarfare.reforge.core.knowledge

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.WorldHandle
import java.util.Arrays
import java.util.Collections

class KnowledgeException(val code: String, message: String) : IllegalArgumentException(message)

data class VisibleTerrainCell(
    val column: Int,
    val row: Int,
    val blocked: Boolean,
    val groundGid: Int? = null,
    val layerBlockMask: Byte = 0,
)
data class CellKnowledge(val visible: Boolean, val lastKnownBlocked: Boolean?, val lastKnownGroundGid: Int? = null)

/** Bitmask helper for per-cell static multilayer blocking (Ground + Items + PathingOverride). */
object TerrainLayerBlockMask {
    const val BIT_LAND: Int = 1 shl 0
    const val BIT_WATER: Int = 1 shl 1
    const val BIT_HOVER: Int = 1 shl 2
    const val BIT_OVER_CLIFF: Int = 1 shl 3
    const val BIT_OVER_CLIFF_WATER: Int = 1 shl 4
    const val BIT_PRESENT: Int = 1 shl 5

    fun hasMask(mask: Byte): Boolean = (mask.toInt() and BIT_PRESENT) != 0

    fun isBlocked(mask: Byte, type: MovementType): Boolean {
        val m = mask.toInt()
        return when (type) {
            MovementType.LAND -> (m and BIT_LAND) != 0
            MovementType.WATER -> (m and BIT_WATER) != 0
            MovementType.HOVER -> (m and BIT_HOVER) != 0
            MovementType.OVER_CLIFF -> (m and BIT_OVER_CLIFF) != 0
            MovementType.OVER_CLIFF_WATER -> (m and BIT_OVER_CLIFF_WATER) != 0
            MovementType.AIR, MovementType.NONE -> false
        }
    }
}

class KnowledgeSnapshot private constructor(
    val worldId: String,
    val playerId: String,
    val width: Int,
    val height: Int,
    val revision: Long,
    internal val ownedCells: KnowledgeCells,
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

    fun layerBlockMaskAt(index: Int): Byte {
        if (index !in 0 until ownedCells.size)
            throw KnowledgeException("out-of-bounds", "Knowledge cell index $index is outside ${ownedCells.size}")
        return ownedCells.layerBlockMaskAt(index)
    }

    fun layerBlockMask(column: Int, row: Int): Byte {
        if (column !in 0 until width || row !in 0 until height)
            throw KnowledgeException("out-of-bounds", "Knowledge cell is outside the map")
        return ownedCells.layerBlockMaskAt(row * width + column)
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
class PlayerTerrainKnowledge internal constructor(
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
    initialSnapshot: KnowledgeSnapshot? = null,
) {
    private var cells = initialCells
    private var visibleIndices: IntArray? = initialVisibleIndices
    private var revision = initialRevision
    private var terrainRevision = initialTerrainRevision
    private var lastVisionArea: VisionArea? = initialLastVisionArea
    private var cachedSnapshot: KnowledgeSnapshot? = initialSnapshot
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
            layerBlockMasks: ByteArray? = null,
        ): PlayerTerrainKnowledge {
            validateCreateParameters(playerId, width, height, rules)
            val initial = if (rules.initialTerrainKnown) {
                KnowledgeCells.initialKnown(
                    width = width,
                    height = height,
                    isBlocked = { col, row -> blocking.isBlocked(col, row) },
                    groundGid = { index -> groundGids[index] },
                    layerBlockMask = { index -> if (layerBlockMasks != null && index < layerBlockMasks.size) layerBlockMasks[index] else 0 },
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
                val beforeMask = cells.layerBlockMaskAt(index)
                val after = if (rules.retention == TerrainRetention.MEMORY)
                    CellKnowledge(false, before.lastKnownBlocked, before.lastKnownGroundGid) else KnowledgeCells.UNKNOWN
                val afterMask: Byte = if (rules.retention == TerrainRetention.MEMORY) beforeMask else 0
                if (before != after || beforeMask != afterMask) {
                    changes.add(KnowledgeCellChange(index, before, after, beforeMask, afterMask))
                    if (before.lastKnownBlocked != after.lastKnownBlocked ||
                        before.lastKnownGroundGid != after.lastKnownGroundGid ||
                        beforeMask != afterMask
                    ) {
                        terrainChanged = true
                    }
                }
            }
        }
        for (cell in projection) {
            val index = cell.row * width + cell.column
            val before = cells[index]
            val beforeMask = cells.layerBlockMaskAt(index)
            if (!before.visible ||
                before.lastKnownBlocked != cell.blocked ||
                before.lastKnownGroundGid != cell.groundGid ||
                beforeMask != cell.layerBlockMask
            ) {
                val after = CellKnowledge(true, cell.blocked, cell.groundGid)
                changes.add(KnowledgeCellChange(index, before, after, beforeMask, cell.layerBlockMask))
                if (before.lastKnownBlocked != after.lastKnownBlocked ||
                    before.lastKnownGroundGid != after.lastKnownGroundGid ||
                    beforeMask != cell.layerBlockMask
                ) {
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
        layerBlockMasks: ByteArray?,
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
                    val beforeMask = cells.layerBlockMaskAt(index)
                    val after = if (rules.retention == TerrainRetention.MEMORY) {
                        CellKnowledge(false, before.lastKnownBlocked, before.lastKnownGroundGid)
                    } else {
                        KnowledgeCells.UNKNOWN
                    }
                    val afterMask: Byte = if (rules.retention == TerrainRetention.MEMORY) beforeMask else 0
                    if (before != after || beforeMask != afterMask) {
                        if (changes == null) changes = ArrayList(dirty.size)
                        changes.add(KnowledgeCellChange(index, before, after, beforeMask, afterMask))
                        if (before.lastKnownBlocked != after.lastKnownBlocked ||
                            before.lastKnownGroundGid != after.lastKnownGroundGid ||
                            beforeMask != afterMask
                        ) {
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
                    val layerMask: Byte = if (layerBlockMasks != null && index < layerBlockMasks.size) layerBlockMasks[index] else 0
                    val before = cells[index]
                    val beforeMask = cells.layerBlockMaskAt(index)
                    if (!before.visible ||
                        before.lastKnownBlocked != blocked ||
                        before.lastKnownGroundGid != gid ||
                        beforeMask != layerMask
                    ) {
                        val after = CellKnowledge(true, blocked, gid)
                        if (changes == null) changes = ArrayList(dirty.size)
                        changes.add(KnowledgeCellChange(index, before, after, beforeMask, layerMask))
                        if (before.lastKnownBlocked != after.lastKnownBlocked ||
                            before.lastKnownGroundGid != after.lastKnownGroundGid ||
                            beforeMask != layerMask
                        ) {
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
                    val beforeMask = cells.layerBlockMaskAt(index)
                    val after = if (rules.retention == TerrainRetention.MEMORY)
                        CellKnowledge(false, before.lastKnownBlocked, before.lastKnownGroundGid) else KnowledgeCells.UNKNOWN
                    val afterMask: Byte = if (rules.retention == TerrainRetention.MEMORY) beforeMask else 0
                    if (before != after || beforeMask != afterMask) {
                        if (changes == null) changes = ArrayList()
                        changes.add(KnowledgeCellChange(index, before, after, beforeMask, afterMask))
                        if (before.lastKnownBlocked != after.lastKnownBlocked ||
                            before.lastKnownGroundGid != after.lastKnownGroundGid ||
                            beforeMask != afterMask
                        ) {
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
                val layerMask: Byte = if (layerBlockMasks != null && index < layerBlockMasks.size) layerBlockMasks[index] else 0
                val before = cells[index]
                val beforeMask = cells.layerBlockMaskAt(index)
                if (!before.visible ||
                    before.lastKnownBlocked != blocked ||
                    before.lastKnownGroundGid != gid ||
                    beforeMask != layerMask
                ) {
                    val after = CellKnowledge(true, blocked, gid)
                    if (changes == null) changes = ArrayList()
                    changes.add(KnowledgeCellChange(index, before, after, beforeMask, layerMask))
                    if (before.lastKnownBlocked != after.lastKnownBlocked ||
                        before.lastKnownGroundGid != after.lastKnownGroundGid ||
                        beforeMask != layerMask
                    ) {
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

    /**
     * Deep-clones this knowledge store onto an independent [targetWorld] capability for fog-safe
     * forward-search clones (`ENG-P027-008`). Mutating or closing the returned store never affects
     * the parent world.
     */
    internal fun cloneForWorld(targetWorld: WorldHandle): PlayerTerrainKnowledge {
        check(!closed) { "Knowledge store is closed" }
        // Read-only extraction: after the O(Δ) updateFromVisionArea fast path, `visibleIndices` is null
        // while the live visible set resides in `lastVisionArea.cellIndices`. Never mutate `this`.
        val copiedVisible = (visibleIndices ?: lastVisionArea?.cellIndices)?.copyOf() ?: EMPTY_INDICES
        return PlayerTerrainKnowledge(
            world = targetWorld,
            playerId = playerId,
            width = width,
            height = height,
            rules = rules,
            initialCells = cells,
            initialRevision = 0L,
            initialVisibleIndices = copiedVisible,
            initialTerrainRevision = 0L,
            initialLastVisionArea = null,
        )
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
        layerBlockMasks: ByteArray? = null,
    ): KnowledgeProjection {
        checkAccess(world)
        val next = PlayerTerrainKnowledge(
            this.world, playerId, width, height, rules, cells, revision, visibleIndices, terrainRevision, lastVisionArea,
        ).also { it.cachedSnapshot = this.cachedSnapshot }
        val changes = next.updateFromVisionArea(area, blocking, groundGids, layerBlockMasks)
        return KnowledgeProjection(next, changes)
    }

    /**
     * Resynchronizes static terrain blocking bits on ALREADY-KNOWN cells after a runtime
     * [com.rustedwarfare.reforge.core.content.PlayableZoneMask] unlock/lock without ever
     * revealing unexplored cells (`ENG-P039-005`).
     */
    internal fun resyncStaticTerrainBlocking(
        world: WorldHandle,
        blocking: BlockingGrid,
        layerBlockMasks: ByteArray?,
    ): PlayerTerrainKnowledge {
        checkAccess(world)
        val total = width * height
        var changes: ArrayList<KnowledgeCellChange>? = null
        for (idx in 0 until total) {
            val before = cells[idx]
            if (!before.visible && before.lastKnownBlocked == null && before.lastKnownGroundGid == null) continue
            val col = idx % width
            val row = idx / width
            val nextBlocked = blocking.isBlocked(col, row)
            val beforeMask = cells.layerBlockMaskAt(idx)
            val nextMask: Byte = if (layerBlockMasks != null && idx < layerBlockMasks.size) layerBlockMasks[idx] else 0
            if (before.lastKnownBlocked != nextBlocked || beforeMask != nextMask) {
                val after = CellKnowledge(before.visible, nextBlocked, before.lastKnownGroundGid)
                val list = changes ?: ArrayList<KnowledgeCellChange>().also { changes = it }
                list.add(KnowledgeCellChange(idx, before, after, beforeMask, nextMask))
            }
        }
        val finalChanges = changes
        if (finalChanges == null || finalChanges.isEmpty()) {
            return forkUnchanged(world).store
        }
        val updatedCells = cells.replacing(finalChanges)
        return PlayerTerrainKnowledge(
            world = this.world,
            playerId = playerId,
            width = width,
            height = height,
            rules = rules,
            initialCells = updatedCells,
            initialRevision = revision + 1L,
            initialVisibleIndices = visibleIndices,
            initialTerrainRevision = terrainRevision + 1L,
            initialLastVisionArea = null,
        )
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
