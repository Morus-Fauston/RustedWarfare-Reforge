package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.ClientEvidence
import com.rustedwarfare.reforge.client.JsonlDiagnosticSink
import com.rustedwarfare.reforge.client.SynchronousDiagnosticWriter
import com.rustedwarfare.reforge.client.record
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant

/** Local demo diagnostics, separate from original-game trajectory and performance acceptance. */
class DemoEvidence internal constructor(directory: Path, createWriter: (Path) -> java.io.BufferedWriter) : ClientEvidence, AutoCloseable {
    constructor(directory: Path) : this(directory, { Files.newBufferedWriter(it, StandardOpenOption.CREATE_NEW) })
    private val writer: java.io.BufferedWriter
    private val sink: JsonlDiagnosticSink

    init {
        Files.createDirectories(directory.parent)
        Files.createDirectory(directory)
        writer = createWriter(directory.resolve("demo.jsonl"))
        val output = JsonlDiagnosticSink.lineOutput(writer) { sequence, record ->
            mapOf("sequence" to sequence, "at" to record.metadata["at"], "kind" to record.kind) + record.values
        }
        sink = JsonlDiagnosticSink(
            writer = SynchronousDiagnosticWriter(output),
            defaultCaptureFlush = { _, _ -> true },
            captureMetadata = { mapOf("at" to Instant.now().toString()) },
        )
        try {
            record("manifest") {
                mapOf("format" to "reforge.windows-demo.v1", "mode" to "demo", "ticket" to "ENG-P002-006",
                    "java" to System.getProperty("java.version"),
                    "os" to System.getProperty("os.name"), "vision" to "circle-radius120-no-occlusion-memory",
                    "units" to 50, "stepsPerSecond" to 60, "coreDelta" to 1.0, "originalGameExecuted" to false,
                    "runtimeJars" to System.getProperty("java.class.path").split(java.io.File.pathSeparator).map { name ->
                        val path = Path.of(name)
                        if (!Files.isRegularFile(path)) return@map mapOf("path" to path.toAbsolutePath().toString(), "kind" to "directory-or-missing")
                        mapOf("path" to path.toAbsolutePath().toString(), "sha256" to evidenceSha256(path))
                    })
            }
        } catch (failure: Throwable) {
            preserveFailure(failure) { sink.close() }
            throw failure
        }
    }

    override fun acceptRecord(kind: String, values: Map<String, Any?>) {
        sink.acceptRecord(kind, values)
    }

    override fun close() = sink.close()
}
