package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.content.internal.ContentPackReader
import java.math.BigInteger
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import java.util.function.BiFunction
import java.util.function.Function

/** Result of checking `linkDelayWithTurret` existence and acyclicity across a unit's mounts. */
internal sealed interface WeaponDelayLinkIssue {
    data class UnknownTarget(val weaponName: String, val targetName: String) : WeaponDelayLinkIssue
    data class CyclicLink(val weaponName: String, val firstLink: String) : WeaponDelayLinkIssue
}

/**
 * Single authoritative deep module for cross-unit directed-graph closure & anti-arbitrage
 * validation (ENG-P021-002 / ADR-017).
 *
 * Centralizes rules previously duplicated across `CoreUnitContentReader`, `ContentPackComposer`,
 * `ScenarioValidation`, and `UpgradeRules`:
 * 1. `linkDelayWithTurret` reference existence & acyclicity;
 * 2. attachment chassis/module closure & slot-refund anti-arbitrage (`ModularSpiderRules`);
 * 3. `afterburn`, `customActions` (`convertTo` / `groundLaunch`), and role composition closure;
 * 4. builder `constructionTypes` & factory `productionUnits` capability closure;
 * 5. authored building/economic bidirectional upgrades;
 * 6. ordinary/economic/factory upgrade directed-graph cycle & negative-net-cost arbitrage detection
 *    (3-color zero-refund DFS + Tarjan SCC + exact scaled [BigInteger] Bellman-Ford).
 */
internal object ContentSetValidator {

    /**
     * Unforgeable validation seal constructible strictly inside [ContentSetValidator] after
     * verifying the cross-unit directed graph of an immutable [UnitDefinition] snapshot.
     */
    internal class ValidatedContentSeal private constructor(
        internal val validatedUpgradeGraph: Boolean,
        internal val hasUpgrades: Boolean,
    ) {
        internal companion object {
            fun issue(validatedUpgradeGraph: Boolean, hasUpgrades: Boolean): ValidatedContentSeal =
                ValidatedContentSeal(validatedUpgradeGraph = validatedUpgradeGraph, hasUpgrades = hasUpgrades)
        }
    }

    /**
     * Deeply unmodifiable [Map] carrying an unforgeable [ValidatedContentSeal]. Defensively copies
     * its snapshot on construction, overrides all Java 8 mutation methods to throw
     * [UnsupportedOperationException], and is constructible only by [ContentSetValidator].
     * Any derived map copy (`units + ...`, `LinkedHashMap(units)`, `filterKeys`) loses this
     * concrete type and automatically falls back to full validation on scenario admission.
     */
    internal class SealedUnitDefinitionMap private constructor(
        snapshot: Map<String, UnitDefinition>,
        internal val seal: ValidatedContentSeal,
    ) : java.util.AbstractMap<String, UnitDefinition>() {
        private val backing: Map<String, UnitDefinition> = Collections.unmodifiableMap(LinkedHashMap(snapshot))

        @Suppress("UNCHECKED_CAST")
        override val entries: MutableSet<MutableMap.MutableEntry<String, UnitDefinition>>
            get() = backing.entries as MutableSet<MutableMap.MutableEntry<String, UnitDefinition>>

        override val size: Int
            get() = backing.size

        override fun containsKey(key: String): Boolean = backing.containsKey(key)

        override fun get(key: String): UnitDefinition? = backing[key]

        private fun immutableError(): Nothing =
            throw UnsupportedOperationException("Sealed unit definitions are immutable")

        override fun clear(): Unit = immutableError()
        override fun put(key: String, value: UnitDefinition): UnitDefinition? = immutableError()
        override fun putAll(from: Map<out String, UnitDefinition>): Unit = immutableError()
        override fun remove(key: String): UnitDefinition? = immutableError()
        override fun remove(key: String, value: UnitDefinition): Boolean = immutableError()
        override fun putIfAbsent(key: String, value: UnitDefinition): UnitDefinition? = immutableError()
        override fun replace(key: String, value: UnitDefinition): UnitDefinition? = immutableError()
        override fun replace(key: String, oldValue: UnitDefinition, newValue: UnitDefinition): Boolean = immutableError()
        override fun replaceAll(function: BiFunction<in String, in UnitDefinition, out UnitDefinition>): Unit = immutableError()
        override fun computeIfAbsent(key: String, mappingFunction: Function<in String, out UnitDefinition>): UnitDefinition = immutableError()
        override fun computeIfPresent(key: String, remappingFunction: BiFunction<in String, in UnitDefinition, out UnitDefinition?>): UnitDefinition? = immutableError()
        override fun compute(key: String, remappingFunction: BiFunction<in String, in UnitDefinition?, out UnitDefinition?>): UnitDefinition? = immutableError()
        override fun merge(key: String, value: UnitDefinition, remappingFunction: BiFunction<in UnitDefinition, in UnitDefinition, out UnitDefinition?>): UnitDefinition? = immutableError()

        internal companion object {
            fun wrap(snapshot: Map<String, UnitDefinition>, seal: ValidatedContentSeal): SealedUnitDefinitionMap =
                SealedUnitDefinitionMap(snapshot, seal)
        }
    }

