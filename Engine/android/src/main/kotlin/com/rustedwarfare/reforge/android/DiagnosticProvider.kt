package com.rustedwarfare.reforge.android

import android.content.*
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.rustedwarfare.reforge.client.BootstrapScreen.Environment
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

private val token = Regex("[a-f0-9]{32}")
private const val MAX_ENCODED_DIAGNOSTIC_SEGMENT_LEN = 1024
private val grantPrefixPattern = Regex("/([a-f0-9]{32})/([^/]{1,$MAX_ENCODED_DIAGNOSTIC_SEGMENT_LEN})")
private const val REPLAY_SHARE_SUFFIX = ".rwrereplay"
private const val CAM_SIDECAR_SUFFIX = ".cam.json"
private const val MAX_CAM_SIDECAR_BYTES = 4L * 1024L * 1024L
private const val MAX_SHARE_STEM_CHARS = 64
private const val MAX_ACCEPTED_SHARE_STEM_CHARS = 80
private val RESERVED_SHARE_WINDOWS_STEMS = setOf(
    "CON", "PRN", "AUX", "NUL",
    "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
    "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
)

private fun isUnencodedAsciiSegmentChar(ch: Char): Boolean =
    ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "_().-"

private fun isAllowedShareStemChar(ch: Char): Boolean =
    isUnencodedAsciiSegmentChar(ch) || ch == ' ' || ch == '+' ||
        (ch.code >= 0x80 && !ch.isISOControl() && Character.isLetterOrDigit(ch))

private fun isValidSharedStem(stem: String): Boolean {
    if (stem.isEmpty() || stem.length > MAX_ACCEPTED_SHARE_STEM_CHARS) return false
    if (stem.startsWith('.') || stem.endsWith('.') || stem.startsWith(' ') || stem.endsWith(' ')) return false
    if (stem.contains("..")) return false
    if (stem.uppercase(java.util.Locale.ROOT) in RESERVED_SHARE_WINDOWS_STEMS) return false
    return stem.all(::isAllowedShareStemChar)
}

private fun sanitizeSharedStem(rawName: String, suffix: String): String {
    val withoutSuffix = if (rawName.endsWith(suffix, ignoreCase = true)) {
        rawName.dropLast(suffix.length)
    } else {
        rawName
    }
    val sb = StringBuilder(withoutSuffix.length)
    var lastUnderscore = false
    for (ch in withoutSuffix) {
        if (isAllowedShareStemChar(ch)) {
            sb.append(ch)
            lastUnderscore = false
        } else if (!lastUnderscore) {
            sb.append('_')
            lastUnderscore = true
        }
    }
    var stem = sb.toString()
        .replace(Regex("[.]{2,}"), "_")
        .trim(' ', '.')
        .take(MAX_SHARE_STEM_CHARS)
        .trim(' ', '.')
        .ifBlank { "replay" }
    if (stem.uppercase(java.util.Locale.ROOT) in RESERVED_SHARE_WINDOWS_STEMS) {
        stem = "_$stem".take(MAX_SHARE_STEM_CHARS)
    }
    return stem
}

internal fun isReplayShareName(name: String): Boolean {
    if (!name.endsWith(REPLAY_SHARE_SUFFIX) || name.length > MAX_ACCEPTED_SHARE_STEM_CHARS + REPLAY_SHARE_SUFFIX.length) return false
    return isValidSharedStem(name.dropLast(REPLAY_SHARE_SUFFIX.length))
}

internal fun isCamSidecarShareName(name: String): Boolean {
    if (!name.endsWith(CAM_SIDECAR_SUFFIX) || name.length > MAX_ACCEPTED_SHARE_STEM_CHARS + CAM_SIDECAR_SUFFIX.length) return false
    return isValidSharedStem(name.dropLast(CAM_SIDECAR_SUFFIX.length))
}

internal fun sanitizeReplayShareName(rawName: String): String =
    "${sanitizeSharedStem(rawName, REPLAY_SHARE_SUFFIX)}$REPLAY_SHARE_SUFFIX"

internal fun sanitizeCamSidecarShareName(rawName: String): String =
    "${sanitizeSharedStem(rawName, CAM_SIDECAR_SUFFIX)}$CAM_SIDECAR_SUFFIX"

