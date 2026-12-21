package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.waterBlocked
import com.rustedwarfare.reforge.core.content.GroundRules
import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.core.knowledge.CellKnowledge
import com.rustedwarfare.reforge.core.sim.Position

class PlanningException(val code: String, message: String) : IllegalArgumentException(message)

internal class FogKnowledgeState(
    val snapshot: KnowledgeSnapshot,
    val movementType: MovementType,
    val fixedKnown: Set<Pair<Int, Int>> = emptySet(),
) {
    // Keep serialization order in fixedKnown. Only the immutable lookup index is sorted.
    private val fixedCells = if (fixedKnown.isEmpty()) null else LongArray(fixedKnown.size).also { cells ->
        var i = 0
        for ((x, y) in fixedKnown) cells[i++] = packedCell(x, y)
        cells.sort()
    }

    private fun packedCell(x: Int, y: Int) = (y.toLong() shl 32) or (x.toLong() and 0xffffffffL)

    fun isUnknownBaseCell(baseCol: Int, baseRow: Int): Boolean {
        if (baseCol !in 0 until snapshot.width || baseRow !in 0 until snapshot.height) return false
        if (fixedCells != null && fixedCells.binarySearch(packedCell(baseCol, baseRow)) >= 0) return false
        return snapshot.isUnknownForMovement(baseCol, baseRow, movementType)
    }

    fun withFixedKnown(extraKnown: Set<Pair<Int, Int>>): FogKnowledgeState =
        if (extraKnown.isEmpty()) this
        else FogKnowledgeState(
            snapshot = snapshot,
            movementType = movementType,
            fixedKnown = if (fixedKnown.isEmpty()) extraKnown else fixedKnown + extraKnown,
        )
}

/**
 * Lightweight bounded predecessor delta link (`ENG-P023-005` §3).
 *
 * Retains ONLY primitive `fromTerrainId` and `changedCells` (never a [PlanningTerrain] reference)
 * so superseded terrain snapshots remain immediately eligible for GC while deferred shadow-rebuild
 * flow fields can resolve multi-step accumulated deltas without falling back to `O(W * H)` full scans.
 */
internal class TerrainDeltaLink(
    val fromTerrainId: Long,
    val changedCells: IntArray,
    val previous: TerrainDeltaLink?,
    val depth: Int,
)

