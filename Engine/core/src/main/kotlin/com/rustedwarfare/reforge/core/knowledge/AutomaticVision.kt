package com.rustedwarfare.reforge.core.knowledge

import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.Position
import java.util.Arrays
import java.util.Collections
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

data class VisionCell(val column: Int, val row: Int)

class VisionSnapshot private constructor(
    val worldId: String,
    val playerId: String,
    val epoch: Long,
    val basicCells: List<VisionCell>,
    val effectiveCells: List<VisionCell>,
    internal val basicAreaRef: VisionArea?,
    internal val effectiveAreaRef: VisionArea?,
    private val legacy: Set<Long>?,
) {
    internal constructor(
        worldId: String,
        playerId: String,
        epoch: Long,
        basicCells: List<VisionCell>,
        effectiveCells: List<VisionCell>,
    ) : this(
        worldId,
        playerId,
        epoch,
        Collections.unmodifiableList(ArrayList(basicCells)),
        Collections.unmodifiableList(ArrayList(effectiveCells)),
        null,
        null,
        legacyIndex(effectiveCells),
    )

    internal fun contains(column: Int, row: Int): Boolean = effectiveAreaRef?.contains(column, row)
        ?: (cellKey(column, row) in checkNotNull(legacy))

    internal companion object {
        private fun cellKey(column: Int, row: Int): Long = (row.toLong() shl 32) or (column.toLong() and 0xffffffffL)
        private fun legacyIndex(cells: List<VisionCell>): Set<Long> = cells.mapTo(HashSet()) { cellKey(it.column, it.row) }
        fun owned(worldId: String, playerId: String, epoch: Long, basic: VisionArea, effective: VisionArea) =
            VisionSnapshot(worldId, playerId, epoch, basic.cells, effective.cells, basic, effective, null)
    }
}

internal data class VisionSource(val owner: String, val position: Position, val radius: Int)
internal data class VisionGeometry(val worldId: String, val width: Int, val height: Int, val tileWidth: Int, val tileHeight: Int)
internal data class VisionOwner(val coverage: VisionCoverage, val area: VisionArea)

/**
 * Exact scanline-quantized footprint of a [VisionSource] on [VisionGeometry].
 * Two sub-pixel source positions that cover the exact same tile-grid circle produce equal keys,
 * eliminating `O(N * R^2)` full-disk rescans on sub-pixel movement while preserving bit-exact
 * IEEE-754 circle boundary decisions (`av10`).
 */
