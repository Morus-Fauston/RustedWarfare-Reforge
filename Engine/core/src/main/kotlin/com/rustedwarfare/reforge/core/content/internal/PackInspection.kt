package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path
import java.nio.file.Paths

/** Source text lives only for the current scan. Never reopen a failed or redirected path for diagnostics. */
internal class PackInspection(val input: Path) {
    var manifest = input
    var declaredId: String? = null
    var title: String? = null
    val id get() = declaredId ?: input.fileName?.toString().orEmpty()
    var dependencies: List<String> = emptyList()
    val orphanTargets = linkedMapOf<String, String>()
    val replacementRows = mutableMapOf<String, Int>()
    var pack: LoadedContentPack? = null
    val sources = mutableMapOf<Path, String>()
    val arraySections = mutableMapOf<Pair<Path, String>, String>()
    private val positions = mutableMapOf<Path, Map<String, Int>>()
    val errors = mutableListOf<ContentError>()

    fun locateFields(path: Path, parsed: org.hjson.JsonValue) {
        val text = sources[path] ?: return
        try {
            positions[path] = StructuredNumberLexemes.memberLines(text, parsed)
        } catch (_: IllegalArgumentException) {
            // An optional location must never decide whether a document is accepted.
        }
    }
    val issues = linkedSetOf<PackIssue>()

    fun record(error: ContentError, peer: String? = null) {
        errors += error
        val status = if (manifest.fileName?.toString() != LegacyRwModCompatibilityDelegate.MANIFEST && error.code.name.startsWith("UNSUPPORTED_")) PackSeverity.UNSUPPORTED else PackSeverity.ERROR
        val hint = when {
            error.field == "dependencies" -> "Enable the required packages and remove any dependency cycle."
            error.field?.startsWith("replacements") == true || (error.field == "name" && peer != null) -> "Depend on the current owner and explicitly replace the same unit ID."
            error.code == ContentErrorCode.BAD_REFERENCE -> "Check the referenced local path or declared ID."
            error.code == ContentErrorCode.IDENTITY_CONFLICT -> "Give each declaration a unique ID."
            status == PackSeverity.UNSUPPORTED -> "Remove this option or use a supported content format."
            else -> "Correct the declaration and reload the full selection."
        }
        val file = Paths.get(error.file)
        issues += PackIssue(status, error.code, id, relative(file), error.section, error.field,
            line(file, error), error.objectRef, peer, null, error.reason, hint)
    }

    fun missingDeclaration(unit: String, peer: String) {
        val field = "replacements[${replacementRows.getValue(unit)}].contentId"
        record(ContentError(ContentErrorCode.BAD_REFERENCE, manifest.toString(), field = field, objectRef = unit,
            reason = "Replacement content is not declared by this package"), peer)
    }

    fun problem(field: String, reason: String, peer: String? = null, ref: String? = peer) {
        val code = if (field == "dependencies") ContentErrorCode.BAD_REFERENCE else ContentErrorCode.IDENTITY_CONFLICT
        record(ContentError(code, manifest.toString(), field = field, objectRef = ref, reason = reason), peer)
    }

    fun skipped(peer: String? = null) {
        issues += PackIssue(PackSeverity.SKIPPED_DOWNSTREAM, null, id, relative(manifest), null,
            if (peer == null) "composition" else "dependencies", null, peer, peer, null,
            "Dependent checks were not run.", "Resolve the earlier diagnostics, then reload.")
    }

    fun replacement(unit: String, previous: String, winner: String) {
        val file = pack?.unitFiles?.get(unit) ?: manifest
        val location = ContentError(ContentErrorCode.IDENTITY_CONFLICT, file.toString(), "core", "name", unit, "")
        issues += PackIssue(PackSeverity.WARNING, null, id, relative(file), "core", "name", line(file, location),
            unit, previous, winner, "Explicit replacement hides the previous definition.",
            "Check that this is the intended source.")
    }

    private fun relative(path: Path): String {
        val root = manifest.parent
        return if (root != null && path.startsWith(root) && path != root) root.relativize(path).joinToString("/")
        else path.fileName?.toString() ?: "."
    }

    private fun line(path: Path, error: ContentError): Int? {
        val text = sources[path] ?: return null
        POSITION.find(error.reason)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        val field = error.field ?: return null
        positions[path]?.let { lines ->
            val section = error.section?.let { arraySections[path to it] ?: it }
            lines[listOfNotNull(section, field).joinToString(".")]?.let { return it }
            lines[field]?.let { return it }
        }
        val key = field.substringAfterLast('.').substringBefore('[')
        val keyPattern = Regex("""(?:^|[,{])\s*["']?${Regex.escape(key)}["']?\s*[:=]""")
        val lines = if (path.fileName.toString().endsWith(".ini", ignoreCase = true)) {
            text.lines().map { it.substringBefore('#') }
        } else text.lines()
        val matches = lines.indices.filter { keyPattern.containsMatchIn(lines[it]) }
        if (matches.size == 1) return matches.single() + 1
        val section = error.section ?: return null
        var active = false
        for ((index, raw) in lines.withIndex()) {
            val value = raw.trim()
            if (value.startsWith("[")) active = value.equals("[$section]", ignoreCase = true)
            if (active && index in matches) return index + 1
        }
        return null
    }

    companion object {
        private val POSITION = Regex("""(?:at line | at )(\d+)(?::|\b)""")
    }
}