/** A self-contained planning value implementing [AuthorizedNavigationTerrain], retaining no truth reference. */
class PlanningTerrain internal constructor(
    override val widthTiles: Int,
    override val heightTiles: Int,
    override val tileWidth: Int,
    override val tileHeight: Int,
    internal val blockedBits: TopologyBitMask,
    internal val subdivision: Int,
    private val prebuiltClearance: TerrainClearanceField? = null,
    prebuiltGateThroatBits: TopologyBitMask? = null,
    internal val lastDeltaFromId: Long = 0L,
    internal val lastDeltaCells: IntArray? = null,
    initialFogState: FogKnowledgeState? = null,
    internal val deltaChain: TerrainDeltaLink? = null,
    internal val terrainId: Long = allocateTerrainId(),
) : AuthorizedNavigationTerrain {
    internal val isSubdivided: Boolean get() = subdivision > 1
    @Volatile
    internal var fogState: FogKnowledgeState? = initialFogState
        private set
    private val clearanceLock = Any()
    @Volatile
    private var lazyClearance: TerrainClearanceField? = prebuiltClearance
    @Volatile
    private var lazyGateThroatBits: TopologyBitMask? = prebuiltGateThroatBits
    @Volatile
    private var lazyGateThroatArray: BooleanArray? = null
    private var lazyWideYieldBitsByRings: HashMap<Int, TopologyBitMask>? = null
    private var lazyWideYieldArraysByRings: HashMap<Int, BooleanArray>? = null
    private var lazyBuildingExclusions: LinkedHashMap<Set<Pair<Int, Int>>, PlanningTerrain>? = null

    private constructor(
        width: Int,
        height: Int,
        tileWidth: Int,
        tileHeight: Int,
        blockedBits: TopologyBitMask,
        validated: Unit,
        prebuiltClearance: TerrainClearanceField? = null,
        prebuiltGateThroatBits: TopologyBitMask? = null,
        lastDeltaFromId: Long = 0L,
        lastDeltaCells: IntArray? = null,
        initialFogState: FogKnowledgeState? = null,
        deltaChain: TerrainDeltaLink? = null,
    ) : this(
        width, height, tileWidth, tileHeight, blockedBits, 1,
        prebuiltClearance, prebuiltGateThroatBits, lastDeltaFromId, lastDeltaCells, initialFogState, deltaChain,
    )

    constructor(widthTiles: Int, heightTiles: Int, tileWidth: Int, tileHeight: Int, blocked: BooleanArray) :
        this(widthTiles, heightTiles, tileWidth, tileHeight, blocked.run {
            validateShape(widthTiles, heightTiles, tileWidth, tileHeight)
            if (size.toLong() != widthTiles.toLong() * heightTiles)
                throw PlanningException("invalid-blocking", "Blocking count must match planning dimensions")
            TopologyBitMask.fromBooleanArray(this)
        }, Unit)

    @Volatile private var authorizedGrid: HullTerrainGrid? = null

    internal fun hullGrid(): HullTerrainGrid = authorizedGrid ?: synchronized(clearanceLock) {
        authorizedGrid ?: HullTerrainGrid.buildAuthorized(this).also { authorizedGrid = it }
    }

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
            val built = TerrainClearanceField.build(baseW, baseH, blockedBits)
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
        val blocked = blockedBits[(row / subdivision) * (widthTiles / subdivision) + column / subdivision]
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

    internal fun safeStrictRingsForHalfWidth(corridorHalfWidth: Double): Int =
        WideCorridorTopology.safeStrictRingsForHalfWidth(tileWidth, tileHeight, isSubdivided, corridorHalfWidth)

    internal fun usesTwoByTwoForHalfWidth(corridorHalfWidth: Double): Boolean =
        WideCorridorTopology.usesTwoByTwoForHalfWidth(tileWidth, tileHeight, isSubdivided, corridorHalfWidth)

    /**
     * O(1) squared Euclidean distance from [target] to the world-space axis-aligned bounding box
     * of the [minRings] connected component containing `(startCol, startRow)`, inflated outward
     * by [padTiles] base tiles. Returns `null` if `(startCol, startRow)` is not in a [minRings] component.
     */
    internal fun componentBoundsMinDistSq(
        startCol: Int,
        startRow: Int,
        minRings: Int,
        target: Position,
        padTiles: Int = 0,
    ): Double? {
        if (startCol !in 0 until widthTiles || startRow !in 0 until heightTiles) return null
        val field = clearanceField()
        val table = field.componentTableFor(minRings)
        val compId = table.get((startRow / subdivision) * field.width + (startCol / subdivision))
        if (compId <= 0 || compId > table.maxId) return null
        return WideCorridorTopology.boundsMinDistSq(
            table, compId, field.width, field.height, tileWidth, tileHeight, subdivision, target, padTiles,
        )
    }

    /**
     * Returns the base-grid cell bounds `(minCol, maxCol, minRow, maxRow)` of the [minRings]
     * component containing `(startCol, startRow)`, or `null` if none.
     */
    internal fun componentBoundsColsRows(
        startCol: Int,
        startRow: Int,
        minRings: Int,
        padTiles: Int = 0,
    ): IntArray? {
        if (startCol !in 0 until widthTiles || startRow !in 0 until heightTiles) return null
        val field = clearanceField()
        val table = field.componentTableFor(minRings)
        val compId = table.get((startRow / subdivision) * field.width + (startCol / subdivision))
        if (compId <= 0 || compId > table.maxId) return null
        return WideCorridorTopology.boundsColsRows(
            table, compId, field.width, field.height, widthTiles, heightTiles, subdivision, padTiles,
        )
    }

    @Volatile
    private var lazyTwoByTwoComponents: TerrainClearanceField.ComponentTable? = null

    private fun ensureTwoByTwoComponents(): TerrainClearanceField.ComponentTable {
        lazyTwoByTwoComponents?.let { return it }
        synchronized(clearanceLock) {
            lazyTwoByTwoComponents?.let { return it }
            val built = WideCorridorTopology.buildTwoByTwoComponentTable(
                widthTiles / subdivision,
                heightTiles / subdivision,
                blockedBits,
            )
            lazyTwoByTwoComponents = built
            return built
        }
    }

    /**
     * O(1) 4-connected component ID on the 2x2-passable-quad corridor graph (every unit whose
     * continuous diameter exceeds `maxTile` must traverse cells belonging to at least one 2x2 clear quad).
     */
    internal fun twoByTwoComponentId(column: Int, row: Int): Int {
        if (column !in 0 until widthTiles || row !in 0 until heightTiles) return 0
        val w = widthTiles / subdivision
        return ensureTwoByTwoComponents().get((row / subdivision) * w + (column / subdivision))
    }

    internal fun isWideCorridor2Connected(startCol: Int, startRow: Int, goalCol: Int, goalRow: Int): Boolean {
        val sc = twoByTwoComponentId(startCol, startRow)
        if (sc == 0) return false
        return sc == twoByTwoComponentId(goalCol, goalRow)
    }

    internal fun twoByTwoBoundsMinDistSq(
        startCol: Int,
        startRow: Int,
        target: Position,
        padTiles: Int = 0,
    ): Double? {
        if (startCol !in 0 until widthTiles || startRow !in 0 until heightTiles) return null
        val w = widthTiles / subdivision
        val h = heightTiles / subdivision
        val table = ensureTwoByTwoComponents()
        val compId = table.get((startRow / subdivision) * w + (startCol / subdivision))
        if (compId <= 0 || compId > table.maxId) return null
        return WideCorridorTopology.boundsMinDistSq(
            table, compId, w, h, tileWidth, tileHeight, subdivision, target, padTiles,
        )
    }

    internal fun twoByTwoBoundsColsRows(
        startCol: Int,
        startRow: Int,
        padTiles: Int = 0,
    ): IntArray? {
        if (startCol !in 0 until widthTiles || startRow !in 0 until heightTiles) return null
        val w = widthTiles / subdivision
        val h = heightTiles / subdivision
        val table = ensureTwoByTwoComponents()
        val compId = table.get((startRow / subdivision) * w + (startCol / subdivision))
        if (compId <= 0 || compId > table.maxId) return null
        return WideCorridorTopology.boundsColsRows(
            table, compId, w, h, widthTiles, heightTiles, subdivision, padTiles,
        )
    }

    internal fun gateThroatBits(): TopologyBitMask {
        check(subdivision == 1) { "Gate-throat mask belongs to base terrain resolution" }
        lazyGateThroatBits?.let { return it }
        synchronized(clearanceLock) {
            lazyGateThroatBits?.let { return it }
            gateMaskComputeCount++
            return NavigationTopologyMasks.computeGateThroatBits(this).also { lazyGateThroatBits = it }
        }
    }

    internal fun gateThroatMask(): BooleanArray {
        check(subdivision == 1) { "Gate-throat mask belongs to base terrain resolution" }
        lazyGateThroatArray?.let { return it }
        val bits = gateThroatBits()
        synchronized(clearanceLock) {
            lazyGateThroatArray?.let { return it }
            return bits.toBooleanArray().also { lazyGateThroatArray = it }
        }
    }

    internal fun wideYieldBits(wideCorridorRings: Int, enabled: Boolean): TopologyBitMask {
        if (!enabled) return TopologyBitMask.EMPTY
        check(subdivision == 1) { "Wide-yield mask belongs to base terrain resolution" }
        val throat = gateThroatBits()
        synchronized(clearanceLock) {
            val map = lazyWideYieldBitsByRings ?: HashMap<Int, TopologyBitMask>(2).also { lazyWideYieldBitsByRings = it }
            return map.getOrPut(wideCorridorRings) {
                NavigationTopologyMasks.computeWideYieldBits(this, wideCorridorRings, throat)
            }
        }
    }

    internal fun wideYieldMask(wideCorridorRings: Int, enabled: Boolean): BooleanArray {
        if (!enabled) return NavigationTopologyMasks.EMPTY_BOOLEAN_ARRAY
        val bits = wideYieldBits(wideCorridorRings, enabled = true)
        synchronized(clearanceLock) {
            val map = lazyWideYieldArraysByRings ?: HashMap<Int, BooleanArray>(2).also { lazyWideYieldArraysByRings = it }
            return map.getOrPut(wideCorridorRings) { bits.toBooleanArray() }
        }
    }

    override fun isGateThroat(column: Int, row: Int): Boolean {
        if (column !in 0 until widthTiles || row !in 0 until heightTiles) return false
        if (subdivision == 1) return gateThroatBits()[row * widthTiles + column]
        val baseW = widthTiles / subdivision
        val baseTerrain = PlanningTerrain(baseW, heightTiles / subdivision, tileWidth * subdivision, tileHeight * subdivision, blockedBits, 1, lazyClearance)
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
            blockedBits, subdivision * factor, lazyClearance, initialFogState = fogState)
    }

    internal fun anyBlocked(firstColumn: Int, lastColumn: Int, firstRow: Int, lastRow: Int,
                            predicate: (Int, Int) -> Boolean): Boolean =
        anyBlockedPrim(firstColumn, lastColumn, firstRow, lastRow) { x, y -> predicate(x, y) }

    internal fun anyBlockedPrim(firstColumn: Int, lastColumn: Int, firstRow: Int, lastRow: Int,
                                predicate: IntCellPredicate): Boolean {
        if (firstColumn > lastColumn || firstRow > lastRow) return false
        if (subdivision == 1) {
            return blockedBits.anySetInRect(widthTiles, firstColumn, lastColumn, firstRow, lastRow, predicate)
        }
        val bFirstCol = firstColumn / subdivision
        val bLastCol = lastColumn / subdivision
        val bFirstRow = firstRow / subdivision
        val bLastRow = lastRow / subdivision
        val baseW = widthTiles / subdivision
        return blockedBits.anySetInRect(baseW, bFirstCol, bLastCol, bFirstRow, bLastRow) { column, row ->
            val left = column * subdivision
            val top = row * subdivision
            for (y in maxOf(firstRow, top)..minOf(lastRow, top + subdivision - 1))
                for (x in maxOf(firstColumn, left)..minOf(lastColumn, left + subdivision - 1))
                    if (predicate.test(x, y)) return@anySetInRect true
            false
        }
    }

    override fun isBlocked(column: Int, row: Int): Boolean {
        if(column !in 0 until widthTiles || row !in 0 until heightTiles) throw PlanningException("out-of-bounds", "Planning cell is outside the terrain")
        return blockedBits[(row / subdivision) * (widthTiles / subdivision) + column / subdivision]
    }

    private fun baseOrSubdividedMaskCopy(): TopologyBitMask =
        if (subdivision == 1) blockedBits
        else TopologyBitMask.build(widthTiles * heightTiles) { isBlocked(it % widthTiles, it / widthTiles) }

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
        val editor = TopologyBitMask.CowEditor(blockedBits)
        var changed = IntArray(16)
        var changedCount = 0
        fun flipCell(idx: Int, nextBlocked: Boolean) {
            if (editor.set(idx, nextBlocked)) {
                if (changedCount == changed.size) changed = changed.copyOf(changed.size shl 1)
                changed[changedCount++] = idx
            }
        }
        for (cell in newBuildings) {
            if (cell in oldBuildings) continue
            val (c, r) = cell
            require(c in 0 until widthTiles && r in 0 until heightTiles)
            val idx = r * widthTiles + c
            if (!editor.get(idx)) flipCell(idx, true)
        }
        for (cell in oldBuildings) {
            if (cell in newBuildings) continue
            val (c, r) = cell
            if (c !in 0 until widthTiles || r !in 0 until heightTiles) continue
            val idx = r * widthTiles + c
            val baseBlocked = ground.isBlocked(c, r)
            if (editor.get(idx) != baseBlocked) flipCell(idx, baseBlocked)
        }
        val nextFog = ground.fogState?.let { baseFog ->
            FogKnowledgeState(baseFog.snapshot, baseFog.movementType, newBuildings)
        }
        if (!editor.hasChanges) {
            fogState = nextFog
            return this
        }
        val nextBits = editor.build()
        val exactChanged = changed.copyOf(changedCount)
        val updatedClearance = lazyClearance?.withChangedCells(nextBits, exactChanged)
        val nextChain = appendDeltaLink(deltaChain, terrainId, exactChanged)
        val next = PlanningTerrain(
            widthTiles, heightTiles, tileWidth, tileHeight, nextBits, Unit,
            updatedClearance, prebuiltGateThroatBits = null,
            lastDeltaFromId = terrainId, lastDeltaCells = exactChanged,
            initialFogState = nextFog,
            deltaChain = nextChain,
        )
        val priorGate = lazyGateThroatBits
        if (priorGate != null) {
            val nextGate = NavigationTopologyMasks.updateGateThroatBitsIncremental(next, priorGate, exactChanged)
            next.lazyGateThroatBits = nextGate
            val priorWide = synchronized(clearanceLock) { lazyWideYieldBitsByRings?.entries?.toList() }
            if (!priorWide.isNullOrEmpty()) {
                val nextWide = HashMap<Int, TopologyBitMask>(priorWide.size)
                for ((wr, mask) in priorWide) {
                    nextWide[wr] = NavigationTopologyMasks.updateWideYieldBitsIncremental(next, mask, wr, nextGate, exactChanged)
                }
                next.lazyWideYieldBitsByRings = nextWide
            }
        }
        return next
    }

    /** Compose authorized dynamic cells into a self-contained value, without retaining a truth query. */
    internal fun withBuildings(buildings: Set<Pair<Int, Int>>): PlanningTerrain {
        if (buildings.isEmpty()) return this
        val editor = TopologyBitMask.CowEditor(baseOrSubdividedMaskCopy())
        val changed = IntArray(buildings.size)
        var changedCount = 0
        for ((column, row) in buildings) {
            require(column in 0 until widthTiles && row in 0 until heightTiles)
            val idx = row * widthTiles + column
            if (editor.set(idx, true)) {
                changed[changedCount++] = idx
            }
        }
        val nextFog = if (subdivision == 1) fogState?.withFixedKnown(buildings) else null
        if (changedCount == 0) {
            if (nextFog != null) fogState = nextFog
            return this
        }
        val combined = editor.build()
        val exactChanged = changed.copyOf(changedCount)
        val updatedClearance = if (subdivision == 1) {
            lazyClearance?.withChangedCells(combined, exactChanged)
        } else null
        val nextChain = if (subdivision == 1) appendDeltaLink(deltaChain, terrainId, exactChanged) else null
        val next = PlanningTerrain(
            widthTiles, heightTiles, tileWidth, tileHeight, combined, Unit,
            updatedClearance, prebuiltGateThroatBits = null,
            lastDeltaFromId = terrainId, lastDeltaCells = exactChanged,
            initialFogState = nextFog,
            deltaChain = nextChain,
        )
        val priorGate = lazyGateThroatBits
        if (subdivision == 1 && priorGate != null) {
            val nextGate = NavigationTopologyMasks.updateGateThroatBitsIncremental(next, priorGate, exactChanged)
            next.lazyGateThroatBits = nextGate
            val priorWide = synchronized(clearanceLock) { lazyWideYieldBitsByRings?.entries?.toList() }
            if (!priorWide.isNullOrEmpty()) {
                val nextWide = HashMap<Int, TopologyBitMask>(priorWide.size)
                for ((wr, mask) in priorWide) {
                    nextWide[wr] = NavigationTopologyMasks.updateWideYieldBitsIncremental(next, mask, wr, nextGate, exactChanged)
                }
                next.lazyWideYieldBitsByRings = nextWide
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
            val cache = exclusions()
            cache[effectiveBuildings]?.let { return it }
            val keyCopy = HashSet(effectiveBuildings)
            val built = withBuildings(keyCopy)
            cache[keyCopy] = built
            return built
        }
    }

    private fun exclusions() = lazyBuildingExclusions ?:
        object : LinkedHashMap<Set<Pair<Int, Int>>, PlanningTerrain>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Set<Pair<Int, Int>>, PlanningTerrain>?): Boolean = size > 32
        }.also { lazyBuildingExclusions = it }

    internal fun exclusionViews() = synchronized(clearanceLock) {
        lazyBuildingExclusions?.entries?.map { it.key to it.value }.orEmpty()
    }

    internal fun bindExclusion(cells: Set<Pair<Int, Int>>, view: PlanningTerrain) {
        require(cells.isNotEmpty() && view.widthTiles == widthTiles && view.heightTiles == heightTiles)
        synchronized(clearanceLock) { require(exclusions().put(cells, view) == null) }
    }

    internal fun withUpdatedKnowledge(
        previous: KnowledgeSnapshot,
        current: KnowledgeSnapshot,
        movementType: MovementType,
        tileSets: List<TileSetDefinition>,
        fixedBlocked: Set<Pair<Int, Int>>? = null,
    ): PlanningTerrain {
        if (current.terrainRevision == previous.terrainRevision) return this
        var editor: TopologyBitMask.CowEditor? = null
        var changed = IntArray(16)
        var changedCount = 0
        current.forEachTerrainChangeFrom(previous) { index, knowledge ->
            val col = index % widthTiles
            val row = index / widthTiles
            val layerMask = current.layerBlockMaskAt(index)
            val blocked = (if (com.rustedwarfare.reforge.core.knowledge.TerrainLayerBlockMask.hasMask(layerMask)) {
                com.rustedwarfare.reforge.core.knowledge.TerrainLayerBlockMask.isBlocked(layerMask, movementType)
            } else {
                knowledge.movementBlocked(movementType, tileSets)
            }) || (fixedBlocked != null && (col to row) in fixedBlocked)
            val curBlocked = editor?.get(index) ?: isBlocked(col, row)
            if (blocked != curBlocked) {
                val ed = editor ?: TopologyBitMask.CowEditor(baseOrSubdividedMaskCopy()).also { editor = it }
                if (ed.set(index, blocked)) {
                    if (changedCount == changed.size) changed = changed.copyOf(changed.size shl 1)
                    changed[changedCount++] = index
                }
            }
        }
        val nextFog = if (subdivision == 1) {
            FogKnowledgeState(current, movementType, fixedBlocked ?: emptySet())
        } else null
        val activeEditor = editor
        if (activeEditor == null || !activeEditor.hasChanges) {
            if (nextFog != null) fogState = nextFog
            return this
        }
        val nextBits = activeEditor.build()
        val exactChanged = changed.copyOf(changedCount)
        val updatedClearance = if (subdivision == 1) {
            lazyClearance?.withChangedCells(nextBits, exactChanged)
        } else null
        val nextChain = if (subdivision == 1) appendDeltaLink(deltaChain, terrainId, exactChanged) else null
        val next = PlanningTerrain(
            widthTiles, heightTiles, tileWidth, tileHeight, nextBits, Unit,
            updatedClearance, prebuiltGateThroatBits = null,
            lastDeltaFromId = terrainId, lastDeltaCells = exactChanged,
            initialFogState = nextFog,
            deltaChain = nextChain,
        )
        val priorGate = lazyGateThroatBits
        if (subdivision == 1 && priorGate != null) {
            val nextGate = NavigationTopologyMasks.updateGateThroatBitsIncremental(next, priorGate, exactChanged)
            next.lazyGateThroatBits = nextGate
            val priorWide = synchronized(clearanceLock) { lazyWideYieldBitsByRings?.entries?.toList() }
            if (!priorWide.isNullOrEmpty()) {
                val nextWide = HashMap<Int, TopologyBitMask>(priorWide.size)
                for ((wr, mask) in priorWide) {
                    nextWide[wr] = NavigationTopologyMasks.updateWideYieldBitsIncremental(next, mask, wr, nextGate, exactChanged)
                }
                next.lazyWideYieldBitsByRings = nextWide
            }
        }
        return next
    }

    /**
     * Resolves exact deduplicated changed cell indices between [ancestorTerrainId] and `this`:
     * - O(1) zero-allocation return on direct single-step transition (`lastDeltaFromId == ancestorTerrainId`);
     * - Multi-step walk up [deltaChain] (up to [MAX_DELTA_CHAIN_DEPTH] transitions) when a flow field
     *   was deferred across steps by `maxShadowRebuildsPerStep = 1` or simultaneous knowledge+building step;
     * - Returns `null` when [ancestorTerrainId] lies beyond the bounded history or accumulated delta is huge.
     */
    internal fun deltaCellsSince(ancestorTerrainId: Long): IntArray? {
        if (ancestorTerrainId <= 0L) return null
        if (ancestorTerrainId == terrainId) return EMPTY_INT_ARRAY
        if (lastDeltaFromId == ancestorTerrainId) return lastDeltaCells
        var cur = deltaChain ?: return null
        var totalRaw = 0
        var steps = 0
        var matched = false
        while (steps < MAX_DELTA_CHAIN_DEPTH) {
            totalRaw += cur.changedCells.size
            steps++
            if (totalRaw > MAX_ACCUMULATED_DELTA_CELLS) return null
            if (cur.fromTerrainId == ancestorTerrainId) {
                matched = true
                break
            }
            cur = cur.previous ?: break
        }
        if (!matched) return null
        if (totalRaw == 0) return EMPTY_INT_ARRAY
        val combined = IntArray(totalRaw)
        var writePos = 0
        var walk = deltaChain
        repeat(steps) {
            val link = checkNotNull(walk)
            System.arraycopy(link.changedCells, 0, combined, writePos, link.changedCells.size)
            writePos += link.changedCells.size
            walk = link.previous
        }
        java.util.Arrays.sort(combined)
        var unique = 1
        for (i in 1 until combined.size) {
            if (combined[i] != combined[unique - 1]) {
                combined[unique++] = combined[i]
            }
        }
        return if (unique == combined.size) combined else combined.copyOf(unique)
    }

    companion object {
        private val nextTerrainId = java.util.concurrent.atomic.AtomicLong(1L)
        internal fun allocateTerrainId(): Long = nextTerrainId.incrementAndGet()
        private val EMPTY_INT_ARRAY = IntArray(0)
        internal const val MAX_DELTA_CHAIN_DEPTH: Int = 32
        private const val MAX_ACCUMULATED_DELTA_CELLS: Int = 4096
        internal var gateMaskComputeCount: Long = 0L

        private fun appendDeltaLink(
            prior: TerrainDeltaLink?,
            fromId: Long,
            changed: IntArray,
        ): TerrainDeltaLink {
            val pruned = if (prior != null && prior.depth >= MAX_DELTA_CHAIN_DEPTH) {
                truncateChain(prior, MAX_DELTA_CHAIN_DEPTH - 1)
            } else {
                prior
            }
            val nextDepth = (pruned?.depth ?: 0) + 1
            return TerrainDeltaLink(fromId, changed, pruned, nextDepth)
        }

        private fun truncateChain(head: TerrainDeltaLink, keepLinks: Int): TerrainDeltaLink? {
            if (keepLinks <= 0) return null
            val links = arrayOfNulls<TerrainDeltaLink>(keepLinks)
            var cur: TerrainDeltaLink? = head
            var count = 0
            while (cur != null && count < keepLinks) {
                links[count++] = cur
                cur = cur.previous
            }
            var rebuilt: TerrainDeltaLink? = null
            for (i in count - 1 downTo 0) {
                val item = checkNotNull(links[i])
                rebuilt = TerrainDeltaLink(
                    fromTerrainId = item.fromTerrainId,
                    changedCells = item.changedCells,
                    previous = rebuilt,
                    depth = (rebuilt?.depth ?: 0) + 1,
                )
            }
            return rebuilt
        }

        private fun validateShape(width: Int, height: Int, tileWidth: Int, tileHeight: Int) {
            if(width<=0 || height<=0 || width.toLong()*height>Int.MAX_VALUE) throw PlanningException("invalid-dimensions", "Positive dimensions with product within Int are required")
            if(tileWidth<=0 || tileHeight<=0) throw PlanningException("invalid-geometry", "Planning tile dimensions must be positive")
        }
        fun fromKnowledge(snapshot: KnowledgeSnapshot, tileWidth: Int, tileHeight: Int,
                          movementType: MovementType = MovementType.LAND,
                          tileSets: List<TileSetDefinition> = emptyList()): PlanningTerrain {
            validateShape(snapshot.width,snapshot.height,tileWidth,tileHeight)
            val w = snapshot.width
            val total = w * snapshot.height
            val blockedBits = TopologyBitMask.build(total) { idx ->
                snapshot.movementBlockedAt(idx, movementType, tileSets)
            }
            return PlanningTerrain(
                w, snapshot.height, tileWidth, tileHeight, blockedBits, Unit,
                initialFogState = FogKnowledgeState(snapshot, movementType),
            )
        }

        /** Trusted no-fog host adapter. The result retains no reference to map or blocking grid. */
        fun fromNoFog(map: MapDefinition, movementType: MovementType = MovementType.LAND): PlanningTerrain {
            validateShape(map.widthTiles,map.heightTiles,map.tileWidth,map.tileHeight)
            val blocking = map.blockingFor(movementType)
            if(blocking.widthTiles!=map.widthTiles || blocking.heightTiles!=map.heightTiles) throw PlanningException("invalid-blocking", "Truth blocking dimensions do not match map dimensions")
            val w = map.widthTiles
            val blockedBits = TopologyBitMask.build(w * map.heightTiles) { idx ->
                blocking.isBlocked(idx % w, idx / w)
            }
            return PlanningTerrain(w, map.heightTiles, map.tileWidth, map.tileHeight, blockedBits, Unit)
        }
    }
}

