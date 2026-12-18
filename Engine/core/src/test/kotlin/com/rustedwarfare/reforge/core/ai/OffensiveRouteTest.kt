package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.*

class OffensiveRouteTest {
    private data class Order(val step: Long, val ids: List<String>, val target: Position, val attack: Boolean)

    @Test
    fun frontLossTriggersReconAndFlankUntilFreshSightConfirmsWithdrawal() {
        assertEquals(battle(false), battle(true))
    }

    @Test
    fun survivorsActuallyTraverseTheLongerPassage() {
        battle(false, cross = true)
    }

    @Test
    fun annihilationRequiresAnUnbrokenDefenseAndExcludesReassignment() {
        val definitions = EngP022005MatchAuditSupport.corePack.first
        val context = AiMatchContext(
            "a", "a", listOf(AiSeatSummary("b", "b", PlayerControl.AI)), emptyMap(), definitions,
            definitions.mapValues { it.value.aiIntrospection() }, kotlin.random.Random(9),
            AiMatchRulesSummary(MatchWinMode.STANDARD, true, 1f, 1000, 80, 80, 20, 20),
        ) { error("No navigation needed") }
        val intel = AiIntelAndThreatTracker(AiReachabilityAndGeometry())
        val tracker = AttackWaveTracker(intel)
        val target = Position(690.0, 150.0)
        val member = UnitObservation("unit", "a", "c_tank", Position(390.0, 150.0), 0.0, 0.0, 0.0, null, emptyList(), MovementState.IDLE)
        val defenses = List(3) { member.copy(unitId = "wall$it", ownerPlayerId = "b", typeId = "c_turret_t1", position = target.copy(y = 150.0 + 40 * it)) }
        val orders = mutableMapOf("unit" to SquadOrderRecord(target, 1L, false))
        fun sample(step: Long, friends: List<UnitObservation>, enemies: List<UnitObservation>) {
            intel.sectors.update(PlayerObservation("s", "w", "battle", "a", step, step.toDouble(), null, null,
                friends + enemies, emptyList(), emptyList()), friends, enemies)
            tracker.update(friends, orders)
        }
        fun launch() {
            tracker.reset()
            intel.onMatchStart(context)
            sample(1, listOf(member), defenses)
            tracker.launch(context, listOf(member), target)
        }
        for (difficulty in BasicAiDifficulty.entries) {
            launch()
            val limit = BasicAiProfile.forDifficulty(difficulty).maxSquads
            for (i in 1 until limit) {
                val fresh = listOf(member.copy(unitId = "group$i"))
                assertTrue(tracker.canDispatch(fresh, limit))
                tracker.launch(context, fresh, target)
            }
            assertEquals(limit, tracker.activeCount)
            assertFalse(tracker.canDispatch(listOf(member.copy(unitId = "extra")), limit))
            assertTrue(tracker.canDispatch(listOf(member), limit))
        }
        launch()
        tracker.release(listOf("unit"))
        sample(2, emptyList(), defenses)
        assertTrue(tracker.events.isEmpty())
        launch()
        sample(2, emptyList(), defenses.take(1))
        assertTrue(tracker.events.isEmpty())
        launch()
        sample(2, emptyList(), defenses)
        assertEquals(RouteReason.LOST_ASSAULT, tracker.events.single().reason)
        sample(7202, emptyList(), defenses)
        assertEquals(RouteReason.DIRECT_ROUTE_REOPENED, tracker.events.single().reason)
        assertTrue(tracker.blocked.isEmpty())
    }

    @Test
    fun noPublicSpawnStillCommitsToTheAttackAfterOneTurn() {
        battle(false, cross = true, spawn = false)
    }

    @Test
    fun fullyVisibleFlanksDoNotDivertAnExtraScout() {
        battle(false, fog = false)
    }

    @Test
    fun longCorridorsRetainBothEndsAndShareOneScanAllowance() {
        val defs = EngP022005MatchAuditSupport.corePack.first
        val context = AiMatchContext(
            "a", "a", emptyList(), emptyMap(), defs, defs.mapValues { it.value.aiIntrospection() },
            kotlin.random.Random(1), AiMatchRulesSummary(MatchWinMode.STANDARD, true, 1f, 1000, 32768, 16, 20, 20),
        ) { error("No navigation needed") }
        val grid = TacticalSectorMap(context)
        val start = grid.center(0)
        val end = grid.center(grid.size - 1)
        val first = grid.corridor(start, end)
        assertEquals(0, first.first())
        assertEquals(grid.size - 1, first.last())
        assertTrue(first.size <= 64)
        repeat(150) { grid.corridor(start, end) }
        assertTrue(grid.corridor(start, end).isEmpty())
        assertEquals(TacticalSectorMap.MAX_ROUTE_SAMPLES, grid.routeSamples)
        grid.update(PlayerObservation("s", "w", "battle", "a", 5, 5.0, null, null, emptyList(), emptyList(), emptyList()),
            emptyList(), emptyList())
        assertEquals(first, grid.corridor(start, end))
    }

