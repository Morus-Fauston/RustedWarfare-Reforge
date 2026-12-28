package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path
import java.nio.file.Paths

/** Graph checks run for every independent component before sealing the complete selection. */
internal class PackAudit(paths: List<Path>) {
    private val scans = paths.map { PackInspection(it.toAbsolutePath().normalize()) }

    fun run(): PackReport {
        if (scans.isEmpty()) {
            val empty = PackInspection(Paths.get("."))
            empty.problem("contentPacks", "Select at least one package")
            return PackReport(emptyList(), null, empty.issues)
        }
        var core: Map<String,UnitDefinition> = emptyMap()
        for (scan in scans.sortedByDescending { ContentPackReader.authored(it.input) }) {
            when (val result = ContentLoader.inspectPack(scan,core)) {
                is ContentResult.Success -> {
                    scan.pack = result.value
                    if (result.value.id == CoreModCatalog.CORE_PACK_ID) core = result.value.units
                }
                is ContentResult.Failure -> {
                    if (result.error !in scan.errors) scan.record(result.error)
                    scan.skipped()
                }
            }
        }
        val unique = scans.filter { it.declaredId != null }.groupBy { it.id }
        val index = unique.mapValues { it.value.first() }
        for ((id, duplicates) in unique) if (duplicates.size > 1) {
            duplicates.forEach { it.problem("id", "Duplicate package ID", id) }
        }
        for (scan in scans) for (dep in scan.dependencies) {
            if (dep !in index) scan.problem("dependencies", "Missing enabled local dependency", dep)
        }
        val eligible = index.filterValues { it.errors.isEmpty() }.mapValues { it.value.pack!! }
        val ordered = ContentPackComposer.dependencyOrder(eligible)
        val ready = ordered.mapTo(mutableSetOf()) { it.id }
        for (scan in scans) {
            if (scan.id in ready) continue
            for (dep in scan.dependencies.filter { it in index && it !in ready }) {
                if (reaches(dep, scan.id, unique)) scan.problem("dependencies", "Cyclic enabled dependencies", dep)
                else scan.skipped(dep)
            }
            if (scan.errors.isNotEmpty()) scan.skipped()
        }
        for (scan in scans) for ((unit, peer) in scan.orphanTargets) scan.missingDeclaration(unit, peer)
        checkOverrides(ordered, index)
        if (scans.any { it.errors.isNotEmpty() }) {
            // References use the global winner map, including undeclared cross-package consumers.
            // Missing declarations could change any target. Never seal a partial selection.
            scans.filter { it.issues.none { issue -> issue.severity == PackSeverity.SKIPPED_DOWNSTREAM } }
                .forEach { it.skipped() }
            return report(null)
        }
        val failures = mutableListOf<ContentError>()
        val content = try {
            ContentPackComposer.compose(ordered, scans.first().manifest, failures::add)
        } catch (failure: ContentReadException) {
            if (failure.error !in failures) failures += failure.error
            null
        }
        if (content != null) {
            for (pack in content.packages) index.getValue(pack.id).issues.addAll(pack.degradation)
            val stable = content.verifyStable()
            if (stable is ContentResult.Failure) failures += stable.error
        }
        for (error in failures) {
            val file = Paths.get(error.file)
            val scan = scans.firstOrNull { file in it.sources || it.manifest == file }
                ?: scans.firstOrNull { it.pack?.sources?.any { source -> source.path == file } == true }
                ?: scans.first()
            scan.record(error)
            scan.skipped()
        }
        if (content == null || failures.isNotEmpty()) return report(null)
        for ((unit, origin) in content.provenance) {
            val chain = origin.replacedPackageIds + origin.packageId
            for ((previous, next) in chain.zipWithNext()) {
                index.getValue(next).replacement(unit, previous, origin.packageId)
            }
        }
        return report(content)
    }

    private fun report(content: LoadedContentSet?) =
        PackReport(scans.map { it.id }, content, scans.flatMap { it.issues },
            scans.associate { it.id to (it.title ?: it.id) })

    private fun reaches(start: String, target: String, index: Map<String, List<PackInspection>>): Boolean {
        val pending = ArrayDeque<String>()
        val seen = mutableSetOf<String>()
        pending.add(start)
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (id == target) return true
            if (seen.add(id)) for (scan in index[id].orEmpty()) pending.addAll(scan.dependencies)
        }
        return false
    }

    private fun checkOverrides(packs: List<LoadedContentPack>, index: Map<String, PackInspection>) {
        val owners = mutableMapOf<String, String>()
        var opening: String? = null
        val blocked = mutableSetOf<String>()
        for (pack in packs) {
            val scan = index.getValue(pack.id)
            val upstream = pack.dependencies.firstOrNull { it in blocked }
            if (upstream != null) {
                scan.skipped(upstream)
                blocked += pack.id
                continue
            }
            if (pack.opening != null && opening != null) scan.problem("opening", "Select one opening", opening)
            for (unit in pack.units.keys) {
                val previous = owners[unit]
                val target = pack.replacements[unit]
                val error = ContentPackComposer.replacementError(pack, unit, previous)
                if (error != null) {
                    val location = if (target == null) {
                        error.copy(file = pack.unitFiles.getValue(unit).toString(), section = "core", field = "name")
                    } else {
                        val row = scan.replacementRows.getValue(unit)
                        error.copy(field = "replacements[$row].targetPackId")
                    }
                    scan.record(location, previous ?: target?.targetPackId)
                }
            }
            if (scan.errors.isNotEmpty()) {
                blocked += pack.id
                scan.skipped()
            } else {
                if (pack.opening != null) opening = pack.id
                pack.units.keys.forEach { owners[it] = pack.id }
            }
        }
    }
}