internal class QuantizedVisionSource(
    val owner: String,
    val topRow: Int,
    val packedRowSpans: LongArray,
) {
    private val cachedHash: Int = run {
        var h = owner.hashCode()
        h = 31 * h + topRow
        h = 31 * h + Arrays.hashCode(packedRowSpans)
        h
    }

    inline fun forEachCell(width: Int, consume: (Int) -> Unit) {
        val spans = packedRowSpans
        for (i in spans.indices) {
            val span = spans[i]
            if (span == EMPTY_SPAN) continue
            val colMin = (span shr 32).toInt()
            val colMax = span.toInt()
            val rowBase = (topRow + i) * width
            for (col in colMin..colMax) {
                consume(rowBase + col)
            }
        }
    }

    override fun hashCode(): Int = cachedHash

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QuantizedVisionSource) return false
        return cachedHash == other.cachedHash &&
            topRow == other.topRow &&
            owner == other.owner &&
            Arrays.equals(packedRowSpans, other.packedRowSpans)
    }

    companion object {
        const val EMPTY_SPAN: Long = -1L

        fun packSpan(colMin: Int, colMax: Int): Long =
            (colMin.toLong() shl 32) or (colMax.toLong() and 0xffffffffL)

        fun fromSource(source: VisionSource, geometry: VisionGeometry): QuantizedVisionSource? =
            fromCoordinates(source.owner, source.position.x, source.position.y, source.radius, geometry)

        fun fromCoordinates(
            owner: String,
            worldX: Double,
            worldY: Double,
            radiusTiles: Int,
            geometry: VisionGeometry,
        ): QuantizedVisionSource? {
            val width = geometry.width
            val height = geometry.height
            if (width <= 0 || height <= 0 || radiusTiles <= 0) return null
            val x = worldX / geometry.tileWidth
            val y = worldY / geometry.tileHeight
            val radius = radiusTiles.toDouble()
            val r2 = radius * radius
            val boundLeft = floor(x - radius - 0.5).coerceIn(0.0, (width - 1).toDouble()).toInt()
            val boundRight = ceil(x + radius - 0.5).coerceIn(0.0, (width - 1).toDouble()).toInt()
            val top = floor(y - radius - 0.5).coerceIn(0.0, (height - 1).toDouble()).toInt()
            val bottom = ceil(y + radius - 0.5).coerceIn(0.0, (height - 1).toDouble()).toInt()
            if (top > bottom || boundLeft > boundRight) return null

            val rowCount = bottom - top + 1
            val rawSpans = LongArray(rowCount) { EMPTY_SPAN }
            var firstNonEmpty = -1
            var lastNonEmpty = -1
            for (row in top..bottom) {
                val dy = row + 0.5 - y
                val dy2 = dy * dy
                val rem2 = r2 - dy2
                if (rem2 < 0.0) continue
                val half = sqrt(rem2)
                fun inside(col: Int): Boolean {
                    val dx = col + 0.5 - x
                    return dx * dx + dy2 <= r2
                }
                var cL = ceil(x - 0.5 - half).coerceIn(boundLeft.toDouble(), boundRight.toDouble()).toInt()
                while (cL > boundLeft && inside(cL - 1)) cL--
                while (cL <= boundRight && !inside(cL)) cL++
                if (cL > boundRight) continue

                var cR = floor(x - 0.5 + half).coerceIn(boundLeft.toDouble(), boundRight.toDouble()).toInt()
                while (cR < boundRight && inside(cR + 1)) cR++
                while (cR >= cL && !inside(cR)) cR--
                if (cL <= cR) {
                    val idx = row - top
                    rawSpans[idx] = packSpan(cL, cR)
                    if (firstNonEmpty < 0) firstNonEmpty = idx
                    lastNonEmpty = idx
                }
            }
            if (firstNonEmpty < 0) return null
            val trimmed = if (firstNonEmpty == 0 && lastNonEmpty == rowCount - 1) {
                rawSpans
            } else {
                rawSpans.copyOfRange(firstNonEmpty, lastNonEmpty + 1)
            }
            return QuantizedVisionSource(owner, top + firstNonEmpty, trimmed)
        }
    }
}

/** Exact IEEE-754 bit-pattern key so stationary sources in `AutomaticVision.project` skip `sqrt` & `LongArray` allocations. */
internal data class ExactVisionSourceKey(
    val owner: String,
    val xBits: Long,
    val yBits: Long,
    val radius: Int,
)

internal class AutomaticVisionState(
    val geometry: VisionGeometry,
    players: List<Player>,
    quantizedSources: List<QuantizedVisionSource>,
    val sharing: Boolean,
    val empty: VisionOwner,
    basic: Map<String, VisionOwner>,
    effective: Map<List<String>, VisionOwner>,
    internal val exactSourceCache: Map<ExactVisionSourceKey, QuantizedVisionSource?> = emptyMap(),
) {
    val players: List<Player> = Collections.unmodifiableList(ArrayList(players))
    val quantizedSources: List<QuantizedVisionSource> = Collections.unmodifiableList(ArrayList(quantizedSources))
    val basic: Map<String, VisionOwner> = Collections.unmodifiableMap(LinkedHashMap(basic))
    val effective: Map<List<String>, VisionOwner> = Collections.unmodifiableMap(effective.entries.associateTo(linkedMapOf()) {
        Collections.unmodifiableList(ArrayList(it.key)) to it.value
    })
    val audiences: Map<String, VisionOwner> = Collections.unmodifiableMap(linkedMapOf<String, VisionOwner>().also { result ->
        for ((members, value) in this.effective) for (member in members) result[member] = value
    })
    @Volatile
    internal var cachedEpochZeroProjection: VisionProjection? = null
}

