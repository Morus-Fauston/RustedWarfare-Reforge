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
    val reachability = NativeReachabilityIsolator(session)
    private val root = session.root
    private val manifest = root.resolve("mod-info.txt")
    private val exclusive = "whenUsingUnitsFromThisMod_playExclusively"
    private val allowed = mapOf(
        "mod" to setOf("title", "description", "thumbnail", "minVersion", "tags"),
        "music" to setOf("sourceFolder", exclusive, "addToNormalPlaylist"),
        "maps" to setOf("sourceFolder", "includeMaps", "addExtraMapsForPath"),
    )
    private var tagsLine: Int? = null
    private val metadataNotes = mutableListOf<Pair<Int,String>>()
    private val values = mutableMapOf<Pair<String, String>, String>()
    private val files = sortedMapOf<String, Path>()
    var info: ModInfo? = null
        private set

    private fun invalid(section: String, key: String?, reason: String): Nothing =
        reject(ContentErrorCode.MALFORMED_SYNTAX, manifest, section, key, reason = reason)

    private val sections = mutableSetOf<String>()
    private fun parse(text: String) {
        var section = ""
        val prose = mutableListOf<String>()
        var hasVersion = false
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
                val description = values["mod" to "description"]
                if (section == "mod" && description != null && key !in allowed.getValue(section) &&
                    '=' !in key && (key.any(Char::isWhitespace) || key == "Artist") && !key.startsWith('[')) {
                    metadataNotes += index+1 to "description"
                    prose.add(line)
                } else if (key !in allowed[section].orEmpty() || ':' !in line ||
                    values.put(section to key, value) != null && key != "minVersion") {
                    invalid(section, key, "Unknown, duplicate or invalid field at line ${index + 1}")
                } else if (key == "minVersion" && hasVersion) {
                    metadataNotes += index+1 to "minVersion"
                } else if (key == "minVersion") hasVersion = true
            }
        }
        if (prose.isNotEmpty()) {
            val key = "mod" to "description"
            values[key] = values.getValue(key) + "\n" + prose.joinToString("\n")
        }
        if ("mod" !in sections) invalid("mod", null, "Missing mod section")
    }

    fun finish(units: MutableMap<String, UnitDefinition>, files: MutableMap<String, Path>,
        record: (ContentSourceIdentity) -> Unit) {
        reachability.finish(units, files)
        val labels = linkedMapOf<String,CustomResourceDefinition>()
        for (unit in units.toSortedMap().values) for ((name, entry) in unit.customSchema.global) {
            val previous = labels[name]
            if (previous != null) {
                if (previous.minimum != entry.minimum || previous.maximum != entry.maximum || previous.initial != entry.initial)
                    reject(ContentErrorCode.IDENTITY_CONFLICT, files.getValue(unit.id), "global_resource_$name",
                        reason = "Conflicting global_resource_$name bounds or initial value")
                if (previous.priority > entry.priority || previous.priority == entry.priority &&
                    (!previous.hidden || entry.hidden)) continue
            }
            labels[name] = entry
        }
        for ((id, unit) in units) {
            val original = unit.customSchema.global
            if (original.isEmpty()) continue
            val changed = original.filter { (key,value) -> labels[key] != value }
            if (changed.isEmpty()) continue
            for (name in changed.keys) session.degrade(files.getValue(id),"global_resource_$name","priority",1,
                "Shared resource display chosen by priority, visibility and unit ID. Balance rules match.")
            units[id] = unit.withGlobalLabels(original.mapValues { labels.getValue(it.key) })
        }
        session.sounds.identities.forEach(record)
        session.capturedTextIdentities().sortedBy { root.relativize(it.path).joinToString("/") }.forEach(record)
    }

    fun orderDiagnostics() {
        val issues = session.inspection?.issues ?: return
        val ordered = issues.sortedWith(compareBy({ it.file }, { it.line }))
        issues.clear()
        issues.addAll(ordered)
    }

    private fun flag(section: String, key: String, default: Boolean): Boolean =
        when (values[section to key]) {
            null -> default
            "true" -> true
            "false" -> false
            else -> invalid(section, key, "Expected boolean")
        }

    private fun folder(section: String, extension: String, fallback: String? = null): List<Path> {
        fun absent(): List<Path> {
            if (section in sections) session.degrade(manifest, section, "sourceFolder", 1, "No matching $extension files in declared folder")
            return emptyList()
        }
        val dir = values[section to "sourceFolder"] ?: fallback ?: return absent()
        if (dir.isBlank() || Regex("""(?i)(addExtraMapsForPath|includeMaps|whenUsingUnitsFromThisMod_playExclusively)\s*:""").containsMatchIn(dir))
            return absent()
        val folder = dir.removePrefix("/").removeSuffix("/")
        if (folder.split('/').any { it.isBlank() || it == "." || it == ".." || ':' in it || '\\' in it }) {
            invalid(section, "sourceFolder", "Expected package-relative directory")
        }
        val prefix = "$folder/"
        val entries = files.filterKeys { it.startsWith(prefix) && it.endsWith(extension, true) }.values.toList()
        if (entries.isEmpty()) return absent()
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
        val paths = mutableListOf<Path>()
        for ((name, path) in files) {
            if (!name.endsWith(".ini", true)) continue
            val source = session.readUtf8(path)
            capture(source.identity)
            paths.add(path)
        }

        val packageName = values["mod" to "title"] ?: if (text == null) root.fileName.toString()
            else files.keys.filter { it.endsWith(".ini", true) }.joinToString("\u0000")
        val title = values["mod" to "title"] ?: packageName.substringBefore('\u0000')
        val id = "mod:m" + contentSourceIdentity(manifest, packageName.lowercase().toByteArray()).sha256.take(24)
        session.packId = id
        for ((line, key) in metadataNotes) session.degrade(manifest,"mod",key,line,
            if (key == "description") "Included free text in the description" else "Using last declared minimum version")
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
        val maps = if ("maps" !in sections) Collections.unmodifiableList(files.filterKeys { it.endsWith(".tmx",true) }.values.toList())
            else if (flag("maps", "includeMaps", true) && includePath)
            folder("maps", ".tmx", if ("maps" to "includeMaps" in values || "maps" to "addExtraMapsForPath" in values) "maps" else null) else emptyList()
        for (map in maps) {
            val first = session.readUtf8(map).text.removePrefix("\uFEFF").trimStart()
            if (!first.startsWith('<')) reject(ContentErrorCode.MALFORMED_SYNTAX, map, "maps", "sourceFolder",
                reason = "Expected XML map text")
        }
        val tracks = folder("music", ".ogg")
        info = ModInfo(values["mod" to "description"], thumbnail, values["mod" to "minVersion"],
            maps, tracks, flag("music", exclusive, false), flag("music", "addToNormalPlaylist", true))
        val units = JsonArray()
        for (file in reachability.prepare(paths, maps))
            units.add(JsonObject().add("file", root.relativize(file).joinToString("/")))
        if (units.isEmpty) reject(ContentErrorCode.BAD_REFERENCE, root, field = "pack", reason = "No unit declarations")
        return JsonObject().add("format", "rw-reforge.content-pack.v2").add("id", id).add("name", title).add("units", units)
    }
}
