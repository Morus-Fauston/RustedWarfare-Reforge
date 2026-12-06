package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.MutableUnit
import com.rustedwarfare.reforge.core.sim.approach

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
 * Dual-adapter global navigation guidance seam (ADR-012 / ENG-P016-008 / ENG-P016-009D).
 *
 * Unifies:
 * - [ChunkedFlowFieldAdapter]: O(1) direct-drive shared Eikonal flow field with 2x2 bilinear smooth
 *   negative gradients, 1-tile narrow-gate centerline axis alignment, mixed-group wide-corridor yield
 *   surcharge, obstructed low-speed gate-queue congestion feedback (counted once per queue segment;
 *   smooth free-flowing exit traffic pays zero surcharge), P1 shadow double-buffer pure monotonic
 *   rebuilds with atomic swap (zero cost-rise backfeed cycles), single nearest-reachable connected
 *   boundary seeding for sealed/fog-blocked targets, and zero-allocation copy-on-write rollback.
 * - [WaypointRouteAdapter]: direct/A* polyline & rectangular `HullRoute` guidance for small squads,
 *   rectangular naval hulls, and fallback when a flow field is unavailable.
 */
internal interface NavigationGuidance {
    data class Sample(
        val aimPosition: Position,
        val dirX: Double,
        val dirY: Double,
        val remainingDistance: Double,
        val corridorClearanceWorld: Double,
        val finalApproach: Boolean,
        val fromFlowField: Boolean,
        val waypointIndex: Int = 0,
    )

    fun sampleGuidance(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        fallbackAim: Position,
        finalPoint: Boolean,
        executionStep: Long = 0L,
    ): Sample

    /**
     * O(1) geodesic distance estimate from [at] to [goal] for [unit] on [terrain].
     * Uses the live flow-field Eikonal potential when available; falls back to Euclidean distance.
     */
    fun sampleGeodesicDistance(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        at: Position,
        goal: Position,
    ): Double = hypot(goal.x - at.x, goal.y - at.y)

    /**
     * O(1) unit-length flow-field travel direction `(dirX, dirY)` at [unit]'s position when a live
     * flow field exists for [unit]; returns null when falling back to direct/waypoint guidance.
     */
    fun sampleFlowDirection(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        goal: Position,
    ): Pair<Double, Double>? = null
}

/**
 * Continuous line-of-sight waypoint/polyline & rectangular [HullRoute] guidance adapter
 * (ADR-012 / ADR-016 / ENG-P017-004).
 *
 * Drives individual units, small squads (`< 4`), claimed final landing approaches, and rectangular
 * naval hulls without 20px breadcrumbs:
 * - Accumulates exact remaining polyline distance across `unit.pathPoints`;
 * - Aims continuously along the active LOS-clear leg and seamlessly rejoins downstream LOS-clear
 *   waypoints whenever the immediate front waypoint is occluded after a lateral push.
 */
