package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.sim.replay.*
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import jdk.jfr.Recording
import kotlin.test.*

class SimulationWindowTest {
    private val units by lazy { (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units }
    private val sea by lazy {
        ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(units)).copy(unitDefinitions = units)
    }

    private fun host() = OfflineSandboxHost(sea).also { h ->
        for (seat in sea.players) {
            h.context.registerAiController(h.context.world, seat.playerId, BasicSkirmishAiController(BasicAiDifficulty.NORMAL))
        }
    }

    @Test fun independentSearchRebuildsTheSameVisibleCells() {
        val oracle = CheckpointContinuityTest()
        val parent = host()
        parent.use {
            repeat(64) { i -> parent.advance(Step(i.toLong(), 1.0, "sim-tick")) }
            fun trace(): List<Map<String, String>> {
                val ctx = parent.context.forkForForwardSearch("p1", 202708)
                try {
                    ctx.enableStepDiagnostics(ctx.world)
                    return List(48) { i -> oracle.sample(ctx, 64L + i) }
                } finally {
                    ctx.close()
                }
            }
            val a = trace()
            assertEquals(a, trace())
            writeTrace("search", a)
        }
    }

    private fun compareRecordedWindow(source: Path, output: Path) {
        val mapPath = Path.of(requireNotNull(System.getenv("RWRE_SIM_MAP")))
        val roots = listOf(Path.of(requireNotNull(System.getenv("RWRE_SIM_TILESETS"))))
        val map = assertIs<ContentResult.Success<MapDefinition>>(ContentLoader.loadMap(mapPath, roots)).value
        val bytes = Files.readAllBytes(source)
        val tape = ReplayTape.decode(bytes)
        assertContentEquals(bytes, tape.encode())
        val oracle = CheckpointContinuityTest()
        Files.createDirectories(output)
        ReplayDriver(tape, map, units, -1L).use { driver ->
            val ctx = driver.host.context
            ctx.enableStepDiagnostics(ctx.world)
            Files.newBufferedWriter(output.resolve("trajectory.tsv")).use { writer ->
                while (!driver.ended) {
                    val frame = driver.advance()
                    val domains = oracle.domains(ctx, frame)
                    writer.write(frame.stepIndex.toString() + "\t" + domains.values.joinToString("\t"))
                    writer.newLine()
                }
            }
        }
        val slot = source.parent.parent.resolve("slot-1.sav")
        val repo = MatchSaveRepository(output)
        Files.copy(slot, output.resolve("slot-1.sav"))
        val rules = SaveRequirements("test", "a".repeat(64)) { it == "pack" }
        val restored = assertNotNull(repo.load("slot-1", rules) { readWorld(map, units) }.value)
        val ctx = restored.context
        try {
            val step = restored.nextStep - 1
            val header = SaveSlotHeader("slot-1", SaveMatchMode.FREE_SANDBOX, "pack", "Match",
                step, step / 60.0, "6P", 1, "test", "a".repeat(64), emptyList())
            repo.save(header) { writeWorld(ctx) }
            assertEquals(-1L, Files.mismatch(slot, output.resolve("slot-1.sav")))
        } finally { ctx.close() }
    }

    @Test fun compareCommittedWindows() {
        System.getenv("RWRE_SIM_TAPE")?.let {
            compareRecordedWindow(Path.of(it), Path.of(requireNotNull(System.getenv("RWRE_SIM_TRACE"))))
        }
        val dir = System.getenv("RWRE_SIM_WINDOW")?.let { Files.createDirectories(Path.of(it)) }
        val cut = if (dir == null) 15 else 4199
        val count = if (dir == null) 8 else 600
        val identity = ReplayIdentity("benchmark", "0".repeat(64), "coasts")
        val oracle = CheckpointContinuityTest()
        val rows = ArrayList<Map<String, String>>()
        val tape = host().use { h ->
            val recorder = ReplayRecorder(h, identity, cut + 1)
            for (s in 0..cut) h.advance(Step(s.toLong(), 1.0, "sim-tick"), s % 8 == 7)
            recorder.committed()
            h.context.enableStepDiagnostics(h.context.world)
            repeat(count) { i -> rows.add(oracle.domains(h.context, h.advance(Step(cut + 1L + i, 1.0, "sim-tick")))) }
            ReplayTape.decode(recorder.snapshot().encode(), identity)
        }
        writeTrace("replay", rows)
        ReplayDriver(tape, sea.map, units, cut.toLong()).use { driver ->
            val ctx = driver.host.context
            ctx.enableStepDiagnostics(ctx.world)
            rows.forEachIndexed { i, expected -> assertEquals(expected, oracle.domains(ctx, driver.advance()), "step ${cut + 1 + i}") }
        }
        if (dir != null) {
            Files.write(dir.resolve("domains.txt"), rows.map { it.toString() })
            benchmark(tape, cut, count, dir)
        }
    }

