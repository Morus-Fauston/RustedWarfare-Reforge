package com.rustedwarfare.reforge.client.replay

import com.rustedwarfare.reforge.client.session.OfflineRate
import com.rustedwarfare.reforge.core.sim.Observation
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver
import com.rustedwarfare.reforge.core.sim.replay.ReplayHotAnchor
import com.rustedwarfare.reforge.core.sim.replay.ReplayTape

/**
 * Five-tier replay speed selector (`0.5× / 1× / 2× / 4× / 8×`) keeping [OfflineRate] untouched.
 * `0.5×` is implemented orthogonally inside [ReplayPlaybackController]
 * via half-rate substep division on top of `OfflineRate.NORMAL`.
 */
internal enum class ReplaySpeed(
    val label: String,
    val multiplier: Double,
    val clockRate: OfflineRate,
    val isHalfSpeed: Boolean,
) {
    HALF("0.5×", 0.5, OfflineRate.NORMAL, true),
    NORMAL("1×", 1.0, OfflineRate.NORMAL, false),
    DOUBLE("2×", 2.0, OfflineRate.DOUBLE, false),
    QUADRUPLE("4×", 4.0, OfflineRate.QUADRUPLE, false),
    OCTUPLE("8×", 8.0, OfflineRate.OCTUPLE, false),
    ;

    companion object {
        fun fromClockRate(rate: OfflineRate, halfSpeed: Boolean = false): ReplaySpeed = when {
            halfSpeed -> HALF
            rate == OfflineRate.NORMAL -> NORMAL
            rate == OfflineRate.DOUBLE -> DOUBLE
            rate == OfflineRate.QUADRUPLE -> QUADRUPLE
            rate == OfflineRate.OCTUPLE -> OCTUPLE
            else -> NORMAL
        }
    }
}

/**
 * Wraps [ReplayDriver] with a `6`-slot `@900`-step LRU in-memory hot checkpoint cache,
 * release / `120ms` debounce timeline scrubbing, `-10s / +10s` relative jumps, and `0.5× ~ 8×`
 * five-tier playback speed control.
 */
