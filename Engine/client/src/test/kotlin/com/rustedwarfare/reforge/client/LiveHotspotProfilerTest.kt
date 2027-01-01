package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.utils.JsonReader
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SimHotspotCollector
import com.rustedwarfare.reforge.core.sim.SimHotspotStage
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

class LiveHotspotProfilerTest {
    @Test fun repeatedLongFramesDoNotPollMobileCountersEveryFrame() {
        var polls = 0
        val mobile = object : RuntimeMemoryTelemetry {
            override val minPollNanos = 500_000_000L
            override fun currentThreadAllocatedBytes(): Long? = null
            override fun totalGcCountAndTimeMs() = (++polls).toLong() to 0L
        }
        val p = LiveHotspotProfiler(telemetry = mobile)
        p.resetMatch()
        repeat(100) { i ->
            val start = 1L + i * 60_000_000L
            p.beginMatchFrame(start)
            p.endMatchFrame(i.toLong(), 1, 0.0, 8, 1.0, 1, 0, 0, start + 55_000_000L)
        }
        val events = JsonReader().parse(p.toSummaryJson())["slowdownEvents"]
        assertEquals(64, events.size)
        assertTrue(polls in 10..14)
        assertTrue(events.all { it.getLong("gcFromFrame") <= it.getLong("step") &&
            it.getLong("gcToFrame") >= it.getLong("step") })
    }

    @Test
    fun projectileCountSurvivesFogPerspectiveChanges() {
        val scene = com.rustedwarfare.reforge.core.sim.ScenarioCatalog.crossSea
            .buildScenario((com.rustedwarfare.reforge.core.content.ContentLoader.loadBuiltInCorePack()
                as com.rustedwarfare.reforge.core.content.ContentResult.Success).value.units)
        val duel = scene.units.toMutableList()
        for ((owner, x) in listOf("p5" to 2100.0, "p6" to 2200.0)) {
            val idx = duel.indexOfFirst { it.ownerPlayerId == owner && it.typeId == "gunBoat" }
            duel[idx] = duel[idx].copy(position = Position(x, 1320.0))
        }
        val session = SandboxSession(scene.copy(units = duel), options = SandboxOptions(mode = SandboxMode.MEMORY))
        session.use {
            var ticks = 0
            while (it.observation.projectiles.isEmpty() && ticks++ < 120) it.tick()
            val total = it.projectileCountForProfiler
            assertTrue(total > 0)
            assertEquals(total, it.observation.projectiles.size)
            assertTrue(it.setSpectatorPerspective("p1"))
            assertTrue(it.observation.projectiles.size < total)
            assertEquals(total, it.projectileCountForProfiler)
        }
        assertEquals(0, session.projectileCountForProfiler)
    }

    @Test
    fun glCountersSeeBothDrawOverloadsAndIgnoreRepeatedBindings() {
        val api = com.badlogic.gdx.graphics.GL20::class.java
        var forwarded = 0
        val raw = java.lang.reflect.Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { _, _, _ ->
            forwarded++
            null
        } as com.badlogic.gdx.graphics.GL20
        val gl = FrameGlCounters(raw)
        repeat(2) {
            gl.glBindTexture(3553, 1)
            gl.glUseProgram(17)
            gl.glDrawArrays(4, 0, 3)
        }
        gl.glBindTexture(3553, 2)
        gl.glDrawElements(4, 3, 5123, 0)
        gl.glDrawElements(4, 3, 5123, java.nio.ShortBuffer.allocate(3))
        assertEquals(9, forwarded)
        assertEquals(4, gl.draws)
        assertEquals(2, gl.textures)
        assertEquals(1, gl.shaders)
    }

