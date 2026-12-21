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

private val sharedName = Regex("diagnostics-[a-f0-9]{32}[.]zip")

internal fun diagnosticFile(root: Path, encoded: String?, mode: String): Path {
    val name = encoded?.removePrefix("/") ?: throw FileNotFoundException()
    if (mode != "r" || encoded != "/$name" || !sharedName.matches(name)) throw FileNotFoundException()
    val file = root.resolve(name)
    if (!Files.isDirectory(root, NOFOLLOW_LINKS) || !Files.isRegularFile(file, NOFOLLOW_LINKS)) throw FileNotFoundException()
    return file
}

private fun Context.diagnosticRoot(): Path = filesDir.canonicalFile.toPath().resolve("diagnostics")

internal fun AndroidLauncher.shareZip(source: Path) {
    val root = diagnosticRoot()
    require(source == root.resolve("recent-diagnostics.zip") && Files.isRegularFile(source, NOFOLLOW_LINKS))
    // Never let a previous URI grant read a subsequent export.
    val name = "diagnostics-" + UUID.randomUUID().toString().replace("-", "") + ".zip"
    Files.copy(source, root.resolve(name))
    Files.newDirectoryStream(root).use { items ->
        items.filter { it.fileName.toString() != name && sharedName.matches(it.fileName.toString()) &&
            Files.isRegularFile(it, NOFOLLOW_LINKS) }
            .sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }
            .drop(4).forEach { Files.deleteIfExists(it) }
    }
    val uri = Uri.Builder().scheme("content").authority("$packageName.diagnostics").appendPath(name).build()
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
