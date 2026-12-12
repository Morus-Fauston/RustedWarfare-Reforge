package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.diagnostics.JsonlDiagnosticSink
import java.io.Writer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** Mechanical encoding delegated to shared [JsonlDiagnosticSink]; protocol fields stay with each writer. */
internal fun evidenceJson(value: Any?): String = JsonlDiagnosticSink.encodeJson(value)

/** Encode one value; flush, line boundaries and resource ownership remain with the output. */
internal fun writeEvidenceJson(value: Any?, output: Writer) = JsonlDiagnosticSink.writeJson(value, output)

internal fun evidenceSha256(path: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { stream ->
        val buffer = ByteArray(65536)
        while (true) { val count = stream.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
