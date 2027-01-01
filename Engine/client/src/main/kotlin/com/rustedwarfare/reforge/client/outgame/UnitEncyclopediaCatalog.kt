package com.rustedwarfare.reforge.client.outgame

import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.session.ActionCatalogue
import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal enum class UnitDomain { ALL, LAND, SEA, AIR, BUILDING, OTHER }

internal fun unitWindow(size: Int, first: Int, rows: Int) =
    (first - 1).coerceAtLeast(0) until minOf(size, first + rows + 1)

internal class UnitHistory(private val catalog: UnitEncyclopediaCatalog, initial: UnitEntry?) {
    private data class Visit(val entry: UnitEntry, val firstRow: Int)
    private val stack = ArrayDeque<Visit>()
    var current = initial
        private set
    val hasPrevious get() = stack.isNotEmpty()

    fun visit(id: String, firstRow: Int = 0) {
        val next = catalog.entries[id] ?: return
        if (current === next) return
        current?.let { stack.addLast(Visit(it, firstRow)) }
        current = next
    }

    fun back(): Int? {
        val visit = stack.removeLastOrNull() ?: return null
        current = visit.entry
        return visit.firstRow
    }
}

internal class UnitEntry(
    val id: String,
    val title: String,
    val pack: String,
    val definition: UnitDefinition,
    val domain: UnitDomain,
    val hidden: Boolean,
    val price: String?,
    val searchable: String,
) {
    val links = linkedMapOf<String, MutableSet<String>>()
    fun link(kind: String, target: String) {
        if (target != id) links.getOrPut(kind) { linkedSetOf() }.add(target)
    }
}

internal class UnitEncyclopediaCatalog(val content: LoadedContentSet, language: UiLanguage) {
    val entries: Map<String, UnitEntry>

    init {
        val hints = DisplayHints(content)
        val aliases = content.unitAliases.entries.groupBy({ it.value }, { it.key })
        val names = ActionCatalogue(content.units)
        entries = content.units.mapValues { (id, unit) ->
            checkIndexing()
            val origin = content.provenance.getValue(id)
            val fields = hints.read(origin)
            val title = names.localizedTitle(id, language)
            val tags = unit.customSchema.tags + fields["core.tags"].orEmpty().split(',').map { it.trim() }
            val domain = when {
                unit.attachmentModule != null || unit.fixedUnderwaterTarget != null ||
                    tags.any { it.equals("experimental", true) } || unit.techLevel >= 3 -> UnitDomain.OTHER
                unit.building != null -> UnitDomain.BUILDING
                unit.effectiveSubmersible != null || unit.movement.type == MovementType.WATER -> UnitDomain.SEA
                unit.movement.type == MovementType.AIR -> UnitDomain.AIR
                unit.movement.type == MovementType.NONE -> UnitDomain.OTHER
                else -> UnitDomain.LAND
            }
            val text = listOf(title, id, fields["core.name"], fields["core.altNames"],
                aliases[id]?.joinToString(), tags.joinToString()).filterNotNull().joinToString("\n").lowercase()
            UnitEntry(id, title, origin.packageId, unit, domain, fields["core.showInEditor"].equals("false", true),
                fields["core.price"], text)
        }
        for ((id, entry) in entries) {
            checkIndexing()
            val def = entry.definition
            val products = def.production?.unitTypeIds.orEmpty() + def.builder?.buildingTypeIds.orEmpty() + def.buildOptions.keys
            fun link(type: String, raw: String) {
                val target = content.resolveUnitId(raw) ?: return
                entry.link(type, target)
                if (type == "build") entries[target]?.link("factory", id)
            }
            products.forEach { link("build", it) }
            def.attachmentLayout?.slots?.forEach { link("mount", it.initialTypeId) }
            val fields = hints.read(content.provenance.getValue(id))
            fields.filterKeys { it.endsWith(".convertTo") || it.endsWith(".whenBuilding_temporarilyConvertTo") }
                .values.forEach { link("transform", it) }
            def.upgrades?.actions?.forEach { link("transform", it.targetTypeId) }
            def.customActions?.actions?.forEach { it.targetTypeId?.let { target -> link("transform", target) } }
            for (raw in def.linkedAppearanceTypes()) {
                val target = content.resolveUnitId(raw) ?: continue
                if (entry.links.values.none { target in it }) entry.link("mount", target)
            }
        }
    }

    fun filter(pack: String? = null, domain: UnitDomain = UnitDomain.ALL, query: String = "", hidden: Boolean = false): List<UnitEntry> {
        val key = query.trim().lowercase()
        return entries.values.filter {
            (hidden || !it.hidden) && (pack == null || pack == it.pack) &&
                (domain == UnitDomain.ALL || it.domain == domain) && key in it.searchable
        }
    }
}

