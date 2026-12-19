package com.rustedwarfare.reforge.testing

import java.nio.file.Files
import kotlin.test.*

class DiagnosticRoundTripTest {
    @Test fun portableArchive() {
        val input = ScenarioMatrix.cases(false).single { it.id == "select-move-stop" }
        val dir = Files.createTempDirectory("format").resolve("run")
        val request = RunRequest(input.scenario, input.contract, dir, listOf("round-trip"))
        assertEquals(0, Runner.run(request).exitCode)
        val raw = dir.resolve("reforge/raw.jsonl")
        assertTrue(Files.size(raw) > 0)
        assertEquals(0, TraceFiles.compare(input.scenario, input.contract, dir).exitCode)
        Files.writeString(raw, "truncated")
        assertNotEquals(0, TraceFiles.compare(input.scenario, input.contract, dir).exitCode)
    }
}
