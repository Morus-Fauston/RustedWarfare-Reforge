package com.rustedwarfare.reforge.android

import android.content.*
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import com.rustedwarfare.reforge.client.BootstrapScreen.Environment

private val token = Regex("[a-f0-9]{32}")
private val grantPath = Regex("/([a-f0-9]{32})/((?:[A-Za-z0-9_().-]|%20|%2B){1,100})")

internal fun diagnosticFile(root: Path, encoded: String?, mode: String): Path {
    val grant = grantPath.matchEntire(encoded.orEmpty()) ?: throw FileNotFoundException()
    val (id, segment) = grant.destructured
    val name = segment.replace("%20", " ").replace("%2B", "+")
    if (mode != "r" || !Environment.isBundleName(name)) throw FileNotFoundException()
    val folder = root.resolve(id)
    val file = folder.resolve(name)
    if (!Files.isDirectory(root, NOFOLLOW_LINKS) || !Files.isDirectory(folder, NOFOLLOW_LINKS) ||
        !Files.isRegularFile(file, NOFOLLOW_LINKS)) throw FileNotFoundException()
    return file
}

private fun Context.diagnosticRoot(): Path = filesDir.canonicalFile.toPath().resolve("diagnostics")

internal fun stageShare(root: Path, source: Path): Path {
    val name = source.fileName.toString()
    require(source.parent == root && Environment.isBundleName(name))
    require(Files.isDirectory(root, NOFOLLOW_LINKS) && Files.isRegularFile(source, NOFOLLOW_LINKS))
    // A past read grant must never see a newer export, even within the same second.
    val folder = Files.createDirectory(root.resolve(UUID.randomUUID().toString().replace("-", "")))
    val copy = folder.resolve(name)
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
            previous.takeIf { Environment.isBundleName(it.fileName.toString()) && Files.isRegularFile(it, NOFOLLOW_LINKS) }
        }.sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }.drop(4).forEach { previous ->
            Files.deleteIfExists(previous)
            Files.deleteIfExists(previous.parent)
        }
    }
    return copy
}

internal fun AndroidLauncher.shareZip(source: Path) {
    val copy = stageShare(diagnosticRoot(), source)
    val name = copy.fileName.toString()
    val uri = Uri.Builder().scheme("content").authority("$packageName.diagnostics")
        .appendPath(copy.parent.fileName.toString()).appendPath(name).build()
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

    override fun getType(uri: Uri): String {
        resolve(uri)
        return "application/zip"
    }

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
