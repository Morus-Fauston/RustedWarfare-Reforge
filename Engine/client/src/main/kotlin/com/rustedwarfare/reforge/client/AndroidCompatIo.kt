package com.rustedwarfare.reforge.client

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * Android API 26–35 compatible NIO / IO helpers.
 *
 * Android ART's `core-oj.jar` omits Java 11 `Files.readString` / `Files.writeString`
 * (even on Android 15 / API 35) and older API levels omit `InputStream.readNBytes` (API 33+)
 * and `Path.of` (API 34+). Client code shared by Android and Desktop must use these helpers
 * and `Paths.get(...)` instead.
 */
internal fun readUtf8Text(path: Path): String =
    Files.readAllBytes(path).toString(Charsets.UTF_8)

internal fun writeUtf8Text(path: Path, text: String): Path =
    Files.write(path, text.toByteArray(Charsets.UTF_8))

internal fun InputStream.readUpToBytes(maxBytes: Int): ByteArray {
    require(maxBytes >= 0) { "maxBytes must be non-negative: $maxBytes" }
    val out = ByteArrayOutputStream(minOf(maxBytes, 8192))
    val buf = ByteArray(minOf(maxOf(maxBytes, 1), 8192))
    var remaining = maxBytes
    while (remaining > 0) {
        val read = read(buf, 0, minOf(buf.size, remaining))
        if (read < 0) break
        out.write(buf, 0, read)
        remaining -= read
    }
    return out.toByteArray()
}
