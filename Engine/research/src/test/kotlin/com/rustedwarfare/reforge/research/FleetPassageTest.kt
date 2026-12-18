package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.ai.AiCombatDomain
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import java.nio.file.Path
import java.nio.file.Paths
import org.junit.jupiter.api.io.TempDir
import kotlin.math.hypot
import kotlin.test.*

class FleetPassageTest {
    @TempDir lateinit var directory: Path

    @Test
    fun publicArchipelagoSeparatesInitialAndProducedShips() {
        val ships = replay(Pt1BaselineMatrixRunner.buildPublicMirrorWorkloads().single { it.workloadId == "Bench-C-Mirror" })
        assertEquals(7, ships.count { it.initial })
        assertTrue(ships.any { it.firstOrder >= 0 && it.distance > 0.0 })
        assertTrue(ships.all { it.lastTick == 1199 || !it.last.alive })
        assertTrue(ships.any { it.arrivals.isNotEmpty() })
        assertTrue(ships.any { it.reorders > 0 && it.arrivals.isEmpty() })
    }

    @Test
    fun fleetLedgerSurvivesMidBattleReload() {
        val mirror = Pt1BaselineMatrixRunner.buildPublicMirrorWorkloads(benchCSteps = 3600)
        val ships = replay(mirror.single { it.workloadId == "Bench-C-Mirror" }, directory)
        assertEquals(7, ships.count { it.initial })
        assertTrue(ships.any { it.lastTick == 3599 })
    }

    private class Track(val initial: Boolean, val born: Int, var last: UnitObservation) {
        var lastTick = born
        var death: Int? = null
        val birthOrders = if (initial) emptySet() else last.tasks.map { it.actionId }.toSet()
        var firstOrder = -1
        var firstPath = -1
        var reorders = 0
        var blocked = 0
        var blockedEvents = 0
        var cancelled = 0
        var distance = 0.0
        var longest = 0
        var zero = 0
        val arrivals = mutableListOf<Int>()
        val exitArrivals = mutableListOf<Int>()
        val nearest = mutableListOf<Int>()

        fun accept(tick: Int, ship: UnitObservation, events: List<Event>) {
            if (death != null) return
            if (!ship.alive) death = tick
            val head = ship.tasks.firstOrNull()
            val previous = last.tasks
            val delta = hypot(ship.position.x - last.position.x, ship.position.y - last.position.y)
            distance += delta
            if (head != null && previous.isNotEmpty() && previous.none { it.actionId == head.actionId }) reorders++
            if (ship.movementState == MovementState.BLOCKED) blocked++
            if (ship.moveTarget != null && firstOrder < 0) firstOrder = tick
            if (ship.pathPoints.isNotEmpty() && firstPath < 0) firstPath = tick
            zero = if (ship.alive && ship.moveTarget != null && delta == 0.0 && tick > born) zero + 1 else 0
            longest = maxOf(longest, zero)
            for (event in events) {
                when (event.kind) {
                    "movement-arrived" -> if (last.factoryExitPhasing || ship.factoryExitPhasing || previous.firstOrNull()?.actionId in birthOrders) {
                        exitArrivals.add(tick)
                    } else {
                        arrivals.add(tick)
                    }
                    "movement-nearest-reached" -> nearest.add(tick)
                    "movement-blocked", "movement-boundary-blocked" -> blockedEvents++
                    "movement-cancelled" -> cancelled++
                }
            }
            last = ship
            lastTick = tick
        }

        private fun status() = when {
            !last.alive -> "destroyed"
            last.factoryExitPhasing -> "leaving-factory"
            last.movementState == MovementState.BLOCKED -> "blocked"
            last.attackTargetId != null -> "in-combat"
            last.moveTarget != null && last.pathPoints.isEmpty() -> "no-active-path"
            last.moveTarget != null -> "in-transit"
            last.tasks.isNotEmpty() -> last.tasks.first().kind.name
            firstOrder < 0 -> "no-move"
            lastTick in arrivals -> "arrived"
            else -> "idle"
        }

        fun row() = listOf(
            last.ownerPlayerId, last.unitId, last.typeId, if (initial) "initial" else "produced", born, lastTick,
            firstOrder, firstPath, distance, reorders, blocked, blockedEvents, longest, cancelled,
            arrivals.joinToString("|"), nearest.joinToString("|"), exitArrivals.joinToString("|"), status(),
            last.position.x, last.position.y, last.moveTarget?.x, last.moveTarget?.y, death, last.tasks.firstOrNull()?.actionId,
        ).joinToString("\t")
    }