    @Test
    fun ledgerKeepsOnlyOwnLatestTenMatchesAndRecordsActiveSlowWindows(@org.junit.jupiter.api.io.TempDir root: Path) {
        val other = Files.write(root.resolve("keep.json"), byteArrayOf(42))
        val p = LiveHotspotProfiler(warmupFramesToSkip = 0, telemetry = Counters())
        val paths = (1..12).map { match ->
            p.resetMatch(mapId = "private/path/map-$match")
            repeat(70) { i ->
                val start = (i + 1) * 20_000_000L
                p.beginMatchFrame(start)
                p.recordDraws(90 + i, 10, 3)
                p.endMatchFrame(i.toLong(), 1, 0.0, 8, 1.0, 170, 2, 4,
                    start + if (i == 1 || i == 2) 51_000_000L else 2_000_000L,
                    projectiles = 32, active = i != 1)
            }
            val path = p.writeManagedSummary(root)
            assertEquals(path, p.writeManagedSummary(root))
            path
        }
        assertTrue(Files.exists(other))
        assertEquals(paths.takeLast(10), paths.filter { Files.exists(it) })
        val text = Files.readString(paths.last())
        assertFalse(text.contains("private/path"))
        val json = JsonReader().parse(text)
        val events = json["slowdownEvents"]
        assertTrue(events.size >= 2)
        assertEquals(2, events[0].getInt("step"))
        assertEquals(92, events[0].getInt("renderCalls"))
        assertEquals(32, events[0].getInt("projectiles"))
        assertEquals(14, events[0]["stagesMs"].size)
        assertTrue(events.any { it.getString("reason") == "rate" })
        assertEquals(159, json["renderCalls"].getInt("max"))
        assertTrue(p.formatOverlayLines().any { it.contains("159/10/3") })
    }

    @Test
    fun gcBreakdownUsesIntervalDeltas() {
        var n = 0L
        val reader = object : RuntimeMemoryTelemetry {
            override fun currentThreadAllocatedBytes(): Long? = null
            override fun totalGcCountAndTimeMs() = (10L + n * 4) to (100L + n * 12)
            override fun blockingGcCountAndTimeMs() = (2L + n) to (20L + n * 5)
        }
        val p = LiveHotspotProfiler(telemetry = reader)
        p.resetMatch()
        p.beginMatchFrame(1L)
        n++
        p.endMatchFrame(1, 1, 0.0, 1, 1.0, 1, 0, 0, 6_000_000L)
        val resources = JsonReader().parse(p.toSummaryJson())["resources"]
        assertEquals(1L, resources.getLong("blockingGcCountDelta"))
        assertEquals(5L, resources.getLong("blockingGcMsDelta"))
        assertEquals(3L, resources.getLong("nonBlockingGcCountDelta"))
        assertEquals(7L, resources.getLong("nonBlockingGcMsDelta"))
    }

    @Test
    fun invalidEndpointsCannotProduceZeroTelemetry() {
        val reader = object : RuntimeMemoryTelemetry {
            override fun currentThreadAllocatedBytes() = -1L
            override fun totalGcCountAndTimeMs() = -1L to -1L
        }
        val p = LiveHotspotProfiler(warmupFramesToSkip = 0, telemetry = reader)
        p.resetMatch()
        p.beginMatchFrame(1_000_000L)
        p.endMatchFrame(0, 1, 0.0, 1, 1.0, 1, 0, 0, 6_000_000L)
        val res = JsonReader().parse(p.toSummaryJson())["resources"]
        assertTrue(res["totalAllocatedBytes"].isNull)
        assertTrue(res["gcCountDelta"].isNull)
    }



    private class Counters : RuntimeMemoryTelemetry {
        var bytes = 0L
        var gc = 0L
        var ms = 0L
        var fail = false
        var clock = 0L
        val calls = mutableListOf<Long>()
        override fun currentThreadAllocatedBytes(): Long {
            calls.add(clock)
            check(!fail)
            return bytes
        }
        override fun totalGcCountAndTimeMs() = gc to ms
    }

    private fun record(p: LiveHotspotProfiler, c: Counters, i: Int, slow: Boolean = false) {
        val start = i * 50_000_000L
        c.clock = start
        p.beginMatchFrame(start)
        c.bytes += 3
        c.gc++
        c.ms += 2
        c.clock += if (slow) 40_000_000L else 5_000_000L
        p.endMatchFrame(i.toLong(), 1, 0.0, 1, 1.0, 1, 0, 0, c.clock)
    }

