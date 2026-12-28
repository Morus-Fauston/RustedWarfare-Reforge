package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path
import org.w3c.dom.Element

/** Build the graph even for broken files. No partially parsed unit may be instantiated. */
internal class NativeReachabilityIsolator(private val session: ContentPackReadSession) {
    private val byId = linkedMapOf<String, Path>()
    private val edges = linkedMapOf<String, MutableSet<String>>()
    private val roots = linkedSetOf<String>()
    fun entryPoints() = roots.toSet()
    private val active = mutableSetOf<String>()
    private val broken = mutableMapOf<Path, ContentError>()
    private val graphKeys = setOf("guiBuildUnit","addWaypoint_unitType", "convertTo", "whenBuilding_temporarilyConvertTo", "spawnUnits", "produceUnits",
        "unitsSpawnedOnDeath", "spawnUnit", "onCreateSpawnUnitOf", "attachments_addNewUnits",
        "addUnitsIntoTransport", "constructionTypes", "productionUnits", "initialUnit", "initialTypeId")
    private val seeds = setOf("commandcenter", "commandcentre", "builder", "buildership", "c_builder")

    private fun mapRoots(map: Path) {
        val xml = readXml(map) { session.readUtf8(it).text.toByteArray() }
        val groups = xml.getElementsByTagName("objectgroup")
        for (i in 0 until groups.length) {
            val group = groups.item(i) as Element
            if (!group.getAttribute("name").equals("unitObjects", true)) continue
            val props = group.getElementsByTagName("property")
            for (j in 0 until props.length) {
                val prop = props.item(j) as Element
                if (prop.getAttribute("name").lowercase() in setOf("unit", "customunit", "unittype"))
                    roots += prop.getAttribute("value").ifBlank { prop.textContent }.trim().lowercase()
            }
        }
    }

    // Recover only graph metadata after a malformed line or missing parent.
    // It can establish reachability, but cannot supply a loadable definition.
    private fun failedPreview(text: String): UnitSourceReader.EffectiveSections {
        var section = ""
        val rows = linkedMapOf<String, MutableMap<String, String>>()
        for (line in text.removePrefix("\uFEFF").lineSequence().map(String::trim)) {
            if (line.startsWith('[')) section = line.drop(1).substringBefore(']').trim()
            val separator = line.indexOfAny(charArrayOf('=', ':'))
            if (separator <= 0 || section != "core" && !section.startsWith("builtFrom_")) continue
            val key = line.take(separator).trim()
            val value = line.substring(separator + 1).trim()
            if (section == "core" && key.startsWith("builtFrom_") && key.endsWith("_name"))
                rows.getOrPut(key.removeSuffix("_name")) { linkedMapOf() }["name"] = value
            else rows.getOrPut(section) { linkedMapOf() }[key] = value
        }
        return UnitSourceReader.EffectiveSections(rows, mutableMapOf(), false, true)
    }

    private fun targets(raw: String): List<String> {
        val ids = mutableListOf<String>()
        var depth = 0
        var from = 0
        for (i in raw.indices) when (raw[i]) {
            '(' -> depth++
            ')' -> depth--
            ',' -> if (depth == 0) {
                ids += raw.substring(from, i)
                from = i + 1
            }
        }
        ids += raw.substring(from)
        return ids.map { it.substringBefore('(').substringBefore('*').trim() }
            .filterNot { it.isBlank() || it.equals("NONE", true) }
    }