    private val sealedFastPathHitsCounter = AtomicLong(0L)

    internal val sealedFastPathHits: Long
        get() = sealedFastPathHitsCounter.get()

    internal fun resetSealedFastPathHitsForTest() {
        sealedFastPathHitsCounter.set(0L)
    }

    internal fun recordSealedFastPathHit() {
        sealedFastPathHitsCounter.incrementAndGet()
    }

    internal fun sealOf(units: Map<String, UnitDefinition>): ValidatedContentSeal? =
        (units as? SealedUnitDefinitionMap)?.seal

    internal fun validateWeaponDelayLinks(
        mounts: List<NamedWeaponDefinition>,
        byName: Map<String, NamedWeaponDefinition>,
        native: Boolean = false,
    ): WeaponDelayLinkIssue? {
        for (mount in mounts) {
            val firstLink = mount.linkDelayWithTurret ?: continue
            val visited = HashSet<String>(4)
            visited.add(mount.name)
            var next: String? = firstLink
            while (next != null) {
                val target = byName[next] ?: return WeaponDelayLinkIssue.UnknownTarget(mount.name, next)
                // Native delay is a one-hop notification. WeaponAssembly walks components with a visited set.
                if (native) break
                if (!visited.add(next)) {
                    return WeaponDelayLinkIssue.CyclicLink(mount.name, firstLink)
                }
                next = target.linkDelayWithTurret
            }
        }
        return null
    }

    /**
     * Exact O(V + E) + Tarjan SCC / scaled Bellman-Ford cycle check:
     * 1. Rejects any cycle composed purely of zero-refund (`completionCredits == 0L`) edges.
     * 2. Across all edges in non-trivial SCCs, rejects any simple cycle with
     *    `sum(price - completionCredits) <= 0`.
     *
     * Returns an actual offending node ID participating in the detected cycle, or `null` if safe.
     */
    internal fun findInvalidOrExploitableUpgradeCycleNode(graph: Map<String, List<UpgradeActionProfile>>): String? {
        val zeroColor = HashMap<String, Int>(graph.size)
        fun findZeroRefundCycle(u: String): String? {
            zeroColor[u] = 1
            for (action in graph[u].orEmpty()) {
                if (action.completionCredits != 0L) continue
                val v = action.targetTypeId
                if (v !in graph) continue
                val c = zeroColor[v] ?: 0
                if (c == 1) return u
                if (c == 0) {
                    findZeroRefundCycle(v)?.let { return it }
                }
            }
            zeroColor[u] = 2
            return null
        }
        for (node in graph.keys) {
            if ((zeroColor[node] ?: 0) == 0) {
                findZeroRefundCycle(node)?.let { return it }
            }
        }

        var nextIndex = 0
        val index = HashMap<String, Int>(graph.size)
        val lowlink = HashMap<String, Int>(graph.size)
        val onStack = HashSet<String>(graph.size)
        val sccStack = ArrayDeque<String>()
        val sccs = ArrayList<Set<String>>()

        fun strongConnect(v: String) {
            val curIdx = nextIndex++
            index[v] = curIdx
            lowlink[v] = curIdx
            sccStack.addLast(v)
            onStack.add(v)
            for (action in graph[v].orEmpty()) {
                val w = action.targetTypeId
                if (w !in graph) continue
                val wIdx = index[w]
                if (wIdx == null) {
                    strongConnect(w)
                    lowlink[v] = minOf(lowlink.getValue(v), lowlink.getValue(w))
                } else if (w in onStack) {
                    lowlink[v] = minOf(lowlink.getValue(v), wIdx)
                }
            }
            if (lowlink.getValue(v) == curIdx) {
                val component = LinkedHashSet<String>()
                while (true) {
                    val w = sccStack.removeLast()
                    onStack.remove(w)
                    component.add(w)
                    if (w == v) break
                }
                sccs.add(component)
            }
        }

        for (node in graph.keys) {
            if (node !in index) strongConnect(node)
        }

        for (comp in sccs) {
            if (comp.size == 1) {
                val single = comp.first()
                if (graph[single].orEmpty().any { it.targetTypeId == single && it.price - it.completionCredits <= 0L }) {
                    return single
                }
                continue
            }
            val scale = BigInteger.valueOf(comp.size.toLong() + 1L)
            data class ScaledEdge(val u: String, val v: String, val weight: BigInteger)
            val edges = ArrayList<ScaledEdge>()
            for (u in comp) {
                for (action in graph[u].orEmpty()) {
                    val v = action.targetTypeId
                    if (v in comp) {
                        val w = BigInteger.valueOf(action.price)
                            .subtract(BigInteger.valueOf(action.completionCredits))
                            .multiply(scale)
                            .subtract(BigInteger.ONE)
                        edges.add(ScaledEdge(u, v, w))
                    }
                }
            }
            val dist = HashMap<String, BigInteger>(comp.size)
            for (v in comp) dist[v] = BigInteger.ZERO
            repeat(comp.size - 1) {
                var updated = false
                for (e in edges) {
                    val cand = dist.getValue(e.u).add(e.weight)
                    if (cand < dist.getValue(e.v)) {
                        dist[e.v] = cand
                        updated = true
                    }
                }
                if (!updated) return@repeat
            }
            for (e in edges) {
                if (dist.getValue(e.u).add(e.weight) < dist.getValue(e.v)) {
                    return e.u
                }
            }
        }
        return null
    }

