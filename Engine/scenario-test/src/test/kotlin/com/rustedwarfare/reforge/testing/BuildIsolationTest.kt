package com.rustedwarfare.reforge.testing

import com.rustedwarfare.reforge.client.session.OfflineStepClock
import com.rustedwarfare.reforge.fixtures.hostFrame
import com.rustedwarfare.reforge.fixtures.simulationTick
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BuildIsolationTest {
    @Test fun workerUsesOnlyTheManagedRealDirectory() {
        val build = Path.of(System.getProperty("reforge.buildDir.scenario-test")).toRealPath()
        val task = System.getProperty("reforge.testTaskName")
        assertTrue(task in setOf("test", "ledgerTestFormats", "ledgerTestLong"))
        val expected = build.resolve("test-tmp").resolve(task)
        assertEquals(expected, expected.toRealPath())
        assertEquals(expected, Path.of(System.getProperty("java.io.tmpdir")).toRealPath())
        for (key in listOf("TEMP", "TMP", "TMPDIR")) {
            assertEquals(expected, Path.of(System.getenv(key)).toRealPath())
        }
        val scratch = Files.createTempDirectory("worker-")
        assertEquals(expected, scratch.parent)
        Files.writeString(scratch.resolve("marker"), "remove with this task")
        check(!java.lang.Boolean.getBoolean("verify.cleanup.failure")) { "Deliberate cleanup probe" }
    }

    @Test fun fixtureIdentityReachesTheWorker() {
        val repo = Path.of(System.getProperty("repo.root"))
        val inputs = repo.resolve("SimulationTest/public/inputs").toRealPath()
        assertEquals(inputs, Path.of(System.getProperty("public.fixtures.dir")).toRealPath())
        val selected = Path.of(System.getProperty("p001.inputs.dir")).toRealPath()
        assertTrue(Files.isRegularFile(selected.resolve("maps/p001-controlled.tmx")))
        if (System.getProperty("fixture.scope") == "PUBLIC") {
            val target = when (System.getProperty("fixture.suite")) {
                "platform-basics" -> "content-movement-knowledge/P001-移动沙盒输入"
                "content-three-formats" -> "three-format-tanks/ini"
                else -> error("Expected a known public fixture suite")
            }
            assertEquals(inputs.resolve(target), selected)
        }
        assertTrue(System.getProperty("fixture.digest").matches(Regex("[a-f0-9]{64}")))
    }

    @Test fun everyHostFrameUsesNewFixedSimulationSteps() {
        val ticks = hostFrame(OfflineStepClock.Rate.DOUBLE, 41)
        assertEquals(listOf(simulationTick(41), simulationTick(42)), ticks)
        assertEquals(listOf(1L), hostFrame(OfflineStepClock.Rate.NORMAL, 1).map { it.stepIndex })
    }
}