    fun prepare(paths: List<Path>, maps: List<Path>): List<Path> {
        maps.forEach(::mapRoots)
        var reverseIndex = 0
        for (path in paths) {
            val text = session.readUtf8(path).text
            session.effective[path] = try {
                if (session.nativeIni.explicitlyAbstract(path, text)) continue
                ContentPackReadSession.withSession(session) { CoreUnitContentReader.preview(path, session) }
            } catch (failure: ContentReadException) {
                broken[path] = failure.error
                failedPreview(text)
            }
        }
        for ((path, data) in session.effective) {
            val core = data.values["core"].orEmpty()
            when (core["dont_load"]?.lowercase()) {
                "true" -> if (data.origins["core" to "dont_load"]?.path == path) continue
                "false", null -> Unit
                else -> broken[path] = ContentError(ContentErrorCode.MALFORMED_SYNTAX,
                    path.toString(), "core", "dont_load", reason = "Expected boolean")
            }
            if ("name" !in core && path in session.nativeParents) continue
            ContentPackReadSession.withSession(session) {
                IniExpressionEvaluator.expandAll(path, data.values, data.origins) { failure ->
                    broken.putIfAbsent(path, failure.error)
                }
            }
            val name = core["name"]
            val id = name ?: session.root.relativize(path).joinToString("/")
            val previous = byId.put(id,path)
            if (previous != null) {
                session.degrade(path, "core", "name", 1, "Later file replaces duplicate unit $id")
                // Old aliases still identify the same logical type after replacement.
                val old = session.effective.getValue(previous).values["core"]?.get("altNames")
                if (old != null) {
                    val aliases = targets(old) + targets(core["altNames"].orEmpty())
                    if (aliases.isNotEmpty()) data.values.getValue("core")["altNames"] = aliases.distinct().joinToString(",")
                }
            }
        }
        bindAliases()
        bindPrices()
        for ((id, path) in byId) {
            val rows = session.effective.getValue(path).values
            val core = rows["core"].orEmpty()
            val aliases = targets(core["overrideAndReplace"].orEmpty())
            val node = id.lowercase()
            if (core["name"] == null && (aliases.isNotEmpty() || "isPickableStartingUnit" in core))
                reject(ContentErrorCode.MISSING_REQUIRED_FIELD, path, "core", "name", reason = "Missing root identity")
            if (aliases.isNotEmpty()) {
                session.degrade(path, "core", "overrideAndReplace", 1, "Replaces $aliases")
                roots += node
            }
            if (core["onNewMapSpawn"]?.lowercase() !in setOf(null,"none")) roots += node
            if (core["isPickableStartingUnit"]?.lowercase() !in setOf(null, "false", "0") || node in seeds) roots += node
            for ((section, row) in rows.toList()) {
                if (section.startsWith("builtFrom_")) {
                    val builders = targets(row["name"].orEmpty())
                    val unsupported = row.keys.firstOrNull { it !in CanBuildSectionReader.fields }
                    if (unsupported == null && row["name"]?.trim().equals("NONE",true)) {
                        rows.remove(section)
                        continue
                    }
                    if (builders.isEmpty() || unsupported != null) {
                        broken[path] = ContentError(if (unsupported == null) ContentErrorCode.MISSING_REQUIRED_FIELD
                            else ContentErrorCode.UNSUPPORTED_FIELD, path.toString(), section, unsupported ?: "name",
                            reason = "Invalid reverse build declaration")
                    }
                    for (builder in builders) {
                        edges.getOrPut(builder.lowercase()) { linkedSetOf() } += node
                        val owner = byId[builder]
                        if (owner == null) {
                            val origin = session.effective.getValue(path).origins[section to "name"]
                            val source = origin?.path ?: path
                            val line = session.nativeIni.lineOf(source,origin?.section ?: section,origin?.field ?: "name")
                            session.externalBuilds.add(ReverseBuild(builder, id, source, row.toMap(),section,line))
                        } else if (unsupported == null) {
                            val destination = session.effective.getValue(owner)
                            var label: String
                            do {
                                label = "canBuild_@reverse_" + reverseIndex++
                            } while (label in destination.values)
                            val fields = row.toMutableMap().apply { put("name", id) }
                            destination.values[label] = fields
                            for (key in fields.keys) destination.origins[label to key] = UnitSourceReader.Origin(path, section, key)
                        }
                    }
                    rows.remove(section)
                    continue
                }
                if (section.startsWith("template_") || section.startsWith("comment_")) continue
                for ((key, value) in row) {
                    if (key !in graphKeys && !(section.startsWith("canBuild_") && key == "name")) continue
                    edges.getOrPut(node) { linkedSetOf() }.addAll(targets(value).map { it.lowercase() })
                }
            }
        }
        roots += seeds
        val todo = ArrayDeque(roots)
        while (todo.isNotEmpty()) {
            val node = todo.removeFirst()
            if (active.add(node)) todo.addAll(edges[node].orEmpty())
        }
        for ((id, path) in byId) if (id.lowercase() in active)
            broken[path]?.let { throw ContentReadException(it) }
        if (byId.isNotEmpty() && byId.values.all { it in broken })
            throw ContentReadException(broken.getValue(byId.values.first()))
        return byId.values.filterNot { it in broken }
    }