    @Test
    fun sparseIntervalsIncludeWarmupAndFlushExactlyOnce() {
        for (count in listOf(0, 1, 3, 63, 64, 65, 66)) {
            val c = Counters()
            val p = LiveHotspotProfiler(telemetry = c, telemetryClock = { c.clock })
            p.resetMatch()
            repeat(count) { record(p, c, it, slow = it == 7) }
            val summary = p.buildSummary()
            val m = summary.memory
            val endpoints = listOf(0, 7, 64, count - 1).filter { it in 0 until count }.distinct().sorted()
            assertEquals(if (count == 0) 0 else endpoints.size + 1, c.calls.size)
            assertEquals(count.toLong(), m.frames)
            assertEquals(if (count == 0) null else 3L * count, m.totalAllocatedBytes)
            assertEquals(if (count == 0) null else count.toLong(), m.gcCountDelta)
            assertEquals(if (count == 0) null else count * 2L, m.gcCollectionMsDelta)
            assertEquals((count - 5).coerceAtLeast(0), summary.steadyStateSampledFrames)
            assertEquals(c.clock, m.elapsedNanos)
            if (count > 0) {
                assertEquals(3.0, m.meanAllocatedBytesPerFrame)
                assertEquals(3.0 * count * 1e9 / c.clock / 1048576, m.allocationRateMiBPerSec!!, 1e-12)
            }
            if (count > 7) {
                val interval = summary.slowFramesTop10.single().memoryInterval!!
                assertEquals(1L, interval.firstFrame)
                assertEquals(7L, interval.lastFrame)
                assertEquals(21L, interval.allocatedBytes)
                assertEquals(7L, interval.gcCountDelta)
                assertEquals(14L, interval.gcCollectionMsDelta)
                val json = JsonReader().parse(p.toSummaryJson(summary))
                assertEquals(1L, json["slowFramesTop10"][0]["memoryInterval"].getLong("firstFrame"))
                assertFalse(json["slowFramesTop10"][0].has("allocatedBytes"))
            }
            val n = c.calls.size
            c.bytes += 1000
            assertEquals(m, p.buildSummary().memory)
            assertEquals(n, c.calls.size)
            println("frames=$count samples=${c.calls} totals=$m")
        }
    }

    @Test
    fun lostSamplesAndCounterRollbacksDoNotBridgeGaps() {
        val c = Counters()
        val p = LiveHotspotProfiler(warmupFramesToSkip = 0, telemetry = c, telemetryClock = { c.clock })
        p.resetMatch()
        repeat(8) { f ->
            c.fail = f == 1
            if (f == 2) c.bytes = 5000
            if (f == 4) c.bytes = -10
            if (f == 5) c.bytes = 80
            if (f == 6) c.bytes = 0
            record(p, c, f, true)
        }
        val s = p.buildSummary()
        val intervals = s.slowFramesTop10.map { it.memoryInterval!! }
        assertEquals(listOf(3L, null, null, 3L, null, null, null, 3L), intervals.map { it.allocatedBytes })
        assertEquals("missing endpoint", s.memory.firstAllocationGap)
        assertEquals(3L, s.memory.allocationFrames)
        assertNull(s.memory.totalAllocatedBytes)
        assertNull(s.memory.meanAllocatedBytesPerFrame)
        assertEquals(8L, s.memory.gcCountDelta)
        assertTrue(p.formatOverlayLines().last().contains("alloc n/a"))
        val resources = JsonReader().parse(p.toSummaryJson(s))["resources"]
        assertTrue(resources["totalAllocatedBytes"].isNull)
        assertEquals(3L, resources.getLong("allocationFrames"))
        assertEquals(8L, resources.getLong("gcCountDelta"))
        println("recovery=$intervals")
        p.resetMatch()
        c.gc = 100
        repeat(4) { f ->
            if (f == 1) c.gc = 0
            if (f == 3) c.ms = -10
            record(p, c, f, true)
        }
        val recovered = p.buildSummary()
        assertEquals(12L, recovered.memory.totalAllocatedBytes)
        assertNull(recovered.memory.gcCountDelta)
        assertEquals("counter rollback", recovered.memory.firstGcGap)
        assertEquals(listOf(1L, null, 1L, null), recovered.slowFramesTop10.map { it.memoryInterval!!.gcCountDelta })
        assertTrue(p.formatOverlayLines().last().contains("gc n/a"))
    }

    @Test
    fun closingOnAnotherThreadCannotJoinAllocationCounters() {
        val c = Counters()
        val p = LiveHotspotProfiler(warmupFramesToSkip = 0, telemetry = c)
        p.resetMatch()
        repeat(2) { record(p, c, it) }
        val worker = Thread { p.buildSummary() }
        worker.start()
        worker.join()
        val summary = p.buildSummary()
        assertEquals("thread changed", summary.memory.firstAllocationGap)
        assertNull(summary.memory.totalAllocatedBytes)
        assertEquals(2L, summary.memory.gcCountDelta)
    }

    class Denied {
        fun isThreadAllocatedMemorySupported() = true
        fun isThreadAllocatedMemoryEnabled() = false
        fun setThreadAllocatedMemoryEnabled(enabled: Boolean) { if (enabled) error("denied") }
        fun getThreadAllocatedBytes(id: Long) = id
        fun getCollectionCount() = 0L
        fun getCollectionTime() = 0L
        companion object {
            @JvmStatic fun getThreadMXBean() = Denied()
            @JvmStatic fun getGarbageCollectorMXBeans() = listOf(Denied())
        }
    }

