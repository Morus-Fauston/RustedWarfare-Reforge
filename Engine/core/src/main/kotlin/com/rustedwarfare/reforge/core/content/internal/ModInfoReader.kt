package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Collections
import org.hjson.JsonArray
import org.hjson.JsonObject

/** Adapt native manifests to the same declaration and validation path as authored packs. */
internal class ModInfoReader(private val session: ContentPackReadSession) {
    private val root = session.root
    private val manifest = root.resolve("mod-info.txt")
    private val exclusive = "whenUsingUnitsFromThisMod_playExclusively"
    private val allowed = mapOf(
        "mod" to setOf("title", "description", "thumbnail", "minVersion", "tags"),
        "music" to setOf("sourceFolder", exclusive),
        "maps" to setOf("sourceFolder", "includeMaps", "addExtraMapsForPath"),
    )
    private var tagsLine: Int? = null
    private val values = mutableMapOf<Pair<String, String>, String>()
    private val files = sortedMapOf<String, Path>()
    var info: ModInfo? = null
        private set

    private fun invalid(section: String, key: String?, reason: String): Nothing =
        reject(ContentErrorCode.MALFORMED_SYNTAX, manifest, section, key, reason = reason)

    private fun parse(text: String) {
        var section = ""
        val sections = mutableSetOf<String>()
        text.removePrefix("\uFEFF").lineSequence().forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isBlank() || line.startsWith('#')) return@forEachIndexed
            if (line.startsWith('[') && line.endsWith(']')) {
                section = line.drop(1).dropLast(1).trim()
                if (section !in allowed || !sections.add(section)) invalid(section, null, "Invalid section at line ${index + 1}")
            } else {
                val key = line.substringBefore(':').trim()
                if (section == "mod" && key == "tags") tagsLine = index + 1
                val value = line.substringAfter(':', "").trim()
                if (key !in allowed[section].orEmpty() || ':' !in line || values.put(section to key, value) != null)
                    invalid(section, key, "Unknown, duplicate or invalid field at line ${index + 1}")
            }
        }
        if ("mod" !in sections) invalid("mod", null, "Missing mod section")
    }

    private fun flag(section: String, key: String, default: Boolean): Boolean =
        when (values[section to key]) {
            null -> default
            "true" -> true
            "false" -> false
            else -> invalid(section, key, "Expected boolean")
        }

    private fun folder(section: String, extension: String, fallback: String? = null): List<Path> {
        val dir = values[section to "sourceFolder"] ?: fallback ?: return emptyList()
        val folder = dir.removePrefix("/").removeSuffix("/")
        if (folder.split('/').any { it.isBlank() || it == "." || it == ".." || ':' in it || '\\' in it }) {
            invalid(section, "sourceFolder", "Expected package-relative directory")
        }
        val prefix = "$folder/"
        val entries = files.filterKeys { it.startsWith(prefix) && it.endsWith(extension, true) }.values.toList()
        if (entries.isEmpty()) invalid(section, "sourceFolder", "No matching $extension files in declared folder")
        return Collections.unmodifiableList(entries)
    }

    fun read(text: String?, capture: (ContentSourceIdentity) -> Unit): JsonObject {
        if (text != null) parse(text)
        var bytes = 0L
        Files.walk(root, 25).use { stream ->
            val paths = stream.iterator()
            while (paths.hasNext()) {
                val path = paths.next()
                if (Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath() == path) continue
                session.requireOrdinary(path)
                bytes += Files.size(path)
                if (files.size >= ManagedArchive.MOD_MAX_ENTRIES || bytes > ManagedArchive.MOD_MAX_BYTES)
                    invalid("mod", null, "Content directory exceeds package quota")
                files[root.relativize(path).joinToString("/")] = path
            }
        }
        session.nativeMod = true
        val units = JsonArray()
        for ((name, path) in files) {
            when (name.substringAfterLast('.').lowercase()) {
                "png", "jpg", "jpeg" -> {
                    try {
                        capture(session.readPng(path, allowRgb = true).identity)
                    } catch (failure: IllegalArgumentException) {
                        reject(ContentErrorCode.MALFORMED_SYNTAX, path, "graphics", "image", reason = "Invalid image: ${failure.message}")
                    }
                    continue
                }
                "ini" -> Unit
                else -> continue
            }
            val source = session.readUtf8(path)
            capture(source.identity)
            if (!template(source.text)) units.add(JsonObject().add("file", name))
        }
        if (units.isEmpty) reject(ContentErrorCode.BAD_REFERENCE, root, field = "pack", reason = "No unit declarations")
        val packageName = values["mod" to "title"] ?: if (text == null) root.fileName.toString()
            else files.keys.filter { it.endsWith(".ini", true) }.joinToString("\u0000")
        val title = values["mod" to "title"] ?: packageName.substringBefore('\u0000')
        val id = "mod:m" + contentSourceIdentity(manifest, packageName.lowercase().toByteArray()).sha256.take(24)
        session.packId = id
        tagsLine?.let { session.degrade(manifest, "mod", "tags", it, "Optional catalog tags are not indexed") }
        val thumbnail = values["mod" to "thumbnail"]?.let { name ->
            val image = files[name] ?: invalid("mod", "thumbnail", "Missing thumbnail")
            try {
                capture(session.readPng(image, allowRgb = true).identity)
            } catch (bad: IllegalArgumentException) {
                invalid("mod", "thumbnail", "Invalid thumbnail: ${bad.message}")
            }
            image
        }
        val includePath = flag("maps", "addExtraMapsForPath", true)
        val maps = if (flag("maps", "includeMaps", true) && includePath)
            folder("maps", ".tmx", if ("maps" to "includeMaps" in values || "maps" to "addExtraMapsForPath" in values) "maps" else null) else emptyList()
        for (map in maps) {
            val first = session.readUtf8(map).text.removePrefix("\uFEFF").trimStart()
            if (!first.startsWith('<')) reject(ContentErrorCode.MALFORMED_SYNTAX, map, "maps", "sourceFolder",
                reason = "Expected XML map text")
        }
        val tracks = folder("music", ".ogg")
        info = ModInfo(values["mod" to "description"], thumbnail, values["mod" to "minVersion"],
            maps, tracks, flag("music", exclusive, false))
        return JsonObject().add("format", "rw-reforge.content-pack.v2").add("id", id).add("name", title).add("units", units)
    }

    private fun template(text: String): Boolean {
        var core = false
        for (raw in text.removePrefix("\uFEFF").lineSequence()) {
            val line = raw.trim()
            if (line.startsWith('[')) core = line == "[core]"
            if (core && line.substringBefore(':').trim() == "dont_load") return line.substringAfter(':').trim() == "true"
        }
        return false
    }
}