internal fun encodeDiagnosticPathSegment(name: String): String {
    val bytes = name.toByteArray(Charsets.UTF_8)
    val sb = StringBuilder(bytes.size * 3)
    for (b in bytes) {
        val u = b.toInt() and 0xFF
        val ch = u.toChar()
        when {
            u < 0x80 && isUnencodedAsciiSegmentChar(ch) -> sb.append(ch)
            u == 0x20 -> sb.append("%20")
            u == 0x2B -> sb.append("%2B")
            u >= 0x80 -> {
                sb.append('%')
                sb.append("0123456789ABCDEF"[u ushr 4])
                sb.append("0123456789ABCDEF"[u and 0x0F])
            }
            else -> throw IllegalArgumentException("Disallowed character in diagnostic share name: '$name'")
        }
    }
    return sb.toString()
}

private fun uppercaseHexNibble(ch: Char): Int = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'A'..'F' -> ch - 'A' + 10
    else -> -1
}

private fun decodeCanonicalDiagnosticSegment(segment: String): String? {
    if (segment.isEmpty() || segment.length > MAX_ENCODED_DIAGNOSTIC_SEGMENT_LEN) return null
    val out = ByteArrayOutputStream(segment.length)
    var i = 0
    while (i < segment.length) {
        val ch = segment[i]
        if (ch == '%') {
            if (i + 2 >= segment.length) return null
            val hi = uppercaseHexNibble(segment[i + 1])
            val lo = uppercaseHexNibble(segment[i + 2])
            if (hi < 0 || lo < 0) return null
            val byteVal = (hi shl 4) or lo
            if (byteVal < 0x80 && byteVal != 0x20 && byteVal != 0x2B) return null
            out.write(byteVal)
            i += 3
        } else if (isUnencodedAsciiSegmentChar(ch)) {
            out.write(ch.code)
            i += 1
        } else {
            return null
        }
    }
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return runCatching { decoder.decode(ByteBuffer.wrap(out.toByteArray())).toString() }.getOrNull()
}

internal fun diagnosticMimeType(fileName: String): String = when {
    isCamSidecarShareName(fileName) -> "application/json"
    isReplayShareName(fileName) -> "application/octet-stream"
    else -> "application/zip"
}

internal fun diagnosticFile(root: Path, encoded: String?, mode: String): Path {
    val grant = grantPrefixPattern.matchEntire(encoded.orEmpty()) ?: throw FileNotFoundException()
    val (id, segment) = grant.destructured
    val name = decodeCanonicalDiagnosticSegment(segment) ?: throw FileNotFoundException()
    val allowedName = Environment.isBundleName(name) || isReplayShareName(name) || isCamSidecarShareName(name)
    if (mode != "r" || !allowedName) throw FileNotFoundException()
    val folder = root.resolve(id)
    val file = folder.resolve(name)
    if (!Files.isDirectory(root, NOFOLLOW_LINKS) || !Files.isDirectory(folder, NOFOLLOW_LINKS) ||
        !Files.isRegularFile(file, NOFOLLOW_LINKS)) throw FileNotFoundException()
    return file
}

private fun Context.diagnosticRoot(): Path = filesDir.canonicalFile.toPath().resolve("diagnostics")

private fun stageIsolatedSingleFile(
    root: Path,
    source: Path,
    stagedName: String,
    categoryPredicate: (String) -> Boolean,
): Path {
    Files.createDirectories(root)
    val folder = Files.createDirectory(root.resolve(UUID.randomUUID().toString().replace("-", "")))
    val copy = folder.resolve(stagedName)
    try {
        Files.copy(source, copy, NOFOLLOW_LINKS)
    } catch (failure: Exception) {
        try {
            Files.deleteIfExists(copy)
            Files.deleteIfExists(folder)
        } catch (cleanup: Exception) {
            failure.addSuppressed(cleanup)
        }
        throw failure
    }
    Files.newDirectoryStream(root).use { items ->
        items.mapNotNull { old ->
            if (old == folder || !token.matches(old.fileName.toString()) ||
                !Files.isDirectory(old, NOFOLLOW_LINKS)) return@mapNotNull null
            val previous = Files.newDirectoryStream(old).use { it.singleOrNull() } ?: return@mapNotNull null
            previous.takeIf { categoryPredicate(it.fileName.toString()) && Files.isRegularFile(it, NOFOLLOW_LINKS) }
        }.sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }.drop(4).forEach { previous ->
            Files.deleteIfExists(previous)
            Files.deleteIfExists(previous.parent)
        }
    }
    return copy
}