private fun checkIndexing() {
    if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
}

// Editor visibility is a discarded display switch. Read only presentation hints from
// the verified INI closure. Never use these strings to load more assets or change rules.
private class DisplayHints(content: LoadedContentSet) {
    private val sources = content.sources.associateBy { it.path.normalize() }
    private val roots = content.packages.associate { it.id to it.root }
    private val cache = mutableMapOf<Path, Map<String, String>>()
    private val digest = MessageDigest.getInstance("SHA-256")

    fun read(source: ContentProvenance): Map<String, String> {
        val path = source.entryPath.normalize()
        if (!path.fileName.toString().endsWith(".ini", true)) return emptyMap()
        val root = roots.getValue(source.packageId)
        val own = fields(path, root, 0)
        var dir = path.parent
        while (dir != null && dir.startsWith(root)) {
            val template = dir.resolve("all-units.template")
            if (template in sources) return own.toMutableMap().apply { merge(this, fields(template,root,0)) }
            dir = dir.parent
        }
        return own
    }

    private fun fields(path: Path, root: Path, depth: Int): Map<String, String> {
        cache[path]?.let { return it }
        val source = sources[path] ?: return emptyMap()
        if (depth > 32 || !path.startsWith(root)) return emptyMap()
        cache[path] = emptyMap()
        checkIndexing()
        val bytes = runCatching {
            if (Files.size(path) != source.bytes) return emptyMap()
            Files.readAllBytes(path)
        }.getOrNull() ?: return emptyMap()
        if (!digest.digest(bytes).contentEquals(ByteArray(32) { i ->
                source.sha256.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            })) return emptyMap()
        val values = mutableMapOf<String, String>()
        var section = ""
        val lines = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF").lineSequence().iterator()
        val quote = "\"\"\""
        while (lines.hasNext()) {
            checkIndexing()
            val line = lines.next().trim()
            if (line.isBlank() || line.startsWith('#') || line.startsWith("//") || line.startsWith("---")) continue
            if (line == quote) {
                while (lines.hasNext() && !lines.next().trimEnd().endsWith(quote)) checkIndexing()
                continue
            }
            if (line.startsWith('[')) {
                section = line.substringAfter('[').substringBefore(']').trim()
                continue
            }
            val pos = line.indexOfAny(separators)
            if (pos <= 0 || section.startsWith("comment_")) continue
            val key = line.take(pos).trim()
            if (key == "copyFrom" && section.isEmpty()) section = "core"
            var value = line.substring(pos+1).trim()
            if (value.startsWith(quote)) {
                val block = StringBuilder(value.drop(3))
                while (!block.endsWith(quote) && lines.hasNext()) block.append('\n').append(lines.next().trimEnd())
                value = block.dropLast(3).toString().trim()
            }
            if (section == "core" && key.startsWith("action_") && key.substringAfter("action_").substringBefore('_').toIntOrNull() != null &&
                (key.endsWith("_convertTo") || key.endsWith("_whenBuilding_temporarilyConvertTo"))) {
                val number = key.substringAfter("action_").substringBefore('_')
                values["action_$number." + key.substringAfter("action_" + number + "_")] = value
            }
            if (section == "core" && key in coreKeys || (section.startsWith("action_") || section.startsWith("hiddenAction_")) &&
                (key == "convertTo" || key == "whenBuilding_temporarilyConvertTo" || key == "@copyFrom_skipThisSection")) {
                values["$section.$key"] = value
            }
        }
        for (raw in values.remove("core.copyFrom")?.split(',').orEmpty().asReversed()) {
            val name = raw.trim()
            val parent = runCatching {
                if (name.startsWith("ROOT:")) root.resolve(name.removePrefix("ROOT:")) else path.resolveSibling(name)
            }.getOrNull() ?: continue
            merge(values,fields(parent.normalize(),root,depth+1))
        }
        cache[path] = values
        return values
    }

    private fun merge(target: MutableMap<String,String>, parent: Map<String,String>) {
        // A parent's own skip flag applies only to subsequent ancestors.
        val skipped = target.filter { (key,value) ->
            key.endsWith(".@copyFrom_skipThisSection") && value == "true"
        }.keys.mapTo(hashSetOf()) { it.substringBefore('.') }
        for ((key,value) in parent) {
            if (key.substringBefore('.') !in skipped) target.putIfAbsent(key,value)
        }
    }

    private val separators = charArrayOf(':','=','：')
    private val coreKeys = setOf("@copyFrom_skipThisSection", "copyFrom", "name", "tags", "altNames", "showInEditor", "price")
}