internal data class VisionProjection(val state: AutomaticVisionState, val views: Map<String, VisionSnapshot>)

internal object AutomaticVision {
    fun compute(
        worldId: String,
        epoch: Long,
        width: Int,
        height: Int,
        tileWidth: Int,
        tileHeight: Int,
        players: List<Player>,
        sources: List<VisionSource>,
        sharing: Boolean,
    ): Map<String, VisionSnapshot> =
        project(null, worldId, epoch, width, height, tileWidth, tileHeight, players, sources, sharing).views

    fun project(
        previous: AutomaticVisionState?,
        worldId: String,
        epoch: Long,
        width: Int,
        height: Int,
        tileWidth: Int,
        tileHeight: Int,
        players: List<Player>,
        sources: List<VisionSource>,
        sharing: Boolean,
    ): VisionProjection {
        val geometry = VisionGeometry(worldId, width, height, tileWidth, tileHeight)
        val ids = HashSet<String>(players.size * 2)
        for (i in players.indices) ids.add(players[i].playerId)
        val priorSameGeom = previous?.takeIf { it.geometry == geometry }
        val prevExactCache = priorSameGeom?.exactSourceCache
        val nextExactCache = HashMap<ExactVisionSourceKey, QuantizedVisionSource?>(sources.size * 2 + 4)
        val quantized = ArrayList<QuantizedVisionSource>(sources.size)
        for (i in sources.indices) {
            val source = sources[i]
            if (source.radius <= 0) continue
            if (source.owner !in ids) throw NoSuchElementException("Key ${source.owner} is missing in the map.")
            val key = ExactVisionSourceKey(
                owner = source.owner,
                xBits = source.position.x.toRawBits(),
                yBits = source.position.y.toRawBits(),
                radius = source.radius,
            )
            val qs = if (prevExactCache != null && prevExactCache.containsKey(key)) {
                prevExactCache[key]
            } else if (nextExactCache.containsKey(key)) {
                nextExactCache[key]
            } else {
                QuantizedVisionSource.fromSource(source, geometry)
            }
            nextExactCache[key] = qs
            if (qs != null) quantized.add(qs)
        }
        return projectPreQuantized(
            previous = previous,
            geometry = geometry,
            epoch = epoch,
            players = players,
            quantized = quantized,
            sharing = sharing,
            exactSourceCache = nextExactCache,
        )
    }

