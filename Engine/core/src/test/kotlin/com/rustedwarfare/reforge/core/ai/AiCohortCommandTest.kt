package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.*

class AiCohortCommandTest {
    private val ids = listOf("fast", "slow", "rear")
    private val point = Position(1230.0, 550.0)
    private val line = FormationSpec(Position(1500.0, 500.0), Position(1500.0, 600.0))

    private fun open(): SimulationContext {
        val army = listOf(
            UnitSpawn("fast", "p1", "c_tank", Position(510.0, 510.0), 0.0),
            UnitSpawn("slow", "p1", "heavyTank", Position(510.0, 570.0), 0.0),
            UnitSpawn("rear", "p1", "c_tank", Position(110.0, 490.0), 0.0),
        )
        val wall = (0..34).map { 16 to it }.toSet()
        return TacticalBattle.open(TacticalBattle.scenario(128, 72, listOf(8 to 8, 116 to 60), army, wall))
    }

    private fun SimulationContext.control(run: (PlayerObservation, AiCommandSink) -> Unit) {
        registerAiController(world, "p2", NoOpAiController)
        registerAiController(world, "p1", object : AiController {
            override val id = "cohort"
            override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = run(observation, sink)
        })
    }

    private fun accepted(results: List<ActionResult>) {
        assertEquals(ids.size, results.size)
        results.forEach { assertIs<ActionResult.Accepted>(it) }
    }

    @Test
    fun realRallyPacesMixedRanksDetachesAndRecoversTheStraggler() {
        val sim = open()
        var dispatched = false
        try {
            sim.control { _, sink ->
                if (!dispatched) {
                    accepted(sink.submitGroupRallyWait(ids, point, RallyThresholdTier.FULL_100))
                    accepted(sink.submitFormationDeploy(ids, line, UnitTaskKind.ATTACK_MOVE, append = true))
                    dispatched = true
                }
            }
            var linked = false
            var yielding = false
            var detached = false
            var caughtUp = false
            var advanced = false
            for (s in 0L..2200L) {
                val frame = sim.advance(Step(s, 1.0, "sim-tick"))
                val state = sim.currentStepState
                val fast = state.units.getValue("fast")
                if (s == 0L) {
                    assertEquals(2, fast.tasks.size)
                    for (index in 0..1) {
                        val group = assertNotNull(state.queuedTaskGroups[fast.tasks[index].actionId])
                        ids.forEach { id -> assertSame(group, state.queuedTaskGroups[state.units.getValue(id).tasks[index].actionId]) }
                    }
                }
                if (fast.tasks.firstOrNull()?.kind == UnitTaskKind.RALLY_WAIT) {
                    if (fast.landingMember != null && fast.landingMember?.group === state.queuedTaskGroups[fast.tasks.first().actionId]) linked = true
                    if (frame.units.first { it.unitId == "fast" }.cohortEscortYielding) yielding = true
                }
                val rally = sim.observePlayer(sim.world, "p1").cohortMissions.firstOrNull { it.kind == CohortMissionKind.RALLY_WAIT }
                if (rally != null && rally.decoupledCount > 0) {
                    detached = true
                    assertEquals(3, rally.activeMemberCount)
                }
                if (detached && (rally?.decoupledCount == 0 || frame.cohortMissionEvents.any {
                    it.kind == CohortMissionEventKind.RALLY_RELEASED && it.releaseReason == RallyReleaseReason.THRESHOLD_REACHED
                })) caughtUp = true
                if (fast.tasks.firstOrNull()?.kind == UnitTaskKind.ATTACK_MOVE && fast.landingMember != null) {
                    advanced = true
                    break
                }
            }
            assertTrue(linked && yielding && detached && caughtUp && advanced,
                "linked=$linked yielding=$yielding detached=$detached caughtUp=$caughtUp advanced=$advanced")
        } finally { sim.close() }
    }

    @Test
    fun linkAndManualReleaseSkipOnlyTheMatchingApproachThenStartPatrol() {
        val sim = open()
        try {
            var sent = false
            var released = false
            sim.control { obs, sink ->
                if (!sent) {
                    val link = sink.nextActionId("rally")
                    accepted(sink.submitFormationDeploy(ids, line, UnitTaskKind.MOVE, rallyApproachLinkId = link))
                    accepted(sink.submitGroupRallyWait(ids, point, RallyThresholdTier.FULL_100, append = true, rallyApproachLinkId = link))
                    accepted(sink.submitGroupPatrol(ids, Position(930.0, 450.0), append = true))
                    accepted(sink.submitGroupPatrol(ids, Position(930.0, 770.0), append = true))
                    sent = true
                } else if (!released) {
                    val tasks = obs.units.single { it.unitId == "fast" }.tasks
                    assertEquals(assertNotNull(tasks[0].rallyApproachLinkId), tasks[1].rallyApproachLinkId)
                    assertIs<ActionResult.Accepted>(sink.submitReleaseRally(assertNotNull(tasks[1].cohortMissionId)))
                    released = true
                }
            }
            val observed = mutableSetOf<String>()
            repeat(90) { step ->
                sim.advance(Step(step.toLong(), 1.0, "sim-tick"))
                if (step < 2) return@repeat
                for (id in ids) {
                    val u = sim.currentStepState.units.getValue(id)
                    assertEquals(listOf(UnitTaskKind.PATROL, UnitTaskKind.PATROL), u.tasks.map { it.kind })
                    val group = assertNotNull(sim.currentStepState.queuedTaskGroups[u.tasks.first().actionId], "step=$step queue $id")
                    if (u.landingMember?.group === group) observed.add(id)
                }
            }
            assertTrue(released)
            assertEquals(ids.toSet(), observed, ids.map { sim.currentStepState.units.getValue(it).moveTarget }.toString())
        } finally { sim.close() }
    }

