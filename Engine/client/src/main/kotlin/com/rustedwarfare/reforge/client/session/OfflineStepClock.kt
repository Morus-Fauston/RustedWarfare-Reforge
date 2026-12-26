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
    var halfRateSubsteps = false
        private set
    var isPaused = false
        private set
    internal var discardedSteps = 0.0
        private set
    private var pending = 0.0
    private var elapsedWallSec = 0.0
    private var commitTimesSec = DoubleArray(INITIAL_RING_CAPACITY)
    private var commitStepCounts = IntArray(INITIAL_RING_CAPACITY)
    private var ringHead = 0
    private var ringSize = 0
    private var rollingWindowSteps = 0L
    private var measuredMultiplier: Double? = null
    val actualMultiplier: Double? get() = if (isPaused) 0.0 else measuredMultiplier

    @JvmOverloads
    fun setRate(value: Rate, halfRateSubsteps: Boolean = false) {
        if (value != rate || halfRateSubsteps != this.halfRateSubsteps) {
            if (value.multiplier < rate.multiplier || (halfRateSubsteps && !this.halfRateSubsteps)) {
                pending = 0.0
            }
            clearMeasurement()
        }
        rate = value
        this.halfRateSubsteps = halfRateSubsteps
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
        halfRateSubsteps = false
        isPaused = false
        pending = 0.0
        discardedSteps = 0.0
        clearMeasurement()
    }

    private fun clearMeasurement() {
        elapsedWallSec = 0.0
        ringHead = 0
        ringSize = 0
        rollingWindowSteps = 0L
        measuredMultiplier = null
    }

    private fun activeStepsAfterCutoff(cutoffWallSec: Double): Long {
        if (ringSize == 0) return 0L
        val threshold = cutoffWallSec + WINDOW_EPSILON_SEC
        var expiredSteps = 0L
        val cap = commitTimesSec.size
        var idx = ringHead
        var scanned = 0
        while (scanned < ringSize) {
            if (commitTimesSec[idx] <= threshold) {
                expiredSteps += commitStepCounts[idx]
                idx = (idx + 1) % cap
                scanned++
            } else {
                break
            }
        }
        return (rollingWindowSteps - expiredSteps).coerceAtLeast(0L)
    }

    private fun evictExpiredWindowEntries(cutoffWallSec: Double) {
        val threshold = cutoffWallSec + WINDOW_EPSILON_SEC
        val cap = commitTimesSec.size
        while (ringSize > 0 && commitTimesSec[ringHead] <= threshold) {
            rollingWindowSteps -= commitStepCounts[ringHead]
            ringHead = (ringHead + 1) % cap
            ringSize--
        }
        if (ringSize == 0) {
            ringHead = 0
            rollingWindowSteps = 0L
        }
    }

    private fun appendWindowCommit(wallTimeSec: Double, steps: Int) {
        if (steps <= 0) return
        if (ringSize == commitTimesSec.size) {
            val oldCap = commitTimesSec.size
            val newCap = oldCap * 2
            val nextTimes = DoubleArray(newCap)
            val nextCounts = IntArray(newCap)
            for (i in 0 until ringSize) {
                val src = (ringHead + i) % oldCap
                nextTimes[i] = commitTimesSec[src]
                nextCounts[i] = commitStepCounts[src]
            }
            commitTimesSec = nextTimes
            commitStepCounts = nextCounts
            ringHead = 0
        }
        val tail = (ringHead + ringSize) % commitTimesSec.size
        commitTimesSec[tail] = wallTimeSec
        commitStepCounts[tail] = steps
        ringSize++
        rollingWindowSteps += steps
    }

    fun advance(realSeconds: Double, tick: () -> Unit): PacingFrame =
        advanceWithLastFlag(realSeconds) { tick() }

    /**
     * Advances simulation steps with strict offline anti-overshoot pacing:
     * - Caps per-frame execution at `rate.multiplier + 1` substeps (never leaping to 12x after slow frames);
     * - Enforces a hard `<= 1.05 * targetRate` ceiling across every continuous `(T - 0.5s, T]` sliding window;
     * - Discards expired slow-frame wall debt cleanly into [discardedSteps] while preserving exact step-budget
     *   conservation and never skipping a simulation step index.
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

        // Enforce <= 1.05x effective multiplier across every continuous (T - 0.5s, T] sliding window.
        val nextWallSec = elapsedWallSec + realSeconds
        val cutoffWallSec = nextWallSec - MEASURE_WINDOW_SEC
        val activeInWindow = activeStepsAfterCutoff(cutoffWallSec)
        val windowDuration = maxOf(MEASURE_WINDOW_SEC, realSeconds)
        val windowMaxSteps = if (halfRateSubsteps) {
            val maxReplaySteps = floor(windowDuration * 60.0 * (baseSteps * 0.5) * MAX_RECOVERY_MULTIPLIER + 1e-9).toLong()
            maxReplaySteps * 2L
        } else {
            floor(windowDuration * 60.0 * baseSteps * MAX_RECOVERY_MULTIPLIER + 1e-9).toLong()
        }
        val windowRemaining = (windowMaxSteps - activeInWindow).coerceAtLeast(0L).toInt()
        val allowedByWindow = if (activeInWindow == 0L) maxOf(1, windowRemaining) else windowRemaining
        val frameCap = minOf(maxSubsteps, allowedByWindow)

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

        evictExpiredWindowEntries(cutoffWallSec)
        appendWindowCommit(nextWallSec, completed)
        elapsedWallSec = nextWallSec
        if (elapsedWallSec >= MEASURE_WINDOW_SEC - 1e-9) {
            measuredMultiplier = rollingWindowSteps.toDouble() / (60.0 * windowDuration)
        }
        return OfflinePacingFrame(completed, pending)
    }

    companion object {
        const val MEASURE_WINDOW_SEC: Double = 0.5
        const val MAX_RECOVERY_MULTIPLIER: Double = 1.05
        private const val INITIAL_RING_CAPACITY: Int = 2048
        private const val WINDOW_EPSILON_SEC: Double = 1e-11
    }
}
