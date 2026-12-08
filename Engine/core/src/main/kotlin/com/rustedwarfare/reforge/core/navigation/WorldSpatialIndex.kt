package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.MutableUnit
import com.rustedwarfare.reforge.core.sim.immutable

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Bucket layer for the step-authoritative spatial index. */

/**
 * Step-authoritative spatial index attached to [StepState] (ADR-012 / ENG-P016-002 / ENG-P016-009C).
 *
 * Uses primitive open-addressing spatial tables (`LongArray` keys, `IntArray` intrusive cell lists,
 * reusable `FrozenSpatialUnit` slots, and zero-allocation Top-K scratch insertion) so 60Hz neighbor
 * and swept contact queries allocate zero heap objects in steady state while maintaining exact
 * deterministic `updateKey` ordering and candidate-step `fork()` isolation.
 */
internal class WorldSpatialIndex private constructor(
    internal val cellSize: Double,
    internal val buckets: Array<LongObjectTable<ArrayList<MutableUnit>>>,
    internal val flatBuckets: Array<Array<ArrayList<MutableUnit>?>>,
    internal val occBits: Array<LongArray>,
    internal val entries: HashMap<String, Entry>,
    internal val maxHardRadius: DoubleArray,
    internal val maxBufferRadius: DoubleArray,
) {
    internal class Entry(
        var unit: MutableUnit,
        var layer: SpatialLayer,
        var cellKey: Long,
        var hardRadius: Double,
        var bufferRadius: Double,
        var frozenEpoch: Int = 0,
        var frozenIndex: Int = -1,
        var cachedFrozen: FrozenSpatialUnit? = null,
        var altCachedFrozen: FrozenSpatialUnit? = null,
    )

    private val bucketListPool: ArrayDeque<ArrayList<MutableUnit>> = ArrayDeque(64)
    private val entryPool: ArrayDeque<Entry> = ArrayDeque(64)

    // Reusable frozen snapshot buffers (isolated per WorldSpatialIndex instance; never shared across fork)
    internal var frozenValid: Boolean = false
    internal var frozenEpoch: Int = 1
    internal var frozenCount: Int = 0
    internal var frozenUnits: Array<FrozenSpatialUnit?> = arrayOfNulls(64)
    internal var frozenNextInCell: IntArray = IntArray(64) { -1 }
    internal val frozenTables: Array<FrozenCellTable> = Array(LAYER_COUNT) { FrozenCellTable(32) }
    internal val frozenMaxHardRadius: DoubleArray = DoubleArray(LAYER_COUNT)
    internal val frozenMaxBufferRadius: DoubleArray = DoubleArray(LAYER_COUNT)
    internal val frozenMovingCount: IntArray = IntArray(LAYER_COUNT)
    internal val frozenConeRefX: DoubleArray = DoubleArray(LAYER_COUNT)
    internal val frozenConeRefY: DoubleArray = DoubleArray(LAYER_COUNT)
    internal val frozenConeMinDot: DoubleArray = DoubleArray(LAYER_COUNT)
    internal val frozenConeSinMax: DoubleArray = DoubleArray(LAYER_COUNT)
    internal val extraBufferCount: IntArray = IntArray(LAYER_COUNT)
    internal var parkedGroupKeys: Array<Any?> = arrayOfNulls(16)
    internal var parkedGroupCount: Int = 0

    // Scratch buffers for allocation-free Top-K queries when callers use queryFrozenTopK
    private var scratchTopUnits: Array<FrozenSpatialUnit?> = arrayOfNulls(32)
    private var scratchTopDistSq: DoubleArray = DoubleArray(32)

    constructor(cellSize: Double = DEFAULT_CELL_SIZE) : this(
        cellSize = cellSize,
        buckets = Array(LAYER_COUNT) { LongObjectTable(64) },
        flatBuckets = Array(LAYER_COUNT) { arrayOfNulls(OCC_DIM * OCC_DIM) },
        occBits = Array(LAYER_COUNT) { LongArray(OCC_DIM) },
        entries = HashMap(),
        maxHardRadius = DoubleArray(LAYER_COUNT),
        maxBufferRadius = DoubleArray(LAYER_COUNT),
    )

    fun isEmpty(): Boolean = entries.isEmpty()

    fun hasExtraBuffer(layer: SpatialLayer): Boolean = extraBufferCount[layer.ordinal] > 0

    fun frozenMaxBufferRadiusFor(layer: SpatialLayer): Double =
        if (frozenValid) frozenMaxBufferRadius[layer.ordinal] else maxBufferRadius[layer.ordinal]

    /**
     * Releases all live unit references while retaining warm bucket arrays, hash tables, `Entry` shells,
     * and frozen snapshot buffers so the next step's [fork] allocates zero steady-state containers.
     * Preserves `Entry.cachedFrozen` / `altCachedFrozen` slots only via [fork] ping-pong; recycled entries
     * clear their unit reference before pooling.
     */
    fun prepareForRecycle() {
        for (li in 0 until LAYER_COUNT) {
            val flat = flatBuckets[li]
            buckets[li].forEachEntry { key, list ->
                val cx = (key shr 32).toInt()
                val cy = key.toInt()
                if ((cx or cy) >= 0 && cx < OCC_DIM && cy < OCC_DIM) {
                    flat[(cy shl 6) or cx] = null
                }
                list.clear()
                if (bucketListPool.size < 512) bucketListPool.addLast(list)
            }
            buckets[li].clear()
            occBits[li].fill(0L)
            maxHardRadius[li] = 0.0
            maxBufferRadius[li] = 0.0
            extraBufferCount[li] = 0
        }
        if (entries.isNotEmpty()) {
            for (e in entries.values) {
                e.cachedFrozen = null
                e.altCachedFrozen = null
                if (entryPool.size < 1024) entryPool.addLast(e)
            }
            entries.clear()
        }
        invalidateFrozen()
        for (p in 0 until parkedGroupCount) parkedGroupKeys[p] = null
        parkedGroupCount = 0
    }

    fun fork(forkedUnits: Map<String, MutableUnit>, recycleFrom: WorldSpatialIndex? = null): WorldSpatialIndex {
        if (recycleFrom != null && recycleFrom.cellSize == cellSize) {
            val out = recycleFrom
            out.invalidateFrozen()
            for (li in 0 until LAYER_COUNT) {
                System.arraycopy(occBits[li], 0, out.occBits[li], 0, OCC_DIM)
                out.maxHardRadius[li] = maxHardRadius[li]
                out.maxBufferRadius[li] = maxBufferRadius[li]
                out.extraBufferCount[li] = extraBufferCount[li]
                val src = buckets[li]
                val dst = out.buckets[li]
                val dstFlat = out.flatBuckets[li]
                val bits = out.occBits[li]
                src.forEachEntry { key, list ->
                    val cloned = out.bucketListPool.removeLastOrNull()?.also { it.clear() }
                        ?: ArrayList<MutableUnit>(max(16, list.size))
                    cloned.ensureCapacity(list.size)
                    for (i in 0 until list.size) {
                        val mapped = forkedUnits[list[i].unitId]
                        if (mapped != null) cloned.add(mapped)
                    }
                    val cx = (key shr 32).toInt()
                    val cy = key.toInt()
                    val inFlat = (cx or cy) >= 0 && cx < OCC_DIM && cy < OCC_DIM
                    if (cloned.isNotEmpty()) {
                        dst[key] = cloned
                        if (inFlat) dstFlat[(cy shl 6) or cx] = cloned
                    } else {
                        if (out.bucketListPool.size < 512) out.bucketListPool.addLast(cloned)
                        if (inFlat) {
                            bits[cy] = bits[cy] and (1L shl cx).inv()
                            dstFlat[(cy shl 6) or cx] = null
                        }
                    }
                }
            }
            val dstEntries = out.entries
            for ((id, entry) in entries) {
                val mapped = forkedUnits[id] ?: continue
                val pooled = out.entryPool.removeLastOrNull()
                if (pooled != null) {
                    pooled.unit = mapped
                    pooled.layer = entry.layer
                    pooled.cellKey = entry.cellKey
                    pooled.hardRadius = entry.hardRadius
                    pooled.bufferRadius = entry.bufferRadius
                    pooled.frozenEpoch = 0
                    pooled.frozenIndex = -1
                    pooled.cachedFrozen = entry.altCachedFrozen
                    pooled.altCachedFrozen = entry.cachedFrozen
                    dstEntries[id] = pooled
                } else {
                    dstEntries[id] = Entry(
                        unit = mapped,
                        layer = entry.layer,
                        cellKey = entry.cellKey,
                        hardRadius = entry.hardRadius,
                        bufferRadius = entry.bufferRadius,
                        frozenEpoch = 0,
                        frozenIndex = -1,
                        cachedFrozen = entry.altCachedFrozen,
                        altCachedFrozen = entry.cachedFrozen,
                    )
                }
            }
            return out
        }
        val nextOccBits = Array(LAYER_COUNT) { li -> occBits[li].copyOf() }
        val nextFlatBuckets = Array(LAYER_COUNT) { arrayOfNulls<ArrayList<MutableUnit>>(OCC_DIM * OCC_DIM) }
        val nextBuckets = Array(LAYER_COUNT) { layerIdx ->
            val src = buckets[layerIdx]
            val dst = LongObjectTable<ArrayList<MutableUnit>>(max(16, (src.size * 4) / 3 + 2))
            val dstFlat = nextFlatBuckets[layerIdx]
            val bits = nextOccBits[layerIdx]
            src.forEachEntry { key, list ->
                val cloned = ArrayList<MutableUnit>(max(16, list.size))
                for (i in 0 until list.size) {
                    val mapped = forkedUnits[list[i].unitId]
                    if (mapped != null) cloned.add(mapped)
                }
                val cx = (key shr 32).toInt()
                val cy = key.toInt()
                val inFlat = (cx or cy) >= 0 && cx < OCC_DIM && cy < OCC_DIM
                if (cloned.isNotEmpty()) {
                    dst[key] = cloned
                    if (inFlat) dstFlat[(cy shl 6) or cx] = cloned
                } else if (inFlat) {
                    bits[cy] = bits[cy] and (1L shl cx).inv()
                }
            }
            dst
        }
        val nextEntries = HashMap<String, Entry>((entries.size * 4) / 3 + 2)
        for ((id, entry) in entries) {
            val mapped = forkedUnits[id] ?: continue
            nextEntries[id] = Entry(
                unit = mapped,
                layer = entry.layer,
                cellKey = entry.cellKey,
                hardRadius = entry.hardRadius,
                bufferRadius = entry.bufferRadius,
                frozenEpoch = 0,
                frozenIndex = -1,
                // Ping-pong double-buffer: child writes to altCachedFrozen while parent's frozenUnits
                // retains immutable cachedFrozen, ensuring strict fork isolation with steady-state zero alloc.
                cachedFrozen = entry.altCachedFrozen,
                altCachedFrozen = entry.cachedFrozen,
            )
        }
        return WorldSpatialIndex(
            cellSize = cellSize,
            buckets = nextBuckets,
            flatBuckets = nextFlatBuckets,
            occBits = nextOccBits,
            entries = nextEntries,
            maxHardRadius = maxHardRadius.copyOf(),
            maxBufferRadius = maxBufferRadius.copyOf(),
        ).also { System.arraycopy(extraBufferCount, 0, it.extraBufferCount, 0, LAYER_COUNT) }
    }

    /** Rebuilds the live buckets from an authoritative unit collection. */
    fun syncAll(units: Collection<MutableUnit>) {
        for (layerIdx in 0 until LAYER_COUNT) {
            val flat = flatBuckets[layerIdx]
            buckets[layerIdx].forEachEntry { key, list ->
                val cx = (key shr 32).toInt()
                val cy = key.toInt()
                if ((cx or cy) >= 0 && cx < OCC_DIM && cy < OCC_DIM) {
                    flat[(cy shl 6) or cx] = null
                }
                list.clear()
                if (bucketListPool.size < 256) bucketListPool.addLast(list)
            }
            buckets[layerIdx].clear()
            occBits[layerIdx].fill(0L)
            maxHardRadius[layerIdx] = 0.0
            maxBufferRadius[layerIdx] = 0.0
            extraBufferCount[layerIdx] = 0
        }
        entries.clear()
        invalidateFrozen()
        for (unit in units) {
            insert(unit)
        }
    }

    /** Inserts or updates a unit in the live spatial index according to its current authoritative state. */
    fun insert(unit: MutableUnit) {
        val layer = layerOf(unit)
        if (layer == null) {
            remove(unit.unitId)
            return
        }
        val key = cellKey(unit.position.x, unit.position.y)
        val hard = unit.definition.movementCollision.boundingRadius
        val buf = unit.definition.contactBufferCollision.boundingRadius
        val existing = entries[unit.unitId]
        if (existing != null) {
            if (existing.unit === unit && existing.layer == layer && existing.cellKey == key &&
                existing.hardRadius == hard && existing.bufferRadius == buf
            ) {
                return
            }
            if (existing.bufferRadius > existing.hardRadius + 1e-9) extraBufferCount[existing.layer.ordinal]--
            removeFromBucket(existing.layer.ordinal, existing.cellKey, existing.unit)
            existing.unit = unit
            existing.layer = layer
            existing.cellKey = key
            existing.hardRadius = hard
            existing.bufferRadius = buf
            addToBucket(layer.ordinal, key, unit)
            if (buf > hard + 1e-9) extraBufferCount[layer.ordinal]++
        } else {
            entries[unit.unitId] = Entry(unit, layer, key, hard, buf)
            addToBucket(layer.ordinal, key, unit)
            if (buf > hard + 1e-9) extraBufferCount[layer.ordinal]++
        }
        val li = layer.ordinal
        if (hard > maxHardRadius[li]) maxHardRadius[li] = hard
        if (buf > maxBufferRadius[li]) maxBufferRadius[li] = buf
    }

    /** Updates a unit's cell or layer membership after a coordinate, height, alive, or cargo mutation. */
    fun relocate(unit: MutableUnit) = insert(unit)

    /** Removes a unit from the live spatial index. */
    fun remove(unitId: String) {
        val existing = entries.remove(unitId) ?: return
        val li = existing.layer.ordinal
        if (existing.bufferRadius > existing.hardRadius + 1e-9) extraBufferCount[li]--
        removeFromBucket(li, existing.cellKey, existing.unit)
        if (existing.hardRadius >= maxHardRadius[li] || existing.bufferRadius >= maxBufferRadius[li]) {
            recomputeMaxRadii(li)
        }
    }

    private fun recomputeMaxRadii(layerIndex: Int) {
        var mh = 0.0
        var mb = 0.0
        buckets[layerIndex].forEachValue { list ->
            for (i in 0 until list.size) {
                val u = list[i]
                val h = u.definition.movementCollision.boundingRadius
                val b = u.definition.contactBufferCollision.boundingRadius
                if (h > mh) mh = h
                if (b > mb) mb = b
            }
        }
        maxHardRadius[layerIndex] = mh
        maxBufferRadius[layerIndex] = mb
    }

    internal fun invalidateFrozen() {
        frozenValid = false
        for (li in 0 until LAYER_COUNT) frozenTables[li].reset()
        for (i in 0 until frozenCount) frozenUnits[i] = null
        frozenCount = 0
    }

    internal fun ensureFrozenCapacity(required: Int) {
        if (required <= frozenUnits.size) return
        var cap = frozenUnits.size
        while (cap < required) cap = cap shl 1
        frozenUnits = frozenUnits.copyOf(cap)
        frozenNextInCell = frozenNextInCell.copyOf(cap)
    }


    fun beginStep(
        captureFrozen: Boolean = true,
        canDisplace: ((MutableUnit) -> Boolean)? = null,
    ) = beginStepImpl(captureFrozen, canDisplace)

    fun refreshFrozenUnits(
        changedUnits: List<MutableUnit>,
        canDisplace: ((MutableUnit) -> Boolean)? = null,
    ) = refreshFrozenUnitsImpl(changedUnits, canDisplace)

    fun mightHaveOpposingMover(
        layer: SpatialLayer,
        desDirX: Double,
        desDirY: Double,
        cosThreshold: Double,
    ): Boolean = mightHaveOpposingMoverImpl(layer, desDirX, desDirY, cosThreshold)

    fun hasAnyParkedInGroup(group: Any): Boolean = hasAnyParkedInGroupImpl(group)
    fun markGroupHasParked(group: Any) = markGroupHasParkedImpl(group)
    fun frozenUnit(unitId: String): FrozenSpatialUnit? = frozenUnitImpl(unitId)
    fun frozenLayerUnits(layer: SpatialLayer): List<FrozenSpatialUnit> = frozenLayerUnitsImpl(layer)

    /**
     * Zero-allocation Top-K query into caller-provided [outUnits] and [outDistSq] (each length >= [limit]).
     * Returns the number of matched neighbors `count in 0..limit`, sorted strictly by `(distSq, updateKey)`.
     */
    inline fun queryFrozenTopKInto(
        observer: MutableUnit,
        layer: SpatialLayer,
        radius: Double,
        limit: Int,
        includeBufferPadding: Boolean = false,
        outUnits: Array<FrozenSpatialUnit?>,
        outDistSq: DoubleArray,
        observerSnap: FrozenSpatialUnit? = null,
        visible: (FrozenSpatialUnit) -> Boolean,
    ): Int {
        if (limit <= 0 || radius < 0.0 || !radius.isFinite()) return 0
        ensureFrozenReady()
        val obsSnap = observerSnap ?: frozenUnit(observer.unitId)
        val ox = obsSnap?.posX ?: observer.position.x
        val oy = obsSnap?.posY ?: observer.position.y
        val li = layer.ordinal
        if (isFrozenLayerEmpty(li)) return 0

        val obsBuf = obsSnap?.bufferRadius ?: observer.definition.contactBufferCollision.boundingRadius
        val baseRadius = if (includeBufferPadding) radius + obsBuf else radius
        val fixedMaxDistSq = if (!includeBufferPadding) radius * radius else 0.0
        val pad = if (includeBufferPadding) obsBuf + frozenMaxBufferFor(li) else 0.0
        val searchR = radius + pad
        val x0 = cellCoordOf(ox - searchR)
        val x1 = cellCoordOf(ox + searchR)
        val y0 = cellCoordOf(oy - searchR)
        val y1 = cellCoordOf(oy + searchR)
        val obsId = observer.unitId

        var count = 0
        var worstDist = Double.POSITIVE_INFINITY
        val fUnits = frozenUnitsArray()
        val fNext = frozenNextArray()
        val spanX = x1.toLong() - x0.toLong() + 1L
        val spanY = y1.toLong() - y0.toLong() + 1L
        val touchedBuckets = frozenBucketCount(li)
        if (spanX <= 16L && spanY <= 16L) {
            // Exact center-out Chebyshev ring expansion with mathematically sound ring, edge, and per-cell
            // lower-bound distance pruning: once `count == limit`, any ring/edge/cell whose closest point
            // to `(ox, oy)` strictly exceeds `worstDist` cannot contain a nearer unit.
            val ccx = cellCoordOf(ox)
            val ccy = cellCoordOf(oy)
            val cs = bucketCellSize()
            val maxR = max(max(ccx - x0, x1 - ccx), max(ccy - y0, y1 - ccy))
            var r = 0
            while (r <= maxR) {
                if (r > 0 && count == limit) {
                    val gRight = (ccx + r) * cs - ox
                    val gLeft = ox - (ccx - r + 1) * cs
                    val gDown = (ccy + r) * cs - oy
                    val gUp = oy - (ccy - r + 1) * cs
                    val minGap = min(min(gRight, gLeft), min(gDown, gUp))
                    if (minGap > 0.0 && minGap * minGap > worstDist) break
                }
                if (r == 0) {
                    if (ccx in x0..x1 && ccy in y0..y1) {
                        var cur = frozenHeadAtXY(li, ccx, ccy)
                        while (cur >= 0) {
                            val candidate = fUnits[cur]!!
                            cur = fNext[cur]
                            if (candidate === obsSnap || (obsSnap == null && candidate.unitId == obsId)) continue
                            val dx = candidate.posX - ox
                            val dy = candidate.posY - oy
                            val distSq = dx * dx + dy * dy
                            if (distSq > worstDist) continue
                            if (includeBufferPadding) {
                                val maxDist = baseRadius + candidate.bufferRadius
                                if (distSq > maxDist * maxDist) continue
                            } else if (distSq > fixedMaxDistSq) continue
                            if (distSq == worstDist && count == limit && candidate.updateKey >= outUnits[limit - 1]!!.updateKey) continue
                            if (!visible(candidate)) continue
                            count = insertTopK(candidate, distSq, count, limit, outUnits, outDistSq)
                            if (count == limit) worstDist = outDistSq[limit - 1]
                        }
                    }
                } else {
                    val rMinX = max(x0, ccx - r)
                    val rMaxX = min(x1, ccx + r)
                    val rMinY = max(y0, ccy - r)
                    val rMaxY = min(y1, ccy + r)
                    val topY = ccy - r
                    if (topY in y0..y1) {
                        val dyEdge = oy - (topY + 1) * cs
                        val dyEdgeSq = if (dyEdge > 0.0) dyEdge * dyEdge else 0.0
                        if (dyEdgeSq <= worstDist) {
                            for (cx in rMinX..rMaxX) {
                                if (count == limit) {
                                    val cLoX = cx * cs
                                    val cHiX = cLoX + cs
                                    val dxC = if (ox < cLoX) cLoX - ox else if (ox > cHiX) ox - cHiX else 0.0
                                    if (dxC * dxC + dyEdgeSq > worstDist) continue
                                }
                                var cur = frozenHeadAtXY(li, cx, topY)
                                while (cur >= 0) {
                                    val candidate = fUnits[cur]!!
                                    cur = fNext[cur]
                                    if (candidate === obsSnap || (obsSnap == null && candidate.unitId == obsId)) continue
                                    val dx = candidate.posX - ox
                                    val dy = candidate.posY - oy
                                    val distSq = dx * dx + dy * dy
                                    if (distSq > worstDist) continue
                                    if (includeBufferPadding) {
                                        val maxDist = baseRadius + candidate.bufferRadius
                                        if (distSq > maxDist * maxDist) continue
                                    } else if (distSq > fixedMaxDistSq) continue
                                    if (distSq == worstDist && count == limit && candidate.updateKey >= outUnits[limit - 1]!!.updateKey) continue
                                    if (!visible(candidate)) continue
                                    count = insertTopK(candidate, distSq, count, limit, outUnits, outDistSq)
                                    if (count == limit) worstDist = outDistSq[limit - 1]
                                }
                            }
                        }
                    }
                    val botY = ccy + r
                    if (botY in y0..y1) {
                        val dyEdge = botY * cs - oy
                        val dyEdgeSq = if (dyEdge > 0.0) dyEdge * dyEdge else 0.0
                        if (dyEdgeSq <= worstDist) {
                            for (cx in rMinX..rMaxX) {
                                if (count == limit) {
                                    val cLoX = cx * cs
                                    val cHiX = cLoX + cs
                                    val dxC = if (ox < cLoX) cLoX - ox else if (ox > cHiX) ox - cHiX else 0.0
                                    if (dxC * dxC + dyEdgeSq > worstDist) continue
                                }
                                var cur = frozenHeadAtXY(li, cx, botY)
                                while (cur >= 0) {
                                    val candidate = fUnits[cur]!!
                                    cur = fNext[cur]
                                    if (candidate === obsSnap || (obsSnap == null && candidate.unitId == obsId)) continue
                                    val dx = candidate.posX - ox
                                    val dy = candidate.posY - oy
                                    val distSq = dx * dx + dy * dy
                                    if (distSq > worstDist) continue
                                    if (includeBufferPadding) {
                                        val maxDist = baseRadius + candidate.bufferRadius
                                        if (distSq > maxDist * maxDist) continue
                                    } else if (distSq > fixedMaxDistSq) continue
                                    if (distSq == worstDist && count == limit && candidate.updateKey >= outUnits[limit - 1]!!.updateKey) continue
                                    if (!visible(candidate)) continue
                                    count = insertTopK(candidate, distSq, count, limit, outUnits, outDistSq)
                                    if (count == limit) worstDist = outDistSq[limit - 1]
                                }
                            }
                        }
                    }
                    val innerMinY = max(rMinY, topY + 1)
                    val innerMaxY = min(rMaxY, botY - 1)
                    val leftX = ccx - r
                    if (leftX in x0..x1 && innerMinY <= innerMaxY) {
                        val dxEdge = ox - (leftX + 1) * cs
                        val dxEdgeSq = if (dxEdge > 0.0) dxEdge * dxEdge else 0.0
                        if (dxEdgeSq <= worstDist) {
                            for (cy in innerMinY..innerMaxY) {
                                if (count == limit) {
                                    val cLoY = cy * cs
                                    val cHiY = cLoY + cs
                                    val dyC = if (oy < cLoY) cLoY - oy else if (oy > cHiY) oy - cHiY else 0.0
                                    if (dxEdgeSq + dyC * dyC > worstDist) continue
                                }
                                var cur = frozenHeadAtXY(li, leftX, cy)
                                while (cur >= 0) {
                                    val candidate = fUnits[cur]!!
                                    cur = fNext[cur]
                                    if (candidate === obsSnap || (obsSnap == null && candidate.unitId == obsId)) continue
                                    val dx = candidate.posX - ox
                                    val dy = candidate.posY - oy
                                    val distSq = dx * dx + dy * dy
                                    if (distSq > worstDist) continue
                                    if (includeBufferPadding) {
                                        val maxDist = baseRadius + candidate.bufferRadius
                                        if (distSq > maxDist * maxDist) continue
                                    } else if (distSq > fixedMaxDistSq) continue
                                    if (distSq == worstDist && count == limit && candidate.updateKey >= outUnits[limit - 1]!!.updateKey) continue
                                    if (!visible(candidate)) continue
                                    count = insertTopK(candidate, distSq, count, limit, outUnits, outDistSq)
                                    if (count == limit) worstDist = outDistSq[limit - 1]
                                }
                            }
                        }
                    }
                    val rightX = ccx + r
                    if (rightX in x0..x1 && innerMinY <= innerMaxY) {
                        val dxEdge = rightX * cs - ox
                        val dxEdgeSq = if (dxEdge > 0.0) dxEdge * dxEdge else 0.0
                        if (dxEdgeSq <= worstDist) {
                            for (cy in innerMinY..innerMaxY) {
                                if (count == limit) {
                                    val cLoY = cy * cs
                                    val cHiY = cLoY + cs
                                    val dyC = if (oy < cLoY) cLoY - oy else if (oy > cHiY) oy - cHiY else 0.0
                                    if (dxEdgeSq + dyC * dyC > worstDist) continue
                                }
                                var cur = frozenHeadAtXY(li, rightX, cy)
                                while (cur >= 0) {
                                    val candidate = fUnits[cur]!!
                                    cur = fNext[cur]
                                    if (candidate === obsSnap || (obsSnap == null && candidate.unitId == obsId)) continue
                                    val dx = candidate.posX - ox
                                    val dy = candidate.posY - oy
                                    val distSq = dx * dx + dy * dy
                                    if (distSq > worstDist) continue
                                    if (includeBufferPadding) {
                                        val maxDist = baseRadius + candidate.bufferRadius
                                        if (distSq > maxDist * maxDist) continue
                                    } else if (distSq > fixedMaxDistSq) continue
                                    if (distSq == worstDist && count == limit && candidate.updateKey >= outUnits[limit - 1]!!.updateKey) continue
                                    if (!visible(candidate)) continue
                                    count = insertTopK(candidate, distSq, count, limit, outUnits, outDistSq)
                                    if (count == limit) worstDist = outDistSq[limit - 1]
                                }
                            }
                        }
                    }
                }
                r++
            }
        } else if (spanX > 256L || spanY > 256L || spanX * spanY > touchedBuckets.toLong()) {
            for (bi in 0 until touchedBuckets) {
                var cur = frozenTouchedHeadAt(li, bi)
                while (cur >= 0) {
                    val candidate = fUnits[cur]!!
                    cur = fNext[cur]
                    if (candidate === obsSnap || (obsSnap == null && candidate.unitId == obsId)) continue
                    val dx = candidate.posX - ox
                    val dy = candidate.posY - oy
                    val distSq = dx * dx + dy * dy
                    if (distSq > worstDist) continue
                    if (includeBufferPadding) {
                        val maxDist = baseRadius + candidate.bufferRadius
                        if (distSq > maxDist * maxDist) continue
                    } else if (distSq > fixedMaxDistSq) continue
                    if (distSq == worstDist && count == limit && candidate.updateKey >= outUnits[limit - 1]!!.updateKey) continue
                    if (!visible(candidate)) continue
                    count = insertTopK(candidate, distSq, count, limit, outUnits, outDistSq)
                    if (count == limit) worstDist = outDistSq[limit - 1]
                }
            }
        } else {
            for (cx in x0..x1) {
                for (cy in y0..y1) {
                    var cur = frozenHeadAtXY(li, cx, cy)
                    while (cur >= 0) {
                        val candidate = fUnits[cur]!!
                        cur = fNext[cur]
                        if (candidate === obsSnap || (obsSnap == null && candidate.unitId == obsId)) continue
                        val dx = candidate.posX - ox
                        val dy = candidate.posY - oy
                        val distSq = dx * dx + dy * dy
                        if (distSq > worstDist) continue
                        if (includeBufferPadding) {
                            val maxDist = baseRadius + candidate.bufferRadius
                            if (distSq > maxDist * maxDist) continue
                        } else if (distSq > fixedMaxDistSq) continue
                        if (distSq == worstDist && count == limit && candidate.updateKey >= outUnits[limit - 1]!!.updateKey) continue
                        if (!visible(candidate)) continue
                        count = insertTopK(candidate, distSq, count, limit, outUnits, outDistSq)
                        if (count == limit) worstDist = outDistSq[limit - 1]
                    }
                }
            }
        }
        return count
    }

    @PublishedApi internal fun insertTopK(
        candidate: FrozenSpatialUnit,
        distSq: Double,
        currentCount: Int,
        limit: Int,
        outUnits: Array<FrozenSpatialUnit?>,
        outDistSq: DoubleArray,
    ): Int {
        var count = currentCount
        var ins = count
        if (count < limit) {
            count++
        } else {
            ins = limit - 1
        }
        while (ins > 0) {
            val prevDist = outDistSq[ins - 1]
            if (distSq > prevDist) break
            val prevUnit = outUnits[ins - 1]!!
            if (distSq == prevDist && candidate.updateKey >= prevUnit.updateKey) break
            outDistSq[ins] = prevDist
            outUnits[ins] = prevUnit
            ins--
        }
        outDistSq[ins] = distSq
        outUnits[ins] = candidate
        return count
    }

    @PublishedApi internal fun ensureFrozenReady() {
        if (!frozenValid) beginStep(captureFrozen = true)
    }

    @PublishedApi internal fun isFrozenLayerEmpty(li: Int): Boolean = frozenTables[li].isEmpty()
    @PublishedApi internal fun bucketCellSize(): Double = cellSize
    @PublishedApi internal fun frozenBucketCount(li: Int): Int = frozenTables[li].touchedCount
    @PublishedApi internal fun frozenTouchedHeadAt(li: Int, index: Int): Int = frozenTables[li].headAtTouched(index)
    @PublishedApi internal fun frozenMaxBufferFor(li: Int): Double = frozenMaxBufferRadius[li]
    @PublishedApi internal fun frozenHeadAt(li: Int, key: Long): Int = frozenTables[li].headOf(key)
    @PublishedApi internal fun frozenHeadAtXY(li: Int, cx: Int, cy: Int): Int = frozenTables[li].headOfXY(cx, cy)
    @PublishedApi internal fun frozenUnitsArray(): Array<FrozenSpatialUnit?> = frozenUnits
    @PublishedApi internal fun frozenNextArray(): IntArray = frozenNextInCell
    @PublishedApi internal fun frozenUnitAt(idx: Int): FrozenSpatialUnit = checkNotNull(frozenUnits[idx])
    @PublishedApi internal fun frozenNextAt(idx: Int): Int = frozenNextInCell[idx]

    /**
     * Queries the step-start frozen snapshot for the deterministic Top-K nearest visible neighbors
     * within [radius]. Never truncates to empty or returns null under dense crowds.
     */
    fun queryFrozenTopK(
        observer: MutableUnit,
        layer: SpatialLayer,
        radius: Double,
        limit: Int,
        includeBufferPadding: Boolean = false,
        visible: (FrozenSpatialUnit) -> Boolean,
    ): List<FrozenSpatialUnit> {
        if (limit <= 0 || radius < 0.0 || !radius.isFinite()) return emptyList()
        if (limit > scratchTopUnits.size) {
            var cap = scratchTopUnits.size
            while (cap < limit) cap = cap shl 1
            scratchTopUnits = arrayOfNulls(cap)
            scratchTopDistSq = DoubleArray(cap)
        }
        val uBuf = scratchTopUnits
        val dBuf = scratchTopDistSq
        val count = queryFrozenTopKInto(observer, layer, radius, limit, includeBufferPadding, uBuf, dBuf, observerSnap = null, visible = visible)
        if (count == 0) return emptyList()
        val result = ArrayList<FrozenSpatialUnit>(count)
        for (i in 0 until count) {
            result.add(checkNotNull(uBuf[i]))
            uBuf[i] = null
        }
        return result
    }

    /**
     * Zero-allocation callback visitor for live bounds queries when the caller does not depend
     * on [MutableUnit.updateKey] iteration order. Returning `true` stops iteration early.
     */
    inline fun forEachInBoundsUnordered(
        layer: SpatialLayer,
        minX: Double,
        maxX: Double,
        minY: Double,
        maxY: Double,
        useBufferRadius: Boolean = false,
        visitor: (MutableUnit) -> Boolean,
    ) {
        val li = layer.ordinal
        val layerMap = bucketsFor(li)
        if (layerMap.isEmpty() || minX > maxX || minY > maxY) return
        val pad = maxRadiusFor(li, useBufferRadius)
        val x0 = cellCoordOf(minX - pad)
        val x1 = cellCoordOf(maxX + pad)
        val y0 = cellCoordOf(minY - pad)
        val y1 = cellCoordOf(maxY + pad)
        val spanX = x1.toLong() - x0.toLong() + 1L
        val spanY = y1.toLong() - y0.toLong() + 1L
        if (!minX.isFinite() || !maxX.isFinite() || !minY.isFinite() || !maxY.isFinite() ||
            spanX > 256L || spanY > 256L || spanX * spanY > layerMap.size.toLong() * 4L + 16L
        ) {
            layerMap.forEachValue { list ->
                for (i in 0 until list.size) {
                    val u = list[i]
                    val r = if (useBufferRadius) u.definition.bufferBoundingRadius else u.definition.hardBoundingRadius
                    val ux = u.position.x
                    val uy = u.position.y
                    if (ux + r >= minX && ux - r <= maxX && uy + r >= minY && uy - r <= maxY) {
                        if (visitor(u)) return
                    }
                }
            }
            return
        }
        val rowBits = occBitsFor(li)
        if (x0 in 0..x1 && x1 < OCC_DIM && y0 in 0..y1 && y1 < OCC_DIM) {
            val flatLayer = flatBucketsFor(li)
            val len = x1 - x0 + 1
            val xMask = if (len >= 64) -1L else ((1L shl len) - 1L) shl x0
            for (cy in y0..y1) {
                var bits = rowBits[cy] and xMask
                if (bits == 0L) continue
                val rowOff = cy shl 6
                while (bits != 0L) {
                    val cx = java.lang.Long.numberOfTrailingZeros(bits)
                    bits = bits and (bits - 1L)
                    val list = flatLayer[rowOff or cx] ?: continue
                    for (i in 0 until list.size) {
                        val u = list[i]
                        val r = if (useBufferRadius) u.definition.bufferBoundingRadius else u.definition.hardBoundingRadius
                        val ux = u.position.x
                        val uy = u.position.y
                        if (ux + r >= minX && ux - r <= maxX && uy + r >= minY && uy - r <= maxY) {
                            if (visitor(u)) return
                        }
                    }
                }
            }
            return
        }
        for (cx in x0..x1) {
            for (cy in y0..y1) {
                val list = layerMap[packKeyOf(cx, cy)] ?: continue
                for (i in 0 until list.size) {
                    val u = list[i]
                    val r = if (useBufferRadius) u.definition.bufferBoundingRadius else u.definition.hardBoundingRadius
                    val ux = u.position.x
                    val uy = u.position.y
                    if (ux + r >= minX && ux - r <= maxX && uy + r >= minY && uy - r <= maxY) {
                        if (visitor(u)) return
                    }
                }
            }
        }
    }

    @PublishedApi internal fun bucketsFor(li: Int): LongObjectTable<ArrayList<MutableUnit>> = buckets[li]
    @PublishedApi internal fun flatBucketsFor(li: Int): Array<ArrayList<MutableUnit>?> = flatBuckets[li]
    @PublishedApi internal fun occBitsFor(li: Int): LongArray = occBits[li]
    @PublishedApi internal fun maxRadiusFor(li: Int, useBufferRadius: Boolean): Double =
        if (useBufferRadius) maxBufferRadius[li] else maxHardRadius[li]
    @PublishedApi internal fun cellCoordOf(v: Double): Int = floor(v / cellSize).toInt()
    @PublishedApi internal fun packKeyOf(cx: Int, cy: Int): Long = packKey(cx, cy)


    /** Zero-allocation unordered visitor across all units in [layer] (for order-independent set/map aggregation). */
    inline fun forEachInLayerUnordered(layer: SpatialLayer, visitor: (MutableUnit) -> Unit) {
        val layerMap = bucketsFor(layer.ordinal)
        if (layerMap.isEmpty()) return
        layerMap.forEachValue { list ->
            for (i in 0 until list.size) {
                visitor(list[i])
            }
        }
    }



    fun queryFrozenBounds(
        layer: SpatialLayer,
        minX: Double,
        maxX: Double,
        minY: Double,
        maxY: Double,
        useBufferRadius: Boolean = false,
        visible: (FrozenSpatialUnit) -> Boolean = { true },
    ): List<FrozenSpatialUnit> = queryFrozenBoundsImpl(layer, minX, maxX, minY, maxY, useBufferRadius, visible)

    fun queryBounds(
        layer: SpatialLayer,
        minX: Double,
        maxX: Double,
        minY: Double,
        maxY: Double,
        useBufferRadius: Boolean = false,
    ): List<MutableUnit> = queryBoundsImpl(layer, minX, maxX, minY, maxY, useBufferRadius)

    fun querySwept(
        layer: SpatialLayer,
        start: Position,
        end: Position,
        moverRadius: Double,
        useBufferRadius: Boolean = false,
    ): List<MutableUnit> = querySweptImpl(layer, start, end, moverRadius, useBufferRadius)

    fun queryAllLayersCenterBox(center: Position, radius: Double): List<MutableUnit> =
        queryAllLayersCenterBoxImpl(center, radius)

    /** Zero-allocation center-box visitor across all spatial layers (caller handles deterministic tie-breaking). */
    inline fun forEachInAllLayersCenterBoxUnordered(
        center: Position,
        radius: Double,
        visitor: (MutableUnit) -> Unit,
    ) {
        if (!radius.isFinite() || radius < 0.0) return
        val minX = center.x - radius
        val maxX = center.x + radius
        val minY = center.y - radius
        val maxY = center.y + radius
        val x0 = cellCoordOf(minX)
        val x1 = cellCoordOf(maxX)
        val y0 = cellCoordOf(minY)
        val y1 = cellCoordOf(maxY)
        val spanX = x1.toLong() - x0.toLong() + 1L
        val spanY = y1.toLong() - y0.toLong() + 1L
        for (li in 0 until 3) {
            val layerMap = bucketsFor(li)
            if (layerMap.isEmpty()) continue
            if (spanX > 256L || spanY > 256L || spanX * spanY > layerMap.size.toLong()) {
                layerMap.forEachValue { list ->
                    for (i in 0 until list.size) {
                        val u = list[i]
                        if (u.position.x >= minX && u.position.x <= maxX &&
                            u.position.y >= minY && u.position.y <= maxY
                        ) {
                            visitor(u)
                        }
                    }
                }
            } else {
                for (cx in x0..x1) {
                    for (cy in y0..y1) {
                        val list = layerMap[packKeyOf(cx, cy)] ?: continue
                        for (i in 0 until list.size) {
                            val u = list[i]
                            if (u.position.x >= minX && u.position.x <= maxX &&
                                u.position.y >= minY && u.position.y <= maxY
                            ) {
                                visitor(u)
                            }
                        }
                    }
                }
            }
        }
    }

    fun queryAllLayersBounds(
        minX: Double,
        maxX: Double,
        minY: Double,
        maxY: Double,
        extraMargin: Double = 0.0,
    ): List<MutableUnit> = queryAllLayersBoundsImpl(minX, maxX, minY, maxY, extraMargin)

    fun allInLayer(layer: SpatialLayer): List<MutableUnit> = allInLayerImpl(layer)
    fun validate(units: Map<String, MutableUnit>) = validateImpl(units)

    private fun addToBucket(layerIndex: Int, key: Long, unit: MutableUnit) {
        val bucket = buckets[layerIndex].getOrPut(key) {
            val created = bucketListPool.removeLastOrNull() ?: ArrayList(16)
            val cx = (key shr 32).toInt()
            val cy = key.toInt()
            if ((cx or cy) >= 0 && cx < OCC_DIM && cy < OCC_DIM) {
                occBits[layerIndex][cy] = occBits[layerIndex][cy] or (1L shl cx)
                flatBuckets[layerIndex][(cy shl 6) or cx] = created
            }
            created
        }
        var idx = bucket.size
        while (idx > 0 && bucket[idx - 1].updateKey > unit.updateKey) {
            idx--
        }
        bucket.add(idx, unit)
    }

    private fun removeFromBucket(layerIndex: Int, key: Long, unit: MutableUnit) {
        val layerMap = buckets[layerIndex]
        val bucket = layerMap[key] ?: return
        for (i in 0 until bucket.size) {
            if (bucket[i] === unit || bucket[i].unitId == unit.unitId) {
                bucket.removeAt(i)
                break
            }
        }
        if (bucket.isEmpty()) {
            layerMap.remove(key)
            val cx = (key shr 32).toInt()
            val cy = key.toInt()
            if ((cx or cy) >= 0 && cx < OCC_DIM && cy < OCC_DIM) {
                occBits[layerIndex][cy] = occBits[layerIndex][cy] and (1L shl cx).inv()
                flatBuckets[layerIndex][(cy shl 6) or cx] = null
            }
            if (bucketListPool.size < 512) bucketListPool.addLast(bucket)
        }
    }

    internal fun cellCoord(v: Double): Int = floor(v / cellSize).toInt()
    internal fun cellKey(x: Double, y: Double): Long = packKey(cellCoord(x), cellCoord(y))

    companion object {
        const val DEFAULT_CELL_SIZE = 96.0
        @PublishedApi internal const val OCC_DIM = 64
        internal val LAYER_COUNT = SpatialLayer.entries.size

        internal val UNIT_KEY_COMPARATOR = Comparator<MutableUnit> { a, b -> a.updateKey.compareTo(b.updateKey) }
        internal val FROZEN_KEY_COMPARATOR = Comparator<FrozenSpatialUnit> { a, b -> a.updateKey.compareTo(b.updateKey) }

        internal fun packKey(cx: Int, cy: Int): Long = (cx.toLong() shl 32) or (cy.toLong() and 0xFFFFFFFFL)

        fun layerOf(unit: MutableUnit): SpatialLayer? {
            if (!unit.alive || unit.reclaimed || unit.carriedBy != null) return null
            if (unit.attachment != null) {
                return when {
                    UnitLocomotion.isUnderwater(unit) -> SpatialLayer.SUBMERGED
                    UnitLocomotion.isFlying(unit) -> SpatialLayer.AIR
                    else -> SpatialLayer.SURFACE
                }
            }
            if (unit.definition.building != null) {
                return if (UnitLocomotion.isUnderwater(unit)) SpatialLayer.SUBMERGED else SpatialLayer.SURFACE
            }
            val contactLayer = UnitContact.layer(unit)
            if (contactLayer != null) return SpatialLayer.fromContact(contactLayer)
            return if (unit.definition.movement.type == MovementType.AIR) SpatialLayer.AIR else null
        }
    }
}
