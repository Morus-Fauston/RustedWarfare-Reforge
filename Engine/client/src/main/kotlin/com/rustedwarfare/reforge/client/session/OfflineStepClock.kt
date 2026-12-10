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
        clearMeasurement()
    }
    fun reset() {
        rate = Rate.NORMAL
        isPaused = false
        pending = 0.0
        clearMeasurement()
    }

    private fun clearMeasurement() {
        measuredWall = 0.0
        measuredSteps = 0
        measuredMultiplier = null
    }

    fun advance(realSeconds: Double, tick: () -> Unit): PacingFrame =
        advanceWithLastFlag(realSeconds) { tick() }

    fun advanceWithLastFlag(
        realSeconds: Double,
        canRunExtraCatchup: () -> Boolean = { true },
        canContinueFrame: (completedSteps: Int) -> Boolean = { true },
        tick: (isLastSubstep: Boolean) -> Unit,
    ): PacingFrame {
        require(realSeconds.isFinite() && realSeconds >= 0.0) { "Finite nonnegative host frame time required" }
        if (isPaused) return PacingFrame(0, pending)
        val scheduled = pending + realSeconds * 60.0 * rate.multiplier
        require(scheduled.isFinite()) { "Host step backlog overflow" }
        pending = scheduled
        var completed = 0
        val baseSteps = rate.multiplier
        val maxSubsteps = if (rate.multiplier >= 8) 12 else 8
        while (pending >= 1.0 && completed < maxSubsteps) {
            val isLastSubstep = pending < 2.0 || completed >= maxSubsteps - 1 || (completed + 1 >= baseSteps && !canRunExtraCatchup())
            tick(isLastSubstep)
            pending -= 1.0
            completed++
            if (isLastSubstep || !canContinueFrame(completed)) break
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
