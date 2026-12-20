package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.diagnostics.JsonlDiagnosticSink
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** Mechanical encoding delegated to shared [JsonlDiagnosticSink]; protocol fields stay with each writer. */
internal fun evidenceJson(value: Any?): String = JsonlDiagnosticSink.encodeJson(value)

internal fun evidenceSha256(path: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { stream ->
        val buffer = ByteArray(65536)
        while (true) { val count = stream.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Resolve against the supplied process directory only. File reads belong to the writer's preparation. */
internal fun captureRuntimeIdentity(classpath: String, cwd: Path): List<Path> {
    require(cwd.isAbsolute) { "An absolute process directory is required" }
    return classpath.split(java.io.File.pathSeparator).map { cwd.resolve(it).normalize() }
}
