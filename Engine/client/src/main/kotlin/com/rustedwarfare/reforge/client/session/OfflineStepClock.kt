package com.rustedwarfare.reforge.client.session

import com.rustedwarfare.reforge.client.*
import kotlin.math.floor

internal typealias OfflineRate = OfflineStepClock.Rate
internal typealias OfflinePacingFrame = OfflineStepClock.PacingFrame

class OfflineStepClock {
    /** Host presentation pacing; a scheduled callback still advances one unchanged simulation step. */
    enum class Rate(val multiplier: Int) { NORMAL(1), DOUBLE(2), QUADRUPLE(4), OCTUPLE(8) }

    data class PacingFrame(val executedSteps: Int, val pendingSteps: Double)

    var rate = Rate.NORMAL
        private set
    var isPaused = false
        private set
    internal var discardedSteps = 0.0
        private set
    private var pending = 0.0
    private var measuredWall = 0.0
    private var measuredSteps = 0L
    private var measuredMultiplier: Double? = null
    val actualMultiplier: Double? get() = if (isPaused) 0.0 else measuredMultiplier

    fun setRate(value: Rate) {
        if (value != rate) {
            if (value.multiplier < rate.multiplier) pending = 0.0
            clearMeasurement()
        }
        rate = value
    }

    fun setPaused(value: Boolean) {
        if (isPaused && !value) discardCatchup()
        isPaused = value
    }

    fun discardCatchup() {
        pending = 0.0
        discardedSteps = 0.0
        clearMeasurement()
    }

    fun reset() {
        rate = Rate.NORMAL
        isPaused = false
        pending = 0.0
        discardedSteps = 0.0
        clearMeasurement()
    }

    private fun clearMeasurement() {
        measuredWall = 0.0
        measuredSteps = 0L
        measuredMultiplier = null
    }

    fun advance(realSeconds: Double, tick: () -> Unit): PacingFrame =
        advanceWithLastFlag(realSeconds) { tick() }

    /**
     * Advances simulation steps with strict offline anti-overshoot pacing (`ENG-P041-005` / `ADR-031` Decision 5):
     * - Caps per-frame execution at `rate.multiplier + 1` substeps (never leaping to 12x after slow frames);
     * - Enforces a hard `<= 1.05 * rate.multiplier` ceiling across every `0.5s` measurement window;
     * - Discards expired slow-frame wall debt cleanly into [discardedSteps] while preserving sub-tick phase
     *   and never skipping a simulation step index.
     */
    fun advanceWithLastFlag(
        realSeconds: Double,
        canContinueFrame: (completedSteps: Int) -> Boolean = { true },
        tick: (isLastSubstep: Boolean) -> Unit,
    ): PacingFrame {
        require(realSeconds.isFinite() && realSeconds >= 0.0) { "Finite nonnegative host frame time required" }
        if (isPaused) {
            discardedSteps = 0.0
            return PacingFrame(0, pending)
        }
        val baseSteps = rate.multiplier
        val scheduled = pending + realSeconds * 60.0 * baseSteps
        require(scheduled.isFinite()) { "Host step backlog overflow" }

        val maxSubsteps = baseSteps + 1
        val maxPending = maxSubsteps.toDouble() + 0.5
        // Bound offline backlog to nominal frame quota + 1 recovery step + 0.5 sub-tick phase.
        pending = scheduled.coerceAtMost(maxPending)
        discardedSteps = scheduled - pending

        // Enforce <= 1.05x effective multiplier across each 0.5s measurement window.
        val windowDuration = maxOf(MEASURE_WINDOW_SEC, measuredWall + realSeconds)
        val windowMaxSteps = floor(windowDuration * 60.0 * baseSteps * MAX_RECOVERY_MULTIPLIER + 1e-9).toLong()
        val windowRemaining = (windowMaxSteps - measuredSteps).coerceAtLeast(0L).toInt()
        val frameCap = if (realSeconds > 0.0) {
            val allowedByWindow = if (measuredSteps == 0L) maxOf(1, windowRemaining) else windowRemaining
            minOf(maxSubsteps, allowedByWindow)
        } else {
            maxSubsteps
        }

        var completed = 0
        var stoppedByBudget = false
        while (pending >= 1.0 && completed < frameCap) {
            val isLastSubstep = pending < 2.0 || completed >= frameCap - 1
            tick(isLastSubstep)
            pending -= 1.0
            completed++
            if (isLastSubstep) break
            if (!canContinueFrame(completed)) {
                stoppedByBudget = true
                break
            }
        }

        // If we hit the anti-overshoot cap (not a per-frame render budget cut), drop remaining whole-step
        // wall debt immediately into discardedSteps instead of speeding up future frames.
        if (!stoppedByBudget && pending >= 1.0 && completed >= frameCap) {
            val overdue = floor(pending).toInt()
            discardedSteps += overdue
            pending -= overdue
        }

        measuredWall += realSeconds
        measuredSteps += completed
        if (measuredWall >= MEASURE_WINDOW_SEC - 1e-9) {
            measuredMultiplier = measuredSteps / (60.0 * measuredWall)
            measuredWall = 0.0
            measuredSteps = 0L
        }
        return OfflinePacingFrame(completed, pending)
    }

    companion object {
        const val MEASURE_WINDOW_SEC: Double = 0.5
        const val MAX_RECOVERY_MULTIPLIER: Double = 1.05
    }
}
