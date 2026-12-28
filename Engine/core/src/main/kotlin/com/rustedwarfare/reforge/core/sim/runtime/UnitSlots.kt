package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.sim.Player

/** A candidate owns its table. Never use cell order for simulation or serialization. */
internal class UnitSlots {
    private var cells = arrayOfNulls<MutableUnit>(16)
    val passive = UnitTraitRuntime(this)
    private var overlays = arrayOfNulls<UnitInstanceOverlay>(16)
    fun overlay(unit: MutableUnit): UnitInstanceOverlay? =
        if (this[unit.slotIndex] === unit) overlays[unit.slotIndex] else null

    fun edit(unit: MutableUnit): UnitInstanceOverlay {
        val index = unit.slotIndex
        require(this[index] === unit)
        return overlays[index] ?: UnitInstanceOverlay(unit.typeId).also { overlays[index] = it }
    }

    fun overlayCount() = overlays.count { it != null }

    // Entity records precede slot rebinding and the ordinary overlay section in a world checkpoint.
    private var restoredProgress: MutableMap<String, ModProgress>? = null

    fun stageProgress(records: Map<String, ModProgress>) {
        rebuild(emptyList(), emptyList())
        restoredProgress = records.toMutableMap()
    }

    fun install(unit: MutableUnit, overlay: UnitInstanceOverlay?) {
        require(this[unit.slotIndex] === unit)
        restoredProgress?.let { records ->
            records.remove(unit.unitId)?.let { requireNotNull(overlay).progress = it }
            if (records.isEmpty()) restoredProgress = null
        }
        overlays[unit.slotIndex] = overlay
        passive.track(unit.slotIndex, overlay)
        unit.bindInstanceStats(overlay)
    }

    fun attached(): Map<String, UnitInstanceOverlay> {
        val result = sortedMapOf<String, UnitInstanceOverlay>()
        for (i in 0 until limit) {
            val overlay = overlays[i] ?: continue
            val unit = checkNotNull(cells[i])
            if (unit.alive && !unit.reclaimed) result[unit.unitId] = overlay
        }
        return result
    }

    private var generations = LongArray(16)
    private var playersByCell = IntArray(16)
    private var targets = IntArray(32)
    private var targetGenerations = LongArray(32)
    private var free = IntArray(16)

    fun slotGeneration(index: Int) = generations[index]
    fun playerIndex(index: Int) = playersByCell[index]
    private var beams = arrayOfNulls<OrderedIdTable<MutableProjectile>>(16)
    val taskGroups = TaskGroupIndex()
    // This pool belongs only to this candidate. A retained publication cannot lend its maps.
    private val beamPool = ArrayList<OrderedIdTable<MutableProjectile>>()

    fun borrowBeamTable(): OrderedIdTable<MutableProjectile> =
        if (beamPool.isEmpty()) OrderedIdTable() else beamPool.removeAt(beamPool.lastIndex)

    fun recycleBeamTable(table: OrderedIdTable<MutableProjectile>) {
        table.clear()
        beamPool.add(table)
    }

    private val expansions = ArrayList<AreaExpansion>()
    private var usedExpansions = 0

    fun beginExpansions() {
        expansions.retireAfter(usedExpansions)
        usedExpansions = 0
    }

    fun copyExpansion(source: AreaExpansion): AreaExpansion {
        if (usedExpansions == expansions.size) expansions.add(AreaExpansion(source.profile, source.remaining))
        val dst = expansions[usedExpansions++]
        dst.profile = source.profile
        dst.remaining = source.remaining
        dst.radius = source.radius
        dst.hitUnitIds.copyFrom(source.hitUnitIds)
        dst.copyHits(source)
        return dst
    }

    private var freeCount = 0
    var limit = 0
        private set

    operator fun get(index: Int): MutableUnit? = if (index in 0 until limit) cells[index] else null

    private fun grow(required: Int) {
        if (required <= cells.size) return
        val capacity = maxOf(cells.size * 2, required)
        cells = cells.copyOf(capacity)
        overlays = overlays.copyOf(capacity)
        beams = beams.copyOf(capacity)
        generations = generations.copyOf(capacity)
        free = free.copyOf(capacity)
        playersByCell = playersByCell.copyOf(capacity)
        targets = targets.copyOf(capacity * 2)
        targetGenerations = targetGenerations.copyOf(capacity * 2)
    }