    internal fun hasInvalidOrExploitableUpgradeCycle(graph: Map<String, List<UpgradeActionProfile>>): Boolean =
        findInvalidOrExploitableUpgradeCycleNode(graph) != null

    private fun reject(
        code: ContentErrorCode,
        path: Path,
        section: String? = null,
        field: String? = null,
        ref: String? = null,
        reason: String = "",
    ): Nothing = throw ContentReadException(ContentError(code, path.toString(), section, field, ref, reason))

    private fun validateModTargets(unit: UnitDefinition, units: Map<String,UnitDefinition>, declaredGlobals: Set<String>,
                                   bad: (String,String,String) -> Unit) {
        for ((key,amount) in unit.streamPrice) {
            if (key != "credits" && key !in declaredGlobals || !amount.isFinite() || amount < 0.0)
                bad(key,"price","Streamed building costs require nonnegative team resources")
        }
        for ((target, option) in unit.buildOptions) {
            if (unit.nativeIni && target in nativeCommands) continue
            if (target !in units) bad(target, "name", "Unknown build option")
            for (currency in option.price.orEmpty().keys) {
                if (currency !in setOf("credits","ammo","energy") && currency !in unit.customSchema.local && currency !in declaredGlobals)
                    bad(currency, "price", "Resource unavailable to this builder")
            }
        }
        fun turret(name: String, field: String) {
            val combat = unit.combat
            if (combat == null || name !in combat.weaponAssembly.byName && !(name == "1" && combat.namedWeapons == null))
                bad(name, field, "Unknown turret")
        }
        validateTransportLoads(unit, units, bad)
        unit.rules?.deathTurret?.let { turret(it, "fireTurretXAtSelfOnDeath") }
        fun validateBirth(spawn: ModSpawn, field: String) {
            val target = units[spawn.type]
            if (target == null) bad(spawn.type,field,"Unknown spawn type")
            else for (key in spawn.rewards.keys)
                if (key !in standardResources && key !in target.customSchema.local && key !in declaredGlobals &&
                    key !in setOf("setFlag","unsetFlag","@setFlag","@unsetFlag"))
                    bad(key,field,"Resource unavailable to spawned unit")
        }
        for (slot in unit.attachmentLayout?.slots.orEmpty()) {
            val child = units[slot.initialTypeId]
            for (key in slot.policy?.grants.orEmpty().keys)
                if (child == null || key !in standardResources && key !in child.customSchema.local && key !in declaredGlobals &&
                    key !in setOf("setFlag","unsetFlag","@setFlag","@unsetFlag"))
                    bad(key,"onCreateSpawnUnitOf","Unknown attachment resource")
        }
        for (shot in unit.projectileTable.values)
            shot.damageModifiers.effects?.spawns?.units?.forEach { validateBirth(it,"spawnUnit") }
        unit.rules?.deathSpawns?.forEach { validateBirth(it,"unitsSpawnedOnDeath") }
        unit.modActions?.actions?.values?.forEach { action ->
            action.waypoint?.type?.let { if (it !in units) bad(it,"addWaypoint_unitType","Unknown waypoint type") }
            action.control.turret?.let { turret(it,"whenBuilding_rotateTo_rotateTurretX") }
            action.mounts?.let { validateMountChange(unit,it,units,declaredGlobals,bad) }
            action.temporary?.let { if (it !in units) bad(it, "whenBuilding_temporarilyConvertTo", "Unknown form") }
            action.fire?.let { fire ->
                turret(fire.turret, "fireTurretXAtGround")
                fire.projectile?.let { if (it !in unit.projectileTable) bad(it, "fireTurretXAtGround_withProjectile", "Unknown projectile") }
            }
            action.placement?.let { if (it !in units) bad(it,"guiBuildUnit","Unknown placement type") }
            for (spawn in action.spawns) validateBirth(spawn,"spawnUnits")
            action.convert?.let { form ->
                if (form !in units) bad(form, "convertTo", "Unknown destination type")
            }
        }
    }

    private fun validateTransportLoads(
        unit: UnitDefinition,
        units: Map<String, UnitDefinition>,
        bad: (String, String, String) -> Unit,
    ) {
        unit.transportSettings?.cargo?.values?.forEach { loads ->
            for (load in loads) if (units[load.name]?.let { unit.transportSettings.native && it.nativeIni && it.maximumHealth != null || it.building == null &&
                    (it.transport == null || unit.transportSettings.blockCarriers == false) } != true)
                bad(load.name, "addUnitsIntoTransport", "Unknown or invalid cargo")
        }
    }