internal class ReplayPlaybackController(
    initialDriver: ReplayDriver,
    private val hotAnchorInterval: Long = HOT_ANCHOR_INTERVAL,
    private val hotAnchorCapacity: Int = HOT_ANCHOR_CAPACITY,
    private val scrubDebounceMs: Long = SCRUB_DEBOUNCE_MS,
) : AutoCloseable {
    data class SeekResult(
        val driver: ReplayDriver,
        val replacedDriver: Boolean,
        val usedHotAnchorStep: Long?,
        val targetStep: Long,
    )

    init {
        require(hotAnchorInterval > 0L)
        require(hotAnchorCapacity > 0)
        require(scrubDebounceMs >= 0L)
    }

    var driver: ReplayDriver = initialDriver
        private set

    val tape: ReplayTape get() = driver.tape
    val currentStep: Long get() = driver.currentStep.coerceAtLeast(0L)
    val nextStep: Long get() = driver.nextStep
    val lastStep: Long get() = driver.lastStep
    val minSeekStep: Long get() = tape.firstSeekStep
    val ended: Boolean get() = driver.ended

    var speed: ReplaySpeed = ReplaySpeed.NORMAL
        private set
    private var halfStepPhase: Boolean = false

    // Access-ordered LRU cache of up to 6 in-memory hot checkpoints captured at 900-step multiples.
    private val hotAnchors = LinkedHashMap<Long, ReplayHotAnchor>(hotAnchorCapacity * 2, 0.75f, true)

    init {
        for (captured in initialDriver.drainCapturedHotAnchors()) {
            insertHotAnchor(captured)
        }
    }

    var isScrubbing: Boolean = false
        private set
    var scrubPreviewStep: Long = currentStep
        private set
    private var lastScrubUpdateMs: Long = 0L
    private var pendingScrubCommit: Boolean = false

    val displayStep: Long
        get() = if (isScrubbing) scrubPreviewStep else currentStep

    val progressFraction: Float
        get() {
            val span = (lastStep - minSeekStep).coerceAtLeast(1L)
            return ((displayStep - minSeekStep).toDouble() / span.toDouble()).toFloat().coerceIn(0f, 1f)
        }

    fun hotAnchorSteps(): List<Long> = hotAnchors.keys.toList()

    fun hotAnchorCount(): Int = hotAnchors.size

    internal fun retainedHotAnchorsForTest(): Collection<ReplayHotAnchor> = hotAnchors.values

    fun selectSpeed(next: ReplaySpeed) {
        if (speed != next) {
            speed = next
            halfStepPhase = false
        }
    }

    /**
     * Orthogonal `0.5×` substep gate: when playing at `0.5×`, returns `true` on every second
     * nominal `1×` simulation tick so playback advances at exact half speed without altering
     * [OfflineRate] or core step cadence.
     */
    fun shouldAdvanceOnClockSubstep(): Boolean {
        if (!speed.isHalfSpeed) return true
        halfStepPhase = !halfStepPhase
        return halfStepPhase
    }

    fun advance(materializeObservation: Boolean = true): Observation {
        val obs = driver.advance(materializeObservation)
        maybeCaptureHotAnchor()
        return obs
    }

    fun maybeCaptureHotAnchor(): Boolean {
        val step = driver.currentStep
        if (step < 0L) return false
        if ((step + 1L) % hotAnchorInterval != 0L) return false
        if (step in hotAnchors) return false
        val captured = driver.captureHotAnchor() ?: return false
        insertHotAnchor(captured)
        return true
    }

    private fun insertHotAnchor(anchor: ReplayHotAnchor) {
        hotAnchors[anchor.step] = anchor
        while (hotAnchors.size > hotAnchorCapacity) {
            val eldestKey = hotAnchors.keys.firstOrNull() ?: break
            hotAnchors.remove(eldestKey)
        }
    }

    fun stepForFraction(fraction: Float): Long {
        val f = fraction.coerceIn(0f, 1f).toDouble()
        val span = (lastStep - minSeekStep).coerceAtLeast(0L)
        return (minSeekStep + kotlin.math.round(span * f).toLong()).coerceIn(minSeekStep, lastStep)
    }

    fun beginScrub(targetStep: Long, nowMs: Long) {
        isScrubbing = true
        scrubPreviewStep = targetStep.coerceIn(minSeekStep, lastStep)
        lastScrubUpdateMs = nowMs
        pendingScrubCommit = true
    }

    fun updateScrub(targetStep: Long, nowMs: Long) {
        val clamped = targetStep.coerceIn(minSeekStep, lastStep)
        isScrubbing = true
        if (clamped != scrubPreviewStep) {
            scrubPreviewStep = clamped
            lastScrubUpdateMs = nowMs
            pendingScrubCommit = true
        }
    }

    /**
     * Commits a debounced seek when the user holds the timeline thumb still for `>= 120ms`.
     * Returns non-null [SeekResult] when a seek was executed.
     */
    fun pollScrubDebounce(nowMs: Long): SeekResult? {
        if (!isScrubbing || !pendingScrubCommit) return null
        if (nowMs - lastScrubUpdateMs < scrubDebounceMs) return null
        pendingScrubCommit = false
        return try {
            seekTo(scrubPreviewStep)
        } catch (failure: com.rustedwarfare.reforge.core.sim.replay.ReplayFailure) {
            cancelScrub()
            throw failure
        }
    }

    fun endScrub(finalStep: Long = scrubPreviewStep): SeekResult? {
        val target = finalStep.coerceIn(minSeekStep, lastStep)
        isScrubbing = false
        pendingScrubCommit = false
        scrubPreviewStep = target
        return try {
            seekTo(target)
        } catch (failure: com.rustedwarfare.reforge.core.sim.replay.ReplayFailure) {
            cancelScrub()
            throw failure
        }
    }

    fun cancelScrub() {
        isScrubbing = false
        pendingScrubCommit = false
        scrubPreviewStep = currentStep
    }

    fun jumpRelativeSeconds(deltaSeconds: Int): SeekResult {
        val base = if (isScrubbing) scrubPreviewStep else currentStep
        val target = (base + deltaSeconds.toLong() * TICKS_PER_SECOND).coerceIn(minSeekStep, lastStep)
        if (isScrubbing) {
            scrubPreviewStep = target
            pendingScrubCommit = false
        }
        return try {
            seekTo(target)
        } catch (failure: com.rustedwarfare.reforge.core.sim.replay.ReplayFailure) {
            cancelScrub()
            throw failure
        }
    }

    /**
     * Seeks to [targetStep] (inclusive) using the union of in-memory LRU hot anchors and
     * persistent file anchors. Intermediate catch-up ticks run with `materializeObservation = false`
     * and only materialize the final target step.
     */
    fun seekTo(targetStep: Long): SeekResult {
        val clamped = targetStep.coerceIn(minSeekStep, lastStep)
        val cur = driver.currentStep
        if (cur == clamped) {
            return SeekResult(driver, replacedDriver = false, usedHotAnchorStep = null, targetStep = clamped)
        }
        // Check if an anchor sits strictly ahead of cur and <= clamped.
        val bestHot = hotAnchors.values.filter { it.step <= clamped }.maxByOrNull { it.step }
        val bestFileStep = tape.keySteps.lastOrNull { it <= clamped }
        val bestAnchorStep = listOfNotNull(bestHot?.step, bestFileStep).maxOrNull()

        if (cur >= 0L && clamped > cur && (bestAnchorStep == null || bestAnchorStep <= cur)) {
            val lastHealthyStep = cur
            try {
                driver.fastForwardTo(clamped) { step ->
                    if ((step + 1L) % hotAnchorInterval == 0L) {
                        maybeCaptureHotAnchor()
                    }
                }
                return SeekResult(driver, replacedDriver = false, usedHotAnchorStep = null, targetStep = clamped)
            } catch (failure: com.rustedwarfare.reforge.core.sim.replay.ReplayFailure) {
                cancelScrub()
                if (driver.isFailed) {
                    val broken = driver
                    val recovered = runCatching {
                        broken.reopenAt(
                            targetStep = lastHealthyStep,
                            hotAnchors = hotAnchors.values,
                            collectHotAnchorInterval = hotAnchorInterval,
                            collectHotAnchorCapacity = hotAnchorCapacity,
                        )
                    }.getOrNull()
                    if (recovered != null) {
                        for (captured in recovered.drainCapturedHotAnchors()) insertHotAnchor(captured)
                        driver = recovered
                        runCatching { broken.close() }
                    }
                }
                throw failure
            }
        }

        // Refresh LRU recency when a hot anchor will be consulted.
        if (bestHot != null && (bestFileStep == null || bestHot.step >= bestFileStep)) {
            hotAnchors[bestHot.step]
        }

        val previous = driver
        val nextDriver = try {
            previous.reopenAt(
                targetStep = clamped,
                hotAnchors = hotAnchors.values,
                collectHotAnchorInterval = hotAnchorInterval,
                collectHotAnchorCapacity = hotAnchorCapacity,
            )
        } catch (failure: com.rustedwarfare.reforge.core.sim.replay.ReplayFailure) {
            cancelScrub()
            throw failure
        }
        for (captured in nextDriver.drainCapturedHotAnchors()) {
            insertHotAnchor(captured)
        }
        driver = nextDriver
        previous.close()
        maybeCaptureHotAnchor()
        return SeekResult(
            driver = nextDriver,
            replacedDriver = true,
            usedHotAnchorStep = nextDriver.restoredFromHotAnchorStep,
            targetStep = clamped,
        )
    }

    override fun close() {
        hotAnchors.clear()
        driver.close()
    }

    companion object {
        const val HOT_ANCHOR_INTERVAL: Long = 900L
        const val HOT_ANCHOR_CAPACITY: Int = 6
        const val SCRUB_DEBOUNCE_MS: Long = 120L
        const val RELATIVE_JUMP_SECONDS: Int = 10
        const val TICKS_PER_SECOND: Long = 60L
    }
}
