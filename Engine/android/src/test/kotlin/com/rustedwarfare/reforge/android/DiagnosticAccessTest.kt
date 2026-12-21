package com.rustedwarfare.reforge.android

import java.nio.file.Files
import kotlin.test.*

class DiagnosticAccessTest {
    @Test fun onlyManagedRegularZipIsReadable() {
        val root = Files.createTempDirectory("diagnostics-")
        val file = Files.createFile(root.resolve("diagnostics-0123456789abcdef0123456789abcdef.zip"))
        try {
            assertEquals(file, diagnosticFile(root, "/diagnostics-0123456789abcdef0123456789abcdef.zip", "r"))
            for (path in listOf("../diagnostics-0123456789abcdef0123456789abcdef.zip", "/../diagnostics-0123456789abcdef0123456789abcdef.zip", "/%2e%2e/diagnostics-0123456789abcdef0123456789abcdef.zip",
                "//diagnostics-0123456789abcdef0123456789abcdef.zip", "/other.zip", "/environment.json", "/diagnostics-0123456789abcdef0123456789abcdef.zip/..")) {
                assertFails { diagnosticFile(root, path, "r") }
            }
            for (mode in listOf("rw", "w", "rwt", "wa")) assertFails { diagnosticFile(root, "/diagnostics-0123456789abcdef0123456789abcdef.zip", mode) }
            Files.delete(file)
            assertFails { diagnosticFile(root, "/diagnostics-0123456789abcdef0123456789abcdef.zip", "r") }
        } finally {
            Files.deleteIfExists(file)
            Files.delete(root)
        }
    }

    @Test fun externalReceiptPairsOnlyWithRequestedRun() {
        val id = "a".repeat(32)
        assertFails { BenchmarkRun("../", "public", 60, 73, 6000) }
        assertFails { BenchmarkRun(id, "other", 60, 73, 6000) }
        assertFails { BenchmarkRun(id, "public", 360, 73, 6000) }
        assertFails { BenchmarkRun(id, "public", 60, 73, -1) }
        val run = BenchmarkRun(id, "public", 60, 73, 6000)
        val root = Files.createTempDirectory("receipt-")
        try {
            val input = Files.write(root.resolve("input.zip"), byteArrayOf(1, 2))
            run.publish(root, input)
            assertContentEquals(Files.readAllBytes(input), Files.readAllBytes(root.resolve("$id.zip")))
            assertTrue(String(Files.readAllBytes(root.resolve("$id.json"))).contains(id))
            assertFails { run.publish(root, input) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