    @Test
    fun missingOrDeniedSupportDoesNotHideIndependentGcOrInventZero() {
        for (denied in listOf(false, true)) {
            val reader = JvmMemoryTelemetry { if (denied) Denied::class.java else throw ClassNotFoundException(it) }
            val p = LiveHotspotProfiler(warmupFramesToSkip = 0, telemetry = reader)
            p.resetMatch()
            record(p, Counters(), 0)
            val s = p.buildSummary()
            assertNull(s.memory.totalAllocatedBytes)
            assertEquals("unavailable", s.memory.firstAllocationGap)
            assertEquals(if (denied) 0L else null, s.memory.gcCountDelta)
            assertTrue(p.formatOverlayLines().last().contains("alloc n/a"))
            assertEquals(1, s.steadyStateSampledFrames)
        }
        val reader = object : RuntimeMemoryTelemetry {
            override fun currentThreadAllocatedBytes() = 0L
            override fun totalGcCountAndTimeMs(): Pair<Long, Long> = error("gc missing")
        }
        val p = LiveHotspotProfiler(warmupFramesToSkip = 0, telemetry = reader)
        p.resetMatch()
        record(p, Counters(), 0)
        val s = p.buildSummary()
        assertEquals(0L, s.memory.totalAllocatedBytes)
        assertNull(s.memory.gcCountDelta)
        assertTrue(p.formatOverlayLines().last().contains("gc n/a"))
    }


    private val fixturesDir: Path = System.getProperty("public.fixtures.dir")?.let(Path::of)
        ?: Path.of("..", "..", "SimulationTest", "public", "inputs").toAbsolutePath().normalize()