    @Test
    fun exploredTerrainStillNeedsReconWhenVisionHasLapsed() {
        battle(false, memory = true)
    }

    internal fun reroute(adapt: (Scenario) -> Scenario) {
        battle(false, cross = true, adapt = adapt)
    }

    private fun battle(ambush: Boolean, cross: Boolean = false, spawn: Boolean = true, fog: Boolean = true, memory: Boolean = false,
        adapt: (Scenario) -> Scenario = { it },
    ): Pair<List<Order>, List<RouteEvent>> {
        fun tile(x: Int, y: Int) = Position(x * 20.0 + 10, y * 20.0 + 10)
        val strait = (52..56).flatMap { x ->
            (0..79).filter { it !in 20..28 && it !in 36..44 }.map { y -> x to y }
        }.toSet()
        val wall = List(3) { UnitSpawn("tower$it", "p2", "c_turret_t1", tile(58, 37 + 3 * it), 0.0) }
        val army = List(28) {
            val x = if (it < 16) 44 + it % 4 * 2 else 34 + it % 4 * 2
            UnitSpawn("tank$it", "p1", "c_tank", tile(x, 37 + it / 4 % 4 * 2), 0.0)
        }
        val hidden = if (ambush) listOf(UnitSpawn("secret", "p2", "c_turret_t1", tile(70, 23), 0.0)) else emptyList()
        val scout = UnitSpawn("a-recon", "p1", "c_tank", tile(30, 40), 0.0)
        val input = adapt(TacticalBattle.scenario(128, 80, listOf(10 to 40, 110 to 40), listOf(scout) + army + wall + hidden, strait))
        val sim = TacticalBattle.open(if (!fog) input.copy(automaticVision = null) else if (memory) {
            input.copy(automaticVision = input.automaticVision!!.copy(
                retention = com.rustedwarfare.reforge.core.knowledge.TerrainRetention.MEMORY, initialTerrainKnown = true,
            ))
        } else if (spawn) input else input.copy(units = input.units.map {
            if (it.unitId == "p2-cc") it.copy(typeId = "landFactory") else it
        }))
        val tactics = AiTacticalSquadCoordinator()
        val orders = mutableListOf<Order>()
        val events = mutableListOf<RouteEvent>()
        val front = wall[1].position
        val view = object : AiController {
            override val id = "route-test"
            lateinit var seat: AiMatchContext
            lateinit var roster: AiRosterIndex
            override fun onMatchStart(context: AiMatchContext) {
                seat = context
                if (!spawn) assertTrue(context.initialSpawnPointsByPlayer.getValue("p2").isEmpty())
                roster = AiRosterIndex.build(context)
                tactics.onMatchStart(context, roster)
            }
            override fun shouldRun(stepIndex: Long) = stepIndex % 30L == 2L
            override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                assertFalse(observation.units.any { it.unitId == "secret" })
                val step = observation.stepIndex
                val acceptedFlank = linkedSetOf<String>()
                val record = object : AiCommandSink by sink {
                    override fun submitGroupMove(unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean): List<ActionResult> {
                        orders += Order(step, unitIds.toList(), target, false)
                        val results = sink.submitGroupMove(unitIds, target, cohortEscort, append)
                        if (unitIds.size > 1) unitIds.zip(results).forEach { (id, result) ->
                            if (result is ActionResult.Accepted) acceptedFlank.add(id)
                        }
                        return results
                    }
                    override fun submitGroupAttackMove(unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean): List<ActionResult> {
                        orders += Order(step, unitIds.toList(), target, true)
                        return sink.submitGroupAttackMove(unitIds, target, cohortEscort, append)
                    }
                }
                val audit = DecisionRecorder(record, BasicAiProfile.NORMAL.maxCommands)
                tactics.onTacticalStep(seat, roster, BasicAiProfile.NORMAL, observation, audit)
                audit.tacticalSummary(tactics, true)
                val log = audit.finish(observation, observation.units.count { it.ownerPlayerId == "p1" }, 0, BasicAiProfile.NORMAL)
                if (step == 1L && fog && !memory) {
                    assertTrue(DecisionReason.SCOUT in log.reasons, "$log")
                }
                for (event in tactics.routeEvents) {
                    assertTrue(DecisionReason.valueOf(event.reason.name) in log.reasons)
                    if (event.reason == RouteReason.FLANK_ADVANCE) {
                        assertTrue(log.candidates.size >= 2)
                        assertTrue(acceptedFlank.isNotEmpty())
                        for (id in acceptedFlank) {
                            assertEquals(SquadPhase.ADVANCING, tactics.squadStatus.single { it.member == id }.phase, "step $step, $id")
                        }
                    }
                }
                events.addAll(tactics.routeEvents)
            }
        }
        fun kill(unit: UnitSpawn) {
            val body = sim.currentStepState.units.getValue(unit.unitId)
            if (body.alive) {
                body.health = 0.0
                sim.combat.processDeath(body, killerPlayerId = if (unit.ownerPlayerId == "p1") "p2" else "p1")
            }
        }
        var step = 0L
        fun tick() { sim.advance(Step(step++, 1.0, "sim-tick")) }
        try {
            sim.registerAiController(sim.world, "p1", view)
            sim.registerAiController(sim.world, "p2", NoOpAiController)
            repeat(5) { tick() }
            val first = orders.first { it.ids.size > 1 }
            assertTrue(first.attack && first.target.y in 720.0..900.0 && first.target.x >= 1100.0, "$orders")
            assertTrue(tactics.sectors.at(front).ground > 0, "$orders")
            if (memory) {
                val observation = sim.observePlayer(sim.world, "p1")
                assertTrue(observation.isCellKnown(56, 24))
                assertTrue(observation.vision!!.contains(56, 24))
                assertTrue(orders.none { it.ids.size == 1 })
            }
            val scoutId = if (memory) scout.unitId else if (fog) orders.first { it.ids.size == 1 }.ids.single() else ""
            // Inject casualties and hold the rear rank stationary for one stalled advance.
            army.take(16).filter { it.unitId in first.ids }.forEach(::kill)
            val rear = army.drop(16)
            while (step < 245 && tactics.sectors.at(front).resistance == 0.0) {
                for (u in rear) sim.currentStepState.units.getValue(u.unitId).position = u.position
                tick()
            }
            assertTrue(tactics.sectors.at(front).resistance > 0.0, "missing setback $orders")
            if (memory) {
                val dark = sim.observePlayer(sim.world, "p1")
                assertTrue(dark.isCellKnown(56, 24))
                assertFalse(dark.vision!!.contains(56, 24))
            }
            assertTrue(tactics.currentProductionHints().assaultStrengthMultiplier > 1.0)
            if (!fog) {
                assertTrue(orders.none { it.ids.size == 1 }, "$orders")
                return orders to events
            }
            assertEquals(listOf(RouteReason.STALLED_ASSAULT, RouteReason.SCOUT_FLANK, RouteReason.FLANK_ADVANCE), events.map { it.reason })
            val flank = orders.dropWhile { it.step == first.step }
            assertTrue(flank.any { it.ids == listOf(scoutId) && it.target.y in 400.0..575.0 }, "$orders")
            assertTrue(flank.any { !it.attack && it.ids.size > 1 && it.target.x in 1040.0..1280.0 && it.target.y in 400.0..575.0 }, "$orders")

            if (memory) {
                repeat(90) { tick() }
                assertEquals(1, orders.count { it.step > first.step && scoutId in it.ids })
                val unit = sim.observePlayer(sim.world, "p1").units.first { it.unitId == scoutId }
                assertEquals(UnitTaskKind.MOVE, unit.tasks.first().kind)
                return orders to events
            }
            if (cross) {
                val crossed = mutableSetOf<String>()
                while (step < 1050 && crossed.size < 3) {
                    tick()
                    for (u in rear) {
                        val pos = sim.currentStepState.units.getValue(u.unitId).position
                        if (pos.x >= 1130.0 && pos.y in 400.0..575.0) crossed += u.unitId
                    }
                }
                val remaining = sim.observePlayer(sim.world, "p1").units.filter { it.alive && it.unitId.startsWith("tank") }
                    .map { listOf(it.unitId, it.position, it.tasks.firstOrNull()?.kind, it.attackTargetId) }
                assertTrue(crossed.size >= 3, "crossed=$crossed, rear=$remaining, recent=${orders.takeLast(6)}, events=$events")
                repeat(180) { tick() }
                assertTrue(orders.any {
                    it.step > first.step && it.attack && it.ids.any(crossed::contains) &&
                        (if (spawn) it.target.x > 1500.0 else it.target.x >= 1100 && it.target.y in 720.0..900.0)
                },
                    "must resume advance after turn: ${orders.takeLast(5)}")
                return orders to events
            }
            wall.forEach(::kill)
            repeat(30) { tick() }
            assertTrue(tactics.sectors.at(front).resistance > 0.0, "unseen removal")
            sim.currentStepState.units.getValue(scoutId).position = tile(57, 40)
            val before = orders.size
            for (u in rear) {
                assertIs<ActionResult.Accepted>(sim.submit(StopAction("reset-${u.unitId}", "p1", u.unitId, sim.world)))
            }
            repeat(30) { tick() }
            assertEquals(0.0, tactics.sectors.at(front).resistance)
            assertTrue(orders.drop(before).any { it.attack && it.ids.size > 1 && it.target.x > 1150 && it.target.y in 710.0..910.0 }, "$orders")
            assertEquals(RouteReason.DIRECT_ROUTE_REOPENED, events.last().reason)
            assertEquals(1.0, tactics.currentProductionHints().assaultStrengthMultiplier)
            return orders to events
        } finally {
            sim.close()
        }
    }
}