    @Test
    fun invalidOrUnavailableMemberRejectsEntireBatchWithoutTouchingOtherQueues() {
        val sim = open()
        var ran = false
        try {
            sim.control { _, sink ->
                val state = sim.currentStepState
                val rear = state.units.getValue("rear")
                fun reject(results: List<ActionResult>) {
                    assertEquals(3, results.size)
                    results.forEach { assertIs<ActionResult.Rejected>(it) }
                    assertTrue(state.units.getValue("fast").tasks.isEmpty())
                }
                fun rejectAll(members: List<String>) {
                    reject(sink.submitGroupRallyWait(members, point, append = true))
                    reject(sink.submitGroupPatrol(members, point, append = true))
                    reject(sink.submitFormationDeploy(members, line, UnitTaskKind.ATTACK_MOVE, append = true))
                }
                rejectAll(listOf("fast", "slow", "p2-cc"))
                rejectAll(listOf("fast", "slow", "unseen"))
                reject(sink.submitGroupRallyWait(ids, Position(-1.0, 0.0)))
                reject(sink.submitGroupPatrol(ids, Position(Double.NaN, 0.0)))
                reject(sink.submitFormationDeploy(ids, line.copy(lineStart = Position(-1.0, 0.0)), UnitTaskKind.PATROL))
                rear.deathPending = true
                rejectAll(ids)
                rear.deathPending = false
                repeat(29) { n ->
                    assertIs<ActionResult.Accepted>(sink.submit(MoveAction("fill$n", "p1", "rear", point, sim.world, append = true)))
                }
                rejectAll(ids)
                assertEquals(29, rear.tasks.size)
                ran = true
            }
            sim.advance(Step(0, 1.0, "sim-tick"))
            assertTrue(ran)
        } finally { sim.close() }
    }

    @Test
    fun earlierSeatsPrivateOrdersDoNotChangeLaterReceiptsLinksOrMissions() {
        fun run(send: Boolean): List<Any> {
            val others = listOf("red", "blue")
            val units = (ids + others).mapIndexed { i, name ->
                val home = name in ids
                UnitSpawn(name, if (home) "p1" else "p2", "c_tank", Position(if (home) 310.0 else 1980.0, 410.0 + i * 45), 0.0)
            }
            val sim = TacticalBattle.open(TacticalBattle.scenario(128, 72, listOf(8 to 8, 116 to 60), units))
            val trace = mutableListOf<Any>()
            try {
                sim.registerAiController(sim.world, "p1", object : AiController {
                    override val id = "first"
                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                        if (send) accepted(sink.submitGroupRallyWait(ids, Position(510.0, 450.0)))
                    }
                })
                sim.registerAiController(sim.world, "p2", object : AiController {
                    override val id = "last"
                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                        assertTrue(observation.units.none { it.ownerPlayerId == "p1" })
                        val approach = sink.nextActionId("approach")
                        trace.add(approach)
                        val form = FormationSpec(Position(1780.0, 500.0), Position(1780.0, 650.0))
                        val result = sink.submitFormationDeploy(others, form, rallyApproachLinkId = approach) +
                            sink.submitGroupRallyWait(others, Position(1680.0, 585.0), append = true, rallyApproachLinkId = approach)
                        result.forEach { trace.add(assertIs<ActionResult.Accepted>(it).actionId) }
                    }
                })
                repeat(2) { step ->
                    sim.advance(Step(step.toLong(), 1.0, "sim-tick"))
                    for (id in others) {
                        val tasks = sim.currentStepState.units.getValue(id).tasks
                        assertEquals(2, tasks.size)
                        trace.add(tasks.toList())
                    }
                }
                return trace
            } finally { sim.close() }
        }
        assertEquals(run(false), run(true))
    }

    @Test
    fun explicitTimeoutIsValidatedAndPassedToTheHost() {
        val sim = open()
        try {
            var sent = false
            sim.control { _, sink ->
                if (!sent) {
                    val rejected = sink.submitGroupRallyWait(ids, point, timeoutSteps = 0L)
                    assertEquals(ids.size, rejected.size)
                    rejected.forEach { assertEquals("invalid-rally-timeout", assertIs<ActionResult.Rejected>(it).error.code) }
                    accepted(sink.submitGroupRallyWait(ids, point, timeoutSteps = 3L))
                    sent = true
                }
            }
            val events = (0L..8L).flatMap { sim.advance(Step(it, 1.0, "sim-tick")).cohortMissionEvents }
            val release = events.single { it.kind == CohortMissionEventKind.RALLY_RELEASED }
            assertEquals(RallyReleaseReason.RELEASED_BY_TIMEOUT, release.releaseReason)
            assertTrue(release.stepIndex in 3L..4L)
        } finally { sim.close() }
    }
}