    private fun validateMountChange(unit: UnitDefinition, change: MountChange, units: Map<String,UnitDefinition>,
                                    declaredGlobals: Set<String>, bad: (String,String,String) -> Unit) {
        val slots = unit.attachmentLayout?.slots.orEmpty()
        for (name in change.slots) if (slots.none { it.policy?.name.equals(name,true) })
            bad(name,"attachments_onlyOnSlots","Unknown attachment slot")
        for (add in change.add) {
            val child = units[add.type]
            if (child == null || child.maximumHealth == null || child.attachmentModule != null || child.building != null && !child.nativeIni)
                bad(add.type,"attachments_addNewUnits","Invalid attachment type")
            else for (key in add.resources.keys) if (key !in child.customSchema.local && key !in declaredGlobals &&
                key !in setOf("credits","ammo","energy","hp","shield","setFlag","unsetFlag"))
                bad(key,"attachments_addNewUnits","Unknown resource")
        }
    }

    /**
     * Validates cross-unit closure for a composed content pack table and returns an unforgeable
     * [SealedUnitDefinitionMap] snapshot.
     */
    internal fun validateCompositionAndSeal(
        rawUnits: Map<String, UnitDefinition>,
        provenance: Map<String, ContentProvenance>,
        packsById: Map<String, LoadedContentPack>,
        onFailure: ((ContentError) -> Unit)? = null,
    ): SealedUnitDefinitionMap {
        val units = LinkedHashMap<String, UnitDefinition>(rawUnits)
        var firstFailure: ContentReadException? = null
        fun collect(failure: ContentReadException) {
            if (onFailure == null) throw failure
            onFailure(failure.error)
            if (firstFailure == null) firstFailure = failure
        }
        fun report(code: ContentErrorCode, path: Path, section: String? = null, field: String, ref: String, reason: String) {
            collect(ContentReadException(ContentError(code, path.toString(), section, field, ref, reason)))
        }
        val declaredGlobals = try {
            globalResources(units.conversionFieldView().values)
        } catch (conflict: IllegalArgumentException) {
            reject(ContentErrorCode.IDENTITY_CONFLICT, provenance.values.first().entryPath,
                field = "global_resource", reason = conflict.message.orEmpty())
        }
        fun validateUnitReferences(id: String, unit: UnitDefinition) {
            val source = provenance.getValue(id)
            fun bad(target: String, field: String, reason: String) {
                val error = ContentError(ContentErrorCode.BAD_REFERENCE, source.entryPath.toString(),
                    field = field, objectRef = target, reason = reason)
                collect(ContentReadException(error))
            }
            validateModTargets(unit, units, declaredGlobals.keys, ::bad)
            if (unit.attachmentLayout != null && !ModularSpiderRules.supportsChassis(unit)) {
                report(
                    ContentErrorCode.UNSUPPORTED_FEATURE,
                    source.entryPath,
                    field = "attachmentLayout",
                    ref = id,
                    reason = "Attachment chassis does not satisfy orthogonal attachment invariants",
                )
            }
            if (unit.attachmentModule != null && !ModularSpiderRules.supportsModule(unit)) {
                report(
                    ContentErrorCode.UNSUPPORTED_FEATURE,
                    source.entryPath,
                    field = "attachmentModule",
                    ref = id,
                    reason = "Attachment module does not satisfy orthogonal module invariants",
                )
            }
            ModularSpiderRules.missingReference(unit, units)?.let { reference ->
                val origins = packsById.getValue(source.packageId).unitFieldOrigins[id].orEmpty()
                try {
                    ContentPackReader.rejectMissingAttachmentReference(
                        source.entryPath, origins, reference, when {
                            !unit.nativeIni -> "Expected the referenced qualified attachment form in the final set"
                            reference.target !in units -> "Missing attachment type"
                            units.getValue(reference.target).building != null -> "Attachment is a building"
                            units.getValue(reference.target).attachmentModule != null -> "Attachment needs a qualified module slot"
                            else -> "Invalid attachment life, descendants, cycle or size"
                        },
                    )
                } catch (failure: ContentReadException) {
                    collect(failure)
                }
            }
            unit.combat?.namedWeapons?.let { catalog ->
                when (val issue = validateWeaponDelayLinks(catalog.ordered, catalog.byName, unit.nativeIni)) {
                    is WeaponDelayLinkIssue.UnknownTarget ->
                        report(
                            ContentErrorCode.BAD_REFERENCE,
                            source.entryPath,
                            section = "turret_${issue.weaponName}",
                            field = "linkDelayWithTurret",
                            ref = issue.targetName,
                            reason = "Unknown linked weapon '${issue.targetName}'",
                        )
                    is WeaponDelayLinkIssue.CyclicLink ->
                        report(
                            ContentErrorCode.UNSUPPORTED_FEATURE,
                            source.entryPath,
                            section = "turret_${issue.weaponName}",
                            field = "linkDelayWithTurret",
                            ref = issue.firstLink,
                            reason = "Cyclic linkDelayWithTurret reference",
                        )
                    null -> Unit
                }
            }
            unit.afterburn?.let { profile ->
                for ((field, form) in listOf("normalForm" to profile.normalForm, "boostedForm" to profile.boostedForm)) {
                    if (units[form]?.afterburn != profile) bad(form, field, "Afterburn forms must share the same profile")
                }
            }
            val customUnitActionHost = unit.className == "CustomUnitMetadata" &&
                (unit.building == null || unit.isDeployableBuildingForm) &&
                unit.afterburn == null
            unit.customActions?.actions?.forEach { action ->
                action.targetTypeId?.let { targetId ->
                    val target = units[targetId]
                    if (target?.customActions == null ||
                        (customUnitActionHost &&
                            ((target.building != null && !target.isDeployableBuildingForm) ||
                                (unit.production != null) != (target.production != null)))
                    ) {
                        bad(targetId, "convertTo", "Conversion target must exist with its qualified action capability in the final set")
                    }
                }
                action.groundLaunch?.let { launch ->
                    if (units[launch.payloadUnitTypeId]?.let(ScoutBotRules::supportsPayload) != true) {
                        bad(launch.payloadUnitTypeId, "spawnUnit", "Launch payload requires a qualified mobile unit in the final set")
                    }
                }
            }
            if (RoleCompositionRules.usesRoles(unit) && !RoleCompositionRules.supports(unit, units)) {
                bad(id, "roles", "Expected complete supported unit roles and compatible conversion forms")
            }
            unit.builder?.buildingTypeIds?.forEach { target ->
                val definition = units[target]
                if (definition?.let(unit::canConstruct) != true) {
                    bad(target, "constructionTypes", "Builder target must exist with construction metadata in the final set")
                }
            }
            if (unit.className == "AuthoredBuilding") unit.upgrades?.let { profile ->
                val target = profile.actions.singleOrNull()?.targetTypeId
                val targetUnit = target?.let(units::get)
                if (target == null || targetUnit == null ||
                    !AuthorFactoryRules.supports(unit, units) ||
                    !AuthorFactoryRules.supports(targetUnit, units) ||
                    !AuthorFactoryRules.upgrade(unit, targetUnit)
                ) {
                    bad(target.orEmpty(), "upgradeTo", "Author factory upgrade requires a complete compatible terminal factory target")
                }
            }
            unit.production?.let { production ->
                val customMobileFactory = unit.className == "CustomUnitMetadata" &&
                    unit.building == null &&
                    production.exitProfile == FactoryExitProfile.AUTHORED_MOBILE
                if (customMobileFactory && production.speedMultiplier !in .01f..20f) {
                    report(
                        ContentErrorCode.UNSUPPORTED_FEATURE,
                        source.entryPath,
                        field = "speedMultiplier",
                        ref = id,
                        reason = "Mobile factory speed multiplier out of supported bounds",
                    )
                }
                production.unitTypeIds.forEach { target ->
                    val product = units[target]
                    if (product?.build == null || product.build.price < 0L ||
                        !product.build.rate.isFinite() || product.build.rate <= 0f
                    ) {
                        bad(target, "productionUnits", "Production target must exist with build metadata in the final set")
                        return@forEach
                    }
                    if (customMobileFactory) {
                        val media = if (unit.movement.type == MovementType.WATER) {
                            setOf(MovementType.AIR, MovementType.WATER)
                        } else {
                            setOf(MovementType.LAND, MovementType.HOVER, MovementType.OVER_CLIFF, MovementType.AIR)
                        }
                        if (product.movement.type !in media) {
                            bad(target, "productionUnits", "Mobile factory products must match the host movement media")
                        }
                    }
                    if (unit.className != "AuthoredBuilding" &&
                        production.exitProfile == FactoryExitProfile.NATIVE_SEA &&
                        !NativeSeaFactoryProducts.accepts(if (unit.nativeIni) Int.MAX_VALUE else unit.techLevel, product)
                    ) {
                        bad(target, "productionUnits", "Native sea products must qualify for the factory tier and move through water")
                    }
                    if (production.exitProfile == FactoryExitProfile.CUSTOM_NAUTILUS && !NautilusRules.acceptsProduct(product)) {
                        bad(target, "productionUnits", "Nautilus requires a qualified submersible/amphibious product")
                    }
                    if (unit.className == "AuthoredBuilding" && (!AuthorFactoryRules.body(unit) ||
                            !AuthorFactoryRules.accepts(production.exitProfile, product))
                    ) {
                        bad(target, "productionUnits", "Author factory foundation and product capabilities must match the selected existing exit")
                    }
                    if (unit.className != "AuthoredBuilding" &&
                        production.exitProfile == FactoryExitProfile.NATIVE_AIR &&
                        !acceptsNativeAirProduct(product)
                    ) {
                        bad(target, "productionUnits", "Air factory targets require a supported flight or air transport capability")
                    }
                }
            }
        }

        for ((id, unit) in units) {
            try {
                validateUnitReferences(id, unit)
            } catch (failure: ContentReadException) {
                collect(failure)
            }
        }
        validateAttachmentSlotRefunds(units, provenance, ::collect)

        val reported = mutableSetOf<ContentError>()
        val economic = units.values.filter { it.className == "AuthoredEconomicBuilding" }
        for (checkReturn in listOf(false, true)) for (unit in economic) {
            val invalid = AuthorEconomicRules.invalidAction(unit, units, checkReturn) ?: continue
            val reportedSource = provenance.getValue(invalid.sourceId)
            val section = invalid.key?.let { "action_$it" } ?: if (invalid.field == "actions") "actions" else "core"
            val origin = packsById.getValue(reportedSource.packageId).unitFieldOrigins[invalid.sourceId]
                ?.get(section to invalid.field)
            val error = ContentError(
                ContentErrorCode.BAD_REFERENCE,
                reportedSource.entryPath.toString(),
                section,
                invalid.field,
                invalid.targetId,
                "Expected compatible resource-pool forms with valid paired conversion actions",
            )
            val located = origin?.locate(error, "[$section].${invalid.field}") ?: error
            if (reported.add(located)) collect(ContentReadException(located))
        }
        firstFailure?.let { throw it }

        val upgradeSummary = evaluateUpgradeGraphForComposition(units, provenance)
        val seal = ValidatedContentSeal.issue(
            validatedUpgradeGraph = upgradeSummary.sealed,
            hasUpgrades = upgradeSummary.hasUpgrades,
        )
        return SealedUnitDefinitionMap.wrap(units, seal)
    }

