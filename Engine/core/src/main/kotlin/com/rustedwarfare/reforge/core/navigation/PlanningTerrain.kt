package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.waterBlocked
import com.rustedwarfare.reforge.core.content.GroundRules
import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.core.knowledge.CellKnowledge

class PlanningException(val code: String, message: String) : IllegalArgumentException(message)

internal class FogKnowledgeState(
    val snapshot: KnowledgeSnapshot,
    val movementType: MovementType,
    val fixedKnown: Set<Pair<Int, Int>> = emptySet(),
) {
    fun isUnknownBaseCell(baseCol: Int, baseRow: Int): Boolean {
        if (baseCol !in 0 until snapshot.width || baseRow !in 0 until snapshot.height) return false
        if (fixedKnown.isNotEmpty() && (baseCol to baseRow) in fixedKnown) return false
        return snapshot.cell(baseCol, baseRow).isUnknownForMovement(movementType)
    }

    fun withFixedKnown(extraKnown: Set<Pair<Int, Int>>): FogKnowledgeState =
        if (extraKnown.isEmpty()) this
        else FogKnowledgeState(
            snapshot = snapshot,
            movementType = movementType,
            fixedKnown = if (fixedKnown.isEmpty()) extraKnown else fixedKnown + extraKnown,
        )
}