    /**
     * Fast path for [com.rustedwarfare.reforge.core.sim.MatchRuleEngine] where stationary units already cache
     * their [QuantizedVisionSource] in `MatchRuleEngine.unitVisionCache`, avoiding `VisionSource` allocations,
     * `HashMap` lookups, `sqrt`, and `LongArray` span allocations on stationary buildings/units (`ENG-P023-002` H-08).
     */
    internal fun projectPreQuantized(
        previous: AutomaticVisionState?,
        geometry: VisionGeometry,
        epoch: Long,
        players: List<Player>,
        quantized: List<QuantizedVisionSource>,
        sharing: Boolean,
        exactSourceCache: Map<ExactVisionSourceKey, QuantizedVisionSource?> = emptyMap(),
    ): VisionProjection {
        val width = geometry.width
        val height = geometry.height
        if (previous != null && previous.geometry == geometry && previous.players == players &&
            previous.sharing == sharing && previous.quantizedSources == quantized
        ) {
            return expose(previous, epoch)
        }
        val prior = previous?.takeIf { it.geometry == geometry }
        val empty = prior?.empty ?: VisionCoverage.empty(width * height).let {
            VisionOwner(it, VisionArea.empty(width, height, it))
        }
        val emptyCoverage = empty.coverage
        val before = HashMap<QuantizedVisionSource, Int>((prior?.quantizedSources?.size ?: 0) * 2 + 4)
        if (prior != null) {
            for (qs in prior.quantizedSources) before[qs] = (before[qs] ?: 0) + 1
        }
        val after = HashMap<QuantizedVisionSource, Int>(quantized.size * 2 + 4)
        for (qs in quantized) after[qs] = (after[qs] ?: 0) + 1
        val deltasByOwner = HashMap<String, MutableList<Pair<QuantizedVisionSource, Int>>>(players.size * 2)
        for ((qs, count) in before) {
            val nextCount = after[qs] ?: 0
            if (count > nextCount) {
                deltasByOwner.getOrPut(qs.owner) { ArrayList() }.add(qs to (nextCount - count))
            }
        }
        for ((qs, count) in after) {
            val prevCount = before[qs] ?: 0
            if (count > prevCount) {
                deltasByOwner.getOrPut(qs.owner) { ArrayList() }.add(qs to (count - prevCount))
            }
        }
        val basic = linkedMapOf<String, VisionOwner>()
        fun changed(old: VisionOwner, contributions: List<Pair<QuantizedVisionSource, Int>>?): VisionOwner {
            if (contributions.isNullOrEmpty()) return old
            val update = old.coverage.edit { editor ->
                for ((qs, count) in contributions) qs.forEachCell(width) { editor.add(it, count) }
            }
            if (update.coverage === old.coverage && update.visibilityChanges.isEmpty()) return old
            return VisionOwner(update.coverage, old.area.updated(update))
        }
        for (player in players) {
            basic[player.playerId] = changed(prior?.basic?.get(player.playerId) ?: empty, deltasByOwner[player.playerId])
        }
        val effective = linkedMapOf<List<String>, VisionOwner>()
        for (members in groups(players, sharing)) {
            effective[members] = if (members.size == 1) basic.getValue(members.single()) else {
                val old = prior?.effective?.get(members)
                if (old != null) {
                    var combined: ArrayList<Pair<QuantizedVisionSource, Int>>? = null
                    for (member in members) {
                        val memberDeltas = deltasByOwner[member] ?: continue
                        if (combined == null) combined = ArrayList()
                        combined.addAll(memberDeltas)
                    }
                    changed(old, combined)
                } else {
                    val update = emptyCoverage.edit { editor ->
                        for (member in members) {
                            val own = basic.getValue(member)
                            val indices = own.area.cellIndices
                            for (i in indices.indices) {
                                val index = indices[i]
                                editor.add(index, own.coverage[index])
                            }
                        }
                    }
                    VisionOwner(update.coverage, empty.area.updated(update))
                }
            }
        }
        val nextState = AutomaticVisionState(geometry, players, quantized, sharing, empty, basic, effective, exactSourceCache)
        return expose(nextState, epoch)
    }

    private fun groups(players: List<Player>, sharing: Boolean): List<List<String>> = players.groupBy {
        if (sharing && it.teamId != null) "team:${it.teamId}" else "player:${it.playerId}"
    }.values.map { group -> group.map { it.playerId }.sorted() }

    private fun expose(state: AutomaticVisionState, epoch: Long): VisionProjection {
        if (epoch == 0L) {
            state.cachedEpochZeroProjection?.let { return it }
        }
        val views = state.players.associate { player ->
            player.playerId to VisionSnapshot.owned(
                state.geometry.worldId,
                player.playerId,
                epoch,
                state.basic.getValue(player.playerId).area,
                state.audiences.getValue(player.playerId).area,
            )
        }
        val projection = VisionProjection(state, Collections.unmodifiableMap(views))
        if (epoch == 0L) {
            state.cachedEpochZeroProjection = projection
        }
        return projection
    }
}
