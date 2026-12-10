package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.tactics.approach

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt


/**
 * Eikonal shared flow-field manager & adapter (ENG-P016-009D recast).
 *
 * Key invariants:
 * 1. Pure positive Eikonal slowness `f(c, r) >= 10.0f` with NO static pinhole penalty (abolishes
 *    `PINHOLE_BASE_SURCHARGE` and `congPen * 3`).
 * 2. Orthogonal 2-neighbor Eikonal quadratic update + wall-safe upwind gradient + `2x2` bilinear
 *    sampling over passable cells only, with 1-tile narrow-gate centerline axis alignment.
 * 3. P1 shadow double-buffer pure monotonic rebuilds using cut-cost invariance (`liveCost < cCut`
 *    copied intact; `>= cCut` rebuilt strictly monotonically in shadow; atomic swap on finish) ->
 *    zero backfeed loops and zero mid-build gradient tearing.
 * 4. Obstructed low-speed gate-queue congestion feedback: counts ONLY vehicles in or approaching a
 *    constricted gate throat whose forward speed along the flow is below free-flow threshold
 *    (`0.55 * moveSpeed`), attributing each queue segment once to its gate throat.
 * 5. Hull-clearance & no-toll-skipping shortcut verification so units cannot bypass congested or
 *    yield-surcharged wide gates via straight line-of-sight chords.
 * 6. Rollback-safe via both 0-arg deep [fork] and steady-state O(1) copy-on-write [fork(PathSearchRollback)].
 */
