package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path
import java.util.TreeSet

/** Operates only on already parsed immutable declarations; no file or renderer access. */
internal object ContentPackComposer {
    fun compose(packs: List<LoadedContentPack>, errorPath: Path): LoadedContentSet {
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
        val remaining = byId.mapValues { it.value.dependencies.size }.toMutableMap()
        val consumers = mutableMapOf<String, MutableList<String>>()
        for (pack in packs) for (dependency in pack.dependencies)
            consumers.getOrPut(dependency) { mutableListOf() }.add(pack.id)
        val ready = TreeSet(remaining.filterValues { it == 0 }.keys)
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
        if (ordered.size != packs.size) {
            val cyclic = remaining.filterValues { it > 0 }.keys.sorted()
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
                val target = pack.replacements[id]
                if (previous != null && (target == null || target.targetPackId != previous.packageId || target.targetContentId != id))
                    reject(ContentErrorCode.IDENTITY_CONFLICT, pack.manifest, field = "replacements", ref = id,
                        reason = "Duplicate unit must explicitly replace its current source package ${previous.packageId}")
                if (target != null && previous == null)
                    reject(ContentErrorCode.BAD_REFERENCE, pack.manifest, field = "replacements", ref = id, reason = "Replacement target is absent")
                units[id] = unit
                provenance[id] = ContentProvenance(pack.id, pack.unitFiles[id] ?: pack.manifest,
                    previous?.let { it.replacedPackageIds + it.packageId }.orEmpty())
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
        for ((id, unit) in units) {
            val source = provenance.getValue(id)
            fun bad(target: String, field: String, reason: String): Nothing = reject(ContentErrorCode.BAD_REFERENCE,
                source.entryPath, field = field, ref = target, reason = reason)
            ModularSpiderRules.missingReference(unit, units)?.let { reference ->
                val origins = byId.getValue(source.packageId).unitFieldOrigins[id].orEmpty()
                ContentPackReader.rejectMissingAttachmentReference(source.entryPath, origins, reference,
                    "Expected the referenced qualified attachment form in the final set")
            }
            unit.afterburn?.let { profile ->
                for ((field, form) in listOf("normalForm" to profile.normalForm, "boostedForm" to profile.boostedForm)) {
                    if (units[form]?.afterburn != profile) bad(form, field, "Afterburn forms must share the same profile")
                }
            }
            unit.customActions?.actions?.forEach { action ->
                action.targetTypeId?.let { target ->
                    if (units[target]?.customActions == null)
                        bad(target, "convertTo", "Conversion target must exist with its qualified action capability in the final set")
                }
                action.groundLaunch?.let { launch ->
                    if (units[launch.payloadUnitTypeId]?.let(ScoutBotRules::supports) != true)
                        bad(launch.payloadUnitTypeId, "spawnUnit", "Scout payload requires its qualified unit in the final set")
                }
            }
            if (RoleCompositionRules.usesRoles(unit) && !RoleCompositionRules.supports(unit, units))
                bad(id, "roles", "Expected complete supported unit roles and compatible conversion forms")
            unit.builder?.buildingTypeIds?.forEach { target ->
                val definition = units[target]
                if (definition?.let(unit::canConstruct) != true) bad(target, "constructionTypes", "Builder target must exist with construction metadata in the final set")
            }
            if (unit.className == "AuthoredBuilding") unit.upgrades?.let { profile ->
                val target = profile.actions.singleOrNull()?.targetTypeId
                if (target == null || units[target]?.let { AuthorFactoryRules.upgrade(unit, it) } != true)
                    bad(target.orEmpty(), "upgradeTo", "Author factory upgrade requires a complete compatible terminal factory target")
            }
            unit.production?.let { production -> production.unitTypeIds.forEach { target ->
                val product = units[target]
                if (product?.build == null) bad(target, "productionUnits", "Production target must exist with build metadata in the final set")
                if (unit.className == "NativeSeaFactoryFixture" && production.exitProfile == FactoryExitProfile.NATIVE_SEA &&
                    !NativeSeaFactoryProducts.accepts(unit.techLevel, product))
                    bad(target, "productionUnits", "Native sea products must qualify for the factory tier and move through water")
                if (production.exitProfile == FactoryExitProfile.CUSTOM_NAUTILUS && !NautilusRules.acceptsProduct(product))
                    bad(target, "productionUnits", "Nautilus requires the qualified product price, rate and capability")
                if (unit.className == "AuthoredBuilding" && (!AuthorFactoryRules.body(unit) ||
                        !AuthorFactoryRules.accepts(production.exitProfile, product)))
                    bad(target, "productionUnits", "Author factory foundation and product capabilities must match the selected existing exit")
                if (production.exitProfile == FactoryExitProfile.NATIVE_AIR &&
                    !BomberRules.supports(product) &&
                    (product.movement.type != MovementType.AIR ||
                        product.transport != TransportProfile.NATIVE_DROPSHIP &&
                        (product.rotor == null && product.amphibiousJet == null && product.combat?.projectile?.beam == null || product.combat == null)))
                    bad(target, "productionUnits", "Air factory targets require a supported native flight or air transport capability")
                if (production.exitProfile == FactoryExitProfile.CUSTOM_MECH &&
                    (target == "builder" && product.builder == null || target == "mechGun" && product.mech == null))
                    bad(target, "productionUnits", "Mech factory targets require the corresponding builder or two-legged mech capability")
            } }
        }
        val economic = units.values.filter { it.className == "AuthoredEconomicBuilding" }
        for (checkReturn in listOf(false, true)) for (unit in economic) {
            val invalid = AuthorEconomicRules.invalidAction(unit, units, checkReturn) ?: continue
            val reportedSource = provenance.getValue(invalid.sourceId)
            val section = invalid.key?.let { "action_$it" } ?: if (invalid.field == "actions") "actions" else "core"
            val origin = byId.getValue(reportedSource.packageId).unitFieldOrigins[invalid.sourceId]
                ?.get(section to invalid.field)
            val error = ContentError(ContentErrorCode.BAD_REFERENCE, reportedSource.entryPath.toString(), section,
                invalid.field, invalid.targetId, "Expected compatible resource-pool forms with valid paired conversion actions")
            throw ContentReadException(origin?.locate(error, "[$section].${invalid.field}") ?: error)
        }
        return LoadedContentSet(ordered, units, provenance, sources.values.toList(), unitAliases)
    }
}
