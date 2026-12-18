package com.rustedwarfare.reforge.testing

import java.nio.file.Files
import java.time.Duration
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile

/** Include short-lived files that a directory scan after teardown would miss. */
internal fun measureScenarioWrites(run: () -> Unit) {
    if (!java.lang.Boolean.getBoolean("scenario.measureWrites")) return run()
    Recording().use { recording ->
        recording.enable("jdk.FileWrite").withThreshold(Duration.ZERO).withoutStackTrace()
        recording.start()
        val sentinel = Files.createTempFile("witness", ".bin")
        Files.write(sentinel, byteArrayOf(42))
        run()
        recording.stop()
        val trace = Files.createTempFile("writes", ".jfr")
        recording.dump(trace)
        var witnessed = false
        var bytes = 0L
        RecordingFile(trace).use { file ->
            while (file.hasMoreEvents()) {
                val event = file.readEvent()
                if (event.eventType.name != "jdk.FileWrite") continue
                val path = event.getString("path") ?: continue
                val size = event.getLong("bytesWritten")
                if (path == sentinel.toString() && size == 1L) witnessed = true
                if (path.endsWith(".jsonl", ignoreCase = true)) bytes += size
            }
        }
        println("SCENARIO_WRITES jsonlBytes=$bytes witnessed=$witnessed")
        check(witnessed && bytes == 0L)
    }
}
