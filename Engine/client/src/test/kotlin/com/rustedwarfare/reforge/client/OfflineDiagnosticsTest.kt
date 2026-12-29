package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.diagnostics.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import kotlin.test.*

class OfflineDiagnosticsTest {
    @TempDir lateinit var root: Path

    @Test fun keepsTodayAndSixPreviousCalendarDaysAcrossRollover() {
        var day = LocalDate.of(2026, 1, 1)
        val logs = Files.createDirectory(root.resolve("logs"))
        val unrelated = listOf("another.log", "reforge-2020-02-31.log", "reforge-2020-01-01.log.bak")
        unrelated.forEach { Files.writeString(logs.resolve(it), "keep") }
        val expired = Files.writeString(logs.resolve("reforge-2025-12-25.log"), "remove")
        val edge = Files.writeString(logs.resolve("reforge-2025-12-26.log"), "edge")
        RotatingAppLogWriter(root, { day }).use { log ->
            log.record("started")
            log.flush()
            assertFalse(Files.exists(expired))
            assertTrue(Files.exists(edge))
            day = day.plusDays(1)
            log.record("exception", IllegalStateException(System.getProperty("user.home") + "/file"))
            log.flush()
            assertFalse(Files.exists(edge))
            assertTrue(Files.readString(logs.resolve("reforge-2026-01-01.log")).contains("started"))
            val text = Files.readString(logs.resolve("reforge-2026-01-02.log"))
            assertContains(text, "IllegalStateException")
            assertContains(text, "OfflineDiagnosticsTest")
            assertFalse(System.getProperty("user.home") in text)
            assertFalse(System.getProperty("user.home") in log.tail())
        }
        unrelated.forEach { assertEquals("keep", Files.readString(logs.resolve(it))) }
    }

    @Test fun capPersistsAcrossWritersAndConcurrentSpam() {
        val day = LocalDate.of(2026, 6, 1)
        val path = Files.createDirectories(root.resolve("logs")).resolve("reforge-$day.log")
        val limit = 16L * 1024 * 1024
        java.io.RandomAccessFile(path.toFile(), "rw").use { it.setLength(limit - 128) }
        RotatingAppLogWriter(root, { day }).use { log ->
            List(4) { kotlin.concurrent.thread { repeat(1000) { log.record("超".repeat(64)) } } }.forEach(Thread::join)
        }
        val capped = Files.size(path)
        assertTrue(capped in (limit - 127)..limit)
        RotatingAppLogWriter(root, { day }).use { log -> repeat(20) { log.record("x") } }
        assertEquals(capped, Files.size(path))
        java.io.RandomAccessFile(path.toFile(), "r").use {
            it.seek(limit - 128)
            assertEquals("[daily log truncated]", it.readLine())
            assertNull(it.readLine())
        }
    }

    @Test fun summaryIsOfflineAndRedacted() {
        val text = OfflineDiagnosticSummaryBuilder.build(
            BootstrapScreen.Environment("OS Test", "Model X", "Chip Y"),
            listOf("reforge:base"), listOf("demo:units"), "PLAYABLE_DEGRADED", true,
            "failed ${System.getProperty("user.home")}/files",
        )
        for (part in listOf(ReforgeVersion.DISPLAY_VERSION, "OS Test", "Model X", "Chip Y", "demo:units",
            "reforge:base", "PLAYABLE_DEGRADED", "recovery=true", "failed")) assertContains(text, part)
        assertFalse(System.getProperty("user.home") in text)
    }
}
