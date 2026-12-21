package com.rustedwarfare.reforge.client.session

import com.rustedwarfare.reforge.client.*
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
    private var recoverySeconds = 0.0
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
        recoverySeconds = 0.0
        measuredWall = 0.0
        measuredSteps = 0
        measuredMultiplier = null
    }

    fun advance(realSeconds: Double, tick: () -> Unit): PacingFrame =
        advanceWithLastFlag(realSeconds) { tick() }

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
        val scheduled = pending + realSeconds * 60.0 * rate.multiplier
        require(scheduled.isFinite()) { "Host step backlog overflow" }
        var completed = 0
        val baseSteps = rate.multiplier
        val maxSubsteps = if (rate.multiplier >= 8) 12 else 8
        // Bound wall-clock demand only. Never skip a simulation index or shorten a tick.
        pending = scheduled.coerceAtMost(12.0 * baseSteps)
        discardedSteps = scheduled - pending
        while (pending >= 1.0 && completed < maxSubsteps) {
            val isLastSubstep = pending < 2.0 || completed >= maxSubsteps - 1
            tick(isLastSubstep)
            pending -= 1.0
            completed++
            if (isLastSubstep || !canContinueFrame(completed)) break
        }
        // At 8x, twelve steps per frame drain only four net steps at 60 Hz.
        // Stop sustained catch-up after 200 ms of spare capacity, retaining sub-tick phase.
        recoverySeconds = if (pending >= 1.0 && completed > realSeconds * 60.0 * baseSteps) {
            recoverySeconds + realSeconds
        } else 0.0
        // Host frame deltas originate as Float seconds.
        if (recoverySeconds >= 0.2 - Math.ulp(0.2f)) {
            val overdue = pending.toInt()
            discardedSteps += overdue
            pending -= overdue
            recoverySeconds = 0.0
        }
        measuredWall += realSeconds
        measuredSteps += completed
        if (measuredWall >= .5) {
            measuredMultiplier = measuredSteps / (60.0 * measuredWall)
            measuredWall = 0.0
            measuredSteps = 0
        }
        return OfflinePacingFrame(completed, pending)
    }
}