    /**
     * Ensures no attachment install/upgrade path can net-profit credits by cancelling or reclaiming
     * a mounted module (refund must not exceed the minimum cumulative credit cost to reach that module).
     */
    private fun validateAttachmentSlotRefunds(
        units: Map<String, UnitDefinition>,
        provenance: Map<String, ContentProvenance>,
        collect: (ContentReadException) -> Unit,
    ) {
        val minCost = HashMap<String, Long>()
        for (unit in units.values) {
            val mod = unit.attachmentModule ?: continue
            if (!mod.empty) continue
            for (install in mod.installs) {
                val prev = minCost[install.targetTypeId]
                if (prev == null || install.cost < prev) minCost[install.targetTypeId] = install.cost
            }
        }
        if (minCost.isEmpty()) return
        val nonEmptyModules = units.values.filter { it.attachmentModule?.empty == false }
        repeat(nonEmptyModules.size) {
            var changed = false
            for (unit in nonEmptyModules) {
                val baseCost = minCost[unit.id] ?: continue
                val mod = checkNotNull(unit.attachmentModule)
                for (upgrade in mod.upgrades) {
                    val nextCost = if (baseCost > Long.MAX_VALUE - upgrade.cost) Long.MAX_VALUE else baseCost + upgrade.cost
                    val prev = minCost[upgrade.targetTypeId]
                    if (prev == null || nextCost < prev) {
                        minCost[upgrade.targetTypeId] = nextCost
                        changed = true
                    }
                }
                (mod.automaticAction as? AttachmentAutomaticAction.ConvertWhenBuilt)?.let { auto ->
                    val prev = minCost[auto.targetTypeId]
                    if (prev == null || baseCost < prev) {
                        minCost[auto.targetTypeId] = baseCost
                        changed = true
                    }
                }
            }
            if (!changed) return@repeat
        }
        for (unit in nonEmptyModules) {
            val cost = minCost[unit.id] ?: continue
            val mod = checkNotNull(unit.attachmentModule)
            val refund = maxOf(mod.cancel?.refund ?: 0L, mod.reclaim?.refund ?: 0L)
            if (refund > cost) {
                val source = provenance.getValue(unit.id)
                collect(ContentReadException(ContentError(
                    ContentErrorCode.UNSUPPORTED_FEATURE, source.entryPath.toString(),
                    field = "refundCredits", objectRef = unit.id,
                    reason = "Attachment module refund ($refund) exceeds minimum install/upgrade cost ($cost)",
                )))
            }
        }
    }

