package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.canConstruct
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.FactoryQueueObservation
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProduceAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.UpgradeAction
import kotlin.math.max
import kotlin.math.min

/**
 * Deep module owning macro P0–P4 economy expansion, domain-profile caching (`v0.7.10`
 * `LARGE_MAP_DOMAIN_REFRESH_INTERVAL_STEPS = 900L`), factory-category selection, and defense
 * anchor positioning (`ENG-P024-002` / `ADR-020`).
 */
internal class AiEconomyExpansionPolicy(
    private val construction: AiConstructionDispatcher,
    private val production: AiFactoryProductionDirector,
    private val reachability: AiReachabilityAndGeometry,
) {
    private class MacroEconomyStepState(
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

    private var cachedDomainProfile: AiDomainProfile? = null
    private var lastDomainRefreshStep: Long = Long.MIN_VALUE
    private var lastActiveHostileSignature: Int = Int.MIN_VALUE
    private val fallbackUnitPartition = AiStepUnitPartition()

    fun runEconomyAndBuildStep(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        sink: AiCommandSink,
        hints: AiTacticalProductionHints = AiTacticalProductionHints.NONE,
        unitPartition: AiStepUnitPartition? = null,
    ): AiStepExecutionContext? {
        val partition = unitPartition ?: fallbackUnitPartition.also { it.populate(context, roster, observation) }
        if (partition.ownAlive.isEmpty()) return null
        construction.beginEconomyStep()
        try {
            return runEconomyAndBuildStepInternal(context, roster, profile, observation, sink, hints, partition)
        } finally {
            construction.endEconomyStep()
        }
    }

    fun runRallyAndProductionStep(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        sink: AiCommandSink,
        budgetOverride: AiEconomyBudget? = null,
        domainOverride: AiDomainProfile? = null,
        hints: AiTacticalProductionHints = AiTacticalProductionHints.NONE,
        unitPartition: AiStepUnitPartition? = null,
    ): AiStepExecutionContext? = production.runRallyAndProductionStep(
        context = context,
        roster = roster,
        profile = profile,
        observation = observation,
        sink = sink,
        budgetOverride = budgetOverride,
        domainOverride = domainOverride,
        hints = hints,
        unitPartition = unitPartition,
        resolveDomainProfile = ::resolveCurrentDomainProfile,
    )

    private fun runEconomyAndBuildStepInternal(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        sink: AiCommandSink,
        hints: AiTacticalProductionHints,
        partition: AiStepUnitPartition,
    ): AiStepExecutionContext? {
        val defs = context.unitDefinitions
        val ownAlive = partition.ownAlive
        val ownBuilders = partition.ownBuilders
        val ownCompletedCommandBases = partition.ownCompletedCommandBases
        val ownCompletedFactories = partition.ownCompletedFactories

        // Graceful no-base pure-combat start fallback (`ENG-P022-003` §1 / `SPEC §3.4`)
        if (ownBuilders.isEmpty() && ownCompletedCommandBases.isEmpty() && ownCompletedFactories.isEmpty()) {
            return null
        }

        val cancelledStuckBuilderIds = construction.reconcilePendingBuildsAndCooldowns(context, observation, ownAlive, sink)
        val homeAnchor = reachability.resolveHomeAnchor(context, roster, partition)
        val domainProfile = resolveCurrentDomainProfile(
            context = context,
            roster = roster,
            observation = observation,
            homeAnchor = homeAnchor,
            extraActiveHostileAnchors = hints.activeRememberedHostileBuildingPositions(context, observation),
        )
        val budget = AiEconomyBudget.evaluate(context, roster, profile, observation)

        val factoryQueuesById = observation.factoryQueues.associateBy { it.factoryId }
        val upgradingBuildingIds = observation.upgradeQueues
            .filter { it.items.isNotEmpty() }
            .mapTo(HashSet()) { it.unitId }

        val busyBuilderIds = HashSet<String>()
        val inTransitCountsByType = HashMap<String, Int>()
        val countedBlueprintIds = HashSet<String>()
        val activeCooldownCells = construction.copyActiveCooldownCells()

        for (b in ownBuilders) {
            if (b.unitId in cancelledStuckBuilderIds) continue
            val hasBuildOrConstruct = b.tasks.any {
                it.kind == UnitTaskKind.BUILD || it.kind == UnitTaskKind.CONSTRUCT || it.kind == UnitTaskKind.RECLAIM
            }
            if (hasBuildOrConstruct) {
                busyBuilderIds += b.unitId
                for (t in b.tasks) {
                    if (t.kind == UnitTaskKind.BUILD && t.buildingTypeId != null) {
                        val bpId = t.blueprintId
                        if (bpId == null || countedBlueprintIds.add(bpId)) {
                            inTransitCountsByType[t.buildingTypeId] = (inTransitCountsByType[t.buildingTypeId] ?: 0) + 1
                        }
                        val snapped = t.snappedBuildPosition(defs) ?: t.target
                        if (snapped != null) {
                            val c = AiDomainProfile.worldToCol(snapped.x, observation.tileWidth, observation.mapWidthTiles)
                            val r = AiDomainProfile.worldToRow(snapped.y, observation.tileHeight, observation.mapHeightTiles)
                            activeCooldownCells += AiPlacementAdvisor.packCell(c, r)
                        }
                    }
                }
            }
        }
        for (bp in observation.constructionBlueprints) {
            if (bp.ownerPlayerId != context.playerId) continue
            if (countedBlueprintIds.add(bp.blueprintId)) {
                inTransitCountsByType[bp.desiredTypeId] = (inTransitCountsByType[bp.desiredTypeId] ?: 0) + 1
            }
            val c = AiDomainProfile.worldToCol(bp.position.x, observation.tileWidth, observation.mapWidthTiles)
            val r = AiDomainProfile.worldToRow(bp.position.y, observation.tileHeight, observation.mapHeightTiles)
            activeCooldownCells += AiPlacementAdvisor.packCell(c, r)
        }

        val idleBuilders = ownBuilders.filterTo(ArrayList()) { it.unitId !in busyBuilderIds }
        val initialIdleBuilderIds = idleBuilders.mapTo(LinkedHashSet()) { it.unitId }

        fun buildStepContext(freezeSpend: Boolean): AiStepExecutionContext {
            val remainingIdleIds = idleBuilders.mapTo(HashSet()) { it.unitId }
            val committedIds = LinkedHashSet<String>()
            for (bid in initialIdleBuilderIds) {
                if (bid !in remainingIdleIds) committedIds += bid
            }
            return AiStepExecutionContext(
                budget = budget,
                committedBuilderIds = committedIds,
                freezeNonEmergencySpend = freezeSpend,
                unitPartition = partition,
            )
        }

        // Assist stalled/unfinished foundations first (`ENG-P022-003` §2 — zero additional credit cost)
        construction.assistUnfinishedFoundations(
            context = context,
            observation = observation,
            ownBuilders = ownBuilders,
            idleBuilders = idleBuilders,
            unfinishedBuildings = partition.ownUnfinishedBuildings,
            sink = sink,
        )

        // P0: Emergency 0-builder recovery — shared with medium-cadence step; freezes all P1-P4 spend while saving for 1st builder
        val p0Guard = production.ensureEmergencyBuilderOrFreezeSpend(
            context = context,
            roster = roster,
            observation = observation,
            budget = budget,
            liveBuilderCount = ownBuilders.size,
            producers = ownCompletedCommandBases + ownCompletedFactories,
            factoryQueuesById = factoryQueuesById,
            upgradingBuildingIds = upgradingBuildingIds,
            sink = sink,
        )
        if (p0Guard.freezeNonEmergencySpend) {
            production.configureSafeFactoryRallies(
                context = context,
                roster = roster,
                observation = observation,
                producers = ownCompletedFactories + ownCompletedCommandBases,
                factoryQueuesById = factoryQueuesById,
                frontTarget = hints.primaryFrontTarget,
                sink = sink,
            )
            return buildStepContext(freezeSpend = true)
        }

        val state = MacroEconomyStepState(
            context = context,
            roster = roster,
            profile = profile,
            observation = observation,
            sink = sink,
            hints = hints,
            partition = partition,
            homeAnchor = homeAnchor,
            domainProfile = domainProfile,
            budget = budget,
            factoryQueuesById = factoryQueuesById,
            upgradingBuildingIds = upgradingBuildingIds,
            inTransitCountsByType = inTransitCountsByType,
            activeCooldownCells = activeCooldownCells,
            idleBuilders = idleBuilders,
            totalLiveOrQueuedBuilders = p0Guard.totalLiveOrQueuedBuilders,
            totalExtractors = partition.ownExtractors.size +
                inTransitCountsByType.entries.sumOf { (tid, cnt) -> if (tid in roster.extractorTypeIds) cnt else 0 },
            totalFactories = partition.ownAllFactories.size +
                inTransitCountsByType.entries.sumOf { (tid, cnt) -> if (tid in roster.allFactoryTypeIds) cnt else 0 },
            ownCombatCount = partition.ownMainlineCombatCount,
        )

        runP1ExtractorsBuildersAndFirstFactory(state)
        runP2ExtractorAndGeneratorUpgrades(state)
        runP3FactoriesDefensesAndRepair(state)
        runP4FactoryUpgradesExperimentalsAndSilos(state)

        // Configure safe rally points and queue domain-weighted combat production
        production.runRallyAndProductionStep(
            context = context,
            roster = roster,
            profile = profile,
            observation = observation,
            sink = sink,
            budgetOverride = budget,
            domainOverride = domainProfile,
            hints = hints,
            unitPartition = partition,
            resolveDomainProfile = ::resolveCurrentDomainProfile,
        )
        return buildStepContext(freezeSpend = false)
    }

    /**
     * P1: Claim safe resource pools with root extractors, ramp secondary builders, and guarantee
     * the first combat factory before greedy P2 economy upgrades.
     */
    private fun runP1ExtractorsBuildersAndFirstFactory(state: MacroEconomyStepState) {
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

        // On standard funds, follow tight RTS macro:
        // - 2 pools before factory #1;
        // - EASY / NORMAL ramp pools #3+ more conservatively than HARD so HARD keeps its macro tempo edge while
        //   EASY still expands to 4 and NORMAL still expands to 8 over the match (`SPEC §2.2`);
        // - Once a cross-water builder is online and an off-shore island pool is known, allow claiming it immediately within maxExtractors.
        val isLargeEconomyMap = max(observation.mapWidthTiles, observation.mapHeightTiles) > 96
        val baseExtractorCap = when {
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

        // Secondary builder ramp: hold at <=2 builders until 2 core factories AND an opening army (>= 6 combat units) exist
        // so HARD never sinks $500 into Builder #3 at minute 0 before its first factories are online!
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

        // Cross-water builder introspection (`ENG-P025-002` / `SPEC §2.2` / `ADR-019` zero hardcoding):
        // On maritime maps or when off-shore resource pools are unreachable by pure-land builders,
        // train a WATER/HOVER/AIR builder from completed factories (e.g. sea/T2 factories) to expand across water.
        ensureCrossWaterBuilderIfNeeded(state, hasUnreachableIslandPool)

        // Core First Factory Guarantee before greedy P2 upgrades when 0 combat factories exist (with ordered category fallback)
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
        // Only train a cross-water builder when an unreachable off-shore resource pool is known OR
        // naval presence is already established on a maritime map (so a 2-island map without mid-sea pools
        // never delays its opening fleet/air assault for an idle builderShip).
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
    private fun runP2ExtractorAndGeneratorUpgrades(state: MacroEconomyStepState) {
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
                // On naval/island maps, establish opening fleet (>= 3 warships) before sinking $1,400 into 261s-ROI extractorT2;
                // 2nd+ extractor upgrades require >=1 upgraded T2+ factory first (when T2 tech is enabled) so $1,400 slow-ROI
                // eco upgrades never starve landFactoryT2 / seaFactoryT2 combat tech!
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

        // Upgrade existing passive generators when cash allows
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

    /**
     * P3: Domain-appropriate production factories, anti-air / ground perimeter turrets, and repair bays.
     */
    private fun runP3FactoriesDefensesAndRepair(state: MacroEconomyStepState) {
        val context = state.context
        val roster = state.roster
        val profile = state.profile
        val observation = state.observation
        val budget = state.budget
        val hasUpgradedFactory = state.hasUpgradedFactory()

        // Prevent cheaper P3 expansions from perpetually starving P2's first T2 extractor upgrade once >= 1 factory & >= 2 pools exist
        val p2UpgradeSavingFloor = production.computeExtractorUpgradeSavingFloor(
            context = context,
            roster = roster,
            profile = profile,
            observation = observation,
            budget = budget,
            forBuildingExpansion = true,
            plannedOrLiveExtractorCount = state.totalExtractors,
        )
        val canSpendOnSecondaryP3: (Long) -> Boolean = { candidatePrice ->
            p2UpgradeSavingFloor <= 0.0 ||
                state.totalFactories == 0 ||
                (budget.unreservedCredits - candidatePrice.toDouble() >= p2UpgradeSavingFloor)
        }

        val anyUpgradeableFactoryExists = profile.maxTechTier.level >= AiUnitTier.T2.level &&
            state.partition.ownCompletedFactories.any { production.selectBestForwardUpgrade(roster, it.typeId, profile.maxTechTier) != null }
        val incomeSupportedFactories = max(
            if (state.totalExtractors >= 2) 2 else 1,
            1 + (budget.grossIncomePerSecond / 28.0).toInt(),
        )
        var hasSeaOrPending = state.partition.ownAllFactories.any {
            roster.factoryEntry(it.typeId)?.category == AiFactoryCategory.SEA
        } || state.inTransitCountsByType.any { (tid, cnt) ->
            cnt > 0 && roster.factoryEntry(tid)?.category == AiFactoryCategory.SEA
        }
        var hasAirOrPending = state.partition.ownAllFactories.any {
            roster.factoryEntry(it.typeId)?.category == AiFactoryCategory.AIR
        } || state.inTransitCountsByType.any { (tid, cnt) ->
            cnt > 0 && roster.factoryEntry(tid)?.category == AiFactoryCategory.AIR
        }
        val hasLandOrMechOrPending = state.partition.ownAllFactories.any {
            val cat = roster.factoryEntry(it.typeId)?.category
            cat == AiFactoryCategory.LAND || cat == AiFactoryCategory.MECH_OR_SPECIAL
        } || state.inTransitCountsByType.any { (tid, cnt) ->
            val cat = roster.factoryEntry(tid)?.category
            cnt > 0 && (cat == AiFactoryCategory.LAND || cat == AiFactoryCategory.MECH_OR_SPECIAL)
        }
        val isPureCrossSea = state.domainProfile.theatreConnectivity == AiTheatreConnectivity.ALL_CROSS_SEA
        val rosterHasSeaFactory = roster.rootFactoriesForCategory(AiFactoryCategory.SEA).isNotEmpty()
        val rosterHasAirFactory = roster.rootFactoriesForCategory(AiFactoryCategory.AIR).isNotEmpty()
        // In a pure cross-sea theatre (including after clearing a same-shore enemy or exploring the coast
        // after building pre-discovery LAND/MECH factories), guarantee every difficulty (including EASY/NORMAL)
        // can unlock at least 1 SEA factory (when water is navigable and roster has one) AND 1 AIR factory
        // for inland strike, without disrupting standard NORMAL/HARD island openings (`totalFactories < targetBaseFactories`),
        // pure-land/mixed-theatre `targetBaseFactories` difficulty gradients, or ever over-building already-owned
        // categories if SEA/AIR site placement fails (`ENG-P025-009`).
        val baseDesiredFactories = when {
            budget.isHighFundsSurplus -> profile.targetBaseFactories + profile.highFundsBonusFactories
            // On cross-sea maps, pump >= 3 warships out of 1st seaFactory before sinking $1,000 into factory #2
            !state.domainProfile.hasLandRouteToAnyEnemySpawn && state.ownCombatCount < 3 -> 1
            // Hold at 2 core factories until opening army (>= 6 combat units) and either T2 upgrade or 4+ extractors exist
            state.ownCombatCount < 6 -> min(2, profile.targetBaseFactories)
            !hasUpgradedFactory && anyUpgradeableFactoryExists && state.totalExtractors < 4 -> min(2, profile.targetBaseFactories)
            !hasUpgradedFactory && anyUpgradeableFactoryExists -> min(min(3, profile.targetBaseFactories), incomeSupportedFactories)
            else -> min(profile.targetBaseFactories, incomeSupportedFactories)
        }
        while (state.idleBuilders.isNotEmpty()) {
            val missingCrossSeaSeaFactory = isPureCrossSea &&
                rosterHasSeaFactory &&
                state.domainProfile.allowSeaFactory &&
                !hasSeaOrPending &&
                (state.totalFactories >= profile.targetBaseFactories || hasLandOrMechOrPending)
            val missingCrossSeaAirFactory = isPureCrossSea &&
                rosterHasAirFactory &&
                !hasAirOrPending &&
                !missingCrossSeaSeaFactory &&
                state.totalFactories >= profile.targetBaseFactories &&
                (
                    state.ownCombatCount >= (if (profile.targetBaseFactories <= 1) 4 else 3) ||
                        budget.isHighFundsSurplus ||
                        !state.domainProfile.allowSeaFactory ||
                        !rosterHasSeaFactory
                    )
            val needsCrossSeaFactoryUnlock = missingCrossSeaSeaFactory || missingCrossSeaAirFactory
            val desiredFactories = if (needsCrossSeaFactoryUnlock) {
                max(baseDesiredFactories, state.totalFactories + 1)
            } else {
                baseDesiredFactories
            }
            if (state.totalFactories >= desiredFactories) break
            val unlockOnlyPass = state.totalFactories >= baseDesiredFactories
            val candidateFactories = selectDesiredRootFactories(
                roster = roster,
                domainProfile = state.domainProfile,
                ownFactories = state.partition.ownAllFactories,
                inTransitByType = state.inTransitCountsByType,
                budget = budget,
                profile = profile,
            )
            if (candidateFactories.isEmpty()) break
            var builtThisPass = false
            for (nextFac in candidateFactories) {
                val isUnlockedSea = missingCrossSeaSeaFactory && nextFac.category == AiFactoryCategory.SEA
                val isUnlockedAir = (
                    missingCrossSeaAirFactory ||
                        (missingCrossSeaSeaFactory && rosterHasAirFactory && !hasAirOrPending)
                    ) && nextFac.category == AiFactoryCategory.AIR
                // When operating in the over-cap maritime unlock slot, strictly allow ONLY the genuinely
                // missing SEA/AIR unlock category so a blocked shoreline or missing site can never cause
                // unbounded over-building of already-owned factory categories (`ENG-P025-009`).
                if (unlockOnlyPass && !isUnlockedSea && !isUnlockedAir) continue
                val isCriticalMaritimeUnlock = isUnlockedSea ||
                    (isUnlockedAir && state.totalFactories >= profile.targetBaseFactories)
                if (!isCriticalMaritimeUnlock && !canSpendOnSecondaryP3(AiEconomyBudget.sitePriceOf(nextFac.definition))) break
                when (construction.tryConstructBuildingWithOutcome(
                    context = context,
                    roster = roster,
                    observation = observation,
                    budget = budget,
                    buildingEntryId = nextFac.unitId,
                    buildingDef = nextFac.definition,
                    role = AiPlacementRole.FACTORY,
                    priority = AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION,
                    baseAnchor = state.homeAnchor,
                    threatTarget = state.hints.primaryFrontTarget,
                    idleBuilders = state.idleBuilders,
                    excludedCells = state.activeCooldownCells,
                    sink = state.sink,
                )) {
                    AiConstructionDispatcher.BuildAttemptOutcome.ACCEPTED -> {
                        state.inTransitCountsByType[nextFac.unitId] =
                            (state.inTransitCountsByType[nextFac.unitId] ?: 0) + 1
                        state.totalFactories += 1
                        if (nextFac.category == AiFactoryCategory.SEA) hasSeaOrPending = true
                        if (nextFac.category == AiFactoryCategory.AIR) hasAirOrPending = true
                        builtThisPass = true
                        break
                    }
                    // Valid shoreline/land site exists for preferred domain factory (`seaFactory`/`airFactory`); hold 1-2s for cash rather than downgrading to `$700` `landFactory`!
                    AiConstructionDispatcher.BuildAttemptOutcome.BUDGET_HOLD -> break
                    AiConstructionDispatcher.BuildAttemptOutcome.NO_SITE_OR_BUILDER -> continue
                }
            }
            if (!builtThisPass) break
            if (!budget.isHighFundsSurplus) break
        }

        val peacetimeTurretsReady = budget.isHighFundsSurplus || state.ownCombatCount >= 5
        val peacetimeTurretCap = if (budget.isHighFundsSurplus || budget.unreservedCredits >= 3_200.0) Int.MAX_VALUE else 1
        if (state.totalFactories >= 1 && state.idleBuilders.isNotEmpty()) {
            val hasUrgentAirThreat = profile.enableThreatAntiAirBoost && state.hints.enemyAirThreatWeight > 0.25
            val desiredAa = if (hasUrgentAirThreat) {
                profile.targetAntiAirTurrets + 1
            } else if (peacetimeTurretsReady) {
                min(profile.targetAntiAirTurrets, peacetimeTurretCap)
            } else {
                0
            }
            val totalAa = state.countLiveAndPending(state.partition.ownAaTurrets, roster.antiAirTurretTypeIds)
            if (totalAa < desiredAa) {
                val rootAa = roster.rootAntiAirTurrets.firstOrNull()
                if (rootAa != null &&
                    (hasUrgentAirThreat || canSpendOnSecondaryP3(AiEconomyBudget.sitePriceOf(rootAa.definition)))
                ) {
                    val defenseAnchor = selectDefenseAnchor(
                        context = context,
                        homeAnchor = state.homeAnchor,
                        extractors = state.partition.ownExtractors,
                        visibleHostiles = state.partition.visibleHostiles,
                        frontTarget = state.hints.primaryFrontTarget,
                    )
                    construction.tryConstructBuilding(
                        context = context,
                        roster = roster,
                        observation = observation,
                        budget = budget,
                        buildingEntryId = rootAa.unitId,
                        buildingDef = rootAa.definition,
                        role = AiPlacementRole.DEFENSE_OR_REPAIR,
                        priority = AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION,
                        baseAnchor = defenseAnchor,
                        threatTarget = state.hints.primaryFrontTarget,
                        idleBuilders = state.idleBuilders,
                        excludedCells = state.activeCooldownCells,
                        sink = state.sink,
                    )
                }
            }

            val totalGroundDef = state.countLiveAndPending(state.partition.ownGroundTurrets, roster.groundAndPdTurretTypeIds)
            val desiredGroundDef = min(profile.targetGroundTurrets, peacetimeTurretCap)
            if (peacetimeTurretsReady && totalGroundDef < desiredGroundDef && state.idleBuilders.isNotEmpty()) {
                val rootTurret = roster.rootGroundTurrets.firstOrNull()
                if (rootTurret != null && canSpendOnSecondaryP3(AiEconomyBudget.sitePriceOf(rootTurret.definition))) {
                    val defenseAnchor = selectDefenseAnchor(
                        context = context,
                        homeAnchor = state.homeAnchor,
                        extractors = state.partition.ownExtractors,
                        visibleHostiles = state.partition.visibleHostiles,
                        frontTarget = state.hints.primaryFrontTarget,
                    )
                    construction.tryConstructBuilding(
                        context = context,
                        roster = roster,
                        observation = observation,
                        budget = budget,
                        buildingEntryId = rootTurret.unitId,
                        buildingDef = rootTurret.definition,
                        role = AiPlacementRole.DEFENSE_OR_REPAIR,
                        priority = AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION,
                        baseAnchor = defenseAnchor,
                        threatTarget = state.hints.primaryFrontTarget,
                        idleBuilders = state.idleBuilders,
                        excludedCells = state.activeCooldownCells,
                        sink = state.sink,
                    )
                }
            }

            val totalRepairBays = state.countLiveAndPending(state.partition.ownRepairBays, roster.repairBayTypeIds)
            val repairBayReady = budget.isHighFundsSurplus ||
                (state.ownCombatCount >= 10 && hasUpgradedFactory && budget.unreservedCredits >= 3_200.0)
            if (repairBayReady && totalRepairBays < profile.targetRepairBays && state.idleBuilders.isNotEmpty()) {
                val repairEntry = roster.repairBays.firstOrNull { it.isDirectlyConstructible }
                if (repairEntry != null && canSpendOnSecondaryP3(AiEconomyBudget.sitePriceOf(repairEntry.definition))) {
                    construction.tryConstructBuilding(
                        context = context,
                        roster = roster,
                        observation = observation,
                        budget = budget,
                        buildingEntryId = repairEntry.unitId,
                        buildingDef = repairEntry.definition,
                        role = AiPlacementRole.DEFENSE_OR_REPAIR,
                        priority = AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION,
                        baseAnchor = state.homeAnchor,
                        threatTarget = state.hints.primaryFrontTarget,
                        idleBuilders = state.idleBuilders,
                        excludedCells = state.activeCooldownCells,
                        sink = state.sink,
                    )
                }
            }
        }
    }

    /**
     * P4: Upgrade T2/T3 factories, construct Experimental factories, and (when `nukesEnabled`)
     * deploy anti-nuke interceptors and offensive nuclear silos.
     */
    private fun runP4FactoryUpgradesExperimentalsAndSilos(state: MacroEconomyStepState) {
        val context = state.context
        val roster = state.roster
        val profile = state.profile
        val observation = state.observation
        val budget = state.budget
        val defs = context.unitDefinitions
        val ownCompletedFactories = state.partition.ownCompletedFactories
        val ownAllFactories = state.partition.ownAllFactories

        var upgradedOrUpgradingFactories = ownAllFactories.count { u ->
            (roster.factoryEntry(u.typeId)?.upgradeDepth ?: 0) > 0 || u.unitId in state.upgradingBuildingIds
        }
        val canSafelyUpgradeFactory = profile.maxFactoryUpgradeDepth > 0 && profile.maxUpgradedFactories > 0 && (
            budget.isHighFundsSurplus ||
                (ownCompletedFactories.size >= 2 && state.totalExtractors >= 2)
            )
        if (canSafelyUpgradeFactory) {
            // Upgrade primary domain factory FIRST (`SEA` before `AIR` on cross-sea islands; `LAND` before `AIR` on land maps)
            val upgradeOrderedFactories = ownCompletedFactories.sortedBy { fac ->
                val cat = roster.factoryEntry(fac.typeId)?.category
                if (!state.domainProfile.hasLandRouteToAnyEnemySpawn) {
                    when (cat) {
                        AiFactoryCategory.SEA -> 0
                        AiFactoryCategory.AIR -> 1
                        AiFactoryCategory.LAND -> 2
                        else -> 3
                    }
                } else {
                    when (cat) {
                        AiFactoryCategory.LAND -> 0
                        AiFactoryCategory.MECH_OR_SPECIAL -> 1
                        AiFactoryCategory.SEA -> 2
                        AiFactoryCategory.AIR -> 3
                        else -> 4
                    }
                }
            }
            for (fac in upgradeOrderedFactories) {
                if (fac.unitId in state.upgradingBuildingIds) continue
                val curDepth = roster.factoryEntry(fac.typeId)?.upgradeDepth ?: 0
                if (curDepth >= profile.maxFactoryUpgradeDepth) continue
                if (curDepth == 0 && upgradedOrUpgradingFactories >= profile.maxUpgradedFactories) continue
                val fq = state.factoryQueuesById[fac.unitId]
                if ((fq?.items?.size ?: 0) > 1 && !budget.isHighFundsSurplus) continue
                val edge = production.selectBestForwardUpgrade(roster, fac.typeId, profile.maxTechTier) ?: continue
                // Never drain cash on a 2nd+ factory upgrade before fielding a solid army (`>= 10` combat units + surplus buffer)
                if (upgradedOrUpgradingFactories >= 1 && !budget.isHighFundsSurplus &&
                    (state.ownCombatCount < 10 || budget.unreservedCredits < edge.price * 1.45)
                ) {
                    continue
                }
                // Skip upgrading a factory if its upgraded form unlocks ZERO new affordable units under `maxCombatUnitCost`,
                // or if its cheapest newly unlocked unit is a capital super-unit (`>= $4,000`, e.g. `heavyBattleship`) before late game.
                val currentProdIds = defs[fac.typeId]?.production?.unitTypeIds.orEmpty().toSet()
                val upgradedProdIds = defs[edge.targetTypeId]?.production?.unitTypeIds.orEmpty()
                val minUnlockedCost = upgradedProdIds
                    .filter { it !in currentProdIds }
                    .mapNotNull { pid -> roster.combatEntry(pid)?.introspection?.cost }
                    .filter { it <= profile.maxCombatUnitCost }
                    .minOrNull()
                if (minUnlockedCost == null && !budget.isHighFundsSurplus) continue
                if (minUnlockedCost != null && minUnlockedCost >= 4_000L && !budget.isHighFundsSurplus &&
                    (state.ownCombatCount < 10 || budget.unreservedCredits < edge.price + 1_500.0)
                ) {
                    continue
                }
                val burn = edge.price.toDouble() * edge.rate.toDouble() * BasicAiProfile.TICKS_PER_SECOND
                if (!budget.canAuthorize(edge.price, burn, AiSpendPriority.P4_HIGH_TECH_AND_STRATEGIC)) continue
                val res = state.sink.submit(
                    UpgradeAction(
                        actionId = state.sink.nextActionId("ai-upg"),
                        actorPlayerId = context.playerId,
                        unitId = fac.unitId,
                        upgradeId = edge.actionKey,
                        world = state.sink.world,
                    ),
                )
                if (res is ActionResult.Accepted) {
                    budget.recordImmediateSpend(edge.price, burn)
                    state.upgradingBuildingIds += fac.unitId
                    if (curDepth == 0) upgradedOrUpgradingFactories += 1
                    if (!budget.isHighFundsSurplus) break
                }
            }
        }

        if (profile.allowExperimentalUnits && state.idleBuilders.isNotEmpty() &&
            ownCompletedFactories.size >= min(3, profile.targetBaseFactories) &&
            (state.hasUpgradedExtractor() || budget.unreservedCredits >= 30_000.0)
        ) {
            val expFactories = roster.rootFactoriesForCategory(AiFactoryCategory.EXPERIMENTAL)
            val expIds = roster.experimentalFactoryTypeIds
            val currentExpCount = ownAllFactories.count { it.typeId in expIds } +
                state.inTransitCountsByType.entries.sumOf { (tid, cnt) -> if (tid in expIds) cnt else 0 }
            if (currentExpCount == 0 && expFactories.isNotEmpty()) {
                val expFac = expFactories.first()
                val expPrice = AiEconomyBudget.sitePriceOf(expFac.definition)
                if (budget.isInfiniteBypass || budget.unreservedCredits >= expPrice * 1.45) {
                    construction.tryConstructBuilding(
                        context = context,
                        roster = roster,
                        observation = observation,
                        budget = budget,
                        buildingEntryId = expFac.unitId,
                        buildingDef = expFac.definition,
                        role = AiPlacementRole.FACTORY,
                        priority = AiSpendPriority.P4_HIGH_TECH_AND_STRATEGIC,
                        baseAnchor = state.homeAnchor,
                        threatTarget = state.hints.primaryFrontTarget,
                        idleBuilders = state.idleBuilders,
                        excludedCells = state.activeCooldownCells,
                        sink = state.sink,
                    )
                }
            }
        }

        // Strict `noNukes` compliance: NEVER build nuke launchers or anti-nuke silos when `context.rules.noNukes == true`
        if (context.rules.nukesEnabled && state.idleBuilders.isNotEmpty() &&
            ownCompletedFactories.size >= min(3, profile.targetBaseFactories)
        ) {
            if (profile.allowAntiNuke && state.countLiveAndPending(state.partition.ownAntiNukes, roster.antiNukeTypeIds) == 0) {
                val antiNuke = roster.antiNukeInterceptors.firstOrNull { it.isDirectlyConstructible }
                if (antiNuke != null) {
                    val antiPrice = AiEconomyBudget.sitePriceOf(antiNuke.definition)
                    if (budget.isInfiniteBypass || budget.unreservedCredits >= antiPrice * 1.6) {
                        construction.tryConstructBuilding(
                            context = context,
                            roster = roster,
                            observation = observation,
                            budget = budget,
                            buildingEntryId = antiNuke.unitId,
                            buildingDef = antiNuke.definition,
                            role = AiPlacementRole.STRATEGIC_SILO,
                            priority = AiSpendPriority.P4_HIGH_TECH_AND_STRATEGIC,
                            baseAnchor = state.homeAnchor,
                            threatTarget = state.hints.primaryFrontTarget,
                            idleBuilders = state.idleBuilders,
                            excludedCells = state.activeCooldownCells,
                            sink = state.sink,
                        )
                    }
                }
            }
            if (profile.allowOffensiveNukes &&
                state.countLiveAndPending(state.partition.ownNukeLaunchers, roster.nukeLauncherTypeIds) == 0 &&
                state.idleBuilders.isNotEmpty()
            ) {
                val nukeSilo = roster.nukeLaunchers.firstOrNull { it.isDirectlyConstructible }
                if (nukeSilo != null) {
                    val nukePrice = AiEconomyBudget.sitePriceOf(nukeSilo.definition)
                    if (budget.isInfiniteBypass || budget.unreservedCredits >= nukePrice * 1.4) {
                        construction.tryConstructBuilding(
                            context = context,
                            roster = roster,
                            observation = observation,
                            budget = budget,
                            buildingEntryId = nukeSilo.unitId,
                            buildingDef = nukeSilo.definition,
                            role = AiPlacementRole.STRATEGIC_SILO,
                            priority = AiSpendPriority.P4_HIGH_TECH_AND_STRATEGIC,
                            baseAnchor = state.homeAnchor,
                            threatTarget = state.hints.primaryFrontTarget,
                            idleBuilders = state.idleBuilders,
                            excludedCells = state.activeCooldownCells,
                            sink = state.sink,
                        )
                    }
                }
            }
        }
    }

    private fun selectDesiredRootFactories(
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
                // Isolated island / cross-sea map: pair 1st shipyard with an airFactory so EVERY difficulty can
                // both control the sea AND strike inland enemy Command Centers beyond battleship range!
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
                // Pure land map (`allowSeaFactory == false`): NEVER build SEA factories; build solid LAND/MECH core before AIR!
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

    private fun selectDefenseAnchor(
        context: AiMatchContext,
        homeAnchor: Position,
        extractors: List<UnitObservation>,
        visibleHostiles: List<UnitObservation>,
        frontTarget: Position?,
    ): Position {
        if (extractors.isEmpty() || frontTarget == null) return homeAnchor
        val visibleArmedHostiles = visibleHostiles.filter { u ->
            context.unitIntrospections[u.typeId]?.canAttackUnits == true
        }
        return extractors
            .filter { ext ->
                aiDistSq(ext.position, homeAnchor) <= 440.0 * 440.0 &&
                    visibleArmedHostiles.none { h -> aiDistSq(h.position, ext.position) <= 380.0 * 380.0 }
            }
            .minByOrNull { aiDistSq(it.position, frontTarget) }
            ?.position ?: homeAnchor
    }

    private fun resolveCurrentDomainProfile(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        homeAnchor: Position,
        extraActiveHostileAnchors: Collection<Position> = emptyList(),
    ): AiDomainProfile {
        val stepIndex = observation.stepIndex
        val activeSig = AiActiveHostileAnchors.activeHostileSeatSignature(
            context = context,
            observation = observation,
            extraActiveHostileAnchors = extraActiveHostileAnchors,
        )
        val cached = cachedDomainProfile
        val isLargeMap = max(context.rules.mapWidthTiles, context.rules.mapHeightTiles) > 128
        val refreshInterval = when {
            !isLargeMap -> DOMAIN_REFRESH_INTERVAL_STEPS
            cached != null && !cached.hasNavigableWaterNearBase && stepIndex < 18_000L ->
                EARLY_LARGE_MAP_COASTAL_REFRESH_STEPS
            else -> LARGE_MAP_DOMAIN_REFRESH_INTERVAL_STEPS
        }
        if (cached != null &&
            activeSig == lastActiveHostileSignature &&
            stepIndex - lastDomainRefreshStep < refreshInterval
        ) {
            return cached
        }
        val refreshed = roster.refreshDomainProfile(
            context = context,
            anchorOverrides = listOf(homeAnchor),
            observation = observation,
            extraActiveHostileAnchors = extraActiveHostileAnchors,
        )
        cachedDomainProfile = refreshed
        lastDomainRefreshStep = stepIndex
        lastActiveHostileSignature = activeSig
        return refreshed
    }

    companion object {
        private const val DOMAIN_REFRESH_INTERVAL_STEPS: Long = 180L
        private const val EARLY_LARGE_MAP_COASTAL_REFRESH_STEPS: Long = 300L
        private const val LARGE_MAP_DOMAIN_REFRESH_INTERVAL_STEPS: Long = 900L
    }
}
