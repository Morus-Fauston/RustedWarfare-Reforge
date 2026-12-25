package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount

/**
 * Generational null-safe entity handle held by `.rwcmd` local variables and trigger parameters
 * (`ADR-031 §6` / `ENG-P040-005`).
 *
 * Captures `(worldId, slotIndex, slotGeneration, unitId, objectId)`:
 * - Fast path resolves in O(1) via `UnitSlots.cached(slotIndex, slotGeneration, unitId)` plus
 *   unique birth `objectId` verification;
 * - Cross-subworld transfers rebind seamlessly via `(unitId, objectId)`;
 * - If the original unit dies or is `remove`d—even if its `UnitSlots` cell is recycled for a
 *   newly spawned unit—`slotGeneration` and `objectId` mismatch immediately mark the handle dead,
 *   turning subsequent primitive commands into safe deterministic No-ops.
 */
data class ScriptUnitHandle(
    val worldId: String,
    val slotIndex: Int,
    val slotGeneration: Long,
    val unitId: String,
    val objectId: Long,
)

internal object ScriptUnitHandleResolver {
    fun capture(context: SimulationContext, worldId: String, unit: MutableUnit): ScriptUnitHandle {
        val state = context.currentStepState
        SubWorldStateMount.syncMounted(state)
        val swState = subWorldState(state, worldId)
        val slot = unit.slotIndex
        val gen = if (swState != null && slot in 0 until swState.slots.limit) {
            swState.slots.slotGeneration(slot)
        } else -1L
        val objId = unit.objectId ?: -1L
        return ScriptUnitHandle(
            worldId = worldId,
            slotIndex = slot,
            slotGeneration = gen,
            unitId = unit.unitId,
            objectId = objId,
        )
    }

    /**
     * Resolves [handle] to its currently alive `(worldId, MutableUnit)` pair, or `null` if dead,
     * removed, or replaced by a different entity reusing the same slot.
     */
    fun resolveAlive(context: SimulationContext, handle: ScriptUnitHandle): Pair<String, MutableUnit>? {
        val root = context.rootScenario ?: return null
        val state = context.currentStepState
        SubWorldStateMount.syncMounted(state)

        // 1. O(1) generational fast path in the handle's recorded sub-world
        val recordedState = subWorldState(state, handle.worldId)
        if (recordedState != null && handle.slotIndex in 0 until recordedState.slots.limit && handle.slotGeneration >= 0L) {
            val fast = recordedState.slots.cached(handle.slotIndex, handle.slotGeneration, handle.unitId)
            if (fast != null && isMatchingAlive(fast, handle.objectId)) {
                return handle.worldId to fast
            }
        }

        // 2. Cross-subworld transfer rebind fallback (deterministic sub-world order + strict objectId check)
        for (sw in root.effectiveSubWorlds()) {
            val swState = subWorldState(state, sw.worldId) ?: continue
            val candidate = swState.units[handle.unitId] ?: continue
            if (isMatchingAlive(candidate, handle.objectId)) {
                return sw.worldId to candidate
            }
        }
        return null
    }

    fun isAlive(context: SimulationContext, handle: ScriptUnitHandle): Boolean =
        resolveAlive(context, handle) != null

    private fun isMatchingAlive(unit: MutableUnit, expectedObjectId: Long): Boolean {
        if (!unit.alive || unit.deathPending || unit.reclaimed) return false
        val actualObjId = unit.objectId ?: -1L
        return actualObjId == expectedObjectId
    }

    private fun subWorldState(outer: StepState, worldId: String): StepState? {
        val sw = outer.subWorlds
        return if (sw == null) {
            if (outer.activeSubWorldId == worldId) outer else null
        } else {
            sw[worldId]?.state
        }
    }
}
