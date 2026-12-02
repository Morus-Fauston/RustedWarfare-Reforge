package com.rustedwarfare.reforge.android

import com.rustedwarfare.reforge.client.ClientEvidence
import com.rustedwarfare.reforge.client.JsonlDiagnosticSink
import com.rustedwarfare.reforge.client.SynchronousDiagnosticWriter
import com.rustedwarfare.reforge.client.record
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import java.io.File
import java.util.UUID

/**
 * App-owned diagnostic stream; disabled (`ClientEvidence.NONE`) in production launches and
 * buffered (`flushEachObservation = false`) by default in diagnostic runs (`ENG-P018-008` / `ENG-P023-004`).
 *
 * Shares [JsonlDiagnosticSink] with PC (`JsonlEvidence`) for identical JSONL serialization.
 */
class AndroidEvidence(
    parent: File,
    val flushEachObservation: Boolean = false,
) : ClientEvidence, AutoCloseable {
    val directory: File = File(parent, "run-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}")
    val logFile: File = File(directory, "client-diagnostic.jsonl")
    private val sink: JsonlDiagnosticSink = run {
        check(directory.mkdirs()) { "Cannot create evidence directory: $directory" }
        val bufferedWriter = logFile.bufferedWriter(Charsets.UTF_8, 64 * 1024)
        val output = JsonlDiagnosticSink.lineOutput(bufferedWriter) { sequence, record ->
            AndroidKnowledgeEncoding.record(record.kind, record.values) +
                mapOf("kind" to record.kind, "sequence" to sequence, "timeMillis" to record.metadata["timeMillis"])
        }
        JsonlDiagnosticSink(
            writer = SynchronousDiagnosticWriter(output),
            defaultCaptureFlush = { _, _ -> true },
            defaultObservationFlush = { _ -> flushEachObservation },
            observationMetadata = { mapOf("timeMillis" to System.currentTimeMillis()) },
            captureMetadata = { mapOf("timeMillis" to System.currentTimeMillis()) },
        )
    }
    private var closed = false

    @Synchronized override fun recordObservation(phase: String, observation: PlayerObservation, generation: Long?) {
        sink.checkFailure()
        check(!closed) { "Evidence is closed" }
        sink.recordObservation(phase, observation, generation)
    }

    @Synchronized override fun acceptRecord(kind: String, values: Map<String, Any?>) {
        sink.checkFailure()
        check(!closed) { "Evidence is closed" }
        sink.acceptRecord(kind, values)
    }

    @Synchronized fun flush() {
        sink.checkFailure()
        check(!closed) { "Evidence is closed" }
        sink.flush()
    }

    @Synchronized override fun close() {
        if (closed) { sink.close(); return }
        var first: Throwable? = null
        try { record("evidence-completed") { mapOf("status" to "normal") } }
        catch (error: Throwable) { first = error }
        finally {
            closed = true
            try { sink.close() } catch (error: Throwable) {
                if (first == null) first = error else if (first !== error) first.addSuppressed(error)
            }
        }
        first?.let { throw it }
    }

    companion object {
        internal fun encodeJsonRecord(map: Map<*, *>): String = JsonlDiagnosticSink.encodeJson(map)
    }
}
