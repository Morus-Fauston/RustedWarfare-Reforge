package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.primitives.MapObjectResolveResult
import com.rustedwarfare.reforge.core.sim.primitives.WorldTargetSelector
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount

/** Immutable spatial region watched by one or more spatial script triggers (`on enter/leave/area_hold/area_clear`). */
internal data class WatchedRegionSpec(
    val regionIndex: Int,
    val worldId: String,
    val objectName: String,
    val shape: MapObjectShape,
)

/** Lightweight snapshot retained only when a script actually declares `on unit_died`. */
internal data class AliveUnitDeathSnapshot(
    val worldId: String,
    val unitId: String,
    val objectId: Long,
    val ownerPlayerId: String,
    val typeId: String,
    val tags: Set<String>,
)

/**
 * Rollback-safe native trigger bus & zero-alloc centroid-crossing bitmap state (`ADR-031 §6` / `ENG-P040-006`).
 *
 * Steady-state allocation discipline:
 * - Pre-allocated `LongArray` occupancy bitmaps per watched region (`prevWords` / `currWords`)
 *   indexed by `UnitSlots.slotIndex`;
 * - When units stay inside a watched region with no boundary flips, `prevWord == currWord`
 *   yields **0 bytes/step** heap allocation and **0** bytecode instructions executed;
 * - Auxiliary combat/death maps (`prevUnitHealth`, `prevAliveUnits`) are allocated ONLY when the
 *   compiled script actually contains `on unit_damaged` or `on unit_died` triggers.
 */
