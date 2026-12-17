package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.canConstruct
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.FactoryQueueObservation
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProduceAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UpgradeAction
import kotlin.math.max
import kotlin.math.min

/**
 * Shared mutable step state passed across macro economy priority phases P1–P4.
 */
internal class MacroEconomyStepState(
    val context: AiMatchContext,
    val roster: AiRosterIndex,
    val profile: BasicAiProfile,
    val observation: PlayerObservation,
    val sink: AiCommandSink,
    val hints: AiTacticalProductionHints,
    val partition: AiStepUnitPartition,
    val homeAnchor: Position,
    val domainProfile: AiDomainProfile,
    val budget: AiEconomyBudget,
    val factoryQueuesById: Map<String, FactoryQueueObservation>,
    val upgradingBuildingIds: HashSet<String>,
    val inTransitCountsByType: HashMap<String, Int>,
    val activeCooldownCells: HashSet<Long>,
    val idleBuilders: ArrayList<UnitObservation>,
    var totalLiveOrQueuedBuilders: Int,
    var totalExtractors: Int,
    var totalFactories: Int,
    val ownCombatCount: Int,
) {
    fun countLiveAndPending(liveList: List<UnitObservation>, roleIds: Set<String>): Int =
        liveList.size + inTransitCountsByType.entries.sumOf { (tid, cnt) -> if (tid in roleIds) cnt else 0 }

    fun hasUpgradedFactory(): Boolean = partition.ownAllFactories.any { u ->
        (roster.factoryEntry(u.typeId)?.upgradeDepth ?: 0) > 0 || u.unitId in upgradingBuildingIds
    }

    fun hasUpgradedExtractor(): Boolean = partition.ownExtractors.any { u ->
        (roster.extractors.firstOrNull { it.unitId == u.typeId }?.upgradeDepth ?: 0) > 0
    }
}

/**
 * Macro P1–P2 economy helper owning resource-pool claiming, cross-water builder training,
 * extractor/generator upgrades, and root factory category ordering extracted from [AiEconomyExpansionPolicy].
 */