    private data class UpgradeGraphSummary(val sealed: Boolean, val hasUpgrades: Boolean)

    private fun ordinaryUpgradeEligible(unit: UnitDefinition): Boolean = unit.movement.type == MovementType.NONE &&
        unit.building != null && unit.income == null && unit.builder == null && unit.durability != null &&
        unit.production == null && (unit.combat == null || unit.combat.maxHp == unit.durability.maxHp) &&
        unit.durability.maxHp.toFloat().let { it.isFinite() && it > 0f }

    private fun replacesIncomeBuilding(unit: UnitDefinition) = unit.nativeIni && unit.id in unit.overrideAndReplace &&
        unit.rules?.generation?.any { it.key == "credits" } == true && unit.movement.moveSpeed == 0.0

    internal fun compatibleIncomeMotion(source: UnitDefinition, target: UnitDefinition): Boolean =
        target.movement == source.movement || replacesIncomeBuilding(target) &&
            source.movement.type == MovementType.NONE && target.movement.type == MovementType.NONE &&
            source.movement.moveSpeed == 0.0 && target.movement.copy(
                moveAccelerationSpeed=source.movement.moveAccelerationSpeed,
                moveDecelerationSpeed=source.movement.moveDecelerationSpeed,
                turnAcceleration=source.movement.turnAcceleration,
                // Native buildings reject movement orders explicitly. Both forms are fixed in place.
                ignoreMoves=source.movement.ignoreMoves,
            ) == source.movement