    private fun bindAliases() {
        val names = linkedMapOf<String,String>()
        val actual = byId.keys.mapTo(mutableSetOf()) { it.lowercase() }
        for ((id,path) in byId) {
            val core = session.effective.getValue(path).values["core"].orEmpty()
            if (core["isBuilding"]?.lowercase() in setOf("true","1")) session.buildingTypes.add(id)
            for (alias in targets(core["altNames"].orEmpty())) {
                if (alias.lowercase() in actual) {
                    if (!alias.equals(id,true)) session.degrade(path,"core","altNames",1,"Exact unit name takes precedence over $alias")
                    continue
                }
                val prior = names.putIfAbsent(alias.lowercase(),id)
                if (prior != null && prior != id) reject(ContentErrorCode.IDENTITY_CONFLICT,path,"core","altNames",
                    reason = "Duplicate alias $alias")
            }
        }
        for ((id,path) in byId) {
            val core = session.effective.getValue(path).values["core"].orEmpty()
            for (override in targets(core["overrideAndReplace"].orEmpty())) names[override.lowercase()] = id
        }
        for (id in byId.keys) names[id.lowercase()] = id
        val core = session.enabledCore
        if (core.isNotEmpty()) {
            val spellings = core.keys + CoreModCatalog.NATIVE_OVERRIDE_REPLACEMENTS.keys +
                CoreModCatalog.CANONICAL_ALIAS_GROUPS.flatten()
            for (alias in spellings) {
                val match = CoreModCatalog.resolveUnitId(alias,core) ?: continue
                names.putIfAbsent(alias.lowercase(),names[match.lowercase()] ?: match)
            }
            for (id in NativeInsectCatalog.names) {
                if (names.putIfAbsent(id.lowercase(),id) == null && id in NativeInsectCatalog.structures)
                    session.buildingTypes.add(id)
            }
            for ((id,unit) in core) if (unit.building != null && id !in byId) session.buildingTypes.add(id)
        }
        roots.addAll(seeds)
        roots.addAll(roots.mapNotNull { names[it]?.lowercase() })
        for (path in byId.values) for ((section,row) in session.effective.getValue(path).values) {
            for (key in row.keys) {
                if (key !in graphKeys && !(key == "name" &&
                    (section.startsWith("canBuild_") || section.startsWith("builtFrom_")))) continue
                row[key] = canonicalTargets(row.getValue(key),names)
            }
        }
    }

    private fun canonicalTargets(value: String, names: Map<String,String>): String {
        var level = 0
        var start = 0
        return buildString {
            for (i in 0..value.length) {
                val ch = value.getOrNull(i) ?: ','
                if (ch == '(') level++
                if (ch == ')') level--
                if (ch != ',' || level != 0) continue
                val part = value.substring(start,i)
                val id = part.substringBefore('(').substringBefore('*').trim()
                append(names[id.lowercase()]?.let { part.replaceFirst(id,it) } ?: part)
                if (i < value.length) append(',')
                start = i+1
            }
        }
    }

    private fun bindPrices() {
        val names = mutableSetOf<String>()
        for (file in byId.values) for (section in session.effective.getValue(file).values.keys) {
            when {
                section.startsWith("resource_") -> names += section.removePrefix("resource_")
                section.startsWith("global_resource_") -> names += section.removePrefix("global_resource_")
            }
        }
        for ((id, file) in byId) {
            val raw = session.effective.getValue(file).values["core"]?.get("price") ?: continue
            if (raw.toLongOrNull()?.let { it >= 0 } == true) continue
            try {
                val price = CanBuildSectionReader.cost(raw,true) { it in names }
                session.productionCosts[id] = price
            } catch (invalid: IllegalArgumentException) {
                broken.putIfAbsent(file, ContentError(ContentErrorCode.BAD_REFERENCE, file.toString(),
                    "core", "price", reason = invalid.message ?: "Invalid price"))
            }
        }
    }

    fun isolate(path: Path, error: ContentError): Boolean {
        val name = session.effective[path]?.values?.get("core")?.get("name")
        if (name?.lowercase() in active) {
            session.inspection?.let { scan ->
                val fields = session.nativeIni.unrecognized
                if (fields.firstOrNull() === error) for (item in fields) scan.record(item)
            }
            return false
        }
        broken[path] = error
        return true
    }

    fun finish(units: MutableMap<String, UnitDefinition>, files: MutableMap<String, Path>) {
        val removed = byId.filterValues { it in broken }.keys.mapTo(mutableSetOf()) { it.lowercase() }
        val weak = mutableMapOf<String, MutableSet<String>>()
        for ((from, outgoing) in edges) for (target in outgoing) weak.getOrPut(target) { linkedSetOf() } += from
        val todo = ArrayDeque(removed)
        while (todo.isNotEmpty()) {
            val id = todo.removeFirst()
            for (consumer in weak[id].orEmpty()) if (removed.add(consumer)) todo += consumer
        }
        for ((id, path) in byId) if (id.lowercase() in removed) {
            val error = broken[path]
            units.remove(id)
            files.remove(id)
            session.degrade(path, error?.section ?: "core", error?.field ?: "name", 1,
                "Isolated unreachable unit $id: ${error?.reason ?: "references an isolated unit"}")
        }
        if (session.productionCosts.isNotEmpty()) for (entry in units.entries)
            entry.setValue(entry.value.inheritCosts(units))
        session.externalBuilds.removeIf { it.product !in units }
        if (units.isEmpty() && broken.isNotEmpty()) throw ContentReadException(broken.values.first())
    }
}

internal data class ReverseBuild(val owner: String, val product: String, val source: Path, val fields: Map<String, String>,
    val section: String, val line: Int)
