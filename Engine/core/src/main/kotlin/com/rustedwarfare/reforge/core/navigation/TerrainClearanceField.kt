package com.rustedwarfare.reforge.core.navigation

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Immutable terrain clearance distance field and lazy 4-connected component topology attached to
 * a [PlanningTerrain] snapshot (`ENG-P023-005` H-09 chunked copy-on-write & local-window cache).
 *
 * - [chunks] holds per-cell Chebyshev (L-infinity) distance in tiles to the **nearest blocked
 *   obstacle cell only** (map borders are checked separately by [allowsCenter] / [allowsDiskClearance]),
 *   partitioned into fixed `1024`-cell (`2 KB`) copy-on-write blocks so local fog/building deltas
 *   clone only touched blocks instead of copying `245 KB` across `350x350` on every step:
 *   - `0`: cell itself is blocked
 *   - `1`: cell is passable and at least one 8-neighbor is blocked
 *   - `k`: all in-bounds cells within Chebyshev distance `<= k - 1` are passable
 *   - [MAX_CLEARANCE] (`32767`): no blocked cell exists within 32766 tiles (e.g. completely open map)
 * - [baseComponents] and [bandComponents] are computed lazily on first connectivity query, carried
 *   forward via exact canonical ID invariance checks on local obstacle additions, and bounded per
 *   component AABB so [componentTouchesUnknown] inspects only the queried island's bounding box.
 */
