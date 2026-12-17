package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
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
    private val earlyResourcePolicy = AiEarlyResourceAndCrossWaterPolicy(construction, production)
    internal var cachedDomainProfile: AiDomainProfile? = null
    internal var lastDomainRefreshStep: Long = Long.MIN_VALUE
    internal var lastActiveHostileSignature: Int = Int.MIN_VALUE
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

        earlyResourcePolicy.runP1ExtractorsBuildersAndFirstFactory(state)
        earlyResourcePolicy.runP2ExtractorAndGeneratorUpgrades(state)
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
            val candidateFactories = earlyResourcePolicy.selectDesiredRootFactories(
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
