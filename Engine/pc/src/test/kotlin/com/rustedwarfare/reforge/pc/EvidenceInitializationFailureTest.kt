package com.rustedwarfare.reforge.pc

import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.io.BufferedWriter
import java.io.StringWriter
import java.io.IOException
import kotlin.test.*

class EvidenceInitializationFailureTest {
    @Test fun runtimeIdentityUsesTheSuppliedDirectoryWithoutReadingProcessProperties() {
        val cwd = java.nio.file.Path.of("").toAbsolutePath().resolve("alternate")
        assertEquals(listOf(cwd.resolve("client.jar")), captureRuntimeIdentity("sub/../client.jar", cwd))
        assertFailsWith<InvalidPathException> { captureRuntimeIdentity("\u0000", cwd) }
    }

    @Test fun failedWriterStopsReceivingFramesAndFailsTheCaptureAtCompletion() {
        val fault = IOException("full output")
        var calls = 0
        var reports = 0
        val sink = com.rustedwarfare.reforge.client.diagnostics.ClientEvidence { _, _ -> calls++; throw fault }
        val window = WindowEvidence(sink) { reports++; assertSame(fault, it) }
        window.record("frame") { emptyMap() }
        window.record("next-frame") { emptyMap() }
        assertFalse(window.capturesObservations)
        assertSame(fault, assertFailsWith<IOException> { window.checkFailure() })
        assertEquals(1, calls)
        assertEquals(1, reports)
    }

    @Test fun sandbox_manifest_failure_closes_its_owned_writer() {
        val root = Files.createTempDirectory("p004-init-failure-")
        val output = root.resolve("run")
        var closes = 0
        val secondary = IOException("close failure after manifest failure")
        val writer = object : BufferedWriter(StringWriter()) {
            override fun close() { closes++; super.close(); throw secondary }
        }
        val primary = assertFailsWith<InvalidPathException> {
            JsonlEvidence(output, "failed-init", root, "\u0000", root) { writer }
        }
        assertEquals(1, closes)
        assertSame(secondary, primary.suppressed.single())
    }
}