    private fun benchmark(tape: ReplayTape, cut: Int, count: Int, dir: Path) {
        val reference = EngP021004CombatHotPathBenchmarkAndDeterminismTest()
        val melee = reference.buildTenFactionMeleeScenario(units)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        fun consume(ctx: SimulationContext, frame: Observation) {
            reference.digestObservation(digest, frame)
            val first = ctx.observePlayer(ctx.world, "p0")
            repeat(8) { assertSame(first, ctx.observePlayer(ctx.world, "p0")) }
        }
        val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        bean.isThreadAllocatedMemoryEnabled = true
        val lines = ArrayList<String>()
        val compiler = ManagementFactory.getCompilationMXBean()
        val gc = ManagementFactory.getGarbageCollectorMXBeans()
        val cpu = ManagementFactory.getThreadMXBean()
        if (cpu.isCurrentThreadCpuTimeSupported) cpu.isThreadCpuTimeEnabled = true
        fun sample(label: String, run: Int, ctx: SimulationContext, start: Long, steps: Int, publish: Int) {
            val read = label.endsWith("-read")
            val collector = SimHotspotCollector()
            ctx.hotspotCollector = collector
            var peak = 0
            val compiled = compiler.totalCompilationTime
            val collections = gc.sumOf { it.collectionTime }
            val cpuStart = cpu.currentThreadCpuTime
            val bytes = bean.currentThreadAllocatedBytes
            val nanos = System.nanoTime()
            repeat(steps) { i ->
                val visible = (i + 1) % publish == 0
                val frame = ctx.advanceInternal(Step(start + i, 1.0, "sim-tick"), visible) {}
                if (read && visible) {
                    if (publish == 1) consume(ctx, frame) else frame.ensureMaterialized()
                }
                peak = maxOf(peak, ctx.projectileCountForProfiler)
            }
            val elapsed = System.nanoTime() - nanos
            val allocated = bean.currentThreadAllocatedBytes - bytes
            val cpuNs = cpu.currentThreadCpuTime - cpuStart
            val compileMs = compiler.totalCompilationTime - compiled
            val gcMs = gc.sumOf { it.collectionTime } - collections
            val times = collector.snapshotNanos()
            val combat = times[SimHotspotStage.SIM_COMBAT.ordinal]
            val fork = times[SimHotspotStage.SIM_FORK_COMMIT.ordinal]
            val rules = times[SimHotspotStage.SIM_RULES.ordinal]
            check(combat > 0 && fork > 0 && rules > 0 && allocated > 0)
            assertEquals(collector.completedNanos, times.sum())
            lines.add("$label,$run,$steps,$elapsed,$allocated,$combat,$fork,$peak,${ctx.liveUnitCountForProfiler},$cpuNs,$compileMs,$gcMs")
        }
        fun runBoth(run: Int) {
            ReplayDriver(tape, sea.map, units, cut.toLong()).use {
                sample("sea", run, it.host.context, cut + 1L, count, 8)
            }
            fun battle(read: Boolean) {
                val ctx = SimulationContext()
                try {
                    check(ctx.initialize(melee) is InitResult.Accepted)
                    repeat(20) {
                        val frame = ctx.advance(Step(it + 1L, 1.0, "sim-tick"))
                        if (read) consume(ctx, frame)
                    }
                    sample(if (read) "melee-read" else "melee", run, ctx, 21, 120, 1)
                    if (read) {
                        assertEquals("0fb5cdfa0071d2edae2002aa8794cbc92b6c9f825ddedcd432e5b7ce1251ec79",
                            digest.digest().joinToString("") { "%02x".format(it) })
                        assertEquals(140L * 8, ctx.projectorCacheHitsForTest("p0"))
                    }
                } finally {
                    ctx.close()
                }
            }
            battle(false)
            ReplayDriver(tape, sea.map, units, cut.toLong()).use {
                sample("sea-read", run, it.host.context, cut + 1L, count, 8)
            }
            battle(true)
        }
        // Keep compilation and collection costs visible. Retain every warm and measured row.
        for (run in -9..15) runBoth(run)
        Files.write(dir.resolve("windows.csv"), listOf("scene,run,steps,ns,bytes,combat,fork,peak,live,cpuNs,compileMs,gcMs") + lines)
        Recording().use { rec ->
            for (event in listOf("ObjectAllocationInNewTLAB", "ObjectAllocationOutsideTLAB")) {
                rec.enable("jdk.$event").withStackTrace()
            }
            rec.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(3)).withStackTrace()
            rec.start()
            runBoth(16)
            rec.stop()
            rec.dump(dir.resolve("windows.jfr"))
        }
    }
}

internal fun writeTrace(name: String, rows: List<Map<String, String>>) {
    val path = System.getenv("RWRE_SIM_TRACE")?.let { Path.of(it) } ?: return
    Files.createDirectories(path)
    Files.write(path.resolve("$name.txt"), rows.map { it.toString() })
}

internal fun checkpointDigest(ctx: SimulationContext): String {
    val hash = java.security.MessageDigest.getInstance("SHA-256")
    val sink = java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), hash)
    java.io.DataOutputStream(sink.buffered()).use { CheckpointWriter(it).writeWorld(ctx) }
    return java.util.Base64.getEncoder().encodeToString(hash.digest())
}