internal fun stageReplayShare(root: Path, source: Path): Path {
    require(Files.isRegularFile(source, NOFOLLOW_LINKS))
    require(source.fileName.toString().endsWith(".rwrereplay", ignoreCase = true))
    val name = sanitizeReplayShareName(source.fileName.toString())
    require(isReplayShareName(name))
    return stageIsolatedSingleFile(root, source, name, ::isReplayShareName)
}

internal fun stageCamSidecarShare(root: Path, source: Path): Path {
    require(Files.isRegularFile(source, NOFOLLOW_LINKS))
    require(source.fileName.toString().endsWith(CAM_SIDECAR_SUFFIX, ignoreCase = true))
    require(Files.size(source) in 1L..MAX_CAM_SIDECAR_BYTES)
    val name = sanitizeCamSidecarShareName(source.fileName.toString())
    require(isCamSidecarShareName(name))
    return stageIsolatedSingleFile(root, source, name, ::isCamSidecarShareName)
}

internal fun stageShare(root: Path, source: Path): Path {
    val name = source.fileName.toString()
    require(source.parent == root && Environment.isBundleName(name))
    require(Files.isDirectory(root, NOFOLLOW_LINKS) && Files.isRegularFile(source, NOFOLLOW_LINKS))
    return stageIsolatedSingleFile(root, source, name, Environment::isBundleName)
}

private fun buildDiagnosticContentUri(packageName: String, stagedFile: Path): Uri {
    val tokenSegment = stagedFile.parent.fileName.toString()
    val encodedName = encodeDiagnosticPathSegment(stagedFile.fileName.toString())
    return Uri.parse("content://$packageName.diagnostics/$tokenSegment/$encodedName")
}

internal fun AndroidLauncher.shareZip(source: Path) {
    val copy = stageShare(diagnosticRoot(), source)
    val name = copy.fileName.toString()
    val uri = buildDiagnosticContentUri(packageName, copy)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/zip"
        clipData = ClipData.newRawUri(name, uri)
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runOnUiThread {
        if (!isFinishing && !isDestroyed) {
            runCatching { startActivity(Intent.createChooser(send, null)) }
                .onFailure { android.util.Log.w("diagnostics", "Share unavailable") }
        }
    }
}

internal fun AndroidLauncher.shareReplay(source: Path) {
    val copy = stageReplayShare(diagnosticRoot(), source)
    val name = copy.fileName.toString()
    val uri = buildDiagnosticContentUri(packageName, copy)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/octet-stream"
        clipData = ClipData.newRawUri(name, uri)
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runOnUiThread {
        if (!isFinishing && !isDestroyed) {
            runCatching { startActivity(Intent.createChooser(send, null)) }
                .onFailure { android.util.Log.w("replay", "Replay share unavailable") }
        }
    }
}

internal fun AndroidLauncher.shareCamSidecar(source: Path) {
    val copy = stageCamSidecarShare(diagnosticRoot(), source)
    val name = copy.fileName.toString()
    val uri = buildDiagnosticContentUri(packageName, copy)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/json"
        clipData = ClipData.newRawUri(name, uri)
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runOnUiThread {
        if (!isFinishing && !isDestroyed) {
            runCatching { startActivity(Intent.createChooser(send, null)) }
                .onFailure { android.util.Log.w("replay", "Director camera share unavailable") }
        }
    }
}

class DiagnosticProvider : ContentProvider() {
    override fun onCreate() = true

    private fun resolve(uri: Uri, mode: String = "r"): Path {
        val app = requireNotNull(context)
        if (uri.scheme != "content" || uri.encodedAuthority != "${app.packageName}.diagnostics" ||
            uri.encodedQuery != null || uri.encodedFragment != null) throw FileNotFoundException()
        return diagnosticFile(app.diagnosticRoot(), uri.encodedPath, mode)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(resolve(uri, mode).toFile(), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun getType(uri: Uri): String = diagnosticMimeType(resolve(uri).fileName.toString())

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor {
        val file = resolve(uri)
        val metadata = mapOf(OpenableColumns.DISPLAY_NAME to file.fileName.toString(), OpenableColumns.SIZE to Files.size(file))
        val columns = projection?.filter { it in metadata } ?: metadata.keys.toList()
        return MatrixCursor(columns.toTypedArray(), 1).apply { addRow(columns.map(metadata::get)) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
