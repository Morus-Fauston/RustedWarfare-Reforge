package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.*
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import jdk.jfr.Recording
import kotlin.test.*

/** Same entry point on both revisions. Only published frames are consumed, outside advance. */
class PoolAllocationTest {
    private val defs by lazy { (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units }
    private val coast by lazy {
        ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(defs)).copy(unitDefinitions = defs)
    }
    private val fleet by lazy { MassNavBeachLandingBenchmark.buildBenchAScenario(defs) }

    @Test fun fixedInputsAdvanceWithACompleteForkClock() {
        runWindow(true, 8, 8, 0, null)
        runWindow(false, 8, 8, 0, null)
    }

    private fun runWindow(sea: Boolean, warm: Int, count: Int, round: Int, output: Path?) {
        val scene = if (sea) coast else fleet
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            if (sea) {
                for (p in scene.players) ctx.registerAiController(ctx.world, p.playerId, BasicSkirmishAiController(BasicAiDifficulty.NORMAL))
            } else {
                MassNavBeachLandingBenchmark.issueBenchAOrders(ctx)
            }
            val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
            if (output != null) checkNotNull(bean).isThreadAllocatedMemoryEnabled = true
            val collector = SimHotspotCollector()
            ctx.hotspotCollector = collector
            fun tick(index: Int): Observation {
                if (!sea) MassNavBeachLandingBenchmark.onBenchAStep(ctx, index.toLong())
                return ctx.advanceInternal(Step(index.toLong(), 1.0, "sim-tick"), index % 8 == 7) {}
            }
            for (i in 0 until warm) {
                val frame = tick(i)
                if (i % 8 == 7) frame.ensureMaterialized()
            }
            val label = if (sea) "sea" else "fleet"
            val recording = if (round == 6 && output != null) Recording().apply {
                enable("jdk.ObjectAllocationInNewTLAB").withStackTrace()
                enable("jdk.ObjectAllocationOutsideTLAB").withStackTrace()
                start()
            } else null
            collector.reset()
            var peak = 0
            var bytes = 0L
            var ticks = 0L
            val start = System.nanoTime()
            for (i in warm until warm + count) {
                val before = bean?.currentThreadAllocatedBytes ?: 0L
                val mark = System.nanoTime()
                val frame = tick(i)
                ticks += System.nanoTime() - mark
                bytes += (bean?.currentThreadAllocatedBytes ?: 0L) - before
                if (i % 8 == 7) frame.ensureMaterialized()
                peak = maxOf(peak, ctx.projectileCountForProfiler)
            }
            val wall = System.nanoTime() - start
            recording?.use {
                it.stop()
                it.dump(checkNotNull(output).resolve("$label.jfr"))
            }
            val times = LongArray(SimHotspotStage.entries.size)
            val completed = collector.completedNanos
            assertEquals(count, collector.drainTo(times))
            assertEquals(completed, times.sum())
            if (sea) assertTrue(times[SimHotspotStage.SIM_AI.ordinal] > 0)
            val fork = times[SimHotspotStage.SIM_FORK_COMMIT.ordinal]
            assertTrue(fork > 0)
            assertEquals(SimHotspotStage.entries.size, SimHotspotStage.COUNT)
            assertTrue(times[SimHotspotStage.SIM_RULES.ordinal] > 0)
            assertTrue(times.sum() in 1..ticks)
            val units = ctx.liveUnitCountForProfiler
            assertTrue(units >= if (!sea) 500 else if (warm >= 4200) 100 else 1)
            if (output != null) {
                check(bytes > 0)
                Files.writeString(output.resolve("measure.csv"), "$label,$round,$count,$wall,$ticks,$bytes,$fork,$peak,$units\n",
                    java.nio.file.StandardOpenOption.APPEND)
            }
        } finally {
            ctx.close()
        }
    }

    companion object {
        @JvmStatic fun main(args: Array<String>) {
            val output = Files.createDirectory(Path.of(args.single()))
            Files.writeString(output.resolve("measure.csv"), "scene,round,steps,wall,tick,bytes,fork,peak,units\n")
            val meter = PoolAllocationTest()
            for (round in -1..6) {
                meter.runWindow(true, 4200, 600, round, output)
                meter.runWindow(false, 200, 200, round, output)
            }
        }
    }
}
