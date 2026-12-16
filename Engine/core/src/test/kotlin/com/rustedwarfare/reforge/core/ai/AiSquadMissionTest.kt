package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.*
import java.security.MessageDigest
import kotlin.test.*

class AiSquadMissionTest {
    private fun tactical(
        sim: SimulationContext, coordinated: Boolean = true, hard: Boolean = false,
        blocked: () -> Boolean = { false },
        onAttack: (Long, Collection<String>) -> Unit = { _, _ -> },
    ): AiTacticalSquadCoordinator {
        val tactics = AiTacticalSquadCoordinator(useCohorts = coordinated)
        val profile = (if (hard) BasicAiProfile.HARD else BasicAiProfile.NORMAL).copy(scoutCount = 0)
        sim.registerAiController(sim.world, "p2", NoOpAiController)
        sim.registerAiController(sim.world, "p1", object : AiController {
            override val id = "mixed"
            lateinit var seat: AiMatchContext
            lateinit var roster: AiRosterIndex
            override fun onMatchStart(context: AiMatchContext) {
                seat = context
                roster = AiRosterIndex.build(context)
                tactics.onMatchStart(context, roster)
            }
            override fun shouldRun(stepIndex: Long) = stepIndex % 30L == 2L
            override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                val recorder = DecisionRecorder(object : AiCommandSink by sink {
                    override fun submitGroupAttackMove(
                        unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean,
                    ): List<ActionResult> {
                        onAttack(observation.stepIndex, unitIds)
                        return sink.submitGroupAttackMove(unitIds, target, cohortEscort, append)
                    }
                }, if (blocked()) 0 else profile.maxCommands)
                tactics.onTacticalStep(seat, roster, profile, observation, recorder)
                recorder.tacticalSummary(tactics, true)
                val log = recorder.finish(observation, observation.units.count { it.ownerPlayerId == "p1" }, 0, profile)
                if (SquadPhase.REPAIRING in log.phases) {
                    assertTrue(DecisionReason.REPAIR in log.reasons)
                    assertFalse(DecisionReason.SCOUT in log.reasons)
                    assertNotNull(log.target)
                }
                if (SquadPhase.RECALLING in log.phases) assertTrue(DecisionReason.RECALL in log.reasons)
            }
        })
        return tactics
    }

    @Test
    fun narrowBridgeAndOriginalOrdersReplayEveryStepOnAllThreadCounts() {
        bridge({ it }, "heavyTank", "c_artillery", allModes = true)
    }

    internal fun bridge(adapt: (Scenario) -> Scenario, frontType: String, rearType: String, allModes: Boolean = false) {
        val water = (32..34).flatMap { x -> (0..59).filter { it !in 28..31 }.map { y -> x to y } }.toSet()
        val army = List(10) {
            val type = if (it < 5) "heavyTank" else "c_artillery"
            UnitSpawn("unit$it", "p1", type, Position(350.0 + it / 5 * 55, 510.0 + (it % 5) * 48), 0.0)
        }
        val input = adapt(TacticalBattle.scenario(90, 60, listOf(9 to 30, 81 to 30), army, water))
        fun run(threads: Int, coordinated: Boolean): String {
            val sim = TacticalBattle.open(input, threads)
            val chain = MessageDigest.getInstance("SHA-256")
            try {
                val tactics = tactical(sim, coordinated)
                val crossed = mutableSetOf<String>()
                val rallyIds = mutableSetOf<Long>()
                val attackOrders = mutableMapOf<String, String>()
                var expanded = false
                var paced = false
                var bound = false
                var maxIdle = 0
                val idle = mutableMapOf<String, Int>()
                for (s in 0L until 1900L) {
                    val frame = sim.advance(Step(s, 1.0, "sim-tick"))
                    EngP027006MultiCoreAuditSupport.feedWorldState(chain, sim)
                    val march = frame.units.filter { it.unitId.startsWith("unit") && it.alive }
                    for (u in march) {
                        val tasks = u.tasks
                        val id = u.unitId
                        chain.update("$id:${tasks.map { it.actionId to it.cohortMissionId }}".toByteArray())
                        if (u.position.x in 644.0..694.0) {
                            assertTrue(u.position.y in 556.0..644.0)
                            crossed.add(id)
                        }
                        if (u.cohortEscortYielding) paced = true
                        if (u.position.x < 950.0) {
                            idle[id] = if (tasks.isEmpty() && u.attackTargetId == null) idle.getOrDefault(id, 0) + 1 else 0
                            maxIdle = maxOf(maxIdle, idle.getValue(id))
                        }
                        if (s == 3L) {
                            if (coordinated) {
                                assertEquals(listOf(UnitTaskKind.MOVE, UnitTaskKind.RALLY_WAIT, UnitTaskKind.ATTACK_MOVE), tasks.map { it.kind })
                                assertEquals(assertNotNull(tasks[0].rallyApproachLinkId), tasks[1].rallyApproachLinkId)
                                assertTrue(tasks.all { it.cohortEscort })
                                assertNotNull(tasks.last().formationTargetHeading)
                            } else {
                                assertEquals(listOf(UnitTaskKind.ATTACK_MOVE), tasks.map { it.kind })
                                assertNull(tasks.single().formationTargetHeading)
                                assertFalse(tasks.single().cohortEscort)
                            }
                        }
                        for (task in tasks) {
                            if (task.kind == UnitTaskKind.RALLY_WAIT) rallyIds.add(assertNotNull(task.cohortMissionId))
                            if (task.kind == UnitTaskKind.ATTACK_MOVE && u.position.x < 950.0) {
                                val previous = attackOrders.putIfAbsent(id, task.actionId)
                                if (previous != null) assertEquals(previous, task.actionId, "reissued for $id at $s")
                            }
                        }
                    }
                    if (tactics.squadStatus.any { it.missionId != null }) bound = true
                    if (march.size == army.size && march.all { it.position.x > 770.0 }) {
                        val front = march.filter { it.typeId == frontType }
                        val rear = march.filter { it.typeId == rearType }
                        if (front.map { it.position.x }.average() > rear.map { it.position.x }.average() + 15 &&
                            march.maxOf { it.position.y } - march.minOf { it.position.y } > 95) expanded = true
                    }
                }
                assertEquals(army.size, attackOrders.size)
                if (coordinated) {
                    assertEquals(1, rallyIds.size)
                    assertTrue(paced && bound, "paced=$paced bound=$bound")
                    assertEquals(army.size, crossed.size, "crossed=$crossed")
                    assertTrue(expanded, "mixed ranks did not expand beyond the bridge")
                    assertTrue(maxIdle < 100, "idle=$maxIdle")
                } else assertTrue(rallyIds.isEmpty() && !bound)
                return EngP027006MultiCoreAuditSupport.digestHex(chain)
            } finally { sim.close() }
        }
        for (mode in listOf(true, false)) {
            val reference = run(1, mode)
            if (!allModes) return
            assertEquals(reference, run(4, mode))
            assertEquals(reference, run(8, mode))
        }
    }

    @Test
    fun patrolRotatesTogetherThenAnswersRaidAndReturnsToDuty() {
        val army = List(14) {
            UnitSpawn("guard$it", "p1", if (it < 4) "c_tank" else "heavyTank",
                Position(310.0 + it % 4 * 45, 455.0 + it / 4 * 48), 0.0)
        }
        val mine = UnitSpawn("mine", "p1", "extractorT1", Position(510.0, 610.0), 0.0)
        val raid = UnitSpawn("raid", "p2", "heavyTank", Position(2050.0, 750.0), 0.0)
        val sim = TacticalBattle.open(TacticalBattle.scenario(128, 64, listOf(9 to 30, 116 to 30), army + mine + raid, pools = setOf(25 to 30)))
        try {
            var reject = false
            val ai = tactical(sim, blocked = { reject })
            var step = 0L
            fun tick() { sim.advance(Step(step++, 1.0, "sim-tick")) }
            repeat(5) { tick() }
            val patrol = ai.squadStatus.filter { it.phase == SquadPhase.PATROLLING }.map { it.member }
            assertEquals(4, patrol.size)
            fun tasks() = patrol.map { sim.currentStepState.units.getValue(it).tasks }
            val mission = assertNotNull(tasks().first().first().cohortMissionId)
            val start = tasks().first().first().patrolLegId
            var switched = false
            while (step < 850 && !switched) {
                tick()
                for (queue in tasks()) {
                    assertEquals(2, queue.size)
                    assertTrue(queue.all { it.kind == UnitTaskKind.PATROL && it.cohortMissionId == mission })
                }
                assertEquals(1, tasks().map { it.first().patrolLegId }.distinct().size)
                switched = tasks().first().first().patrolLegId != start
            }
            assertTrue(switched)
            sim.currentStepState.units.getValue("raid").position = Position(438.0, 425.0)
            reject = true
            repeat(30) { tick() }
            assertTrue(ai.squadStatus.none { it.phase == SquadPhase.RECALLING })
            assertTrue(tasks().all { it.firstOrNull()?.kind == UnitTaskKind.PATROL })
            reject = false
            repeat(30) { tick() }
            val recalled = ai.squadStatus.filter { it.member in patrol && it.phase == SquadPhase.RECALLING }
            assertTrue(recalled.size >= 2, "expected patrol recall $recalled")
            assertTrue(tasks().any { it.firstOrNull()?.kind == UnitTaskKind.ATTACK_MOVE })
            val enemy = sim.currentStepState.units.getValue("raid")
            if (enemy.alive) {
                enemy.health = 0.0
                sim.combat.processDeath(enemy, killerPlayerId = "p1")
            }
            repeat(90) { tick() }
            assertTrue(ai.squadStatus.none { it.phase == SquadPhase.RECALLING })
            assertTrue(tasks().all { queue -> queue.size == 2 && queue.all { it.kind == UnitTaskKind.PATROL } })
        } finally { sim.close() }
    }

    @Test
    fun damagedHeavyLeavesTheRallyRepairsAndRejoinsWithoutRepeatedMoveOrders() {
        val army = List(8) {
            UnitSpawn("heavy$it", "p1", "heavyTank", Position(950.0 + it % 2 * 50, 400.0 + it / 2 * 53), 0.0)
        }
        val bay = UnitSpawn("bay", "p1", "repairbay", Position(670.0, 400.0), 0.0)
        val sim = TacticalBattle.open(TacticalBattle.scenario(128, 60, listOf(8 to 20, 116 to 20), army + bay, pools = emptySet()))
        try {
            val attacks = mutableListOf<Long>()
            var reject = false
            val ai = tactical(sim, hard = true, blocked = { reject }) { step, ids -> if ("heavy0" in ids) attacks.add(step) }
            val retreatOrders = mutableSetOf<String>()
            var healed = false
            var rejoined = false
            for (s in 0L..2400L) {
                val frame = sim.advance(Step(s, 1.0, "sim-tick"))
                val u = frame.units.first { it.unitId == "heavy0" }
                if (s == 4L) {
                    assertEquals(listOf(UnitTaskKind.RALLY_WAIT, UnitTaskKind.ATTACK_MOVE), u.tasks.map { it.kind })
                    assertTrue(u.tasks.all { it.cohortEscort })
                    assertNotNull(u.tasks.last().formationTargetHeading)
                    sim.currentStepState.units.getValue("heavy0").health = u.maxHealth!! * 0.35
                    reject = true
                }
                if (s == 33L) {
                    assertTrue(ai.squadStatus.none { it.phase == SquadPhase.REPAIRING })
                    assertTrue(u.tasks.any { it.kind == UnitTaskKind.RALLY_WAIT })
                    reject = false
                }
                if (ai.squadStatus.any { it.member == "heavy0" && it.phase == SquadPhase.REPAIRING }) {
                    u.tasks.firstOrNull()?.let { retreatOrders.add(it.actionId) }
                }
                if (s > 32 && u.health!! >= 0.88 * u.maxHealth!!) healed = true
                if (healed && u.tasks.any { it.kind == UnitTaskKind.ATTACK_MOVE }) {
                    rejoined = true
                    break
                }
            }
            assertEquals(1, retreatOrders.size, "reissued retreat $retreatOrders")
            assertTrue(attacks.isNotEmpty())
            assertEquals(attacks.distinct(), attacks)
            assertTrue(healed && rejoined, "healed=$healed rejoined=$rejoined")
        } finally { sim.close() }
    }

    @Test
    fun patrolChecksBothStationsForEachMemberAndReleasesSeparatedGuards() {
        val army = List(14) {
            val x = if (it in 2..3) 1650.0 else 310.0
            UnitSpawn("guard$it", "p1", if (it < 4) "c_tank" else "heavyTank",
                Position(x + it % 4 * 45, 455.0 + it / 4 * 48), 0.0)
        }
        val mine = UnitSpawn("mine", "p1", "extractorT1", Position(510.0, 610.0), 0.0)
        val water = (42..62).flatMap { x -> (0..63).map { y -> x to y } }.toSet()
        val scenario = TacticalBattle.scenario(128, 64, listOf(9 to 30, 116 to 30), army + mine, water, pools = setOf(25 to 30))
        val sim = TacticalBattle.open(scenario.copy(automaticVision = null))
        try {
            val ai = tactical(sim)
            fun patrol() = ai.squadStatus.filter { it.phase == SquadPhase.PATROLLING }.map { it.member }
            fun unit(id: String) = sim.currentStepState.units.getValue(id)
            for (s in 0L..4L) sim.advance(Step(s, 1.0, "sim-tick"))
            val initial = patrol()
            assertEquals(4, initial.size)
            assertTrue(initial.none { it in listOf("guard2", "guard3") }, initial.toString())
            val mission = assertNotNull(unit(initial.first()).tasks.first().cohortMissionId)
            unit(initial.first()).position = Position(1650.0, 710.0)
            for (s in 5L..40L) sim.advance(Step(s, 1.0, "sim-tick"))
            assertEquals(initial.drop(1), patrol())
            assertTrue(unit(initial.first()).tasks.none { it.kind == UnitTaskKind.PATROL })
            for (id in patrol()) assertEquals(mission, unit(id).tasks.first().cohortMissionId)
        } finally { sim.close() }
    }}