    companion object {
        private fun restore(directory: Path, input: Scenario, sim: SimulationContext): SimulationContext {
            val repo = MatchSaveRepository(directory)
            val header = SaveSlotHeader("slot-1", SaveMatchMode.SKIRMISH, input.scenarioId, "Strait", 1238,
                1239.0 / 60, "7", 1, "test", "b".repeat(64), emptyList())
            repo.save(header) { writeWorld(sim) }
            val result = repo.load("slot-1", SaveRequirements("test", header.contentDigestSha256) { it == input.scenarioId }) {
                readWorld(input.map, input.unitDefinitions)
            }
            return assertNotNull(result.value, result.status.toString()).context
        }

        private fun replay(workload: BaselineMatrixWorkload, directory: Path? = null): Collection<Track> {
            val input = workload.scenarioFactory(2026003)
            assertEquals(7, input.players.size)
            val initial = input.units.map { it.unitId }.toSet()
            val types = input.unitDefinitions.filterValues {
                AiCombatDomain.forUnit(it) == AiCombatDomain.NAVAL && it.aiIntrospection().moveSpeed > 0
            }.keys
            val ships = linkedMapOf<String, Track>()
            val resumed = linkedMapOf<String, Track>()
            fun record(frame: Observation, tick: Int, ledger: MutableMap<String, Track>): List<UnitObservation> {
                val events = frame.events.groupBy { it.unitId }
                return frame.units.filter { it.typeId in types }.onEach { ship ->
                    val id = ship.unitId
                    ledger.getOrPut(id) { Track(id in initial, tick, ship) }.accept(tick, ship, events[id].orEmpty())
                }
            }
            val sim = assertIs<InitResult.Accepted>(SimulationContext.initialize(input)).context
            var other: SimulationContext? = null
            var compared = 0
            try {
                workload.orderIssuer(sim)
                repeat(workload.steps) { tick ->
                    fun advance(context: SimulationContext): Observation {
                        workload.onStep(context, tick.toLong())
                        return context.advance(Step(tick.toLong(), 1.0, "sim-tick"))
                    }
                    val frame = advance(sim)
                    val expected = record(frame, tick, ships)
                    if (directory != null) {
                        val next = other?.let(::advance) ?: frame
                        assertEquals(frame.events, next.events, "events at $tick")
                        assertEquals(expected, record(next, tick, resumed), "fleet at $tick")
                        if (other != null) compared++
                        if (tick == 1238) other = restore(directory, input, sim)
                    }
                }
                if (directory != null) {
                    assertEquals(workload.steps - 1239, compared)
                    assertEquals(ships.values.map { it.row() }, resumed.values.map { it.row() })
                }
            } finally {
                other?.close()
                sim.close()
            }
            println("${workload.workloadId} seed=2026003 ticks=${workload.steps} compared=$compared ships=${ships.size}")
            println("owner\tunit\ttype\torigin\tborn\tlast\torder\tpath\tdistance\treorders\tblockedTicks\tblocks\tlongestStill\tcancelled\tarrivals\tnearest\tbirthQueueArrivals\tend\tx\ty\ttargetX\ttargetY\tdeath\tlastAction")
            ships.values.forEach { println(it.row()) }
            return ships.values
        }

        @JvmStatic
        fun main(args: Array<String>) {
            val steps = args.firstOrNull()?.toInt() ?: 1200
            val directory = if (steps > 1239) Paths.get(args[1]) else null
            val mirror = Pt1BaselineMatrixRunner.buildPublicMirrorWorkloads(benchCSteps = steps)
            replay(mirror.single { it.workloadId == "Bench-C-Mirror" }, directory?.resolve("mirror"))
            val root = Paths.get(requireNotNull(System.getProperty("skirmish.mapRoot")))
            val local = Pt1BaselineMatrixRunner.buildLocalExternalTmxWorkloads(root, benchCSteps = steps)
            val ships = replay(local.single { it.workloadId == "Bench-C-OriginalTmx" }, directory?.resolve("original"))
            assertEquals(7, ships.count { it.initial })
        }
    }
}
