package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.sim.runtime.*

/**
 * Deterministic battlefield wreck lifetime, client fade-out window, and global FIFO cap
 * (`ENG-P025-001` / `SPEC §2.1`).
 *
 * Strictly decoupled from [DestroyedBuildingLog]: pruning a battlefield wreck removes only the
 * dead unit entity from `StepState.units` and NEVER clears the player's `R`-rebuild history.
 */
object BattlefieldWreckRules {
    /** 45 seconds at 60 Hz fixed simulation ticks. */
    const val LIFETIME_STEPS: Long = 2_700L

    /** Last 5 seconds at 60 Hz fade smoothly (`alpha: 1 -> 0`) on the client. */
    const val FADE_STEPS: Long = 300L

    /** Hard map-wide concurrent battlefield wreck cap (oldest evicted FIFO, tie-broken by `unitId` asc). */
    const val MAX_WRECKS: Int = 150

    /**
     * Pure deterministic fade factor in `[0f, 1f]` for a dead unit observed at [currentStepIndex].
     * Returns `1f` until the final [FADE_STEPS] steps before expiration.
     */
    fun fadeAlpha(diedAtStep: Long?, currentStepIndex: Long): Float {
        if (diedAtStep == null || diedAtStep < 0L) return 1f
        val elapsed = (currentStepIndex - diedAtStep).coerceAtLeast(0L)
        val remaining = LIFETIME_STEPS - elapsed
        if (remaining >= FADE_STEPS) return 1f
        if (remaining <= 0L) return 0f
        return (remaining.toFloat() / FADE_STEPS.toFloat()).coerceIn(0f, 1f)
    }

    private data class EvictCandidate(val unitId: String, val diedAtStep: Long) : Comparable<EvictCandidate> {
        override fun compareTo(other: EvictCandidate): Int {
            val byStep = diedAtStep.compareTo(other.diedAtStep)
            return if (byStep != 0) byStep else unitId.compareTo(other.unitId)
        }
    }

    /**
     * Deterministically prunes expired (`currentStep - diedAtStep >= LIFETIME_STEPS`) and excess
     * (`> MAX_WRECKS`) battlefield wrecks from [state]. Dead carriers that still hold live cargo
     * undergoing slow-death disembarkation are spared until empty.
     */
    internal fun pruneWrecks(state: StepState, currentStep: Long) {
        val registry = state.wreckDeathSteps
        if (registry.isEmpty()) return

        var eligibleCount = 0
        val iter = registry.entries.iterator()
        while (iter.hasNext()) {
            val (unitId, diedAt) = iter.next()
            val unit = state.units[unitId]
            if (unit == null || unit.alive || unit.reclaimed) {
                iter.remove()
                continue
            }
            val stillHoldingCargo = !unit.transportState?.passengerIds.isNullOrEmpty()
            val hasAttachedChildren = unit.attachmentIds.values.any { it in state.units }
            val protected = stillHoldingCargo || hasAttachedChildren
            val expired = (currentStep - diedAt) >= LIFETIME_STEPS
            if (expired && !protected) {
                iter.remove()
                removeWreckUnit(state, unitId)
            } else if (!protected) {
                eligibleCount++
            }
        }

        val excess = eligibleCount - MAX_WRECKS
        if (excess <= 0) return

        val candidates = ArrayList<EvictCandidate>(eligibleCount)
        for ((unitId, diedAt) in registry) {
            val unit = state.units[unitId] ?: continue
            if (!unit.transportState?.passengerIds.isNullOrEmpty()) continue
            if (unit.attachmentIds.values.any { it in state.units }) continue
            candidates.add(EvictCandidate(unitId, diedAt))
        }
        candidates.sort()
        val toRemove = minOf(excess, candidates.size)
        for (i in 0 until toRemove) {
            val id = candidates[i].unitId
            registry.remove(id)
            removeWreckUnit(state, id)
        }
    }

    private fun removeWreckUnit(state: StepState, unitId: String) {
        state.units.remove(unitId)?.let { state.slots.release(it) }
        state.spatialIndex.remove(unitId)
        state.movePlanning.cancel(unitId)
        state.pendingFlowStart.remove(unitId)
        state.missileTargets = state.missileTargets?.remove(unitId)
        state.passageTracker.remove(unitId)
        state.factoryStagingGroups.remove(unitId)
        state.factoryRallyGroups.remove(unitId)
    }
}