internal class ScriptBusState private constructor(
    val triggerCount: Int,
    var startFired: Boolean,
    var endFired: Boolean,
    val enabledTriggers: BooleanArray,
    val afterFired: BooleanArray,
    val everyNextFireStep: LongArray,
    val creditsReachFired: BooleanArray,
    val watchedRegions: List<WatchedRegionSpec>,
    val triggerToRegionIndex: IntArray,
    val prevOccupancyWords: Array<LongArray>,
    val currOccupancyWords: Array<LongArray>,
    val prevSlotObjectIds: Array<LongArray>,
    val currSlotObjectIds: Array<LongArray>,
    val pendingDepartedObjectIds: Array<ArrayList<Long>>,
    val areaHoldTicks: IntArray,
    val areaHadOccupant: BooleanArray,
    var lastSeenBornObjectId: Long,
    val hasUnitBornTriggers: Boolean,
    val hasUnitDamagedTriggers: Boolean,
    val hasUnitDiedTriggers: Boolean,
    val hasCreditsReachTriggers: Boolean,
    val hasPlayerEliminatedTriggers: Boolean,
    val damagedBelowHpFired: LinkedHashSet<String>,
    val prevUnitHealthByObjId: LinkedHashMap<Long, Double>?,
    val pendingUnitDeaths: ArrayList<AliveUnitDeathSnapshot>,
    val eliminatedPlayersSeen: LinkedHashSet<String>,
) {
    fun forgetUnitHealth(objectId: Long?) {
        if (objectId != null) prevUnitHealthByObjId?.remove(objectId)
    }

    /**
     * Remaps `prevOccupancyWords` / `prevSlotObjectIds` for all watched regions in [worldId]
     * immediately after `swState.rebuildSlots(...)` (e.g. cross-subworld `tp`) so stationary
     * bystanders whose `slotIndex` shifted never spuriously fire `on leave` / `on enter`, while
     * genuinely departed units are queued in [pendingDepartedObjectIds] for next-tick `on leave`.
     */
    fun remapWorldAfterRebuildSlots(worldId: String, swState: StepState) {
        if (watchedRegions.isEmpty()) return
        var anyForWorld = false
        for (ri in 0 until watchedRegions.size) {
            if (watchedRegions[ri].worldId == worldId) {
                anyForWorld = true
                break
            }
        }
        if (!anyForWorld) return

        // Map alive objectId -> new slotIndex once for this world
        val slotByObjId = HashMap<Long, Int>(swState.units.size * 2 + 4)
        val limit = swState.slots.limit
        for (slot in 0 until limit) {
            val u = swState.slots[slot] ?: continue
            if (!u.alive || u.reclaimed || u.deathPending) continue
            val oid = u.objectId ?: continue
            slotByObjId[oid] = slot
        }

        for (ri in 0 until watchedRegions.size) {
            val r = watchedRegions[ri]
            if (r.worldId != worldId) continue
            val prevW = prevOccupancyWords[ri]
            val prevObjs = prevSlotObjectIds[ri]
            val oldIds = ArrayList<Long>()
            for (w in prevW.indices) {
                var bits = prevW[w]
                while (bits != 0L) {
                    val tz = java.lang.Long.numberOfTrailingZeros(bits)
                    val oldSlot = (w shl 6) + tz
                    if (oldSlot in prevObjs.indices && prevObjs[oldSlot] != 0L) {
                        oldIds.add(prevObjs[oldSlot])
                    }
                    bits = bits and (bits - 1L)
                }
            }
            if (oldIds.isEmpty()) continue
            ensureSlotCapacity(ri, limit)
            val newW = prevOccupancyWords[ri]
            val newObjs = prevSlotObjectIds[ri]
            newW.fill(0L)
            newObjs.fill(0L)
            val departed = pendingDepartedObjectIds[ri]
            for (k in 0 until oldIds.size) {
                val oid = oldIds[k]
                val newSlot = slotByObjId[oid]
                if (newSlot != null && newSlot >= 0) {
                    val wIdx = newSlot ushr 6
                    newW[wIdx] = newW[wIdx] or (1L shl (newSlot and 63))
                    newObjs[newSlot] = oid
                } else if (oid !in departed) {
                    departed.add(oid)
                }
            }
        }
    }

    fun recordUnitDeath(unit: MutableUnit, tags: Set<String>) {
        if (!hasUnitDiedTriggers) return
        val objId = unit.objectId ?: return
        pendingUnitDeaths.add(
            AliveUnitDeathSnapshot(
                worldId = unit.worldId,
                unitId = unit.unitId,
                objectId = objId,
                ownerPlayerId = unit.ownerPlayerId,
                typeId = unit.typeId,
                tags = if (tags.isEmpty()) emptySet() else LinkedHashSet(tags),
            ),
        )
    }
    fun ensureSlotCapacity(regionIdx: Int, minSlots: Int) {
        val neededWords = ((minSlots + 63) ushr 6).coerceAtLeast(1)
        if (prevOccupancyWords[regionIdx].size < neededWords) {
            val nextWords = maxOf(prevOccupancyWords[regionIdx].size * 2, neededWords)
            prevOccupancyWords[regionIdx] = prevOccupancyWords[regionIdx].copyOf(nextWords)
            currOccupancyWords[regionIdx] = currOccupancyWords[regionIdx].copyOf(nextWords)
        }
        val neededSlots = neededWords shl 6
        if (prevSlotObjectIds[regionIdx].size < neededSlots) {
            val nextSlots = maxOf(prevSlotObjectIds[regionIdx].size * 2, neededSlots)
            prevSlotObjectIds[regionIdx] = prevSlotObjectIds[regionIdx].copyOf(nextSlots)
            currSlotObjectIds[regionIdx] = currSlotObjectIds[regionIdx].copyOf(nextSlots)
        }
    }

    fun isTriggerEnabled(index: Int): Boolean =
        index in enabledTriggers.indices && enabledTriggers[index]

    fun setTriggerEnabled(index: Int, enabled: Boolean) {
        if (index in enabledTriggers.indices) enabledTriggers[index] = enabled
    }

    fun fork(): ScriptBusState = ScriptBusState(
        triggerCount = triggerCount,
        startFired = startFired,
        endFired = endFired,
        enabledTriggers = enabledTriggers.copyOf(),
        afterFired = afterFired.copyOf(),
        everyNextFireStep = everyNextFireStep.copyOf(),
        creditsReachFired = creditsReachFired.copyOf(),
        watchedRegions = watchedRegions,
        triggerToRegionIndex = triggerToRegionIndex,
        prevOccupancyWords = Array(prevOccupancyWords.size) { prevOccupancyWords[it].copyOf() },
        currOccupancyWords = Array(currOccupancyWords.size) { currOccupancyWords[it].copyOf() },
        prevSlotObjectIds = Array(prevSlotObjectIds.size) { prevSlotObjectIds[it].copyOf() },
        currSlotObjectIds = Array(currSlotObjectIds.size) { currSlotObjectIds[it].copyOf() },
        pendingDepartedObjectIds = Array(pendingDepartedObjectIds.size) { i ->
            val src = pendingDepartedObjectIds[i]
            if (src.isEmpty()) ArrayList(2) else ArrayList(src)
        },
        areaHoldTicks = areaHoldTicks.copyOf(),
        areaHadOccupant = areaHadOccupant.copyOf(),
        lastSeenBornObjectId = lastSeenBornObjectId,
        hasUnitBornTriggers = hasUnitBornTriggers,
        hasUnitDamagedTriggers = hasUnitDamagedTriggers,
        hasUnitDiedTriggers = hasUnitDiedTriggers,
        hasCreditsReachTriggers = hasCreditsReachTriggers,
        hasPlayerEliminatedTriggers = hasPlayerEliminatedTriggers,
        damagedBelowHpFired = LinkedHashSet(damagedBelowHpFired),
        prevUnitHealthByObjId = prevUnitHealthByObjId?.let { LinkedHashMap(it) },
        pendingUnitDeaths = if (pendingUnitDeaths.isEmpty()) ArrayList(4) else ArrayList(pendingUnitDeaths),
        eliminatedPlayersSeen = LinkedHashSet(eliminatedPlayersSeen),
    )

    /**
     * Exports stable `(unitId, objectId)` occupants for each watched region so `RWRESAVE v3`
     * remains completely independent of transient `UnitSlots` cell indices across save/load.
     */
    fun exportStableRegionOccupants(state: StepState): List<List<Pair<String, Long>>> {
        SubWorldStateMount.syncMounted(state)
        val out = ArrayList<List<Pair<String, Long>>>(watchedRegions.size)
        for (r in watchedRegions) {
            val swState = subWorldState(state, r.worldId)
            val words = prevOccupancyWords[r.regionIndex]
            val slotObjs = prevSlotObjectIds[r.regionIndex]
            val list = ArrayList<Pair<String, Long>>()
            if (swState != null) {
                for (wIdx in words.indices) {
                    var bits = words[wIdx]
                    while (bits != 0L) {
                        val tz = java.lang.Long.numberOfTrailingZeros(bits)
                        val slot = (wIdx shl 6) + tz
                        val unit = swState.slots[slot]
                        val savedObjId = if (slot in slotObjs.indices) slotObjs[slot] else 0L
                        if (unit != null && unit.alive && !unit.reclaimed && (unit.objectId ?: -1L) == savedObjId) {
                            list.add(unit.unitId to savedObjId)
                        }
                        bits = bits and (bits - 1L)
                    }
                }
            }
            list.sortWith(compareBy<Pair<String, Long>>({ it.second }, { it.first }))
            out.add(list)
        }
        return out
    }

    /** Rebinds persisted stable `(unitId, objectId)` occupants onto post-`rebuildSlots` bitmaps. */
    fun restoreStableRegionOccupants(state: StepState, occupantsByRegion: List<List<Pair<String, Long>>>) {
        SubWorldStateMount.syncMounted(state)
        for (r in watchedRegions) {
            val words = prevOccupancyWords[r.regionIndex]
            words.fill(0L)
            prevSlotObjectIds[r.regionIndex].fill(0L)
            val swState = subWorldState(state, r.worldId) ?: continue
            val list = occupantsByRegion.getOrNull(r.regionIndex) ?: continue
            for ((unitId, objId) in list) {
                val unit = swState.units[unitId] ?: continue
                if (!unit.alive || unit.reclaimed || (unit.objectId ?: -1L) != objId) continue
                val slot = unit.slotIndex
                if (slot < 0) continue
                ensureSlotCapacity(r.regionIndex, slot + 1)
                val wIdx = slot ushr 6
                prevOccupancyWords[r.regionIndex][wIdx] =
                    prevOccupancyWords[r.regionIndex][wIdx] or (1L shl (slot and 63))
                prevSlotObjectIds[r.regionIndex][slot] = objId
            }
        }
    }

    companion object {
        fun fromProgram(program: CompiledMapScript, rootScenario: Scenario): ScriptBusState {
            val trigs = program.triggers
            val n = trigs.size
            val enabled = BooleanArray(n) { true }
            val afterFired = BooleanArray(n)
            val everyNext = LongArray(n) { i ->
                val t = trigs[i]
                if (t.kind == TriggerKind.EVERY) {
                    (t.warmupTicks ?: t.intervalTicks ?: 1L).coerceAtLeast(1L)
                } else -1L
            }
            val creditsFired = BooleanArray(n)
            val regions = ArrayList<WatchedRegionSpec>()
            val regionKeyToIdx = LinkedHashMap<String, Int>()
            val trigToRegion = IntArray(n) { -1 }

            var hasBorn = false
            var hasDamaged = false
            var hasDied = false
            var hasCredits = false
            var hasElim = false
            for (i in 0 until n) {
                val t = trigs[i]
                when (t.kind) {
                    TriggerKind.ON_UNIT_BORN -> hasBorn = true
                    TriggerKind.ON_UNIT_DAMAGED -> hasDamaged = true
                    TriggerKind.ON_UNIT_DIED -> hasDied = true
                    TriggerKind.ON_CREDITS_REACH -> hasCredits = true
                    TriggerKind.ON_PLAYER_ELIMINATED -> hasElim = true
                    TriggerKind.ON_ENTER, TriggerKind.ON_LEAVE, TriggerKind.ON_AREA_HOLD, TriggerKind.ON_AREA_CLEAR -> {
                        val ref = t.objectRef ?: continue
                        val resolved = WorldTargetSelector.resolveMapObject(rootScenario, ref, rootScenario.defaultWorldId)
                        if (resolved is MapObjectResolveResult.Found) {
                            val wid = resolved.resolved.worldId
                            val objName = resolved.resolved.definition.name ?: ref.objectName
                            val key = "$wid:$objName"
                            val rIdx = regionKeyToIdx.getOrPut(key) {
                                val nextIdx = regions.size
                                regions.add(WatchedRegionSpec(nextIdx, wid, objName, resolved.resolved.definition.shape))
                                nextIdx
                            }
                            trigToRegion[i] = rIdx
                        }
                    }
                    else -> Unit
                }
            }

            val rc = regions.size
            return ScriptBusState(
                triggerCount = n,
                startFired = false,
                endFired = false,
                enabledTriggers = enabled,
                afterFired = afterFired,
                everyNextFireStep = everyNext,
                creditsReachFired = creditsFired,
                watchedRegions = regions,
                triggerToRegionIndex = trigToRegion,
                prevOccupancyWords = Array(rc) { LongArray(4) },
                currOccupancyWords = Array(rc) { LongArray(4) },
                prevSlotObjectIds = Array(rc) { LongArray(256) },
                currSlotObjectIds = Array(rc) { LongArray(256) },
                pendingDepartedObjectIds = Array(rc) { ArrayList(2) },
                areaHoldTicks = IntArray(n),
                areaHadOccupant = BooleanArray(n),
                lastSeenBornObjectId = 0L,
                hasUnitBornTriggers = hasBorn,
                hasUnitDamagedTriggers = hasDamaged,
                hasUnitDiedTriggers = hasDied,
                hasCreditsReachTriggers = hasCredits,
                hasPlayerEliminatedTriggers = hasElim,
                damagedBelowHpFired = LinkedHashSet(),
                prevUnitHealthByObjId = if (hasDamaged) LinkedHashMap() else null,
                pendingUnitDeaths = ArrayList(4),
                eliminatedPlayersSeen = LinkedHashSet(),
            )
        }

        internal fun subWorldState(outer: StepState, worldId: String): StepState? {
            val sw = outer.subWorlds
            return if (sw == null) {
                if (outer.activeSubWorldId == worldId) outer else null
            } else {
                sw[worldId]?.state
            }
        }
    }
}
