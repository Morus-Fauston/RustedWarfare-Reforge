package com.rustedwarfare.reforge.testing

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.util.HexFormat
import kotlinx.serialization.json.*
import kotlinx.serialization.json.encodeToStream

internal data class Verdict(
    val issue: String?, val observations: Int, val digest: String, val resourcesChecked: Boolean,
) {
    val passed get() = issue == null
}

/** A case owns the digest, five preceding observations and the failure trailer.
 * Hash after checking. No full trace, replay file or pre-serialized string is required. */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
internal class ScenarioStreamJudge(private val directory: Path, private val limit: Int = 16 * 1024 * 1024) {
    private val hash = MessageDigest.getInstance("SHA-256")
    private var bytes = 0L
    private val sink = object : java.io.OutputStream() {
        override fun write(b: Int) { hash.update(b.toByte()); bytes++ }
        override fun write(b: ByteArray, off: Int, len: Int) { hash.update(b, off, len); bytes += len }
    }
    private data class Entry(val row: JsonObject, val bytes: Long)
    private val rows = ArrayDeque<Entry>()
    private var observations = 0
    private var retained = 0L
    private var line = 0
    private var target = 0
    private var first: String? = null
    private val later = linkedSetOf<String>()
    private var next = false
    private var sealed = false
    var resourcesChecked = false

    fun accept(row: JsonObject, evaluate: () -> Unit) {
        line++
        val observation = row["kind"] == s("observation")
        val failed = first != null
        if (observation) observations++
        verify(evaluate)
        val start = bytes
        json.encodeToStream(JsonObject.serializer(), row, sink)
        sink.write(10)
        if (sealed) return
        if (failed && next && row["kind"] != s("event")) {
            sealed = true
            return
        }
        if (failed && observation) next = true
        val size = bytes - start
        rows.addLast(Entry(row, size))
        retained += size
        if (first == null && observation && observations > 5) {
            while (rows.first().row["kind"] != s("observation")) retained -= rows.removeFirst().bytes
            do { retained -= rows.removeFirst().bytes } while (rows.first().row["kind"] != s("observation"))
        }
        if (retained > limit) {
            fail(IllegalStateException("insufficient evidence: window exceeds $limit bytes"))
            rows.clear()
            sealed = true
        }
    }

    fun verify(check: () -> Unit) {
        try { check() } catch (e: Exception) { fail(e) }
    }

    fun fail(failure: Exception) {
        val message = failure.message ?: failure.javaClass.name
        val reason = if (message == "Check failed." || message == "Failed requirement.")
            "$message at ${failure.stackTrace.firstOrNull()}" else message
        if (first == null) {
            first = reason
            target = line
        } else if (reason != first && later.size < 8) later.add(reason)
    }

    fun finish(verify: () -> Unit): Verdict {
        this.verify(verify)
        val digest = HexFormat.of().formatHex(hash.digest())
        first?.let {
            val diagnostic = obj("line" to n(target), "mismatch" to s(it), "integrity" to later.takeIf { it.isNotEmpty() }?.joinToString("\n")?.let(::s),
                "sha256" to s(digest), "overBudget" to b(retained > limit), "context" to array(rows.map { it.row }))
            Files.createDirectories(directory)
            Files.writeString(directory.resolve("difference.json"), diagnostic.toString(), CREATE_NEW)
        }
        return Verdict(first?.let { "$it at $target ($directory)" }, observations, digest, resourcesChecked)
    }
}
