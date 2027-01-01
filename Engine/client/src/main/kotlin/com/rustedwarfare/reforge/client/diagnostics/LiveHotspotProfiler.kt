package com.rustedwarfare.reforge.client.diagnostics
import com.rustedwarfare.reforge.core.sim.SimHotspotCollector
import com.rustedwarfare.reforge.core.sim.SimHotspotStage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import com.rustedwarfare.reforge.client.*

/**
 * Unified 14-stage hotspot taxonomy (ENG-P017-003 / Seven-SP Spec §2.5.3):
 * 9 authoritative simulation stages + 5 client observation/rendering stages.
 */
internal enum class HotspotStage(val key: String, val isSimulation: Boolean) {
    NAV_FLOW("nav.flow", true),
    NAV_PLAN("nav.plan", true),
    NAV_AVOID("nav.avoid", true),
    SIM_CONTACT("sim.contact", true),
    SIM_VISION("sim.vision", true),
    SIM_COMBAT("sim.combat", true),
    SIM_FORK_COMMIT("sim.forkCommit", true),
    SIM_AI("sim.ai", true),
    SIM_RULES("sim.rules", true),
    CLIENT_OBSERVE("client.observe", false),
    RENDER_TERRAIN("render.terrain", false),
    RENDER_ENTITIES("render.entities", false),
    RENDER_MINIMAP("render.minimap", false),
    RENDER_HUD("render.hud", false);

    companion object {
        val ALL: List<HotspotStage> = entries
        const val COUNT: Int = 14
    }
}

internal data class HotspotPercentilesMs(
    val mean: Double,
    val p50: Double,
    val p95: Double,
    val p99: Double,
    val max: Double,
)

internal data class SlowFrameSnapshot(
    val frameIndex: Long,
    val stepIndex: Long,
    val frameWorkMs: Double,
    val frameIntervalMs: Double,
    val executedSubsteps: Int,
    val pendingSteps: Double,
    val liveUnits: Int,
    val activeFlowFields: Int,
    val cachedFlowFields: Int,
    val memoryInterval: MemoryInterval?,
    val dominantStage: String,
    val stagesMs: Map<String, Double>,
)

internal data class HotspotSummary(
    val schemaVersion: Int = 1,
    val generatedAtUtc: String,
    val mapId: String,
    val mapWidthTiles: Int,
    val mapHeightTiles: Int,
    val visualSource: String?,
    val visualProfile: String?,
    val visualIdentity: String?,
    val totalMatchFrames: Long,
    val warmupFramesSkipped: Int,
    val steadyStateSampledFrames: Int,
    val slowFrameThresholdMs: Double,
    val slowFrameCount: Long,
    val totalExecutedSubsteps: Long,
    val firstRecordedStepIndex: Long,
    val lastStepIndex: Long,
    val requestedRateMultiplier: Int,
    val effectiveRateMultiplier: Double,
    val discardedSteps: Double,
    val maxPendingSteps: Double,
    val finalPendingSteps: Double,
    val meanSubstepsPerFrame: Double,
    val peakLiveUnits: Int,
    val finalLiveUnits: Int,
    val peakActiveFlowFields: Int,
    val peakCachedFlowFields: Int,
    val memory: MemoryTotals,
    val profilerSelfOverheadMsPerFrame: Double,
    val frameWorkMs: HotspotPercentilesMs,
    val frameIntervalMs: HotspotPercentilesMs,
    val stagesMs: Map<String, HotspotPercentilesMs>,
    val slowFramesTop10: List<SlowFrameSnapshot>,
    val ledgerFields: String,
)

/**
 * Reflection-guarded JVM thread allocation & GC pause reader so `:Engine:client` remains 100% safe
 * on Android runtimes where `java.lang.management.ManagementFactory` is absent.
 */
interface RuntimeMemoryTelemetry {
    val minPollNanos: Long get() = 0L
    fun blockingGcCountAndTimeMs(): Pair<Long, Long>? = null
    val allocationAvailable: Boolean get() = true
    val gcAvailable: Boolean get() = true
    fun currentThreadAllocatedBytes(): Long?
    fun totalGcCountAndTimeMs(): Pair<Long, Long>?
}

