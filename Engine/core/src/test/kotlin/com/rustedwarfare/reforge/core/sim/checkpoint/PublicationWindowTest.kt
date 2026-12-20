package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.AiCommandSink
import com.rustedwarfare.reforge.core.ai.TacticalBattle
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.PublicationWindow.Phase
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.test.*

class PublicationWindowTest {
    private val input = TacticalBattle.scenario(64, 64, listOf(8 to 8, 52 to 52), listOf(
        UnitSpawn("a", "p1", "c_tank", Position(510.0, 510.0), 90.0),
        UnitSpawn("b", "p2", "c_tank", Position(610.0, 510.0), 270.0),
    ))
    private val listener = SoundListener(Position(560.0, 510.0), 400f)

    private data class View(val seat: String, val time: Double, val events: List<Event>, val results: List<ActionResult>)
    private class Seat(override val id: String, val log: MutableList<View>) : CheckpointAiController {
        override fun saveState() = byteArrayOf()
        override fun restoreState(bytes: ByteArray) { assertTrue(bytes.isEmpty()) }
        override fun shouldRun(stepIndex: Long) = stepIndex != 4L
        override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
            log += View(id, observation.simulationTime, observation.events, observation.actionResults)
            if (observation.simulationTime == 0.0) {
                val mine = if (id == "p1") "a" else "b"
                val target = if (id == "p1") "b" else "a"
                assertIs<ActionResult.Accepted>(sink.submit(AttackAction("fire-$id", id, mine, target, sink.world)))
            }
        }
    }

    private fun open(name: String, log: MutableList<View>): SimulationContext {
        val ctx = TacticalBattle.open(input.copy(scenarioId = name))
        for (player in input.players) {
            ctx.registerAiController(ctx.world, player.playerId, Seat(player.playerId, log))
        }
        return ctx
    }

    private val names = listOf("audit_plain_case", "audit:deferred:case", "audit:initial:case")
    @TempDir lateinit var directory: Path

    private fun file(name: String, lazy: Boolean) = directory.resolve("window-${names.indexOf(name)}-$lazy.bin").toFile()

    internal fun writeWindows(output: Path) {
        directory = output
        for (name in names) for (lazy in listOf(false, true)) {
            trace(name, lazy, write = true)
        }
    }

    private fun restored(name: String, lazy: Boolean, log: MutableList<View>, threads: Int): SimulationContext =
        DataInputStream(file(name, lazy).inputStream().buffered()).use { source ->
            val config = KinematicsExperimentConfig(avoidanceThreads = threads)
            CheckpointReader(source).readWorld(input.map, input.unitDefinitions, config) { Seat(it, log) }.context.also {
                assertEquals(-1, source.read())
                assertEquals(threads, it.effectiveAvoidanceThreads)
                assertEquals(name, it.currentScenario!!.scenarioId)
                assertEquals(lazy, it.currentStepState.publication.deferred)
                if (lazy) {
                    val placeholder = assertNotNull(it.committedObservation)
                    assertTrue(placeholder.units.isEmpty())
                    assertTrue(placeholder.projectiles.isEmpty())
                    assertNull(placeholder.combat)
                    assertNull(placeholder.economy)
                    assertNull(placeholder.production)
                    assertNull(placeholder.upgrades)
                    assertNull(placeholder.construction)
                }
            }
        }

    @Test fun committedCommandsReachBothSeatsEvenWithDeferredInTheName() {
        fun baseline(name: String): List<View> {
            val log = mutableListOf<View>()
            val ctx = open(name, log)
            try {
                repeat(2) { ctx.advance(Step(it.toLong(), 1.0, "sim-tick")) }
                return log
            } finally { ctx.close() }
        }
        val expected = baseline("audit_plain_case")
        assertEquals(listOf("p1", "p2", "p1", "p2"), expected.map { it.seat })
        assertTrue(expected.take(2).all { it.results.isEmpty() })
        for (view in expected.drop(2)) assertEquals(listOf("fire-${view.seat}"), view.results.map { it.actionId })
        assertEquals(expected, baseline("audit:deferred:case"))
    }

    @Test fun stepZeroIsNotAnInitialFrameEvenWithInitialInTheName() {
        fun frames(name: String): List<Double> {
            val ctx = TacticalBattle.open(input.copy(scenarioId = name))
            val tracker = DiagnosticSceneProjector.LiveTracker(input.unitDefinitions)
            try {
                val initial = ctx.observe()
                val zero = ctx.advance(Step(0, 1.0, "sim-tick"))
                val viewer = ctx.observePlayer(ctx.world, "p1")
                return listOf(tracker.updateAndProject(initial).elapsedSeconds, tracker.updateAndProject(zero).elapsedSeconds,
                    tracker.updateAndProjectPlayer(viewer).elapsedSeconds)
            } finally { ctx.close() }
        }
        val expected = frames("audit_plain_case")
        assertEquals(listOf(0.0, 1.0 / 60, 1.0 / 60), expected)
        assertEquals(expected, frames("audit:initial:case"))
    }

    private data class Trace(
        val views: MutableList<View> = mutableListOf(),
        val domains: MutableList<Map<String, String>> = mutableListOf(),
        val sounds: MutableList<List<SoundTriggerObservation>> = mutableListOf(),
        val playback: MutableList<List<Pair<String, Float>>> = mutableListOf(),
        val events: MutableList<Event> = mutableListOf(),
        val snapshots: MutableList<List<Position>> = mutableListOf(),
    )

    private fun trace(name: String, lazy: Boolean, resumeThreads: Int? = null, write: Boolean = false): Trace {
        val trace = Trace()
        val hashes = CheckpointContinuityTest()
        var ctx = open(name, trace.views)
        try {
            ctx.enableStepDiagnostics(ctx.world)
            assertEquals(Phase.INITIAL, ctx.currentStepState.publication.phase)
            val retained = ctx.observe()
            assertFalse(ctx.currentStepState.canSafelyRecycle())
            for (index in 0L..8L) {
                val step = Step(index, 1.0, "sim-tick")
                if (index == 4L) {
                    val previous = ctx.currentStepState
                    val committed = ctx.committedObservation
                    assertFailsWith<IllegalStateException> { ctx.advanceWithInjectedFailureForTest(step) }
                    assertSame(previous, ctx.currentStepState)
                    assertSame(committed, ctx.committedObservation)
                }
                val materialize = !lazy || index == 5L || index == 8L
                val frame = ctx.advanceInternal(step, materialize) {}
                val phase = if (materialize) Phase.COMMITTED else Phase.DEFERRED_PLACEHOLDER
                assertEquals(phase, ctx.currentStepState.publication.phase)
                assertEquals(!materialize, ctx.currentStepState.canSafelyRecycle())
                trace.domains += hashes.domains(ctx, frame).also { assertEquals(10, it.size) }
                if (write && index == 2L) {
                    DataOutputStream(file(name, lazy).outputStream().buffered()).use { CheckpointWriter(it).writeWorld(ctx) }
                    return trace
                }
                if (resumeThreads != null && index == 2L) {
                    val next = restored(name, lazy, trace.views, resumeThreads)
                    ctx.close()
                    ctx = next
                    ctx.enableStepDiagnostics(ctx.world)
                }
                if (materialize || index == 6L) {
                    val current = ctx.observe()
                    assertSame(current, ctx.observe())
                    assertEquals(Phase.COMMITTED, ctx.currentStepState.publication.phase)
                    trace.events += current.events
                    trace.sounds += current.soundTriggers
                    // Presentation adds random pitch jitter. Compare exact pitch above, before authorization.
                    trace.playback += ctx.consumeSounds(ctx.world, "p1", listener).sounds.map { it.eventId to it.volume }
                    assertTrue(ctx.consumeSounds(ctx.world, "p1", listener).sounds.isEmpty())
                    trace.snapshots += current.units.map { it.position }
                }
            }
            assertEquals(0.0, retained.simulationTime)
            assertEquals(input.units.associate { it.unitId to it.position }, retained.units.associate { it.unitId to it.position })
            assertTrue(trace.events.isNotEmpty())
            assertTrue(trace.sounds.any { it.isNotEmpty() })
            assertTrue(trace.playback.any { it.isNotEmpty() })
            return trace
        } finally { ctx.close() }
    }

    @Test fun allTenDomainsSurvivePublicationRollbackAndCheckpointRestore() {
        CheckpointContinuityTest().also { it.directory = directory }.writeFromSeparateProcess("publication")
        for (lazy in listOf(false, true)) {
            val expected = trace("audit_plain_case", lazy)
            for (name in names) {
                for (resume in listOf(null, 1, 4, 8)) {
                    val actual = trace(name, lazy, resume)
                    val case = "$name lazy=$lazy resume=$resume"
                    for ((i, domains) in expected.domains.withIndex()) {
                        for ((domain, hash) in domains) assertEquals(hash, actual.domains[i][domain], "$case $i $domain")
                    }
                    assertEquals(expected.views, actual.views, case)
                    assertEquals(expected.events, actual.events, case)
                    assertEquals(expected.sounds, actual.sounds, case)
                    assertEquals(expected.playback, actual.playback, case)
                    assertEquals(expected.snapshots, actual.snapshots, case)
                }
            }
        }
    }
}
