package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path
import java.util.TreeSet

/** Operates only on already parsed immutable declarations; no file or renderer access. */
internal object ContentPackComposer {
    fun compose(packs: List<LoadedContentPack>, errorPath: Path, onFailure: ((ContentError) -> Unit)? = null): LoadedContentSet {
        if (packs.isEmpty()) reject(ContentErrorCode.MISSING_REQUIRED_FIELD, errorPath, field = "contentPacks", reason = "Select at least one package")
        val byId = linkedMapOf<String, LoadedContentPack>()
        for (pack in packs) {
            if (byId.putIfAbsent(pack.id, pack) != null)
                reject(ContentErrorCode.IDENTITY_CONFLICT, pack.manifest, field = "id", ref = pack.id, reason = "Duplicate package identity")
            for (dependency in pack.dependencies) if (packs.none { it.id == dependency })
                reject(ContentErrorCode.BAD_REFERENCE, pack.manifest, field = "dependencies", ref = dependency, reason = "Missing enabled local dependency")
        }
        for (pack in packs) for ((contentId, target) in pack.replacements) {
            val targetPack = byId[target.targetPackId]
            if (targetPack == null || target.targetContentId !in targetPack.units)
                reject(ContentErrorCode.BAD_REFERENCE, pack.manifest, field = "replacements", ref = contentId,
                    reason = "Target package ${target.targetPackId} does not declare ${target.targetContentId}")
        }
        NativeInsectCatalog.link(byId)
        val ordered = dependencyOrder(byId)
        if (ordered.size != packs.size) {
            val cyclic = (byId.keys - ordered.map { it.id }.toSet()).sorted()
            reject(ContentErrorCode.BAD_REFERENCE, byId.getValue(cyclic.first()).manifest, field = "dependencies",
                ref = cyclic.joinToString(), reason = "Cyclic enabled package dependencies")
        }
        val openings = ordered.filter { it.opening != null }
        if (openings.size > 1)
            reject(ContentErrorCode.IDENTITY_CONFLICT, openings[1].manifest, field = "opening",
                ref = openings.joinToString { it.id }, reason = "Enable a single package-owned opening")
        val units = linkedMapOf<String, UnitDefinition>()
        val provenance = linkedMapOf<String, ContentProvenance>()
        val sources = linkedMapOf<Path, ContentSourceIdentity>()
        val unitAliases = linkedMapOf<String, String>()
        for (pack in ordered) {
            for ((id, unit) in pack.units) {
                val previous = provenance[id]
                replacementError(pack, id, previous?.packageId)?.let { throw ContentReadException(it) }
                units[id] = unit
                val declared = if (pack.modInfo == null) null else unit.overrideAndReplace.firstOrNull {
                    CoreModCatalog.resolveUnitId(it, byId[CoreModCatalog.CORE_PACK_ID]?.units.orEmpty()) != null
                }
                val replaced = previous?.let { it.replacedPackageIds + it.packageId }
                    ?: if (declared != null) listOf(CoreModCatalog.CORE_PACK_ID) else emptyList()
                provenance[id] = ContentProvenance(pack.id, pack.unitFiles[id] ?: pack.manifest, replaced)
                for (alias in unit.overrideAndReplace) {
                    val trimmed = alias.trim()
                    if (trimmed.isNotEmpty()) {
                        unitAliases[trimmed] = id
                        unitAliases.putIfAbsent(trimmed.lowercase(), id)
                    }
                }
            }
            for (source in pack.sources) {
                val previous = sources.putIfAbsent(source.path, source)
                if (previous != null && previous != source)
                    reject(ContentErrorCode.BAD_REFERENCE, source.path, reason = "Package source changed between declarations")
            }
        }
        val actual = units.keys.mapTo(mutableSetOf()) { it.lowercase() }
        for ((id,unit) in units) for (alias in unit.rules?.construction?.aliases.orEmpty()) {
            if (alias.lowercase() in actual) continue
            val previous = unitAliases.putIfAbsent(alias.lowercase(),id)
            if (previous != null && previous != id) reject(ContentErrorCode.IDENTITY_CONFLICT,provenance.getValue(id).entryPath,
                reason = "Duplicate unit alias $alias")
        }
        val selected = isolateMissingTargets(ordered, units, provenance, unitAliases).map { pack ->
            if (pack.reverseBuilds.isEmpty()) return@map pack
            val session = ContentPackReadSession(pack.root).apply { nativeMod = true; packId = pack.id }
            for (build in pack.reverseBuilds) build.applyTo(units, unitAliases, session)
            if (session.degraded.isEmpty()) pack else pack.excluding(emptySet(), session.degraded.toList())
        }
        if (selected.any { it.modInfo != null }) for (entry in units.entries)
            entry.setValue(entry.value.inheritCosts(units))
        val sealedUnits = ContentSetValidator.validateCompositionAndSeal(units, provenance, byId, onFailure)
        return LoadedContentSet(selected, sealedUnits, provenance, sources.values.toList(), unitAliases)
    }

    fun dependencyOrder(byId: Map<String, LoadedContentPack>): List<LoadedContentPack> {
        val remaining = byId.mapValues { it.value.dependencies.size }.toMutableMap()
        val consumers = mutableMapOf<String, MutableList<String>>()
        for (pack in byId.values) for (dependency in pack.dependencies)
            consumers.getOrPut(dependency) { mutableListOf() }.add(pack.id)
        val coreFirst = byId.values.any { it.modInfo != null }
        val ready = TreeSet(compareBy<String> { coreFirst && it != CoreModCatalog.CORE_PACK_ID }.thenBy { it })
        ready.addAll(remaining.filterValues { it == 0 }.keys)
        val ordered = mutableListOf<LoadedContentPack>()
        while (ready.isNotEmpty()) {
            val id = ready.pollFirst()
            ordered += byId.getValue(id)
            for (consumer in consumers[id].orEmpty()) {
                val count = remaining.getValue(consumer) - 1
                remaining[consumer] = count
                if (count == 0) ready += consumer
            }
        }
        return ordered
    }

    fun replacementError(pack: LoadedContentPack, id: String, previous: String?): ContentError? {
        if (pack.modInfo != null && previous == CoreModCatalog.CORE_PACK_ID) return null
        val target = pack.replacements[id]
        if (previous != null && (target == null || target.targetPackId != previous || target.targetContentId != id)) {
            return ContentError(ContentErrorCode.IDENTITY_CONFLICT, pack.manifest.toString(), field = "replacements",
                objectRef = id, reason = "Duplicate unit must explicitly replace its current source package $previous")
        }
        if (target != null && previous == null) {
            return ContentError(ContentErrorCode.BAD_REFERENCE, pack.manifest.toString(), field = "replacements",
                objectRef = id, reason = "Replacement target is absent")
        }
        return null
    }
}