internal class AiEarlyResourceAndCrossWaterPolicy(
    private val construction: AiConstructionDispatcher,
    private val production: AiFactoryProductionDirector,
) {
    /**
     * P1: Claim safe resource pools with root extractors, ramp secondary builders, and guarantee
     * the first combat factory before greedy P2 economy upgrades.
     */
    fun runP1ExtractorsBuildersAndFirstFactory(state: MacroEconomyStepState) {
        val context = state.context
        val roster = state.roster
        val profile = state.profile
        val observation = state.observation
        val budget = state.budget
        val domainProfile = state.domainProfile
        val ownCombatCount = state.ownCombatCount
        val hasUpgradedFactoryEarly = state.hasUpgradedFactory()

        val hasLiveCrossWaterBuilder = state.partition.ownBuilders.any { b ->
            val d = context.unitDefinitions[b.typeId]
            d != null && AiCombatDomain.forUnit(d).canCrossWater
        }
        val hasUnreachableIslandPool = if (state.totalExtractors < profile.maxExtractors &&
            (domainProfile.hasNavigableWaterNearBase || state.totalFactories >= 1)
        ) {
            construction.hasKnownPoolUnreachableByPureLandBuilders(
                context = context,
                roster = roster,
                observation = observation,
                homeAnchor = state.homeAnchor,
                ownBuilders = state.partition.ownBuilders,
                excludedCells = state.activeCooldownCells,
            )
        } else {
            false
        }

        val isLargeEconomyMap = max(observation.mapWidthTiles, observation.mapHeightTiles) > 96
        val openingCap = when {
            budget.isHighFundsSurplus -> profile.maxExtractors
            state.totalFactories == 0 -> min(profile.maxExtractors, 2)
            !domainProfile.hasLandRouteToAnyEnemySpawn && ownCombatCount < 2 -> min(profile.maxExtractors, 2)
            profile.difficulty == BasicAiDifficulty.EASY -> when {
                isLargeEconomyMap -> when {
                    ownCombatCount < 4 -> min(profile.maxExtractors, 2)
                    ownCombatCount < 8 -> min(profile.maxExtractors, 3)
                    else -> profile.maxExtractors
                }
                ownCombatCount < 10 -> min(profile.maxExtractors, 2)
                ownCombatCount < 14 -> min(profile.maxExtractors, 3)
                else -> profile.maxExtractors
            }
            profile.difficulty == BasicAiDifficulty.NORMAL -> when {
                isLargeEconomyMap -> when {
                    state.totalFactories < 2 || ownCombatCount < 4 -> min(profile.maxExtractors, 2)
                    !hasUpgradedFactoryEarly || ownCombatCount < 8 -> min(profile.maxExtractors, 4)
                    ownCombatCount < 12 -> min(profile.maxExtractors, 6)
                    else -> profile.maxExtractors
                }
                state.totalFactories < 2 || !hasUpgradedFactoryEarly || ownCombatCount < 12 -> min(profile.maxExtractors, 2)
                ownCombatCount < 16 -> min(profile.maxExtractors, 4)
                ownCombatCount < 20 -> min(profile.maxExtractors, 6)
                else -> profile.maxExtractors
            }
            state.totalFactories < 2 -> min(profile.maxExtractors, 3)
            !hasUpgradedFactoryEarly && ownCombatCount < 3 -> min(profile.maxExtractors, 3)
            !hasUpgradedFactoryEarly || ownCombatCount < 5 -> min(profile.maxExtractors, 4)
            else -> profile.maxExtractors
        }
        val baseExtractorCap = if (state.totalFactories == 0) openingCap else
            min(profile.maxExtractors, openingCap + ((profile.personality.weights.expansion - 0.5) * 4).toInt().coerceAtLeast(0))
        val effectiveExtractorCap = if (hasLiveCrossWaterBuilder && hasUnreachableIslandPool &&
            state.totalFactories >= 1 && (ownCombatCount >= 2 || budget.unreservedCredits >= 900.0)
        ) {
            min(profile.maxExtractors, max(baseExtractorCap, state.totalExtractors + 1))
        } else {
            baseExtractorCap
        }
        while (state.totalExtractors < effectiveExtractorCap && state.idleBuilders.isNotEmpty()) {
            val placed = construction.tryBuildExtractorOnPool(
                context = context,
                roster = roster,
                observation = observation,
                budget = budget,
                homeAnchor = state.homeAnchor,
                idleBuilders = state.idleBuilders,
                excludedCells = state.activeCooldownCells,
                sink = state.sink,
                reserveCrossWaterBuilders = hasUnreachableIslandPool,
            )
            if (!placed) break
            state.totalExtractors += 1
        }

        val desiredBuilders = when {
            budget.isHighFundsSurplus -> profile.targetBuilders + profile.highFundsBonusBuilders
            state.totalFactories < 2 || ownCombatCount < 6 -> min(2, profile.targetBuilders)
            else -> profile.targetBuilders
        }
        if (state.totalLiveOrQueuedBuilders < desiredBuilders) {
            val defs = context.unitDefinitions
            val builderProducers = state.partition.ownCompletedCommandBases.ifEmpty { state.partition.ownCompletedFactories }
            val maxToQueue = if (budget.isHighFundsSurplus) 2 else 1
            var queuedNow = 0
            for (producer in builderProducers) {
                if (queuedNow >= maxToQueue || state.totalLiveOrQueuedBuilders >= desiredBuilders) break
                if (producer.unitId in state.upgradingBuildingIds) continue
                val fq = state.factoryQueuesById[producer.unitId]
                if ((fq?.items?.size ?: 0) >= 2) continue
                val pDef = defs[producer.typeId] ?: continue
                val bEntry = roster.builders.firstOrNull {
                    it.tier == AiUnitTier.T1 && it.unitId in pDef.production?.unitTypeIds.orEmpty()
                } ?: roster.builders.firstOrNull { it.unitId in pDef.production?.unitTypeIds.orEmpty() } ?: continue
                val burn = AiEconomyBudget.estimateProductionBurnPerSec(bEntry.definition, pDef.production?.speedMultiplier ?: 1f)
                if (!budget.canAuthorize(bEntry.introspection.cost, burn, AiSpendPriority.P2_ECONOMY_UPGRADE)) continue
                val res = state.sink.submit(
                    ProduceAction(
                        actionId = state.sink.nextActionId("ai-prod"),
                        actorPlayerId = context.playerId,
                        unitId = producer.unitId,
                        productionTypeId = bEntry.unitId,
                        unitNonce = production.nextHex32Nonce(context, observation.stepIndex),
                        world = state.sink.world,
                    ),
                )
                if (res is ActionResult.Accepted) {
                    budget.recordImmediateSpend(bEntry.introspection.cost, burn)
                    state.totalLiveOrQueuedBuilders += 1
                    queuedNow += 1
                }
            }
        }

        ensureCrossWaterBuilderIfNeeded(state, hasUnreachableIslandPool)

        if (state.totalFactories == 0 && state.idleBuilders.isNotEmpty()) {
            val firstCandidates = selectDesiredRootFactories(
                roster = roster,
                domainProfile = domainProfile,
                ownFactories = state.partition.ownAllFactories,
                inTransitByType = state.inTransitCountsByType,
                budget = budget,
                profile = profile,
            )
            for (firstFacEntry in firstCandidates) {
                when (construction.tryConstructBuildingWithOutcome(
                    context = context,
                    roster = roster,
                    observation = observation,
                    budget = budget,
                    buildingEntryId = firstFacEntry.unitId,
                    buildingDef = firstFacEntry.definition,
                    role = AiPlacementRole.FACTORY,
                    priority = AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION,
                    baseAnchor = state.homeAnchor,
                    threatTarget = state.hints.primaryFrontTarget,
                    idleBuilders = state.idleBuilders,
                    excludedCells = state.activeCooldownCells,
                    sink = state.sink,
                )) {
                    AiConstructionDispatcher.BuildAttemptOutcome.ACCEPTED -> {
                        state.inTransitCountsByType[firstFacEntry.unitId] =
                            (state.inTransitCountsByType[firstFacEntry.unitId] ?: 0) + 1
                        state.totalFactories += 1
                        break
                    }
                    AiConstructionDispatcher.BuildAttemptOutcome.BUDGET_HOLD -> break
                    AiConstructionDispatcher.BuildAttemptOutcome.NO_SITE_OR_BUILDER -> continue
                }
            }
        }
    }

    private fun ensureCrossWaterBuilderIfNeeded(
        state: MacroEconomyStepState,
        hasUnreachableIslandPool: Boolean,
    ) {
        val domainProfile = state.domainProfile
        if (!domainProfile.hasNavigableWaterNearBase && !hasUnreachableIslandPool) return
        if (state.totalFactories == 0 && !hasUnreachableIslandPool) return

        val defs = state.context.unitDefinitions
        val roster = state.roster
        val profile = state.profile
        val budget = state.budget
        val crossWaterBuilderIds = roster.builders
            .filter { AiCombatDomain.forUnit(it.definition).canCrossWater }
            .mapTo(HashSet()) { it.unitId }
        if (crossWaterBuilderIds.isEmpty()) return

        val liveCrossWater = state.partition.ownBuilders.count { it.typeId in crossWaterBuilderIds }
        val queuedCrossWater = state.observation.factoryQueues.sumOf { fq ->
            fq.items.count { it.typeId in crossWaterBuilderIds }
        }
        val ownNavalCombatCount = state.partition.ownAlive.count { u ->
            val e = roster.combatEntry(u.typeId)
            e != null && isMainlineCombatEntry(roster, e) && e.domain == AiCombatDomain.NAVAL
        }
        val isLargeMaritimeMap = max(state.observation.mapWidthTiles, state.observation.mapHeightTiles) > 96
        val desiredCrossWater = when {
            hasUnreachableIslandPool && budget.isHighFundsSurplus && ownNavalCombatCount >= 4 &&
                profile.difficulty == BasicAiDifficulty.HARD -> 2
            hasUnreachableIslandPool && (state.ownCombatCount >= 2 || budget.unreservedCredits >= 1_200.0) -> 1
            !domainProfile.hasNavigableWaterNearBase || !isLargeMaritimeMap -> 0
            ownNavalCombatCount >= 4 && (budget.isHighFundsSurplus || budget.unreservedCredits >= 2_500.0) -> 1
            else -> 0
        }
        if (liveCrossWater + queuedCrossWater >= desiredCrossWater) return

        val allProducers = state.partition.ownCompletedFactories + state.partition.ownCompletedCommandBases
        if (allProducers.isEmpty()) return

        val rootExtractors = roster.rootExtractors
        var bestPair: Pair<UnitObservation, AiBuilderRoleEntry>? = null
        var bestCanExtract = false
        var bestCost = Long.MAX_VALUE
        for (producer in allProducers) {
            if (producer.unitId in state.upgradingBuildingIds) continue
            val fq = state.factoryQueuesById[producer.unitId]
            if ((fq?.items?.size ?: 0) >= 2) continue
            val pDef = defs[producer.typeId] ?: continue
            val prodIds = pDef.production?.unitTypeIds ?: continue
            for (bEntry in roster.builders) {
                if (bEntry.unitId !in crossWaterBuilderIds || bEntry.unitId !in prodIds) continue
                if (bEntry.tier.level > profile.maxTechTier.level) continue
                val canExtract = rootExtractors.any { ext -> bEntry.definition.canConstruct(ext.definition) }
                val cost = bEntry.introspection.cost
                val burn = AiEconomyBudget.estimateProductionBurnPerSec(
                    bEntry.definition,
                    pDef.production.speedMultiplier,
                )
                if (!budget.canAuthorize(cost, burn, AiSpendPriority.P2_ECONOMY_UPGRADE)) continue
                val better = bestPair == null ||
                    (canExtract && !bestCanExtract) ||
                    (canExtract == bestCanExtract && cost < bestCost)
                if (better) {
                    bestPair = producer to bEntry
                    bestCanExtract = canExtract
                    bestCost = cost
                }
            }
        }
        val (producer, bEntry) = bestPair ?: return
        val pDef = defs.getValue(producer.typeId)
        val burn = AiEconomyBudget.estimateProductionBurnPerSec(
            bEntry.definition,
            pDef.production?.speedMultiplier ?: 1f,
        )
        val res = state.sink.submit(
            ProduceAction(
                actionId = state.sink.nextActionId("ai-prod"),
                actorPlayerId = state.context.playerId,
                unitId = producer.unitId,
                productionTypeId = bEntry.unitId,
                unitNonce = production.nextHex32Nonce(state.context, state.observation.stepIndex),
                world = state.sink.world,
            ),
        )
        if (res is ActionResult.Accepted) {
            budget.recordImmediateSpend(bEntry.introspection.cost, burn)
            state.totalLiveOrQueuedBuilders += 1
        }
    }

    /**
     * P2: Safe extractor upgrades (`T1 -> T2 -> T3`), passive generator construction, and
     * passive generator upgrades.
     */
    fun runP2ExtractorAndGeneratorUpgrades(state: MacroEconomyStepState) {
        val context = state.context
        val roster = state.roster
        val profile = state.profile
        val observation = state.observation
        val budget = state.budget
        val ownExtractors = state.partition.ownExtractors
        val ownGenerators = state.partition.ownGenerators

        val hasUpgradedFactory = state.hasUpgradedFactory()
        val anyFactoryActivelyProducing = state.factoryQueuesById.values.any { it.items.isNotEmpty() }
        var upgradedOrUpgradingExtractors = ownExtractors.count { u ->
            u.unitId in state.upgradingBuildingIds ||
                (roster.extractors.firstOrNull { it.unitId == u.typeId }?.upgradeDepth ?: 0) > 0
        }
        if (profile.maxExtractorUpgradeDepth > 0 && profile.maxUpgradedExtractors > 0) {
            val completedExtractors = ownExtractors
                .filter { it.constructionProgress >= 1f && it.unitId !in state.upgradingBuildingIds }
                .sortedBy { u -> roster.extractors.firstOrNull { it.unitId == u.typeId }?.upgradeDepth ?: 0 }
            var upgradesStartedThisPass = 0
            val maxUpgradesPerPass = if (budget.isHighFundsSurplus || profile.extractorUpgradeSurplusMultiplier <= 1.50) 2 else 1
            for (ext in completedExtractors) {
                val curDepth = roster.extractors.firstOrNull { it.unitId == ext.typeId }?.upgradeDepth ?: 0
                if (curDepth >= profile.maxExtractorUpgradeDepth) continue
                if (curDepth == 0 && upgradedOrUpgradingExtractors >= profile.maxUpgradedExtractors) continue
                val edge = production.selectBestForwardUpgrade(roster, ext.typeId, profile.maxTechTier) ?: continue
                val openingExtractorUpgradeReady = state.domainProfile.hasLandRouteToAnyEnemySpawn ||
                    state.ownCombatCount >= 3 ||
                    state.totalFactories == 0
                val techReadyForExtraEcoUpgrades = hasUpgradedFactory ||
                    profile.maxTechTier.level < AiUnitTier.T2.level ||
                    state.totalFactories == 0
                val allowUpgrade = budget.isInfiniteBypass ||
                    budget.isHighFundsSurplus ||
                    (upgradedOrUpgradingExtractors == 0 && openingExtractorUpgradeReady) ||
                    (techReadyForExtraEcoUpgrades && (anyFactoryActivelyProducing || state.totalFactories == 0) &&
                        state.ownCombatCount >= 8 &&
                        budget.unreservedCredits >= edge.price * profile.extractorUpgradeSurplusMultiplier)
                if (!allowUpgrade) continue
                val burn = edge.price.toDouble() * edge.rate.toDouble() * BasicAiProfile.TICKS_PER_SECOND
                if (!budget.canAuthorize(edge.price, burn, AiSpendPriority.P2_ECONOMY_UPGRADE)) continue
                val res = state.sink.submit(
                    UpgradeAction(
                        actionId = state.sink.nextActionId("ai-upg"),
                        actorPlayerId = context.playerId,
                        unitId = ext.unitId,
                        upgradeId = edge.actionKey,
                        world = state.sink.world,
                    ),
                )
                if (res is ActionResult.Accepted) {
                    budget.recordImmediateSpend(edge.price, burn)
                    state.upgradingBuildingIds += ext.unitId
                    if (curDepth == 0) upgradedOrUpgradingExtractors += 1
                    upgradesStartedThisPass += 1
                    if (!budget.isHighFundsSurplus && upgradesStartedThisPass >= maxUpgradesPerPass) break
                }
            }
        }

        val totalGenerators = state.countLiveAndPending(ownGenerators, roster.passiveGeneratorTypeIds)
        val hasUpgradedExtractor = state.hasUpgradedExtractor()
        val zeroExtractorsAvailable = state.totalExtractors == 0 && observation.knownResourcePoolCells().isEmpty()
        val minFactoriesBeforeGenerators = if (budget.isHighFundsSurplus) min(3, profile.targetBaseFactories) else 2
        val desiredGenerators = if (budget.isHighFundsSurplus && state.totalFactories >= minFactoriesBeforeGenerators) {
            profile.targetPassiveGenerators + 2
        } else if (!budget.isHighFundsSurplus &&
            state.totalFactories >= min(minFactoriesBeforeGenerators, if (zeroExtractorsAvailable) 1 else 2) &&
            (zeroExtractorsAvailable || (hasUpgradedExtractor && hasUpgradedFactory && budget.unreservedCredits >= 4_500.0))
        ) {
            profile.targetPassiveGenerators
        } else {
            0
        }
        if (totalGenerators < desiredGenerators && state.idleBuilders.isNotEmpty()) {
            val rootGen = roster.rootPassiveGenerators.firstOrNull()
            if (rootGen != null) {
                construction.tryConstructBuilding(
                    context = context,
                    roster = roster,
                    observation = observation,
                    budget = budget,
                    buildingEntryId = rootGen.unitId,
                    buildingDef = rootGen.definition,
                    role = AiPlacementRole.ECONOMY_GENERATOR,
                    priority = AiSpendPriority.P2_ECONOMY_UPGRADE,
                    baseAnchor = state.homeAnchor,
                    threatTarget = state.hints.primaryFrontTarget,
                    idleBuilders = state.idleBuilders,
                    excludedCells = state.activeCooldownCells,
                    sink = state.sink,
                )
            }
        }

        for (gen in ownGenerators) {
            if (gen.constructionProgress < 1f || gen.unitId in state.upgradingBuildingIds) continue
            val curDepth = roster.passiveGenerators.firstOrNull { it.unitId == gen.typeId }?.upgradeDepth ?: 0
            if (curDepth >= profile.maxExtractorUpgradeDepth) continue
            val edge = production.selectBestForwardUpgrade(roster, gen.typeId, profile.maxTechTier) ?: continue
            val burn = edge.price.toDouble() * edge.rate.toDouble() * BasicAiProfile.TICKS_PER_SECOND
            if (!budget.canAuthorize(edge.price, burn, AiSpendPriority.P2_ECONOMY_UPGRADE)) continue
            val res = state.sink.submit(
                UpgradeAction(
                    actionId = state.sink.nextActionId("ai-upg"),
                    actorPlayerId = context.playerId,
                    unitId = gen.unitId,
                    upgradeId = edge.actionKey,
                    world = state.sink.world,
                ),
            )
            if (res is ActionResult.Accepted) {
                budget.recordImmediateSpend(edge.price, burn)
                state.upgradingBuildingIds += gen.unitId
                if (!budget.isHighFundsSurplus) break
            }
        }
    }

    fun selectDesiredRootFactories(
        roster: AiRosterIndex,
        domainProfile: AiDomainProfile,
        ownFactories: List<UnitObservation>,
        inTransitByType: Map<String, Int>,
        budget: AiEconomyBudget,
        profile: BasicAiProfile,
    ): List<AiFactoryRoleEntry> {
        fun countCategory(cat: AiFactoryCategory): Int {
            var count = 0
            for (u in ownFactories) {
                if (roster.factoryEntry(u.typeId)?.category == cat) count++
            }
            for ((tid, cnt) in inTransitByType) {
                if (roster.factoryEntry(tid)?.category == cat) count += cnt
            }
            return count
        }

        val landCount = countCategory(AiFactoryCategory.LAND)
        val mechCount = countCategory(AiFactoryCategory.MECH_OR_SPECIAL)
        val airCount = countCategory(AiFactoryCategory.AIR)
        val seaCount = countCategory(AiFactoryCategory.SEA)

        val desiredOrder: List<AiFactoryCategory> = when {
            !domainProfile.hasLandRouteToAnyEnemySpawn && domainProfile.allowSeaFactory -> {
                buildList {
                    if (seaCount == 0) add(AiFactoryCategory.SEA)
                    if (airCount == 0) add(AiFactoryCategory.AIR)
                    if (airCount <= seaCount) {
                        add(AiFactoryCategory.AIR)
                        add(AiFactoryCategory.SEA)
                    } else {
                        add(AiFactoryCategory.SEA)
                        add(AiFactoryCategory.AIR)
                    }
                    add(AiFactoryCategory.LAND)
                }
            }
            !domainProfile.hasLandRouteToAnyEnemySpawn && !domainProfile.allowSeaFactory -> {
                listOf(AiFactoryCategory.AIR, AiFactoryCategory.LAND, AiFactoryCategory.MECH_OR_SPECIAL)
            }
            domainProfile.hasLandRouteToAnyEnemySpawn && domainProfile.allowSeaFactory -> {
                buildList {
                    if (landCount == 0) add(AiFactoryCategory.LAND)
                    if (seaCount == 0) add(AiFactoryCategory.SEA)
                    if (airCount == 0) add(AiFactoryCategory.AIR)
                    if (profile.maxTechTier.level >= AiUnitTier.T2.level && mechCount == 0) add(AiFactoryCategory.MECH_OR_SPECIAL)
                    val byDeficit = listOf(
                        AiFactoryCategory.LAND to landCount,
                        AiFactoryCategory.SEA to seaCount,
                        AiFactoryCategory.AIR to airCount,
                        AiFactoryCategory.MECH_OR_SPECIAL to mechCount,
                    ).sortedBy { it.second }
                    for ((cat, _) in byDeficit) add(cat)
                }
            }
            else -> {
                buildList {
                    if (landCount == 0) add(AiFactoryCategory.LAND)
                    if (mechCount == 0 && profile.maxTechTier.level >= AiUnitTier.T2.level && (landCount >= 1 || budget.isHighFundsSurplus)) {
                        add(AiFactoryCategory.MECH_OR_SPECIAL)
                    }
                    if (landCount < 2) add(AiFactoryCategory.LAND)
                    if (mechCount < 2 && profile.maxTechTier.level >= AiUnitTier.T2.level && landCount >= 2) {
                        add(AiFactoryCategory.MECH_OR_SPECIAL)
                    }
                    if (airCount == 0 && (landCount + mechCount >= 4 || budget.isHighFundsSurplus)) {
                        add(AiFactoryCategory.AIR)
                    }
                    add(AiFactoryCategory.LAND)
                    add(AiFactoryCategory.MECH_OR_SPECIAL)
                    add(AiFactoryCategory.AIR)
                }
            }
        }

        val orderedUnique = LinkedHashSet<AiFactoryRoleEntry>()
        for (cat in desiredOrder) {
            if (cat == AiFactoryCategory.SEA && !domainProfile.allowSeaFactory) continue
            val candidates = roster.rootFactoriesForCategory(cat).filter { entry ->
                if (!domainProfile.allowOffensiveLandProduction && cat == AiFactoryCategory.LAND) {
                    AiCombatDomain.AMPHIBIOUS in entry.supportedCombatDomains ||
                        AiCombatDomain.AIR in entry.supportedCombatDomains
                } else true
            }
            orderedUnique.addAll(candidates)
        }
        return orderedUnique.toList()
    }
}