internal class JvmMemoryTelemetry(
    lookup: (String) -> Class<*> = { Class.forName(it) },
) : RuntimeMemoryTelemetry {
    private val factory = runCatching { lookup("java.lang.management.ManagementFactory") }.getOrNull()
    private val readBytes: (() -> Long?)? = runCatching {
        val api = lookup("com.sun.management.ThreadMXBean")
        val bean = factory?.getMethod("getThreadMXBean")?.invoke(null)
        check(api.isInstance(bean) && api.getMethod("isThreadAllocatedMemorySupported").invoke(bean) == true)
        val enabled = api.getMethod("isThreadAllocatedMemoryEnabled")
        if (enabled.invoke(bean) != true) {
            api.getMethod("setThreadAllocatedMemoryEnabled", Boolean::class.javaPrimitiveType).invoke(bean, true)
            check(enabled.invoke(bean) == true)
        }
        val read = api.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        @Suppress("DEPRECATION")
        fun readCurrent(): Long? = if (enabled.invoke(bean) == true) {
            (read.invoke(bean, Thread.currentThread().id) as? Long)?.takeIf { it >= 0L }
        } else null
        ::readCurrent
    }.getOrNull()

    private val readGc: (() -> Pair<Long, Long>)? = runCatching {
        val api = lookup("java.lang.management.GarbageCollectorMXBean")
        val beans = factory?.getMethod("getGarbageCollectorMXBeans")?.invoke(null) as List<*>
        check(beans.isNotEmpty())
        val count = api.getMethod("getCollectionCount")
        val time = api.getMethod("getCollectionTime")
        fun readAll(): Pair<Long, Long> {
            var collections = 0L
            var millis = 0L
            for (bean in beans) {
                val n = count.invoke(bean) as Long
                val t = time.invoke(bean) as Long
                check(n >= 0 && t >= 0)
                collections = Math.addExact(collections, n)
                millis = Math.addExact(millis, t)
            }
            return collections to millis
        }
        ::readAll
    }.getOrNull()

    override val allocationAvailable get() = readBytes != null
    override val gcAvailable get() = readGc != null
    override fun currentThreadAllocatedBytes() = readBytes?.invoke()
    override fun totalGcCountAndTimeMs() = readGc?.invoke()
}

private val defaultTelemetry by lazy { JvmMemoryTelemetry() }

internal data class MemoryInterval(
    val firstFrame: Long,
    val lastFrame: Long,
    val allocatedBytes: Long?,
    val gcCountDelta: Long?,
    val gcCollectionMsDelta: Long?,
)

internal data class MemoryTotals(
    val frames: Long,
    val elapsedNanos: Long,
    val allocationFrames: Long,
    val gcFrames: Long,
    val totalAllocatedBytes: Long?,
    val gcCountDelta: Long?,
    val gcCollectionMsDelta: Long?,
    val firstAllocationGap: String?,
    val firstGcGap: String?,
    val blockingCount: Long?,
    val blockingMs: Long?,
) {
    val meanAllocatedBytesPerFrame = totalAllocatedBytes?.toDouble()?.div(frames)
    val allocationRateMiBPerSec = if (elapsedNanos > 0) {
        totalAllocatedBytes?.let { it.toDouble() * 1e9 / elapsedNanos / 1048576.0 }
    } else null
}

/** Frame indices are inclusive. A missing endpoint breaks the chain for that metric only. */
private class MemorySampler(
    private val telemetry: RuntimeMemoryTelemetry,
    private val clock: () -> Long,
) {
    private var frames = 0L
    private var start = 0L
    private var elapsed = 0L
    private var thread: Thread? = null
    private var bytes: Long? = null
    private var gc: Pair<Long, Long>? = null
    private var allocationFrames = 0L
    private var blocking: Pair<Long, Long>? = null
    private var blockingCount = 0L
    private var blockingMs = 0L
    private var breakdownValid = true
    private var gcFrames = 0L
    private var totalBytes = 0L
    private var totalCount = 0L
    private var totalTime = 0L
    private var allocationGap: String? = null
    private var gcGap: String? = null

    private fun readBytes() = runCatching {
        telemetry.currentThreadAllocatedBytes()?.takeIf { it >= 0L }
    }.getOrNull()

    private fun readGc() = runCatching {
        telemetry.totalGcCountAndTimeMs()?.takeIf { it.first >= 0L && it.second >= 0L }
    }.getOrNull()

    private fun readBlocking() = runCatching {
        telemetry.blockingGcCountAndTimeMs()?.takeIf { it.first >= 0L && it.second >= 0L }
    }.getOrNull()

    fun begin() {
        blocking = readBlocking()
        thread = Thread.currentThread()
        start = clock()
        bytes = readBytes()
        gc = readGc()
    }

    fun sample(completedFrames: Long): MemoryInterval? {
        if (completedFrames <= frames) return null
        val now = clock()
        val currentThread = Thread.currentThread()
        val nextBytes = readBytes()
        val nextGc = readGc()
        val previousBytes = bytes
        val previousGc = gc
        val covered = completedFrames - frames
        val allocation = if (currentThread === thread && previousBytes != null && nextBytes != null &&
            nextBytes >= previousBytes
        ) {
            allocationFrames += covered
            (nextBytes - previousBytes).also { totalBytes += it }
        } else {
            if (allocationGap == null) allocationGap = when {
                !telemetry.allocationAvailable -> "unavailable"
                currentThread !== thread -> "thread changed"
                previousBytes == null || nextBytes == null -> "missing endpoint"
                else -> "counter rollback"
            }
            null
        }
        var count: Long? = null
        var time: Long? = null
        if (previousGc != null && nextGc != null &&
            nextGc.first >= previousGc.first && nextGc.second >= previousGc.second
        ) {
            gcFrames += covered
            count = nextGc.first - previousGc.first
            time = nextGc.second - previousGc.second
            totalCount += count
            totalTime += time
        } else if (gcGap == null) {
            gcGap = when {
                !telemetry.gcAvailable -> "unavailable"
                previousGc == null || nextGc == null -> "missing endpoint"
                else -> "counter rollback"
            }
        }
        val previous = blocking
        val next = readBlocking()
        blocking = next
        if (breakdownValid && previous != null && next != null && count != null && time != null &&
            next.first - previous.first in 0L..count && next.second - previous.second in 0L..time
        ) {
            blockingCount += next.first - previous.first
            blockingMs += next.second - previous.second
        } else breakdownValid = false
        val interval = MemoryInterval(frames, completedFrames - 1L, allocation, count, time)
        frames = completedFrames
        elapsed = now - start
        thread = currentThread
        bytes = nextBytes
        gc = nextGc
        return interval
    }

    fun totals(): MemoryTotals {
        val gcComplete = frames > 0 && gcFrames == frames
        return MemoryTotals(
            frames, elapsed, allocationFrames, gcFrames,
            totalBytes.takeIf { frames > 0 && allocationFrames == frames },
            totalCount.takeIf { gcComplete }, totalTime.takeIf { gcComplete },
            allocationGap, gcGap,
            blockingCount.takeIf { gcComplete && breakdownValid },
            blockingMs.takeIf { gcComplete && breakdownValid },
        )
    }
}

