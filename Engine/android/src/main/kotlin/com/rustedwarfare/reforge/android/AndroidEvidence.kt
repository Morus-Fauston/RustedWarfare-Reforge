package com.rustedwarfare.reforge.android

import com.rustedwarfare.reforge.client.ClientEvidence
import com.rustedwarfare.reforge.client.DiagnosticLineOutput
import com.rustedwarfare.reforge.client.FixedDiagnosticRecord
import com.rustedwarfare.reforge.client.SynchronousDiagnosticWriter
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import java.io.File
import java.util.UUID

/**
 * App-owned diagnostic stream; disabled (`ClientEvidence.NONE`) in production launches and
 * buffered (`flushEachObservation = false`) by default in diagnostic runs (`ENG-P018-008`).
 */
class AndroidEvidence(
    parent: File,
    val flushEachObservation: Boolean = false,
) : ClientEvidence, AutoCloseable {
    val directory: File = File(parent, "run-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}")
    val logFile: File = File(directory, "client-diagnostic.jsonl")
    private val writer = run {
        check(directory.mkdirs()) { "Cannot create evidence directory: $directory" }
        logFile.bufferedWriter(Charsets.UTF_8, 64 * 1024)
    }
    private val diagnostics = SynchronousDiagnosticWriter(DiagnosticLineOutput(writer) { sequence, record ->
        val payload = AndroidKnowledgeEncoding.record(record.kind, record.values) +
            mapOf("kind" to record.kind, "sequence" to sequence, "timeMillis" to record.metadata["timeMillis"])
        encodeJsonRecord(payload)
    })
    private var closed = false

    @Synchronized override fun recordObservation(phase: String, observation: PlayerObservation, generation: Long?) {
        diagnostics.checkFailure()
        check(!closed) { "Evidence is closed" }
        diagnostics.record(
            FixedDiagnosticRecord.observation(
                phase,
                observation,
                generation,
                mapOf("timeMillis" to System.currentTimeMillis()),
            ),
            flushEachObservation,
        )
    }

    @Synchronized override fun record(kind: String, values: Map<String, Any?>) {
        diagnostics.checkFailure()
        check(!closed) { "Evidence is closed" }
        diagnostics.record(
            FixedDiagnosticRecord.capture(
                kind,
                values,
                mapOf("timeMillis" to System.currentTimeMillis()),
            ),
            true,
        )
    }

    @Synchronized fun flush() {
        diagnostics.checkFailure()
        check(!closed) { "Evidence is closed" }
        diagnostics.flush()
    }

    @Synchronized override fun close() {
        if (closed) { diagnostics.close(); return }
        var first: Throwable? = null
        try { record("evidence-completed", mapOf("status" to "normal")) }
        catch (error: Throwable) { first = error }
        finally {
            closed = true
            try { diagnostics.close() } catch (error: Throwable) {
                if (first == null) first = error else if (first !== error) first.addSuppressed(error)
            }
        }
        first?.let { throw it }
    }

    companion object {
        internal fun encodeJsonRecord(map: Map<*, *>): String = buildString(256) {
            appendJsonValue(this, map)
        }

        private fun appendJsonValue(out: StringBuilder, value: Any?) {
            when (value) {
                null -> out.append("null")
                is Boolean -> out.append(if (value) "true" else "false")
                is Int, is Long, is Short, is Byte -> out.append(value.toString())
                is Number -> {
                    val d = value.toDouble()
                    if (d.isFinite()) out.append(value.toString()) else out.append("null")
                }
                is CharSequence -> appendJsonString(out, value.toString())
                is Enum<*> -> appendJsonString(out, value.name)
                is Map<*, *> -> {
                    out.append('{')
                    var first = true
                    for ((k, v) in value.entries) {
                        val key = k?.toString() ?: continue
                        if (!first) out.append(',')
                        first = false
                        appendJsonString(out, key)
                        out.append(':')
                        appendJsonValue(out, v)
                    }
                    out.append('}')
                }
                is Iterable<*> -> {
                    out.append('[')
                    var first = true
                    for (elem in value) {
                        if (!first) out.append(',')
                        first = false
                        appendJsonValue(out, elem)
                    }
                    out.append(']')
                }
                is Array<*> -> {
                    out.append('[')
                    for (i in value.indices) {
                        if (i > 0) out.append(',')
                        appendJsonValue(out, value[i])
                    }
                    out.append(']')
                }
                else -> appendJsonString(out, value.toString())
            }
        }

        private fun appendJsonString(out: StringBuilder, text: String) {
            out.append('"')
            for (ch in text) {
                when (ch) {
                    '"' -> out.append("\\\"")
                    '\\' -> out.append("\\\\")
                    '\b' -> out.append("\\b")
                    '\u000C' -> out.append("\\f")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    else -> if (ch.code < 0x20 || Character.isSurrogate(ch)) {
                        out.append("\\u")
                        val hex = ch.code.toString(16).padStart(4, '0')
                        out.append(hex)
                    } else {
                        out.append(ch)
                    }
                }
            }
            out.append('"')
        }
    }
}