internal class ChunkedFlowFieldAdapter private constructor(
    internal val fields: LinkedHashMap<FieldKey, ChunkedField>,
    internal var lastCongestionStep: Long,
    internal val undo: PathSearchRollback?,
    internal val backedUpKeys: HashSet<FieldKey>?,
    internal var congestionStepBackedUp: Boolean = false,
    internal val floatBufferPool: ArrayDeque<FloatArray> = ArrayDeque(12),
) : NavigationGuidance {

    constructor(
        fields: LinkedHashMap<FieldKey, ChunkedField> = linkedMapOf(),
        lastCongestionStep: Long = -1L,
    ) : this(fields, lastCongestionStep, undo = null, backedUpKeys = null)

    internal var fullTerrainScanCountForTest: Long = 0L
        internal set

    @Volatile
    internal var flowCostModulator: FlowCostModulator? = null

    internal data class FieldKey(
        val ownerId: String,
        val movementType: MovementType,
        val clearanceBand: Int,
        val goalCol: Int,
        val goalRow: Int,
        val smallYieldsWideCorridor: Boolean,
        val sourceComponentId: Int = 0,
    )


    /** Standalone deep-copy fork (for unit tests and isolated snapshots). */
    fun fork(): ChunkedFlowFieldAdapter {
        val next = LinkedHashMap<FieldKey, ChunkedField>(fields.size)
        for ((k, v) in fields) next[k] = v.copyForRollback()
        return ChunkedFlowFieldAdapter(next, lastCongestionStep, undo = null, backedUpKeys = null).also {
            it.flowCostModulator = this.flowCostModulator
        }
    }

    /** Zero-allocation copy-on-write rollback fork for 60Hz [StepState.fork]. */
    fun fork(rollback: PathSearchRollback): ChunkedFlowFieldAdapter =
        ChunkedFlowFieldAdapter(fields, lastCongestionStep, undo = rollback, backedUpKeys = HashSet(4), floatBufferPool = floatBufferPool).also {
            it.flowCostModulator = this.flowCostModulator
        }

    internal fun acquireFloatBuffer(size: Int): FloatArray {
        val iter = floatBufferPool.iterator()
        while (iter.hasNext()) {
            val buf = iter.next()
            if (buf.size == size) {
                iter.remove()
                return buf
            }
        }
        return FloatArray(size)
    }

    internal fun recycleFloatBuffer(buf: FloatArray) {
        if (buf.isEmpty() || floatBufferPool.size >= 24) return
        for (existing in floatBufferPool) {
            if (existing === buf) return
        }
        floatBufferPool.addLast(buf)
    }

    internal fun recordFieldMutation(key: FieldKey) {
        val rb = undo ?: return
        val seen = backedUpKeys ?: return
        if (!seen.add(key)) return
        val prior = fields[key]?.copyForRollback()
        rb.record {
            if (prior == null) fields.remove(key) else fields[key] = prior
        }
    }

    internal fun recordCongestionStepMutation() {
        val rb = undo ?: return
        if (congestionStepBackedUp) return
        congestionStepBackedUp = true
        val prev = lastCongestionStep
        rb.record { lastCongestionStep = prev }
    }

    fun activeFieldCount(): Int = fields.size
    fun activeSubscriberFieldCount(): Int = fields.values.count { it.activeSubscribers > 0 }
    fun statsFor(key: FieldKey): ChunkedField? = fields[key]
    internal fun cachedFieldsForTest(): Collection<ChunkedField> = fields.values

    /**
     * Checks via [AuthorizedNavigationTerrain] clearance components whether all [positions] and
     * [goalWorld] share a single connected navigable domain at the strictest clearance band for
     * [strictestRadius] (ENG-P017-010). Returns false if any member is disconnected at that band,
     * triggering automatic per-clearance fallback splitting with zero deadlock.
     */
    fun hasSharedCorridorConnection(
        terrain: PlanningTerrain,
        strictestRadius: Double,
        goalWorld: Position,
        positions: List<Position>,
    ): Boolean {
        if (positions.size < 2) return false
        val band = clearanceBandFor(terrain, strictestRadius)
        val cf = terrain.clearanceField()
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        val gCol = floor(goalWorld.x / terrain.tileWidth).toInt().coerceIn(0, w - 1)
        val gRow = floor(goalWorld.y / terrain.tileHeight).toInt().coerceIn(0, h - 1)
        val goalComp = findUnitComponent(cf, w, h, gCol, gRow, band)
        if (goalComp == 0) return false
        for (pos in positions) {
            val uCol = floor(pos.x / terrain.tileWidth).toInt().coerceIn(0, w - 1)
            val uRow = floor(pos.y / terrain.tileHeight).toInt().coerceIn(0, h - 1)
            val uComp = findUnitComponent(cf, w, h, uCol, uRow, band)
            if (uComp != goalComp) return false
        }
        return true
    }

    fun resolveSourceComponent(
        terrain: PlanningTerrain,
        unitRadius: Double,
        goalCol: Int,
        goalRow: Int,
        unitCol: Int,
        unitRow: Int,
    ): Int {
        val band = clearanceBandFor(terrain, unitRadius)
        val cf = terrain.clearanceField()
        val goalComp = if (cf.clearanceRings(goalCol, goalRow) >= band) cf.componentId(goalCol, goalRow, band) else 0
        val unitComp = findUnitComponent(cf, terrain.widthTiles, terrain.heightTiles, unitCol, unitRow, band)
        if (goalComp != 0 && (unitComp == 0 || unitComp == goalComp)) return 0
        return unitComp
    }

    private fun findUnitComponent(
        cf: TerrainClearanceField,
        w: Int,
        h: Int,
        col: Int,
        row: Int,
        band: Int,
    ): Int {
        if (col in 0 until w && row in 0 until h && cf.clearanceRings(col, row) >= band) {
            val c = cf.componentId(col, row, band)
            if (c != 0) return c
        }
        for (ring in 1..2) {
            for (dy in -ring..ring) {
                val nr = row + dy
                if (nr !in 0 until h) continue
                for (dx in -ring..ring) {
                    if (abs(dx) != ring && abs(dy) != ring) continue
                    val nc = col + dx
                    if (nc !in 0 until w) continue
                    if (cf.clearanceRings(nc, nr) >= band) {
                        val c = cf.componentId(nc, nr, band)
                        if (c != 0) return c
                    }
                }
            }
        }
        return 0
    }

    /**
     * Returns true when [uCol]/[uRow] has no orthogonally adjacent tile meeting the unit's clearance
     * band (e.g. trapped in a 1x1 walled enclosure), so the caller delegates to [MovePlanning] for
     * canonical `immobile-unit` rejection instead of building a degenerate 1-cell fallback flow field.
     */
    fun isSingleCellImmobilePocket(
        terrain: PlanningTerrain,
        unitRadius: Double,
        uCol: Int,
        uRow: Int,
    ): Boolean {
        val band = clearanceBandFor(terrain, unitRadius)
        val cf = terrain.clearanceField()
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        for (d in 0 until 4) {
            val nc = uCol + ORTHO_DX[d]
            val nr = uRow + ORTHO_DY[d]
            if (nc in 0 until w && nr in 0 until h && cf.clearanceRings(nc, nr) >= band) {
                return false
            }
        }
        return true
    }

    fun consumeInitialDiagnostic(field: ChunkedField): Boolean {
        if (field.initialDiagnosticEmitted) return false
        if (undo != null && backedUpKeys?.contains(field.key) != true) {
            val fKey = field.key
            undo.record { fields[fKey]?.initialDiagnosticEmitted = false }
        }
        field.initialDiagnosticEmitted = true
        return true
    }

    fun drainTerrainRebuildDiagnostics(): List<Pair<String, Position>> {
        var result: MutableList<Pair<String, Position>>? = null
        for (field in fields.values) {
            if (field.terrainRebuildCount > field.reportedTerrainRebuilds) {
                if (undo != null && backedUpKeys?.contains(field.key) != true) {
                    val fKey = field.key
                    val prevReported = field.reportedTerrainRebuilds
                    undo.record { fields[fKey]?.reportedTerrainRebuilds = prevReported }
                }
                val delta = field.terrainRebuildCount - field.reportedTerrainRebuilds
                field.reportedTerrainRebuilds = field.terrainRebuildCount
                val list = result ?: mutableListOf<Pair<String, Position>>().also { result = it }
                repeat(delta) {
                    list += field.key.ownerId to field.effectiveGoalWorld
                }
            }
        }
        return result ?: emptyList()
    }

    fun ensureFieldForGroup(
        ownerId: String,
        movementType: MovementType,
        unitRadius: Double,
        maxGroupRadius: Double,
        terrain: PlanningTerrain,
        goalWorld: Position,
        stepIndex: Long,
        sourceComponentId: Int = 0,
    ): ChunkedField {
        val band = clearanceBandFor(terrain, unitRadius)
        val smallYieldsWide = maxGroupRadius > unitRadius * 1.45 && band == 1
        val goalCol = floor(goalWorld.x / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1)
        val goalRow = floor(goalWorld.y / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1)
        val key = FieldKey(ownerId, movementType, band, goalCol, goalRow, smallYieldsWide, sourceComponentId)

        val existing = fields[key]
        if (existing != null) {
            if (existing.terrain !== terrain) {
                markChangedTerrainDirty(existing, terrain)
            }
            if (existing.lastAccessStep != stepIndex) {
                val fKey = existing.key
                val prevAccess = existing.lastAccessStep
                undo?.record { fields[fKey]?.lastAccessStep = prevAccess }
                existing.lastAccessStep = stepIndex
            }
            return existing
        }

        // Rapid re-click: cancel incomplete old builds near the same target; reuse far trunk chunks if nearby & clear.
        var reusableOld: ChunkedField? = null
        val staleKeys = mutableListOf<FieldKey>()
        for ((oldKey, oldField) in fields) {
            if (oldKey.ownerId == ownerId &&
                oldKey.movementType == movementType &&
                oldKey.clearanceBand == band &&
                oldKey.smallYieldsWideCorridor == smallYieldsWide &&
                oldKey.sourceComponentId == sourceComponentId
            ) {
                val distTiles = hypot((oldKey.goalCol - goalCol).toDouble(), (oldKey.goalRow - goalRow).toDouble())
                // Only cancel an incomplete old field on rapid re-click near the same target; do NOT cancel
                // an independent split squad's flow field heading to a distant goal on the opposite side of the map!
                if (!oldField.completed && distTiles > 0.0 && distTiles <= TRUNK_REUSE_RADIUS_TILES) staleKeys += oldKey
                if (reusableOld == null && distTiles > 0.0 && distTiles <= TRUNK_REUSE_RADIUS_TILES &&
                    oldField.terrain === terrain && oldField.liveValid && !oldField.goalWasNearestFallback &&
                    !oldField.anyCongestionActive && !oldField.anyModulatorTollActive && !smallYieldsWide &&
                    PlanningSegmentClearance.allows(terrain, oldField.goalWorld, goalWorld, 1.0)
                ) {
                    reusableOld = oldField
                }
            }
        }
        fun removeAndRecycle(targetKey: FieldKey) {
            val removed = fields.remove(targetKey) ?: return
            val rb = undo
            if (rb != null) {
                if (backedUpKeys?.contains(targetKey) != true) {
                    rb.record { fields[targetKey] = removed }
                }
                rb.onCommit {
                    if (fields[targetKey] !== removed) {
                        recycleFloatBuffer(removed.cost)
                        recycleFloatBuffer(removed.dirX)
                        recycleFloatBuffer(removed.dirY)
                        recycleFloatBuffer(removed.shadowCost)
                        recycleFloatBuffer(removed.shadowDirX)
                        recycleFloatBuffer(removed.shadowDirY)
                    }
                }
            } else {
                recycleFloatBuffer(removed.cost)
                recycleFloatBuffer(removed.dirX)
                recycleFloatBuffer(removed.dirY)
                recycleFloatBuffer(removed.shadowCost)
                recycleFloatBuffer(removed.shadowDirX)
                recycleFloatBuffer(removed.shadowDirY)
            }
        }
        for (k in staleKeys) {
            removeAndRecycle(k)
        }

        // Elastic flow-field cache pool (ENG-P026-004 / ADR-022):
        // Raise steady-state baseline capacity to MAX_CACHED_FIELDS (32) and elastically grow up to
        // HARD_MAX_CACHED_FIELDS (64) when all cached fields have active subscribers, eliminating LRU
        // thrashing & A* fallback storms in 6-10 seat multi-domain matches while staying bounded.
        while (fields.size >= MAX_CACHED_FIELDS) {
            val inactiveLru = fields.entries.filter { it.value.activeSubscribers == 0 && it.value.completed }.minByOrNull { it.value.lastAccessStep }?.key
                ?: fields.entries.filter { it.value.activeSubscribers == 0 }.minByOrNull { it.value.lastAccessStep }?.key
            if (inactiveLru != null) {
                removeAndRecycle(inactiveLru)
                continue
            }
            if (fields.size < HARD_MAX_CACHED_FIELDS) {
                break
            }
            val activeLru = fields.entries.filter { it.value.completed }.minByOrNull { it.value.lastAccessStep }?.key
                ?: fields.entries.minByOrNull { it.value.lastAccessStep }?.key
                ?: break
            removeAndRecycle(activeLru)
        }

        val chunksX = (terrain.widthTiles + CHUNK_SIZE - 1) / CHUNK_SIZE
        val chunksY = (terrain.heightTiles + CHUNK_SIZE - 1) / CHUNK_SIZE
        val bigBand = clearanceBandFor(terrain, maxGroupRadius)
        val field = ChunkedField.create(
            key = key,
            width = terrain.widthTiles,
            height = terrain.heightTiles,
            tileWidth = terrain.tileWidth,
            tileHeight = terrain.tileHeight,
            chunksX = chunksX,
            chunksY = chunksY,
            requiredRings = band,
            wideCorridorRings = max(2, bigBand),
            terrain = terrain,
            goalWorld = goalWorld,
            effectiveGoalWorld = goalWorld,
            goalWasNearestFallback = false,
            lastAccessStep = stepIndex,
        )

        if (reusableOld != null && reusableOld.terrain === terrain && sourceComponentId == 0) {
            val oldGCol = reusableOld.key.goalCol
            val oldGRow = reusableOld.key.goalRow
            val goalShiftTiles = hypot((oldGCol - goalCol).toDouble(), (oldGRow - goalRow).toDouble())
            val shiftRadius = max(
                TRUNK_REUSE_LOCAL_HALO_TILES,
                ceil(goalShiftTiles).toInt() + 4,
            )
            // Shift reused trunk costs upward by `(ceil(dist) + 2) * BASE_STEP_COST` so that by the triangle
            // inequality every freshly expanded halo cell strictly beats every adjacent reused cell, preventing
            // any 2-cycle backfeed loop when re-clicking away from the reused trunk.
            val shiftBias = (ceil(goalShiftTiles).toFloat() + 2f) * BASE_STEP_COST
            var reused = 0
            for (cy in 0 until chunksY) {
                for (cx in 0 until chunksX) {
                    val cIdx = cy * chunksX + cx
                    if (!reusableOld.chunkBuilt[cIdx] || reusableOld.chunkDirty[cIdx]) continue
                    val centerCol = cx * CHUNK_SIZE + CHUNK_SIZE / 2
                    val centerRow = cy * CHUNK_SIZE + CHUNK_SIZE / 2
                    val dNew = hypot((centerCol - goalCol).toDouble(), (centerRow - goalRow).toDouble())
                    if (dNew > shiftRadius * 1.5) {
                        if (field.reusedMask.isEmpty()) field.reusedMask = BooleanArray(field.cellCount)
                        copyChunkFrom(reusableOld, field, cx, cy, shiftBias)
                        field.chunkBuilt[cIdx] = true
                        field.chunkDirty[cIdx] = false
                        reused++
                    }
                }
            }
            field.reusedTrunkChunks = reused
            field.hasReusedMask = reused > 0
        }

        seedGoalCells(field, intoShadow = false)
        recordFieldMutation(key)
        fields[key] = field
        return field
    }

    private fun matchStandaloneUnitFieldFromList(
        unit: MutableUnit,
        movementType: MovementType,
        terrain: PlanningTerrain,
        fieldList: ArrayList<ChunkedField>,
    ): ChunkedField? {
        val target = unit.moveTarget ?: unit.motionContract?.goal?.anchor ?: return null
        val tCol = floor(target.x / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1)
        val tRow = floor(target.y / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1)
        val unitRadius = max(1.0, flowPassabilityRadius(unit, terrain.tileWidth, terrain.tileHeight))
        val band = clearanceBandFor(terrain, unitRadius)
        for (i in 0 until fieldList.size) {
            val field = fieldList[i]
            val k = field.key
            if (k.ownerId != unit.ownerPlayerId || k.movementType != movementType || k.clearanceBand != band) continue
            if (k.goalCol == tCol && k.goalRow == tRow) return field
            val effCol = floor(field.effectiveGoalWorld.x / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1)
            val effRow = floor(field.effectiveGoalWorld.y / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1)
            if (effCol == tCol && effRow == tRow) return field
        }
        return null
    }

    fun advanceP1Budget(
        units: Collection<MutableUnit>,
        spatialIndex: WorldSpatialIndex,
        terrainLookup: (MutableUnit, MovementType) -> PlanningTerrain,
        stepIndex: Long,
        maxExpansions: Int,
        shadowMaxExpansions: Int = maxExpansions,
        enableGateCongestion: Boolean = true,
        movementHost: UnitMovementHost? = null,
    ): Int {
        if (fields.isEmpty() || maxExpansions <= 0) return 0

        val fieldList = ArrayList<ChunkedField>(fields.size)
        var hasLargeField = false
        for (f in fields.values) {
            f.pendingSubs = 0
            fieldList.add(f)
            if (f.cellCount > 16_384) hasLargeField = true
        }

        // 2-slot inline cache covers 1-2 active (owner, movementType) pairs with zero Pair/HashMap allocations;
        // spills lazily to HashMap only when 3+ combinations appear in the same step (e.g. multi-seat Bench-C).
        var cachedOwner0: String? = null
        var cachedType0: MovementType? = null
        var cachedTerrain0: PlanningTerrain? = null
        var cachedOwner1: String? = null
        var cachedType1: MovementType? = null
        var cachedTerrain1: PlanningTerrain? = null
        var extraTerrains: HashMap<Pair<String, MovementType>, PlanningTerrain>? = null
        var anySubscribed = false

        for (unit in units) {
            if (!unit.alive || unit.carriedBy != null || unit.attachment != null) continue
            val hasPendingMove = unit.moveTarget != null ||
                (unit.landingMember != null && !unit.landingMember!!.parked) ||
                unit.motionContract != null ||
                unit.optimisticSteerTarget != null
            if (!hasPendingMove) continue
            val mType = UnitLocomotion.movement(unit).type
            if (mType == MovementType.AIR || mType == MovementType.NONE) continue
            val ownerId = unit.ownerPlayerId
            val latestTerrain = when {
                cachedType0 === mType && cachedOwner0 == ownerId -> cachedTerrain0!!
                cachedType1 === mType && cachedOwner1 == ownerId -> cachedTerrain1!!
                cachedTerrain0 == null -> terrainLookup(unit, mType).also {
                    cachedOwner0 = ownerId; cachedType0 = mType; cachedTerrain0 = it
                }
                cachedTerrain1 == null -> terrainLookup(unit, mType).also {
                    cachedOwner1 = ownerId; cachedType1 = mType; cachedTerrain1 = it
                }
                else -> {
                    val map = extraTerrains ?: HashMap<Pair<String, MovementType>, PlanningTerrain>(8).also { extraTerrains = it }
                    map.getOrPut(ownerId to mType) { terrainLookup(unit, mType) }
                }
            }
            val subscribedField = fieldForUnitFromList(unit, latestTerrain, fieldList)
                ?: matchStandaloneUnitFieldFromList(unit, mType, latestTerrain, fieldList)
            if (subscribedField != null) {
                subscribedField.pendingSubs++
                anySubscribed = true
            }
        }

        val maxShadowRebuildsPerStep = if (hasLargeField) 1 else Int.MAX_VALUE
        var shadowRebuildsStarted = 0
        for (i in 0 until fieldList.size) {
            val field = fieldList[i]
            val nextSubs = field.pendingSubs
            if (field.activeSubscribers != nextSubs) {
                val fKey = field.key
                val prevSubs = field.activeSubscribers
                undo?.record { fields[fKey]?.activeSubscribers = prevSubs }
                field.activeSubscribers = nextSubs
            }
            if (nextSubs > 0) {
                val k = field.key
                val latestTerrain = when {
                    cachedType0 === k.movementType && cachedOwner0 == k.ownerId -> cachedTerrain0
                    cachedType1 === k.movementType && cachedOwner1 == k.ownerId -> cachedTerrain1
                    else -> extraTerrains?.get(k.ownerId to k.movementType)
                }
                if (latestTerrain != null && field.terrain !== latestTerrain) {
                    if (shadowRebuildsStarted < maxShadowRebuildsPerStep) {
                        val wasShadow = field.shadowActive
                        val deltaCells = latestTerrain.deltaCellsSince(field.terrain.terrainId)
                        val hadFastDelta = deltaCells != null &&
                            deltaCells.size.toLong() * markDirtyHaloArea(field) < field.cellCount.toLong()
                        markChangedTerrainDirty(field, latestTerrain, deltaCells)
                        if (!hadFastDelta || (!wasShadow && field.shadowActive)) {
                            shadowRebuildsStarted++
                        }
                    }
                }
            }
        }

        if (enableGateCongestion && stepIndex - lastCongestionStep >= CONGESTION_REFRESH_INTERVAL) {
            recordCongestionStepMutation()
            val deferredMore = if (anySubscribed) {
                val budget = if (maxShadowRebuildsPerStep == Int.MAX_VALUE) {
                    Int.MAX_VALUE
                } else {
                    (maxShadowRebuildsPerStep - shadowRebuildsStarted).coerceAtLeast(0)
                }
                val (started, more) = updateObstructedQueueCongestion(spatialIndex, budget)
                shadowRebuildsStarted += started
                more
            } else false
            lastCongestionStep = if (deferredMore) {
                stepIndex - CONGESTION_REFRESH_INTERVAL + 4L
            } else {
                stepIndex
            }
        }

        if (flowCostModulator != null && movementHost != null) {
            dispatchModulatorStepRefresh(stepIndex, spatialIndex, movementHost, fieldList)
        }

        var used = 0
        val hasUnitContext = units.isNotEmpty()
        var liveFields: ArrayList<ChunkedField>? = null
        var shadowFields: ArrayList<ChunkedField>? = null
        for (i in 0 until fieldList.size) {
            val f = fieldList[i]
            if (hasUnitContext && f.activeSubscribers <= 0) continue
            if (!f.completed && f.heapSize > 0) {
                (liveFields ?: ArrayList<ChunkedField>(4).also { liveFields = it }).add(f)
            } else if (f.shadowActive && f.shadowHeapSize > 0) {
                (shadowFields ?: ArrayList<ChunkedField>(4).also { shadowFields = it }).add(f)
            }
        }
        if (liveFields == null && shadowFields == null) return 0
        if (liveFields != null) {
            val list = liveFields
            val perLive = max(128, maxExpansions / list.size)
            for (i in 0 until list.size) {
                if (used >= maxExpansions) break
                val slice = min(perLive, maxExpansions - used)
                used += expandFieldWithRollback(list[i], slice)
            }
            if (used < maxExpansions) {
                for (i in 0 until list.size) {
                    if (used >= maxExpansions) break
                    val field = list[i]
                    if (field.heapSize > 0) used += expandFieldWithRollback(field, maxExpansions - used)
                }
            }
        }
        if (shadowFields != null && used < maxExpansions) {
            val list = shadowFields
            val shadowCap = min(shadowMaxExpansions, maxExpansions - used)
            var shadowUsed = 0
            val perShadow = max(128, shadowCap / list.size)
            for (i in 0 until list.size) {
                if (shadowUsed >= shadowCap) break
                val slice = min(perShadow, shadowCap - shadowUsed)
                shadowUsed += expandFieldWithRollback(list[i], slice)
            }
            if (shadowUsed < shadowCap) {
                for (i in 0 until list.size) {
                    if (shadowUsed >= shadowCap) break
                    val field = list[i]
                    if (field.shadowHeapSize > 0) shadowUsed += expandFieldWithRollback(field, shadowCap - shadowUsed)
                }
            }
            used += shadowUsed
        }
        return used
    }

    /**
     * Expands [field] by up to [slice] wavefront cells while preserving exact bit-for-bit step
     * rollback without cloning multi-megabyte `350x350` field arrays on every substep.
     *
     * When a rollback transaction is active and the field has not already been fully snapshotted
     * in this step, records a compact primitive delta undo entry covering only the `<= slice`
     * mutated cells and wavefront heap (~16–32 KB instead of ~3.2 MB).
     */
    internal fun expandFieldWithRollback(field: ChunkedField, slice: Int): Int {
        val rb = undo
        val alreadyFullBackedUp = rb == null || backedUpKeys?.contains(field.key) == true
        if (alreadyFullBackedUp) {
            return if (field.shadowActive) expandShadowWavefront(field, slice) else expandLiveWavefront(field, slice)
        }
        return if (field.shadowActive) {
            expandShadowWavefrontDeltaUndo(field, slice, rb)
        } else {
            expandLiveWavefrontDeltaUndo(field, slice, rb)
        }
    }


    private fun fieldForUnitFromList(
        unit: MutableUnit,
        terrain: PlanningTerrain,
        fieldList: ArrayList<ChunkedField>,
    ): ChunkedField? {
        val n = fieldList.size
        if (n == 0) return null
        val group = unit.landingMember?.group ?: return null
        if (!group.flowFieldEligible) return null
        val movement = UnitLocomotion.movement(unit)
        if (movement.type == MovementType.AIR || movement.type == MovementType.NONE) return null
        val unitRadius = max(1.0, flowPassabilityRadius(unit, terrain.tileWidth, terrain.tileHeight))
        val sharedEscortRadius = if (group.traversalMode == TraversalMode.COHORT_ESCORT) {
            group.sharedCorridorRadiusByMovement[movement.type]
        } else null
        val effectiveRadius = if (sharedEscortRadius != null) max(unitRadius, sharedEscortRadius) else unitRadius
        val band = clearanceBandFor(terrain, effectiveRadius)
        val goalCol = floor(group.click.x / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1)
        val goalRow = floor(group.click.y / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1)
        val maxGroupR = max(effectiveRadius, group.maxRadiusByMovement[movement.type] ?: effectiveRadius)
        val wantYieldWide = sharedEscortRadius == null && maxGroupR > effectiveRadius * 1.45 && band == 1
        val uCol = floor(unit.position.x / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1)
        val uRow = floor(unit.position.y / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1)

        var baseField: ChunkedField? = null
        var hasNonZeroCompForGoal = false
        val ownerId = unit.ownerPlayerId
        val mvType = movement.type
        for (i in 0 until n) {
            val f = fieldList[i]
            val k = f.key
            if (k.goalCol == goalCol &&
                k.goalRow == goalRow &&
                k.clearanceBand == band &&
                k.movementType == mvType &&
                k.smallYieldsWideCorridor == wantYieldWide &&
                k.ownerId == ownerId
            ) {
                if (k.sourceComponentId == 0) {
                    baseField = f
                } else {
                    hasNonZeroCompForGoal = true
                }
            }
        }
        if (!hasNonZeroCompForGoal) {
            val found = baseField ?: return null
            val uIdx = uRow * found.width + uCol
            if (uIdx in 0 until found.cellCount && found.cost[uIdx] < INF_COST_F) {
                return found
            }
            val srcComp = resolveSourceComponent(terrain, effectiveRadius, goalCol, goalRow, uCol, uRow)
            return if (srcComp == 0) found else null
        }

        val srcComp = resolveSourceComponent(terrain, effectiveRadius, goalCol, goalRow, uCol, uRow)
        if (srcComp == 0) return baseField
        for (i in 0 until n) {
            val f = fieldList[i]
            val k = f.key
            if (k.sourceComponentId == srcComp &&
                k.goalCol == goalCol &&
                k.goalRow == goalRow &&
                k.clearanceBand == band &&
                k.movementType == mvType &&
                k.smallYieldsWideCorridor == wantYieldWide &&
                k.ownerId == ownerId
            ) {
                return f
            }
        }
        return null
    }

    /**
     * Looks up the matching [ChunkedField] for [unit] in O(1), resolving connected-component fallback
     * FIRST so enclosed members in a mixed connected+enclosed group hit their own `sourceComponentId`
     * field instead of falsely matching the main `0`-component field.
     */
    internal fun fieldForUnit(unit: MutableUnit, terrain: PlanningTerrain): ChunkedField? {
        if (fields.isEmpty()) return null
        val group = unit.landingMember?.group ?: return null
        if (!group.flowFieldEligible) return null
        val movement = UnitLocomotion.movement(unit)
        if (movement.type == MovementType.AIR || movement.type == MovementType.NONE) return null
        val unitRadius = max(1.0, flowPassabilityRadius(unit, terrain.tileWidth, terrain.tileHeight))
        val sharedEscortRadius = if (group.traversalMode == TraversalMode.COHORT_ESCORT) {
            group.sharedCorridorRadiusByMovement[movement.type]
        } else null
        val effectiveRadius = if (sharedEscortRadius != null) max(unitRadius, sharedEscortRadius) else unitRadius
        val band = clearanceBandFor(terrain, effectiveRadius)
        val goalCol = floor(group.click.x / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1)
        val goalRow = floor(group.click.y / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1)
        val maxGroupR = max(effectiveRadius, group.maxRadiusByMovement[movement.type] ?: effectiveRadius)
        val wantYieldWide = sharedEscortRadius == null && maxGroupR > effectiveRadius * 1.45 && band == 1
        val uCol = floor(unit.position.x / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1)
        val uRow = floor(unit.position.y / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1)

        // Zero-allocation O(activeFields <= 12) lookup avoiding both `FieldKey` boxing and full-map
        // 350x350 component BFS whenever no enclosed-component field exists for this target.
        var baseField: ChunkedField? = null
        var hasNonZeroCompForGoal = false
        val ownerId = unit.ownerPlayerId
        val mvType = movement.type
        for (f in fields.values) {
            val k = f.key
            if (k.goalCol == goalCol &&
                k.goalRow == goalRow &&
                k.clearanceBand == band &&
                k.movementType == mvType &&
                k.smallYieldsWideCorridor == wantYieldWide &&
                k.ownerId == ownerId
            ) {
                if (k.sourceComponentId == 0) {
                    baseField = f
                } else {
                    hasNonZeroCompForGoal = true
                }
            }
        }
        if (!hasNonZeroCompForGoal) {
            val found = baseField ?: return null
            val uIdx = uRow * found.width + uCol
            if (uIdx in 0 until found.cellCount && found.cost[uIdx] < INF_COST_F) {
                return found
            }
            val srcComp = resolveSourceComponent(terrain, effectiveRadius, goalCol, goalRow, uCol, uRow)
            return if (srcComp == 0) found else null
        }

        val srcComp = resolveSourceComponent(terrain, effectiveRadius, goalCol, goalRow, uCol, uRow)
        if (srcComp == 0) return baseField
        for (f in fields.values) {
            val k = f.key
            if (k.sourceComponentId == srcComp &&
                k.goalCol == goalCol &&
                k.goalRow == goalRow &&
                k.clearanceBand == band &&
                k.movementType == mvType &&
                k.smallYieldsWideCorridor == wantYieldWide &&
                k.ownerId == ownerId
            ) {
                return f
            }
        }
        return null
    }

    /**
     * Returns true when a shared flow field already covers [unit]'s live cell (or 1-tile ring)
     * with a finite Eikonal cost, enabling immediate O(1) group direct drive without enqueueing
     * individual per-unit A* searches.
     */
    fun hasValidGuidanceFor(unit: MutableUnit, terrain: PlanningTerrain): Boolean {
        val groupClick = unit.landingMember?.group?.click
        if (groupClick != null && terrain.isClosedKnownIslandToFogPosition(unit.position, groupClick)) {
            return false
        }
        val field = fieldForUnit(unit, terrain) ?: return false
        val col = floor(unit.position.x / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1)
        val row = floor(unit.position.y / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1)
        if (field.cost[row * field.width + col] < INF_COST_F) return true
        for (d in 0 until 8) {
            val nc = col + DX[d]
            val nr = row + DY[d]
            if (nc in 0 until field.width && nr in 0 until field.height && field.cost[nr * field.width + nc] < INF_COST_F) {
                return true
            }
        }
        return false
    }

    /** Returns true when [unit]'s flow field finished expanding yet still cannot reach [unit]. */
    fun isUnreachableInCompletedField(unit: MutableUnit, terrain: PlanningTerrain): Boolean {
        val field = fieldForUnit(unit, terrain) ?: return false
        if (!field.completed && !field.liveValid) return false
        return !hasValidGuidanceFor(unit, terrain)
    }


    internal fun markChangedTerrainDirty(
        field: ChunkedField,
        newTerrain: PlanningTerrain,
        precomputedDeltaCells: IntArray? = null,
    ) = markChangedTerrainDirtyImpl(field, newTerrain, precomputedDeltaCells)

    override fun sampleGuidance(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        fallbackAim: Position,
        finalPoint: Boolean,
        executionStep: Long,
    ): NavigationGuidance.Sample = sampleGuidanceImpl(host, unit, terrain, fallbackAim, finalPoint, executionStep)

    override fun sampleGeodesicDistance(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        at: Position,
        goal: Position,
    ): Double = sampleGeodesicDistanceImpl(host, unit, terrain, at, goal)

    override fun sampleFlowDirection(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        goal: Position,
    ): Pair<Double, Double>? = sampleFlowDirectionImpl(host, unit, terrain, goal)

    companion object {
        internal const val CHUNK_SIZE: Int = 16
        internal const val MIN_GROUP_SIZE: Int = 4
        internal const val MAX_CACHED_FIELDS: Int = 32
        internal const val HARD_MAX_CACHED_FIELDS: Int = 64
        internal const val INF_COST_F: Float = 1_000_000_000f
        internal const val INF_COST: Int = 1_000_000_000
        internal const val BASE_STEP_COST: Float = FLOW_FIELD_BASE_STEP_COST
        internal const val WIDE_CORRIDOR_YIELD_SURCHARGE: Float = 10.0f
        internal const val MAX_CONGESTION_PENALTY: Int = 110
        internal const val HYSTERESIS_UP_STEP: Int = 20
        internal const val HYSTERESIS_DOWN_STEP: Int = 6
        internal const val HYSTERESIS_DEADBAND: Int = 5
        internal const val FREE_FLOW_SPEED_FRACTION: Double = 0.55
        internal const val CONGESTION_REFRESH_INTERVAL: Long = 24L
        internal const val TRUNK_REUSE_RADIUS_TILES: Double = 14.0
        internal const val TRUNK_REUSE_LOCAL_HALO_TILES: Int = 8

        internal val EMPTY_BOOLEAN_ARRAY = BooleanArray(0)
        internal val EMPTY_FLOAT_ARRAY = FloatArray(0)
        internal val EMPTY_INT_ARRAY = IntArray(0)
        internal var gateMaskComputeCount: Long
            get() = PlanningTerrain.gateMaskComputeCount
            set(value) { PlanningTerrain.gateMaskComputeCount = value }

        internal val ORTHO_DX = intArrayOf(1, -1, 0, 0)
        internal val ORTHO_DY = intArrayOf(0, 0, 1, -1)
        internal val DX = intArrayOf(1, -1, 0, 0, 1, -1, 1, -1)
        internal val DY = intArrayOf(0, 0, 1, -1, 1, 1, -1, -1)

        internal fun flowPassabilityRadius(unit: MutableUnit, tileWidth: Int = 20, tileHeight: Int = 20): Double =
            when (val shape = unit.definition.movementCollision) {
                is MovementCollisionShape.Rectangle -> shape.boundingRadius
                else -> UnitLocomotion.terrainPassabilityRadius(unit, tileWidth, tileHeight)
            }

        internal fun clearanceBandFor(terrain: PlanningTerrain, radius: Double): Int =
            terrain.clearanceBandFor(radius)

        internal fun singleTilePinholeAxis(terrain: PlanningTerrain, col: Int, row: Int): Int =
            terrain.singleTilePinholeAxis(col, row)
    }
}
