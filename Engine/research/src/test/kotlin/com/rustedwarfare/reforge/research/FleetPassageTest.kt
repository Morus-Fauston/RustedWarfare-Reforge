package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.ai.AiCombatDomain
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.*

class FleetPassageTest {
    @Test
    fun publicArchipelagoSeparatesInitialAndProducedShips() {
        val ships = replay(Pt1BaselineMatrixRunner.buildPublicMirrorWorkloads().single { it.workloadId == "Bench-C-Mirror" })
        assertEquals(7, ships.count { it.initial })
        assertTrue(ships.any { it.firstOrder >= 0 && it.distance > 0.0 })
        assertTrue(ships.all { it.lastTick == 1199 || !it.last.alive })
        assertTrue(ships.any { it.arrivals.isNotEmpty() })
        assertTrue(ships.any { it.reorders > 0 && it.arrivals.isEmpty() })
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
        private fun replay(workload: BaselineMatrixWorkload): Collection<Track> {
            val input = workload.scenarioFactory(2026003)
            assertEquals(7, input.players.size)
            val initial = input.units.map { it.unitId }.toSet()
            val types = input.unitDefinitions.filterValues {
                AiCombatDomain.forUnit(it) == AiCombatDomain.NAVAL && it.aiIntrospection().moveSpeed > 0
            }.keys
            val ships = linkedMapOf<String, Track>()
            val sim = assertIs<InitResult.Accepted>(SimulationContext.initialize(input)).context
            try {
                workload.orderIssuer(sim)
                repeat(workload.steps) { tick ->
                    workload.onStep(sim, tick.toLong())
                    val frame = sim.advance(Step(tick.toLong(), 1.0, "sim-tick"))
                    val events = frame.events.groupBy { it.unitId }
                    for (ship in frame.units) {
                        if (ship.typeId !in types) continue
                        val id = ship.unitId
                        val track = ships.getOrPut(id) { Track(id in initial, tick, ship) }
                        track.accept(tick, ship, events[id].orEmpty())
                    }
                }
            } finally {
                sim.close()
            }
            println("${workload.workloadId} seed=2026003 ticks=${workload.steps}")
            println("owner\tunit\ttype\torigin\tborn\tlast\torder\tpath\tdistance\treorders\tblockedTicks\tblocks\tlongestStill\tcancelled\tarrivals\tnearest\tbirthQueueArrivals\tend\tx\ty\ttargetX\ttargetY\tdeath\tlastAction")
            ships.values.forEach { println(it.row()) }
            return ships.values
        }

        @JvmStatic
        fun main(args: Array<String>) {
            val steps = args.firstOrNull()?.toInt() ?: 1200
            replay(Pt1BaselineMatrixRunner.buildPublicMirrorWorkloads(benchCSteps = steps).single { it.workloadId == "Bench-C-Mirror" })
            val root = Path.of(requireNotNull(System.getProperty("skirmish.mapRoot")))
            val local = Pt1BaselineMatrixRunner.buildLocalExternalTmxWorkloads(root, benchCSteps = steps)
            val ships = replay(local.single { it.workloadId == "Bench-C-OriginalTmx" })
            assertEquals(7, ships.count { it.initial })
        }
    }
}