internal object WaypointRouteAdapter : NavigationGuidance {
    override fun sampleGuidance(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        fallbackAim: Position,
        finalPoint: Boolean,
        executionStep: Long,
    ): NavigationGuidance.Sample {
        val points = unit.pathPoints
        val mapW = terrain.widthTiles.toDouble() * terrain.tileWidth
        val mapH = terrain.heightTiles.toDouble() * terrain.tileHeight
        val queryPos = if (unit.nativeTransportPlacement) {
            Position(unit.position.x.coerceIn(0.0, mapW), unit.position.y.coerceIn(0.0, mapH))
        } else {
            unit.position
        }
        val movement = UnitLocomotion.movement(unit)
        val nonInPlaceTurn = !movement.canTurnInPlace
        val hull = HullRoute.forUnit(
            unit = unit,
            maneuver = unit.followsManeuverRoute,
            tileWidth = terrain.tileWidth,
            tileHeight = terrain.tileHeight,
        )
        val routeR = host.routeRadius(unit)
        val clearR = UnitLocomotion.terrainPassabilityRadius(unit, terrain.tileWidth, terrain.tileHeight)
        val occupancy = host.routeOccupancy(unit)

        var chosenIndex = 0
        var chosenAim = points.firstOrNull() ?: fallbackAim
        if (points.size >= 2) {
            if (nonInPlaceTurn) {
                val rMin = UnitLocomotion.minimumTurnRadius(movement.moveSpeed, movement.maxTurnSpeed)
                val paddedR = clearR + 1.4
                val wideTangentR = max(clearR + 4.5, clearR * 1.45)
                val travelHeading = if (unit.reversing) {
                    com.rustedwarfare.reforge.core.sim.ScreenPlane.normalize(unit.heading + 180.0)
                } else unit.heading
                val travelRad = Math.toRadians(travelHeading)
                // ScreenPlane: 0 deg = (0, -1), 90 deg = (+1, 0), so starboard right-normal is (cos, sin)
                val rx = cos(travelRad)
                val ry = sin(travelRad)
                val cRightX = queryPos.x + rx * rMin
                val cRightY = queryPos.y + ry * rMin
                val cLeftX = queryPos.x - rx * rMin
                val cLeftY = queryPos.y - ry * rMin

                var idx = 0
                // If an initial wide turning arc carried the unit into open water/land with a forward-aligned
                // wide-clearance tangent straight to a downstream leg, join it instead of diving back into an inner bank.
                for (i in points.lastIndex downTo 1) {
                    val cand = points[i]
                    val candHeading = com.rustedwarfare.reforge.core.sim.ScreenPlane.desired(queryPos, cand)
                    if (abs(com.rustedwarfare.reforge.core.sim.ScreenPlane.difference(candHeading, travelHeading)) <= 50.0 &&
                        PlanningSegmentClearance.allows(terrain, queryPos, cand, max(routeR, wideTangentR), wideTangentR) &&
                        host.continuationFits(terrain, queryPos, cand, unit.heading, hull, routeR, occupancy)
                    ) {
                        idx = i
                        break
                    }
                }
                while (idx < points.lastIndex) {
                    val w0 = points[idx]
                    val w1 = points[idx + 1]
                    val nextClear = PlanningSegmentClearance.allows(terrain, queryPos, w1, routeR, paddedR) &&
                        host.continuationFits(terrain, queryPos, w1, unit.heading, hull, routeR, occupancy)
                    if (!nextClear) break
                    val curClear = PlanningSegmentClearance.allows(terrain, queryPos, w0, routeR, clearR) &&
                        host.continuationFits(terrain, queryPos, w0, unit.heading, hull, routeR, occupancy)
                    val segDx = w1.x - w0.x
                    val segDy = w1.y - w0.y
                    val segLen = hypot(segDx, segDy)
                    val passedTurnPlane = if (segLen > 1e-4) {
                        val along = ((queryPos.x - w0.x) * segDx + (queryPos.y - w0.y) * segDy) / segLen
                        val lateral = abs((queryPos.x - w0.x) * segDy - (queryPos.y - w0.y) * segDx) / segLen
                        along >= -min(10.0, rMin * 0.20) && lateral <= max(rMin * 1.35, 36.0)
                    } else true
                    val insideMinTurnCircle = rMin > 4.0 && (
                        hypot(w0.x - cRightX, w0.y - cRightY) < rMin - 2.0 ||
                            hypot(w0.x - cLeftX, w0.y - cLeftY) < rMin - 2.0
                        )
                    if (!curClear || passedTurnPlane || insideMinTurnCircle) {
                        idx++
                    } else {
                        break
                    }
                }
                if (idx == 0 && !(PlanningSegmentClearance.allows(terrain, queryPos, points[0], routeR, clearR) &&
                        host.continuationFits(terrain, queryPos, points[0], unit.heading, hull, routeR, occupancy))
                ) {
                    for (i in points.lastIndex downTo 1) {
                        val cand = points[i]
                        if (PlanningSegmentClearance.allows(terrain, queryPos, cand, routeR, paddedR) &&
                            host.continuationFits(terrain, queryPos, cand, unit.heading, hull, routeR, occupancy)
                        ) {
                            idx = i
                            break
                        }
                    }
                }
                chosenIndex = idx
                chosenAim = points[idx]
            } else {
                val firstClear = host.continuationFits(terrain, queryPos, points[0], unit.heading, hull, routeR, occupancy)
                if (!firstClear) {
                    for (i in points.lastIndex downTo 1) {
                        val cand = points[i]
                        if (host.continuationFits(terrain, queryPos, cand, unit.heading, hull, routeR, occupancy)) {
                            chosenIndex = i
                            chosenAim = cand
                            break
                        }
                    }
                }
            }
        } else if (points.size == 1 && fallbackAim != points[0]) {
            chosenAim = fallbackAim
        }

        val remaining = if (points.isEmpty() || (points.size == 1 && fallbackAim != points[0])) {
            hypot(chosenAim.x - unit.position.x, chosenAim.y - unit.position.y)
        } else {
            var sum = hypot(points[chosenIndex].x - unit.position.x, points[chosenIndex].y - unit.position.y)
            for (i in chosenIndex until points.lastIndex) {
                sum += hypot(points[i + 1].x - points[i].x, points[i + 1].y - points[i].y)
            }
            sum
        }
        val dx = chosenAim.x - unit.position.x
        val dy = chosenAim.y - unit.position.y
        val dist = hypot(dx, dy)
        val dirX = if (dist > 1e-6) dx / dist else 0.0
        val dirY = if (dist > 1e-6) dy / dist else 0.0
        val col = floor(unit.position.x / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1)
        val row = floor(unit.position.y / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1)
        val minTile = min(terrain.tileWidth, terrain.tileHeight).toDouble()
        val isLastLeg = if (points.isEmpty()) finalPoint else (chosenIndex == points.lastIndex)
        val chosenFinal = finalPoint && isLastLeg && remaining <= minTile * 1.5
        val clearRings = terrain.clearanceRings(col, row)
        val clearWorld = if (clearRings <= 0) 0.0 else (clearRings * 2.0 - 1.0) * minTile
        return NavigationGuidance.Sample(
            aimPosition = chosenAim,
            dirX = dirX,
            dirY = dirY,
            remainingDistance = remaining,
            corridorClearanceWorld = clearWorld,
            finalApproach = chosenFinal,
            fromFlowField = false,
            waypointIndex = chosenIndex,
        )
    }
}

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
    private val fields: LinkedHashMap<FieldKey, ChunkedField>,
    private var lastCongestionStep: Long,
    private val undo: PathSearchRollback?,
    private val backedUpKeys: HashSet<FieldKey>?,
    private var congestionStepBackedUp: Boolean = false,
    private val floatBufferPool: ArrayDeque<FloatArray> = ArrayDeque(12),
) : NavigationGuidance {

    constructor(
        fields: LinkedHashMap<FieldKey, ChunkedField> = linkedMapOf(),
        lastCongestionStep: Long = -1L,
    ) : this(fields, lastCongestionStep, undo = null, backedUpKeys = null)

    internal var fullTerrainScanCountForTest: Long = 0L
        private set

    internal data class FieldKey(
        val ownerId: String,
        val movementType: MovementType,
        val clearanceBand: Int,
        val goalCol: Int,
        val goalRow: Int,
        val smallYieldsWideCorridor: Boolean,
        val sourceComponentId: Int = 0,
    )

    internal class WavefrontHeap internal constructor(
        private var keys: FloatArray,
        private var cells: IntArray,
        var size: Int,
    ) {
        constructor(initialCapacity: Int = 256) : this(
            FloatArray(initialCapacity),
            IntArray(initialCapacity),
            0,
        )

        fun push(cell: Int, priority: Float) {
            if (size >= keys.size) {
                val nextCap = max(256, keys.size * 2)
                keys = keys.copyOf(nextCap)
                cells = cells.copyOf(nextCap)
            }
            var idx = size++
            while (idx > 0) {
                val parent = (idx - 1) ushr 1
                if (keys[parent] <= priority) break
                keys[idx] = keys[parent]
                cells[idx] = cells[parent]
                idx = parent
            }
            keys[idx] = priority
            cells[idx] = cell
        }

        fun peekKey(): Float = keys[0]

        fun clear() {
            size = 0
        }

        fun popCell(): Int {
            val top = cells[0]
            size--
            if (size > 0) {
                val lastKey = keys[size]
                val lastCell = cells[size]
                var idx = 0
                val half = size ushr 1
                while (idx < half) {
                    var child = (idx shl 1) + 1
                    val right = child + 1
                    if (right < size && keys[right] < keys[child]) child = right
                    if (lastKey <= keys[child]) break
                    keys[idx] = keys[child]
                    cells[idx] = cells[child]
                    idx = child
                }
                keys[idx] = lastKey
                cells[idx] = lastCell
            }
            return top
        }

        fun copy(): WavefrontHeap = WavefrontHeap(
            keys = if (size == 0) FloatArray(min(64, keys.size.coerceAtLeast(16))) else keys.copyOf(max(16, size)),
            cells = if (size == 0) IntArray(min(64, cells.size.coerceAtLeast(16))) else cells.copyOf(max(16, size)),
            size = size,
        )
    }

    internal class ChunkedField internal constructor(
        val key: FieldKey,
        val width: Int,
        val height: Int,
        val tileWidth: Int,
        val tileHeight: Int,
        val chunksX: Int,
        val chunksY: Int,
        val requiredRings: Int,
        val wideCorridorRings: Int,
        var terrain: PlanningTerrain,
        val goalWorld: Position,
        var effectiveGoalWorld: Position,
        var goalWasNearestFallback: Boolean,
        var lastAccessStep: Long,
        var completed: Boolean,
        var totalExpansions: Long,
        var dirtyRebuildCount: Int,
        var reusedTrunkChunks: Int,
        var initialDiagnosticEmitted: Boolean,
        var terrainRebuildCount: Int,
        var reportedTerrainRebuilds: Int,
        var cost: FloatArray,
        var dirX: FloatArray,
        var dirY: FloatArray,
        var liveValid: Boolean,
        val chunkDirty: BooleanArray,
        val chunkBuilt: BooleanArray,
        var gateThroatMask: TopologyBitMask,
        var wideYieldMask: TopologyBitMask,
        val congestionPenalty: ShortArray,
        var anyCongestionActive: Boolean,
        var liveHeap: WavefrontHeap,
        var reusedMask: BooleanArray,
        var hasReusedMask: Boolean,
        var shadowActive: Boolean,
        var shadowMinCut: Float,
        var shadowCost: FloatArray,
        var shadowDirX: FloatArray,
        var shadowDirY: FloatArray,
        var shadowHeap: WavefrontHeap?,
        var activeSubscribers: Int,
    ) {
        val cellCount: Int = width * height
        val heapSize: Int get() = liveHeap.size
        val shadowHeapSize: Int get() = shadowHeap?.size ?: 0

        // Reusable per-field sparse congestion refresh buffers (zero 350x350 full-map scans)
        var activeCongestionCells: IntArray = EMPTY_INT_ARRAY
        var activeCongestionCount: Int = 0
        // Ephemeral per-call counter used strictly inside advanceP1Budget (never persisted across steps)
        @Transient
        var pendingSubs: Int = 0

        fun addActiveCongestionCell(idx: Int) {
            for (i in 0 until activeCongestionCount) {
                if (activeCongestionCells[i] == idx) return
            }
            if (activeCongestionCount >= activeCongestionCells.size) {
                val nextCap = max(16, activeCongestionCells.size * 2)
                activeCongestionCells = activeCongestionCells.copyOf(nextCap)
            }
            activeCongestionCells[activeCongestionCount++] = idx
        }

        fun ensureShadowBuffers(acquire: (Int) -> FloatArray = { FloatArray(it) }) {
            if (shadowCost.size != cellCount) {
                shadowCost = acquire(cellCount).also { it.fill(INF_COST_F) }
                shadowDirX = acquire(cellCount).also { it.fill(0f) }
                shadowDirY = acquire(cellCount).also { it.fill(0f) }
            }
            if (shadowHeap == null) {
                shadowHeap = WavefrontHeap()
            }
        }

        fun pushHeap(cell: Int, priority: Float) = liveHeap.push(cell, priority)
        fun peekHeapKey(): Float = liveHeap.peekKey()
        fun clearHeap() = liveHeap.clear()
        fun popHeapCell(): Int = liveHeap.popCell()

        fun pushShadowHeap(cell: Int, priority: Float) {
            (shadowHeap ?: WavefrontHeap().also { shadowHeap = it }).push(cell, priority)
        }
        fun peekShadowHeapKey(): Float = checkNotNull(shadowHeap).peekKey()
        fun clearShadowHeap() { shadowHeap?.clear() }
        fun popShadowHeapCell(): Int = checkNotNull(shadowHeap).popCell()

        fun copyForRollback(): ChunkedField = ChunkedField(
            key = key,
            width = width,
            height = height,
            tileWidth = tileWidth,
            tileHeight = tileHeight,
            chunksX = chunksX,
            chunksY = chunksY,
            requiredRings = requiredRings,
            wideCorridorRings = wideCorridorRings,
            terrain = terrain,
            goalWorld = goalWorld,
            effectiveGoalWorld = effectiveGoalWorld,
            goalWasNearestFallback = goalWasNearestFallback,
            lastAccessStep = lastAccessStep,
            completed = completed,
            totalExpansions = totalExpansions,
            dirtyRebuildCount = dirtyRebuildCount,
            reusedTrunkChunks = reusedTrunkChunks,
            initialDiagnosticEmitted = initialDiagnosticEmitted,
            terrainRebuildCount = terrainRebuildCount,
            reportedTerrainRebuilds = reportedTerrainRebuilds,
            cost = cost.copyOf(),
            dirX = dirX.copyOf(),
            dirY = dirY.copyOf(),
            liveValid = liveValid,
            chunkDirty = chunkDirty.copyOf(),
            chunkBuilt = chunkBuilt.copyOf(),
            gateThroatMask = gateThroatMask,
            wideYieldMask = wideYieldMask,
            congestionPenalty = congestionPenalty.copyOf(),
            anyCongestionActive = anyCongestionActive,
            liveHeap = liveHeap.copy(),
            reusedMask = if (hasReusedMask && reusedMask.isNotEmpty()) reusedMask.copyOf() else EMPTY_BOOLEAN_ARRAY,
            hasReusedMask = hasReusedMask,
            shadowActive = shadowActive,
            shadowMinCut = shadowMinCut,
            shadowCost = if (shadowActive && shadowCost.isNotEmpty()) shadowCost.copyOf() else EMPTY_FLOAT_ARRAY,
            shadowDirX = if (shadowActive && shadowDirX.isNotEmpty()) shadowDirX.copyOf() else EMPTY_FLOAT_ARRAY,
            shadowDirY = if (shadowActive && shadowDirY.isNotEmpty()) shadowDirY.copyOf() else EMPTY_FLOAT_ARRAY,
            shadowHeap = if (shadowActive) shadowHeap?.copy() else null,
            activeSubscribers = activeSubscribers,
        ).also { copy ->
            if (activeCongestionCount > 0) {
                copy.activeCongestionCells = activeCongestionCells.copyOf(activeCongestionCount)
                copy.activeCongestionCount = activeCongestionCount
            }
        }

        companion object {
            fun create(
                key: FieldKey,
                width: Int,
                height: Int,
                tileWidth: Int,
                tileHeight: Int,
                chunksX: Int,
                chunksY: Int,
                requiredRings: Int,
                wideCorridorRings: Int,
                terrain: PlanningTerrain,
                goalWorld: Position,
                effectiveGoalWorld: Position,
                goalWasNearestFallback: Boolean,
                lastAccessStep: Long,
            ): ChunkedField {
                val cellCount = width * height
                val gateMask = terrain.gateThroatBits()
                val wideMask = terrain.wideYieldBits(wideCorridorRings, key.smallYieldsWideCorridor)
                return ChunkedField(
                    key = key,
                    width = width,
                    height = height,
                    tileWidth = tileWidth,
                    tileHeight = tileHeight,
                    chunksX = chunksX,
                    chunksY = chunksY,
                    requiredRings = requiredRings,
                    wideCorridorRings = wideCorridorRings,
                    terrain = terrain,
                    goalWorld = goalWorld,
                    effectiveGoalWorld = effectiveGoalWorld,
                    goalWasNearestFallback = goalWasNearestFallback,
                    lastAccessStep = lastAccessStep,
                    completed = false,
                    totalExpansions = 0L,
                    dirtyRebuildCount = 0,
                    reusedTrunkChunks = 0,
                    initialDiagnosticEmitted = false,
                    terrainRebuildCount = 0,
                    reportedTerrainRebuilds = 0,
                    cost = FloatArray(cellCount) { INF_COST_F },
                    dirX = FloatArray(cellCount),
                    dirY = FloatArray(cellCount),
                    liveValid = false,
                    chunkDirty = BooleanArray(chunksX * chunksY) { true },
                    chunkBuilt = BooleanArray(chunksX * chunksY) { false },
                    gateThroatMask = gateMask,
                    wideYieldMask = wideMask,
                    congestionPenalty = ShortArray(cellCount),
                    anyCongestionActive = false,
                    liveHeap = WavefrontHeap(),
                    reusedMask = EMPTY_BOOLEAN_ARRAY,
                    hasReusedMask = false,
                    shadowActive = false,
                    shadowMinCut = INF_COST_F,
                    shadowCost = EMPTY_FLOAT_ARRAY,
                    shadowDirX = EMPTY_FLOAT_ARRAY,
                    shadowDirY = EMPTY_FLOAT_ARRAY,
                    shadowHeap = null,
                    activeSubscribers = 0,
                )
            }
        }
    }

    /** Standalone deep-copy fork (for unit tests and isolated snapshots). */
    fun fork(): ChunkedFlowFieldAdapter {
        val next = LinkedHashMap<FieldKey, ChunkedField>(fields.size)
        for ((k, v) in fields) next[k] = v.copyForRollback()
        return ChunkedFlowFieldAdapter(next, lastCongestionStep, undo = null, backedUpKeys = null)
    }

    /** Zero-allocation copy-on-write rollback fork for 60Hz [StepState.fork]. */
    fun fork(rollback: PathSearchRollback): ChunkedFlowFieldAdapter =
        ChunkedFlowFieldAdapter(fields, lastCongestionStep, undo = rollback, backedUpKeys = HashSet(4), floatBufferPool = floatBufferPool)

    private fun acquireFloatBuffer(size: Int): FloatArray {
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

    private fun recycleFloatBuffer(buf: FloatArray) {
        if (buf.isEmpty() || floatBufferPool.size >= 24) return
        for (existing in floatBufferPool) {
            if (existing === buf) return
        }
        floatBufferPool.addLast(buf)
    }

    private fun recordFieldMutation(key: FieldKey) {
        val rb = undo ?: return
        val seen = backedUpKeys ?: return
        if (!seen.add(key)) return
        val prior = fields[key]?.copyForRollback()
        rb.record {
            if (prior == null) fields.remove(key) else fields[key] = prior
        }
    }

    private fun recordCongestionStepMutation() {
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
                    !oldField.anyCongestionActive && !smallYieldsWide &&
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

        if (stepIndex - lastCongestionStep >= CONGESTION_REFRESH_INTERVAL) {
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
    private fun expandFieldWithRollback(field: ChunkedField, slice: Int): Int {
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

    private fun markDirtyHaloFor(field: ChunkedField): Int =
        if (field.key.smallYieldsWideCorridor) {
            max(field.wideCorridorRings + 3, NavigationTopologyMasks.MAX_GATE_SPAN_TILES + 1)
        } else {
            max(field.requiredRings + 1, 2)
        }

    private fun markDirtyHaloArea(field: ChunkedField): Long {
        val h = markDirtyHaloFor(field).toLong()
        return (2L * h + 1L) * (2L * h + 1L)
    }

    internal fun markChangedTerrainDirty(
        field: ChunkedField,
        newTerrain: PlanningTerrain,
        precomputedDeltaCells: IntArray? = newTerrain.deltaCellsSince(field.terrain.terrainId),
    ) {
        val oldTerrain = field.terrain
        val w = field.width
        val h = field.height
        val oldCf = oldTerrain.clearanceField()
        val newCf = newTerrain.clearanceField()
        val oldWideYield = field.wideYieldMask
        val newGateThroat = newTerrain.gateThroatBits()
        val newWideYield = newTerrain.wideYieldBits(field.wideCorridorRings, field.key.smallYieldsWideCorridor)
        val deltaCells = precomputedDeltaCells

        var anyDirty = false
        var anyTouchedBuilt = false
        var anyCongActive = field.anyCongestionActive
        var minAffectedCost = INF_COST_F
        var dirtyChunks: BooleanArray? = null

        val rb = undo
        val needsFieldUndo = rb != null && backedUpKeys?.contains(field.key) != true
        val origActiveCongCount = field.activeCongestionCount
        val origActiveCongCells = if (needsFieldUndo && origActiveCongCount > 0) {
            field.activeCongestionCells.copyOf(origActiveCongCount)
        } else null

        var clearedPenIdx: IntArray? = null
        var clearedPenOld: ShortArray? = null
        var clearedPenCount = 0
        fun clearPenaltyCell(idx: Int) {
            val oldVal = field.congestionPenalty[idx]
            if (oldVal <= 0) return
            var pIdx = clearedPenIdx
            var pOld = clearedPenOld
            if (pIdx == null || pOld == null) {
                pIdx = IntArray(8)
                pOld = ShortArray(8)
                clearedPenIdx = pIdx
                clearedPenOld = pOld
            } else if (clearedPenCount == pIdx.size) {
                val nc = pIdx.size shl 1
                pIdx = pIdx.copyOf(nc)
                pOld = pOld.copyOf(nc)
                clearedPenIdx = pIdx
                clearedPenOld = pOld
            }
            pIdx[clearedPenCount] = idx
            pOld[clearedPenCount] = oldVal
            clearedPenCount++
            field.congestionPenalty[idx] = 0
        }

        val checkWideYield = field.key.smallYieldsWideCorridor && oldWideYield !== newWideYield
        val deltaHalo = markDirtyHaloFor(field)
        val haloArea = markDirtyHaloArea(field)
        if (deltaCells != null && deltaCells.size.toLong() * haloArea < field.cellCount.toLong()) {
            // Fast O(changedCells * halo) dirty scan: only inspect cells within clearance/wide-yield halo
            // of the exact flipped cells plus any active congestion cells.
            for (dIdx in deltaCells) {
                val dc = dIdx % w
                val dr = dIdx / w
                val rLo = max(0, dr - deltaHalo)
                val rHi = min(h - 1, dr + deltaHalo)
                val cLo = max(0, dc - deltaHalo)
                val cHi = min(w - 1, dc + deltaHalo)
                for (row in rLo..rHi) {
                    val base = row * w
                    for (col in cLo..cHi) {
                        val idx = base + col
                        val oldBlocked = oldTerrain.isBlocked(col, row)
                        val newBlocked = newTerrain.isBlocked(col, row)
                        val oldRings = oldCf.clearanceRingsAt(idx)
                        val newRings = newCf.clearanceRingsAt(idx)
                        val wideChanged = checkWideYield && oldWideYield[idx] != newWideYield[idx]
                        val penCleared = field.congestionPenalty[idx] > 0 && !newGateThroat[idx]
                        if (oldBlocked != newBlocked ||
                            (oldRings >= field.requiredRings) != (newRings >= field.requiredRings) ||
                            wideChanged || penCleared
                        ) {
                            var touchesBuilt = field.cost[idx] < INF_COST_F ||
                                (field.shadowActive && field.shadowCost[idx] < INF_COST_F)
                            val ownC = field.cost[idx]
                            if (ownC < minAffectedCost) minAffectedCost = ownC
                            for (d in 0 until 4) {
                                val nc = col + ORTHO_DX[d]
                                val nr = row + ORTHO_DY[d]
                                if (nc in 0 until w && nr in 0 until h) {
                                    val nIdx = nr * w + nc
                                    val nC = field.cost[nIdx]
                                    if (nC < INF_COST_F || (field.shadowActive && field.shadowCost[nIdx] < INF_COST_F)) {
                                        touchesBuilt = true
                                    }
                                    if (nC < minAffectedCost) minAffectedCost = nC
                                }
                            }
                            if (touchesBuilt) anyTouchedBuilt = true
                            if (!touchesBuilt && field.liveValid && !penCleared) {
                                // Flipped cell lies entirely outside both live and shadow cost basins (e.g.
                                // newly revealed fog on a disconnected island) — zero field invalidation needed!
                                continue
                            }
                            if (penCleared) {
                                clearPenaltyCell(idx)
                            }
                            val dcArr = dirtyChunks ?: BooleanArray(field.chunksX * field.chunksY).also { dirtyChunks = it }
                            val cx = col / CHUNK_SIZE
                            val cy = row / CHUNK_SIZE
                            for (dy in -1..1) {
                                val ny = cy + dy
                                if (ny !in 0 until field.chunksY) continue
                                for (dx in -1..1) {
                                    val nx = cx + dx
                                    if (nx !in 0 until field.chunksX) continue
                                    dcArr[ny * field.chunksX + nx] = true
                                    anyDirty = true
                                }
                            }
                        }
                    }
                }
            }
            if (field.activeCongestionCount > 0) {
                var kept = 0
                for (k in 0 until field.activeCongestionCount) {
                    val idx = field.activeCongestionCells[k]
                    if (field.congestionPenalty[idx] > 0 && !newGateThroat[idx]) {
                        clearPenaltyCell(idx)
                        val col = idx % w
                        val row = idx / w
                        val ownC = field.cost[idx]
                        if (ownC < minAffectedCost) minAffectedCost = ownC
                        for (d in 0 until 4) {
                            val nc = col + ORTHO_DX[d]
                            val nr = row + ORTHO_DY[d]
                            if (nc in 0 until w && nr in 0 until h) {
                                val nC = field.cost[nr * w + nc]
                                if (nC < minAffectedCost) minAffectedCost = nC
                            }
                        }
                        val dcArr = dirtyChunks ?: BooleanArray(field.chunksX * field.chunksY).also { dirtyChunks = it }
                        val cx = col / CHUNK_SIZE
                        val cy = row / CHUNK_SIZE
                        for (dy in -1..1) {
                            val ny = cy + dy
                            if (ny !in 0 until field.chunksY) continue
                            for (dx in -1..1) {
                                val nx = cx + dx
                                if (nx !in 0 until field.chunksX) continue
                                dcArr[ny * field.chunksX + nx] = true
                                anyDirty = true
                            }
                        }
                    } else if (field.congestionPenalty[idx] > 0) {
                        field.activeCongestionCells[kept++] = idx
                    }
                }
                field.activeCongestionCount = kept
                anyCongActive = kept > 0
            }
        } else {
            fullTerrainScanCountForTest++
            anyCongActive = false
            for (row in 0 until h) {
                val base = row * w
                for (col in 0 until w) {
                    val idx = base + col
                    val oldBlocked = oldTerrain.isBlocked(col, row)
                    val newBlocked = newTerrain.isBlocked(col, row)
                    val oldRings = oldCf.clearanceRingsAt(idx)
                    val newRings = newCf.clearanceRingsAt(idx)
                    val wideChanged = checkWideYield && oldWideYield[idx] != newWideYield[idx]
                    val penCleared = field.congestionPenalty[idx] > 0 && !newGateThroat[idx]
                    if (penCleared) {
                        clearPenaltyCell(idx)
                    } else if (field.congestionPenalty[idx] > 0) {
                        anyCongActive = true
                    }
                    if (oldBlocked != newBlocked ||
                        (oldRings >= field.requiredRings) != (newRings >= field.requiredRings) ||
                        wideChanged || penCleared
                    ) {
                        var touchesBuilt = field.cost[idx] < INF_COST_F ||
                            (field.shadowActive && field.shadowCost[idx] < INF_COST_F)
                        val ownC = field.cost[idx]
                        if (ownC < minAffectedCost) minAffectedCost = ownC
                        for (d in 0 until 4) {
                            val nc = col + ORTHO_DX[d]
                            val nr = row + ORTHO_DY[d]
                            if (nc in 0 until w && nr in 0 until h) {
                                val nIdx = nr * w + nc
                                val nC = field.cost[nIdx]
                                if (nC < INF_COST_F || (field.shadowActive && field.shadowCost[nIdx] < INF_COST_F)) {
                                    touchesBuilt = true
                                }
                                if (nC < minAffectedCost) minAffectedCost = nC
                            }
                        }
                        if (touchesBuilt) anyTouchedBuilt = true
                        if (!touchesBuilt && field.liveValid && !penCleared) {
                            continue
                        }
                        val dcArr = dirtyChunks ?: BooleanArray(field.chunksX * field.chunksY).also { dirtyChunks = it }
                        val cx = col / CHUNK_SIZE
                        val cy = row / CHUNK_SIZE
                        for (dy in -1..1) {
                            val ny = cy + dy
                            if (ny !in 0 until field.chunksY) continue
                            for (dx in -1..1) {
                                val nx = cx + dx
                                if (nx !in 0 until field.chunksX) continue
                                dcArr[ny * field.chunksX + nx] = true
                                anyDirty = true
                            }
                        }
                    }
                }
            }
        }

        if (!anyDirty) {
            // Lightweight terrain pointer swap with zero array cloning when no built cell was affected.
            val fKey = field.key
            val prevTerrain = field.terrain
            val prevGate = field.gateThroatMask
            val prevWide = field.wideYieldMask
            val prevCong = field.anyCongestionActive
            undo?.record {
                fields[fKey]?.let { f ->
                    f.terrain = prevTerrain
                    f.gateThroatMask = prevGate
                    f.wideYieldMask = prevWide
                    f.anyCongestionActive = prevCong
                }
            }
            field.terrain = newTerrain
            field.gateThroatMask = newGateThroat
            field.wideYieldMask = newWideYield
            field.anyCongestionActive = anyCongActive
            return
        }

        val prevLiveCostForCut = field.cost
        val prevLiveDirXForCut = field.dirX
        val prevLiveDirYForCut = field.dirY
        // Zero-clone rollback path across ALL flow-field states (`!liveValid`, `liveValid && !shadowActive`,
        // and `liveValid && shadowActive`): instead of calling `copyForRollback()` (`3.19 MB` per field on
        // `350x350`), detach any buffer triplet about to be overwritten into pooled `FloatArray`s so the
        // pre-step arrays stay 100% untouched for O(1) reference restore on rollback and return to
        // `floatBufferPool` on commit.
        if (needsFieldUndo) {
            val fKey = field.key
            val prevTerrain = field.terrain
            val prevGate = field.gateThroatMask
            val prevWide = field.wideYieldMask
            val prevCong = field.anyCongestionActive
            val prevDirtyCount = field.dirtyRebuildCount
            val prevTerrainRebuilds = field.terrainRebuildCount
            val prevCompleted = field.completed
            val prevLiveValid = field.liveValid
            val prevShadowActive = field.shadowActive
            val prevShadowMinCut = field.shadowMinCut
            val prevEffGoal = field.effectiveGoalWorld
            val prevGoalFallback = field.goalWasNearestFallback
            val prevReusedMask = field.reusedMask
            val prevHasReusedMask = field.hasReusedMask
            val prevLiveHeap = if (!prevLiveValid) field.liveHeap.copy() else null
            val prevShadowHeap = if (prevLiveValid && prevShadowActive) field.shadowHeap?.copy() else null
            val origCost = field.cost
            val origDirX = field.dirX
            val origDirY = field.dirY
            val origSCost = field.shadowCost
            val origSDirX = field.shadowDirX
            val origSDirY = field.shadowDirY
            val prevChunkDirty = field.chunkDirty.copyOf()
            val prevChunkBuilt = field.chunkBuilt.copyOf()
            val prevPenIdx = clearedPenIdx
            val prevPenOld = clearedPenOld
            val prevPenCount = clearedPenCount

            var swappedA: FloatArray = EMPTY_FLOAT_ARRAY
            var swappedB: FloatArray = EMPTY_FLOAT_ARRAY
            var swappedC: FloatArray = EMPTY_FLOAT_ARRAY
            if (!prevLiveValid) {
                swappedA = acquireFloatBuffer(field.cellCount)
                swappedB = acquireFloatBuffer(field.cellCount)
                swappedC = acquireFloatBuffer(field.cellCount)
                field.cost = swappedA
                field.dirX = swappedB
                field.dirY = swappedC
            } else if (origSCost.size == field.cellCount) {
                swappedA = acquireFloatBuffer(field.cellCount)
                swappedB = acquireFloatBuffer(field.cellCount).also { it.fill(0f) }
                swappedC = acquireFloatBuffer(field.cellCount).also { it.fill(0f) }
                field.shadowCost = swappedA
                field.shadowDirX = swappedB
                field.shadowDirY = swappedC
            }

            val rbNonNull = checkNotNull(rb)
            rbNonNull.record {
                fields[fKey]?.let { f ->
                    val postC = f.cost
                    val postDX = f.dirX
                    val postDY = f.dirY
                    val postSC = f.shadowCost
                    val postSDX = f.shadowDirX
                    val postSDY = f.shadowDirY
                    f.cost = origCost
                    f.dirX = origDirX
                    f.dirY = origDirY
                    f.shadowCost = origSCost
                    f.shadowDirX = origSDirX
                    f.shadowDirY = origSDirY
                    fun recyclePostIfDetached(arr: FloatArray) {
                        if (arr.isEmpty()) return
                        if (arr === origCost || arr === origDirX || arr === origDirY ||
                            arr === origSCost || arr === origSDirX || arr === origSDirY
                        ) return
                        recycleFloatBuffer(arr)
                    }
                    recyclePostIfDetached(postC)
                    recyclePostIfDetached(postDX)
                    recyclePostIfDetached(postDY)
                    recyclePostIfDetached(postSC)
                    recyclePostIfDetached(postSDX)
                    recyclePostIfDetached(postSDY)
                    if (prevLiveHeap != null) f.liveHeap = prevLiveHeap
                    if (prevShadowHeap != null) f.shadowHeap = prevShadowHeap
                    else if (!prevShadowActive) f.shadowHeap?.clear()
                    f.reusedMask = prevReusedMask
                    f.hasReusedMask = prevHasReusedMask
                    f.terrain = prevTerrain
                    f.gateThroatMask = prevGate
                    f.wideYieldMask = prevWide
                    f.anyCongestionActive = prevCong
                    f.dirtyRebuildCount = prevDirtyCount
                    f.terrainRebuildCount = prevTerrainRebuilds
                    f.completed = prevCompleted
                    f.liveValid = prevLiveValid
                    f.shadowActive = prevShadowActive
                    f.shadowMinCut = prevShadowMinCut
                    f.effectiveGoalWorld = prevEffGoal
                    f.goalWasNearestFallback = prevGoalFallback
                    System.arraycopy(prevChunkDirty, 0, f.chunkDirty, 0, prevChunkDirty.size)
                    System.arraycopy(prevChunkBuilt, 0, f.chunkBuilt, 0, prevChunkBuilt.size)
                    if (prevPenIdx != null && prevPenOld != null) {
                        for (k in 0 until prevPenCount) {
                            f.congestionPenalty[prevPenIdx[k]] = prevPenOld[k]
                        }
                    }
                    if (origActiveCongCells != null) {
                        if (f.activeCongestionCells.size < origActiveCongCount) {
                            f.activeCongestionCells = origActiveCongCells.copyOf()
                        } else {
                            System.arraycopy(origActiveCongCells, 0, f.activeCongestionCells, 0, origActiveCongCount)
                        }
                        f.activeCongestionCount = origActiveCongCount
                    } else if (origActiveCongCount == 0) {
                        f.activeCongestionCount = 0
                    }
                }
                recycleFloatBuffer(swappedA)
                recycleFloatBuffer(swappedB)
                recycleFloatBuffer(swappedC)
            }
            rbNonNull.onCommit {
                val cur = fields[fKey]
                fun recycleIfDetached(arr: FloatArray) {
                    if (arr.isEmpty()) return
                    if (cur != null && (arr === cur.cost || arr === cur.dirX || arr === cur.dirY ||
                            arr === cur.shadowCost || arr === cur.shadowDirX || arr === cur.shadowDirY)
                    ) return
                    recycleFloatBuffer(arr)
                }
                recycleIfDetached(origCost)
                recycleIfDetached(origDirX)
                recycleIfDetached(origDirY)
                recycleIfDetached(origSCost)
                recycleIfDetached(origSDirX)
                recycleIfDetached(origSDirY)
            }
        }
        field.terrain = newTerrain
        field.gateThroatMask = newGateThroat
        field.wideYieldMask = newWideYield
        field.anyCongestionActive = anyCongActive

        field.dirtyRebuildCount++
        field.terrainRebuildCount++
        field.completed = false

        val dirtyChunksArr = checkNotNull(dirtyChunks)
        // Mark only chunks touched by direct dirty halo as dirty so clean upstream chunks stay built.
        for (cy in 0 until field.chunksY) {
            for (cx in 0 until field.chunksX) {
                val cIdx = cy * field.chunksX + cx
                if (dirtyChunksArr[cIdx]) {
                    field.chunkDirty[cIdx] = true
                    field.chunkBuilt[cIdx] = false
                }
            }
        }

        if (!field.liveValid) {
            // Still in initial live build: preserve strictly-upstream cells via the pure monotonic cut-cost
            // invariant (or keep the entire intact wavefront when flipped cells lie strictly outside it)
            // so large-map fog reveals by vanguard units never reset an expanding wavefront back to 0%
            // and starve rear units in `pendingFlowStart`.
            val resolvedSeed = resolveSeedCell(field)
            val goalIntact = !field.goalWasNearestFallback &&
                !field.hasReusedMask &&
                resolvedSeed != null &&
                resolvedSeed.first == field.key.goalCol &&
                resolvedSeed.second == field.key.goalRow
            if (goalIntact && !anyTouchedBuilt && field.heapSize > 0) {
                if (field.cost !== prevLiveCostForCut) {
                    System.arraycopy(prevLiveCostForCut, 0, field.cost, 0, field.cellCount)
                    System.arraycopy(prevLiveDirXForCut, 0, field.dirX, 0, field.cellCount)
                    System.arraycopy(prevLiveDirYForCut, 0, field.dirY, 0, field.cellCount)
                }
                return
            }
            val canPreserveUpstream = goalIntact &&
                minAffectedCost < INF_COST_F &&
                minAffectedCost > BASE_STEP_COST * 2.5f
            if (canPreserveUpstream) {
                val cCut = max(0f, minAffectedCost - BASE_STEP_COST * 1.5f)
                val req = field.requiredRings
                val dstCost = field.cost
                val dstDirX = field.dirX
                val dstDirY = field.dirY
                val sameArr = dstCost === prevLiveCostForCut
                for (i in 0 until field.cellCount) {
                    val c = prevLiveCostForCut[i]
                    if (c < cCut && newCf.clearanceRingsAt(i) >= req) {
                        if (!sameArr) {
                            dstCost[i] = c
                            dstDirX[i] = prevLiveDirXForCut[i]
                            dstDirY[i] = prevLiveDirYForCut[i]
                        }
                    } else {
                        dstCost[i] = INF_COST_F
                        dstDirX[i] = 0f
                        dstDirY[i] = 0f
                    }
                }
                field.clearHeap()
                var pushed = 0
                for (r in 0 until h) {
                    val base = r * w
                    for (c in 0 until w) {
                        val idx = base + c
                        val own = dstCost[idx]
                        if (own >= cCut) continue
                        var frontier = false
                        for (d in 0 until 4) {
                            val nc = c + ORTHO_DX[d]
                            val nr = r + ORTHO_DY[d]
                            if (nc in 0 until w && nr in 0 until h) {
                                val nIdx = nr * w + nc
                                if (newCf.clearanceRingsAt(nIdx) >= req && dstCost[nIdx] >= INF_COST_F) {
                                    frontier = true
                                    break
                                }
                            }
                        }
                        if (frontier) {
                            field.pushHeap(idx, own)
                            pushed++
                        }
                    }
                }
                if (pushed == 0) {
                    seedGoalCells(field, intoShadow = false)
                }
                return
            }
            // Goal changed or obstacle directly touched the goal halo: restart cleanly from seeds.
            field.cost.fill(INF_COST_F)
            field.dirX.fill(0f)
            field.dirY.fill(0f)
            field.hasReusedMask = false
            field.reusedMask = EMPTY_BOOLEAN_ARRAY
            field.clearHeap()
            field.chunkDirty.fill(true)
            field.chunkBuilt.fill(false)
            seedGoalCells(field, intoShadow = false)
            return
        }

        // Shadow double-buffer pure monotonic rebuild: live buffers stay tear-free until shadow finishes and swaps atomically!
        startShadowMonotonicRebuild(field, minAffectedCost, terrainChanged = true)
    }

    /**
     * Pure monotonic cut-cost shadow rebuild theorem:
     * Every passable cell with `liveCost < effectiveCut` is mathematically invariant under all
     * cost/passability changes occurring at `>= effectiveCut` (accumulated across any overlapping
     * mid-shadow mutations via `shadowMinCut = min(shadowMinCut, cCut)`). Copying ALL strictly-upstream
     * cells into `shadowCost` (without chunk-level exclusion, so `cost == 0` goal cells are preserved
     * unconditionally even when an edit lies in the goal chunk) and seeding the shadow min-heap from
     * their frontier guarantees the exact global Eikonal fixed point with zero backfeed cycles.
     */
    private fun startShadowMonotonicRebuild(
        field: ChunkedField,
        cCut: Float,
        terrainChanged: Boolean,
    ) {
        field.ensureShadowBuffers(::acquireFloatBuffer)
        val effectiveCut = if (field.shadowActive) min(field.shadowMinCut, cCut) else cCut
        field.shadowMinCut = effectiveCut
        field.shadowActive = true
        field.completed = false
        field.clearShadowHeap()
        val w = field.width
        val h = field.height
        val cf = field.terrain.clearanceField()
        val req = field.requiredRings
        val sCost = field.shadowCost
        val lCost = field.cost
        sCost.fill(INF_COST_F)

        val effCol = floor(field.effectiveGoalWorld.x / field.tileWidth).toInt().coerceIn(0, w - 1)
        val effRow = floor(field.effectiveGoalWorld.y / field.tileHeight).toInt().coerceIn(0, h - 1)

        if (!terrainChanged) {
            // Congestion-only refresh: terrain passability and fallback seed `(effCol, effRow)` are unchanged!
            // Symmetric with normal goals: only re-seed `(effCol, effRow)` directly when `effectiveCut <= 1e-3f`;
            // otherwise preserve all strictly-upstream `liveCost < effectiveCut` cells (including the 0-cost fallback seed).
            if (effectiveCut <= 1e-3f) {
                val seedIdx = effRow * w + effCol
                if (cf.clearanceRingsAt(seedIdx) >= req) {
                    sCost[seedIdx] = 0f
                    field.pushShadowHeap(seedIdx, 0f)
                } else {
                    seedGoalCells(field, intoShadow = true)
                }
                return
            }
        } else {
            val goalInvalidated = if (!field.goalWasNearestFallback) {
                effectiveCut <= 1e-3f ||
                    cf.clearanceRings(field.key.goalCol, field.key.goalRow) < req ||
                    (field.key.sourceComponentId != 0 && cf.componentId(field.key.goalCol, field.key.goalRow, req) != field.key.sourceComponentId)
            } else {
                val resolved = resolveSeedCell(field)
                effectiveCut <= 1e-3f || resolved == null || resolved.first != effCol || resolved.second != effRow
            }
            if (goalInvalidated) {
                seedGoalCells(field, intoShadow = true)
                return
            }
        }

        // Step 1: Copy ALL strictly-upstream invariant cells (liveCost < effectiveCut and still passable)
        // while tracking the tight copied bounding box so Step 2 skips uncopied map regions on large maps.
        var copiedAny = false
        var minR = h
        var maxR = -1
        var minC = w
        var maxC = -1
        for (r in 0 until h) {
            val base = r * w
            for (c in 0 until w) {
                val idx = base + c
                val lc = lCost[idx]
                if (lc < effectiveCut && cf.clearanceRingsAt(idx) >= req) {
                    sCost[idx] = lc
                    field.shadowDirX[idx] = field.dirX[idx]
                    field.shadowDirY[idx] = field.dirY[idx]
                    copiedAny = true
                    if (r < minR) minR = r
                    if (r > maxR) maxR = r
                    if (c < minC) minC = c
                    if (c > maxC) maxC = c
                }
            }
        }

        if (!copiedAny) {
            seedGoalCells(field, intoShadow = true)
            return
        }

        // Step 2: Seed shadow heap with strictly-upstream cells bordering any uncopied passable cell.
        for (r in minR..maxR) {
            val base = r * w
            for (c in minC..maxC) {
                val idx = base + c
                val sc = sCost[idx]
                if (sc >= INF_COST_F) continue
                var touchesOpen = false
                for (d in 0 until 4) {
                    val nc = c + ORTHO_DX[d]
                    val nr = r + ORTHO_DY[d]
                    if (nc !in 0 until w || nr !in 0 until h) continue
                    val nIdx = nr * w + nc
                    if (sCost[nIdx] >= INF_COST_F && cf.clearanceRingsAt(nIdx) >= req) {
                        touchesOpen = true
                        break
                    }
                }
                if (touchesOpen) {
                    field.pushShadowHeap(idx, sc)
                }
            }
        }

        if (field.shadowHeapSize == 0) {
            // All reachable cells were strictly upstream of the changed cells -> finalize swap immediately.
            commitShadowSwap(field)
        }
    }

    private fun commitShadowSwap(field: ChunkedField) {
        val w = field.width
        val h = field.height
        val cf = field.terrain.clearanceField()
        val req = field.requiredRings
        val sCost = field.shadowCost
        val sDirX = field.shadowDirX
        val sDirY = field.shadowDirY
        // Cells strictly upstream of `shadowMinCut - (2.5 * BASE_STEP_COST + MAX_CONGESTION_PENALTY + WIDE_CORRIDOR_YIELD_SURCHARGE)`
        // kept their exact copied `shadowDirX/Y` and cannot be adjacent to any cell whose cost changed during the rebuild.
        val gradGuardMargin = BASE_STEP_COST * 2.5f + MAX_CONGESTION_PENALTY.toFloat() + WIDE_CORRIDOR_YIELD_SURCHARGE
        val minDirtyGradCost = if (field.shadowMinCut < INF_COST_F && field.shadowMinCut > gradGuardMargin) {
            field.shadowMinCut - gradGuardMargin
        } else {
            -1f
        }
        for (r in 0 until h) {
            val base = r * w
            for (c in 0 until w) {
                val idx = base + c
                val sc = sCost[idx]
                if (sc < INF_COST_F) {
                    if (sc >= minDirtyGradCost && cf.clearanceRingsAt(idx) >= req) {
                        recomputeCellGradientOn(field, c, r, sCost, sDirX, sDirY)
                    } else if (cf.clearanceRingsAt(idx) < req) {
                        sDirX[idx] = 0f
                        sDirY[idx] = 0f
                    }
                } else {
                    if (sDirX[idx] != 0f) sDirX[idx] = 0f
                    if (sDirY[idx] != 0f) sDirY[idx] = 0f
                }
            }
        }
        val tmpCost = field.cost; field.cost = field.shadowCost; field.shadowCost = tmpCost
        val tmpDx = field.dirX; field.dirX = field.shadowDirX; field.shadowDirX = tmpDx
        val tmpDy = field.dirY; field.dirY = field.shadowDirY; field.shadowDirY = tmpDy
        field.liveValid = true
        field.shadowActive = false
        field.shadowMinCut = INF_COST_F
        field.completed = true
        field.chunkDirty.fill(false)
        field.chunkBuilt.fill(true)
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

    override fun sampleGuidance(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        fallbackAim: Position,
        finalPoint: Boolean,
        executionStep: Long,
    ): NavigationGuidance.Sample {
        val lm = unit.landingMember
        if (!host.trafficSeparationEnabled || lm == null || lm.claimed != null) {
            return WaypointRouteAdapter.sampleGuidance(host, unit, terrain, fallbackAim, finalPoint, executionStep)
        }
        val field = fieldForUnit(unit, terrain)
            ?: return WaypointRouteAdapter.sampleGuidance(host, unit, terrain, fallbackAim, finalPoint, executionStep)

        val w = field.width
        val h = field.height
        val tw = terrain.tileWidth.toDouble()
        val th = terrain.tileHeight.toDouble()
        val minTile = min(tw, th)
        val unitRadius = max(1.0, flowPassabilityRadius(unit, terrain.tileWidth, terrain.tileHeight))
        val col = floor(unit.position.x / tw).toInt().coerceIn(0, w - 1)
        val row = floor(unit.position.y / th).toInt().coerceIn(0, h - 1)
        var idx = row * w + col
        var cellCost = field.cost[idx]
        var snappedFromShoulder = false
        if (cellCost >= INF_COST_F) {
            var bestIdx = -1
            var bestCost = INF_COST_F
            for (ring in 1..3) {
                for (dy in -ring..ring) {
                    val nr = row + dy
                    if (nr !in 0 until h) continue
                    for (dx in -ring..ring) {
                        if (abs(dx) != ring && abs(dy) != ring) continue
                        val nc = col + dx
                        if (nc !in 0 until w) continue
                        val nIdx = nr * w + nc
                        val ncCost = field.cost[nIdx]
                        if (ncCost < bestCost && PlanningSegmentClearance.gridLineUnblocked(terrain, col, row, nc, nr)) {
                            bestCost = ncCost
                            bestIdx = nIdx
                        }
                    }
                }
                if (bestIdx >= 0) break
            }
            if (bestIdx < 0) {
                return WaypointRouteAdapter.sampleGuidance(host, unit, terrain, fallbackAim, finalPoint, executionStep)
            }
            idx = bestIdx
            cellCost = bestCost
            snappedFromShoulder = true
        }

        // 2x2 bilinear smooth negative gradient across passable neighbor cell centers
        val cf = terrain.clearanceField()
        val reqR = field.requiredRings
        var vx = 0.0
        var vy = 0.0
        val bilinear = if (snappedFromShoulder) null else sampleBilinearGradient(field, cf, reqR, unit.position.x, unit.position.y)
        if (bilinear != null) {
            vx = bilinear.x
            vy = bilinear.y
        } else if (snappedFromShoulder) {
            // Unit's wide hull was nudged onto a sub-band wall-shoulder tile (rings < requiredRings):
            // blend an inward pull toward the nearest band-valid interior cell center with its downstream
            // flow gradient so heavy units never scrape flat along a gate wall shoulder.
            val vcX = (idx % w + 0.5) * tw - unit.position.x
            val vcY = (idx / w + 0.5) * th - unit.position.y
            val vcLen = hypot(vcX, vcY)
            val fx = field.dirX[idx].toDouble()
            val fy = field.dirY[idx].toDouble()
            val fLen = hypot(fx, fy)
            val pullX = if (vcLen > 1e-4) vcX / vcLen else 0.0
            val pullY = if (vcLen > 1e-4) vcY / vcLen else 0.0
            val flowX = if (fLen > 1e-4) fx / fLen else 0.0
            val flowY = if (fLen > 1e-4) fy / fLen else 0.0
            vx = pullX * 0.65 + flowX * 0.35
            vy = pullY * 0.65 + flowY * 0.35
            val len = hypot(vx, vy)
            if (len > 1e-4) {
                vx /= len; vy /= len
            } else {
                return WaypointRouteAdapter.sampleGuidance(host, unit, terrain, fallbackAim, finalPoint)
            }
        } else {
            vx = field.dirX[idx].toDouble()
            vy = field.dirY[idx].toDouble()
            val len = hypot(vx, vy)
            if (len > 1e-4) {
                vx /= len; vy /= len
            } else {
                val gdx = field.effectiveGoalWorld.x - unit.position.x
                val gdy = field.effectiveGoalWorld.y - unit.position.y
                val gd = hypot(gdx, gdy)
                if (cellCost <= 40f && gd > 1e-4) {
                    vx = gdx / gd; vy = gdy / gd
                } else {
                    return WaypointRouteAdapter.sampleGuidance(host, unit, terrain, fallbackAim, finalPoint)
                }
            }
        }

        val remainingWorld = (cellCost / BASE_STEP_COST) * minTile
        val goalDx0 = field.effectiveGoalWorld.x - unit.position.x
        val goalDy0 = field.effectiveGoalWorld.y - unit.position.y
        val goalDist = hypot(goalDx0, goalDy0)
        val terrainHull = UnitLocomotion.terrainHull(unit, terrain)
        val routeR = host.routeRadius(unit)

        // Direct-to-goal shortcut: MUST pass BOTH true hull clearance AND zero toll-gate crossing!
        // Exact Eikonal geodesic lower-bound short-circuit: subtract own-cell congestion/yield surcharge
        // (since `segmentClearAndTollFree` allows exiting the unit's own current cell onto a toll-free chord).
        val ownCellExtraWorld = ((field.congestionPenalty[idx].toDouble() +
            if (field.key.smallYieldsWideCorridor && field.wideYieldMask[idx]) WIDE_CORRIDOR_YIELD_SURCHARGE.toDouble() else 0.0) /
            BASE_STEP_COST) * minTile
        val directGoalClear = (remainingWorld - ownCellExtraWorld) <= goalDist * 1.25 + minTile * 3.0 &&
            segmentClearAndTollFree(
                terrain, field, terrainHull, unit.position, field.effectiveGoalWorld, routeR, unitRadius,
            )
        val safeAim = if (directGoalClear) {
            val gdx = field.effectiveGoalWorld.x - unit.position.x
            val gdy = field.effectiveGoalWorld.y - unit.position.y
            val gd = hypot(gdx, gdy)
            if (gd > 1e-4) {
                vx = gdx / gd; vy = gdy / gd
            }
            field.effectiveGoalWorld
        } else {
            // 1-tile narrow-gate centerline alignment within 1-2 tiles upstream or inside a pinhole
            val pinholeAim = alignSingleTilePinholeAim(field, terrain, unit.position, col, row, unitRadius)
            if (pinholeAim != null) {
                val pdx = pinholeAim.x - unit.position.x
                val pdy = pinholeAim.y - unit.position.y
                val pd = hypot(pdx, pdy)
                if (pd > 1e-4) {
                    vx = pdx / pd; vy = pdy / pd
                }
                pinholeAim
            } else {
                // Smooth forward aim along the 2x2 bilinear Eikonal gradient (keeps wide gates transversely uniform
                // and open fields smooth without 8-neighbor cell quantization), verified for full hull clearance
                // (toll-skipping is already blocked on directGoalClear; flow-aligned traffic inside a tolled wide
                // gate retains full bilinear smoothness); falls back to steepest-descent clear cell center near sharp corners.
                val mapW = w * tw
                val mapH = h * th
                val lookDist = min(remainingWorld.coerceAtLeast(minTile * 0.9), minTile * 2.2)
                val gradAim = Position(
                    (unit.position.x + vx * lookDist).coerceIn(unitRadius, mapW - unitRadius),
                    (unit.position.y + vy * lookDist).coerceIn(unitRadius, mapH - unitRadius),
                )
                if (segmentClearWithHull(terrain, terrainHull, unit.position, gradAim, routeR, unitRadius)) {
                    gradAim
                } else if (snappedFromShoulder) {
                    val validCenter = Position((idx % w + 0.5) * tw, (idx / w + 0.5) * th)
                    val cdx = validCenter.x - unit.position.x
                    val cdy = validCenter.y - unit.position.y
                    val cd = hypot(cdx, cdy)
                    if (cd > 1e-4) {
                        vx = cdx / cd; vy = cdy / cd
                    }
                    validCenter
                } else {
                    val descentAim = walkSteepestDescentAim(field, terrain, terrainHull, unit.position, idx, cellCost, routeR, unitRadius)
                    if (descentAim != null) {
                        val adx = descentAim.x - unit.position.x
                        val ady = descentAim.y - unit.position.y
                        val ad = hypot(adx, ady)
                        if (ad > 1e-4) {
                            vx = adx / ad; vy = ady / ad
                        }
                        descentAim
                    } else {
                        val ownCenter = Position((idx % w + 0.5) * tw, (idx / w + 0.5) * th)
                        val odx = ownCenter.x - unit.position.x
                        val ody = ownCenter.y - unit.position.y
                        val od = hypot(odx, ody)
                        if (od > 1.5 && segmentClearWithHull(terrain, terrainHull, unit.position, ownCenter, routeR, unitRadius)) {
                            vx = odx / od
                            vy = ody / od
                            ownCenter
                        } else {
                            fallbackAim
                        }
                    }
                }
            }
        }

        val clearRings = cf.clearanceRings(col, row)
        val clearWorld = if (clearRings <= 0) 0.0 else (clearRings * 2.0 - 1.0) * minTile

        return NavigationGuidance.Sample(
            aimPosition = safeAim,
            dirX = vx,
            dirY = vy,
            remainingDistance = remainingWorld,
            corridorClearanceWorld = clearWorld,
            finalApproach = directGoalClear && goalDist <= minTile,
            fromFlowField = true,
        )
    }

    override fun sampleGeodesicDistance(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        at: Position,
        goal: Position,
    ): Double {
        val field = fieldForUnit(unit, terrain) ?: return hypot(goal.x - at.x, goal.y - at.y)
        if (!field.liveValid || field.terrain !== terrain) return hypot(goal.x - at.x, goal.y - at.y)
        val w = field.width
        val h = field.height
        val col = floor(at.x / field.tileWidth).toInt().coerceIn(0, w - 1)
        val row = floor(at.y / field.tileHeight).toInt().coerceIn(0, h - 1)
        val c = field.cost[row * w + col]
        if (c >= INF_COST_F) return hypot(goal.x - at.x, goal.y - at.y)
        val minTile = min(field.tileWidth, field.tileHeight).toDouble()
        return (c.toDouble() / BASE_STEP_COST.toDouble()) * minTile
    }

    override fun sampleFlowDirection(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        goal: Position,
    ): Pair<Double, Double>? {
        val field = fieldForUnit(unit, terrain) ?: return null
        if (!field.liveValid || field.terrain !== terrain) return null
        val w = field.width
        val h = field.height
        val col = floor(unit.position.x / field.tileWidth).toInt().coerceIn(0, w - 1)
        val row = floor(unit.position.y / field.tileHeight).toInt().coerceIn(0, h - 1)
        val idx = row * w + col
        val cf = terrain.clearanceField()
        val bilinear = sampleBilinearGradient(field, cf, field.requiredRings, unit.position.x, unit.position.y)
        if (bilinear != null) return bilinear.x to bilinear.y
        val fx = field.dirX[idx].toDouble()
        val fy = field.dirY[idx].toDouble()
        val mag = hypot(fx, fy)
        return if (mag > 1e-4) (fx / mag) to (fy / mag) else null
    }

    /**
     * 2x2 bilinear interpolation of cell-center negative Eikonal gradients over passable cells only.
     * Blocked or out-of-band cells carry weight 0 so gradients never pull units into rock corners.
     */
    private fun sampleBilinearGradient(
        field: ChunkedField,
        cf: TerrainClearanceField,
        reqRings: Int,
        wx: Double,
        wy: Double,
    ): Position? {
        val w = field.width
        val h = field.height
        val gx = wx / field.tileWidth.toDouble() - 0.5
        val gy = wy / field.tileHeight.toDouble() - 0.5
        val c0 = floor(gx).toInt()
        val r0 = floor(gy).toInt()
        val fx = (gx - c0).coerceIn(0.0, 1.0)
        val fy = (gy - r0).coerceIn(0.0, 1.0)

        var sx = 0.0
        var sy = 0.0
        var wSum = 0.0
        for (dr in 0..1) {
            val r = r0 + dr
            if (r !in 0 until h) continue
            val wy0 = if (dr == 0) 1.0 - fy else fy
            val base = r * w
            for (dc in 0..1) {
                val c = c0 + dc
                if (c !in 0 until w) continue
                val nIdx = base + c
                if (cf.clearanceRingsAt(nIdx) < reqRings || field.cost[nIdx] >= INF_COST_F) continue
                val dx = field.dirX[nIdx].toDouble()
                val dy = field.dirY[nIdx].toDouble()
                if (dx == 0.0 && dy == 0.0) continue
                val wt = (if (dc == 0) 1.0 - fx else fx) * wy0
                if (wt > 0.0) {
                    sx += dx * wt
                    sy += dy * wt
                    wSum += wt
                }
            }
        }
        if (wSum <= 1e-6) return null
        val mag = hypot(sx, sy)
        // Guard against watershed ridges where opposing neighbor cells point toward different gates
        // and cancel each other out (`mag / wSum < 0.45`): fall back to nearest cell's non-canceling gradient.
        if (mag <= 0.45 * wSum) return null
        return Position(sx / mag, sy / mag)
    }

    /**
     * 1-tile narrow-gate centerline axis alignment:
     * When the unit's current cell or its 1..2 downstream steepest-descent cells pass through a 1-tile
     * pinhole (`reqRings == 1`), smoothly aligns the unit onto the gate centerline axis before/through
     * the jambs so circular hulls never clip corners or arch across the entrance.
     */
    private fun alignSingleTilePinholeAim(
        field: ChunkedField,
        terrain: PlanningTerrain,
        pos: Position,
        startCol: Int,
        startRow: Int,
        unitRadius: Double,
    ): Position? {
        if (field.requiredRings > 1) return null
        val w = field.width
        val h = field.height
        val cf = terrain.clearanceField()
        // A 1-tile pinhole always has clearanceRings == 1; 2 orthogonal steps reduce clearanceRings by at most 2,
        // so any open-space cell with clearanceRings > 3 is mathematically guaranteed to have no pinhole within 2 hops.
        if (cf.clearanceRingsAt(startRow * w + startCol) > 3) return null
        val tw = terrain.tileWidth.toDouble()
        val th = terrain.tileHeight.toDouble()

        // Walk up to 2 orthogonal steepest-descent steps to detect an imminent or current 1-tile pinhole.
        var curC = startCol
        var curR = startRow
        var pinC = -1
        var pinR = -1
        var pinAxis = 0 // 1 = horizontal passage (walls up/down), 2 = vertical passage (walls left/right)
        var pinDir = 0  // +1 or -1 along passage axis

        for (step in 0..2) {
            val axis = singleTilePinholeAxis(terrain, curC, curR)
            if (axis != 0) {
                pinC = curC
                pinR = curR
                pinAxis = axis
                // Determine travel sign along the pinhole axis from potential drop
                pinDir = if (axis == 1) {
                    val leftC = if (curC > 0) field.cost[curR * w + curC - 1] else INF_COST_F
                    val rightC = if (curC + 1 < w) field.cost[curR * w + curC + 1] else INF_COST_F
                    if (rightC <= leftC) +1 else -1
                } else {
                    val upC = if (curR > 0) field.cost[(curR - 1) * w + curC] else INF_COST_F
                    val downC = if (curR + 1 < h) field.cost[(curR + 1) * w + curC] else INF_COST_F
                    if (downC <= upC) +1 else -1
                }
                break
            }
            // Advance 1 step to steepest lower-cost orthogonal neighbor
            val curCost = field.cost[curR * w + curC]
            var nextC = -1
            var nextR = -1
            var bestCost = curCost
            for (d in 0 until 4) {
                val nc = curC + ORTHO_DX[d]
                val nr = curR + ORTHO_DY[d]
                if (nc !in 0 until w || nr !in 0 until h) continue
                val nIdx = nr * w + nc
                if (cf.clearanceRingsAt(nIdx) < 1) continue
                val c = field.cost[nIdx]
                if (c < bestCost) {
                    bestCost = c
                    nextC = nc
                    nextR = nr
                }
            }
            if (nextC < 0) break
            curC = nextC
            curR = nextR
        }
        if (pinAxis == 0) return null

        val latSlack = max(1.5, min(tw, th) * 0.5 - unitRadius - 1.25)
        val funnelBand = min(tw, th) * 0.36
        if (pinAxis == 1) {
            // Horizontal 1-tile gate (walls above/below): centerline is Y = (pinR + 0.5) * th
            val axisY = (pinR + 0.5) * th
            val gateEntryX = if (pinDir > 0) pinC * tw else (pinC + 1) * tw
            val distBeforeEntry = (gateEntryX - pos.x) * pinDir
            val latErr = abs(pos.y - axisY)
            return when {
                // Pressing against the jamb cheek right beside the opening: slide purely tangentially onto centerline!
                distBeforeEntry in -2.0..(unitRadius + 5.0) && latErr > latSlack -> {
                    val safeX = (gateEntryX - pinDir * (unitRadius + 3.5)).coerceIn(unitRadius, w * tw - unitRadius)
                    Position(safeX, axisY)
                }
                // Well off-axis upstream: curve smoothly toward an approach point ahead of the opening without
                // forcing two cars onto the same dead-stop dot right in front of the jamb.
                distBeforeEntry > unitRadius + 5.0 && latErr > funnelBand -> {
                    val leadX = (gateEntryX - pinDir * max(tw * 0.65, min(distBeforeEntry * 0.45, tw * 1.1)))
                        .coerceIn(unitRadius, w * tw - unitRadius)
                    Position(leadX, axisY)
                }
                else -> {
                    // Within funnel band or already inside pinhole: drive straight along centerline through exit!
                    var exitC = pinC
                    while (exitC + pinDir in 0 until w && singleTilePinholeAxis(terrain, exitC + pinDir, pinR) == 1) {
                        exitC += pinDir
                    }
                    val aimX = ((exitC + 0.5 + pinDir * 1.15) * tw).coerceIn(unitRadius, w * tw - unitRadius)
                    Position(aimX, axisY)
                }
            }
        } else {
            // Vertical 1-tile gate (walls left/right): centerline is X = (pinC + 0.5) * tw
            val axisX = (pinC + 0.5) * tw
            val gateEntryY = if (pinDir > 0) pinR * th else (pinR + 1) * th
            val distBeforeEntry = (gateEntryY - pos.y) * pinDir
            val latErr = abs(pos.x - axisX)
            return when {
                distBeforeEntry in -2.0..(unitRadius + 5.0) && latErr > latSlack -> {
                    val safeY = (gateEntryY - pinDir * (unitRadius + 3.5)).coerceIn(unitRadius, h * th - unitRadius)
                    Position(axisX, safeY)
                }
                distBeforeEntry > unitRadius + 5.0 && latErr > funnelBand -> {
                    val leadY = (gateEntryY - pinDir * max(th * 0.65, min(distBeforeEntry * 0.45, th * 1.1)))
                        .coerceIn(unitRadius, h * th - unitRadius)
                    Position(axisX, leadY)
                }
                else -> {
                    var exitR = pinR
                    while (exitR + pinDir in 0 until h && singleTilePinholeAxis(terrain, pinC, exitR + pinDir) == 2) {
                        exitR += pinDir
                    }
                    val aimY = ((exitR + 0.5 + pinDir * 1.15) * th).coerceIn(unitRadius, h * th - unitRadius)
                    Position(axisX, aimY)
                }
            }
        }
    }

    private fun walkSteepestDescentAim(
        field: ChunkedField,
        terrain: PlanningTerrain,
        terrainHull: MovementCollisionShape?,
        pos: Position,
        startIdx: Int,
        startCost: Float,
        routeR: Double,
        unitRadius: Double,
    ): Position? {
        val w = field.width
        val h = field.height
        val cf = terrain.clearanceField()
        val reqR = field.requiredRings
        var curC = startIdx % w
        var curR = startIdx / w
        var curCost = startCost
        var bestClear: Position? = null
        var firstHop: Position? = null
        for (hop in 0 until 4) {
            var nextC = -1
            var nextR = -1
            var nextCost = curCost
            for (d in 0 until 8) {
                val nc = curC + DX[d]
                val nr = curR + DY[d]
                if (nc !in 0 until w || nr !in 0 until h) continue
                val nIdx = nr * w + nc
                if (cf.clearanceRingsAt(nIdx) < reqR) continue
                if (d >= 4 && (cf.clearanceRingsAt(curR * w + nc) < reqR ||
                        cf.clearanceRingsAt(nr * w + curC) < reqR)
                ) continue
                val c = field.cost[nIdx]
                if (c < nextCost) {
                    nextCost = c
                    nextC = nc
                    nextR = nr
                }
            }
            if (nextC < 0) break
            curC = nextC
            curR = nextR
            curCost = nextCost
            val center = Position((curC + 0.5) * terrain.tileWidth, (curR + 0.5) * terrain.tileHeight)
            if (hop == 0) firstHop = center
            val clear = segmentClearWithHull(terrain, terrainHull, pos, center, routeR, unitRadius)
            if (clear) {
                bestClear = center
            } else if (bestClear != null) {
                break
            }
            if (singleTilePinholeAxis(terrain, curC, curR) != 0 && clear) break
        }
        return bestClear ?: firstHop?.takeIf { segmentClearWithHull(terrain, terrainHull, pos, it, routeR, unitRadius) }
    }

    private fun segmentClearWithHull(
        terrain: PlanningTerrain,
        terrainHull: MovementCollisionShape?,
        from: Position,
        to: Position,
        routeR: Double,
        terrainR: Double,
    ): Boolean = PlanningSegmentClearance.allowsHull(
        terrain = terrain,
        hullGrid = null,
        terrainHull = terrainHull,
        from = from,
        to = to,
        heading = 0.0,
        boundaryRadius = routeR,
        terrainRadius = terrainR,
    )

    /**
     * Verifies both true hull-width terrain clearance AND that the chord does not evade toll-gated
     * cells (active congestion penalty or mixed wide-corridor yield cells).
     */
    private fun segmentClearAndTollFree(
        terrain: PlanningTerrain,
        field: ChunkedField,
        terrainHull: MovementCollisionShape?,
        from: Position,
        to: Position,
        routeR: Double,
        terrainR: Double,
        allowOwnCellToll: Boolean = false,
    ): Boolean {
        if (!segmentClearWithHull(terrain, terrainHull, from, to, routeR, terrainR)) return false
        val checkToll = field.anyCongestionActive || field.key.smallYieldsWideCorridor
        if (!checkToll) return true

        val w = field.width
        val h = field.height
        val tw = terrain.tileWidth.toDouble()
        val th = terrain.tileHeight.toDouble()
        val dx = to.x - from.x
        val dy = to.y - from.y
        val dist = hypot(dx, dy)
        val stepLen = min(tw, th) * 0.45
        val steps = ceil(dist / stepLen).toInt().coerceAtLeast(1)
        val startCol = floor(from.x / tw).toInt().coerceIn(0, w - 1)
        val startRow = floor(from.y / th).toInt().coerceIn(0, h - 1)
        val startIdx = startRow * w + startCol
        val checkYield = field.key.smallYieldsWideCorridor
        for (i in 1..steps) {
            val t = i.toDouble() / steps.toDouble()
            val c = floor((from.x + dx * t) / tw).toInt().coerceIn(0, w - 1)
            val r = floor((from.y + dy * t) / th).toInt().coerceIn(0, h - 1)
            val idx = r * w + c
            if (allowOwnCellToll && idx == startIdx) continue
            if (field.congestionPenalty[idx] > 0) return false
            if (checkYield && field.wideYieldMask[idx]) return false
        }
        return true
    }

    private fun resolveSeedCell(field: ChunkedField): Pair<Int, Int>? {
        val w = field.width
        val h = field.height
        val cf = field.terrain.clearanceField()
        val goalCol = field.key.goalCol
        val goalRow = field.key.goalRow
        val req = field.requiredRings
        val srcComp = field.key.sourceComponentId
        val goalPassable = cf.clearanceRings(goalCol, goalRow) >= req
        if (goalPassable && (srcComp == 0 || cf.componentId(goalCol, goalRow, req) == srcComp)) {
            return goalCol to goalRow
        }
        // Guardrail 3 (SPEC §4.3.3): When `srcComp != 0` lies inside a known-enclosed island with zero
        // unexplored fog boundary gaps and the group click targets unexplored black fog, return `null`
        // (unseeded completed field) so `pendingFlowStart` / `isUnreachableInCompletedField` immediately
        // emits `path-unreachable` instead of coast-rushing toward the nearest shoreline.
        if (srcComp != 0 && field.terrain.isUnknownCell(goalCol, goalRow) &&
            !cf.bandComponentTouchesUnknown(req, srcComp, field.terrain.fogState)
        ) {
            return null
        }
        var bestDistSq = Double.POSITIVE_INFINITY
        var bestCol = -1
        var bestRow = -1
        for (r in 0 until h) {
            val base = r * w
            val wy = (r + 0.5) * field.tileHeight
            val dy = wy - field.goalWorld.y
            val dy2 = dy * dy
            if (dy2 > bestDistSq) continue
            for (c in 0 until w) {
                val idx = base + c
                if (cf.clearanceRingsAt(idx) < req) continue
                if (srcComp != 0 && cf.componentId(c, r, req) != srcComp) continue
                val wx = (c + 0.5) * field.tileWidth
                val dx = wx - field.goalWorld.x
                val d2 = dx * dx + dy2
                if (d2 < bestDistSq) {
                    bestDistSq = d2
                    bestCol = c
                    bestRow = r
                }
            }
        }
        return if (bestCol >= 0) bestCol to bestRow else null
    }

    private fun seedGoalCells(field: ChunkedField, intoShadow: Boolean) {
        val w = field.width
        val costArr = if (intoShadow) field.shadowCost else field.cost

        fun seed(idx: Int, c: Float) {
            if (c < costArr[idx]) {
                costArr[idx] = c
                if (intoShadow) field.pushShadowHeap(idx, c) else field.pushHeap(idx, c)
            }
        }

        val resolved = resolveSeedCell(field) ?: run {
            if (intoShadow) {
                commitShadowSwap(field)
            } else {
                field.liveValid = true
                field.completed = true
            }
            return
        }
        val (seedCol, seedRow) = resolved
        if (seedCol == field.key.goalCol && seedRow == field.key.goalRow) {
            field.effectiveGoalWorld = field.goalWorld
            field.goalWasNearestFallback = false
            seed(seedRow * w + seedCol, 0f)
            return
        }

        // Seed ONLY the single unique nearest-reachable cell matching effectiveGoalWorld so all
        // units converge cleanly around one consistent boundary target instead of splitting across
        // equidistant rock corners.
        field.effectiveGoalWorld = Position((seedCol + 0.5) * field.tileWidth, (seedRow + 0.5) * field.tileHeight)
        field.goalWasNearestFallback = true
        seed(seedRow * w + seedCol, 0f)
    }

    private fun cellSlowness(field: ChunkedField, idx: Int): Float {
        var f = BASE_STEP_COST
        if (field.key.smallYieldsWideCorridor && field.wideYieldMask[idx]) {
            f += WIDE_CORRIDOR_YIELD_SURCHARGE
        }
        f += field.congestionPenalty[idx].toFloat()
        return f
    }

    /**
     * Exact 2D orthogonal upwind Eikonal quadratic update:
     * `max(u - ux, 0)^2 + max(u - uy, 0)^2 = f^2` with `f >= 10f > 0`.
     * Guaranteed strictly greater than `min(ux, uy)`, preserving Fast Marching monotonicity.
     */
    private fun solveEikonal(ux: Float, uy: Float, f: Float): Float {
        val lo = min(ux, uy)
        if (lo >= INF_COST_F) return INF_COST_F
        val hi = max(ux, uy)
        if (hi >= INF_COST_F || hi - lo >= f) {
            return lo + f
        }
        val diff = hi - lo
        val disc = max(0f, 2f * f * f - diff * diff)
        return 0.5f * (lo + hi + sqrt(disc))
    }

    private fun expandLiveWavefront(field: ChunkedField, maxExpansions: Int): Int {
        val w = field.width
        val h = field.height
        val cf = field.terrain.clearanceField()
        val reqRings = field.requiredRings
        val costArr = field.cost
        val hasReused = field.hasReusedMask
        val reusedMask = field.reusedMask
        var expanded = 0
        var pops = 0
        val maxPops = maxExpansions * 4

        while (expanded < maxExpansions && pops < maxPops && field.heapSize > 0) {
            pops++
            val poppedKey = field.peekHeapKey()
            val cell = field.popHeapCell()
            val curCost = costArr[cell]
            if (poppedKey > curCost + 1e-4f || curCost >= INF_COST_F) continue
            val col = cell % w
            val row = cell / w
            expanded++
            field.totalExpansions++

            val chunkIdx = (row / CHUNK_SIZE) * field.chunksX + (col / CHUNK_SIZE)
            field.chunkBuilt[chunkIdx] = true
            field.chunkDirty[chunkIdx] = false

            for (d in 0 until 4) {
                val nc = col + ORTHO_DX[d]
                val nr = row + ORTHO_DY[d]
                if (nc !in 0 until w || nr !in 0 until h) continue
                val nIdx = nr * w + nc
                if (cf.clearanceRingsAt(nIdx) < reqRings) continue
                if (hasReused && reusedMask[nIdx]) continue
                val ux = min(
                    if (nc > 0 && cf.clearanceRingsAt(nIdx - 1) >= reqRings && (!hasReused || !reusedMask[nIdx - 1])) costArr[nIdx - 1] else INF_COST_F,
                    if (nc + 1 < w && cf.clearanceRingsAt(nIdx + 1) >= reqRings && (!hasReused || !reusedMask[nIdx + 1])) costArr[nIdx + 1] else INF_COST_F,
                )
                val uy = min(
                    if (nr > 0 && cf.clearanceRingsAt(nIdx - w) >= reqRings && (!hasReused || !reusedMask[nIdx - w])) costArr[nIdx - w] else INF_COST_F,
                    if (nr + 1 < h && cf.clearanceRingsAt(nIdx + w) >= reqRings && (!hasReused || !reusedMask[nIdx + w])) costArr[nIdx + w] else INF_COST_F,
                )
                val nextCost = solveEikonal(ux, uy, cellSlowness(field, nIdx))
                if (nextCost + 1e-3f < costArr[nIdx]) {
                    costArr[nIdx] = nextCost
                    field.pushHeap(nIdx, nextCost)
                }
            }
            recomputeCellGradientOn(field, col, row, costArr, field.dirX, field.dirY)
        }
        if (field.heapSize == 0) {
            if (hasReused) {
                // Smoothly align reused-chunk boundary cells downhill into the freshly expanded halo.
                for (r in 0 until h) {
                    val base = r * w
                    for (c in 0 until w) {
                        val idx = base + c
                        if (!reusedMask[idx] || costArr[idx] >= INF_COST_F) continue
                        val bordersNew =
                            (c > 0 && !reusedMask[idx - 1]) ||
                            (c + 1 < w && !reusedMask[idx + 1]) ||
                            (r > 0 && !reusedMask[idx - w]) ||
                            (r + 1 < h && !reusedMask[idx + w])
                        if (bordersNew) {
                            recomputeCellGradientOn(field, c, r, costArr, field.dirX, field.dirY)
                        }
                    }
                }
                field.hasReusedMask = false
                field.reusedMask = EMPTY_BOOLEAN_ARRAY
            }
            field.liveValid = true
            field.completed = true
        }
        return expanded
    }

    private fun expandLiveWavefrontDeltaUndo(field: ChunkedField, maxExpansions: Int, rb: PathSearchRollback): Int {
        // Rare completion with reusedMask cleanup falls back to full backup for exactness.
        if (field.hasReusedMask) {
            recordFieldMutation(field.key)
            return expandLiveWavefront(field, maxExpansions)
        }
        val w = field.width
        val h = field.height
        val cf = field.terrain.clearanceField()
        val reqRings = field.requiredRings
        val costArr = field.cost
        val dirXArr = field.dirX
        val dirYArr = field.dirY
        val prevHeap = field.liveHeap.copy()
        val prevCompleted = field.completed
        val prevLiveValid = field.liveValid
        val prevTotalExpansions = field.totalExpansions
        val prevChunkBuilt = field.chunkBuilt.copyOf()
        val prevChunkDirty = field.chunkDirty.copyOf()

        var costCap = min(maxExpansions * 2, 1024).coerceAtLeast(64)
        var costIdxLog = IntArray(costCap)
        var costOldLog = FloatArray(costCap)
        var costLogCount = 0

        var gradCap = min(maxExpansions, 512).coerceAtLeast(64)
        var gradIdxLog = IntArray(gradCap)
        var gradOldDxLog = FloatArray(gradCap)
        var gradOldDyLog = FloatArray(gradCap)
        var gradLogCount = 0

        var expanded = 0
        var pops = 0
        val maxPops = maxExpansions * 4
        while (expanded < maxExpansions && pops < maxPops && field.heapSize > 0) {
            pops++
            val poppedKey = field.peekHeapKey()
            val cell = field.popHeapCell()
            val curCost = costArr[cell]
            if (poppedKey > curCost + 1e-4f || curCost >= INF_COST_F) continue
            val col = cell % w
            val row = cell / w
            expanded++
            field.totalExpansions++

            val chunkIdx = (row / CHUNK_SIZE) * field.chunksX + (col / CHUNK_SIZE)
            field.chunkBuilt[chunkIdx] = true
            field.chunkDirty[chunkIdx] = false

            for (d in 0 until 4) {
                val nc = col + ORTHO_DX[d]
                val nr = row + ORTHO_DY[d]
                if (nc !in 0 until w || nr !in 0 until h) continue
                val nIdx = nr * w + nc
                if (cf.clearanceRingsAt(nIdx) < reqRings) continue
                val ux = min(
                    if (nc > 0 && cf.clearanceRingsAt(nIdx - 1) >= reqRings) costArr[nIdx - 1] else INF_COST_F,
                    if (nc + 1 < w && cf.clearanceRingsAt(nIdx + 1) >= reqRings) costArr[nIdx + 1] else INF_COST_F,
                )
                val uy = min(
                    if (nr > 0 && cf.clearanceRingsAt(nIdx - w) >= reqRings) costArr[nIdx - w] else INF_COST_F,
                    if (nr + 1 < h && cf.clearanceRingsAt(nIdx + w) >= reqRings) costArr[nIdx + w] else INF_COST_F,
                )
                val nextCost = solveEikonal(ux, uy, cellSlowness(field, nIdx))
                if (nextCost + 1e-3f < costArr[nIdx]) {
                    if (costLogCount == costCap) {
                        costCap = costCap shl 1
                        costIdxLog = costIdxLog.copyOf(costCap)
                        costOldLog = costOldLog.copyOf(costCap)
                    }
                    costIdxLog[costLogCount] = nIdx
                    costOldLog[costLogCount] = costArr[nIdx]
                    costLogCount++
                    costArr[nIdx] = nextCost
                    field.pushHeap(nIdx, nextCost)
                }
            }
            if (gradLogCount == gradCap) {
                gradCap = gradCap shl 1
                gradIdxLog = gradIdxLog.copyOf(gradCap)
                gradOldDxLog = gradOldDxLog.copyOf(gradCap)
                gradOldDyLog = gradOldDyLog.copyOf(gradCap)
            }
            gradIdxLog[gradLogCount] = cell
            gradOldDxLog[gradLogCount] = dirXArr[cell]
            gradOldDyLog[gradLogCount] = dirYArr[cell]
            gradLogCount++
            recomputeCellGradientOn(field, col, row, costArr, dirXArr, dirYArr)
        }
        if (field.heapSize == 0) {
            field.liveValid = true
            field.completed = true
        }
        val fKey = field.key
        val finalCostCount = costLogCount
        val finalGradCount = gradLogCount
        val finalCostIdx = costIdxLog
        val finalCostOld = costOldLog
        val finalGradIdx = gradIdxLog
        val finalGradDx = gradOldDxLog
        val finalGradDy = gradOldDyLog
        rb.record {
            val target = fields[fKey] ?: return@record
            for (i in finalCostCount - 1 downTo 0) {
                target.cost[finalCostIdx[i]] = finalCostOld[i]
            }
            for (i in finalGradCount - 1 downTo 0) {
                val c = finalGradIdx[i]
                target.dirX[c] = finalGradDx[i]
                target.dirY[c] = finalGradDy[i]
            }
            System.arraycopy(prevChunkBuilt, 0, target.chunkBuilt, 0, prevChunkBuilt.size)
            System.arraycopy(prevChunkDirty, 0, target.chunkDirty, 0, prevChunkDirty.size)
            target.liveHeap = prevHeap
            target.completed = prevCompleted
            target.liveValid = prevLiveValid
            target.totalExpansions = prevTotalExpansions
        }
        return expanded
    }

    private fun expandShadowWavefrontDeltaUndo(field: ChunkedField, maxExpansions: Int, rb: PathSearchRollback): Int {
        val w = field.width
        val h = field.height
        val cf = field.terrain.clearanceField()
        val reqRings = field.requiredRings
        val sCost = field.shadowCost
        val prevShadowHeap = field.shadowHeap?.copy()
        val prevTotalExpansions = field.totalExpansions

        var costCap = min(maxExpansions * 2, 1024).coerceAtLeast(64)
        var costIdxLog = IntArray(costCap)
        var costOldLog = FloatArray(costCap)
        var costLogCount = 0

        var expanded = 0
        var pops = 0
        val maxPops = maxExpansions * 4
        while (expanded < maxExpansions && pops < maxPops && field.shadowHeapSize > 0) {
            pops++
            val poppedKey = field.peekShadowHeapKey()
            val cell = field.popShadowHeapCell()
            val curCost = sCost[cell]
            if (poppedKey > curCost + 1e-4f || curCost >= INF_COST_F) continue
            val col = cell % w
            val row = cell / w
            expanded++
            field.totalExpansions++

            for (d in 0 until 4) {
                val nc = col + ORTHO_DX[d]
                val nr = row + ORTHO_DY[d]
                if (nc !in 0 until w || nr !in 0 until h) continue
                val nIdx = nr * w + nc
                if (cf.clearanceRingsAt(nIdx) < reqRings) continue
                val ux = min(
                    if (nc > 0 && cf.clearanceRingsAt(nIdx - 1) >= reqRings) sCost[nIdx - 1] else INF_COST_F,
                    if (nc + 1 < w && cf.clearanceRingsAt(nIdx + 1) >= reqRings) sCost[nIdx + 1] else INF_COST_F,
                )
                val uy = min(
                    if (nr > 0 && cf.clearanceRingsAt(nIdx - w) >= reqRings) sCost[nIdx - w] else INF_COST_F,
                    if (nr + 1 < h && cf.clearanceRingsAt(nIdx + w) >= reqRings) sCost[nIdx + w] else INF_COST_F,
                )
                val nextCost = solveEikonal(ux, uy, cellSlowness(field, nIdx))
                if (nextCost + 1e-3f < sCost[nIdx]) {
                    if (costLogCount == costCap) {
                        costCap = costCap shl 1
                        costIdxLog = costIdxLog.copyOf(costCap)
                        costOldLog = costOldLog.copyOf(costCap)
                    }
                    costIdxLog[costLogCount] = nIdx
                    costOldLog[costLogCount] = sCost[nIdx]
                    costLogCount++
                    sCost[nIdx] = nextCost
                    field.pushShadowHeap(nIdx, nextCost)
                }
            }
        }
        val fKey = field.key
        val finalCostCount = costLogCount
        val finalCostIdx = costIdxLog
        val finalCostOld = costOldLog
        rb.record {
            val target = fields[fKey] ?: return@record
            for (i in finalCostCount - 1 downTo 0) {
                target.shadowCost[finalCostIdx[i]] = finalCostOld[i]
            }
            target.shadowHeap = prevShadowHeap
            target.totalExpansions = prevTotalExpansions
        }
        if (field.shadowHeapSize == 0) {
            // Zero-copy pointer-swap rollback for commitShadowSwap: live buffers move intact into
            // shadow buffers during swap, so swapping pointers back restores live state bit-for-bit!
            val prevLiveValid = field.liveValid
            val prevShadowActive = field.shadowActive
            val prevShadowMinCut = field.shadowMinCut
            val prevCompleted = field.completed
            val prevChunkDirty = field.chunkDirty.copyOf()
            val prevChunkBuilt = field.chunkBuilt.copyOf()
            commitShadowSwap(field)
            rb.record {
                val target = fields[fKey] ?: return@record
                val tc = target.cost; target.cost = target.shadowCost; target.shadowCost = tc
                val tx = target.dirX; target.dirX = target.shadowDirX; target.shadowDirX = tx
                val ty = target.dirY; target.dirY = target.shadowDirY; target.shadowDirY = ty
                target.liveValid = prevLiveValid
                target.shadowActive = prevShadowActive
                target.shadowMinCut = prevShadowMinCut
                target.completed = prevCompleted
                System.arraycopy(prevChunkDirty, 0, target.chunkDirty, 0, prevChunkDirty.size)
                System.arraycopy(prevChunkBuilt, 0, target.chunkBuilt, 0, prevChunkBuilt.size)
            }
        }
        return expanded
    }

    private fun expandShadowWavefront(field: ChunkedField, maxExpansions: Int): Int {
        val w = field.width
        val h = field.height
        val cf = field.terrain.clearanceField()
        val reqRings = field.requiredRings
        val sCost = field.shadowCost
        var expanded = 0
        var pops = 0
        val maxPops = maxExpansions * 4

        while (expanded < maxExpansions && pops < maxPops && field.shadowHeapSize > 0) {
            pops++
            val poppedKey = field.peekShadowHeapKey()
            val cell = field.popShadowHeapCell()
            val curCost = sCost[cell]
            if (poppedKey > curCost + 1e-4f || curCost >= INF_COST_F) continue
            val col = cell % w
            val row = cell / w
            expanded++
            field.totalExpansions++

            for (d in 0 until 4) {
                val nc = col + ORTHO_DX[d]
                val nr = row + ORTHO_DY[d]
                if (nc !in 0 until w || nr !in 0 until h) continue
                val nIdx = nr * w + nc
                if (cf.clearanceRingsAt(nIdx) < reqRings) continue
                val ux = min(
                    if (nc > 0 && cf.clearanceRingsAt(nIdx - 1) >= reqRings) sCost[nIdx - 1] else INF_COST_F,
                    if (nc + 1 < w && cf.clearanceRingsAt(nIdx + 1) >= reqRings) sCost[nIdx + 1] else INF_COST_F,
                )
                val uy = min(
                    if (nr > 0 && cf.clearanceRingsAt(nIdx - w) >= reqRings) sCost[nIdx - w] else INF_COST_F,
                    if (nr + 1 < h && cf.clearanceRingsAt(nIdx + w) >= reqRings) sCost[nIdx + w] else INF_COST_F,
                )
                val nextCost = solveEikonal(ux, uy, cellSlowness(field, nIdx))
                if (nextCost + 1e-3f < sCost[nIdx]) {
                    sCost[nIdx] = nextCost
                    field.pushShadowHeap(nIdx, nextCost)
                }
            }
        }
        if (field.shadowHeapSize == 0) {
            commitShadowSwap(field)
        }
        return expanded
    }

    /**
     * Wall-safe upwind negative gradient:
     * Only takes drops toward lower-cost passable orthogonal neighbors (`drop > 0`); blocked walls
     * contribute 0 drop, so vectors never point into wall faces, remain isotropic in open fields,
     * align strictly along 1-tile narrow gates, and stay transversely uniform inside wide gates.
     */
    private fun recomputeCellGradientOn(
        field: ChunkedField,
        col: Int,
        row: Int,
        costArr: FloatArray,
        outDx: FloatArray,
        outDy: FloatArray,
    ) {
        val w = field.width
        val h = field.height
        val idx = row * w + col
        val ownCost = costArr[idx]
        if (ownCost <= 0f || ownCost >= INF_COST_F) {
            outDx[idx] = 0f
            outDy[idx] = 0f
            return
        }
        val cf = field.terrain.clearanceField()
        val req = field.requiredRings

        val dropL = if (col > 0 && cf.clearanceRingsAt(idx - 1) >= req) max(0f, ownCost - costArr[idx - 1]) else 0f
        val dropR = if (col + 1 < w && cf.clearanceRingsAt(idx + 1) >= req) max(0f, ownCost - costArr[idx + 1]) else 0f
        val dropU = if (row > 0 && cf.clearanceRingsAt(idx - w) >= req) max(0f, ownCost - costArr[idx - w]) else 0f
        val dropD = if (row + 1 < h && cf.clearanceRingsAt(idx + w) >= req) max(0f, ownCost - costArr[idx + w]) else 0f

        // On a watershed ridge where BOTH opposite directions descend toward different gates, pick the
        // steeper downhill branch instead of subtracting them into a zero vector (prevents wall-face stalls!).
        var gx = when {
            dropL > 0f && dropR > 0f -> if (dropR >= dropL) dropR.toDouble() else -dropL.toDouble()
            else -> (dropR - dropL).toDouble()
        }
        var gy = when {
            dropU > 0f && dropD > 0f -> if (dropU >= dropD) -dropU.toDouble() else dropD.toDouble()
            else -> (dropD - dropU).toDouble()
        }
        var mag = hypot(gx, gy)
        if (mag <= 1e-4) {
            // Tie-break on rare saddle cell via best single passable orthogonal neighbor
            var bestDrop = 0f
            for (d in 0 until 4) {
                val nc = col + ORTHO_DX[d]
                val nr = row + ORTHO_DY[d]
                if (nc !in 0 until w || nr !in 0 until h) continue
                val nIdx = nr * w + nc
                if (cf.clearanceRingsAt(nIdx) < req) continue
                val drop = ownCost - costArr[nIdx]
                if (drop > bestDrop) {
                    bestDrop = drop
                    gx = ORTHO_DX[d].toDouble()
                    gy = ORTHO_DY[d].toDouble()
                }
            }
            mag = hypot(gx, gy)
        }
        if (mag > 1e-4) {
            outDx[idx] = (gx / mag).toFloat()
            outDy[idx] = (gy / mag).toFloat()
        } else {
            outDx[idx] = 0f
            outDy[idx] = 0f
        }
    }

    /**
     * Obstructed low-speed gate-queue congestion feedback:
     * - Counts ONLY vehicles in or upstream-approaching a constricted gate throat whose forward progress
     *   along the flow field is below `FREE_FLOW_SPEED_FRACTION * moveSpeed` (smooth free-flowing
     *   traffic exiting a gate pays ZERO penalty).
     * - Credits each obstructed vehicle to at most ONE gate throat cell (walking at most 4 tiles
     *   downstream along `(dirX, dirY)`), stopping immediately at any blocked wall tile so each
     *   queue segment is counted ONCE and never double-counted or attributed across walls.
     * - Triggers a pure monotonic shadow double-buffer rebuild with cut-cost invariance so live
     *   gradients stay tear-free and loop-free.
     */
    private fun updateObstructedQueueCongestion(
        spatialIndex: WorldSpatialIndex,
        maxShadowRebuilds: Int,
    ): Pair<Int, Boolean> {
        if (maxShadowRebuilds <= 0) return 0 to true
        var startedShadowRebuilds = 0
        val frozenUnits = spatialIndex.frozenLayerUnits(SpatialLayer.SURFACE)
        for (field in fields.values) {
            if (field.activeSubscribers <= 0 || !field.liveValid || field.shadowActive) continue
            if (startedShadowRebuilds >= maxShadowRebuilds) {
                return startedShadowRebuilds to true
            }
            val w = field.width
            val h = field.height
            val tw = field.tileWidth.toDouble()
            val th = field.tileHeight.toDouble()
            val throatMask = field.gateThroatMask
            var obstructedByCell: HashMap<Int, Int>? = null

            for (i in 0 until frozenUnits.size) {
                val u = frozenUnits[i]
                if (u.ownerPlayerId != field.key.ownerId) continue
                if (!u.hasMoveOrder) continue
                val col = floor(u.position.x / tw).toInt()
                val row = floor(u.position.y / th).toInt()
                if (col !in 0 until w || row !in 0 until h) continue
                val idx = row * w + col
                if (field.cost[idx] >= INF_COST_F) continue

                val fx = field.dirX[idx].toDouble()
                val fy = field.dirY[idx].toDouble()
                val fLen = hypot(fx, fy)
                if (fLen < 1e-4) continue
                val nfx = fx / fLen
                val nfy = fy / fLen

                val vx: Double
                val vy: Double
                if (u.slidingMode) {
                    vx = u.flightVelocity.x
                    vy = u.flightVelocity.y
                } else {
                    val rad = Math.toRadians(u.heading)
                    vx = sin(rad) * u.speed
                    vy = -cos(rad) * u.speed
                }
                val fwdSpeed = vx * nfx + vy * nfy
                val speedMag = hypot(vx, vy)
                val freeFlowThreshold = FREE_FLOW_SPEED_FRACTION * max(0.2, u.moveSpeed)

                // Smooth free-flowing vehicles making >= 55% forward progress along flow pay ZERO congestion toll.
                if (fwdSpeed >= freeFlowThreshold) continue
                // Fast-moving vehicles already moving away from the flow direction do not represent a forward gate queue.
                if (speedMag >= freeFlowThreshold && (vx * nfx + vy * nfy) / speedMag < -0.25) continue

                // Attribute this obstructed unit to AT MOST ONE gate throat cell (either current cell or
                // the first constricted throat cell within 4 tiles downstream along flow, stopping at walls).
                var targetGateIdx = -1
                if (throatMask[idx]) {
                    targetGateIdx = idx
                } else {
                    for (ahead in 1..4) {
                        val gc = (col + kotlin.math.round(nfx * ahead).toInt()).coerceIn(0, w - 1)
                        val gr = (row + kotlin.math.round(nfy * ahead).toInt()).coerceIn(0, h - 1)
                        if (field.terrain.isBlocked(gc, gr)) break
                        val gIdx = gr * w + gc
                        if (throatMask[gIdx] && field.cost[gIdx] < INF_COST_F) {
                            targetGateIdx = gIdx
                            break
                        }
                    }
                }
                if (targetGateIdx >= 0) {
                    val weight = if (u.hardRadius >= 10.0) 2 else 1
                    val map = obstructedByCell ?: LinkedHashMap<Int, Int>(8).also { obstructedByCell = it }
                    map[targetGateIdx] = (map[targetGateIdx] ?: 0) + weight
                }
            }

            // O(1) zero-allocation early exit when no unit is obstructed in a gate throat and no prior penalty is active.
            if (obstructedByCell == null && !field.anyCongestionActive) continue

            // Collect candidate throat cells: every contiguous slice containing an obstructed cell plus every currently penalized cell.
            val candidateCells = LinkedHashSet<Int>(16)
            for (k in 0 until field.activeCongestionCount) {
                candidateCells.add(field.activeCongestionCells[k])
            }
            val loadMap = obstructedByCell
            if (loadMap != null) {
                for (seedIdx in loadMap.keys) {
                    if (!throatMask[seedIdx]) continue
                    val sc = seedIdx % w
                    val sr = seedIdx / w
                    candidateCells.add(seedIdx)
                    val vertWall = NavigationTopologyMasks.isVerticallyBoundedThroat(field.terrain, sc, sr)
                    if (vertWall) {
                        var y = sr - 1
                        var steps = 0
                        while (y >= 0 && throatMask[y * w + sc] && steps < 8) {
                            candidateCells.add(y * w + sc); y--; steps++
                        }
                        y = sr + 1
                        steps = 0
                        while (y < h && throatMask[y * w + sc] && steps < 8) {
                            candidateCells.add(y * w + sc); y++; steps++
                        }
                    } else {
                        var x = sc - 1
                        var steps = 0
                        while (x >= 0 && throatMask[sr * w + x] && steps < 8) {
                            candidateCells.add(sr * w + x); x--; steps++
                        }
                        x = sc + 1
                        steps = 0
                        while (x < w && throatMask[sr * w + x] && steps < 8) {
                            candidateCells.add(sr * w + x); x++; steps++
                        }
                    }
                }
            }

            val rb = undo
            val alreadyFullBackedUp = rb == null || backedUpKeys?.contains(field.key) == true
            var deltaCells: IntArray? = null
            var deltaOldPen: ShortArray? = null
            var deltaCount = 0
            val savedActiveCells = if (!alreadyFullBackedUp) field.activeCongestionCells.copyOf(field.activeCongestionCount) else null
            val savedActiveCount = field.activeCongestionCount
            val savedAnyActive = field.anyCongestionActive

            var changedAny = false
            var anyActive = false
            var minChangedCost = INF_COST_F
            for (i in candidateCells) {
                val oldPen = field.congestionPenalty[i].toInt()
                val targetPen = if (!throatMask[i] || loadMap == null) {
                    0
                } else {
                    val c = i % w
                    val r = i / w
                    val base = r * w
                    val ownLoad = loadMap[i] ?: 0
                    val vertWall = NavigationTopologyMasks.isVerticallyBoundedThroat(field.terrain, c, r)
                    var sum = ownLoad
                    var widthCnt = 1
                    if (vertWall) {
                        var y = r - 1
                        while (y >= 0 && throatMask[y * w + c] && widthCnt < 8) {
                            sum += loadMap[y * w + c] ?: 0; widthCnt++; y--
                        }
                        y = r + 1
                        while (y < h && throatMask[y * w + c] && widthCnt < 8) {
                            sum += loadMap[y * w + c] ?: 0; widthCnt++; y++
                        }
                    } else {
                        var x = c - 1
                        while (x >= 0 && throatMask[base + x] && widthCnt < 8) {
                            sum += loadMap[base + x] ?: 0; widthCnt++; x--
                        }
                        x = c + 1
                        while (x < w && throatMask[base + x] && widthCnt < 8) {
                            sum += loadMap[base + x] ?: 0; widthCnt++; x++
                        }
                    }
                    val sliceW = max(1, widthCnt)
                    val densityPerLane = sum.toDouble() / sliceW.toDouble()
                    when {
                        // Single-tile pinhole: gently penalize only when genuine multi-unit queue forms
                        sliceW == 1 && sum >= 3 -> min(MAX_CONGESTION_PENALTY, (sum - 2) * 14)
                        // Multi-tile wide gate or 2-tile narrow gate: scale by obstructed density per lane
                        sliceW >= 2 && (densityPerLane >= 0.75 || ownLoad >= 2) ->
                            min(MAX_CONGESTION_PENALTY, ((densityPerLane - 0.5) * 42.0).toInt().coerceAtLeast(if (ownLoad >= 2) (ownLoad - 1) * 12 else 0))
                        else -> 0
                    }
                }
                val nextPen = when {
                    targetPen >= oldPen + HYSTERESIS_UP_STEP -> min(MAX_CONGESTION_PENALTY, oldPen + HYSTERESIS_UP_STEP)
                    targetPen > oldPen + HYSTERESIS_DEADBAND -> targetPen
                    targetPen == 0 && oldPen > 0 -> max(0, oldPen - HYSTERESIS_DOWN_STEP)
                    targetPen + HYSTERESIS_DEADBAND < oldPen -> max(targetPen, oldPen - HYSTERESIS_DOWN_STEP)
                    else -> oldPen
                }
                if (nextPen > 0) anyActive = true
                if (nextPen != oldPen) {
                    if (!alreadyFullBackedUp) {
                        var dc = deltaCells
                        var dp = deltaOldPen
                        if (dc == null || dp == null) {
                            dc = IntArray(8); dp = ShortArray(8)
                            deltaCells = dc; deltaOldPen = dp
                        } else if (deltaCount == dc.size) {
                            dc = dc.copyOf(dc.size shl 1); dp = dp.copyOf(dp.size shl 1)
                            deltaCells = dc; deltaOldPen = dp
                        }
                        dc[deltaCount] = i
                        dp[deltaCount] = oldPen.toShort()
                        deltaCount++
                    }
                    field.congestionPenalty[i] = nextPen.toShort()
                    if (nextPen > 0) field.addActiveCongestionCell(i)
                    changedAny = true
                    val c = field.cost[i]
                    if (c < minChangedCost) minChangedCost = c
                    val col = i % w
                    val row = i / w
                    for (d in 0 until 4) {
                        val nc = col + ORTHO_DX[d]
                        val nr = row + ORTHO_DY[d]
                        if (nc in 0 until w && nr in 0 until h) {
                            val ncCost = field.cost[nr * w + nc]
                            if (ncCost < minChangedCost) minChangedCost = ncCost
                        }
                    }
                }
            }
            // Compact activeCongestionCells so decayed zero-penalty entries are removed cleanly.
            if (field.activeCongestionCount > 0) {
                var kept = 0
                for (k in 0 until field.activeCongestionCount) {
                    val cellIdx = field.activeCongestionCells[k]
                    if (field.congestionPenalty[cellIdx] > 0) {
                        field.activeCongestionCells[kept++] = cellIdx
                    }
                }
                field.activeCongestionCount = kept
            }
            val anyActiveChanged = field.anyCongestionActive != anyActive
            if (anyActiveChanged) {
                field.anyCongestionActive = anyActive
            }
            if ((changedAny || anyActiveChanged) && !alreadyFullBackedUp) {
                val dcFinal = deltaCells?.copyOf(deltaCount)
                val dpFinal = deltaOldPen?.copyOf(deltaCount)
                val savedCells = checkNotNull(savedActiveCells)
                val prevCostRef = field.cost
                val prevDirXRef = field.dirX
                val prevDirYRef = field.dirY
                val prevLiveValid = field.liveValid
                val prevShadowActive = field.shadowActive
                val prevShadowMinCut = field.shadowMinCut
                val prevCompleted = field.completed
                val prevEffGoal = field.effectiveGoalWorld
                val prevGoalFallback = field.goalWasNearestFallback
                val prevChunkDirty = if (changedAny) field.chunkDirty.copyOf() else null
                val prevChunkBuilt = if (changedAny) field.chunkBuilt.copyOf() else null
                checkNotNull(rb).record {
                    if (changedAny) {
                        if (field.cost !== prevCostRef) {
                            val tmpC = field.cost; field.cost = field.shadowCost; field.shadowCost = tmpC
                        }
                        if (field.dirX !== prevDirXRef) {
                            val tmpX = field.dirX; field.dirX = field.shadowDirX; field.shadowDirX = tmpX
                        }
                        if (field.dirY !== prevDirYRef) {
                            val tmpY = field.dirY; field.dirY = field.shadowDirY; field.shadowDirY = tmpY
                        }
                        field.liveValid = prevLiveValid
                        field.shadowActive = prevShadowActive
                        field.shadowMinCut = prevShadowMinCut
                        field.completed = prevCompleted
                        field.effectiveGoalWorld = prevEffGoal
                        field.goalWasNearestFallback = prevGoalFallback
                        if (prevChunkDirty != null) {
                            System.arraycopy(prevChunkDirty, 0, field.chunkDirty, 0, prevChunkDirty.size)
                        }
                        if (prevChunkBuilt != null) {
                            System.arraycopy(prevChunkBuilt, 0, field.chunkBuilt, 0, prevChunkBuilt.size)
                        }
                    }
                    if (dcFinal != null && dpFinal != null) {
                        for (k in dcFinal.indices) field.congestionPenalty[dcFinal[k]] = dpFinal[k]
                    }
                    if (field.activeCongestionCells.size < savedActiveCount) {
                        field.activeCongestionCells = savedCells.copyOf()
                    } else {
                        System.arraycopy(savedCells, 0, field.activeCongestionCells, 0, savedActiveCount)
                    }
                    field.activeCongestionCount = savedActiveCount
                    field.anyCongestionActive = savedAnyActive
                }
            }
            if (changedAny) {
                startShadowMonotonicRebuild(field, minChangedCost, terrainChanged = false)
                startedShadowRebuilds++
            }
        }
        return startedShadowRebuilds to false
    }

    private fun copyChunkFrom(src: ChunkedField, dst: ChunkedField, cx: Int, cy: Int, shiftBias: Float) {
        val r0 = cy * CHUNK_SIZE
        val r1 = min(dst.height, r0 + CHUNK_SIZE)
        val c0 = cx * CHUNK_SIZE
        val c1 = min(dst.width, c0 + CHUNK_SIZE)
        val w = dst.width
        val dstReused = dst.reusedMask
        for (r in r0 until r1) {
            val start = r * w + c0
            val len = c1 - c0
            for (k in 0 until len) {
                val idx = start + k
                val sc = src.cost[idx]
                dst.cost[idx] = if (sc < INF_COST_F) sc + shiftBias else INF_COST_F
                dstReused[idx] = true
            }
            System.arraycopy(src.dirX, start, dst.dirX, start, len)
            System.arraycopy(src.dirY, start, dst.dirY, start, len)
        }
    }

    companion object {
        internal const val CHUNK_SIZE: Int = 16
        internal const val MIN_GROUP_SIZE: Int = 4
        internal const val MAX_CACHED_FIELDS: Int = 32
        internal const val HARD_MAX_CACHED_FIELDS: Int = 64
        internal const val INF_COST_F: Float = 1_000_000_000f
        internal const val INF_COST: Int = 1_000_000_000
        internal const val BASE_STEP_COST: Float = 10.0f
        internal const val WIDE_CORRIDOR_YIELD_SURCHARGE: Float = 10.0f
        internal const val MAX_CONGESTION_PENALTY: Int = 110
        internal const val HYSTERESIS_UP_STEP: Int = 20
        internal const val HYSTERESIS_DOWN_STEP: Int = 6
        internal const val HYSTERESIS_DEADBAND: Int = 5
        internal const val FREE_FLOW_SPEED_FRACTION: Double = 0.55
        internal const val CONGESTION_REFRESH_INTERVAL: Long = 24L
        internal const val TRUNK_REUSE_RADIUS_TILES: Double = 14.0
        internal const val TRUNK_REUSE_LOCAL_HALO_TILES: Int = 8

        private val EMPTY_BOOLEAN_ARRAY = BooleanArray(0)
        private val EMPTY_FLOAT_ARRAY = FloatArray(0)
        private val EMPTY_INT_ARRAY = IntArray(0)
        internal var gateMaskComputeCount: Long
            get() = PlanningTerrain.gateMaskComputeCount
            set(value) { PlanningTerrain.gateMaskComputeCount = value }

        private val ORTHO_DX = intArrayOf(1, -1, 0, 0)
        private val ORTHO_DY = intArrayOf(0, 0, 1, -1)
        private val DX = intArrayOf(1, -1, 0, 0, 1, -1, 1, -1)
        private val DY = intArrayOf(0, 0, 1, -1, 1, 1, -1, -1)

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