/** A self-contained planning value implementing [AuthorizedNavigationTerrain], retaining no truth reference. */
class PlanningTerrain private constructor(
    override val widthTiles: Int,
    override val heightTiles: Int,
    override val tileWidth: Int,
    override val tileHeight: Int,
    private val cells: BooleanArray,
    private val blockedIndex: BlockedCellIndex,
    private val subdivision: Int,
    private val prebuiltClearance: TerrainClearanceField? = null,
    prebuiltGateThroatMask: BooleanArray? = null,
    internal val lastDeltaFromId: Long = 0L,
    internal val lastDeltaCells: IntArray? = null,
    initialFogState: FogKnowledgeState? = null,
) : AuthorizedNavigationTerrain {
    internal val terrainId: Long = nextTerrainId.incrementAndGet()
    internal val isSubdivided: Boolean get() = subdivision > 1
    @Volatile
    internal var fogState: FogKnowledgeState? = initialFogState
        private set
    private val clearanceLock = Any()
    @Volatile
    private var lazyClearance: TerrainClearanceField? = prebuiltClearance
    @Volatile
    private var lazyGateThroatMask: BooleanArray? = prebuiltGateThroatMask
    private var lazyWideYieldByRings: HashMap<Int, BooleanArray>? = null
    private var lazyBuildingExclusions: LinkedHashMap<Set<Pair<Int, Int>>, PlanningTerrain>? = null

    private constructor(
        width: Int,
        height: Int,
        tileWidth: Int,
        tileHeight: Int,
        cells: BooleanArray,
        validated: Unit,
        prebuiltClearance: TerrainClearanceField? = null,
        prebuiltGateThroatMask: BooleanArray? = null,
        lastDeltaFromId: Long = 0L,
        lastDeltaCells: IntArray? = null,
        initialFogState: FogKnowledgeState? = null,
    ) : this(
        width, height, tileWidth, tileHeight, cells, BlockedCellIndex(width, cells), 1,
        prebuiltClearance, prebuiltGateThroatMask, lastDeltaFromId, lastDeltaCells, initialFogState,
    )

    constructor(widthTiles: Int, heightTiles: Int, tileWidth: Int, tileHeight: Int, blocked: BooleanArray) :
        this(widthTiles, heightTiles, tileWidth, tileHeight, blocked.run {
            validateShape(widthTiles, heightTiles, tileWidth, tileHeight)
            if (size.toLong() != widthTiles.toLong() * heightTiles)
                throw PlanningException("invalid-blocking", "Blocking count must match planning dimensions")
            copyOf()
        }, Unit)

    /**
     * Returns the immutable clearance distance field & 4-connected component topology over the
     * underlying base grid (`subdivision == 1`). Built lazily once and incrementally updated on
     * [withBuildings] / [withUpdatedKnowledge].
     */
    internal fun clearanceField(): TerrainClearanceField {
        lazyClearance?.let { return it }
        synchronized(clearanceLock) {
            lazyClearance?.let { return it }
            val baseW = widthTiles / subdivision
            val baseH = heightTiles / subdivision
            val built = TerrainClearanceField.build(baseW, baseH, cells)
            lazyClearance = built
            return built
        }
    }

    /** O(1) Chebyshev obstacle clearance rings for cell `(column, row)`. */
    override fun clearanceRings(column: Int, row: Int): Int {
        if (column !in 0 until widthTiles || row !in 0 until heightTiles)
            throw PlanningException("out-of-bounds", "Planning cell is outside the terrain")
        val field = clearanceField()
        return if (subdivision == 1) field.clearanceRings(column, row)
        else field.clearanceRings(column / subdivision, row / subdivision) * subdivision
    }

    /**
     * O(1) center-clearance check matching center-terrain semantics without scanning the full map.
     */
    override fun allowsCenter(column: Int, row: Int, radius: Double): Boolean {
        if (!radius.isFinite() || radius < 0.0) return false
        if (column !in 0 until widthTiles || row !in 0 until heightTiles) return false
        val blocked = cells[(row / subdivision) * (widthTiles / subdivision) + column / subdivision]
        if (blocked) return false
        val cx = (column + 0.5) * tileWidth
        val cy = (row + 0.5) * tileHeight
        val mapW = widthTiles.toDouble() * tileWidth
        val mapH = heightTiles.toDouble() * tileHeight
        return cx >= radius && cy >= radius && cx <= mapW - radius && cy <= mapH - radius
    }

    override fun allowsDiskClearance(column: Int, row: Int, radius: Double): Boolean {
        if (!allowsCenter(column, row, radius)) return false
        return clearanceRings(column, row) >= clearanceBandFor(radius)
    }

    /**
     * O(1) 4-connected passability reachability test between two grid cells on the authorized
     * planning graph. Returns false immediately when the goal lies inside an enclosed island or
     * disconnected pocket, letting callers bypass full-map search with 0 node expansions.
     */
    internal fun isCellConnected(
        startCol: Int,
        startRow: Int,
        goalCol: Int,
        goalRow: Int,
    ): Boolean = isConnected(startCol, startRow, goalCol, goalRow, 1)

    override fun isConnected(
        startCol: Int,
        startRow: Int,
        goalCol: Int,
        goalRow: Int,
        minRings: Int,
    ): Boolean {
        if (startCol !in 0 until widthTiles || startRow !in 0 until heightTiles ||
            goalCol !in 0 until widthTiles || goalRow !in 0 until heightTiles
        ) return false
        val field = clearanceField()
        return field.isConnected(
            startCol / subdivision,
            startRow / subdivision,
            goalCol / subdivision,
            goalRow / subdivision,
            minRings,
        )
    }

    /** O(1) 4-connected component ID for cell `(column, row)` under [minRings] (`0` if below threshold). */
    override fun componentId(column: Int, row: Int, minRings: Int): Int {
        if (column !in 0 until widthTiles || row !in 0 until heightTiles) return 0
        return clearanceField().componentId(column / subdivision, row / subdivision, minRings)
    }

    internal fun gateThroatMask(): BooleanArray {
        check(subdivision == 1) { "Gate-throat mask belongs to base terrain resolution" }
        lazyGateThroatMask?.let { return it }
        synchronized(clearanceLock) {
            lazyGateThroatMask?.let { return it }
            gateMaskComputeCount++
            return NavigationTopologyMasks.computeGateThroatMask(this).also { lazyGateThroatMask = it }
        }
    }

    internal fun wideYieldMask(wideCorridorRings: Int, enabled: Boolean): BooleanArray {
        if (!enabled) return NavigationTopologyMasks.EMPTY_BOOLEAN_ARRAY
        check(subdivision == 1) { "Wide-yield mask belongs to base terrain resolution" }
        val throat = gateThroatMask()
        synchronized(clearanceLock) {
            val map = lazyWideYieldByRings ?: HashMap<Int, BooleanArray>(2).also { lazyWideYieldByRings = it }
            return map.getOrPut(wideCorridorRings) {
                NavigationTopologyMasks.computeWideYieldMask(this, wideCorridorRings, throat)
            }
        }
    }

    override fun isGateThroat(column: Int, row: Int): Boolean {
        if (column !in 0 until widthTiles || row !in 0 until heightTiles) return false
        if (subdivision == 1) return gateThroatMask()[row * widthTiles + column]
        val baseW = widthTiles / subdivision
        val baseTerrain = PlanningTerrain(baseW, heightTiles / subdivision, tileWidth * subdivision, tileHeight * subdivision, cells, blockedIndex, 1, lazyClearance)
        return baseTerrain.isGateThroat(column / subdivision, row / subdivision)
    }

    override fun singleTilePinholeAxis(column: Int, row: Int): Int =
        NavigationTopologyMasks.singleTilePinholeAxis(this, column, row)

    override fun allowsSegment(
        start: com.rustedwarfare.reforge.core.sim.Position,
        end: com.rustedwarfare.reforge.core.sim.Position,
        clearanceRadius: Double,
        boundaryRadius: Double,
    ): Boolean = PlanningSegmentClearance.allows(this, start, end, boundaryRadius, clearanceRadius)

    override fun isUnknownCell(column: Int, row: Int): Boolean {
        if (column !in 0 until widthTiles || row !in 0 until heightTiles) return false
        val fog = fogState ?: return false
        return fog.isUnknownBaseCell(column / subdivision, row / subdivision)
    }

    override fun isClosedKnownIslandToFogTarget(
        startCol: Int,
        startRow: Int,
        goalCol: Int,
        goalRow: Int,
    ): Boolean {
        val fog = fogState ?: return false
        if (startCol !in 0 until widthTiles || startRow !in 0 until heightTiles ||
            goalCol !in 0 until widthTiles || goalRow !in 0 until heightTiles
        ) return false
        if (!fog.isUnknownBaseCell(goalCol / subdivision, goalRow / subdivision)) return false
        val field = clearanceField()
        val baseGoalCol = goalCol / subdivision
        val baseGoalRow = goalRow / subdivision
        val goalComp = field.componentId(baseGoalCol, baseGoalRow, 1)
        val baseStartCol = startCol / subdivision
        val baseStartRow = startRow / subdivision
        val baseW = widthTiles / subdivision
        val baseH = heightTiles / subdivision
        val directStartComp = field.componentId(baseStartCol, baseStartRow, 1)
        if (directStartComp != 0) {
            if (directStartComp == goalComp) return false
            return !field.componentTouchesUnknown(directStartComp, fog)
        }
        var foundAnyPassable = false
        for (dy in -1..1) {
            val nr = baseStartRow + dy
            if (nr !in 0 until baseH) continue
            for (dx in -1..1) {
                val nc = baseStartCol + dx
                if (nc !in 0 until baseW) continue
                val cId = field.componentId(nc, nr, 1)
                if (cId != 0) {
                    foundAnyPassable = true
                    if (cId == goalComp || field.componentTouchesUnknown(cId, fog)) return false
                }
            }
        }
        return foundAnyPassable
    }

    internal fun isClosedKnownIslandToFogPosition(
        start: com.rustedwarfare.reforge.core.sim.Position,
        target: com.rustedwarfare.reforge.core.sim.Position,
    ): Boolean {
        if (fogState == null) return false
        val sc = kotlin.math.floor(start.x / tileWidth).toInt().coerceIn(0, widthTiles - 1)
        val sr = kotlin.math.floor(start.y / tileHeight).toInt().coerceIn(0, heightTiles - 1)
        val gc = kotlin.math.floor(target.x / tileWidth).toInt().coerceIn(0, widthTiles - 1)
        val gr = kotlin.math.floor(target.y / tileHeight).toInt().coerceIn(0, heightTiles - 1)
        return isClosedKnownIslandToFogTarget(sc, sr, gc, gr)
    }

    /** A finer graph over the same immutable authorized terrain. No second mask or index is built. */
    internal fun subdivided(factor: Int): PlanningTerrain {
        require(factor > 0 && tileWidth % factor == 0 && tileHeight % factor == 0)
        require(widthTiles.toLong() * heightTiles * factor <= Int.MAX_VALUE / factor)
        return PlanningTerrain(widthTiles * factor, heightTiles * factor, tileWidth / factor, tileHeight / factor,
            cells, blockedIndex, subdivision * factor, lazyClearance, initialFogState = fogState)
    }

    internal fun anyBlocked(firstColumn: Int, lastColumn: Int, firstRow: Int, lastRow: Int,
                            predicate: (Int, Int) -> Boolean): Boolean =
        anyBlockedPrim(firstColumn, lastColumn, firstRow, lastRow) { x, y -> predicate(x, y) }

    internal fun anyBlockedPrim(firstColumn: Int, lastColumn: Int, firstRow: Int, lastRow: Int,
                                predicate: IntCellPredicate): Boolean {
        if (subdivision == 1) return blockedIndex.anyPrim(firstColumn, lastColumn, firstRow, lastRow, predicate)
        if (firstColumn > lastColumn || firstRow > lastRow) return false
        return blockedIndex.anyPrim(firstColumn / subdivision, lastColumn / subdivision,
            firstRow / subdivision, lastRow / subdivision) { column, row ->
            val left = column * subdivision
            val top = row * subdivision
            for (y in maxOf(firstRow, top)..minOf(lastRow, top + subdivision - 1))
                for (x in maxOf(firstColumn, left)..minOf(lastColumn, left + subdivision - 1))
                    if (predicate.test(x, y)) return@anyPrim true
            false
        }
    }

    override fun isBlocked(column: Int, row: Int): Boolean {
        if(column !in 0 until widthTiles || row !in 0 until heightTiles) throw PlanningException("out-of-bounds", "Planning cell is outside the terrain")
        return cells[(row / subdivision) * (widthTiles / subdivision) + column / subdivision]
    }

    private fun cellCopy() = if (subdivision == 1) cells.copyOf() else
        BooleanArray(widthTiles * heightTiles) { isBlocked(it % widthTiles, it / widthTiles) }

    /**
     * Incremental building-set transition directly from `this` (which represents `ground + oldBuildings`)
     * to `ground + newBuildings`, preserving `lastDeltaFromId = this.terrainId` so active flow fields
     * inspect only the few added/removed building cells instead of rescanning the full map.
     */
    internal fun withUpdatedBuildings(
        ground: PlanningTerrain,
        oldBuildings: Set<Pair<Int, Int>>,
        newBuildings: Set<Pair<Int, Int>>,
    ): PlanningTerrain {
        if (subdivision != 1 || ground.subdivision != 1) return ground.withBuildings(newBuildings)
        if (oldBuildings == newBuildings) return this
        var updated: BooleanArray? = null
        var changed = IntArray(16)
        var changedCount = 0
        fun flipCell(idx: Int, nextBlocked: Boolean) {
            val arr = updated ?: cells.copyOf().also { updated = it }
            arr[idx] = nextBlocked
            if (changedCount == changed.size) changed = changed.copyOf(changed.size shl 1)
            changed[changedCount++] = idx
        }
        for (cell in newBuildings) {
            if (cell in oldBuildings) continue
            val (c, r) = cell
            require(c in 0 until widthTiles && r in 0 until heightTiles)
            val idx = r * widthTiles + c
            if (!cells[idx]) flipCell(idx, true)
        }
        for (cell in oldBuildings) {
            if (cell in newBuildings) continue
            val (c, r) = cell
            if (c !in 0 until widthTiles || r !in 0 until heightTiles) continue
            val idx = r * widthTiles + c
            val baseBlocked = ground.isBlocked(c, r)
            if (cells[idx] != baseBlocked) flipCell(idx, baseBlocked)
        }
        val nextFog = ground.fogState?.let { baseFog ->
            FogKnowledgeState(baseFog.snapshot, baseFog.movementType, newBuildings)
        }
        val nextCells = updated ?: run {
            fogState = nextFog
            return this
        }
        val exactChanged = changed.copyOf(changedCount)
        val updatedClearance = lazyClearance?.withChangedCells(nextCells, exactChanged)
        val next = PlanningTerrain(
            widthTiles, heightTiles, tileWidth, tileHeight, nextCells, Unit,
            updatedClearance, prebuiltGateThroatMask = null,
            lastDeltaFromId = terrainId, lastDeltaCells = exactChanged,
            initialFogState = nextFog,
        )
        val priorGate = lazyGateThroatMask
        if (priorGate != null) {
            val nextGate = NavigationTopologyMasks.updateGateThroatMaskIncremental(next, priorGate, exactChanged)
            next.lazyGateThroatMask = nextGate
            val priorWide = synchronized(clearanceLock) { lazyWideYieldByRings?.entries?.toList() }
            if (!priorWide.isNullOrEmpty()) {
                val nextWide = HashMap<Int, BooleanArray>(priorWide.size)
                for ((wr, mask) in priorWide) {
                    nextWide[wr] = NavigationTopologyMasks.updateWideYieldMaskIncremental(next, mask, wr, nextGate, exactChanged)
                }
                next.lazyWideYieldByRings = nextWide
            }
        }
        return next
    }

    /** Compose authorized dynamic cells into a self-contained value, without retaining a truth query. */
    internal fun withBuildings(buildings: Set<Pair<Int, Int>>): PlanningTerrain {
        if (buildings.isEmpty()) return this
        val combined = cellCopy()
        val changed = IntArray(buildings.size)
        var changedCount = 0
        for ((column, row) in buildings) {
            require(column in 0 until widthTiles && row in 0 until heightTiles)
            val idx = row * widthTiles + column
            if (!combined[idx]) {
                combined[idx] = true
                changed[changedCount++] = idx
            }
        }
        val nextFog = if (subdivision == 1) fogState?.withFixedKnown(buildings) else null
        if (changedCount == 0) {
            if (nextFog != null) fogState = nextFog
            return this
        }
        val exactChanged = changed.copyOf(changedCount)
        val updatedClearance = if (subdivision == 1) {
            lazyClearance?.withChangedCells(combined, exactChanged)
        } else null
        val next = PlanningTerrain(
            widthTiles, heightTiles, tileWidth, tileHeight, combined, Unit,
            updatedClearance, prebuiltGateThroatMask = null,
            lastDeltaFromId = terrainId, lastDeltaCells = exactChanged,
            initialFogState = nextFog,
        )
        val priorGate = lazyGateThroatMask
        if (subdivision == 1 && priorGate != null) {
            val nextGate = NavigationTopologyMasks.updateGateThroatMaskIncremental(next, priorGate, exactChanged)
            next.lazyGateThroatMask = nextGate
            val priorWide = synchronized(clearanceLock) { lazyWideYieldByRings?.entries?.toList() }
            if (!priorWide.isNullOrEmpty()) {
                val nextWide = HashMap<Int, BooleanArray>(priorWide.size)
                for ((wr, mask) in priorWide) {
                    nextWide[wr] = NavigationTopologyMasks.updateWideYieldMaskIncremental(next, mask, wr, nextGate, exactChanged)
                }
                next.lazyWideYieldByRings = nextWide
            }
        }
        return next
    }

    /**
     * Cached view of `this.withBuildings(ownerBuildings - overlappedCells)` attached to this base
     * ground terrain, preventing repeated 122,500-cell clones when units overlap a factory footprint.
     */
    internal fun withBuildingsCached(effectiveBuildings: Set<Pair<Int, Int>>): PlanningTerrain {
        if (effectiveBuildings.isEmpty()) return this
        synchronized(clearanceLock) {
            val cache = lazyBuildingExclusions ?: object : LinkedHashMap<Set<Pair<Int, Int>>, PlanningTerrain>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Set<Pair<Int, Int>>, PlanningTerrain>?): Boolean = size > 32
            }.also { lazyBuildingExclusions = it }
            cache[effectiveBuildings]?.let { return it }
            val keyCopy = HashSet(effectiveBuildings)
            val built = withBuildings(keyCopy)
            cache[keyCopy] = built
            return built
        }
    }

    internal fun withUpdatedKnowledge(
        previous: KnowledgeSnapshot,
        current: KnowledgeSnapshot,
        movementType: MovementType,
        tileSets: List<TileSetDefinition>,
        fixedBlocked: Set<Pair<Int, Int>>? = null,
    ): PlanningTerrain {
        if (current.terrainRevision == previous.terrainRevision) return this
        var updated: BooleanArray? = null
        var changed = IntArray(16)
        var changedCount = 0
        current.forEachTerrainChangeFrom(previous) { index, knowledge ->
            val col = index % widthTiles
            val row = index / widthTiles
            val blocked = knowledge.movementBlocked(movementType, tileSets) ||
                (fixedBlocked != null && (col to row) in fixedBlocked)
            if (blocked != isBlocked(col, row)) {
                val output = updated ?: cellCopy().also { updated = it }
                output[index] = blocked
                if (changedCount == changed.size) changed = changed.copyOf(changed.size shl 1)
                changed[changedCount++] = index
            }
        }
        val nextFog = if (subdivision == 1) {
            FogKnowledgeState(current, movementType, fixedBlocked ?: emptySet())
        } else null
        val nextCells = updated ?: run {
            if (nextFog != null) fogState = nextFog
            return this
        }
        val exactChanged = changed.copyOf(changedCount)
        val updatedClearance = if (subdivision == 1) {
            lazyClearance?.withChangedCells(nextCells, exactChanged)
        } else null
        val next = PlanningTerrain(
            widthTiles, heightTiles, tileWidth, tileHeight, nextCells, Unit,
            updatedClearance, prebuiltGateThroatMask = null,
            lastDeltaFromId = terrainId, lastDeltaCells = exactChanged,
            initialFogState = nextFog,
        )
        val priorGate = lazyGateThroatMask
        if (subdivision == 1 && priorGate != null) {
            val nextGate = NavigationTopologyMasks.updateGateThroatMaskIncremental(next, priorGate, exactChanged)
            next.lazyGateThroatMask = nextGate
            val priorWide = synchronized(clearanceLock) { lazyWideYieldByRings?.entries?.toList() }
            if (!priorWide.isNullOrEmpty()) {
                val nextWide = HashMap<Int, BooleanArray>(priorWide.size)
                for ((wr, mask) in priorWide) {
                    nextWide[wr] = NavigationTopologyMasks.updateWideYieldMaskIncremental(next, mask, wr, nextGate, exactChanged)
                }
                next.lazyWideYieldByRings = nextWide
            }
        }
        return next
    }

    companion object {
        private val nextTerrainId = java.util.concurrent.atomic.AtomicLong(1L)
        internal var gateMaskComputeCount: Long = 0L
        private fun validateShape(width: Int, height: Int, tileWidth: Int, tileHeight: Int) {
            if(width<=0 || height<=0 || width.toLong()*height>Int.MAX_VALUE) throw PlanningException("invalid-dimensions", "Positive dimensions with product within Int are required")
            if(tileWidth<=0 || tileHeight<=0) throw PlanningException("invalid-geometry", "Planning tile dimensions must be positive")
        }
        fun fromKnowledge(snapshot: KnowledgeSnapshot, tileWidth: Int, tileHeight: Int,
                          movementType: MovementType = MovementType.LAND,
                          tileSets: List<TileSetDefinition> = emptyList()): PlanningTerrain {
            validateShape(snapshot.width,snapshot.height,tileWidth,tileHeight)
            val total = snapshot.width * snapshot.height
            val blocked = BooleanArray(total) { idx ->
                snapshot.cell(idx % snapshot.width, idx / snapshot.width).movementBlocked(movementType, tileSets)
            }
            return PlanningTerrain(
                snapshot.width, snapshot.height, tileWidth, tileHeight, blocked, Unit,
                initialFogState = FogKnowledgeState(snapshot, movementType),
            )
        }

        /** Trusted no-fog host adapter. The result retains no reference to map or blocking grid. */
        fun fromNoFog(map: MapDefinition, movementType: MovementType = MovementType.LAND): PlanningTerrain {
            validateShape(map.widthTiles,map.heightTiles,map.tileWidth,map.tileHeight)
            val blocking = map.blockingFor(movementType)
            if(blocking.widthTiles!=map.widthTiles || blocking.heightTiles!=map.heightTiles) throw PlanningException("invalid-blocking", "Truth blocking dimensions do not match map dimensions")
            return PlanningTerrain(map.widthTiles,map.heightTiles,map.tileWidth,map.tileHeight,
                BooleanArray(map.widthTiles*map.heightTiles) { blocking.isBlocked(it%map.widthTiles,it/map.widthTiles) })
        }
    }
}

/** Authorized memory plus public tile semantics only; absent GIDs retain unknown-cell exploration. */
internal fun KnowledgeSnapshot.movementBlocked(column: Int, row: Int, type: MovementType,
                                               tileSets: List<TileSetDefinition>): Boolean =
    cell(column, row).movementBlocked(type, tileSets)

internal fun CellKnowledge.movementBlocked(type: MovementType, tileSets: List<TileSetDefinition>): Boolean =
    if (type == MovementType.WATER) lastKnownGroundGid?.let { tileSets.waterBlocked(it) } ?: false
    else if (type in setOf(MovementType.HOVER, MovementType.OVER_CLIFF, MovementType.OVER_CLIFF_WATER))
        lastKnownGroundGid?.let { GroundRules.blocked(tileSets, it, type) } ?: false
    else lastKnownBlocked ?: false

internal fun CellKnowledge.isUnknownForMovement(type: MovementType): Boolean =
    if (type == MovementType.WATER || type in setOf(MovementType.HOVER, MovementType.OVER_CLIFF, MovementType.OVER_CLIFF_WATER))
        lastKnownGroundGid == null
    else lastKnownBlocked == null