    internal fun economicUpgradeEligible(unit: UnitDefinition): Boolean = unit.movement.type == MovementType.NONE &&
        unit.building != null && unit.construction != null && (unit.income != null || replacesIncomeBuilding(unit)) && unit.durability != null &&
        unit.combat == null && unit.production == null && unit.pointDefense == null && unit.builder == null &&
        unit.durability.maxHp.toFloat().let { it.isFinite() && it > 0f }

    private fun baseUnitPrice(unit: UnitDefinition): Long? = unit.construction?.price ?: unit.build?.price

    private fun baseReclaimValue(unit: UnitDefinition): Double {
        unit.reclaimPrice?.let { return it.toDouble() }
        val base = baseUnitPrice(unit) ?: return 0.0
        return base.toDouble() * 0.8f.toDouble()
    }

    /**
     * Checks the upgrade directed graph over the composed unit table:
     * - Immediately rejects zero-refund cycles and negative-net-cost arbitrage cycles at composition time.
     * - Marks `sealed = true` only when every declared upgrade target is present and satisfies all
     *   invariants strictly equivalent to `UpgradeRules.validate` (with no maintenanceContract override
     *   or explicit turret registration).
     */
    private fun evaluateUpgradeGraphForComposition(
        units: Map<String, UnitDefinition>,
        provenance: Map<String, ContentProvenance>,
    ): UpgradeGraphSummary {
        var hasUpgrades = false
        val cycleGraph = LinkedHashMap<String, List<UpgradeActionProfile>>()
        val incomingEdges = HashMap<String, MutableList<Pair<UnitDefinition, UpgradeActionProfile>>>()
        for ((key, source) in units) {
            val profile = source.upgrades ?: continue
            hasUpgrades = true
            if (source.className == "AuthoredEconomicBuilding" || source.className == "AuthoredBuilding") continue
            if (key != source.id) return UpgradeGraphSummary(sealed = false, hasUpgrades = true)
            val exitProfile = source.production?.exitProfile
            if (exitProfile in NativeFactoryRules.FACTORY_EXIT_PROFILES) continue
            if (economicUpgradeEligible(source) || ordinaryUpgradeEligible(source)) {
                cycleGraph[source.id] = profile.actions
                for (action in profile.actions) {
                    incomingEdges.getOrPut(action.targetTypeId) { ArrayList(2) }.add(source to action)
                }
            }
        }
        if (cycleGraph.isNotEmpty()) {
            findInvalidOrExploitableUpgradeCycleNode(cycleGraph)?.let { culpritId ->
                val culpritPath = provenance.getValue(culpritId).entryPath
                reject(
                    ContentErrorCode.UNSUPPORTED_FEATURE,
                    culpritPath,
                    field = "upgrades",
                    ref = culpritId,
                    reason = "Upgrade graph contains a zero-refund or non-positive-cost arbitrage cycle",
                )
            }
        }
        if (!hasUpgrades) return UpgradeGraphSummary(sealed = true, hasUpgrades = false)

        for ((key, source) in units) {
            if (source.className == "AuthoredEconomicBuilding") continue
            val profile = source.upgrades ?: continue
            if (key != source.id || profile.actions.isEmpty() ||
                profile.actions.map { it.actionKey }.distinct().size != profile.actions.size ||
                profile.actions.any { it.completionCredits < 0L || (it.completionCredits > 0L && it.price != 0L) }
            ) return UpgradeGraphSummary(sealed = false, hasUpgrades = true)

            if (source.className == "AuthoredBuilding") {
                val target = profile.actions.singleOrNull()?.targetTypeId?.let(units::get)
                    ?: return UpgradeGraphSummary(sealed = false, hasUpgrades = true)
                if (!AuthorFactoryRules.supports(source, units) ||
                    !AuthorFactoryRules.supports(target, units) ||
                    !AuthorFactoryRules.upgrade(source, target)
                ) return UpgradeGraphSummary(sealed = false, hasUpgrades = true)
                continue
            }

            val exitProfile = source.production?.exitProfile
            if (exitProfile != null && exitProfile in NativeFactoryRules.FACTORY_EXIT_PROFILES) {
                if (!NativeFactoryRules.supportsByExitProfile(exitProfile, source)) {
                    return UpgradeGraphSummary(sealed = false, hasUpgrades = true)
                }
                for (action in profile.actions) {
                    if (action.actionKey.isBlank() || action.targetTypeId == source.id || action.price < 0L ||
                        !action.rate.isFinite() || action.rate <= 0f || action.completionCredits != 0L
                    ) return UpgradeGraphSummary(sealed = false, hasUpgrades = true)
                    val target = units[action.targetTypeId] ?: return UpgradeGraphSummary(sealed = false, hasUpgrades = true)
                    if (target.id != action.targetTypeId ||
                        !NativeFactoryRules.supportsByExitProfile(exitProfile, target) ||
                        (target.techLevel <= source.techLevel && target.upgrades != null)
                    ) return UpgradeGraphSummary(sealed = false, hasUpgrades = true)
                }
                continue
            }

            val isEconomic = economicUpgradeEligible(source)
            if (!isEconomic && !ordinaryUpgradeEligible(source)) return UpgradeGraphSummary(sealed = false, hasUpgrades = true)

            for (action in profile.actions) {
                if (action.actionKey.isBlank() || action.targetTypeId == source.id || action.price < 0L ||
                    !action.rate.isFinite() || action.rate <= 0f
                ) return UpgradeGraphSummary(sealed = false, hasUpgrades = true)
                val target = units[action.targetTypeId] ?: return UpgradeGraphSummary(sealed = false, hasUpgrades = true)
                val downgrade = action.completionCredits > 0L
                if (target.id != action.targetTypeId ||
                    target.radius != source.radius ||
                    target.building?.footprint != source.building?.footprint ||
                    target.building?.placementFootprint != source.building?.placementFootprint ||
                    target.building?.anchor != source.building?.anchor ||
                    target.building?.requiresResourcePool != source.building?.requiresResourcePool ||
                    target.building?.foundationMovementType != source.building?.foundationMovementType ||
                    invalidBaseDowngradeOrRefund(source, target, action, incomingEdges)
                ) return UpgradeGraphSummary(sealed = false, hasUpgrades = true)

                if (isEconomic) {
                    val sourcePrice = baseUnitPrice(source)
                    val targetPrice = baseUnitPrice(target)
                    val targetHasRefund = target.upgrades?.actions?.any { it.completionCredits > 0L } == true
                    val priceMismatch = !downgrade && !targetHasRefund &&
                        sourcePrice != null && targetPrice != null && sourcePrice + action.price != targetPrice
                    val legacyEconomicMismatch = source.className == "CustomEconomicBuilding" &&
                        action.actionKey != (if (target.upgrades != null) "upgrade_t2" else "upgrade_t3")
                    if (!economicUpgradeEligible(target) ||
                        (!downgrade && target.techLevel < source.techLevel) ||
                        (downgrade && target.techLevel > source.techLevel) ||
                        legacyEconomicMismatch ||
                        priceMismatch ||
                        !compatibleIncomeMotion(source,target)
                    ) return UpgradeGraphSummary(sealed = false, hasUpgrades = true)
                } else {
                    if (!ordinaryUpgradeEligible(target) ||
                        (source.combat != null || source.pointDefense != null) != (target.combat != null || target.pointDefense != null)
                    ) return UpgradeGraphSummary(sealed = false, hasUpgrades = true)
                }
            }
        }
        return UpgradeGraphSummary(sealed = true, hasUpgrades = true)
    }

