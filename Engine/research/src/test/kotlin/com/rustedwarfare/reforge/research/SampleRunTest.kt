package com.rustedwarfare.reforge.research

import java.nio.file.Files
import org.hjson.JsonValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SampleRunTest {
    @Test
    fun planMatchesExecutedInputAndHookDelegates() {
        val root = Files.createTempDirectory("samples")
        fun run(configuration: String): String {
            val sample = SampleRun("open", configuration, 53, 12, 1)
            val plan = sample.describe()
            val dir = root.resolve(configuration)
            val result = sample.execute(dir)
            assertEquals(plan, result.manifest.matchInputs.single())
            assertEquals(configuration == "delegate", sample.calls > 0)
            assertFails { sample.execute(dir) }
            return result.runs.single().finalStateSha256
        }
        assertEquals(run("default"), run("delegate"))
        val other = SampleRun("open", "soft", 53, 12, 1).describe()["effective"].asObject()
        assertEquals(false, other["config"].asObject()["enableOrca"].asBoolean())
    }

    @Test
    fun defaultWorkerCannotRunHostSamples() {
        val request = """{"op":"sample","scene":"open","configuration":"default","round":0,"steps":1,"seed":1}"""
        ResearchWorkerDaemon().use { worker ->
            assertEquals(false, JsonValue.readJSON(worker.handleLine(request).first).asObject()["ok"].asBoolean())
        }
        ResearchWorkerDaemon(samples = SampleSession(null)).use { worker ->
            fun ok(line: String) = JsonValue.readJSON(worker.handleLine(line).first).asObject()["ok"].asBoolean()
            assertTrue(ok(request))
            assertEquals(false, ok(request.replace("1}", "1.5}")))
            assertEquals(false, ok(request.replace("1}", "1,\"output\":\"bad\"}")))
        }
    }

    @Test
    fun sampleBindsWorldSeedAndRound() {
        for (scene in listOf("open", "coast", "gates")) {
            fun input(seed: Int, round: Int) = SampleRun(scene, "default", seed, 2, round).describe()
            val base = input(11, 0)
            assertNotEquals(base["sceneSha256"], input(12, 0)["sceneSha256"])
            assertNotEquals(base["run"], input(11, 1)["run"])
            assertTrue(base["trace"].asBoolean())
        }
        assertFails { SampleRun("open", "other", 1, 1, 0).describe() }
        assertFails { SampleRun("other", "default", 1, 1, 0).describe() }
    }
}
