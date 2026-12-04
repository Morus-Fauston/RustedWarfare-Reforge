package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.AiUnitIntrospection
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MaintenanceProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.NuclearSiloKind
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.canConstruct
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.content.isDeployableBuildingForm
import com.rustedwarfare.reforge.core.sim.Position
import java.util.Collections

/**
 * Forward DAG upgrade transition (`sourceTypeId --actionKey--> targetTypeId`) with cycles and
 * revert/downgrade back-edges filtered out (`ENG-P022-002` §1).
 */
data class AiUpgradeEdge(
    val sourceTypeId: String,
    val actionKey: String,
    val targetTypeId: String,
    val price: Long,
    val rate: Float,
    val completionCredits: Long,
    val isCustomAction: Boolean = false,
)

/**
 * Installable combat/support turret conversion on an empty experimental attachment slot (`SPEC §3.3`).
 */
data class AiAttachmentInstallOption(
    val emptySlotTypeId: String,
    val actionId: String,
    val targetModuleTypeId: String,
    val price: Long,
    val canAttackLand: Boolean,
    val canAttackAir: Boolean,
    val effectiveDps: Double,
)

/**
 * Introspected mobile builder/constructor descriptor.
 */
data class AiBuilderRoleEntry(
    val unitId: String,
    val definition: UnitDefinition,
    val introspection: AiUnitIntrospection,
    val domain: AiCombatDomain,
    val tier: AiUnitTier,
    val constructibleBuildingIds: Set<String>,
    val producerIds: Set<String>,
)

/**
 * Introspected stationary structure descriptor (economy, defense, repair, strategic ordnance).
 */
data class AiBuildingRoleEntry(
    val unitId: String,
    val definition: UnitDefinition,
    val introspection: AiUnitIntrospection,
    val foundationMovementType: MovementType,
    val tier: AiUnitTier,
    val upgradeDepth: Int,
    val directlyConstructibleByBuilderIds: Set<String>,
    val forwardUpgrades: List<AiUpgradeEdge>,
) {
    val isDirectlyConstructible: Boolean get() = directlyConstructibleByBuilderIds.isNotEmpty()
}

/**
 * Introspected stationary production facility descriptor.
 */
data class AiFactoryRoleEntry(
    val unitId: String,
    val definition: UnitDefinition,
    val introspection: AiUnitIntrospection,
    val category: AiFactoryCategory,
    val foundationMovementType: MovementType,
    val tier: AiUnitTier,
    val upgradeDepth: Int,
    val directlyConstructibleByBuilderIds: Set<String>,
    val producedUnitIds: List<String>,
    val supportedCombatDomains: Set<AiCombatDomain>,
    val forwardUpgrades: List<AiUpgradeEdge>,
) {
    val isDirectlyConstructible: Boolean get() = directlyConstructibleByBuilderIds.isNotEmpty()
}

/**
 * Introspected mobile combat or dedicated scout unit descriptor.
 */
data class AiCombatUnitEntry(
    val unitId: String,
    val definition: UnitDefinition,
    val introspection: AiUnitIntrospection,
    val domain: AiCombatDomain,
    val tier: AiUnitTier,
    val canAttackLand: Boolean,
    val canAttackAir: Boolean,
    val canAttackUnderwater: Boolean,
    val isDedicatedScout: Boolean,
    val hasAttachmentSlots: Boolean,
    val costEfficiencyScore: Double,
    val producerIds: Set<String>,
) {
    val canCrossWater: Boolean get() = domain.canCrossWater
    val isProducible: Boolean get() = producerIds.isNotEmpty()
}

/**
 * Match-scoped zero-hardcoding unit capability & tech-topology index (`ENG-P022-002` / `ADR-019`).
 *
 * Built once in [AiController.onMatchStart] from [AiMatchContext] without referencing a single
 * hardcoded unit ID string, making `reforge:core` (112 skirmish identities) and any custom
 * declarative Mod work out of the box.
 */