internal class TerrainClearanceField private constructor(
    val width: Int,
    val height: Int,
    private val chunks: Array<ShortArray>,
    precomputedBaseComponents: ComponentTable? = null,
    precomputedBandComponents: HashMap<Int, ComponentTable>? = null,
) {
    internal class ComponentTable(
        val chunks: Array<IntArray>,
        val maxId: Int,
        val minSeed: IntArray,
        val bounds: IntArray,
        val toBase: IntArray? = null,
    ) {
        fun get(index: Int): Int = chunks[index ushr CHUNK_SHIFT][index and CHUNK_MASK]
    }

    private val componentCacheLock = Any()
    @Volatile
    private var baseComponents: ComponentTable? = precomputedBaseComponents
    @Volatile
    private var cachedFogStateRef: FogKnowledgeState? = null
    @Volatile
    private var baseComponentTouchesState: ByteArray? = null
    private var bandComponents: HashMap<Int, ComponentTable>? = precomputedBandComponents

    /**
     * Exact Chebyshev clearance in tile rings to the nearest blocked obstacle cell (excluding map
     * borders; map border containment is checked separately via [allowsCenter]).
     */
    fun clearanceRings(col: Int, row: Int): Int {
        val index = row * width + col
        return chunks[index ushr CHUNK_SHIFT][index and CHUNK_MASK].toInt() and 0xFFFF
    }

    fun clearanceRingsAt(index: Int): Int =
        chunks[index ushr CHUNK_SHIFT][index and CHUNK_MASK].toInt() and 0xFFFF

    /**
     * Returns true iff cell `(col, row)` is passable and its center `(col + 0.5)*tileWidth, (row + 0.5)*tileHeight`
     * lies within map bounds inset by [radius], matching [AuthorizedNavigationTerrain.allowsCenter].
     */
    fun allowsCenter(col: Int, row: Int, tileWidth: Int, tileHeight: Int, radius: Double): Boolean {
        if (!radius.isFinite() || radius < 0.0) return false
        val idx = row * width + col
        if (chunks[idx ushr CHUNK_SHIFT][idx and CHUNK_MASK].toInt() == 0) return false
        val cx = (col + 0.5) * tileWidth
        val cy = (row + 0.5) * tileHeight
        val mapW = width.toDouble() * tileWidth
        val mapH = height.toDouble() * tileHeight
        return cx >= radius && cy >= radius && cx <= mapW - radius && cy <= mapH - radius
    }

    /**
     * Strict physical disk clearance check in O(1): returns true when a disk of [radius] centered
     * at `(col, row)` clears both map edges ([allowsCenter]) and all blocked obstacle tiles
     * ([clearanceRings] >= required Chebyshev rings).
     */
    fun allowsDiskClearance(col: Int, row: Int, tileWidth: Int, tileHeight: Int, radius: Double): Boolean {
        if (!allowsCenter(col, row, tileWidth, tileHeight, radius)) return false
        val minTile = min(tileWidth, tileHeight).toDouble()
        val extraRings = if (radius <= minTile * 0.5) 0 else ceil((radius - minTile * 0.5) / minTile).toInt()
        val required = 1 + extraRings
        return clearanceRings(col, row) >= required
    }

    private fun ensureBaseComponents(): ComponentTable {
        baseComponents?.let { return it }
        synchronized(componentCacheLock) {
            baseComponents?.let { return it }
            val built = computeComponents(width, height, chunks, 1, null)
            baseComponents = built
            return built
        }
    }

    /**
     * O(1) cached per-component query (computed lazily over only [baseCompId]'s bounding box on first
     * miss per [FogKnowledgeState]) returning whether base 4-connected passable component [baseCompId]
     * (`>= 1`) contains or orthogonally borders any unexplored fog cell.
     */
    fun componentTouchesUnknown(baseCompId: Int, fog: FogKnowledgeState?): Boolean {
        if (fog == null || baseCompId <= 0) return false
        val comp = ensureBaseComponents()
        if (baseCompId > comp.maxId) return false

        var stateArr = if (cachedFogStateRef === fog) baseComponentTouchesState else null
        if (stateArr != null && baseCompId < stateArr.size) {
            val cached = stateArr[baseCompId].toInt()
            if (cached != 0) return cached == 2
        }
        synchronized(componentCacheLock) {
            if (cachedFogStateRef !== fog || baseComponentTouchesState == null || baseComponentTouchesState!!.size <= comp.maxId) {
                stateArr = ByteArray(comp.maxId + 1)
                baseComponentTouchesState = stateArr
                cachedFogStateRef = fog
            } else {
                stateArr = baseComponentTouchesState
            }
            val arr = checkNotNull(stateArr)
            val existing = arr[baseCompId].toInt()
            if (existing != 0) return existing == 2
            val touches = computeSingleComponentTouchesUnknown(width, height, comp, baseCompId, fog)
            arr[baseCompId] = if (touches) 2 else 1
            return touches
        }
    }

    /**
     * O(1) query returning whether the underlying 1-ring passable island containing [compId] at
     * [minRings] (`>= 1`) contains or borders any unexplored fog cell under [fog].
     */
    fun bandComponentTouchesUnknown(minRings: Int, compId: Int, fog: FogKnowledgeState?): Boolean {
        if (fog == null || compId <= 0) return false
        if (minRings <= 1) return componentTouchesUnknown(compId, fog)
        val table = componentsForRings(minRings)
        val mapping = table.toBase ?: return false
        val baseId = if (compId < mapping.size) mapping[compId] else 0
        return componentTouchesUnknown(baseId, fog)
    }

    /**
     * Returns the 4-connected component id for cell `(col, row)` on the base passability graph
     * (`clearance >= 1`), or `0` if blocked.
     */
    fun componentId(col: Int, row: Int): Int = ensureBaseComponents().get(row * width + col)

    /**
     * Returns the 4-connected component id for cell `(col, row)` under minimum Chebyshev ring
     * threshold [minRings] (`>= 1`).
     */
    fun componentId(col: Int, row: Int, minRings: Int): Int {
        if (minRings <= 1) return componentId(col, row)
        return componentsForRings(minRings).get(row * width + col)
    }

    internal fun componentTableFor(minRings: Int): ComponentTable =
        if (minRings <= 1) ensureBaseComponents() else componentsForRings(minRings)

    /**
     * Conservative O(1) 4-connected reachability test between `(startCol, startRow)` and
     * `(goalCol, goalRow)` on the base passability graph (`clearance >= 1`) or wider ring band.
     */
    fun isConnected(startCol: Int, startRow: Int, goalCol: Int, goalRow: Int, minRings: Int = 1): Boolean {
        val sc = componentId(startCol, startRow, minRings)
        if (sc == 0) return false
        return sc == componentId(goalCol, goalRow, minRings)
    }

    private fun componentsForRings(minRings: Int): ComponentTable {
        val baseComp = ensureBaseComponents()
        synchronized(componentCacheLock) {
            val map = bandComponents ?: HashMap<Int, ComponentTable>(2).also { bandComponents = it }
            map[minRings]?.let { return it }
            val table = computeComponents(width, height, chunks, minRings, baseComp)
            map[minRings] = table
            return table
        }
    }

    fun withChangedCells(
        newBlocked: BooleanArray,
        changedIndices: IntArray,
    ): TerrainClearanceField = withChangedCells(TopologyBitMask.fromBooleanArray(newBlocked), changedIndices)

    /**
     * Incrementally updates the Chebyshev clearance field after [changedIndices] flip their
     * blocked state in [newBlocked]. Uses copy-on-write 1024-cell chunks and carries forward
     * canonical component tables whenever local obstacle additions preserve component seeds & connectivity.
     */
    fun withChangedCells(
        newBlocked: TopologyBitMask,
        changedIndices: IntArray,
    ): TerrainClearanceField {
        if (changedIndices.isEmpty()) return this
        val total = width * height
        if (changedIndices.size * 8 >= total) {
            val rebuilt = computeChebyshevClearanceChunks(width, height, newBlocked)
            return TerrainClearanceField(width, height, rebuilt)
        }
        val nextChunks = incrementalUpdateClearanceChunked(width, height, newBlocked, chunks, changedIndices)
        val priorBase = baseComponents
        val nextBase = if (priorBase != null && changedIndices.size <= MAX_COMPONENT_INCREMENTAL_DELTA) {
            tryUpdateComponentsOnThresholdDrop(
                width = width,
                height = height,
                prior = priorBase,
                candidateIndices = changedIndices,
                candidateCount = changedIndices.size,
                isNowPassable = { idx -> !newBlocked[idx] },
            )
        } else null

        var nextBands: HashMap<Int, ComponentTable>? = null
        if (nextBase != null && changedIndices.size <= MAX_BAND_INCREMENTAL_DELTA) {
            val priorBandsSnapshot = synchronized(componentCacheLock) {
                bandComponents?.entries?.toList()
            }
            if (!priorBandsSnapshot.isNullOrEmpty()) {
                val scratch = scratchPool.get()
                for ((rings, priorTable) in priorBandsSnapshot) {
                    if (rings !in 2..MAX_INCREMENTAL_BAND_RINGS) continue
                    val halo = rings - 1
                    val candCount = collectThresholdCandidates(width, height, changedIndices, halo, scratch)
                    if (candCount < 0) continue
                    val updatedBand = tryUpdateComponentsOnThresholdDrop(
                        width = width,
                        height = height,
                        prior = priorTable,
                        candidateIndices = scratch.candBuf,
                        candidateCount = candCount,
                        isNowPassable = { idx ->
                            (nextChunks[idx ushr CHUNK_SHIFT][idx and CHUNK_MASK].toInt() and 0xFFFF) >= rings
                        },
                    )
                    if (updatedBand != null) {
                        val map = nextBands ?: HashMap<Int, ComponentTable>(priorBandsSnapshot.size).also { nextBands = it }
                        map[rings] = updatedBand
                    }
                }
            }
        }

        return TerrainClearanceField(
            width = width,
            height = height,
            chunks = nextChunks,
            precomputedBaseComponents = nextBase,
            precomputedBandComponents = nextBands,
        )
    }

    companion object {
        const val MAX_CLEARANCE: Int = 32_767
        private const val CHUNK_SHIFT: Int = 10
        private const val CHUNK_SIZE: Int = 1 shl CHUNK_SHIFT
        private const val CHUNK_MASK: Int = CHUNK_SIZE - 1
        private const val MAX_COMPONENT_INCREMENTAL_DELTA: Int = 128
        private const val MAX_BAND_INCREMENTAL_DELTA: Int = 64
        private const val MAX_INCREMENTAL_BAND_RINGS: Int = 6
        private const val LOCAL_CONNECTIVITY_BFS_LIMIT: Int = 512

        private class BrushfireScratch {
            var queue: IntArray = IntArray(256)
            var invalidated: BooleanArray = BooleanArray(0)
            var oldVal: ShortArray = ShortArray(0)
            var hCells: IntArray = IntArray(256)
            var hVals: IntArray = IntArray(256)
            var markStamp: IntArray = IntArray(0)
            var currentStamp: Int = 0
            var candBuf: IntArray = IntArray(256)
            var clusterBuf: IntArray = IntArray(128)
            var neighborBuf: IntArray = IntArray(256)

            fun ensureStampBudget(totalCells: Int, requiredStamps: Int) {
                if (markStamp.size < totalCells) {
                    markStamp = IntArray(totalCells)
                    currentStamp = 0
                } else if (currentStamp < 0 || currentStamp > Int.MAX_VALUE - requiredStamps) {
                    markStamp.fill(0)
                    currentStamp = 0
                }
            }

            fun nextStampUnchecked(): Int = ++currentStamp

            fun ensureQueueCapacity(required: Int) {
                if (required <= queue.size) return
                var cap = queue.size.coerceAtLeast(256)
                while (cap < required) cap = cap shl 1
                queue = queue.copyOf(cap)
            }

            fun ensureCandCapacity(required: Int) {
                if (required <= candBuf.size) return
                var cap = candBuf.size.coerceAtLeast(256)
                while (cap < required) cap = cap shl 1
                candBuf = candBuf.copyOf(cap)
            }

            fun ensureRaiseMasks(n: Int) {
                if (invalidated.size < n) {
                    invalidated = BooleanArray(n)
                    oldVal = ShortArray(n)
                }
            }

            fun ensureHeapCapacity(required: Int) {
                if (required <= hCells.size) return
                var cap = hCells.size.coerceAtLeast(256)
                while (cap < required) cap = cap shl 1
                hCells = hCells.copyOf(cap)
                hVals = hVals.copyOf(cap)
            }
        }

        private val scratchPool: ThreadLocal<BrushfireScratch> = ThreadLocal.withInitial { BrushfireScratch() }

        internal fun forceScratchStampNearWrapForTest(totalCells: Int, stampValue: Int) {
            val scratch = scratchPool.get()
            if (scratch.markStamp.size < totalCells) {
                scratch.markStamp = IntArray(totalCells)
            } else {
                scratch.markStamp.fill(0)
            }
            scratch.currentStamp = stampValue
        }

        fun build(width: Int, height: Int, blocked: BooleanArray): TerrainClearanceField =
            build(width, height, TopologyBitMask.fromBooleanArray(blocked))

        fun build(width: Int, height: Int, blocked: TopologyBitMask): TerrainClearanceField {
            val chunks = computeChebyshevClearanceChunks(width, height, blocked)
            return TerrainClearanceField(width, height, chunks)
        }

        private fun packShortChunks(flat: ShortArray): Array<ShortArray> {
            val total = flat.size
            val chunkCount = (total + CHUNK_SIZE - 1) ushr CHUNK_SHIFT
            return Array(chunkCount) { cIdx ->
                val start = cIdx shl CHUNK_SHIFT
                val end = min(total, start + CHUNK_SIZE)
                flat.copyOfRange(start, end)
            }
        }

        /**
         * Two-pass exact Chebyshev (L-infinity) distance transform to nearest blocked cell in O(W*H),
         * packed into 1024-cell COW chunks.
         */
        private fun computeChebyshevClearanceChunks(width: Int, height: Int, blocked: TopologyBitMask): Array<ShortArray> {
            val n = width * height
            val dist = ShortArray(n)
            val inf = MAX_CLEARANCE
            // Pass 1: top-left to bottom-right
            for (y in 0 until height) {
                val rowOff = y * width
                for (x in 0 until width) {
                    val idx = rowOff + x
                    if (blocked[idx]) {
                        dist[idx] = 0
                    } else {
                        var best = inf
                        if (x > 0) {
                            val d = (dist[idx - 1].toInt() and 0xFFFF) + 1
                            if (d < best) best = d
                        }
                        if (y > 0) {
                            val up = idx - width
                            val dUp = (dist[up].toInt() and 0xFFFF) + 1
                            if (dUp < best) best = dUp
                            if (x > 0) {
                                val dUl = (dist[up - 1].toInt() and 0xFFFF) + 1
                                if (dUl < best) best = dUl
                            }
                            if (x + 1 < width) {
                                val dUr = (dist[up + 1].toInt() and 0xFFFF) + 1
                                if (dUr < best) best = dUr
                            }
                        }
                        dist[idx] = best.coerceAtMost(inf).toShort()
                    }
                }
            }
            // Pass 2: bottom-right to top-left
            for (y in height - 1 downTo 0) {
                val rowOff = y * width
                for (x in width - 1 downTo 0) {
                    val idx = rowOff + x
                    var best = dist[idx].toInt() and 0xFFFF
                    if (best == 0) continue
                    if (x + 1 < width) {
                        val d = (dist[idx + 1].toInt() and 0xFFFF) + 1
                        if (d < best) best = d
                    }
                    if (y + 1 < height) {
                        val dn = idx + width
                        val dDn = (dist[dn].toInt() and 0xFFFF) + 1
                        if (dDn < best) best = dDn
                        if (x > 0) {
                            val dDl = (dist[dn - 1].toInt() and 0xFFFF) + 1
                            if (dDl < best) best = dDl
                        }
                        if (x + 1 < width) {
                            val dDr = (dist[dn + 1].toInt() and 0xFFFF) + 1
                            if (dDr < best) best = dDr
                        }
                    }
                    dist[idx] = best.coerceAtMost(inf).toShort()
                }
            }
            return packShortChunks(dist)
        }

        /**
         * Exact local incremental brushfire update over copy-on-write 1024-cell chunks:
         * - Clones only chunks whose clearance values actually mutate;
         * - If a wave on a vast empty map expands past `n ushr 2` cells, seamlessly switches to the
         *   cache-linear 2-pass sweep (`computeChebyshevClearanceChunks`) for exact bit-for-bit parity.
         */
        private fun incrementalUpdateClearanceChunked(
            width: Int,
            height: Int,
            blocked: TopologyBitMask,
            priorChunks: Array<ShortArray>,
            changedIndices: IntArray,
        ): Array<ShortArray> {
            val n = width * height
            val inf = MAX_CLEARANCE
            var hasLower = false
            var hasRaise = false
            for (idx in changedIndices) {
                if (blocked[idx]) hasLower = true else hasRaise = true
            }
            val nextChunks = priorChunks.clone()
            val clonedChunk = BooleanArray(nextChunks.size)
            val fallbackWaveLimit = max(512, n ushr 2)

            fun getDist(idx: Int): Int =
                nextChunks[idx ushr CHUNK_SHIFT][idx and CHUNK_MASK].toInt() and 0xFFFF

            fun setDist(idx: Int, value: Int) {
                val cIdx = idx ushr CHUNK_SHIFT
                var chunk = nextChunks[cIdx]
                if (!clonedChunk[cIdx]) {
                    chunk = chunk.copyOf()
                    nextChunks[cIdx] = chunk
                    clonedChunk[cIdx] = true
                }
                chunk[idx and CHUNK_MASK] = value.toShort()
            }

            val scratch = scratchPool.get()

            // Phase A: handle newly unblocked cells (raise clearance in affected cone)
            if (hasRaise) {
                scratch.ensureRaiseMasks(n)
                val invalidated = scratch.invalidated
                val oldVal = scratch.oldVal
                var head = 0
                var tail = 0

                fun enqueueRaise(cell: Int) {
                    if (tail == scratch.queue.size) scratch.ensureQueueCapacity(tail + 1)
                    scratch.queue[tail++] = cell
                }

                for (idx in changedIndices) {
                    if (!blocked[idx] && !invalidated[idx] && getDist(idx) == 0) {
                        oldVal[idx] = 0
                        setDist(idx, inf)
                        invalidated[idx] = true
                        enqueueRaise(idx)
                    }
                }
                while (head < tail) {
                    if (tail > fallbackWaveLimit) {
                        for (k in 0 until tail) invalidated[scratch.queue[k]] = false
                        return computeChebyshevClearanceChunks(width, height, blocked)
                    }
                    val cur = scratch.queue[head++]
                    val curOld = oldVal[cur].toInt() and 0xFFFF
                    if (curOld >= inf) continue
                    val nextTarget = curOld + 1
                    val cx = cur % width
                    val cy = cur / width
                    val minY = max(0, cy - 1)
                    val maxY = min(height - 1, cy + 1)
                    val minX = max(0, cx - 1)
                    val maxX = min(width - 1, cx + 1)
                    for (ny in minY..maxY) {
                        val rowOff = ny * width
                        for (nx in minX..maxX) {
                            val ni = rowOff + nx
                            if (ni == cur || invalidated[ni] || blocked[ni]) continue
                            val nd = getDist(ni)
                            if (nd == nextTarget) {
                                oldVal[ni] = nd.toShort()
                                setDist(ni, inf)
                                invalidated[ni] = true
                                enqueueRaise(ni)
                            }
                        }
                    }
                }
                val reseedCount = tail
                val queue = scratch.queue
                if (reseedCount > 0) {
                    var heapSize = 0
                    fun pushGrow(cell: Int, v: Int) {
                        if (heapSize == scratch.hCells.size) {
                            scratch.ensureHeapCapacity(heapSize + 1)
                        }
                        val hCells = scratch.hCells
                        val hVals = scratch.hVals
                        var i = heapSize++
                        hCells[i] = cell
                        hVals[i] = v
                        while (i > 0) {
                            val p = (i - 1) ushr 1
                            if (hVals[p] <= hVals[i]) break
                            val tc = hCells[p]; hCells[p] = hCells[i]; hCells[i] = tc
                            val tv = hVals[p]; hVals[p] = hVals[i]; hVals[i] = tv
                            i = p
                        }
                    }
                    fun popGrow(): Int {
                        val hCells = scratch.hCells
                        val hVals = scratch.hVals
                        val top = hCells[0]
                        val last = --heapSize
                        if (last > 0) {
                            hCells[0] = hCells[last]
                            hVals[0] = hVals[last]
                            var i = 0
                            while (true) {
                                val l = (i shl 1) + 1
                                if (l >= last) break
                                val r = l + 1
                                val best = if (r < last && hVals[r] < hVals[l]) r else l
                                if (hVals[i] <= hVals[best]) break
                                val tc = hCells[i]; hCells[i] = hCells[best]; hCells[best] = tc
                                val tv = hVals[i]; hVals[i] = hVals[best]; hVals[best] = tv
                                i = best
                            }
                        }
                        return top
                    }

                    for (k in 0 until reseedCount) {
                        val cur = queue[k]
                        val cx = cur % width
                        val cy = cur / width
                        var best = inf
                        val minY = max(0, cy - 1)
                        val maxY = min(height - 1, cy + 1)
                        val minX = max(0, cx - 1)
                        val maxX = min(width - 1, cx + 1)
                        for (ny in minY..maxY) {
                            val rowOff = ny * width
                            for (nx in minX..maxX) {
                                val ni = rowOff + nx
                                if (ni == cur || invalidated[ni]) continue
                                val nd = getDist(ni) + 1
                                if (nd < best) best = nd
                            }
                        }
                        if (best < inf) {
                            setDist(cur, best)
                            pushGrow(cur, best)
                        }
                    }
                    while (heapSize > 0) {
                        val cur = popGrow()
                        val cd = getDist(cur)
                        val nd = cd + 1
                        if (nd >= inf) continue
                        val cx = cur % width
                        val cy = cur / width
                        val minY = max(0, cy - 1)
                        val maxY = min(height - 1, cy + 1)
                        val minX = max(0, cx - 1)
                        val maxX = min(width - 1, cx + 1)
                        for (ny in minY..maxY) {
                            val rowOff = ny * width
                            for (nx in minX..maxX) {
                                val ni = rowOff + nx
                                if (ni == cur || !invalidated[ni]) continue
                                if (nd < getDist(ni)) {
                                    setDist(ni, nd)
                                    pushGrow(ni, nd)
                                }
                            }
                        }
                    }
                }
                for (k in 0 until reseedCount) {
                    invalidated[queue[k]] = false
                }
            }

            // Phase B: handle newly blocked cells (lower clearance via deduplicated monotone BFS wave)
            if (hasLower) {
                var head = 0
                var tail = 0
                fun enqueueLower(cell: Int) {
                    if (tail == scratch.queue.size) scratch.ensureQueueCapacity(tail + 1)
                    scratch.queue[tail++] = cell
                }
                for (idx in changedIndices) {
                    if (blocked[idx] && getDist(idx) != 0) {
                        setDist(idx, 0)
                        enqueueLower(idx)
                    }
                }
                while (head < tail) {
                    if (tail > fallbackWaveLimit) {
                        return computeChebyshevClearanceChunks(width, height, blocked)
                    }
                    val cur = scratch.queue[head++]
                    val nd = getDist(cur) + 1
                    val cx = cur % width
                    val cy = cur / width
                    val minY = max(0, cy - 1)
                    val maxY = min(height - 1, cy + 1)
                    val minX = max(0, cx - 1)
                    val maxX = min(width - 1, cx + 1)
                    for (ny in minY..maxY) {
                        val rowOff = ny * width
                        for (nx in minX..maxX) {
                            val ni = rowOff + nx
                            if (ni == cur) continue
                            if (nd < getDist(ni)) {
                                setDist(ni, nd)
                                enqueueLower(ni)
                            }
                        }
                    }
                }
            }
            return nextChunks
        }

        private fun collectThresholdCandidates(
            width: Int,
            height: Int,
            changedIndices: IntArray,
            halo: Int,
            scratch: BrushfireScratch,
        ): Int {
            val total = width * height
            scratch.ensureStampBudget(total, requiredStamps = 4)
            val stamp = scratch.nextStampUnchecked()
            val marks = scratch.markStamp
            var count = 0
            for (center in changedIndices) {
                val cx = center % width
                val cy = center / width
                val rLo = max(0, cy - halo)
                val rHi = min(height - 1, cy + halo)
                val cLo = max(0, cx - halo)
                val cHi = min(width - 1, cx + halo)
                for (r in rLo..rHi) {
                    val base = r * width
                    for (c in cLo..cHi) {
                        val idx = base + c
                        if (marks[idx] != stamp) {
                            marks[idx] = stamp
                            if (count >= MAX_COMPONENT_INCREMENTAL_DELTA) return -1
                            scratch.ensureCandCapacity(count + 1)
                            scratch.candBuf[count++] = idx
                        }
                    }
                }
            }
            return count
        }

        /**
         * Exact canonical component ID carry-forward under pure passable->blocked drops (`S_-`):
         * - If zero candidate cells flipped passability, returns [prior] with 0 allocations;
         * - If any cell flipped blocked->passable, returns `null` (recomputed lazily on demand);
         * - If all flipped cells `S_-` went passable->blocked, verifies:
         *   (a) no `u in S_-` equals `prior.minSeed[oldComp]` (so every surviving component retains
         *       its exact minimum-index seed and canonical row-major ID `1..maxId`), and
         *   (b) for each 4-connected cluster `K` of `S_-`, all surviving passable 4-neighbors of `K`
         *       remain mutually 4-connected within [LOCAL_CONNECTIVITY_BFS_LIMIT] steps.
         */
        private inline fun tryUpdateComponentsOnThresholdDrop(
            width: Int,
            height: Int,
            prior: ComponentTable,
            candidateIndices: IntArray,
            candidateCount: Int,
            isNowPassable: (Int) -> Boolean,
        ): ComponentTable? {
            if (candidateCount == 0) return prior
            val total = width * height
            val scratch = scratchPool.get()
            // Reserve up-front stamp budget for dropStamp + visitedDropStamp + up to 2 stamps per dropped cluster,
            // guaranteeing zero mid-algorithm `markStamp.fill(0)` wraparound!
            scratch.ensureStampBudget(total, requiredStamps = 2 * MAX_COMPONENT_INCREMENTAL_DELTA + 8)
            val dropStamp = scratch.nextStampUnchecked()
            val marks = scratch.markStamp
            val dropped = scratch.clusterBuf
            var droppedCount = 0

            for (i in 0 until candidateCount) {
                val idx = candidateIndices[i]
                if (marks[idx] == dropStamp) continue
                val wasPassable = prior.get(idx) != 0
                val nowPassable = isNowPassable(idx)
                if (wasPassable == nowPassable) continue
                if (nowPassable) {
                    // Newly passable cell may merge components or introduce a new canonical seed.
                    return null
                }
                val oldComp = prior.get(idx)
                if (idx == prior.minSeed[oldComp]) {
                    // Minimum-index seed cell of component was removed; canonical ordering could shift.
                    return null
                }
                if (droppedCount >= dropped.size) return null
                marks[idx] = dropStamp
                dropped[droppedCount++] = idx
            }
            if (droppedCount == 0) return prior

            // Group `S_-` into 4-connected clusters and verify surviving 4-neighbors of each cluster stay connected.
            val visitedDropStamp = scratch.nextStampUnchecked()
            for (i in 0 until droppedCount) {
                val startDrop = dropped[i]
                if (marks[startDrop] != dropStamp) continue
                marks[startDrop] = visitedDropStamp
                var qHead = 0
                var qTail = 0
                scratch.queue[qTail++] = startDrop
                var nbCount = 0
                val nbStamp = scratch.nextStampUnchecked()

                while (qHead < qTail) {
                    val u = scratch.queue[qHead++]
                    val ux = u % width
                    val uy = u / width
                    for (dir in 0 until 4) {
                        val nx = ux + ORTHO_DX[dir]
                        val ny = uy + ORTHO_DY[dir]
                        if (nx !in 0 until width || ny !in 0 until height) continue
                        val ni = ny * width + nx
                        val m = marks[ni]
                        if (m == dropStamp) {
                            marks[ni] = visitedDropStamp
                            scratch.queue[qTail++] = ni
                        } else if (m != visitedDropStamp && m != nbStamp && isNowPassable(ni)) {
                            if (nbCount >= scratch.neighborBuf.size) return null
                            marks[ni] = nbStamp
                            scratch.neighborBuf[nbCount++] = ni
                        }
                    }
                }

                if (nbCount >= 2) {
                    // Verify all `nbCount` surviving neighbors are mutually 4-connected in `isNowPassable`.
                    val bfsStamp = scratch.nextStampUnchecked()
                    val root = scratch.neighborBuf[0]
                    var remainingTargets = nbCount - 1
                    marks[root] = bfsStamp
                    var bHead = 0
                    var bTail = 0
                    scratch.queue[bTail++] = root
                    while (bHead < bTail && remainingTargets > 0) {
                        if (bTail >= LOCAL_CONNECTIVITY_BFS_LIMIT) return null
                        val cur = scratch.queue[bHead++]
                        val cx = cur % width
                        val cy = cur / width
                        for (dir in 0 until 4) {
                            val nx = cx + ORTHO_DX[dir]
                            val ny = cy + ORTHO_DY[dir]
                            if (nx !in 0 until width || ny !in 0 until height) continue
                            val ni = ny * width + nx
                            val prevMark = marks[ni]
                            if (prevMark == bfsStamp || !isNowPassable(ni)) continue
                            if (prevMark == nbStamp) {
                                remainingTargets--
                                if (remainingTargets == 0) break
                            }
                            marks[ni] = bfsStamp
                            scratch.ensureQueueCapacity(bTail + 1)
                            scratch.queue[bTail++] = ni
                        }
                    }
                    if (remainingTargets > 0) return null
                }
            }

            // All cluster invariants hold: COW-clone ONLY chunks containing dropped cells and zero them out!
            val nextCompChunks = prior.chunks.clone()
            var lastClonedIdx = -1
            val clonedFlags = if (droppedCount > 1) BooleanArray(nextCompChunks.size) else null
            for (i in 0 until droppedCount) {
                val u = dropped[i]
                val cIdx = u ushr CHUNK_SHIFT
                if (clonedFlags != null) {
                    if (!clonedFlags[cIdx]) {
                        nextCompChunks[cIdx] = nextCompChunks[cIdx].copyOf()
                        clonedFlags[cIdx] = true
                    }
                } else if (cIdx != lastClonedIdx) {
                    nextCompChunks[cIdx] = nextCompChunks[cIdx].copyOf()
                    lastClonedIdx = cIdx
                }
                nextCompChunks[cIdx][u and CHUNK_MASK] = 0
            }
            return ComponentTable(
                chunks = nextCompChunks,
                maxId = prior.maxId,
                minSeed = prior.minSeed,
                bounds = prior.bounds,
                toBase = prior.toBase,
            )
        }

        /**
         * Iterative primitive-array BFS labeling 4-connected passable components (`clearance >= minRings`),
         * reusing thread-local BFS queue scratch and recording exact `minSeed` & component AABB `bounds`.
         */
        private fun computeComponents(
            width: Int,
            height: Int,
            clearanceChunks: Array<ShortArray>,
            minRings: Int,
            baseComponents: ComponentTable? = null,
        ): ComponentTable {
            val n = width * height
            val chunkCount = (n + CHUNK_SIZE - 1) ushr CHUNK_SHIFT
            val compChunks = Array(chunkCount) { cIdx ->
                val start = cIdx shl CHUNK_SHIFT
                IntArray(min(n, start + CHUNK_SIZE) - start)
            }
            val scratch = scratchPool.get()
            scratch.ensureQueueCapacity(n)
            val queue = scratch.queue

            var minSeed = IntArray(16)
            var bounds = IntArray(64)
            var toBase = if (baseComponents != null) IntArray(16) else null
            var nextId = 0

            for (start in 0 until n) {
                val scIdx = start ushr CHUNK_SHIFT
                val sOff = start and CHUNK_MASK
                if (compChunks[scIdx][sOff] != 0 ||
                    (clearanceChunks[scIdx][sOff].toInt() and 0xFFFF) < minRings
                ) continue

                val id = ++nextId
                if (id >= minSeed.size) {
                    val nextCap = minSeed.size shl 1
                    minSeed = minSeed.copyOf(nextCap)
                    bounds = bounds.copyOf(nextCap * 4)
                }
                minSeed[id] = start
                if (toBase != null && baseComponents != null) {
                    if (id >= toBase.size) toBase = toBase.copyOf(toBase.size shl 1)
                    toBase[id] = baseComponents.get(start)
                }
                val startX = start % width
                val startY = start / width
                var minCol = startX
                var maxCol = startX
                var minRow = startY
                var maxRow = startY

                compChunks[scIdx][sOff] = id
                var head = 0
                var tail = 0
                queue[tail++] = start
                while (head < tail) {
                    val cur = queue[head++]
                    val cx = cur % width
                    val cy = cur / width
                    if (cx < minCol) minCol = cx else if (cx > maxCol) maxCol = cx
                    if (cy < minRow) minRow = cy else if (cy > maxRow) maxRow = cy

                    if (cy > 0) {
                        val ni = cur - width
                        val nc = ni ushr CHUNK_SHIFT
                        val no = ni and CHUNK_MASK
                        if (compChunks[nc][no] == 0 && (clearanceChunks[nc][no].toInt() and 0xFFFF) >= minRings) {
                            compChunks[nc][no] = id; queue[tail++] = ni
                        }
                    }
                    if (cx > 0) {
                        val ni = cur - 1
                        val nc = ni ushr CHUNK_SHIFT
                        val no = ni and CHUNK_MASK
                        if (compChunks[nc][no] == 0 && (clearanceChunks[nc][no].toInt() and 0xFFFF) >= minRings) {
                            compChunks[nc][no] = id; queue[tail++] = ni
                        }
                    }
                    if (cx + 1 < width) {
                        val ni = cur + 1
                        val nc = ni ushr CHUNK_SHIFT
                        val no = ni and CHUNK_MASK
                        if (compChunks[nc][no] == 0 && (clearanceChunks[nc][no].toInt() and 0xFFFF) >= minRings) {
                            compChunks[nc][no] = id; queue[tail++] = ni
                        }
                    }
                    if (cy + 1 < height) {
                        val ni = cur + width
                        val nc = ni ushr CHUNK_SHIFT
                        val no = ni and CHUNK_MASK
                        if (compChunks[nc][no] == 0 && (clearanceChunks[nc][no].toInt() and 0xFFFF) >= minRings) {
                            compChunks[nc][no] = id; queue[tail++] = ni
                        }
                    }
                }
                val bOff = id shl 2
                bounds[bOff] = minCol
                bounds[bOff + 1] = maxCol
                bounds[bOff + 2] = minRow
                bounds[bOff + 3] = maxRow
            }
            return ComponentTable(
                chunks = compChunks,
                maxId = nextId,
                minSeed = minSeed.copyOf(nextId + 1),
                bounds = bounds.copyOf((nextId + 1) * 4),
                toBase = toBase?.copyOf(nextId + 1),
            )
        }

        private fun computeSingleComponentTouchesUnknown(
            width: Int,
            height: Int,
            comp: ComponentTable,
            targetId: Int,
            fog: FogKnowledgeState,
        ): Boolean {
            val bOff = targetId shl 2
            val rLo = max(0, comp.bounds[bOff + 2] - 1)
            val rHi = min(height - 1, comp.bounds[bOff + 3] + 1)
            val cLo = max(0, comp.bounds[bOff] - 1)
            val cHi = min(width - 1, comp.bounds[bOff + 1] + 1)
            for (y in rLo..rHi) {
                val rowOff = y * width
                for (x in cLo..cHi) {
                    if (!fog.isUnknownBaseCell(x, y)) continue
                    val idx = rowOff + x
                    if (comp.get(idx) == targetId) return true
                    if (y > 0 && comp.get(idx - width) == targetId) return true
                    if (x > 0 && comp.get(idx - 1) == targetId) return true
                    if (x + 1 < width && comp.get(idx + 1) == targetId) return true
                    if (y + 1 < height && comp.get(idx + width) == targetId) return true
                }
            }
            return false
        }

        private val ORTHO_DX = intArrayOf(0, 1, 0, -1)
        private val ORTHO_DY = intArrayOf(-1, 0, 1, 0)
    }
}