private fun MovementType.usesGroundRulesInKnowledge(): Boolean =
    this == MovementType.HOVER || this == MovementType.OVER_CLIFF || this == MovementType.OVER_CLIFF_WATER

/** Authorized memory plus public tile semantics only; absent GIDs retain unknown-cell exploration. */
internal fun KnowledgeSnapshot.movementBlocked(column: Int, row: Int, type: MovementType,
                                               tileSets: List<TileSetDefinition>): Boolean {
    val mask = layerBlockMask(column, row)
    if (com.rustedwarfare.reforge.core.knowledge.TerrainLayerBlockMask.hasMask(mask)) {
        return com.rustedwarfare.reforge.core.knowledge.TerrainLayerBlockMask.isBlocked(mask, type)
    }
    return cell(column, row).movementBlocked(type, tileSets)
}

internal fun KnowledgeSnapshot.movementBlockedAt(index: Int, type: MovementType,
                                                 tileSets: List<TileSetDefinition>): Boolean {
    val mask = layerBlockMaskAt(index)
    if (com.rustedwarfare.reforge.core.knowledge.TerrainLayerBlockMask.hasMask(mask)) {
        return com.rustedwarfare.reforge.core.knowledge.TerrainLayerBlockMask.isBlocked(mask, type)
    }
    return cellAt(index).movementBlocked(type, tileSets)
}

internal fun KnowledgeSnapshot.isUnknownForMovement(column: Int, row: Int, type: MovementType): Boolean =
    if (com.rustedwarfare.reforge.core.knowledge.TerrainLayerBlockMask.hasMask(layerBlockMask(column, row))) false
    else cell(column, row).isUnknownForMovement(type)

internal fun CellKnowledge.movementBlocked(type: MovementType, tileSets: List<TileSetDefinition>): Boolean =
    if (type == MovementType.WATER) lastKnownGroundGid?.let { tileSets.waterBlocked(it) } ?: false
    else if (type.usesGroundRulesInKnowledge())
        lastKnownGroundGid?.let { GroundRules.blocked(tileSets, it, type) } ?: false
    else lastKnownBlocked ?: false

internal fun CellKnowledge.isUnknownForMovement(type: MovementType): Boolean =
    if (type == MovementType.WATER || type.usesGroundRulesInKnowledge())
        lastKnownGroundGid == null
    else lastKnownBlocked == null