/**
 * Always-on, zero-heavy-IO segmented hotspot profiler (ENG-P017-003).
 *
 * Uses fixed primitive ring buffers (no per-frame heap allocation on the steady path),
 * supports live `F3+H` readout, captures slow frames (`> 33 ms`) Top-10 snapshots, and
 * emits a compact `hotspot-summary.json` receipt on match exit / disposal.
 */
internal class LiveHotspotProfiler(
    val ringCapacity: Int = DEFAULT_RING_CAPACITY,
    val warmupFramesToSkip: Int = DEFAULT_WARMUP_FRAMES,
    val slowFrameThresholdMs: Double = DEFAULT_SLOW_FRAME_THRESHOLD_MS,
    private val telemetry: RuntimeMemoryTelemetry = defaultTelemetry,
    private val telemetryClock: () -> Long = System::nanoTime,
) {
    init {
        require(ringCapacity >= 16) { "ringCapacity must be >= 16, got $ringCapacity" }
        require(warmupFramesToSkip >= 0) { "warmupFramesToSkip must be >= 0" }
        require(slowFrameThresholdMs > 0.0) { "slowFrameThresholdMs must be > 0.0" }
    }

    private val frameWorkRing = LongArray(ringCapacity)
    private val frameIntervalRing = LongArray(ringCapacity)
    private val stageRing = LongArray(ringCapacity * HotspotStage.COUNT)
    private val scratchFrameStages = LongArray(HotspotStage.COUNT)
    private val scratchSort = LongArray(ringCapacity)

    private var ringWriteIndex = 0
    private var ringCount = 0

    private var mapId: String = "sandbox"
    private var mapWidthTiles: Int = 0
    private var mapHeightTiles: Int = 0
    private var visualSource: String? = null
    private var visualProfile: String? = null
    private var visualIdentity: String? = null

    private var activeFrameStartNanos: Long = 0L
    private var previousMatchFrameStartNanos: Long = 0L
    private var matchFirstFrameNanos: Long = 0L
    private var matchLastFrameEndNanos: Long = 0L
    private var ledger = PerformanceLedger(ringCapacity)
    private var lastPollNanos = 0L
    private var sampler = MemorySampler(telemetry, telemetryClock)
    private var frameOpen: Boolean = false

    var totalMatchFrames: Long = 0L
        private set
    private var skippedWarmupCount: Int = 0
    var slowFrameCount: Long = 0L
        private set
    var totalExecutedSubsteps: Long = 0L
        private set
    private var firstStepIndex: Long = -1L
    private var lastStepIndex: Long = 0L
    private var requestedRateMultiplier: Int = 1
    private var latestEffectiveMultiplier: Double? = null
    private var discardedSteps = 0.0
    var recentRenderNanos = 0L
        private set

    fun addDiscardedSteps(steps: Double) {
        discardedSteps = (discardedSteps + steps).coerceAtMost(Double.MAX_VALUE)
    }

    private var maxPendingSteps: Double = 0.0
    private var finalPendingSteps: Double = 0.0
    private var peakLiveUnits: Int = 0
    private var finalLiveUnits: Int = 0
    private var peakActiveFlowFields: Int = 0
    private var peakCachedFlowFields: Int = 0
    private var totalSelfOverheadNanos: Long = 0L

    private val slowFramesTop10 = ArrayList<SlowFrameSnapshot>(MAX_SLOW_FRAMES)

    fun resetMatch(
        mapId: String = "sandbox",
        widthTiles: Int = 0,
        heightTiles: Int = 0,
        visualSource: String? = null,
        visualProfile: String? = null,
        visualIdentity: String? = null,
    ) {
        this.mapId = mapId
        this.mapWidthTiles = widthTiles
        this.mapHeightTiles = heightTiles
        this.visualSource = visualSource
        this.visualProfile = visualProfile
        this.visualIdentity = visualIdentity
        ringWriteIndex = 0
        ringCount = 0
        scratchFrameStages.fill(0L)
        activeFrameStartNanos = 0L
        previousMatchFrameStartNanos = 0L
        matchFirstFrameNanos = 0L
        matchLastFrameEndNanos = 0L
        frameOpen = false
        totalMatchFrames = 0L
        skippedWarmupCount = 0
        slowFrameCount = 0L
        totalExecutedSubsteps = 0L
        firstStepIndex = -1L
        lastStepIndex = 0L
        requestedRateMultiplier = 1
        latestEffectiveMultiplier = null
        discardedSteps = 0.0
        recentRenderNanos = 0L
        maxPendingSteps = 0.0
        finalPendingSteps = 0.0
        peakLiveUnits = 0
        finalLiveUnits = 0
        peakActiveFlowFields = 0
        peakCachedFlowFields = 0
        ledger = PerformanceLedger(ringCapacity)
        sampler = MemorySampler(telemetry, telemetryClock)
        totalSelfOverheadNanos = 0L
        slowFramesTop10.clear()
    }

    fun updateVisualIdentity(source: String?, profile: String?, identity: String?) {
        if (source != null) visualSource = source
        if (profile != null) visualProfile = profile
        if (identity != null) visualIdentity = identity
    }

    fun beginMatchFrame(nowNanos: Long = System.nanoTime()) {
        scratchFrameStages.fill(0L)
        if (totalMatchFrames == 0L) {
            sampler.begin()
            lastPollNanos = nowNanos
        }
        activeFrameStartNanos = nowNanos
        frameOpen = true
    }

    fun addClientStageNanos(stage: HotspotStage, deltaNanos: Long) {
        if (frameOpen && deltaNanos > 0L) {
            scratchFrameStages[stage.ordinal] += deltaNanos
        }
    }

    inline fun <T> measureClientStage(stage: HotspotStage, block: () -> T): T {
        val start = System.nanoTime()
        return try {
            block()
        } finally {
            addClientStageNanos(stage, System.nanoTime() - start)
        }
    }

    fun absorbSimCollector(collector: SimHotspotCollector): Int =
        collector.drainTo(scratchFrameStages)

    fun sampleThermal(status: Int?) { ledger.thermalStatus = status }

    fun medianDrawCalls(): Int = ledger.medianDrawCalls()

    fun recordDraws(calls: Int, textures: Int, shaders: Int) = ledger.recordDraws(calls, textures, shaders)
    fun suspendWindow() = ledger.suspendWindow()

    fun endMatchFrame(
        stepIndex: Long,
        executedSubsteps: Int,
        pendingSteps: Double,
        requestedRate: Int,
        actualMultiplier: Double?,
        liveUnits: Int,
        activeFlowFields: Int,
        cachedFlowFields: Int,
        endNanos: Long = System.nanoTime(),
        projectiles: Int = 0,
        active: Boolean = true,
    ) {
        if (!frameOpen) return
        val overheadStart = System.nanoTime()
        frameOpen = false

        val workNanos = max(0L, endNanos - activeFrameStartNanos)
        val intervalNanos = if (previousMatchFrameStartNanos > 0L) {
            max(workNanos, activeFrameStartNanos - previousMatchFrameStartNanos)
        } else {
            workNanos
        }
        previousMatchFrameStartNanos = activeFrameStartNanos
        if (totalMatchFrames == 0L) matchFirstFrameNanos = activeFrameStartNanos
        matchLastFrameEndNanos = endNanos

        var renderNanos = 0L
        for (i in HotspotStage.RENDER_TERRAIN.ordinal..HotspotStage.RENDER_HUD.ordinal) {
            renderNanos += scratchFrameStages[i]
        }
        // Exponential moving average. Limit the influence of a single startup stall.
        recentRenderNanos += (renderNanos.coerceAtMost(16_666_667L) - recentRenderNanos) / 8
        val frameIndex = totalMatchFrames++
        if (firstStepIndex < 0L) firstStepIndex = stepIndex
        lastStepIndex = stepIndex
        totalExecutedSubsteps += max(0, executedSubsteps)
        requestedRateMultiplier = requestedRate
        if (actualMultiplier != null && actualMultiplier.isFinite()) {
            latestEffectiveMultiplier = actualMultiplier
        }
        if (pendingSteps.isFinite()) {
            finalPendingSteps = pendingSteps
            if (pendingSteps > maxPendingSteps) maxPendingSteps = pendingSteps
        }
        finalLiveUnits = liveUnits
        if (liveUnits > peakLiveUnits) peakLiveUnits = liveUnits
        if (activeFlowFields > peakActiveFlowFields) peakActiveFlowFields = activeFlowFields
        if (cachedFlowFields > peakCachedFlowFields) peakCachedFlowFields = cachedFlowFields

        val workMs = nanosToMs(workNanos)
        val isSlow = workMs > slowFrameThresholdMs
        val capture = ledger.trigger(active, endNanos, workNanos, requestedRate, actualMultiplier)
        val sampleJvmTelemetry = capture || (frameIndex and 63L) == 0L ||
            (isSlow && (slowFramesTop10.size < MAX_SLOW_FRAMES || workMs > slowFramesTop10.last().frameWorkMs))
        val poll = if (telemetry.minPollNanos > 0) endNanos - lastPollNanos >= telemetry.minPollNanos else sampleJvmTelemetry
        val interval = if (poll) {
            lastPollNanos = endNanos
            sampler.sample(totalMatchFrames)
        } else null

        ledger.finish(capture, frameIndex >= warmupFramesToSkip, stepIndex, workNanos, actualMultiplier,
            liveUnits, projectiles, scratchFrameStages, interval)
        if (frameIndex < warmupFramesToSkip) {
            skippedWarmupCount++
        } else {
            val slot = ringWriteIndex
            frameWorkRing[slot] = workNanos
            frameIntervalRing[slot] = intervalNanos
            val base = slot * HotspotStage.COUNT
            for (s in 0 until HotspotStage.COUNT) {
                stageRing[base + s] = scratchFrameStages[s]
            }
            ringWriteIndex = (slot + 1) % ringCapacity
            if (ringCount < ringCapacity) ringCount++

            val steadyOverheadEnd = System.nanoTime()
            totalSelfOverheadNanos += max(0L, steadyOverheadEnd - overheadStart)

            if (isSlow) {
                slowFrameCount++
                recordSlowFrame(
                    frameIndex = frameIndex,
                    stepIndex = stepIndex,
                    workMs = workMs,
                    intervalMs = nanosToMs(intervalNanos),
                    executedSubsteps = executedSubsteps,
                    pendingSteps = pendingSteps,
                    liveUnits = liveUnits,
                    activeFlowFields = activeFlowFields,
                    cachedFlowFields = cachedFlowFields,
                    memoryInterval = interval,
                )
            }
        }
    }

    private fun recordSlowFrame(
        frameIndex: Long,
        stepIndex: Long,
        workMs: Double,
        intervalMs: Double,
        executedSubsteps: Int,
        pendingSteps: Double,
        liveUnits: Int,
        activeFlowFields: Int,
        cachedFlowFields: Int,
        memoryInterval: MemoryInterval?,
    ) {
        if (slowFramesTop10.size >= MAX_SLOW_FRAMES && workMs <= slowFramesTop10.last().frameWorkMs) {
            return
        }
        var dominantIdx = 0
        var dominantNanos = -1L
        val stageMap = LinkedHashMap<String, Double>(HotspotStage.COUNT)
        for (i in 0 until HotspotStage.COUNT) {
            val st = HotspotStage.ALL[i]
            val ns = scratchFrameStages[i]
            stageMap[st.key] = round4(nanosToMs(ns))
            if (ns > dominantNanos) {
                dominantNanos = ns
                dominantIdx = i
            }
        }
        val snap = SlowFrameSnapshot(
            frameIndex = frameIndex,
            stepIndex = stepIndex,
            frameWorkMs = round4(workMs),
            frameIntervalMs = round4(intervalMs),
            executedSubsteps = executedSubsteps,
            pendingSteps = round4(pendingSteps),
            liveUnits = liveUnits,
            activeFlowFields = activeFlowFields,
            cachedFlowFields = cachedFlowFields,
            memoryInterval = memoryInterval,
            dominantStage = HotspotStage.ALL[dominantIdx].key,
            stagesMs = stageMap,
        )
        var insertAt = slowFramesTop10.size
        for (i in slowFramesTop10.indices) {
            val existing = slowFramesTop10[i]
            if (snap.frameWorkMs > existing.frameWorkMs ||
                (snap.frameWorkMs == existing.frameWorkMs && snap.frameIndex < existing.frameIndex)
            ) {
                insertAt = i
                break
            }
        }
        slowFramesTop10.add(insertAt, snap)
        while (slowFramesTop10.size > MAX_SLOW_FRAMES) {
            slowFramesTop10.removeAt(slowFramesTop10.lastIndex)
        }
    }

    /** Formats compact monospace lines for the live `F3+H` overlay panel. */
    fun formatOverlayLines(): List<String> {
        if (ringCount == 0) {
            return listOf("hotspots [F3+H] · collecting steady-state frames ($totalMatchFrames / $warmupFramesToSkip)...")
        }
        val work = computePercentiles(frameWorkRing, ringCount)
        fun st(stage: HotspotStage): HotspotPercentilesMs = computeStagePercentiles(stage.ordinal, ringCount)
        val flow = st(HotspotStage.NAV_FLOW)
        val plan = st(HotspotStage.NAV_PLAN)
        val avoid = st(HotspotStage.NAV_AVOID)
        val contact = st(HotspotStage.SIM_CONTACT)
        val vision = st(HotspotStage.SIM_VISION)
        val combat = st(HotspotStage.SIM_COMBAT)
        val fork = st(HotspotStage.SIM_FORK_COMMIT)
        val obs = st(HotspotStage.CLIENT_OBSERVE)
        val ter = st(HotspotStage.RENDER_TERRAIN)
        val ent = st(HotspotStage.RENDER_ENTITIES)
        val mini = st(HotspotStage.RENDER_MINIMAP)
        val hud = st(HotspotStage.RENDER_HUD)

        val memory = sampler.totals()
        val allocation = memory.allocationRateMiBPerSec?.let { String.format(Locale.ROOT, "%.1f MiB/s", it) } ?: "n/a"
        val gc = memory.gcCountDelta?.let { "$it (${memory.gcCollectionMsDelta} ms)" } ?: "n/a"
        fun fmt(p: HotspotPercentilesMs): String =
            String.format(Locale.ROOT, "%.1f/%.1f/%.1f/%.1f", p.p50, p.p95, p.p99, p.max)

        return listOf(
            String.format(
                Locale.ROOT,
                "hotspots [F3+H] · window %d frames · work %.2f/%.2f/%.2f/%.2f ms (P50/95/99/Max)",
                ringCount, work.p50, work.p95, work.p99, work.max,
            ),
            String.format(
                Locale.ROOT,
                "sim nav  flow %s · plan %s · avoid %s · AI %s · rules %s",
                fmt(flow), fmt(plan), fmt(avoid), fmt(st(HotspotStage.SIM_AI)), fmt(st(HotspotStage.SIM_RULES)),
            ),
            String.format(
                Locale.ROOT,
                "sim core contact %s · vision %s · combat %s · fork %s",
                fmt(contact), fmt(vision), fmt(combat), fmt(fork),
            ),
            String.format(
                Locale.ROOT,
                "client   observe %s · terrain %s · entities %s",
                fmt(obs), fmt(ter), fmt(ent),
            ),
            String.format(
                Locale.ROOT,
                "ui map %s · hud %s · slow %d · first %df alloc %s · gc %s · ${ledger.overlay()}",
                fmt(mini), fmt(hud), slowFrameCount, memory.frames, allocation, gc,
            ),
        )
    }

    fun buildSummary(): HotspotSummary {
        if (!frameOpen) sampler.sample(totalMatchFrames)?.let(ledger::completeIntervals)
        val n = ringCount
        val workStats = computePercentiles(frameWorkRing, n)
        val intervalStats = computePercentiles(frameIntervalRing, n)
        val stagesMap = LinkedHashMap<String, HotspotPercentilesMs>(HotspotStage.COUNT)
        for (i in 0 until HotspotStage.COUNT) {
            val st = HotspotStage.ALL[i]
            stagesMap[st.key] = computeStagePercentiles(i, n)
        }
        val elapsedSec = if (matchLastFrameEndNanos > matchFirstFrameNanos) {
            (matchLastFrameEndNanos - matchFirstFrameNanos) / 1_000_000_000.0
        } else 0.0
        val computedEffectiveRate = if (elapsedSec > 1e-3 && totalExecutedSubsteps > 0L) {
            (totalExecutedSubsteps.toDouble() / elapsedSec) / 60.0
        } else {
            latestEffectiveMultiplier ?: 0.0
        }
        val meanSubsteps = if (totalMatchFrames > 0L) totalExecutedSubsteps.toDouble() / totalMatchFrames.toDouble() else 0.0
        val steadyTotalFrames = max(0L, totalMatchFrames - skippedWarmupCount.toLong())
        val selfOverheadMs = if (steadyTotalFrames > 0L) nanosToMs(totalSelfOverheadNanos) / steadyTotalFrames.toDouble() else 0.0

        return HotspotSummary(
            schemaVersion = 1,
            generatedAtUtc = Instant.now().toString(),
            mapId = mapId,
            mapWidthTiles = mapWidthTiles,
            mapHeightTiles = mapHeightTiles,
            visualSource = visualSource,
            visualProfile = visualProfile,
            visualIdentity = visualIdentity,
            totalMatchFrames = totalMatchFrames,
            warmupFramesSkipped = skippedWarmupCount,
            steadyStateSampledFrames = n,
            slowFrameThresholdMs = slowFrameThresholdMs,
            slowFrameCount = slowFrameCount,
            totalExecutedSubsteps = totalExecutedSubsteps,
            firstRecordedStepIndex = max(0L, firstStepIndex),
            lastStepIndex = lastStepIndex,
            requestedRateMultiplier = requestedRateMultiplier,
            effectiveRateMultiplier = round4(computedEffectiveRate),
            discardedSteps = discardedSteps,
            maxPendingSteps = round4(maxPendingSteps),
            finalPendingSteps = round4(finalPendingSteps),
            meanSubstepsPerFrame = round4(meanSubsteps),
            peakLiveUnits = peakLiveUnits,
            finalLiveUnits = finalLiveUnits,
            peakActiveFlowFields = peakActiveFlowFields,
            peakCachedFlowFields = peakCachedFlowFields,
            memory = sampler.totals(),
            profilerSelfOverheadMsPerFrame = round4(selfOverheadMs),
            frameWorkMs = workStats,
            frameIntervalMs = intervalStats,
            stagesMs = stagesMap,
            slowFramesTop10 = slowFramesTop10.toList(),
            ledgerFields = ledger.fields(),
        )
    }

    fun toSummaryJson(summary: HotspotSummary = buildSummary()): String {
        val sb = StringBuilder(4096)
        fun esc(s: String): String = buildString(s.length + 4) {
            for (ch in s) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }
        fun strOrNull(s: String?): String = if (s == null) "null" else "\"${esc(s)}\""
        fun num(d: Double): String = String.format(Locale.ROOT, "%.4f", if (d.isFinite()) d else 0.0)
        fun pctObj(p: HotspotPercentilesMs): String =
            """{"mean":${num(p.mean)},"p50":${num(p.p50)},"p95":${num(p.p95)},"p99":${num(p.p99)},"max":${num(p.max)}}"""

        sb.append("{\n")
        sb.append("  ").append(summary.ledgerFields).append('\n')
        sb.append("  \"schemaVersion\": ").append(summary.schemaVersion).append(",\n")
        sb.append("  \"generatedAtUtc\": ").append(strOrNull(summary.generatedAtUtc)).append(",\n")
        sb.append("  \"mapId\": ").append(strOrNull(summary.mapId)).append(",\n")
        sb.append("  \"mapTiles\": {\"width\": ").append(summary.mapWidthTiles).append(", \"height\": ").append(summary.mapHeightTiles).append("},\n")
        sb.append("  \"visualAssets\": {\"source\": ").append(strOrNull(summary.visualSource))
            .append(", \"profile\": ").append(strOrNull(summary.visualProfile))
            .append(", \"identity\": ").append(strOrNull(summary.visualIdentity)).append("},\n")
        sb.append("  \"frames\": {\n")
        sb.append("    \"totalMatchFrames\": ").append(summary.totalMatchFrames).append(",\n")
        sb.append("    \"warmupFramesSkipped\": ").append(summary.warmupFramesSkipped).append(",\n")
        sb.append("    \"steadyStateSampledFrames\": ").append(summary.steadyStateSampledFrames).append(",\n")
        sb.append("    \"slowFrameThresholdMs\": ").append(num(summary.slowFrameThresholdMs)).append(",\n")
        sb.append("    \"slowFrameCount\": ").append(summary.slowFrameCount).append("\n")
        sb.append("  },\n")
        sb.append("  \"pacing\": {\n")
        sb.append("    \"totalExecutedSubsteps\": ").append(summary.totalExecutedSubsteps).append(",\n")
        sb.append("    \"firstRecordedStepIndex\": ").append(summary.firstRecordedStepIndex).append(",\n")
        sb.append("    \"lastStepIndex\": ").append(summary.lastStepIndex).append(",\n")
        sb.append("    \"requestedRateMultiplier\": ").append(summary.requestedRateMultiplier).append(",\n")
        sb.append("    \"effectiveRateMultiplier\": ").append(num(summary.effectiveRateMultiplier)).append(",\n")
        sb.append("    \"discardedSteps\": ").append(num(summary.discardedSteps)).append(",\n")
        sb.append("    \"maxPendingSteps\": ").append(num(summary.maxPendingSteps)).append(",\n")
        sb.append("    \"finalPendingSteps\": ").append(num(summary.finalPendingSteps)).append(",\n")
        sb.append("    \"meanSubstepsPerFrame\": ").append(num(summary.meanSubstepsPerFrame)).append("\n")
        sb.append("  },\n")
        sb.append("  \"resources\": {\n")
        sb.append("    \"peakLiveUnits\": ").append(summary.peakLiveUnits).append(",\n")
        sb.append("    \"finalLiveUnits\": ").append(summary.finalLiveUnits).append(",\n")
        sb.append("    \"peakActiveFlowFields\": ").append(summary.peakActiveFlowFields).append(",\n")
        sb.append("    \"peakCachedFlowFields\": ").append(summary.peakCachedFlowFields).append(",\n")
        val memory = summary.memory
        sb.append("    \"memoryScope\": \"first frame start to last poll including warmup and gaps, current thread allocation and runtime collection time\",\n")
        sb.append("    \"firstAllocationGap\": ").append(strOrNull(memory.firstAllocationGap)).append(",\n")
        sb.append("    \"firstGcGap\": ").append(strOrNull(memory.firstGcGap)).append(",\n")
        sb.append("    \"memoryFrames\": ").append(memory.frames).append(",\n")
        sb.append("    \"memoryElapsedNanos\": ").append(memory.elapsedNanos).append(",\n")
        sb.append("    \"allocationFrames\": ").append(memory.allocationFrames).append(",\n")
        sb.append("    \"gcFrames\": ").append(memory.gcFrames).append(",\n")
        sb.append("    \"totalAllocatedBytes\": ").append(memory.totalAllocatedBytes).append(",\n")
        sb.append("    \"allocationRateMiBPerSec\": ").append(memory.allocationRateMiBPerSec).append(",\n")
        sb.append("    \"meanAllocatedBytesPerFrame\": ").append(memory.meanAllocatedBytesPerFrame).append(",\n")
        sb.append("    \"blockingGcCountDelta\": ").append(memory.blockingCount).append(",\n")
        sb.append("    \"blockingGcMsDelta\": ").append(memory.blockingMs).append(",\n")
        sb.append("    \"nonBlockingGcCountDelta\": ").append(memory.blockingCount?.let { memory.gcCountDelta?.minus(it) }).append(",\n")
        sb.append("    \"nonBlockingGcMsDelta\": ").append(memory.blockingMs?.let { memory.gcCollectionMsDelta?.minus(it) }).append(",\n")
        sb.append("    \"gcCountDelta\": ").append(memory.gcCountDelta).append(",\n")
        sb.append("    \"gcCollectionMsDelta\": ").append(memory.gcCollectionMsDelta).append("\n")
        sb.append("  },\n")
        sb.append("  \"profilerSelfOverheadMsPerFrame\": ").append(num(summary.profilerSelfOverheadMsPerFrame)).append(",\n")
        sb.append("  \"frameWorkMs\": ").append(pctObj(summary.frameWorkMs)).append(",\n")
        sb.append("  \"frameIntervalMs\": ").append(pctObj(summary.frameIntervalMs)).append(",\n")
        sb.append("  \"stagesMs\": {\n")
        val stageEntries = summary.stagesMs.entries.toList()
        for (i in stageEntries.indices) {
            val (k, v) = stageEntries[i]
            sb.append("    \"").append(esc(k)).append("\": ").append(pctObj(v))
            if (i + 1 < stageEntries.size) sb.append(',')
            sb.append('\n')
        }
        sb.append("  },\n")
        sb.append("  \"slowFramesTop10\": [")
        if (summary.slowFramesTop10.isEmpty()) {
            sb.append("]\n")
        } else {
            sb.append('\n')
            for (i in summary.slowFramesTop10.indices) {
                val sf = summary.slowFramesTop10[i]
                sb.append("    {\"frameIndex\": ").append(sf.frameIndex)
                    .append(", \"stepIndex\": ").append(sf.stepIndex)
                    .append(", \"frameWorkMs\": ").append(num(sf.frameWorkMs))
                    .append(", \"frameIntervalMs\": ").append(num(sf.frameIntervalMs))
                    .append(", \"executedSubsteps\": ").append(sf.executedSubsteps)
                    .append(", \"pendingSteps\": ").append(num(sf.pendingSteps))
                    .append(", \"liveUnits\": ").append(sf.liveUnits)
                    .append(", \"activeFlowFields\": ").append(sf.activeFlowFields)
                    .append(", \"cachedFlowFields\": ").append(sf.cachedFlowFields)
                    .append(", \"memoryInterval\": ")
                val interval = sf.memoryInterval
                if (interval == null) {
                    sb.append("null")
                } else {
                    sb.append("{\"firstFrame\": ").append(interval.firstFrame)
                        .append(", \"lastFrame\": ").append(interval.lastFrame)
                        .append(", \"allocatedBytes\": ").append(interval.allocatedBytes)
                        .append(", \"gcCountDelta\": ").append(interval.gcCountDelta)
                        .append(", \"gcCollectionMsDelta\": ").append(interval.gcCollectionMsDelta).append("}")
                }
                sb.append(", \"dominantStage\": ").append(strOrNull(sf.dominantStage))
                    .append(", \"stagesMs\": {")
                val sfStages = sf.stagesMs.entries.toList()
                for (j in sfStages.indices) {
                    val (sk, sv) = sfStages[j]
                    sb.append("\"").append(esc(sk)).append("\":").append(num(sv))
                    if (j + 1 < sfStages.size) sb.append(',')
                }
                sb.append("}}")
                if (i + 1 < summary.slowFramesTop10.size) sb.append(',')
                sb.append('\n')
            }
            sb.append("  ]\n")
        }
        sb.append("}\n")
        return sb.toString()
    }

    fun writeManagedSummary(root: Path): Path = ledger.publish(root) { path ->
        writeSummaryJson(path, buildSummary().copy(mapId = "local", visualIdentity = null, visualProfile = null))
    }

    fun writeSummaryJson(path: Path, summary: HotspotSummary = buildSummary()) {
        val parent = path.toAbsolutePath().normalize().parent
        if (parent != null) Files.createDirectories(parent)
        val tmp = path.resolveSibling("${path.fileName}.tmp-${System.nanoTime()}")
        try {
            writeUtf8Text(tmp, toSummaryJson(summary))
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun computeStagePercentiles(stageOrdinal: Int, count: Int): HotspotPercentilesMs {
        if (count <= 0) return HotspotPercentilesMs(0.0, 0.0, 0.0, 0.0, 0.0)
        var sumNanos = 0L
        for (i in 0 until count) {
            val v = stageRing[i * HotspotStage.COUNT + stageOrdinal]
            scratchSort[i] = v
            sumNanos += v
        }
        scratchSort.sort(0, count)
        return percentilesFromSorted(scratchSort, count, sumNanos)
    }

    private fun computePercentiles(source: LongArray, count: Int): HotspotPercentilesMs {
        if (count <= 0) return HotspotPercentilesMs(0.0, 0.0, 0.0, 0.0, 0.0)
        var sumNanos = 0L
        for (i in 0 until count) {
            val v = source[i]
            scratchSort[i] = v
            sumNanos += v
        }
        scratchSort.sort(0, count)
        return percentilesFromSorted(scratchSort, count, sumNanos)
    }

    private fun percentilesFromSorted(sorted: LongArray, count: Int, sumNanos: Long): HotspotPercentilesMs {
        fun rank(p: Double): Double {
            val idx = (ceil(p * count).toInt() - 1).coerceIn(0, count - 1)
            return round4(nanosToMs(sorted[idx]))
        }
        return HotspotPercentilesMs(
            mean = round4(nanosToMs(sumNanos) / count.toDouble()),
            p50 = rank(0.50),
            p95 = rank(0.95),
            p99 = rank(0.99),
            max = round4(nanosToMs(sorted[count - 1])),
        )
    }

    private fun nanosToMs(nanos: Long): Double = nanos.toDouble() / 1_000_000.0
    private fun round4(value: Double): Double = kotlin.math.round(value * 10000.0) / 10000.0

    companion object {
        const val DEFAULT_RING_CAPACITY: Int = 4096
        const val DEFAULT_WARMUP_FRAMES: Int = 5
        const val DEFAULT_SLOW_FRAME_THRESHOLD_MS: Double = 33.0
        const val MAX_SLOW_FRAMES: Int = 10
    }
}