class AiRosterIndex private constructor(
    val builders: List<AiBuilderRoleEntry>,
    val extractors: List<AiBuildingRoleEntry>,
    val rootExtractors: List<AiBuildingRoleEntry>,
    val passiveGenerators: List<AiBuildingRoleEntry>,
    val rootPassiveGenerators: List<AiBuildingRoleEntry>,
    val factories: List<AiFactoryRoleEntry>,
    val rootFactories: List<AiFactoryRoleEntry>,
    val commandBases: List<AiFactoryRoleEntry>,
    val combatUnits: List<AiCombatUnitEntry>,
    val scoutUnits: List<AiCombatUnitEntry>,
    val antiAirTurrets: List<AiBuildingRoleEntry>,
    val rootAntiAirTurrets: List<AiBuildingRoleEntry>,
    val groundTurrets: List<AiBuildingRoleEntry>,
    val rootGroundTurrets: List<AiBuildingRoleEntry>,
    val pointDefenseBuildings: List<AiBuildingRoleEntry>,
    val repairBays: List<AiBuildingRoleEntry>,
    val nukeLaunchers: List<AiBuildingRoleEntry>,
    val antiNukeInterceptors: List<AiBuildingRoleEntry>,
    val forwardUpgradesBySourceId: Map<String, List<AiUpgradeEdge>>,
    val attachmentTurretInstallsBySlotId: Map<String, List<AiAttachmentInstallOption>>,
    val initialDomainProfile: AiDomainProfile,
) {
    private val factoriesById: Map<String, AiFactoryRoleEntry> =
        (factories + commandBases).associateBy { it.unitId }
    private val combatById: Map<String, AiCombatUnitEntry> = combatUnits.associateBy { it.unitId }
    private val buildersById: Map<String, AiBuilderRoleEntry> = builders.associateBy { it.unitId }

    /** Cached match-static role type-ID sets built once in [onMatchStart] (`ENG-P024-002`). */
    val extractorTypeIds: Set<String> = Collections.unmodifiableSet(extractors.mapTo(HashSet()) { it.unitId })
    val passiveGeneratorTypeIds: Set<String> = Collections.unmodifiableSet(passiveGenerators.mapTo(HashSet()) { it.unitId })
    val antiAirTurretTypeIds: Set<String> = Collections.unmodifiableSet(antiAirTurrets.mapTo(HashSet()) { it.unitId })
    val groundAndPdTurretTypeIds: Set<String> = Collections.unmodifiableSet(
        HashSet<String>(groundTurrets.size + pointDefenseBuildings.size).apply {
            for (e in groundTurrets) add(e.unitId)
            for (e in pointDefenseBuildings) add(e.unitId)
        },
    )
    val allTurretTypeIds: Set<String> = Collections.unmodifiableSet(
        HashSet<String>(groundTurrets.size + antiAirTurrets.size + pointDefenseBuildings.size).apply {
            for (e in groundTurrets) add(e.unitId)
            for (e in antiAirTurrets) add(e.unitId)
            for (e in pointDefenseBuildings) add(e.unitId)
        },
    )
    val repairBayTypeIds: Set<String> = Collections.unmodifiableSet(repairBays.mapTo(HashSet()) { it.unitId })
    val nukeLauncherTypeIds: Set<String> = Collections.unmodifiableSet(nukeLaunchers.mapTo(HashSet()) { it.unitId })
    val antiNukeTypeIds: Set<String> = Collections.unmodifiableSet(antiNukeInterceptors.mapTo(HashSet()) { it.unitId })
    val commandBaseTypeIds: Set<String> = Collections.unmodifiableSet(commandBases.mapTo(HashSet()) { it.unitId })
    val builderTypeIds: Set<String> = Collections.unmodifiableSet(builders.mapTo(HashSet()) { it.unitId })
    val allFactoryTypeIds: Set<String> = Collections.unmodifiableSet(factories.mapTo(HashSet()) { it.unitId })
    val scoutUnitTypeIds: Set<String> = Collections.unmodifiableSet(scoutUnits.mapTo(HashSet()) { it.unitId })
    val experimentalFactoryTypeIds: Set<String> = Collections.unmodifiableSet(
        rootFactories.filter { it.category == AiFactoryCategory.EXPERIMENTAL }.mapTo(HashSet()) { it.unitId },
    )

    fun factoryEntry(unitId: String): AiFactoryRoleEntry? = factoriesById[unitId]
    fun combatEntry(unitId: String): AiCombatUnitEntry? = combatById[unitId]
    fun builderEntry(unitId: String): AiBuilderRoleEntry? = buildersById[unitId]

    fun forwardUpgradesFrom(sourceUnitId: String): List<AiUpgradeEdge> =
        forwardUpgradesBySourceId[sourceUnitId].orEmpty()

    fun combatUnitsFor(
        maxTier: AiUnitTier = AiUnitTier.EXPERIMENTAL,
        domain: AiCombatDomain? = null,
        requireAntiAir: Boolean = false,
        requireAntiSub: Boolean = false,
        requireProducible: Boolean = true,
    ): List<AiCombatUnitEntry> = combatUnits.filter { entry ->
        (!requireProducible || entry.isProducible) &&
            entry.tier.level <= maxTier.level &&
            (domain == null || entry.domain == domain) &&
            (!requireAntiAir || entry.canAttackAir) &&
            (!requireAntiSub || entry.canAttackUnderwater)
    }

    fun rootFactoriesForCategory(category: AiFactoryCategory): List<AiFactoryRoleEntry> =
        rootFactories.filter { it.category == category }

    fun refreshDomainProfile(
        context: AiMatchContext,
        anchorOverrides: List<Position> = emptyList(),
        observation: com.rustedwarfare.reforge.core.sim.PlayerObservation? = null,
        extraActiveHostileAnchors: Collection<Position> = emptyList(),
    ): AiDomainProfile = AiDomainProfile.analyze(
        context = context,
        anchorOverrides = anchorOverrides,
        observation = observation,
        extraActiveHostileAnchors = extraActiveHostileAnchors,
    )

    companion object {
        private const val EXPERIMENTAL_FACTORY_MIN_PRICE: Long = 8_000L
        private const val EXPERIMENTAL_PRODUCT_MEDIAN_MIN_PRICE: Long = 10_000L
        private const val EXPERIMENTAL_UNIT_STANDALONE_MIN_PRICE: Long = 20_000L
        private const val T3_UNIT_MIN_PRICE: Long = 8_000L
        private const val T2_UNIT_MIN_PRICE: Long = 1_500L

        fun build(context: AiMatchContext): AiRosterIndex {
            val defs = context.unitDefinitions
            val introspections = LinkedHashMap<String, AiUnitIntrospection>(defs.size)
            for ((id, def) in defs) {
                introspections[id] = context.unitIntrospections[id] ?: def.aiIntrospection()
            }

            // 1. Discover direct builder -> constructible target topology and factory -> produced unit topology
            val buildersConstructingTarget = LinkedHashMap<String, LinkedHashSet<String>>()
            val producersOfUnit = LinkedHashMap<String, LinkedHashSet<String>>()

            for ((id, def) in defs) {
                if (def.attachmentModule != null) continue
                val builderProf = def.builder
                if (builderProf != null && def.building == null && def.movement.type != MovementType.NONE) {
                    for (targetId in builderProf.buildingTypeIds) {
                        val targetDef = defs[targetId] ?: continue
                        if (def.canConstruct(targetDef)) {
                            if (targetDef.building != null) {
                                buildersConstructingTarget.getOrPut(targetId) { LinkedHashSet() }.add(id)
                            } else {
                                producersOfUnit.getOrPut(targetId) { LinkedHashSet() }.add(id)
                            }
                        }
                    }
                }
                val prodProf = def.production
                if (prodProf != null && !def.isDeployableBuildingForm) {
                    for (prodUnitId in prodProf.unitTypeIds) {
                        if (defs.containsKey(prodUnitId)) {
                            producersOfUnit.getOrPut(prodUnitId) { LinkedHashSet() }.add(id)
                        }
                    }
                }
            }

            // 2. Build cycle-free forward upgrade DAG starting from true chain-origin buildings
            val forwardCandidateEdges = LinkedHashMap<String, List<AiUpgradeEdge>>()
            val incomingForwardUpgradeCount = HashMap<String, Int>()
            for ((id, def) in defs) {
                if (def.building == null || def.attachmentModule != null || def.isDeployableBuildingForm) continue
                val srcIntro = introspections.getValue(id)
                val edges = ArrayList<AiUpgradeEdge>()
                def.upgrades?.actions?.forEach { act ->
                    val dstDef = defs[act.targetTypeId]
                    if (act.targetTypeId != id && dstDef?.building != null &&
                        dstDef.attachmentModule == null && !dstDef.isDeployableBuildingForm
                    ) {
                        val edge = AiUpgradeEdge(
                            sourceTypeId = id,
                            actionKey = act.actionKey,
                            targetTypeId = act.targetTypeId,
                            price = act.price,
                            rate = act.rate,
                            completionCredits = act.completionCredits,
                            isCustomAction = false,
                        )
                        val dstIntro = introspections.getValue(act.targetTypeId)
                        if (isIntrinsicForwardUpgrade(def, srcIntro, dstDef, dstIntro, edge)) {
                            edges += edge
                            incomingForwardUpgradeCount[act.targetTypeId] =
                                (incomingForwardUpgradeCount[act.targetTypeId] ?: 0) + 1
                        }
                    }
                }
                if (edges.isNotEmpty()) {
                    forwardCandidateEdges[id] = edges
                }
            }

            val upgradeDepthById = computeUpgradeDepths(
                defs = defs,
                directConstructibleIds = buildersConstructingTarget.keys,
                forwardCandidates = forwardCandidateEdges,
                incomingCounts = incomingForwardUpgradeCount,
            )
            val forwardUpgradesBySource = LinkedHashMap<String, List<AiUpgradeEdge>>()
            val reachableViaUpgrade = LinkedHashSet<String>()
            for ((srcId, edges) in forwardCandidateEdges) {
                val srcDepth = upgradeDepthById[srcId] ?: continue
                val filtered = edges.filter { edge ->
                    val dstDepth = upgradeDepthById[edge.targetTypeId] ?: return@filter false
                    dstDepth > srcDepth
                }
                if (filtered.isNotEmpty()) {
                    forwardUpgradesBySource[srcId] = Collections.unmodifiableList(filtered)
                    for (e in filtered) reachableViaUpgrade += e.targetTypeId
                }
            }

            fun isReachableBuilding(id: String, def: UnitDefinition): Boolean =
                def.building != null &&
                    def.attachmentModule == null &&
                    !def.isDeployableBuildingForm &&
                    (buildersConstructingTarget.containsKey(id) || id in reachableViaUpgrade)

            // 3. Identify Experimental vs Domain Factories first (needed for unit tier inference)
            val experimentalFactoryIds = HashSet<String>()
            for ((id, def) in defs) {
                if (!isReachableBuilding(id, def)) continue
                val prod = def.production ?: continue
                val intro = introspections.getValue(id)
                if (prod.exitProfile == FactoryExitProfile.NATIVE_EXPERIMENTAL) {
                    experimentalFactoryIds += id
                    continue
                }
                val productCosts = prod.unitTypeIds.mapNotNull { pid -> introspections[pid]?.cost }.sorted()
                if (intro.cost >= EXPERIMENTAL_FACTORY_MIN_PRICE && productCosts.isNotEmpty()) {
                    val median = productCosts[productCosts.size / 2]
                    if (median >= EXPERIMENTAL_PRODUCT_MEDIAN_MIN_PRICE) {
                        experimentalFactoryIds += id
                    }
                }
            }

            fun inferBuildingTier(id: String, def: UnitDefinition, intro: AiUnitIntrospection): AiUnitTier {
                if (id in experimentalFactoryIds) return AiUnitTier.EXPERIMENTAL
                if (def.nuclearSilo?.kind == NuclearSiloKind.LAUNCHER || intro.cost >= EXPERIMENTAL_UNIT_STANDALONE_MIN_PRICE) {
                    return AiUnitTier.EXPERIMENTAL
                }
                val depth = upgradeDepthById[id] ?: 0
                return when {
                    def.techLevel >= 3 || depth >= 2 || intro.cost >= 9_500L -> AiUnitTier.T3
                    def.techLevel >= 2 || depth >= 1 || intro.cost >= 2_500L -> AiUnitTier.T2
                    else -> AiUnitTier.T1
                }
            }

            // 4. Classify Mobile Builders (excluding stationary deployed forms & mobile unit crafts)
            val builderList = ArrayList<AiBuilderRoleEntry>()
            for ((id, def) in defs) {
                if (def.building != null ||
                    def.attachmentModule != null ||
                    def.isDeployableBuildingForm ||
                    def.movement.type == MovementType.NONE
                ) continue
                val builderProf = def.builder ?: continue
                val constructible = builderProf.buildingTypeIds.filterTo(LinkedHashSet()) { tid ->
                    val tDef = defs[tid]
                    tDef != null && tDef.building != null && def.canConstruct(tDef)
                }
                if (constructible.isEmpty()) continue
                val intro = introspections.getValue(id)
                val prods = producersOfUnit[id].orEmpty()
                val tier = when {
                    prods.isNotEmpty() && prods.all { it in experimentalFactoryIds } -> AiUnitTier.EXPERIMENTAL
                    intro.cost >= EXPERIMENTAL_UNIT_STANDALONE_MIN_PRICE -> AiUnitTier.EXPERIMENTAL
                    def.techLevel >= 3 || intro.cost >= T3_UNIT_MIN_PRICE -> AiUnitTier.T3
                    def.techLevel >= 2 || intro.cost >= T2_UNIT_MIN_PRICE -> AiUnitTier.T2
                    else -> AiUnitTier.T1
                }
                builderList += AiBuilderRoleEntry(
                    unitId = id,
                    definition = def,
                    introspection = intro,
                    domain = AiCombatDomain.forUnit(def),
                    tier = tier,
                    constructibleBuildingIds = Collections.unmodifiableSet(constructible),
                    producerIds = Collections.unmodifiableSet(LinkedHashSet(prods)),
                )
            }
            builderList.sortWith(
                compareBy<AiBuilderRoleEntry> { it.tier.level }
                    .thenBy { it.introspection.cost }
                    .thenBy { it.unitId },
            )

            // 5. Classify Factories & Command Bases
            val factoryList = ArrayList<AiFactoryRoleEntry>()
            val commandBaseList = ArrayList<AiFactoryRoleEntry>()
            for ((id, def) in defs) {
                if (def.building == null || def.attachmentModule != null || def.isDeployableBuildingForm) continue
                val prod = def.production ?: continue
                val intro = introspections.getValue(id)
                val directBuilders = buildersConstructingTarget[id].orEmpty()
                val reachable = isReachableBuilding(id, def)
                val lineUnitIds = collectTransitiveProducedUnits(id, defs, forwardUpgradesBySource)
                val combatDomains = LinkedHashSet<AiCombatDomain>()
                for (uId in lineUnitIds) {
                    val uDef = defs[uId] ?: continue
                    val uIntro = introspections.getValue(uId)
                    if (uDef.building == null && uDef.attachmentModule == null &&
                        (uIntro.canAttackUnits || uDef.attachmentLayout != null || (uDef.builder == null && uDef.transport == null))
                    ) {
                        combatDomains += AiCombatDomain.forUnit(uDef)
                    }
                }
                val category = inferFactoryCategory(id, def, lineUnitIds, defs, introspections, experimentalFactoryIds)
                val depth = upgradeDepthById[id] ?: 0
                val entry = AiFactoryRoleEntry(
                    unitId = id,
                    definition = def,
                    introspection = intro,
                    category = category,
                    foundationMovementType = def.foundationMovementType,
                    tier = inferBuildingTier(id, def, intro),
                    upgradeDepth = depth,
                    directlyConstructibleByBuilderIds = Collections.unmodifiableSet(LinkedHashSet(directBuilders)),
                    producedUnitIds = Collections.unmodifiableList(ArrayList(prod.unitTypeIds)),
                    supportedCombatDomains = Collections.unmodifiableSet(combatDomains),
                    forwardUpgrades = forwardUpgradesBySource[id].orEmpty(),
                )
                if (reachable) {
                    factoryList += entry
                } else if (intro.passiveIncomePerSecond > 0.0 || prod.unitTypeIds.any { pid -> defs[pid]?.builder != null }) {
                    commandBaseList += entry
                }
            }
            val factorySort = compareBy<AiFactoryRoleEntry> { it.tier.level }
                .thenBy { it.upgradeDepth }
                .thenBy { it.introspection.cost }
                .thenBy { it.unitId }
            factoryList.sortWith(factorySort)
            commandBaseList.sortWith(factorySort)
            val factoryTierById = (factoryList + commandBaseList).associate { it.unitId to it.tier }

            // 6. Classify Mobile Combat & Scout Units (including non-producible starting/sandbox units)
            val combatList = ArrayList<AiCombatUnitEntry>()
            val scoutList = ArrayList<AiCombatUnitEntry>()
            for ((id, def) in defs) {
                if (def.building != null || def.attachmentModule != null || def.isDeployableBuildingForm) continue
                val prods = producersOfUnit[id].orEmpty()
                val intro = introspections.getValue(id)
                val hasCombatChassisRole = intro.canAttackUnits || def.attachmentLayout != null
                val isUnarmedBuilder = !hasCombatChassisRole && def.builder != null
                val isUnarmedPureTransport = !hasCombatChassisRole && def.transport != null && def.production == null
                if (isUnarmedBuilder || isUnarmedPureTransport) continue

                val isDedicatedScout = !hasCombatChassisRole && prods.isNotEmpty() &&
                    def.builder == null && def.transport == null && intro.moveSpeed >= 0.8
                if (!hasCombatChassisRole && !isDedicatedScout) continue

                val tier = inferMobileUnitTier(def, intro, prods, experimentalFactoryIds, factoryTierById)
                val domain = AiCombatDomain.forUnit(def)
                val effectiveCost = maxOf(100.0, intro.cost.toDouble())
                val efficiency = (intro.effectiveDps * 12.0 + (intro.maxHp + intro.shieldCapacity) * 0.35) / effectiveCost
                val entry = AiCombatUnitEntry(
                    unitId = id,
                    definition = def,
                    introspection = intro,
                    domain = domain,
                    tier = tier,
                    canAttackLand = intro.canAttackLandUnits || def.attachmentLayout != null,
                    canAttackAir = intro.canAttackFlyingUnits,
                    canAttackUnderwater = intro.canAttackUnderwaterUnits,
                    isDedicatedScout = isDedicatedScout,
                    hasAttachmentSlots = def.attachmentLayout != null,
                    costEfficiencyScore = efficiency,
                    producerIds = Collections.unmodifiableSet(LinkedHashSet(prods)),
                )
                if (hasCombatChassisRole) {
                    combatList += entry
                }
                if (prods.isNotEmpty() &&
                    (isDedicatedScout || (tier == AiUnitTier.T1 && intro.moveSpeed >= 1.1 && intro.cost <= 800L))
                ) {
                    scoutList += entry
                }
            }
            combatList.sortWith(
                compareBy<AiCombatUnitEntry> { it.tier.level }
                    .thenBy { it.introspection.cost }
                    .thenBy { it.unitId },
            )
            scoutList.sortWith(
                compareBy<AiCombatUnitEntry> { if (it.isDedicatedScout) 0 else 1 }
                    .thenBy { it.introspection.cost }
                    .thenByDescending { it.introspection.moveSpeed * it.introspection.fogOfWarSightRange }
                    .thenBy { it.unitId },
            )

            // 7. Classify Economy, Defense, Support & Strategic Buildings
            val extractorList = ArrayList<AiBuildingRoleEntry>()
            val generatorList = ArrayList<AiBuildingRoleEntry>()
            val aaTurretList = ArrayList<AiBuildingRoleEntry>()
            val groundTurretList = ArrayList<AiBuildingRoleEntry>()
            val pointDefenseList = ArrayList<AiBuildingRoleEntry>()
            val repairBayList = ArrayList<AiBuildingRoleEntry>()
            val nukeLauncherList = ArrayList<AiBuildingRoleEntry>()
            val antiNukeList = ArrayList<AiBuildingRoleEntry>()

            for ((id, def) in defs) {
                if (!isReachableBuilding(id, def)) continue
                if (def.production != null) continue
                val bld = checkNotNull(def.building)
                val intro = introspections.getValue(id)
                val entry = AiBuildingRoleEntry(
                    unitId = id,
                    definition = def,
                    introspection = intro,
                    foundationMovementType = def.foundationMovementType,
                    tier = inferBuildingTier(id, def, intro),
                    upgradeDepth = upgradeDepthById[id] ?: 0,
                    directlyConstructibleByBuilderIds = Collections.unmodifiableSet(
                        LinkedHashSet(buildersConstructingTarget[id].orEmpty()),
                    ),
                    forwardUpgrades = forwardUpgradesBySource[id].orEmpty(),
                )
                val isNukeLauncher = def.nuclearSilo?.kind == NuclearSiloKind.LAUNCHER ||
                    def.customActions?.actions?.any { it.groundLaunch != null && it.groundLaunch.price >= 5_000L } == true
                val isAntiNuke = def.nuclearSilo?.kind == NuclearSiloKind.INTERCEPTOR ||
                    (!isNukeLauncher && def.pointDefense == null && !intro.canAttackLandUnits &&
                        intro.nuclearOrdnanceCost != null && intro.nuclearOrdnanceRange != null)
                val isRepairBay = def.maintenance == MaintenanceProfile.NATIVE_REPAIR_BAY ||
                    def.authoredMaintenance?.canRepairUnits == true

                when {
                    bld.requiresResourcePool -> extractorList += entry
                    isNukeLauncher -> nukeLauncherList += entry
                    isAntiNuke -> antiNukeList += entry
                    isRepairBay -> repairBayList += entry
                    intro.passiveIncomePerSecond > 0.0 && !intro.canAttackUnits -> generatorList += entry
                    def.pointDefense != null && !intro.canAttackUnits -> pointDefenseList += entry
                    intro.canAttackFlyingUnits && !intro.canAttackLandUnits -> aaTurretList += entry
                    intro.canAttackUnits -> groundTurretList += entry
                }
            }

            val buildingSort = compareBy<AiBuildingRoleEntry> { it.upgradeDepth }
                .thenBy { it.tier.level }
                .thenBy { it.introspection.cost }
                .thenBy { it.unitId }
            extractorList.sortWith(buildingSort)
            generatorList.sortWith(buildingSort)
            aaTurretList.sortWith(buildingSort)
            groundTurretList.sortWith(buildingSort)
            pointDefenseList.sortWith(buildingSort)
            repairBayList.sortWith(buildingSort)
            nukeLauncherList.sortWith(buildingSort)
            antiNukeList.sortWith(buildingSort)

            // 8. Index Attachment Slot Turret Install Options (for experimental carriers/spiders with slots)
            val attachmentInstalls = LinkedHashMap<String, List<AiAttachmentInstallOption>>()
            for ((id, def) in defs) {
                val modProf = def.attachmentModule ?: continue
                val options = ArrayList<AiAttachmentInstallOption>()
                for (inst in modProf.installs) {
                    val targetIntro = introspections[inst.targetTypeId] ?: continue
                    if (!targetIntro.canAttackUnits) continue
                    options += AiAttachmentInstallOption(
                        emptySlotTypeId = id,
                        actionId = inst.action,
                        targetModuleTypeId = inst.targetTypeId,
                        price = inst.cost,
                        canAttackLand = targetIntro.canAttackLandUnits,
                        canAttackAir = targetIntro.canAttackFlyingUnits,
                        effectiveDps = targetIntro.effectiveDps,
                    )
                }
                if (options.isEmpty()) {
                    for (act in def.customActions?.actions.orEmpty()) {
                        val targetId = act.targetTypeId ?: continue
                        if (targetId == id || act.automatic != null || !act.visible) continue
                        val targetIntro = introspections[targetId] ?: continue
                        if (!targetIntro.canAttackUnits) continue
                        options += AiAttachmentInstallOption(
                            emptySlotTypeId = id,
                            actionId = act.actionId,
                            targetModuleTypeId = targetId,
                            price = targetIntro.cost,
                            canAttackLand = targetIntro.canAttackLandUnits,
                            canAttackAir = targetIntro.canAttackFlyingUnits,
                            effectiveDps = targetIntro.effectiveDps,
                        )
                    }
                }
                if (options.isNotEmpty()) {
                    options.sortWith(compareBy<AiAttachmentInstallOption> { it.price }.thenByDescending { it.effectiveDps })
                    attachmentInstalls[id] = Collections.unmodifiableList(options)
                }
            }

            val domainProfile = AiDomainProfile.analyze(context)

            fun selectBaseRoots(entries: List<AiBuildingRoleEntry>): List<AiBuildingRoleEntry> {
                val depthZero = entries.filter { it.isDirectlyConstructible && it.upgradeDepth == 0 }
                return depthZero.ifEmpty { entries.filter { it.isDirectlyConstructible } }
            }
            val rootFactoryEntries = factoryList.filter { it.isDirectlyConstructible && it.upgradeDepth == 0 }
                .ifEmpty { factoryList.filter { it.isDirectlyConstructible } }

            return AiRosterIndex(
                builders = Collections.unmodifiableList(builderList),
                extractors = Collections.unmodifiableList(extractorList),
                rootExtractors = Collections.unmodifiableList(selectBaseRoots(extractorList)),
                passiveGenerators = Collections.unmodifiableList(generatorList),
                rootPassiveGenerators = Collections.unmodifiableList(selectBaseRoots(generatorList)),
                factories = Collections.unmodifiableList(factoryList),
                rootFactories = Collections.unmodifiableList(rootFactoryEntries),
                commandBases = Collections.unmodifiableList(commandBaseList),
                combatUnits = Collections.unmodifiableList(combatList),
                scoutUnits = Collections.unmodifiableList(scoutList),
                antiAirTurrets = Collections.unmodifiableList(aaTurretList),
                rootAntiAirTurrets = Collections.unmodifiableList(selectBaseRoots(aaTurretList)),
                groundTurrets = Collections.unmodifiableList(groundTurretList),
                rootGroundTurrets = Collections.unmodifiableList(selectBaseRoots(groundTurretList)),
                pointDefenseBuildings = Collections.unmodifiableList(pointDefenseList),
                repairBays = Collections.unmodifiableList(repairBayList),
                nukeLaunchers = Collections.unmodifiableList(nukeLauncherList),
                antiNukeInterceptors = Collections.unmodifiableList(antiNukeList),
                forwardUpgradesBySourceId = Collections.unmodifiableMap(forwardUpgradesBySource),
                attachmentTurretInstallsBySlotId = Collections.unmodifiableMap(attachmentInstalls),
                initialDomainProfile = domainProfile,
            )
        }

        private fun computeUpgradeDepths(
            defs: Map<String, UnitDefinition>,
            directConstructibleIds: Set<String>,
            forwardCandidates: Map<String, List<AiUpgradeEdge>>,
            incomingCounts: Map<String, Int>,
        ): Map<String, Int> {
            val depths = HashMap<String, Int>(defs.size)
            val queue = ArrayDeque<String>()

            // True base-tier origins have zero forward-upgrade predecessors and are directly constructible
            for (rootId in directConstructibleIds) {
                if (defs[rootId]?.building != null && (incomingCounts[rootId] ?: 0) == 0) {
                    depths[rootId] = 0
                    queue.addLast(rootId)
                }
            }
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                val curDepth = depths.getValue(cur)
                for (edge in forwardCandidates[cur].orEmpty()) {
                    if (!depths.containsKey(edge.targetTypeId)) {
                        depths[edge.targetTypeId] = curDepth + 1
                        queue.addLast(edge.targetTypeId)
                    }
                }
            }
            // Fallback for any constructible building whose predecessor was not constructible in this pack
            for (rootId in directConstructibleIds.sortedBy { defs[it]?.techLevel ?: 1 }) {
                if (defs[rootId]?.building != null && !depths.containsKey(rootId)) {
                    depths[rootId] = 0
                    queue.addLast(rootId)
                    while (queue.isNotEmpty()) {
                        val cur = queue.removeFirst()
                        val curDepth = depths.getValue(cur)
                        for (edge in forwardCandidates[cur].orEmpty()) {
                            if (!depths.containsKey(edge.targetTypeId)) {
                                depths[edge.targetTypeId] = curDepth + 1
                                queue.addLast(edge.targetTypeId)
                            }
                        }
                    }
                }
            }
            return depths
        }

        private fun isIntrinsicForwardUpgrade(
            srcDef: UnitDefinition,
            srcIntro: AiUnitIntrospection,
            dstDef: UnitDefinition,
            dstIntro: AiUnitIntrospection,
            edge: AiUpgradeEdge,
        ): Boolean {
            if (dstDef.techLevel != srcDef.techLevel) {
                return dstDef.techLevel > srcDef.techLevel
            }
            if (edge.price <= 0L) return false
            val srcScore = buildingIntrinsicValue(srcDef, srcIntro)
            val dstScore = buildingIntrinsicValue(dstDef, dstIntro)
            if (dstScore > srcScore) return true
            val srcDurability = srcIntro.maxHp + srcIntro.shieldCapacity
            val dstDurability = dstIntro.maxHp + dstIntro.shieldCapacity
            return dstDurability > srcDurability
        }

        private fun buildingIntrinsicValue(def: UnitDefinition, intro: AiUnitIntrospection): Double =
            intro.cost.toDouble() +
                intro.passiveIncomePerSecond * 600.0 +
                intro.effectiveDps * 25.0 +
                intro.shieldCapacity * 1.5 +
                (def.production?.unitTypeIds?.size ?: 0) * 400.0

        private fun collectTransitiveProducedUnits(
            rootFactoryId: String,
            defs: Map<String, UnitDefinition>,
            forwardUpgrades: Map<String, List<AiUpgradeEdge>>,
        ): Set<String> {
            val result = LinkedHashSet<String>()
            val visitedFactories = HashSet<String>()
            val queue = ArrayDeque<String>()
            visitedFactories += rootFactoryId
            queue.addLast(rootFactoryId)
            while (queue.isNotEmpty()) {
                val fid = queue.removeFirst()
                defs[fid]?.production?.unitTypeIds?.let(result::addAll)
                for (edge in forwardUpgrades[fid].orEmpty()) {
                    if (visitedFactories.add(edge.targetTypeId)) {
                        queue.addLast(edge.targetTypeId)
                    }
                }
            }
            return result
        }

        private fun inferFactoryCategory(
            factoryId: String,
            def: UnitDefinition,
            transitiveUnitIds: Set<String>,
            defs: Map<String, UnitDefinition>,
            introspections: Map<String, AiUnitIntrospection>,
            experimentalFactoryIds: Set<String>,
        ): AiFactoryCategory {
            if (factoryId in experimentalFactoryIds) return AiFactoryCategory.EXPERIMENTAL
            val prod = checkNotNull(def.production)
            if (def.foundationMovementType == MovementType.WATER || prod.exitProfile == FactoryExitProfile.NATIVE_SEA) {
                return AiFactoryCategory.SEA
            }
            if (prod.exitProfile == FactoryExitProfile.NATIVE_AIR) {
                return AiFactoryCategory.AIR
            }
            if (prod.exitProfile == FactoryExitProfile.CUSTOM_MECH) {
                return AiFactoryCategory.MECH_OR_SPECIAL
            }
            var airCount = 0
            var waterCount = 0
            var cliffOrMechCount = 0
            var totalCombat = 0
            for (uid in transitiveUnitIds) {
                val uDef = defs[uid] ?: continue
                val uIntro = introspections[uid] ?: continue
                if (!uIntro.canAttackUnits && uDef.builder != null) continue
                totalCombat++
                when (uDef.movement.type) {
                    MovementType.AIR -> airCount++
                    MovementType.WATER -> waterCount++
                    MovementType.OVER_CLIFF -> cliffOrMechCount++
                    else -> if (uDef.mech != null) cliffOrMechCount++
                }
            }
            return when {
                totalCombat > 0 && waterCount * 2 >= totalCombat -> AiFactoryCategory.SEA
                totalCombat > 0 && airCount * 2 >= totalCombat -> AiFactoryCategory.AIR
                totalCombat > 0 && cliffOrMechCount * 2 >= totalCombat -> AiFactoryCategory.MECH_OR_SPECIAL
                else -> AiFactoryCategory.LAND
            }
        }

        private fun inferMobileUnitTier(
            def: UnitDefinition,
            intro: AiUnitIntrospection,
            producerIds: Set<String>,
            experimentalFactoryIds: Set<String>,
            factoryTierById: Map<String, AiUnitTier>,
        ): AiUnitTier {
            val fromExperimentalFactory = producerIds.isNotEmpty() && producerIds.all { it in experimentalFactoryIds }
            if (fromExperimentalFactory || def.attachmentLayout != null || intro.cost >= EXPERIMENTAL_UNIT_STANDALONE_MIN_PRICE) {
                return AiUnitTier.EXPERIMENTAL
            }
            val minProducerTier = producerIds.mapNotNull { factoryTierById[it]?.level }.minOrNull() ?: 1
            if (def.techLevel >= 3 || minProducerTier >= 3 || intro.cost >= T3_UNIT_MIN_PRICE) {
                return AiUnitTier.T3
            }
            if (def.techLevel >= 2 || minProducerTier >= 2 || intro.cost >= T2_UNIT_MIN_PRICE) {
                return AiUnitTier.T2
            }
            return AiUnitTier.T1
        }
    }
}
