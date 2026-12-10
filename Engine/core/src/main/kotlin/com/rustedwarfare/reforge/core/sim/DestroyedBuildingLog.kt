package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import java.util.Collections
import com.rustedwarfare.reforge.core.sim.runtime.*

/**
 * Immutable record of an own completed building destroyed by hostile combat (`ENG-P024-004` / `ADR-020`).
 * Never created for voluntary reclaim, cancelled construction, unfinished sites, or elimination sweeps.
 */
data class DestroyedBuildingRecord(
    val recordId: String,
    val ownerPlayerId: String,
    val position: Position,
    val typeId: String,
    val destroyedAtStep: Long,
)

/**
 * Immutable copy-on-write per-player bounded log of destroyed completed buildings mounted on [StepState].
 *
 * Retains at most [maxPerPlayer] (default `64`) most recent wrecks per player with FIFO eviction and
 * zero-copy [StepState.fork] rollback semantics.
 */
internal class DestroyedBuildingLog private constructor(
    val revision: Long,
    val nextSequence: Long,
    val maxPerPlayer: Int,
    private val byOwner: Map<String, List<DestroyedBuildingRecord>>,
    private val byId: Map<String, DestroyedBuildingRecord>,
) {
    fun isEmpty(): Boolean = byId.isEmpty()

    fun hasOwner(playerId: String): Boolean = byOwner[playerId]?.isNotEmpty() == true

    fun forOwner(playerId: String): List<DestroyedBuildingRecord> =
        byOwner[playerId] ?: EMPTY_UNMODIFIABLE_RECORDS

    fun get(recordId: String): DestroyedBuildingRecord? = byId[recordId]

    fun recordDestroyed(
        ownerPlayerId: String,
        position: Position,
        typeId: String,
        destroyedAtStep: Long,
    ): DestroyedBuildingLog {
        val nextSeq = nextSequence + 1L
        val recordId = formatRecordId(ownerPlayerId, nextSeq)
        val record = DestroyedBuildingRecord(
            recordId = recordId,
            ownerPlayerId = ownerPlayerId,
            position = position,
            typeId = typeId,
            destroyedAtStep = destroyedAtStep,
        )
        val existing = byOwner[ownerPlayerId]
        val nextOwnerList = ArrayList<DestroyedBuildingRecord>((existing?.size ?: 0) + 1)
        val evicted = ArrayList<String>()
        if (existing != null) {
            for (i in 0 until existing.size) {
                val prev = existing[i]
                if (kotlin.math.abs(prev.position.x - position.x) <= 1e-3 &&
                    kotlin.math.abs(prev.position.y - position.y) <= 1e-3
                ) {
                    evicted.add(prev.recordId)
                } else {
                    nextOwnerList.add(prev)
                }
            }
        }
        nextOwnerList.add(record)
        while (nextOwnerList.size > maxPerPlayer) {
            val dropped = nextOwnerList.removeAt(0)
            evicted.add(dropped.recordId)
        }
        val nextByOwner = LinkedHashMap<String, List<DestroyedBuildingRecord>>(byOwner.size + 1)
        nextByOwner.putAll(byOwner)
        nextByOwner[ownerPlayerId] = Collections.unmodifiableList(nextOwnerList)
        val nextById = LinkedHashMap<String, DestroyedBuildingRecord>(byId.size + 1)
        nextById.putAll(byId)
        for (i in 0 until evicted.size) nextById.remove(evicted[i])
        nextById[recordId] = record
        return DestroyedBuildingLog(
            revision = revision + 1L,
            nextSequence = nextSeq,
            maxPerPlayer = maxPerPlayer,
            byOwner = Collections.unmodifiableMap(nextByOwner),
            byId = Collections.unmodifiableMap(nextById),
        )
    }

    fun removeByIds(
        ownerPlayerId: String,
        ids: Set<String>,
    ): Pair<DestroyedBuildingLog, List<DestroyedBuildingRecord>> {
        if (ids.isEmpty()) return this to emptyList()
        val existing = byOwner[ownerPlayerId] ?: return this to emptyList()
        if (existing.isEmpty()) return this to emptyList()
        val removed = ArrayList<DestroyedBuildingRecord>()
        val kept = ArrayList<DestroyedBuildingRecord>(existing.size)
        for (i in 0 until existing.size) {
            val rec = existing[i]
            if (rec.recordId in ids) removed.add(rec) else kept.add(rec)
        }
        if (removed.isEmpty()) return this to emptyList()
        return rebuildOwner(ownerPlayerId, kept, removed)
    }

    fun removeInArea(
        ownerPlayerId: String,
        minX: Double,
        minY: Double,
        maxX: Double,
        maxY: Double,
    ): Pair<DestroyedBuildingLog, List<DestroyedBuildingRecord>> {
        val existing = byOwner[ownerPlayerId] ?: return this to emptyList()
        if (existing.isEmpty()) return this to emptyList()
        val loX = minOf(minX, maxX)
        val hiX = maxOf(minX, maxX)
        val loY = minOf(minY, maxY)
        val hiY = maxOf(minY, maxY)
        val removed = ArrayList<DestroyedBuildingRecord>()
        val kept = ArrayList<DestroyedBuildingRecord>(existing.size)
        for (i in 0 until existing.size) {
            val rec = existing[i]
            if (rec.position.x in loX..hiX && rec.position.y in loY..hiY) {
                removed.add(rec)
            } else {
                kept.add(rec)
            }
        }
        if (removed.isEmpty()) return this to emptyList()
        return rebuildOwner(ownerPlayerId, kept, removed)
    }

    fun removeOverlappingCells(
        ownerPlayerId: String,
        occupiedCells: Set<Pair<Int, Int>>,
        map: MapDefinition,
        definitions: Map<String, UnitDefinition>,
    ): DestroyedBuildingLog {
        if (occupiedCells.isEmpty()) return this
        val existing = byOwner[ownerPlayerId] ?: return this
        if (existing.isEmpty()) return this
        val removed = ArrayList<DestroyedBuildingRecord>()
        val kept = ArrayList<DestroyedBuildingRecord>(existing.size)
        for (i in 0 until existing.size) {
            val rec = existing[i]
            val def = definitions[rec.typeId]
            val overlaps = if (def != null) {
                val cells = ConstructionBlueprintPool.footprintCells(map, rec.position, def)
                cells.any { it in occupiedCells }
            } else {
                val c = MapBounds.cell(rec.position.x, map.tileWidth, map.widthTiles)
                val r = MapBounds.cell(rec.position.y, map.tileHeight, map.heightTiles)
                (c to r) in occupiedCells
            }
            if (overlaps) removed.add(rec) else kept.add(rec)
        }
        if (removed.isEmpty()) return this
        return rebuildOwner(ownerPlayerId, kept, removed).first
    }

    fun removeOwner(ownerPlayerId: String): DestroyedBuildingLog {
        val existing = byOwner[ownerPlayerId] ?: return this
        if (existing.isEmpty()) return this
        return rebuildOwner(ownerPlayerId, emptyList(), existing).first
    }

    /**
     * Retains only wreck records owned by [authorizedOwners] and renumbers every retained entry
     * sequentially from `1L` so cross-player enemy wreck counts can never leak via
     * [DestroyedBuildingRecord.recordId] or [nextSequence].
     */
    internal fun retainOwnersCanonical(authorizedOwners: Set<String>): DestroyedBuildingLog {
        val nextByOwner = LinkedHashMap<String, List<DestroyedBuildingRecord>>()
        val nextById = LinkedHashMap<String, DestroyedBuildingRecord>()
        var seq = 0L
        for (owner in byOwner.keys.sorted()) {
            if (owner !in authorizedOwners) continue
            val list = byOwner[owner] ?: continue
            if (list.isEmpty()) continue
            val sorted = list.sortedWith(
                compareBy<DestroyedBuildingRecord> { it.destroyedAtStep }
                    .thenBy { it.position.x.toRawBits() }
                    .thenBy { it.position.y.toRawBits() }
                    .thenBy { it.typeId }
                    .thenBy { it.recordId },
            )
            val renumbered = ArrayList<DestroyedBuildingRecord>(sorted.size)
            for (i in 0 until sorted.size) {
                val rec = sorted[i]
                seq += 1L
                val newId = formatRecordId(owner, seq)
                val updated = rec.copy(recordId = newId)
                renumbered.add(updated)
                nextById[newId] = updated
            }
            nextByOwner[owner] = Collections.unmodifiableList(renumbered)
        }
        if (nextById.isEmpty()) return EMPTY
        return DestroyedBuildingLog(
            revision = 0L,
            nextSequence = seq,
            maxPerPlayer = maxPerPlayer,
            byOwner = Collections.unmodifiableMap(nextByOwner),
            byId = Collections.unmodifiableMap(nextById),
        )
    }

    private fun rebuildOwner(
        ownerPlayerId: String,
        kept: List<DestroyedBuildingRecord>,
        removed: List<DestroyedBuildingRecord>,
    ): Pair<DestroyedBuildingLog, List<DestroyedBuildingRecord>> {
        val nextByOwner = LinkedHashMap<String, List<DestroyedBuildingRecord>>(byOwner.size)
        for ((owner, list) in byOwner) {
            if (owner == ownerPlayerId) {
                if (kept.isNotEmpty()) nextByOwner[owner] = Collections.unmodifiableList(kept)
            } else {
                nextByOwner[owner] = list
            }
        }
        val nextById = LinkedHashMap<String, DestroyedBuildingRecord>(byId.size)
        nextById.putAll(byId)
        for (i in 0 until removed.size) nextById.remove(removed[i].recordId)
        val updated = DestroyedBuildingLog(
            revision = revision + 1L,
            nextSequence = nextSequence,
            maxPerPlayer = maxPerPlayer,
            byOwner = Collections.unmodifiableMap(nextByOwner),
            byId = Collections.unmodifiableMap(nextById),
        )
        return updated to Collections.unmodifiableList(removed)
    }

    fun validate(input: Scenario) {
        if (byId.isEmpty()) return
        val validOwners = HashSet<String>(input.players.size * 2)
        for (p in input.players) validOwners.add(p.playerId)
        var total = 0
        for ((owner, list) in byOwner) {
            require(owner in validOwners) { "Destroyed building owner '$owner' is not a declared player" }
            require(list.size <= maxPerPlayer) { "Destroyed building log exceeded max capacity $maxPerPlayer for '$owner'" }
            for (i in 0 until list.size) {
                val rec = list[i]
                total++
                require(rec.ownerPlayerId == owner) { "Destroyed building owner mismatch for '${rec.recordId}'" }
                require(byId[rec.recordId] === rec) { "Destroyed building index mismatch for '${rec.recordId}'" }
                require(rec.position.x.isFinite() && rec.position.y.isFinite()) { "Destroyed building position must be finite" }
                require(rec.destroyedAtStep >= 0L) { "Destroyed building step must be nonnegative" }
                require(rec.typeId in input.unitDefinitions) { "Unknown destroyed building typeId '${rec.typeId}'" }
            }
        }
        require(total == byId.size) { "Destroyed building log size invariant violated" }
    }

    companion object {
        const val DEFAULT_MAX_PER_PLAYER: Int = 64
        const val RECORD_ID_PREFIX: String = "wreck:"

        val EMPTY_UNMODIFIABLE_RECORDS: List<DestroyedBuildingRecord> =
            Collections.unmodifiableList(ArrayList(0))

        val EMPTY: DestroyedBuildingLog = DestroyedBuildingLog(
            revision = 0L,
            nextSequence = 0L,
            maxPerPlayer = DEFAULT_MAX_PER_PLAYER,
            byOwner = Collections.emptyMap(),
            byId = Collections.emptyMap(),
        )

        fun formatRecordId(ownerPlayerId: String, sequence: Long): String =
            "$RECORD_ID_PREFIX$ownerPlayerId:$sequence"

        fun ownerOfRecordId(recordId: String?): String? {
            if (recordId == null || !recordId.startsWith(RECORD_ID_PREFIX)) return null
            val rest = recordId.substring(RECORD_ID_PREFIX.length)
            val sep = rest.lastIndexOf(':')
            if (sep <= 0) return null
            return rest.substring(0, sep)
        }
    }
}