    fun bind(unit: MutableUnit, players: List<Player>) {
        if (!unit.alive || unit.reclaimed) return
        val i = if (freeCount > 0) free[--freeCount] else limit++
        grow(i + 1)
        cells[i] = unit
        unit.slotIndex = i
        val resources = unit.definition.customSchema.local
        if (resources.isNotEmpty()) for (resource in resources.values) {
            if (resource.initial != 0.0) setLocal(unit, resource.name, resource.initial)
        }
        targets[i * 2] = -1
        targets[i * 2 + 1] = -1
        playersByCell[i] = -1
        for (p in players.indices) if (players[p].playerId == unit.ownerPlayerId) {
            playersByCell[i] = p
            break
        }
    }

    fun updatePlayerIndex(unit: MutableUnit, players: List<Player>) {
        val i = unit.slotIndex
        if (this[i] !== unit) return
        playersByCell[i] = -1
        for (p in players.indices) if (players[p].playerId == unit.ownerPlayerId) {
            playersByCell[i] = p
            break
        }
    }

    fun release(unit: MutableUnit) {
        val i = unit.slotIndex
        if (this[i] !== unit) return
        cells[i] = null
        overlays[i] = null
        passive.track(i, null)
        taskGroups.release(i)
        beams[i] = null
        generations[i]++
        free[freeCount++] = i
        unit.slotIndex = -1
    }

    fun rebuild(units: Collection<MutableUnit>, players: List<Player>) {
        cells.fill(null, 0, limit)
        overlays.fill(null, 0, limit)
        passive.clear()
        beams.fill(null, 0, limit)
        generations.fill(0L, 0, limit)
        freeCount = 0
        limit = 0
        for (unit in units) {
            unit.slotIndex = -1
            bind(unit, players)
        }
    }

    fun forkInto(recycled: UnitSlots?, shareUnits: Boolean = false): UnitSlots {
        val dst = recycled ?: UnitSlots()
        dst.grow(limit)
        passive.copyInto(dst.passive)
        if (dst.limit > limit) dst.overlays.fill(null, limit, dst.limit)
        for (i in 0 until limit) dst.overlays[i] = overlays[i]?.fork()
        if (shareUnits && dst.limit > limit) {
            dst.cells.fill(null, limit, dst.limit)
            dst.beams.fill(null, limit, dst.limit)
        }
        if (shareUnits) cells.copyInto(dst.cells, endIndex = limit)
        else dst.cells.fill(null, 0, dst.limit)
        if (shareUnits) beams.copyInto(dst.beams, endIndex = limit)
        else dst.beams.fill(null, 0, dst.limit)
        generations.copyInto(dst.generations, endIndex = limit)
        playersByCell.copyInto(dst.playersByCell, endIndex = limit)
        targets.copyInto(dst.targets, endIndex = limit * 2)
        targetGenerations.copyInto(dst.targetGenerations, endIndex = limit * 2)
        free.copyInto(dst.free, endIndex = freeCount)
        dst.limit = limit
        dst.freeCount = freeCount
        return dst
    }

    fun attachCopy(unit: MutableUnit) {
        val i = unit.slotIndex
        if (i < 0) return
        cells[i] = unit
        if (!unit.alive || unit.reclaimed) release(unit)
    }

    fun setBeams(source: MutableUnit?, map: OrderedIdTable<MutableProjectile>?) {
        if (source != null && source.slotIndex >= 0) beams[source.slotIndex] = map
    }

    fun beamsOf(source: MutableUnit) = if (source.slotIndex >= 0) beams[source.slotIndex] else null

    fun cached(index: Int, generation: Long, id: String): MutableUnit? {
        val unit = this[index] ?: return null
        return if (generations[index] == generation && unit.unitId == id) unit else null
    }

    fun resolve(actor: MutableUnit, lane: Int, id: String?, units: Map<String, MutableUnit>): MutableUnit? {
        if (id == null) return null
        if (this[actor.slotIndex] !== actor) return units[id]
        val i = actor.slotIndex * 2 + lane
        cached(targets[i], targetGenerations[i], id)?.let { return it }
        val target = units[id]
        val cell = target?.slotIndex ?: -1
        targets[i] = cell
        if (cell >= 0) targetGenerations[i] = generations[cell]
        return target
    }
}

internal fun StepState.primaryTarget(actor: MutableUnit) = slots.resolve(actor, 0, actor.primaryCombatTargetId, units)
internal fun StepState.tacticalTarget(actor: MutableUnit) = slots.resolve(actor, 1, actor.tacticalCombatTargetId, units)

internal fun StepState.projectileTarget(shot: MutableProjectile): MutableUnit? {
    val id = shot.targetUnitId ?: return null
    slots.cached(shot.targetCell, shot.targetGeneration, id)?.let { return it }
    val target = units[id]
    shot.targetCell = target?.slotIndex ?: -1
    if (shot.targetCell >= 0) shot.targetGeneration = slots.slotGeneration(shot.targetCell)
    return target
}
