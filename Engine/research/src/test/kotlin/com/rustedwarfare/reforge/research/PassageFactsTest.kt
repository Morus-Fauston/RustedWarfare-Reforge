package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.sim.DiagnosticGateLine
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.FlightPose
import com.rustedwarfare.reforge.core.sim.HoverPose
import com.rustedwarfare.reforge.core.sim.MovementState
import com.rustedwarfare.reforge.core.sim.UnitObservation
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class PassageFactsTest {
    @Test
    fun traceIncludesLateralVelocityIndependentOfHeading() {
        val base = UnitObservation("a", "one", "sliding", Position(1.0, 1.0), 0.0, 2.0, 0.0,
            null, emptyList(), MovementState.MOVING)
        val hover = HoverPose(Position(-1.0, 0.0), 0.0)
        val flight = FlightPose(Position(1.5, 0.5), 1.0, 0.0, 0.0, 0.0, 0.0)
        assertTrue(unitRow(base)["slideVelocity"].isNull)
        assertEquals(InputCodec.value(hover.velocity), unitRow(base.copy(hoverPose = hover))["slideVelocity"])
        assertEquals(InputCodec.value(flight.velocity), unitRow(base.copy(flightPose = flight))["slideVelocity"])
    }

    private val north = DiagnosticGateLine("north", true, 0.0, 10.0, 0.0, 10.0)
    private val south = north.copy(id = "south", minOrtho = 20.0, maxOrtho = 30.0)

    @Test
    fun tracingCapturesPlanningMotionAndGatesWithoutChangingState() {
        val w = Pt1BaselineMatrixRunner.buildPublicMirrorWorkloads().first()
        val gates = listOf(north, south)
        val spec = KinematicsExperimentSpec("probe", "full", listOf(42), 4, gates = gates)
        val path = Files.createTempDirectory("facts")
        val off = KinematicsExperimentRunner.runBatch(spec, w.scenarioFactory, w.orderIssuer, w.onStep)
        val on = KinematicsExperimentRunner.runBatch(spec, w.scenarioFactory, w.orderIssuer, w.onStep, traceDirectory = path)
        assertEquals(off.runs.single().finalStateSha256, on.runs.single().finalStateSha256)
        assertEquals(off.runs.single().throughput, on.runs.single().throughput)
        assertEquals(null, on.runs.single().throughput.dualLaneFlowRatio)
        assertTrue(on.runs.single().toJsonLine().contains("\"flow\":\"no-flow\""))
        RunTraceReader(path.resolve("match-0.jsonl.gz")).use { reader ->
            reader.header()
            var motion = 0
            var planning = 0
            while (true) {
                val row = reader.advance() ?: break
                assertTrue(row["passages"].isArray)
                assertTrue(row["searches"].isArray)
                motion += row["motion"].asArray().size()
                planning += row["planning"].asArray().size()
            }
            reader.finish()
            assertTrue(motion > 0)
            assertTrue(planning > 0)
        }
    }

    @Test
    fun noFlowIsNotPerfectBalance() {
        assertEquals(null, laneRatio(0, 0))
        assertEquals(0.0, laneRatio(0, 10))
        assertEquals(1.0, laneRatio(10, 10))
        assertEquals(0.01, laneRatio(1, 100))
    }

    @Test
    fun reversalReentryAndDownstreamSpawn() {
        val ledger = PassageLedger(listOf(north, south))
        val events = mutableListOf<PassageEvent>()
        listOf(-1, 2, 6, 3, -2, 11, -1, 12, 6).forEachIndexed { step, x ->
            ledger.begin(step.toLong())
            ledger.position("traveller", Position(x.toDouble(), 5.0))
            ledger.position("born", Position(20.0, 5.0))
            events += ledger.end()
        }
        val forward = ledger.summary().first { it.gate == "north" && it.forward }
        assertEquals(1, forward.unique)
        assertEquals(2, forward.trips)
        assertEquals(5L, forward.firstStep)
        assertEquals(7L, forward.lastStep)
        val reverse = ledger.summary().first { it.gate == "north" && !it.forward }
        assertEquals(1, reverse.trips)
        assertEquals(1, reverse.open)
        assertTrue(events.none { it.unit == "born" })
        assertTrue(events.any { it.kind == "RETURN" })
        assertTrue(events.any { it.kind == "TURN" })
        assertEquals(listOf("ENTER", "CENTER", "EXIT"), events.filter { it.step == 5L }.map { it.kind })
        assertFails { ledger.begin(10) }
    }

    @Test
    fun descendingAxisRetainsTurnsAndCountsEachAttempt() {
        val gate = DiagnosticGateLine("v", false, 10.0, 0.0, 0.0, 4.0, false)
        val ledger = PassageLedger(listOf(gate))
        listOf(12, 7, 8, 2, -1, 12, -1).forEachIndexed { index, y ->
            ledger.begin(index.toLong())
            ledger.position("v", Position(3.0, y.toDouble()))
            ledger.end()
        }
        val summary = ledger.summary()
        assertEquals(2, summary[0].trips)
        assertEquals(1, summary[0].withTurn)
        assertEquals(1, summary[0].singleStep)
        assertEquals(1, summary[1].trips)
        assertFails { PassageLedger(listOf(gate, gate)) }
    }

    @Test
    fun bandChangeSideExitAndCutoff() {
        val ledger = PassageLedger(listOf(north, south))
        val events = mutableListOf<PassageEvent>()
        val path = listOf(-1 to 5, 4 to 5, 6 to 25, 12 to 25)
        path.forEachIndexed { i, (x, y) ->
            ledger.begin(i.toLong())
            ledger.position("cross", Position(x.toDouble(), y.toDouble()))
            if (i < 2) ledger.position("gone", Position(x.toDouble(), y.toDouble()))
            events += ledger.end()
        }
        assertTrue(ledger.summary().all { it.trips == 0 })
        assertTrue(events.any { it.unit == "cross" && it.kind == "SIDE_EXIT" })
        assertTrue(events.any { it.unit == "cross" && it.kind == "SIDE_ENTRY" })
        assertTrue(events.any { it.unit == "gone" && it.kind == "LOST" })
    }
}
