package com.rustedwarfare.reforge.testing

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class MovementMicroProbeTest {
    @Test
    fun allocationReportKeepsTrueZeroSeparateFromMissingAndRegressingCounters() {
        val real = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val denied = object : com.sun.management.ThreadMXBean by real {
            override fun isThreadAllocatedMemoryEnabled() = false
            override fun setThreadAllocatedMemoryEnabled(enable: Boolean) = throw SecurityException("denied")
        }
        val disabled = MovementMicroProbe.AllocationMeter(denied)
        assertEquals(-1L, disabled.read())
        assertEquals(-1L, disabled.delta(0, 0))
        val meter = MovementMicroProbe.AllocationMeter(real)
        val invalid = longArrayOf(meter.delta(-1, 3), meter.delta(5, 5), meter.delta(6, 5), meter.delta(0, -1))
        val partial = meter.report(invalid, 2, 4)
        assertEquals("partial", partial.getValue("status").jsonPrimitive.content)
        assertEquals("[null,0,null,null]", partial.getValue("bytesByStep").toString())
        assertEquals(1, partial.getValue("validSteps").jsonPrimitive.int)
        assertEquals(1, partial.getValue("counterRegressions").jsonPrimitive.int)
        for (field in listOf("totalSimBytes", "steadyStateMeanBytesPerStep", "p50BytesPerStep", "p99BytesPerStep")) {
            assertEquals(JsonNull, partial.getValue(field))
        }
        val valid = meter.report(LongArray(32) { if (it == 30) 1L else 0L }, 0, 0)
        assertEquals(1L, valid.getValue("totalSimBytes").jsonPrimitive.long)
        assertEquals("0.5", valid.getValue("steadyStateMeanBytesPerStep").jsonPrimitive.content)
        assertEquals(0L, valid.getValue("p50BytesPerStep").jsonPrimitive.long)
        assertEquals(1L, valid.getValue("p99BytesPerStep").jsonPrimitive.long)
    }

    @Test
    fun allocationMeterFollowsTheCallingThread() {
        val meter = MovementMicroProbe.AllocationMeter()
        val start = meter.read()
        val payload = ByteArray(65_536)
        val local = meter.delta(start, meter.read())
        java.lang.ref.Reference.reachabilityFence(payload)
        assertTrue(local >= 65_536)
        val deltas = LongArray(2)
        val worker = Thread {
            val before = meter.read()
            val other = ByteArray(4_194_304)
            deltas[1] = meter.delta(before, meter.read())
            java.lang.ref.Reference.reachabilityFence(other)
        }
        val before = meter.read()
        worker.start()
        worker.join()
        deltas[0] = meter.delta(before, meter.read())
        assertTrue(deltas[1] >= 4_194_304)
        assertTrue(deltas[0] in 0 until 4_194_304L)
        println("runnerLocal=$local runnerDuringWorker=${deltas[0]} worker=${deltas[1]}")
    }

    @Test
    fun probe_measures_arrivals_gate_throughput_step_latency_allocation_and_contact_sheet() {
        val repoRoot = Path.of(checkNotNull(System.getProperty("repo.root"))).toAbsolutePath().normalize()
        val tempOut = Files.createTempDirectory("movement-micro-probe-test-")
        try {
            val definitions = MovementMicroProbe.loadStandardDefinitions(repoRoot)
            val entry = checkNotNull(com.rustedwarfare.reforge.core.sim.ScenarioCatalog.byId("narrow-bridge-yield"))
            val report = MovementMicroProbe.runSceneProbe(
                entry = entry,
                definitions = definitions,
                outputDir = tempOut.resolve("narrow-bridge-yield"),
                stepsOverride = 260,
                renderSheets = true,
            )
            assertEquals("narrow-bridge-yield", report.getValue("sceneId").jsonPrimitive.content)
            assertEquals(260, report.getValue("steps").jsonPrimitive.int)
            assertEquals(2, report.getValue("totalMobileUnits").jsonPrimitive.int)
            val latency = report.getValue("stepLatencyMs").jsonObject
            assertTrue(latency.getValue("p50").jsonPrimitive.content.toDouble() >= 0.0)
            assertTrue(latency.getValue("p99").jsonPrimitive.content.toDouble() >= latency.getValue("p50").jsonPrimitive.content.toDouble())
            val alloc = report.getValue("heapAllocation").jsonObject
            assertTrue(alloc.getValue("totalSimBytes").jsonPrimitive.long >= 0L)
            val gates = report.getValue("gateThroughput").jsonArray
            assertEquals(2, gates.size)
            val sheetPath = Path.of(assertNotNull(report.getValue("contactSheet").jsonPrimitive.content))
            assertTrue(Files.isRegularFile(sheetPath) && Files.size(sheetPath) > 0L)
        } finally {
            Files.walk(tempOut).use { s -> s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }
}
