package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.navigation.LocalAvoidancePolicy
import com.rustedwarfare.reforge.core.sim.DiagnosticGateLine
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.Observation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.drainStepDiagnostics
import com.rustedwarfare.reforge.core.sim.enableStepDiagnostics
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class RunTraceTest {
    private val workload = Pt1BaselineMatrixRunner.buildPublicMirrorWorkloads().first { it.workloadId == "Bench-A-Mirror" }
    private val seed = 2026003
    private val scenario = workload.scenarioFactory(seed)

    private fun run(
        path: Path?,
        rules: Boolean = scenario.nukesEnabled,
        selection: List<String> = listOf("one", "two"),
        layers: List<String> = listOf("base", "overlay"),
        goal: Double = 400.0,
        policy: LocalAvoidancePolicy? = null,
    ) = KinematicsExperimentRunner.runBatch(
        KinematicsExperimentSpec(
            "trace", "test", listOf(seed), 4,
            localAvoidancePolicy = policy,
            provenance = RunProvenance(selection, layers),
        ),
        { scenario.copy(nukesEnabled = rules) },
        { ctx ->
            val unit = scenario.units.first()
            ctx.submit(MoveAction("first", unit.ownerPlayerId, unit.unitId, Position(goal, 200.0), ctx.world))
            ctx.submit(MoveAction("again", "unknown", unit.unitId, Position(goal, 200.0), ctx.world))
        },
        traceDirectory = path,
    )

    @Test
    fun inputsBeforeOrderBeforeMotion() {
        val dir = Files.createTempDirectory("input-test")
        fun trace(name: String) = dir.resolve(name).resolve("match-0.jsonl.gz")
        val base = run(dir.resolve("a"))
        val other = run(dir.resolve("b"), rules = !scenario.nukesEnabled)
        assertNotEquals(base.manifest.scenarioSha256, other.manifest.scenarioSha256)
        assertEquals("nukesEnabled", RunTraceComparator.compare(trace("a"), trace("b")).first!!.field.substringAfterLast('.'))
        run(dir.resolve("c"), selection = listOf("two", "one"))
        val reordered = RunTraceComparator.compare(trace("a"), trace("c"))
        assertTrue(reordered.requestChanged)
        assertEquals(null, reordered.first)
        run(dir.resolve("d"), goal = 420.0)
        val issue = RunTraceComparator.compare(trace("a"), trace("d")).first!!
        assertEquals("submission", issue.stage)
        assertEquals(0L, issue.step)
        assertTrue(issue.field.endsWith("target.x"), issue.toString())
        assertNotEquals(issue.left, issue.right)
        run(dir.resolve("e"), layers = listOf("overlay", "base"))
        assertEquals("input", RunTraceComparator.compare(trace("a"), trace("e")).first!!.stage)
    }

    @Test
    fun incompleteOrDuplicatedFramesCannotCompareEqual() {
        val root = Files.createTempDirectory("integrity")
        run(root)
        val file = root.resolve("match-0.jsonl.gz")
        val rows = GZIPInputStream(Files.newInputStream(file)).bufferedReader().use { it.readLines() }
        assertEquals(6, rows.size)
        for (bad in listOf(rows.dropLast(1), rows.filterIndexed { i, _ -> i != 2 }, rows + rows.last(),
            rows.toMutableList().apply { set(2, rows[1]) }, rows.map { it.replace("unknown", "tampered") })) {
            val target = Files.createTempFile("invalid", ".gz")
            GZIPOutputStream(Files.newOutputStream(target)).bufferedWriter().use { out -> bad.forEach { out.appendLine(it) } }
            assertFails { RunTraceComparator.compare(file, target) }
        }
        val broken = Files.createTempFile("header", ".gz")
        Files.writeString(broken, "invalid header")
        assertFails { RunTraceComparator.compare(broken, file) }
        val bytes = Files.readAllBytes(file)
        Files.write(file, bytes.copyOf(bytes.size - 5))
        assertFails { RunTraceComparator.compare(file, file) }
    }

    @Test
    fun capacitySlotAndPublicationOrderAreNotMotion() {
        val ctx = (SimulationContext.initialize(scenario) as InitResult.Accepted).context
        try {
            val spec = KinematicsExperimentSpec("order", "default", listOf(seed), 1)
            val receipt = RunInputs(spec, scenario, ctx, "unknown", 0, seed, "none").receipt
            ctx.enableStepDiagnostics(ctx.world)
            val obs = ctx.advance(Step(0, 1.0, "sim-tick"))
            val sample = ctx.drainStepDiagnostics(ctx.world)
            assertTrue(sample.slots.size > 1)
            fun write(cap: Boolean = false, slots: Boolean = false, reorder: Boolean = false): Path {
                val path = Files.createTempDirectory("order")
                val row = sample.copy(
                    buckets = if (cap) sample.buckets.map { it.copy(capacity = it.capacity * 2) } else sample.buckets,
                    slots = if (slots) sample.slots.reversed() else sample.slots,
                )
                val state = if (!reorder) obs else Observation(
                    obs.sampleId, obs.worldId, obs.scenarioId, 0, obs.simulationTime,
                    obs.units.reversed(), obs.events, obs.actionResults, obs.projectiles,
                )
                RunTraceWriter(path, 0).use {
                    it.begin(receipt, HostFingerprint.capture())
                    it.record(row, state)
                    it.finish(1, ResearchStateHash.observationSha256(state))
                }
                return path.resolve("match-0.jsonl.gz")
            }
            val baseline = write()
            fun changes(other: Path) = RunTraceComparator.compare(baseline, other).firstByStage.map { it.stage }
            assertEquals(listOf("container"), changes(write(cap = true)))
            assertEquals(listOf("slots"), changes(write(slots = true)))
            assertEquals(listOf("units"), changes(write(reorder = true)))
        } finally {
            ctx.close()
        }
    }

    @Test
    fun staleWorldAndAbandonedSubmissionsAreIsolated() {
        val ctx = (SimulationContext.initialize(scenario) as InitResult.Accepted).context
        val old = ctx.world
        ctx.enableStepDiagnostics(old)
        workload.orderIssuer(ctx)
        ctx.close()
        try {
            assertTrue(ctx.reopen(scenario) is InitResult.Accepted)
            assertFails { ctx.enableStepDiagnostics(old) }
            ctx.enableStepDiagnostics(ctx.world)
            ctx.advance(Step(0, 1.0, "sim-tick"))
            assertFails { ctx.drainStepDiagnostics(old) }
            assertTrue(ctx.drainStepDiagnostics(ctx.world).submissions.isEmpty())
            assertFails { ctx.drainStepDiagnostics(ctx.world) }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun batchIncludesEverySeedAndRefusesConfigDrift() {
        val spec = KinematicsExperimentSpec("batch", "custom", listOf(seed, seed + 1), 1)
        val batch = KinematicsExperimentRunner.runBatch(spec, { scenario.copy(nukesEnabled = it == seed) }, {})
        val matches = batch.manifest.matchInputs
        assertEquals(2, matches.size)
        assertNotEquals(matches[0]["sceneSha256"], matches[1]["sceneSha256"])
        assertFails {
            KinematicsExperimentRunner.runBatch(spec, { scenario }, {
                it.configureKinematics(KinematicsExperimentConfig(avoidanceThreads = 8))
            })
        }
    }

    @Test
    fun rejectWorldOrVisionReplacementAfterIdentityCapture() {
        val input = scenario.copy(automaticVision = null)
        val spec = KinematicsExperimentSpec("world", "default", listOf(seed), 1)
        val mutations: List<(SimulationContext) -> Unit> = listOf(
            { ctx ->
                ctx.enableKnowledge(ctx.world, KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false))
            },
            { ctx ->
                ctx.close()
                check(ctx.reopen(input.copy(nukesEnabled = !input.nukesEnabled)) is InitResult.Accepted)
            },
        )
        for (change in mutations) {
            val failure = assertFails { KinematicsExperimentRunner.runBatch(spec, { input }, change) }
            assertTrue(failure.message.orEmpty().contains("changed after manifest capture"))
        }
    }

    @Test
    fun callbackCannotMutateBatchInputs() {
        val gates = mutableListOf(DiagnosticGateLine("original", true, 10.0, 20.0, 0.0, 100.0))
        val seeds = mutableListOf(seed)
        seeds.add(seed + 1)
        val layers = mutableListOf("first", "second")
        val spec = KinematicsExperimentSpec(
            "options", "default", seeds, 1, gates = gates, provenance = RunProvenance(layers, layers),
        )
        val batch = KinematicsExperimentRunner.runBatch(spec, { scenario }, {
            gates.clear()
            seeds.clear()
            layers.clear()
        })
        assertEquals(listOf(seed, seed + 1), batch.manifest.seeds)
        for ((index, run) in batch.runs.withIndex()) {
            assertEquals(setOf("original"), run.throughput.gateCrossings.keys)
            val inputs = batch.manifest.matchInputs[index]["effective"].asObject()
            assertEquals(listOf("first", "second"), inputs["resolvedLayers"].asArray().map { it.asString() })
        }
    }

    @Test
    fun samePolicyWithAndWithoutTracing() {
        var calls = 0
        for (policy in listOf(null, LocalAvoidancePolicy { calls++; null })) {
            val off = run(null, policy = policy)
            val prior = calls
            val dir = Files.createTempDirectory("switch")
            val on = run(dir, policy = policy)
            assertEquals(off.runs.single().finalStateSha256, on.runs.single().finalStateSha256)
            assertEquals(prior, calls - prior)
            if (policy != null) assertTrue(prior > 0)
            assertFails { run(dir, policy = policy) }
        }
    }
}
