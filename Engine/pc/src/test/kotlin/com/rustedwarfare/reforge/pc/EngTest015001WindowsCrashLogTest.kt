package com.rustedwarfare.reforge.pc

import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EngTest015001WindowsCrashLogTest {
    @Test
    fun crash_log_directory_resolves_under_portable_userdata_or_localappdata() {
        val tmp = Files.createTempDirectory("p015-crash-dir-")
        try {
            Files.writeString(tmp.resolve(PcVisualAssetPaths.PORTABLE_MARKER_FILE), "portable\n")
            val portableLocal = PcVisualAssetPaths.effectiveLocalAppData(tmp, "C:/Users/example/AppData/Local", portableProperty = null)
            val portableDir = PcCrashLogger.crashLogDirectory(portableLocal, "C:/Users/example")
            assertEquals(tmp.resolve("userdata/RustedWarfare-Reforge").toAbsolutePath().normalize(), portableDir)

            val standardDir = PcCrashLogger.crashLogDirectory("D:/CustomLocalAppData", "C:/Users/example")
            assertEquals(Path.of("D:/CustomLocalAppData/RustedWarfare-Reforge").toAbsolutePath().normalize(), standardDir)
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun write_crash_report_persists_latest_and_timestamped_stacktrace_and_prunes_old_history() {
        val tmp = Files.createTempDirectory("p015-crash-write-")
        try {
            val baseInstant = Instant.parse("2026-12-05T03:30:00Z")
            var latestPath: Path? = null
            for (i in 0 until 13) {
                val clock = Clock.fixed(baseInstant.plusSeconds(i.toLong()), ZoneOffset.UTC)
                val cause = NoSuchElementException("Key 1 is missing in the map (case #$i)")
                latestPath = PcCrashLogger.writeCrashReport(
                    directory = tmp,
                    failure = IllegalStateException("Simulated desktop crash #$i", cause),
                    threadName = "LWJGL Application",
                    args = listOf("--mode", "sandbox"),
                    version = "v0.8.24",
                    clock = clock,
                )
            }
            val latest = assertNotNull(latestPath)
            assertEquals(tmp.resolve(PcCrashLogger.LATEST_FILE_NAME).toAbsolutePath().normalize(), latest)
            assertTrue(Files.isRegularFile(latest))
            val content = Files.readString(latest)
            assertTrue(content.contains("version=v0.8.24"))
            assertTrue(content.contains("thread=LWJGL Application"))
            assertTrue(content.contains("args=--mode sandbox"))
            assertTrue(content.contains("Simulated desktop crash #12"))
            assertTrue(content.contains("Key 1 is missing in the map (case #12)"))
            assertTrue(content.contains("EngTest015001WindowsCrashLogTest"))

            val historyLogs = Files.list(tmp).use { stream ->
                stream.filter { p ->
                    val name = p.fileName.toString()
                    name.startsWith("crash-") && name.endsWith(".log") && name != PcCrashLogger.LATEST_FILE_NAME
                }.toList()
            }
            assertEquals(10, historyLogs.size, "Crash log history should be bounded to 10 archived files")
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }
}
