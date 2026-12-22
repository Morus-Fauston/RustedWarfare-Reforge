package com.rustedwarfare.reforge.client.diagnostics

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import kotlin.math.ceil

/** Owned by one match. All storage used by capture is reserved before the first frame. */
internal class PerformanceLedger(capacity: Int) {
    var thermalStatus: Int? = null
    private val calls = IntArray(capacity)
    private val textures = IntArray(capacity)
    private val shaders = IntArray(capacity)
    private var draws = 0
    private var binds = 0
    private var programs = 0
    private var next = 0
    private var frames = 0
    private val events = Array(64) { Event() }
    private var written = 0L
    private var belowSince = -1L
    private var previousRate = 0
    private var file: Path? = null

    fun recordDraws(draws: Int, binds: Int, programs: Int) {
        this.draws = draws
        this.binds = binds
        this.programs = programs
    }

    fun overlay(): String {
        val i = (next + calls.lastIndex) % calls.size
        return "renderCalls/tex/shader ${calls[i]}/${textures[i]}/${shaders[i]}"
    }

    fun trigger(active: Boolean, end: Long, work: Long, rate: Int, actual: Double?): Boolean {
        if (!active || rate != previousRate || actual == null || !actual.isFinite() || actual >= 0.9 * rate) {
            belowSince = -1L
        }
        previousRate = rate
        if (!active) return false
        if (actual != null && actual.isFinite() && actual < 0.9 * rate) {
            if (belowSince < 0) belowSince = end
            if (end - belowSince >= 500_000_000L) {
                belowSince = end
                return true
            }
        }
        return work > 50_000_000L
    }

    fun suspendWindow() { belowSince = -1L }

    fun finish(capture: Boolean, steady: Boolean, step: Long, work: Long, actual: Double?,
               units: Int, projectiles: Int, stages: LongArray, interval: MemoryInterval?) {
        if (capture) {
            val event = events[(written++ % events.size).toInt()]
            event.step = step
            event.work = work
            event.requested = previousRate
            event.actual = actual?.takeIf { it.isFinite() }
            event.units = units
            event.projectiles = projectiles
            event.calls = draws
            event.textures = binds
            event.shaders = programs
            event.thermal = thermalStatus
            event.memory = null
            stages.copyInto(event.stages)
        }
        if (interval != null) completeIntervals(interval)
        if (steady) {
            calls[next] = draws
            textures[next] = binds
            shaders[next] = programs
            next = (next + 1) % calls.size
            if (frames < calls.size) frames++
        }
        recordDraws(0, 0, 0)
    }

    // A low-frequency sample covers every event since the preceding endpoint, including the final partial window.
    fun completeIntervals(interval: MemoryInterval) {
        var index = written
        val oldest = maxOf(0L, written - events.size)
        while (index > oldest) {
            val event = events[(--index % events.size).toInt()]
            if (event.memory != null) break
            event.memory = interval
        }
    }

    private class Event {
        var step = 0L
        var work = 0L
        var requested = 0
        var actual: Double? = null
        var units = 0
        var projectiles = 0
        var calls = 0
        var textures = 0
        var shaders = 0
        var thermal: Int? = null
        var memory: MemoryInterval? = null
        val stages = LongArray(HotspotStage.COUNT)

        fun json(): String {
            val reason = if (work > 50_000_000L) "work" else "rate"
            val times = HotspotStage.ALL.joinToString(",") { """"${it.key}":${stages[it.ordinal] / 1e6}""" }
            return """{"reason":"$reason","step":$step,"workMs":${work / 1e6},"target":$requested,"actual":$actual,
                "liveUnits":$units,"projectiles":$projectiles,"renderCalls":$calls,"textureSwitches":$textures,
                "shaderSwitches":$shaders,"thermalStatus":$thermal,"gcFromFrame":${memory?.firstFrame},"gcToFrame":${memory?.lastFrame},
                "gcCountDelta":${memory?.gcCountDelta},"gcMsDelta":${memory?.gcCollectionMsDelta},"stagesMs":{$times}}"""
        }
    }

    fun medianDrawCalls(): Int = if (frames == 0) 0 else calls.copyOf(frames).apply { sort() }[(frames - 1) / 2]

    fun fields(): String {
        fun stats(source: IntArray): String {
            val sorted = source.copyOf(frames).apply { sort() }
            fun rank(q: Double) = if (frames == 0) 0 else sorted[ceil(q * frames).toInt() - 1]
            val mean = if (frames == 0) 0.0 else sorted.average()
            return """{"mean":$mean,"p50":${rank(.5)},"p95":${rank(.95)},"p99":${rank(.99)},"max":${rank(1.0)}}"""
        }
        val history = (maxOf(0L, written - events.size) until written).joinToString(",") {
            events[(it % events.size).toInt()].json()
        }
        return """"renderCalls":${stats(calls)},"textureSwitches":${stats(textures)},
            "shaderSwitches":${stats(shaders)},"slowdownEvents":[$history],"""
    }

    fun publish(root: Path, write: (Path) -> Unit): Path {
        Files.createDirectories(root)
        val target = file ?: root.resolve("${System.currentTimeMillis()}-${UUID.randomUUID()}-hotspot-summary.json")
        write(target)
        file = target
        val pattern = Regex("[0-9]{13}-[0-9a-f-]{36}-hotspot-summary[.]json")
        Files.newDirectoryStream(root).use { files ->
            files.filter { it != target && pattern.matches(it.fileName.toString()) && Files.isRegularFile(it, NOFOLLOW_LINKS) }
                .sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }
                .drop(9).forEach { Files.deleteIfExists(it) }
        }
        return target
    }
}