    private fun invalidBaseDowngradeOrRefund(
        source: UnitDefinition,
        target: UnitDefinition,
        action: UpgradeActionProfile,
        incomingEdges: Map<String, List<Pair<UnitDefinition, UpgradeActionProfile>>>,
    ): Boolean {
        val sourcePrice = baseUnitPrice(source)
        val targetPrice = baseUnitPrice(target)
        if (sourcePrice != null && source.reclaimPrice != null && source.reclaimPrice > sourcePrice) return true
        if (targetPrice != null && target.reclaimPrice != null && target.reclaimPrice > targetPrice) return true
        if (action.completionCredits == 0L) {
            return target.upgrades?.actions.orEmpty().any {
                it.targetTypeId == source.id && it.completionCredits > 0L &&
                    (it.price != 0L || it.completionCredits !in 1L..action.price)
            }
        }
        if (action.price != 0L) return true
        val targetReclaim = baseReclaimValue(target)
        val incoming = incomingEdges[source.id].orEmpty()
        for ((parent, parentAction) in incoming) {
            if (parentAction.completionCredits == 0L) {
                if (parentAction.price < action.completionCredits) return true
                val parentPrice = baseUnitPrice(parent)
                if (parentPrice != null &&
                    (parentPrice + parentAction.price).toDouble() - action.completionCredits.toDouble() < targetReclaim - 1e-6
                ) {
                    return true
                }
            }
        }
        if (sourcePrice != null) {
            if (action.completionCredits > sourcePrice) return true
            if (targetPrice != null && sourcePrice - action.completionCredits < targetPrice) return true
            if (sourcePrice.toDouble() - action.completionCredits.toDouble() < targetReclaim - 1e-6) return true
        } else if (incoming.none { it.second.completionCredits == 0L }) {
            return true
        }
        return false
    }
}
