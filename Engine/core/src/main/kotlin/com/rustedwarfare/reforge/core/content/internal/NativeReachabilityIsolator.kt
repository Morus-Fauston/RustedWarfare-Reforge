package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path
import org.w3c.dom.Element

/** Work on effective declarations before validating the individual unit payloads.
 * A package without any identifiable entry point is open to external consumers:
 * in that case keep the strict admission rule for every candidate.
 */
internal class NativeReachabilityIsolator(private val session: ContentPackReadSession) {
    private val byId = linkedMapOf<String, Path>()
    private val edges = linkedMapOf<String, MutableSet<String>>()
    private val roots = linkedSetOf<String>()
    private val active = mutableSetOf<String>()
    private val broken = mutableMapOf<Path, ContentError>()
    private val graphKeys = setOf("convertTo", "whenBuilding_temporarilyConvertTo", "spawnUnits", "produceUnits",
        "unitsSpawnedOnDeath", "spawnUnit", "onCreateSpawnUnitOf", "attachments_addNewUnits",
        "addUnitsIntoTransport", "constructionTypes", "productionUnits", "initialUnit", "initialTypeId")
    private val seeds = setOf("commandcenter", "commandcentre", "builder", "buildership", "c_builder")

    private fun mapRoots(map: Path) {
        val xml = readXml(map) { session.readUtf8(it).text.toByteArray() }
        val props = xml.getElementsByTagName("property")
        for (i in 0 until props.length) {
            val prop = props.item(i) as Element
            if (prop.getAttribute("name").lowercase() in setOf("unit", "customunit", "unittype"))
                roots += prop.getAttribute("value").ifBlank { prop.textContent }.trim().lowercase()
        }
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
        val base = (ContentLoader.loadBuiltInCorePack() as? ContentResult.Success)?.value?.units.orEmpty()
        val coreNames = base.keys.mapTo(mutableSetOf()) { it.lowercase() }
        var reverseIndex = 0
        for (path in paths) {
            if (session.nativeIni.explicitlyAbstract(path, session.readUtf8(path).text)) continue
            val data = ContentPackReadSession.withSession(session) { CoreUnitContentReader.preview(path, session) }
            session.effective[path] = data
        }
        for ((path, data) in session.effective) {
            val core = data.values["core"].orEmpty()
            when (core["dont_load"]?.lowercase()) {
                "true" -> continue
                "false", null -> Unit
                else -> reject(ContentErrorCode.MALFORMED_SYNTAX, path, "core", "dont_load", reason = "Expected boolean")
            }
            if ("name" !in core && path in session.nativeParents) continue
            ContentPackReadSession.withSession(session) {
                IniExpressionEvaluator.expandAll(path, data.values, data.origins)
            }
            val name = core["name"]
            val id = name ?: session.root.relativize(path).joinToString("/")
            if (byId.put(id, path) != null)
                session.degrade(path, "core", "name", 1, "Later file replaces duplicate unit $id")
        }
        for ((id, path) in byId) {
            val rows = session.effective.getValue(path).values
            val core = rows["core"].orEmpty()
            val aliases = targets(core["overrideAndReplace"].orEmpty())
            val node = id.lowercase()
            if (node in coreNames) roots += node
            if (core["name"] == null && (aliases.isNotEmpty() || "isPickableStartingUnit" in core))
                reject(ContentErrorCode.MISSING_REQUIRED_FIELD, path, "core", "name", reason = "Missing root identity")
            if (aliases.isNotEmpty()) {
                session.degrade(path, "core", "overrideAndReplace", 1, "Replaces $aliases")
                roots += node
            }
            if (core["isPickableStartingUnit"]?.lowercase() !in setOf(null, "false") || node in seeds) roots += node
            for ((section, row) in rows.toList()) {
                if (section.startsWith("builtFrom_")) {
                    val builders = targets(row["name"].orEmpty())
                    val unsupported = row.keys.firstOrNull { it !in CanBuildSectionReader.fields }
                    if (builders.isEmpty() || unsupported != null) {
                        broken[path] = ContentError(if (unsupported == null) ContentErrorCode.MISSING_REQUIRED_FIELD
                            else ContentErrorCode.UNSUPPORTED_FIELD, path.toString(), section, unsupported ?: "name",
                            reason = "Invalid reverse build declaration")
                    }
                    for (builder in builders) {
                        edges.getOrPut(builder.lowercase()) { linkedSetOf() } += node
                        val owner = byId[builder]
                        if (owner == null) {
                            roots += node
                            session.externalBuilds.add(ReverseBuild(builder, id, path, row.toMap()))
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
                for ((key, value) in row) {
                    if (key !in graphKeys && !(section.startsWith("canBuild_") && key == "name")) continue
                    edges.getOrPut(node) { linkedSetOf() }.addAll(targets(value).map { it.lowercase() })
                }
            }
        }
        val todo = ArrayDeque(roots)
        while (todo.isNotEmpty()) {
            val node = todo.removeFirst()
            if (active.add(node)) todo.addAll(edges[node].orEmpty())
        }
        for ((id, path) in byId) if (roots.isEmpty() || id.lowercase() in active)
            broken[path]?.let { throw ContentReadException(it) }
        return byId.values.toList()
    }

    fun isolate(path: Path, error: ContentError): Boolean {
        val name = session.effective[path]?.values?.get("core")?.get("name")
        if (roots.isEmpty() || name?.lowercase() in active) return false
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
        session.externalBuilds.removeIf { it.product !in units }
        if (units.isEmpty() && broken.isNotEmpty()) throw ContentReadException(broken.values.first())
    }
}

internal data class ReverseBuild(val owner: String, val product: String, val source: Path, val fields: Map<String, String>)
