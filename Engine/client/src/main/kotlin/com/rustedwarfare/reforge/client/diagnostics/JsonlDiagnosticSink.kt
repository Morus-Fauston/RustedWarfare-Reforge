package com.rustedwarfare.reforge.client.diagnostics
import com.badlogic.gdx.utils.JsonWriter
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import java.io.BufferedWriter
import java.io.StringWriter
import java.io.Writer
import com.rustedwarfare.reforge.client.*

/**
 * Shared JSONL diagnostic sink and canonical JSON serializer for PC (`JsonlEvidence` / `DemoEvidence`)
 * and Android (`AndroidEvidence`) (`ENG-P023-004`).
 *
 * Eliminates duplicated platform-specific JSON string builders while preserving each platform's
 * envelope metadata, observation encoding hook, and synchronous vs bounded-async writer strategy.
 */
class JsonlDiagnosticSink(
    private val writer: DiagnosticWriter,
    private val defaultCaptureFlush: (kind: String, record: FixedDiagnosticRecord) -> Boolean = { _, _ -> true },
    private val defaultObservationFlush: (phase: String) -> Boolean = { phase -> phase != "step" },
    private val observationMetadata: () -> Map<String, Any?> = ::emptyMap,
    private val captureMetadata: () -> Map<String, Any?> = ::emptyMap,
) : ClientEvidence, AutoCloseable {

    override fun acceptRecord(kind: String, values: Map<String, Any?>) {
        writer.checkFailure()
        val fixed = FixedDiagnosticRecord.capture(kind, values, captureMetadata())
        writer.record(fixed, defaultCaptureFlush(kind, fixed))
    }

    override fun recordObservation(phase: String, observation: PlayerObservation, generation: Long?) {
        writer.checkFailure()
        val fixed = FixedDiagnosticRecord.observation(phase, observation, generation, observationMetadata())
        writer.record(fixed, defaultObservationFlush(phase))
    }

    fun checkFailure() {
        writer.checkFailure()
    }

    fun flush() {
        writer.flush()
    }

    override fun close() {
        writer.close()
    }

    companion object {
        /** Creates a [DiagnosticOutput] that writes one JSON object per line using [writeJson]. */
        fun lineOutput(
            bufferedWriter: BufferedWriter,
            envelope: (sequence: Long, record: FixedDiagnosticRecord) -> Map<String, Any?>,
        ): DiagnosticOutput = object : DiagnosticOutput {
            override fun write(sequence: Long, record: FixedDiagnosticRecord) {
                writeJson(envelope(sequence, record), bufferedWriter)
                bufferedWriter.newLine()
            }

            override fun flush() = bufferedWriter.flush()

            override fun close() = bufferedWriter.close()
        }

        /** Encodes [value] into a single-line JSON string without trailing newline. */
        fun encodeJson(value: Any?): String = StringWriter(256).also { writeJson(value, it) }.toString()

        /**
         * Streams [value] as strict JSON into [output] without owning flush, newline, or close.
         * Handles nested [Map], [Iterable], [Array], [Enum], and non-finite floating-point numbers (`null`).
         */
        fun writeJson(value: Any?, output: Writer) {
            val json = JsonWriter(output)
            json.setOutputType(JsonWriter.OutputType.json)
            fun writeItem(item: Any?) {
                when (item) {
                    null -> json.value(null)
                    is Map<*, *> -> {
                        json.`object`()
                        for ((rawKey, entry) in item.entries) {
                            val key = rawKey?.toString() ?: continue
                            json.name(key)
                            writeItem(entry)
                        }
                        json.pop()
                    }
                    is Iterable<*> -> {
                        json.array()
                        for (elem in item) writeItem(elem)
                        json.pop()
                    }
                    is Array<*> -> {
                        json.array()
                        for (i in item.indices) writeItem(item[i])
                        json.pop()
                    }
                    is Enum<*> -> json.value(item.name)
                    is Double -> json.value(if (item.isFinite()) item else null)
                    is Float -> json.value(if (item.isFinite()) item else null)
                    else -> json.value(item)
                }
            }
            writeItem(value)
        }
    }
}