    @Test
    fun ringBufferPercentilesSlowFrameTop10AndJsonSchemaAreCompleteAndBounded() {
        var fakeAlloc = 1_000_000L
        var fakeGcCount = 2L
        var fakeGcTimeMs = 10L
        val fakeTelemetry = object : RuntimeMemoryTelemetry {
            override fun currentThreadAllocatedBytes(): Long = fakeAlloc
            override fun totalGcCountAndTimeMs(): Pair<Long, Long> = fakeGcCount to fakeGcTimeMs
        }

        val profiler = LiveHotspotProfiler(
            ringCapacity = 32,
            warmupFramesToSkip = 2,
            slowFrameThresholdMs = 33.0,
            telemetry = fakeTelemetry,
        )
        profiler.resetMatch(
            mapId = "[z;p10]Many Islands Large (10p)",
            widthTiles = 350,
            heightTiles = 350,
            visualSource = "original",
            visualProfile = "rw.pc.steam.9902063.images.v8.mapped",
            visualIdentity = "sha256:verified-pack",
        )

        val simCollector = SimHotspotCollector()
        var nowNs = 1_000_000_000L

        // Record 42 frames (2 warmup + 40 steady-state -> wraps ringCapacity=32; 12 slow frames > 33ms -> Top-10 retained)
        for (f in 0 until 42) {
            val isSlow = f >= 30 // 12 slow frames at the end (34ms .. 45ms)
            val workMs = if (isSlow) (34 + (f - 30)).toDouble() else 4.0 + (f % 5)
            val workNs = (workMs * 1_000_000.0).toLong()

            profiler.beginMatchFrame(nowNs)
            fakeAlloc += 128_000L
            if (isSlow && f % 3 == 0) {
                fakeGcCount += 1L
                fakeGcTimeMs += 4L
            }

            simCollector.addNanos(SimHotspotStage.NAV_FLOW, workNs / 6)
            simCollector.addNanos(SimHotspotStage.NAV_PLAN, workNs / 12)
            simCollector.addNanos(SimHotspotStage.NAV_AVOID, workNs / 6)
            simCollector.addNanos(SimHotspotStage.SIM_CONTACT, workNs / 12)
            simCollector.addNanos(SimHotspotStage.SIM_VISION, workNs / 12)
            simCollector.addNanos(SimHotspotStage.SIM_AI, workNs / 24)
            simCollector.addNanos(SimHotspotStage.SIM_RULES, workNs / 24)
            simCollector.addNanos(SimHotspotStage.SIM_COMBAT, workNs / 12)
            simCollector.addNanos(SimHotspotStage.SIM_FORK_COMMIT, workNs / 12)
            simCollector.recordStepCompleted()
            profiler.absorbSimCollector(simCollector)

            profiler.addClientStageNanos(HotspotStage.CLIENT_OBSERVE, if (isSlow) workNs / 3 else workNs / 10)
            profiler.addClientStageNanos(HotspotStage.RENDER_TERRAIN, workNs / 10)
            profiler.addClientStageNanos(HotspotStage.RENDER_ENTITIES, workNs / 12)
            profiler.addClientStageNanos(HotspotStage.RENDER_MINIMAP, workNs / 20)
            profiler.addClientStageNanos(HotspotStage.RENDER_HUD, workNs / 20)

            profiler.endMatchFrame(
                stepIndex = (f * 4).toLong(),
                executedSubsteps = 4,
                pendingSteps = if (isSlow) 2.0 else 0.0,
                requestedRate = 4,
                actualMultiplier = 3.95,
                liveUnits = 150 + f,
                activeFlowFields = 3,
                cachedFlowFields = 6,
                endNanos = nowNs + workNs,
            )
            nowNs += maxOf(workNs, 16_666_667L)
        }

        val summary = profiler.buildSummary()
        assertEquals(42L, summary.totalMatchFrames)
        assertEquals(2, summary.warmupFramesSkipped)
        assertEquals(32, summary.steadyStateSampledFrames, "Ring buffer must cap steady-state window at ringCapacity")
        assertEquals(12L, summary.slowFrameCount)
        assertEquals(10, summary.slowFramesTop10.size, "Top-10 must keep at most 10 slowest frames")
        assertEquals(45.0, summary.slowFramesTop10.first().frameWorkMs, 0.01, "Slowest frame must rank #1")
        assertEquals(36.0, summary.slowFramesTop10.last().frameWorkMs, 0.01, "10th slowest of 34..45ms must be 36ms")
        assertEquals("client.observe", summary.slowFramesTop10.first().dominantStage)
        assertTrue(summary.profilerSelfOverheadMsPerFrame < 0.2, "Slow-frame snapshot test overhead must remain small: ${summary.profilerSelfOverheadMsPerFrame}")

        val steadyProfiler = LiveHotspotProfiler(ringCapacity = 512, warmupFramesToSkip = 16, telemetry = fakeTelemetry)
        steadyProfiler.resetMatch("steady", 350, 350)
        for (f in 0 until 512) {
            val t0 = 2_000_000_000L + f * 16_666_667L
            steadyProfiler.beginMatchFrame(t0)
            steadyProfiler.addClientStageNanos(HotspotStage.RENDER_TERRAIN, 4_000_000L)
            steadyProfiler.endMatchFrame((f * 4).toLong(), 4, 0.0, 4, 4.0, 200, 4, 8, t0 + 8_000_000L)
        }
        val steadySummary = steadyProfiler.buildSummary()
        assertTrue(steadySummary.profilerSelfOverheadMsPerFrame < 0.02, "Steady-state self overhead must be < 0.02 ms/frame, got ${steadySummary.profilerSelfOverheadMsPerFrame}")
        assertEquals(14, summary.stagesMs.size)
        assertEquals(SimHotspotStage.entries.map { it.key }, HotspotStage.ALL.filter { it.isSimulation }.map { it.key })
        for (stage in HotspotStage.ALL) {
            val st = summary.stagesMs[stage.key]
            assertNotNull(st, "Missing stage ${stage.key}")
            assertTrue(st!!.max > 0.0, "Stage ${stage.key} must record positive timings")
            assertTrue(st.p50 <= st.p95 && st.p95 <= st.p99 && st.p99 <= st.max)
        }

        val overlayLines = profiler.formatOverlayLines()
        assertEquals(5, overlayLines.size)
        assertTrue(overlayLines[1].contains("AI ") && overlayLines[1].contains("rules "))
        assertTrue(overlayLines[0].startsWith("hotspots [F3+H]"))

        val tempDir = Files.createTempDirectory("hotspot-summary-test-")
        try {
            val jsonFile = tempDir.resolve("hotspot-summary.json")
            profiler.writeSummaryJson(jsonFile, summary)
            assertTrue(Files.isRegularFile(jsonFile))
            val raw = Files.readString(jsonFile)
            assertTrue(raw.length in 500..32_768, "Summary JSON must stay compact (<32KB), got ${raw.length} bytes")
            val parsed = JsonReader().parse(raw)
            assertEquals(1, parsed.getInt("schemaVersion"))
            assertEquals("[z;p10]Many Islands Large (10p)", parsed.getString("mapId"))
            assertEquals(350, parsed.get("mapTiles").getInt("width"))
            assertEquals("rw.pc.steam.9902063.images.v8.mapped", parsed.get("visualAssets").getString("profile"))
            assertEquals(10, parsed.get("slowFramesTop10").size)
            assertEquals(14, parsed.get("stagesMs").size)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun enablingHotspotProfilerAndF3SublayerPreservesBitIdenticalSimulationDeterminism() {
        val base = ControlledScenario.load(fixturesDir.resolve("platform-basics/maintenance"))
        val stateHotspots = HudDebugLayerState(enabled = true, showHotspots = true)
        assertTrue(HudDebugProjection.buildLayersLine(stateHotspots).endsWith("· [H] hotspots ON"))
        assertFalse(HudDebugLayerState().toggleHotspots().showHotspots, "toggleHotspots must be ignored when F3 is closed")

        val withoutProfiler = SandboxSession(base).use { s ->
            // Detach simulation hotspot collector completely on reference run
            val units = s.observation.units.filter { it.ownerPlayerId == "p1" && it.typeId == "builder" }
            val b = units.first()
            s.select(b.position)
            s.move(Position(b.position.x + 140.0, b.position.y + 60.0))
            repeat(60) { s.tick(publishRenderFrame = (it % 4 == 3)) }
            s.observation.units.map { Triple(it.unitId, it.position.x.toBits() to it.position.y.toBits(), it.heading.toBits()) }
        }

        val profiler = LiveHotspotProfiler(warmupFramesToSkip = 0)
        profiler.resetMatch("maint", 30, 20)
        val withProfiler = SandboxSession(base).use { s ->
            val units = s.observation.units.filter { it.ownerPlayerId == "p1" && it.typeId == "builder" }
            val b = units.first()
            s.select(b.position)
            s.move(Position(b.position.x + 140.0, b.position.y + 60.0))
            val proj = MapProjection(600.0, 400.0)
            repeat(15) { frameIdx ->
                profiler.beginMatchFrame()
                repeat(4) { sub ->
                    s.tick(publishRenderFrame = (sub == 3))
                }
                profiler.absorbSimCollector(s.simHotspotCollector)
                profiler.addClientStageNanos(HotspotStage.CLIENT_OBSERVE, s.drainPublishFrameNanos())
                profiler.measureClientStage(HotspotStage.RENDER_HUD) {
                    val metrics = HudDebugFrameMetrics(
                        60, 4.0f, 8.0f, 4, 4.0, 0, "maint", null,
                        hotspotLines = profiler.formatOverlayLines(),
                    )
                    val snap = HudDebugProjection.project(s, proj, stateHotspots, metrics, 1280f)
                    assertTrue(snap.hotspotLines.isNotEmpty())
                }
                profiler.endMatchFrame(
                    stepIndex = s.observation.stepIndex,
                    executedSubsteps = 4,
                    pendingSteps = 0.0,
                    requestedRate = 4,
                    actualMultiplier = 4.0,
                    liveUnits = s.liveUnitCountForProfiler,
                    activeFlowFields = s.activeFlowFieldCountForProfiler,
                    cachedFlowFields = s.cachedFlowFieldCountForProfiler,
                )
            }
            s.observation.units.map { Triple(it.unitId, it.position.x.toBits() to it.position.y.toBits(), it.heading.toBits()) }
        }

        assertEquals(withoutProfiler, withProfiler, "LiveHotspotProfiler must never alter authoritative simulation bits")
        val summary = profiler.buildSummary()
        assertEquals(15L, summary.totalMatchFrames)
        assertEquals(60L, summary.totalExecutedSubsteps)
        assertTrue(summary.stagesMs.getValue("sim.forkCommit").max > 0.0)
    }

    @Test
    fun sandboxInputTracksSyntheticAltModifierCleanly() {
        val input = SandboxInput(
            session = { null },
            projection = { null },
            uiPoint = { _, _ -> null },
            active = { true },
            editing = { false },
            pressed = { false },
        )
        assertFalse(input.alt())
        input.keyDown(Input.Keys.ALT_LEFT)
        assertTrue(input.alt())
        input.keyUp(Input.Keys.ALT_LEFT)
        assertFalse(input.alt())

        input.keyDown(Input.Keys.ALT_RIGHT)
        assertTrue(input.alt())
        input.cancel()
        assertFalse(input.alt(), "cancel() must clear synthetic held Alt modifier")
    }
}
